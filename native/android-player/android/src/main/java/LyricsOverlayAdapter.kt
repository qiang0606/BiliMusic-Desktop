package app.bilimusic.player

import android.content.Context
import android.graphics.Typeface
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.LinearSmoothScroller
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONArray
import kotlin.math.abs
import kotlin.math.roundToInt

internal data class OverlayLyricLine(
    val timeMs: Long,
    val text: String,
    val translation: String? = null,
)

internal fun parseOverlayLyrics(array: JSONArray?): List<OverlayLyricLine> {
    if (array == null || array.length() == 0) return emptyList()
    val result = ArrayList<OverlayLyricLine>(array.length())
    for (index in 0 until array.length()) {
        val item = array.optJSONObject(index) ?: continue
        val text = item.optString("text").trim()
        if (text.isEmpty()) continue
        val timeMs = item.optDouble("timeMs", 0.0).takeIf { it.isFinite() }?.roundToInt()?.toLong()?.coerceAtLeast(0L) ?: 0L
        val translation =
            (item.opt("translation") as? String)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        result.add(OverlayLyricLine(timeMs = timeMs, text = text, translation = translation))
    }
    return result
}

internal fun findActiveOverlayLyricIndex(
    lines: List<OverlayLyricLine>,
    positionMs: Long,
): Int {
    if (lines.isEmpty()) return -1
    var low = 0
    var high = lines.size
    while (low < high) {
        val mid = (low + high) ushr 1
        if (lines[mid].timeMs <= positionMs) {
            low = mid + 1
        } else {
            high = mid
        }
    }
    return low - 1
}

internal fun computeAdaptiveOverlayFontScale(
    overlayWidthDp: Float,
    userFontScalePercent: Int,
): Float {
    val widthFactor = (overlayWidthDp / 300f).coerceIn(0.82f, 1.28f)
    val userFactor = userFontScalePercent.coerceIn(70, 150) / 100f
    return (widthFactor * userFactor).coerceIn(0.65f, 1.75f)
}

internal class LyricsOverlayAdapter(
    private val onLineClick: (OverlayLyricLine) -> Unit,
) : RecyclerView.Adapter<LyricsOverlayAdapter.LineViewHolder>() {
    private var lines: List<OverlayLyricLine> = emptyList()
    var activeIndex: Int = -1
        private set
    private var fontScale: Float = 1.0f

    fun submitLines(nextLines: List<OverlayLyricLine>) {
        lines = nextLines
        activeIndex = -1
        notifyDataSetChanged()
    }

    fun updateFontScale(nextScale: Float) {
        val clamped = nextScale.coerceIn(0.65f, 1.75f)
        if (abs(clamped - fontScale) < 0.01f) return
        fontScale = clamped
        if (lines.isNotEmpty()) {
            notifyItemRangeChanged(0, lines.size, PAYLOAD_STYLE)
        }
    }

    fun updateActiveIndex(
        nextIndex: Int,
        recyclerView: RecyclerView?,
        smooth: Boolean = true,
    ): Boolean {
        if (nextIndex == activeIndex) return false
        val previous = activeIndex
        activeIndex = nextIndex
        if (previous in lines.indices) notifyItemChanged(previous, PAYLOAD_STYLE)
        if (nextIndex in lines.indices) {
            notifyItemChanged(nextIndex, PAYLOAD_STYLE)
            if (recyclerView != null) {
                scrollLineToCenter(recyclerView, nextIndex, smooth)
            }
        }
        return true
    }

    fun scrollLineToCenter(
        recyclerView: RecyclerView,
        index: Int,
        smooth: Boolean,
    ) {
        if (index !in lines.indices) return
        val layoutManager = recyclerView.layoutManager as? LinearLayoutManager ?: return
        if (!smooth) {
            val offset = (recyclerView.height / 2 - dp(recyclerView.context, 28)).coerceAtLeast(0)
            layoutManager.scrollToPositionWithOffset(index, offset)
            return
        }
        val scroller =
            CenterSmoothScroller(recyclerView.context).apply {
                targetPosition = index
            }
        layoutManager.startSmoothScroll(scroller)
    }

    override fun getItemCount(): Int = lines.size

    override fun onCreateViewHolder(
        parent: ViewGroup,
        viewType: Int,
    ): LineViewHolder {
        val context = parent.context
        val padH = dp(context, 18)
        val padV = dp(context, 8)
        val shadowRadius = dp(context, 3).toFloat()
        val shadowDy = dp(context, 1).toFloat()
        val container =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(padH, padV, padH, padV)
                layoutParams =
                    RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
            }
        val primary =
            TextView(context).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setLineSpacing(dp(context, 2).toFloat(), 1.08f)
                setShadowLayer(shadowRadius, 0f, shadowDy, 0xCC000000.toInt())
                layoutParams =
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
            }
        val secondary =
            TextView(context).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setLineSpacing(dp(context, 1).toFloat(), 1.05f)
                setShadowLayer(shadowRadius, 0f, shadowDy, 0xBB000000.toInt())
                visibility = View.GONE
                layoutParams =
                    LinearLayout
                        .LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply {
                            topMargin = dp(context, 3)
                        }
            }
        container.addView(primary)
        container.addView(secondary)
        return LineViewHolder(container, primary, secondary)
    }

    override fun onBindViewHolder(
        holder: LineViewHolder,
        position: Int,
    ) {
        val item = lines[position]
        holder.primary.text = item.text
        if (item.translation.isNullOrBlank()) {
            holder.secondary.text = ""
            holder.secondary.visibility = View.GONE
        } else {
            holder.secondary.text = item.translation
            holder.secondary.visibility = View.VISIBLE
        }
        applyLineStyle(holder, position == activeIndex, position < activeIndex)
        holder.itemView.setOnClickListener {
            onLineClick(item)
        }
    }

    override fun onBindViewHolder(
        holder: LineViewHolder,
        position: Int,
        payloads: MutableList<Any>,
    ) {
        if (payloads.contains(PAYLOAD_STYLE)) {
            applyLineStyle(holder, position == activeIndex, position < activeIndex)
        } else {
            onBindViewHolder(holder, position)
        }
    }

    private fun applyLineStyle(
        holder: LineViewHolder,
        isActive: Boolean,
        isPast: Boolean,
    ) {
        if (isActive) {
            holder.primary.setTextSize(TypedValue.COMPLEX_UNIT_SP, BASE_ACTIVE_PRIMARY_SP * fontScale)
            holder.primary.setTextColor(COLOR_ACTIVE_PRIMARY)
            holder.primary.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            holder.primary.alpha = 1f
            holder.secondary.setTextSize(TypedValue.COMPLEX_UNIT_SP, BASE_ACTIVE_SECONDARY_SP * fontScale)
            holder.secondary.setTextColor(COLOR_ACTIVE_SECONDARY)
            holder.secondary.alpha = 0.94f
        } else {
            holder.primary.setTextSize(TypedValue.COMPLEX_UNIT_SP, BASE_INACTIVE_PRIMARY_SP * fontScale)
            holder.primary.setTextColor(if (isPast) COLOR_PAST_PRIMARY else COLOR_INACTIVE_PRIMARY)
            holder.primary.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            holder.primary.alpha = if (isPast) 0.58f else 0.78f
            holder.secondary.setTextSize(TypedValue.COMPLEX_UNIT_SP, BASE_INACTIVE_SECONDARY_SP * fontScale)
            holder.secondary.setTextColor(COLOR_INACTIVE_SECONDARY)
            holder.secondary.alpha = if (isPast) 0.45f else 0.62f
        }
    }

    internal class LineViewHolder(
        root: LinearLayout,
        val primary: TextView,
        val secondary: TextView,
    ) : RecyclerView.ViewHolder(root)

    private class CenterSmoothScroller(
        context: Context,
    ) : LinearSmoothScroller(context) {
        override fun calculateDtToFit(
            viewStart: Int,
            viewEnd: Int,
            boxStart: Int,
            boxEnd: Int,
            snapPreference: Int,
        ): Int = (boxStart + (boxEnd - boxStart) / 2) - (viewStart + (viewEnd - viewStart) / 2)

        override fun calculateSpeedPerPixel(displayMetrics: DisplayMetrics): Float = 110f / displayMetrics.densityDpi
    }

    companion object {
        private const val PAYLOAD_STYLE = "style"
        private const val BASE_ACTIVE_PRIMARY_SP = 18f
        private const val BASE_INACTIVE_PRIMARY_SP = 14.5f
        private const val BASE_ACTIVE_SECONDARY_SP = 12.5f
        private const val BASE_INACTIVE_SECONDARY_SP = 11.5f
        private const val COLOR_ACTIVE_PRIMARY = 0xFF7AF2E4.toInt()
        private const val COLOR_ACTIVE_SECONDARY = 0xFFD9F7F3.toInt()
        private const val COLOR_INACTIVE_PRIMARY = 0xFFD8E4EE.toInt()
        private const val COLOR_PAST_PRIMARY = 0xFF9EB1C2.toInt()
        private const val COLOR_INACTIVE_SECONDARY = 0xFFAABCCB.toInt()

        private fun dp(
            context: Context,
            value: Int,
        ): Int = (value * context.resources.displayMetrics.density).roundToInt()
    }
}
