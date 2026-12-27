package app.bilimusic.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal data class OverlayDisplayBounds(
    val screenWidth: Int,
    val screenHeight: Int,
    val insetStart: Int,
    val insetTop: Int,
    val insetEnd: Int,
    val insetBottom: Int,
) {
    val usableWidth: Int get() = (screenWidth - insetStart - insetEnd).coerceAtLeast(1)
    val usableHeight: Int get() = (screenHeight - insetTop - insetBottom).coerceAtLeast(1)
    val isLandscape: Boolean get() = usableWidth > usableHeight
}

internal data class OverlayGeometry(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
)

internal enum class OverlayResizeEdge {
    LEFT,
    RIGHT,
    BOTTOM,
    BOTTOM_LEFT,
    BOTTOM_RIGHT,
}

/**
 * Foreground service hosting the vertical multi-line scrolling lyrics overlay
 * adaptive across Android 9 (API 28) car head-units and Android 16 phones.
 */
class LyricsOverlayService : Service() {
    companion object {
        private const val TAG = "BiliMusicCarOverlay"
        private const val PREFS_NAME = "bilimusic-car-overlay-lyrics"
        private const val PREF_LOCKED = "windowLocked"
        private const val PREF_KEEP_ALIVE_ACTIVE = "keepAliveActive"
        private const val PREF_FONT_SCALE = "fontScalePercent"
        private const val PREF_BG_OPACITY = "backgroundOpacity"
        private const val CHANNEL_ID = "bilimusic-car-overlay-lyrics"
        private const val NOTIFICATION_ID = 1042

        const val ACTION_SHOW = "app.bilimusic.player.car_overlay.SHOW"
        const val ACTION_KEEP_ALIVE = "app.bilimusic.player.car_overlay.KEEP_ALIVE"
        const val ACTION_HIDE = "app.bilimusic.player.car_overlay.HIDE"
        const val ACTION_FORCE_EXIT = "app.bilimusic.player.car_overlay.FORCE_EXIT"
        const val ACTION_HIDE_PANEL = "app.bilimusic.player.car_overlay.HIDE_PANEL"
        const val ACTION_SHOW_PANEL = "app.bilimusic.player.car_overlay.SHOW_PANEL"
        const val ACTION_LOCK = "app.bilimusic.player.car_overlay.LOCK"
        const val ACTION_UNLOCK = "app.bilimusic.player.car_overlay.UNLOCK"
        const val ACTION_TOGGLE_LOCK = "app.bilimusic.player.car_overlay.TOGGLE_LOCK"

        const val DEFAULT_FONT_SCALE_PERCENT = 100
        const val MIN_FONT_SCALE_PERCENT = 70
        const val MAX_FONT_SCALE_PERCENT = 150
        const val DEFAULT_BG_OPACITY = 85
        const val MIN_BG_OPACITY = 20
        const val MAX_BG_OPACITY = 100

        private const val CARD_BASE_RGB = 0x0E1621
        private const val LANDSCAPE_EDGE_MARGIN_DP = 20
        private const val PORTRAIT_EDGE_MARGIN_DP = 16
        private const val LANDSCAPE_MIN_WIDTH_DP = 240
        private const val LANDSCAPE_MAX_WIDTH_DP = 380
        private const val PORTRAIT_MIN_WIDTH_DP = 220
        private const val MIN_HEIGHT_DP = 200
        private const val EDGE_SNAP_THRESHOLD_DP = 48
        private const val TICK_INTERVAL_MS = 120L
        private const val USER_SCROLL_HOLD_MS = 2_500L

        private val mainHandler = Handler(Looper.getMainLooper())
        private val coverExecutor =
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "BiliMusicOverlayCover").apply { isDaemon = true }
            }
        private val coverCache =
            object : LruCache<String, Bitmap>(8) {
                override fun sizeOf(
                    key: String,
                    value: Bitmap,
                ): Int = 1
            }

        @Volatile
        var instance: LyricsOverlayService? = null
            private set

        @Volatile
        var isVisible: Boolean = false
            private set

        @Volatile
        var isLocked: Boolean = false
            private set

        @Volatile
        var isHidden: Boolean = false
            private set

        @Volatile
        var fontScalePercent: Int = DEFAULT_FONT_SCALE_PERCENT
            private set

        @Volatile
        var backgroundOpacity: Int = DEFAULT_BG_OPACITY
            private set

        internal fun canHideOverlay(locked: Boolean): Boolean = !locked

        private var cachedTitle: String = "BiliMusic"
        private var cachedArtist: String = ""
        private var cachedCoverUrl: String? = null
        private var cachedLines: List<OverlayLyricLine> = emptyList()
        private var syncedPositionMs: Long = 0L
        private var syncedAtElapsedMs: Long = 0L
        private var cachedPlaying: Boolean = false
        private var cachedRate: Float = 1.0f

        private fun dpPx(
            density: Float,
            dpValue: Int,
        ): Int = (dpValue * density).roundToInt()

        internal fun computeDefaultGeometry(
            bounds: OverlayDisplayBounds,
            density: Float,
        ): OverlayGeometry {
            val safeDensity = density.coerceAtLeast(0.5f)
            val marginPx = dpPx(safeDensity, if (bounds.isLandscape) LANDSCAPE_EDGE_MARGIN_DP else PORTRAIT_EDGE_MARGIN_DP)
            val maxUsableWidth = (bounds.usableWidth - dpPx(safeDensity, 16)).coerceAtLeast(1)
            val maxUsableHeight = (bounds.usableHeight - dpPx(safeDensity, 16)).coerceAtLeast(1)

            val width =
                if (bounds.isLandscape) {
                    val minW = dpPx(safeDensity, LANDSCAPE_MIN_WIDTH_DP).coerceAtMost(maxUsableWidth)
                    val maxW = dpPx(safeDensity, LANDSCAPE_MAX_WIDTH_DP).coerceAtMost(maxUsableWidth).coerceAtLeast(minW)
                    (bounds.usableWidth * 0.22f).roundToInt().coerceIn(minW, maxW)
                } else {
                    val minW = dpPx(safeDensity, PORTRAIT_MIN_WIDTH_DP).coerceAtMost(maxUsableWidth)
                    (bounds.usableWidth * 0.72f).roundToInt().coerceIn(minW, maxUsableWidth)
                }

            val minH = dpPx(safeDensity, MIN_HEIGHT_DP).coerceAtMost(maxUsableHeight)
            val heightRatio = if (bounds.isLandscape) 0.68f else 0.40f
            val height = (bounds.usableHeight * heightRatio).roundToInt().coerceIn(minH, maxUsableHeight)

            val defaultX = bounds.insetEnd + marginPx
            val defaultY =
                if (bounds.isLandscape) {
                    maxOf(bounds.insetTop + dpPx(safeDensity, 20), dpPx(safeDensity, 80))
                } else {
                    bounds.insetTop + (bounds.usableHeight * 0.14f).roundToInt()
                }
            return clampGeometry(
                OverlayGeometry(x = defaultX, y = defaultY, width = width, height = height),
                bounds,
                safeDensity,
            )
        }

        internal fun clampGeometry(
            geometry: OverlayGeometry,
            bounds: OverlayDisplayBounds,
            density: Float,
        ): OverlayGeometry {
            val safeDensity = density.coerceAtLeast(0.5f)
            val maxUsableWidth = (bounds.usableWidth - dpPx(safeDensity, 8)).coerceAtLeast(1)
            val maxUsableHeight = (bounds.usableHeight - dpPx(safeDensity, 8)).coerceAtLeast(1)
            val minW = dpPx(safeDensity, if (bounds.isLandscape) LANDSCAPE_MIN_WIDTH_DP else PORTRAIT_MIN_WIDTH_DP).coerceAtMost(maxUsableWidth)
            val maxW =
                if (bounds.isLandscape) {
                    maxOf(dpPx(safeDensity, LANDSCAPE_MAX_WIDTH_DP), (bounds.usableWidth * 0.55f).roundToInt())
                        .coerceAtMost(maxUsableWidth)
                        .coerceAtLeast(minW)
                } else {
                    maxUsableWidth
                }
            val minH = dpPx(safeDensity, MIN_HEIGHT_DP).coerceAtMost(maxUsableHeight)
            val width = geometry.width.coerceIn(minW, maxW)
            val height = geometry.height.coerceIn(minH, maxUsableHeight)

            val minX = bounds.insetEnd
            val maxX = (bounds.screenWidth - bounds.insetStart - width).coerceAtLeast(minX)
            val minY = bounds.insetTop
            val maxY = (bounds.screenHeight - bounds.insetBottom - height).coerceAtLeast(minY)
            return OverlayGeometry(
                x = geometry.x.coerceIn(minX, maxX),
                y = geometry.y.coerceIn(minY, maxY),
                width = width,
                height = height,
            )
        }

        internal fun resizeOverlay(
            initial: OverlayGeometry,
            edge: OverlayResizeEdge,
            dx: Float,
            dy: Float,
            bounds: OverlayDisplayBounds,
            density: Float,
        ): OverlayGeometry {
            val safeDensity = density.coerceAtLeast(0.5f)
            val maxUsableWidth = (bounds.usableWidth - dpPx(safeDensity, 8)).coerceAtLeast(1)
            val maxUsableHeight = (bounds.usableHeight - dpPx(safeDensity, 8)).coerceAtLeast(1)
            val minW = dpPx(safeDensity, if (bounds.isLandscape) LANDSCAPE_MIN_WIDTH_DP else PORTRAIT_MIN_WIDTH_DP).coerceAtMost(maxUsableWidth)
            val maxW =
                if (bounds.isLandscape) {
                    maxOf(dpPx(safeDensity, LANDSCAPE_MAX_WIDTH_DP), (bounds.usableWidth * 0.65f).roundToInt())
                        .coerceAtMost(maxUsableWidth)
                        .coerceAtLeast(minW)
                } else {
                    maxUsableWidth
                }
            val minH = dpPx(safeDensity, MIN_HEIGHT_DP).coerceAtMost(maxUsableHeight)

            var targetWidth = initial.width
            var nextX = initial.x
            var targetHeight = initial.height

            when (edge) {
                OverlayResizeEdge.LEFT, OverlayResizeEdge.BOTTOM_LEFT -> {
                    // Right edge stays anchored at initial.x (Gravity.END); dragging left (dx < 0) widens.
                    val availableLeftWidth = (bounds.screenWidth - bounds.insetStart - initial.x).coerceAtLeast(minW)
                    targetWidth = (initial.width - dx).roundToInt().coerceIn(minW, minOf(maxW, availableLeftWidth))
                    nextX = initial.x
                }

                OverlayResizeEdge.RIGHT, OverlayResizeEdge.BOTTOM_RIGHT -> {
                    // Left edge stays anchored; dragging right (dx > 0) widens and pulls x closer to the right edge.
                    val leftEdge = bounds.screenWidth - initial.x - initial.width
                    val availableRightWidth = (bounds.screenWidth - bounds.insetEnd - leftEdge).coerceAtLeast(minW)
                    targetWidth = (initial.width + dx).roundToInt().coerceIn(minW, minOf(maxW, availableRightWidth))
                    nextX = initial.x - (targetWidth - initial.width)
                }

                OverlayResizeEdge.BOTTOM -> Unit
            }

            if (edge == OverlayResizeEdge.BOTTOM || edge == OverlayResizeEdge.BOTTOM_LEFT || edge == OverlayResizeEdge.BOTTOM_RIGHT) {
                val availableHeight = (bounds.screenHeight - bounds.insetBottom - initial.y).coerceAtLeast(minH)
                targetHeight = (initial.height + dy).roundToInt().coerceIn(minH, minOf(maxUsableHeight, availableHeight))
            }

            return clampGeometry(
                OverlayGeometry(x = nextX, y = initial.y, width = targetWidth, height = targetHeight),
                bounds,
                safeDensity,
            )
        }

        internal fun resizeFromBottomRight(
            initial: OverlayGeometry,
            dx: Float,
            dy: Float,
            bounds: OverlayDisplayBounds,
            density: Float,
        ): OverlayGeometry =
            resizeOverlay(
                initial = initial,
                edge = OverlayResizeEdge.BOTTOM_RIGHT,
                dx = dx,
                dy = dy,
                bounds = bounds,
                density = density,
            )

        internal fun backgroundColorForOpacity(opacityPercent: Int): Int {
            val clamped = opacityPercent.coerceIn(MIN_BG_OPACITY, MAX_BG_OPACITY)
            val alpha = (clamped * 255f / 100f).roundToInt().coerceIn(0, 255)
            return (alpha shl 24) or CARD_BASE_RGB
        }

        internal fun estimatePlaybackPositionMs(
            basePositionMs: Long,
            syncedAtMs: Long,
            nowMs: Long,
            playing: Boolean,
            rate: Float,
        ): Long {
            val base = basePositionMs.coerceAtLeast(0L)
            if (!playing || syncedAtMs <= 0L || rate <= 0f) return base
            val elapsed = (nowMs - syncedAtMs).coerceAtLeast(0L)
            return base + (elapsed * rate).roundToLong()
        }

        internal fun snapHorizontalMargin(
            x: Int,
            minX: Int,
            maxX: Int,
            edgeMarginPx: Int,
            snapThresholdPx: Int,
        ): Int {
            val safeMax = maxX.coerceAtLeast(minX)
            val clamped = x.coerceIn(minX, safeMax)
            if (safeMax - minX <= edgeMarginPx * 2) return clamped
            return when {
                clamped - minX <= snapThresholdPx -> minX + edgeMarginPx
                safeMax - clamped <= snapThresholdPx -> (safeMax - edgeMarginPx).coerceAtLeast(minX)
                else -> clamped
            }
        }

        fun readAppearance(context: Context): Pair<Int, Int> {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val font = prefs.getInt(PREF_FONT_SCALE, fontScalePercent).coerceIn(MIN_FONT_SCALE_PERCENT, MAX_FONT_SCALE_PERCENT)
            val opacity = prefs.getInt(PREF_BG_OPACITY, backgroundOpacity).coerceIn(MIN_BG_OPACITY, MAX_BG_OPACITY)
            fontScalePercent = font
            backgroundOpacity = opacity
            return font to opacity
        }

        fun configureAppearance(
            context: Context,
            fontScalePercent: Int? = null,
            backgroundOpacity: Int? = null,
        ) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val editor = prefs.edit()
            if (fontScalePercent != null) {
                val clampedFont = fontScalePercent.coerceIn(MIN_FONT_SCALE_PERCENT, MAX_FONT_SCALE_PERCENT)
                this.fontScalePercent = clampedFont
                editor.putInt(PREF_FONT_SCALE, clampedFont)
            }
            if (backgroundOpacity != null) {
                val clampedOpacity = backgroundOpacity.coerceIn(MIN_BG_OPACITY, MAX_BG_OPACITY)
                this.backgroundOpacity = clampedOpacity
                editor.putInt(PREF_BG_OPACITY, clampedOpacity)
            }
            editor.apply()
            mainHandler.post {
                instance?.applyAppearance()
            }
        }

        private fun isKeepAliveActive(context: Context): Boolean =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(PREF_KEEP_ALIVE_ACTIVE, false)

        private fun setKeepAliveActive(
            context: Context,
            active: Boolean,
        ) {
            context
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(PREF_KEEP_ALIVE_ACTIVE, active)
                .apply()
        }

        fun show(context: Context) {
            isVisible = true
            isHidden = false
            setKeepAliveActive(context, true)
            try {
                val intent = Intent(context, LyricsOverlayService::class.java).setAction(ACTION_SHOW)
                ContextCompat.startForegroundService(context, intent)
            } catch (error: Throwable) {
                isVisible = false
                isHidden = false
                setKeepAliveActive(context, false)
                LyricsOverlayBridge.emitState(visible = false, locked = isLocked, hidden = false)
                throw error
            }
        }

        fun hide(context: Context) {
            isVisible = false
            isHidden = false
            setKeepAliveActive(context, false)
            val running = instance
            if (running != null) {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    running.closeAndStop()
                } else {
                    mainHandler.post { running.closeAndStop() }
                }
            } else {
                LyricsOverlayBridge.emitState(visible = false, locked = isLocked, hidden = false)
                context.stopService(Intent(context, LyricsOverlayService::class.java))
            }
        }

        fun setLocked(
            context: Context,
            locked: Boolean,
        ) {
            // Do not allow locking while hidden so the collapsed restore badge always remains tappable.
            if (locked && isHidden) return
            isLocked = locked
            context
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(PREF_LOCKED, locked)
                .apply()
            mainHandler.post {
                instance?.applyLockState(locked)
                LyricsOverlayBridge.emitState(visible = isVisible, locked = isLocked, hidden = isHidden)
            }
        }

        fun setHidden(
            context: Context,
            hidden: Boolean,
        ): Boolean {
            if (!isVisible) return false
            // Hiding is explicitly disabled while locked.
            if (hidden && !canHideOverlay(isLocked)) return false
            isHidden = hidden
            val apply: () -> Unit = {
                instance?.applyHiddenState(hidden)
                LyricsOverlayBridge.emitState(visible = isVisible, locked = isLocked, hidden = isHidden)
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                apply()
            } else {
                mainHandler.post(apply)
            }
            return true
        }

        fun updateTrackMeta(
            title: String,
            artist: String,
            coverUrl: String?,
        ) {
            mainHandler.post {
                cachedTitle = title.ifBlank { "BiliMusic" }
                cachedArtist = artist
                cachedCoverUrl = coverUrl
                instance?.applyTrackMeta(cachedTitle, cachedArtist, cachedCoverUrl)
            }
        }

        internal fun updateLyrics(lines: List<OverlayLyricLine>) {
            mainHandler.post {
                cachedLines = lines
                instance?.applyLyrics(lines)
            }
        }

        fun syncPlaybackState(
            currentTimeMs: Long,
            isPlaying: Boolean,
            rate: Float = 1.0f,
        ) {
            mainHandler.post {
                syncedPositionMs = currentTimeMs.coerceAtLeast(0L)
                syncedAtElapsedMs = SystemClock.elapsedRealtime()
                cachedPlaying = isPlaying
                cachedRate = rate.coerceIn(0.25f, 4.0f)
                instance?.applyPlaybackState()
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager? = null
    private var rootFrame: FrameLayout? = null
    private var cardBackgroundDrawable: GradientDrawable? = null
    private var windowParams: WindowManager.LayoutParams? = null
    private var collapsedBadge: View? = null
    private var collapsedParams: WindowManager.LayoutParams? = null
    private var controlBar: LinearLayout? = null
    private val resizeHandleViews = mutableListOf<View>()
    private var playPauseButton: ImageButton? = null
    private var hideButton: ImageButton? = null
    private var lockButton: ImageButton? = null
    private var openAppButton: ImageButton? = null
    private var exitAppButton: ImageButton? = null
    private var coverImageView: ImageView? = null
    private var titleTextView: TextView? = null
    private var artistTextView: TextView? = null
    private var recyclerView: RecyclerView? = null
    private var emptyTextView: TextView? = null
    private var adapter: LyricsOverlayAdapter? = null
    private var loadedCoverUrl: String? = null
    private var coverTask: Future<*>? = null
    private var userScrollingUntilMs: Long = 0L
    private var lastLandscape: Boolean? = null

    private val tickRunnable =
        object : Runnable {
            override fun run() {
                if (!isVisible || isHidden) return
                updateActiveLyricLine(smooth = true)
                if (cachedPlaying) {
                    handler.postDelayed(this, TICK_INTERVAL_MS)
                }
            }
        }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        isLocked = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(PREF_LOCKED, false)
        readAppearance(this)
        ensureNotificationChannel()
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        // When Android restarts a START_STICKY service after LMK (intent == null),
        // only restore if the user had not explicitly closed or force-exited the app.
        if (intent == null && !isKeepAliveActive(this)) {
            closeAndStop()
            return START_NOT_STICKY
        }

        when (intent?.action) {
            ACTION_HIDE -> {
                closeAndStop()
                return START_NOT_STICKY
            }

            ACTION_FORCE_EXIT -> {
                forceExitApp()
                return START_NOT_STICKY
            }

            ACTION_KEEP_ALIVE -> {
                if (!isKeepAliveActive(this) || !Settings.canDrawOverlays(this)) {
                    closeAndStop()
                    return START_NOT_STICKY
                }
                runCatching { startOverlayForeground() }
                if (!isHidden && rootFrame == null) {
                    createOverlayWindow()
                }
                isVisible = rootFrame != null || collapsedBadge != null
                return if (isVisible) START_STICKY else START_NOT_STICKY
            }

            ACTION_HIDE_PANEL -> {
                setHidden(this, true)
                return START_STICKY
            }

            ACTION_SHOW_PANEL -> {
                setHidden(this, false)
                return START_STICKY
            }

            ACTION_UNLOCK -> {
                setLocked(this, false)
                if (!isVisible) {
                    closeAndStop()
                    return START_NOT_STICKY
                }
                return START_STICKY
            }

            ACTION_LOCK -> {
                setLocked(this, true)
                return START_STICKY
            }

            ACTION_TOGGLE_LOCK -> {
                setLocked(this, !isLocked)
                return START_STICKY
            }
        }

        if (!Settings.canDrawOverlays(this)) {
            Log.w(
                TAG,
                "Cannot start overlay without SYSTEM_ALERT_WINDOW. Run: adb shell appops set $packageName SYSTEM_ALERT_WINDOW allow",
            )
            closeAndStop()
            return START_NOT_STICKY
        }

        setKeepAliveActive(this, true)
        isHidden = false
        removeCollapsedBadge()
        val foregroundStarted =
            runCatching {
                startOverlayForeground()
            }.onFailure { error ->
                Log.e(TAG, "Failed to promote LyricsOverlayService to foreground", error)
            }.isSuccess
        if (!foregroundStarted) {
            closeAndStop()
            return START_NOT_STICKY
        }
        if (rootFrame == null) {
            createOverlayWindow()
        }
        if (rootFrame == null) {
            closeAndStop()
            return START_NOT_STICKY
        }
        isVisible = true
        applyTrackMeta(cachedTitle, cachedArtist, cachedCoverUrl)
        applyLyrics(cachedLines)
        applyPlaybackState()
        applyAppearance()
        applyLockState(isLocked)
        LyricsOverlayBridge.emitState(visible = true, locked = isLocked, hidden = false)
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // Car head-units often clear background tasks when launching navigation (e.g. Amap).
        // Re-assert foreground status if the user intentionally kept the overlay active.
        if (isKeepAliveActive(this) && Settings.canDrawOverlays(this)) {
            runCatching {
                startOverlayForeground()
                ContextCompat.startForegroundService(
                    applicationContext,
                    Intent(applicationContext, LyricsOverlayService::class.java).setAction(ACTION_KEEP_ALIVE),
                )
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_MODERATE) {
            coverCache.evictAll()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        handler.post { adaptWindowToDisplay() }
        handler.postDelayed({ adaptWindowToDisplay() }, 180L)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        coverTask?.cancel(true)
        coverTask = null
        removeCollapsedBadge()
        removeOverlayWindow()
        isVisible = false
        isHidden = false
        if (instance === this) instance = null
        LyricsOverlayBridge.emitState(visible = false, locked = isLocked, hidden = false)
        super.onDestroy()
    }

    private fun closeAndStop() {
        setKeepAliveActive(this, false)
        handler.removeCallbacks(tickRunnable)
        removeCollapsedBadge()
        removeOverlayWindow()
        isVisible = false
        isHidden = false
        LyricsOverlayBridge.emitState(visible = false, locked = isLocked, hidden = false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun bringAppToForeground() {
        val launch =
            packageManager.getLaunchIntentForPackage(packageName)?.apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP,
                )
            }
        if (launch != null) {
            runCatching { startActivity(launch) }
                .onFailure { error -> Log.w(TAG, "Failed to bring BiliMusic to foreground", error) }
        }
    }

    private fun forceExitApp() {
        setKeepAliveActive(this, false)
        handler.removeCallbacksAndMessages(null)
        coverTask?.cancel(true)
        coverTask = null
        removeCollapsedBadge()
        removeOverlayWindow()
        isVisible = false
        isHidden = false
        LyricsOverlayBridge.emitState(visible = false, locked = isLocked, hidden = false)
        runCatching { PlaybackService.instance?.control("stop", 0.0) }
        runCatching { stopService(Intent(this, PlaybackService::class.java)) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
        LyricsOverlayBridge.finishActivity()
        handler.postDelayed(
            {
                android.os.Process.killProcess(android.os.Process.myPid())
            },
            150L,
        )
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel =
            NotificationChannel(
                CHANNEL_ID,
                "车机悬浮歌词",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "保持悬浮歌词在导航与其他应用上方运行，并提供隐藏/显示与锁定解锁入口"
                setShowBadge(false)
            }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val launchIntent =
            packageManager.getLaunchIntentForPackage(packageName)?.apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP,
                )
            }
        val contentIntent =
            launchIntent?.let {
                PendingIntent.getActivity(
                    this,
                    10,
                    it,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            }
        val lockActionIntent =
            PendingIntent.getService(
                this,
                11,
                Intent(this, LyricsOverlayService::class.java).setAction(if (isLocked) ACTION_UNLOCK else ACTION_LOCK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val closeIntent =
            PendingIntent.getService(
                this,
                12,
                Intent(this, LyricsOverlayService::class.java).setAction(ACTION_HIDE),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val toggleVisibilityIntent =
            PendingIntent.getService(
                this,
                13,
                Intent(this, LyricsOverlayService::class.java).setAction(if (isHidden) ACTION_SHOW_PANEL else ACTION_HIDE_PANEL),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val statusText =
            when {
                isLocked -> "悬浮窗已锁定（触摸穿透中，不可隐藏），点击下方可解锁"
                isHidden -> "悬浮窗已隐藏，点击屏幕「词」悬浮标或下方可恢复显示"
                else -> "悬浮窗常驻运行中，可唤起主界面、缩放、隐藏或锁定穿透"
            }
        val builder =
            NotificationCompat
                .Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_music_notification)
                .setContentTitle(cachedTitle.ifBlank { "BiliMusic 悬浮歌词" })
                .setContentText(statusText)
                .setContentIntent(contentIntent)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
        if (!isLocked) {
            builder.addAction(
                if (isHidden) R.drawable.ic_overlay_show else R.drawable.ic_overlay_hide,
                if (isHidden) "显示悬浮窗" else "隐藏悬浮窗",
                toggleVisibilityIntent,
            )
        }
        if (!isHidden) {
            builder.addAction(
                if (isLocked) R.drawable.ic_overlay_unlock else R.drawable.ic_overlay_lock,
                if (isLocked) "解锁悬浮窗" else "锁定悬浮窗",
                lockActionIntent,
            )
        }
        builder.addAction(
            R.drawable.ic_overlay_close,
            "关闭悬浮窗",
            closeIntent,
        )
        return builder.build()
    }

    private fun startOverlayForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun refreshNotification() {
        if (!isVisible) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        runCatching { manager.notify(NOTIFICATION_ID, buildNotification()) }
    }

    private fun systemBarDimenPx(name: String): Int {
        val id = resources.getIdentifier(name, "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id).coerceAtLeast(0) else 0
    }

    private fun currentDisplayBounds(): OverlayDisplayBounds {
        val wm = windowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            val metrics = wm.currentWindowMetrics
            val bounds = metrics.bounds
            val insets =
                metrics.windowInsets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
                )
            if (bounds.width() > 0 && bounds.height() > 0) {
                return OverlayDisplayBounds(
                    screenWidth = bounds.width(),
                    screenHeight = bounds.height(),
                    insetStart = insets.left.coerceAtLeast(0),
                    insetTop = insets.top.coerceAtLeast(0),
                    insetEnd = insets.right.coerceAtLeast(0),
                    insetBottom = insets.bottom.coerceAtLeast(0),
                )
            }
        }
        // Android 8 / 9 / 10 (API 26–29) fallback without API 30+ WindowMetrics.
        val metrics = resources.displayMetrics
        var width = metrics.widthPixels
        var height = metrics.heightPixels
        if (wm != null) {
            @Suppress("DEPRECATION")
            val display = wm.defaultDisplay
            if (display != null) {
                val real = Point()
                @Suppress("DEPRECATION")
                display.getRealSize(real)
                if (real.x > 0 && real.y > 0) {
                    width = real.x
                    height = real.y
                }
            }
        }
        width = width.coerceAtLeast(dp(320))
        height = height.coerceAtLeast(dp(320))
        val statusBar = systemBarDimenPx("status_bar_height")
        val navBar = systemBarDimenPx("navigation_bar_height")
        val isLandscape = width > height
        return OverlayDisplayBounds(
            screenWidth = width,
            screenHeight = height,
            insetStart = 0,
            insetTop = statusBar,
            insetEnd = 0,
            insetBottom = if (isLandscape) navBar.coerceAtMost(height / 5) else navBar,
        )
    }

    private fun orientationPrefix(landscape: Boolean): String = if (landscape) "land" else "port"

    private fun loadGeometryForBounds(bounds: OverlayDisplayBounds): OverlayGeometry {
        val density = resources.displayMetrics.density
        val defaultGeometry = computeDefaultGeometry(bounds, density)
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val prefix = orientationPrefix(bounds.isLandscape)
        val xKey = "${prefix}_x"
        val yKey = "${prefix}_y"
        val wKey = "${prefix}_w"
        val hKey = "${prefix}_h"
        if (!prefs.contains(xKey) && !prefs.contains(wKey)) {
            return defaultGeometry
        }
        val saved =
            OverlayGeometry(
                x = prefs.getInt(xKey, defaultGeometry.x),
                y = prefs.getInt(yKey, defaultGeometry.y),
                width = prefs.getInt(wKey, defaultGeometry.width),
                height = prefs.getInt(hKey, defaultGeometry.height),
            )
        return clampGeometry(saved, bounds, density)
    }

    private fun saveGeometry(
        landscape: Boolean,
        geometry: OverlayGeometry,
    ) {
        val prefix = orientationPrefix(landscape)
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt("${prefix}_x", geometry.x)
            .putInt("${prefix}_y", geometry.y)
            .putInt("${prefix}_w", geometry.width)
            .putInt("${prefix}_h", geometry.height)
            .apply()
    }

    private fun createOverlayWindow() {
        val wm = windowManager ?: return
        val bounds = currentDisplayBounds()
        lastLandscape = bounds.isLandscape
        val geometry = loadGeometryForBounds(bounds)

        val windowType =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
        val flags =
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                (if (isLocked) WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else 0)

        val params =
            WindowManager
                .LayoutParams(
                    geometry.width,
                    geometry.height,
                    windowType,
                    flags,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.END
                    x = geometry.x
                    y = geometry.y
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    }
                }
        windowParams = params

        val cardBg =
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(20).toFloat()
                setColor(backgroundColorForOpacity(backgroundOpacity))
                setStroke(dp(1), 0x33FFFFFF)
            }
        cardBackgroundDrawable = cardBg

        val shell =
            FrameLayout(this).apply {
                elevation = dp(12).toFloat()
                background = cardBg
                clipToOutline = true
            }

        val card =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }

        val topBar = buildControlBar(params, wm, shell)
        controlBar = topBar
        card.addView(
            topBar,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        val trackBar = buildTrackInfoBar()
        card.addView(
            trackBar,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        val divider =
            View(this).apply {
                setBackgroundColor(0x1FFFFFFF)
            }
        card.addView(
            divider,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                marginStart = dp(14)
                marginEnd = dp(14)
            },
        )

        val lyricsContainer = buildLyricsContainer()
        card.addView(
            lyricsContainer,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )

        shell.addView(
            card,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )

        resizeHandleViews.clear()
        val handleVisibility = if (isLocked) View.GONE else View.VISIBLE

        fun addEdgeResizeStrip(
            edge: OverlayResizeEdge,
            layoutParams: FrameLayout.LayoutParams,
            pillWidthDp: Int,
            pillHeightDp: Int,
            pillGravity: Int,
            pillMarginStartDp: Int = 0,
            pillMarginEndDp: Int = 0,
            pillMarginBottomDp: Int = 0,
            description: String,
        ) {
            val strip =
                FrameLayout(this).apply {
                    contentDescription = description
                    visibility = handleVisibility
                    val pill =
                        View(this@LyricsOverlayService).apply {
                            background =
                                GradientDrawable().apply {
                                    shape = GradientDrawable.RECTANGLE
                                    cornerRadius = dp(2).toFloat()
                                    setColor(0x66DCE7F2)
                                }
                        }
                    addView(
                        pill,
                        FrameLayout
                            .LayoutParams(dp(pillWidthDp), dp(pillHeightDp), pillGravity)
                            .apply {
                                marginStart = dp(pillMarginStartDp)
                                marginEnd = dp(pillMarginEndDp)
                                bottomMargin = dp(pillMarginBottomDp)
                            },
                    )
                }
            attachResizeListener(strip, edge, params, wm, shell)
            resizeHandleViews.add(strip)
            shell.addView(strip, layoutParams)
        }

        // Left & right edge grips allow widening/narrowing from either side (critical when docked on the right).
        addEdgeResizeStrip(
            edge = OverlayResizeEdge.LEFT,
            layoutParams =
                FrameLayout
                    .LayoutParams(dp(20), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START)
                    .apply {
                        topMargin = dp(88)
                        bottomMargin = dp(38)
                    },
            pillWidthDp = 3,
            pillHeightDp = 34,
            pillGravity = Gravity.CENTER_VERTICAL or Gravity.START,
            pillMarginStartDp = 3,
            description = "拖动左边缘调整悬浮窗宽度",
        )
        addEdgeResizeStrip(
            edge = OverlayResizeEdge.RIGHT,
            layoutParams =
                FrameLayout
                    .LayoutParams(dp(20), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END)
                    .apply {
                        topMargin = dp(88)
                        bottomMargin = dp(38)
                    },
            pillWidthDp = 3,
            pillHeightDp = 34,
            pillGravity = Gravity.CENTER_VERTICAL or Gravity.END,
            pillMarginEndDp = 3,
            description = "拖动右边缘调整悬浮窗宽度",
        )
        addEdgeResizeStrip(
            edge = OverlayResizeEdge.BOTTOM,
            layoutParams =
                FrameLayout
                    .LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(20), Gravity.BOTTOM)
                    .apply {
                        marginStart = dp(40)
                        marginEnd = dp(40)
                    },
            pillWidthDp = 36,
            pillHeightDp = 3,
            pillGravity = Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM,
            pillMarginBottomDp = 4,
            description = "拖动底边缘调整悬浮窗高度",
        )

        val bottomLeftHandle =
            ImageView(this).apply {
                setImageResource(R.drawable.ic_overlay_resize_corner)
                scaleType = ImageView.ScaleType.FIT_CENTER
                scaleX = -1f
                setPadding(dp(10), dp(10), dp(6), dp(6))
                contentDescription = "拖动左下角调整悬浮窗大小"
                visibility = handleVisibility
            }
        attachResizeListener(bottomLeftHandle, OverlayResizeEdge.BOTTOM_LEFT, params, wm, shell)
        resizeHandleViews.add(bottomLeftHandle)
        shell.addView(
            bottomLeftHandle,
            FrameLayout.LayoutParams(dp(36), dp(36), Gravity.BOTTOM or Gravity.START),
        )

        val bottomRightHandle =
            ImageView(this).apply {
                setImageResource(R.drawable.ic_overlay_resize_corner)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(dp(10), dp(10), dp(6), dp(6))
                contentDescription = "拖动右下角调整悬浮窗大小"
                visibility = handleVisibility
            }
        attachResizeListener(bottomRightHandle, OverlayResizeEdge.BOTTOM_RIGHT, params, wm, shell)
        resizeHandleViews.add(bottomRightHandle)
        shell.addView(
            bottomRightHandle,
            FrameLayout.LayoutParams(dp(36), dp(36), Gravity.BOTTOM or Gravity.END),
        )

        runCatching {
            wm.addView(shell, params)
            rootFrame = shell
            updateAdaptiveFontScale(geometry.width)
        }.onFailure { error ->
            Log.e(TAG, "Failed to attach vertical lyrics overlay window", error)
            rootFrame = null
        }
    }

    private fun buildControlBar(
        params: WindowManager.LayoutParams,
        wm: WindowManager,
        shell: View,
    ): LinearLayout {
        val bar =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(8), dp(6), dp(4))
            }

        val dragZone =
            FrameLayout(this).apply {
                contentDescription = "拖动悬浮窗"
                val handlePill =
                    View(this@LyricsOverlayService).apply {
                        background =
                            GradientDrawable().apply {
                                shape = GradientDrawable.RECTANGLE
                                cornerRadius = dp(2).toFloat()
                                setColor(0x66DCE7F2)
                            }
                    }
                addView(
                    handlePill,
                    FrameLayout.LayoutParams(dp(26), dp(4), Gravity.CENTER_VERTICAL or Gravity.START),
                )
            }
        attachDragListener(dragZone, params, wm, shell)
        bar.addView(dragZone, LinearLayout.LayoutParams(0, dp(32), 1f))

        val prevButton =
            createToolbarButton(R.drawable.ic_widget_previous, "上一首") {
                LyricsOverlayBridge.dispatchControl("previous")
            }
        val playButton =
            createToolbarButton(R.drawable.ic_widget_play, "播放或暂停") {
                LyricsOverlayBridge.dispatchControl("toggle")
            }
        val nextButton =
            createToolbarButton(R.drawable.ic_widget_next, "下一首") {
                LyricsOverlayBridge.dispatchControl("next")
            }
        val hideBtn =
            createToolbarButton(R.drawable.ic_overlay_hide, "隐藏悬浮窗") {
                if (!isLocked) setHidden(this, true)
            }
        val lockBtn =
            createToolbarButton(R.drawable.ic_overlay_unlock, "锁定悬浮窗") {
                setLocked(this, !isLocked)
            }
        val closeButton =
            createToolbarButton(R.drawable.ic_overlay_close, "关闭悬浮窗") {
                closeAndStop()
            }

        playPauseButton = playButton
        hideButton = hideBtn
        lockButton = lockBtn
        bar.addView(prevButton)
        bar.addView(playButton)
        bar.addView(nextButton)
        bar.addView(hideBtn)
        bar.addView(lockBtn)
        bar.addView(closeButton)
        return bar
    }

    private fun createToolbarButton(
        iconRes: Int,
        description: String,
        onClick: () -> Unit,
    ): ImageButton {
        val width = dp(30)
        val height = dp(32)
        val pad = dp(6)
        return ImageButton(this).apply {
            layoutParams = LinearLayout.LayoutParams(width, height).apply { marginStart = dp(1) }
            setPadding(pad, pad, pad, pad)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.TRANSPARENT)
            setImageResource(iconRes)
            setColorFilter(0xFFEAF2F8.toInt())
            contentDescription = description
            setOnClickListener {
                if (!isLocked) onClick()
            }
        }
    }

    private fun attachDragListener(
        handle: View,
        params: WindowManager.LayoutParams,
        wm: WindowManager,
        shell: View,
    ) {
        val touchSlop = dp(6)
        var initialX = 0
        var initialY = 0
        var downX = 0f
        var downY = 0f
        var dragging = false

        handle.setOnTouchListener { _, event ->
            if (isLocked) return@setOnTouchListener false
            val bounds = currentDisplayBounds()
            val minX = bounds.insetEnd
            val maxX = (bounds.screenWidth - bounds.insetStart - params.width).coerceAtLeast(minX)
            val minY = bounds.insetTop
            val maxY = (bounds.screenHeight - bounds.insetBottom - params.height).coerceAtLeast(minY)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    downX = event.rawX
                    downY = event.rawY
                    dragging = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                    }
                    if (dragging) {
                        params.x = (initialX - dx).roundToInt().coerceIn(minX, maxX)
                        params.y = (initialY + dy).roundToInt().coerceIn(minY, maxY)
                        runCatching { wm.updateViewLayout(shell, params) }
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        val edgeMargin = dp(if (bounds.isLandscape) LANDSCAPE_EDGE_MARGIN_DP else PORTRAIT_EDGE_MARGIN_DP)
                        val snappedX =
                            snapHorizontalMargin(
                                x = params.x,
                                minX = minX,
                                maxX = maxX,
                                edgeMarginPx = edgeMargin,
                                snapThresholdPx = dp(EDGE_SNAP_THRESHOLD_DP),
                            )
                        params.x = snappedX.coerceIn(minX, maxX)
                        params.y = params.y.coerceIn(minY, maxY)
                        runCatching { wm.updateViewLayout(shell, params) }
                        saveGeometry(
                            bounds.isLandscape,
                            OverlayGeometry(params.x, params.y, params.width, params.height),
                        )
                    }
                    dragging = false
                    true
                }

                else -> false
            }
        }
    }

    private fun attachResizeListener(
        handle: View,
        edge: OverlayResizeEdge,
        params: WindowManager.LayoutParams,
        wm: WindowManager,
        shell: View,
    ) {
        var initial = OverlayGeometry(params.x, params.y, params.width, params.height)
        var downX = 0f
        var downY = 0f
        var resizing = false

        handle.setOnTouchListener { _, event ->
            if (isLocked) return@setOnTouchListener false
            val bounds = currentDisplayBounds()
            val density = resources.displayMetrics.density
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initial = OverlayGeometry(params.x, params.y, params.width, params.height)
                    downX = event.rawX
                    downY = event.rawY
                    resizing = true
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (!resizing) return@setOnTouchListener false
                    val next =
                        resizeOverlay(
                            initial = initial,
                            edge = edge,
                            dx = event.rawX - downX,
                            dy = event.rawY - downY,
                            bounds = bounds,
                            density = density,
                        )
                    if (next.x != params.x || next.y != params.y || next.width != params.width || next.height != params.height) {
                        params.x = next.x
                        params.y = next.y
                        params.width = next.width
                        params.height = next.height
                        runCatching { wm.updateViewLayout(shell, params) }
                        updateAdaptiveFontScale(next.width)
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (resizing) {
                        val clamped =
                            clampGeometry(
                                OverlayGeometry(params.x, params.y, params.width, params.height),
                                bounds,
                                density,
                            )
                        params.x = clamped.x
                        params.y = clamped.y
                        params.width = clamped.width
                        params.height = clamped.height
                        runCatching { wm.updateViewLayout(shell, params) }
                        updateAdaptiveFontScale(clamped.width)
                        saveGeometry(bounds.isLandscape, clamped)
                    }
                    resizing = false
                    true
                }

                else -> false
            }
        }
    }

    private fun buildTrackInfoBar(): LinearLayout {
        val row =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(4), dp(8), dp(10))
            }

        val coverSize = dp(40)
        val coverRadius = dp(8).toFloat()
        val cover =
            ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(coverSize, coverSize)
                scaleType = ImageView.ScaleType.CENTER_CROP
                setImageResource(R.drawable.ic_widget_cover_placeholder)
                contentDescription = "点击打开 BiliMusic"
                outlineProvider =
                    object : ViewOutlineProvider() {
                        override fun getOutline(
                            view: View,
                            outline: Outline,
                        ) {
                            outline.setRoundRect(0, 0, view.width, view.height, coverRadius)
                        }
                    }
                clipToOutline = true
                setOnClickListener {
                    if (!isLocked) bringAppToForeground()
                }
            }
        coverImageView = cover
        row.addView(cover)

        val metaColumn =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams =
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(10)
                        marginEnd = dp(4)
                    }
            }

        val shadowRadius = dp(2).toFloat()
        val shadowDy = dp(1).toFloat()
        val titleView =
            TextView(this).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(0xFFF4F8FC.toInt())
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setShadowLayer(shadowRadius, 0f, shadowDy, 0xCC000000.toInt())
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.MARQUEE
                marqueeRepeatLimit = -1
                isSelected = true
                text = cachedTitle
            }
        val artistView =
            TextView(this).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(0xFFC5D5E4.toInt())
                setShadowLayer(shadowRadius, 0f, shadowDy, 0xBB000000.toInt())
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
                text = cachedArtist.ifBlank { "BiliMusic" }
                layoutParams =
                    LinearLayout
                        .LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply {
                            topMargin = dp(2)
                        }
            }
        titleTextView = titleView
        artistTextView = artistView
        metaColumn.addView(titleView)
        metaColumn.addView(artistView)
        row.addView(metaColumn)

        val openAppBtn =
            createToolbarButton(R.drawable.ic_overlay_open_app, "打开 BiliMusic") {
                bringAppToForeground()
            }.apply {
                setColorFilter(0xFF7AF2E4.toInt())
            }
        val exitAppBtn =
            createToolbarButton(R.drawable.ic_overlay_exit_app, "强制退出 BiliMusic") {
                forceExitApp()
            }.apply {
                setColorFilter(0xFFFF8585.toInt())
            }
        openAppButton = openAppBtn
        exitAppButton = exitAppBtn
        row.addView(openAppBtn)
        row.addView(exitAppBtn)
        return row
    }

    /**
     * Draws vertical fading edges at the RecyclerView's outer top/bottom bounds rather than
     * inside its vertical centering padding (which would otherwise fade out the middle lines).
     */
    private class EdgeFadeRecyclerView(
        context: Context,
    ) : RecyclerView(context) {
        override fun isPaddingOffsetRequired(): Boolean = true

        override fun getTopPaddingOffset(): Int = -paddingTop

        override fun getBottomPaddingOffset(): Int = paddingBottom
    }

    private fun buildLyricsContainer(): FrameLayout {
        val host = FrameLayout(this)
        val lyricAdapter =
            LyricsOverlayAdapter { line ->
                if (isLocked) return@LyricsOverlayAdapter
                userScrollingUntilMs = 0L
                syncedPositionMs = line.timeMs
                syncedAtElapsedMs = SystemClock.elapsedRealtime()
                updateActiveLyricLine(smooth = true)
                LyricsOverlayBridge.dispatchSeek(line.timeMs)
            }
        adapter = lyricAdapter

        val list =
            EdgeFadeRecyclerView(this).apply {
                layoutManager = LinearLayoutManager(this@LyricsOverlayService)
                adapter = lyricAdapter
                clipToPadding = false
                overScrollMode = View.OVER_SCROLL_NEVER
                isVerticalFadingEdgeEnabled = true
                setFadingEdgeLength(dp(36))
                itemAnimator = null
                addOnScrollListener(
                    object : RecyclerView.OnScrollListener() {
                        override fun onScrollStateChanged(
                            recyclerView: RecyclerView,
                            newState: Int,
                        ) {
                            if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                                userScrollingUntilMs = SystemClock.elapsedRealtime() + USER_SCROLL_HOLD_MS
                            }
                        }
                    },
                )
                addOnLayoutChangeListener { view, _, top, _, bottom, _, oldTop, _, oldBottom ->
                    val height = bottom - top
                    if (height > 0 && height != oldBottom - oldTop) {
                        val verticalPad = (height / 2 - dp(28)).coerceAtLeast(dp(24))
                        if (view.paddingTop != verticalPad || view.paddingBottom != verticalPad) {
                            view.setPadding(0, verticalPad, 0, verticalPad)
                        }
                    }
                }
            }
        recyclerView = list
        host.addView(list, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val empty =
            TextView(this).apply {
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(0xFFC5D5E4.toInt())
                setShadowLayer(dp(2).toFloat(), 0f, dp(1).toFloat(), 0xBB000000.toInt())
                text = "暂无歌词"
            }
        emptyTextView = empty
        host.addView(empty, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        return host
    }

    private fun applyAppearance() {
        val bgColor = backgroundColorForOpacity(backgroundOpacity)
        cardBackgroundDrawable?.setColor(bgColor)
        val widthPx = windowParams?.width ?: dp(300)
        updateAdaptiveFontScale(widthPx)
    }

    private fun updateAdaptiveFontScale(widthPx: Int) {
        val density = resources.displayMetrics.density.coerceAtLeast(0.5f)
        val widthDp = widthPx / density
        val scale = computeAdaptiveOverlayFontScale(widthDp, fontScalePercent)
        adapter?.updateFontScale(scale)
    }

    private fun applyTrackMeta(
        title: String,
        artist: String,
        coverUrl: String?,
    ) {
        titleTextView?.text = title.ifBlank { "BiliMusic" }
        artistTextView?.text = artist.ifBlank { "BiliMusic" }
        refreshNotification()
        loadCover(coverUrl)
    }

    private fun loadCover(url: String?) {
        val target = coverImageView ?: return
        if (url.isNullOrBlank()) {
            loadedCoverUrl = null
            coverTask?.cancel(true)
            target.setImageResource(R.drawable.ic_widget_cover_placeholder)
            return
        }
        if (url == loadedCoverUrl) return
        loadedCoverUrl = url
        coverCache.get(url)?.let { cached ->
            target.setImageBitmap(cached)
            return
        }
        target.setImageResource(R.drawable.ic_widget_cover_placeholder)
        coverTask?.cancel(true)
        coverTask =
            coverExecutor.submit {
                val bitmap = fetchCoverBitmap(url)
                if (bitmap != null) coverCache.put(url, bitmap)
                handler.post {
                    if (loadedCoverUrl != url) return@post
                    val view = coverImageView ?: return@post
                    if (bitmap != null) {
                        view.setImageBitmap(bitmap)
                    } else {
                        view.setImageResource(R.drawable.ic_widget_cover_placeholder)
                    }
                }
            }
    }

    private fun fetchCoverBitmap(value: String): Bitmap? =
        runCatching {
            val parsed = URL(value)
            require(parsed.protocol == "https" || parsed.protocol == "http")
            val connection = parsed.openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 5_000
                connection.readTimeout = 5_000
                connection.setRequestProperty("Referer", "https://www.bilibili.com/")
                connection.setRequestProperty("User-Agent", "Mozilla/5.0 BiliMusic/Android")
                require(connection.responseCode in 200..299)
                val bytes =
                    connection.inputStream.use { input ->
                        val output = ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        while (true) {
                            if (Thread.currentThread().isInterrupted) return null
                            val count = input.read(buffer)
                            if (count < 0) break
                            require(output.size() + count <= 4 * 1024 * 1024)
                            output.write(buffer, 0, count)
                        }
                        output.toByteArray()
                    }
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
                var sample = 1
                while (maxDim / sample > 192) sample *= 2
                BitmapFactory.decodeByteArray(
                    bytes,
                    0,
                    bytes.size,
                    BitmapFactory.Options().apply { inSampleSize = sample },
                )
            } finally {
                connection.disconnect()
            }
        }.getOrNull()

    private fun applyLyrics(lines: List<OverlayLyricLine>) {
        adapter?.submitLines(lines)
        val hasLines = lines.isNotEmpty()
        recyclerView?.visibility = if (hasLines) View.VISIBLE else View.GONE
        emptyTextView?.visibility = if (hasLines) View.GONE else View.VISIBLE
        if (hasLines) {
            userScrollingUntilMs = 0L
            updateActiveLyricLine(smooth = false)
        }
    }

    private fun applyPlaybackState() {
        playPauseButton?.setImageResource(if (cachedPlaying) R.drawable.ic_widget_pause else R.drawable.ic_widget_play)
        handler.removeCallbacks(tickRunnable)
        if (!isVisible || isHidden) return
        updateActiveLyricLine(smooth = true)
        if (cachedPlaying) {
            handler.postDelayed(tickRunnable, TICK_INTERVAL_MS)
        }
    }

    private fun updateActiveLyricLine(smooth: Boolean) {
        val currentAdapter = adapter ?: return
        if (cachedLines.isEmpty()) return
        val estimatedMs =
            estimatePlaybackPositionMs(
                basePositionMs = syncedPositionMs,
                syncedAtMs = syncedAtElapsedMs,
                nowMs = SystemClock.elapsedRealtime(),
                playing = cachedPlaying,
                rate = cachedRate,
            )
        val targetIndex = findActiveOverlayLyricIndex(cachedLines, estimatedMs)
        val allowScroll = SystemClock.elapsedRealtime() >= userScrollingUntilMs
        currentAdapter.updateActiveIndex(
            nextIndex = targetIndex,
            recyclerView = if (allowScroll) recyclerView else null,
            smooth = smooth,
        )
    }

    private fun applyHiddenState(hidden: Boolean) {
        if (hidden) {
            if (!canHideOverlay(isLocked)) {
                isHidden = false
                return
            }
            handler.removeCallbacks(tickRunnable)
            removeOverlayWindow()
            createCollapsedBadge()
            refreshNotification()
        } else {
            removeCollapsedBadge()
            if (rootFrame == null) {
                createOverlayWindow()
            }
            if (rootFrame == null) {
                closeAndStop()
                return
            }
            applyTrackMeta(cachedTitle, cachedArtist, cachedCoverUrl)
            applyLyrics(cachedLines)
            applyPlaybackState()
            applyAppearance()
            applyLockState(isLocked)
            refreshNotification()
        }
    }

    private fun createCollapsedBadge() {
        val wm = windowManager ?: return
        if (collapsedBadge != null) return
        val bounds = currentDisplayBounds()
        val badgeSize = dp(44)
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val prefix = orientationPrefix(bounds.isLandscape)
        val edgeMargin = dp(if (bounds.isLandscape) LANDSCAPE_EDGE_MARGIN_DP else PORTRAIT_EDGE_MARGIN_DP)
        val defaultX = bounds.insetEnd + edgeMargin
        val defaultY =
            prefs.getInt("${prefix}_y", bounds.insetTop + (bounds.usableHeight * 0.2f).roundToInt())
        val minX = bounds.insetEnd
        val maxX = (bounds.screenWidth - bounds.insetStart - badgeSize).coerceAtLeast(minX)
        val minY = bounds.insetTop
        val maxY = (bounds.screenHeight - bounds.insetBottom - badgeSize).coerceAtLeast(minY)
        val startX = prefs.getInt("${prefix}_badge_x", defaultX).coerceIn(minX, maxX)
        val startY = prefs.getInt("${prefix}_badge_y", defaultY).coerceIn(minY, maxY)

        val windowType =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
        val params =
            WindowManager
                .LayoutParams(
                    badgeSize,
                    badgeSize,
                    windowType,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.END
                    x = startX
                    y = startY
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    }
                }

        val badgeBg =
            GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xD90E1621.toInt())
                setStroke(dp(1), 0xAA7AF2E4.toInt())
            }
        val badge =
            TextView(this).apply {
                text = "词"
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(0xFF7AF2E4.toInt())
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setShadowLayer(dp(2).toFloat(), 0f, dp(1).toFloat(), 0xCC000000.toInt())
                background = badgeBg
                elevation = dp(10).toFloat()
                contentDescription = "显示悬浮歌词"
            }

        val touchSlop = dp(6)
        var initialX = 0
        var initialY = 0
        var downX = 0f
        var downY = 0f
        var dragging = false
        badge.setOnTouchListener { _, event ->
            val currentBounds = currentDisplayBounds()
            val curMinX = currentBounds.insetEnd
            val curMaxX = (currentBounds.screenWidth - currentBounds.insetStart - badgeSize).coerceAtLeast(curMinX)
            val curMinY = currentBounds.insetTop
            val curMaxY = (currentBounds.screenHeight - currentBounds.insetBottom - badgeSize).coerceAtLeast(curMinY)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    downX = event.rawX
                    downY = event.rawY
                    dragging = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                    }
                    if (dragging) {
                        params.x = (initialX - dx).roundToInt().coerceIn(curMinX, curMaxX)
                        params.y = (initialY + dy).roundToInt().coerceIn(curMinY, curMaxY)
                        runCatching { wm.updateViewLayout(badge, params) }
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        val margin = dp(if (currentBounds.isLandscape) LANDSCAPE_EDGE_MARGIN_DP else PORTRAIT_EDGE_MARGIN_DP)
                        val midX = (curMinX + curMaxX) / 2
                        params.x = if (params.x <= midX) (curMinX + margin).coerceAtMost(curMaxX) else (curMaxX - margin).coerceAtLeast(curMinX)
                        params.y = params.y.coerceIn(curMinY, curMaxY)
                        runCatching { wm.updateViewLayout(badge, params) }
                        val curPrefix = orientationPrefix(currentBounds.isLandscape)
                        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                            .edit()
                            .putInt("${curPrefix}_badge_x", params.x)
                            .putInt("${curPrefix}_badge_y", params.y)
                            .apply()
                    } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                        setHidden(this, false)
                    }
                    dragging = false
                    true
                }

                else -> false
            }
        }

        runCatching {
            wm.addView(badge, params)
            collapsedBadge = badge
            collapsedParams = params
        }.onFailure { error ->
            Log.e(TAG, "Failed to attach collapsed lyrics restore badge", error)
            collapsedBadge = null
            collapsedParams = null
        }
    }

    private fun removeCollapsedBadge() {
        val badge = collapsedBadge
        val wm = windowManager
        if (badge != null && wm != null) {
            runCatching { wm.removeView(badge) }
        }
        collapsedBadge = null
        collapsedParams = null
    }

    private fun applyLockState(locked: Boolean) {
        val params = windowParams
        val root = rootFrame
        val wm = windowManager
        if (params != null && root != null && wm != null) {
            val hadFlag = (params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0
            if (hadFlag != locked) {
                params.flags =
                    if (locked) {
                        params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    } else {
                        params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                    }
                runCatching { wm.updateViewLayout(root, params) }
            }
        }
        lockButton?.setImageResource(if (locked) R.drawable.ic_overlay_lock else R.drawable.ic_overlay_unlock)
        lockButton?.contentDescription = if (locked) "已锁定触摸穿透" else "锁定悬浮窗"
        hideButton?.isEnabled = !locked
        hideButton?.alpha = if (locked) 0.28f else 1f
        hideButton?.contentDescription = if (locked) "已锁定，不可隐藏悬浮窗" else "隐藏悬浮窗"
        openAppButton?.isEnabled = !locked
        openAppButton?.alpha = if (locked) 0.28f else 1f
        exitAppButton?.isEnabled = !locked
        exitAppButton?.alpha = if (locked) 0.28f else 1f
        controlBar?.alpha = if (locked) 0.35f else 1f
        val handleVisibility = if (locked) View.GONE else View.VISIBLE
        resizeHandleViews.forEach { it.visibility = handleVisibility }
        refreshNotification()
    }

    private fun adaptWindowToDisplay() {
        val wm = windowManager ?: return
        val bounds = currentDisplayBounds()
        val density = resources.displayMetrics.density
        val orientationChanged = lastLandscape != null && lastLandscape != bounds.isLandscape
        lastLandscape = bounds.isLandscape

        val badge = collapsedBadge
        val badgeParams = collapsedParams
        if (badge != null && badgeParams != null) {
            val size = badgeParams.width.coerceAtLeast(dp(44))
            val minX = bounds.insetEnd
            val maxX = (bounds.screenWidth - bounds.insetStart - size).coerceAtLeast(minX)
            val minY = bounds.insetTop
            val maxY = (bounds.screenHeight - bounds.insetBottom - size).coerceAtLeast(minY)
            val clampedX = badgeParams.x.coerceIn(minX, maxX)
            val clampedY = badgeParams.y.coerceIn(minY, maxY)
            if (badgeParams.x != clampedX || badgeParams.y != clampedY) {
                badgeParams.x = clampedX
                badgeParams.y = clampedY
                runCatching { wm.updateViewLayout(badge, badgeParams) }
            }
        }

        val params = windowParams ?: return
        val root = rootFrame ?: return
        val target =
            if (orientationChanged) {
                loadGeometryForBounds(bounds)
            } else {
                clampGeometry(
                    OverlayGeometry(params.x, params.y, params.width, params.height),
                    bounds,
                    density,
                )
            }
        if (params.x != target.x || params.y != target.y || params.width != target.width || params.height != target.height) {
            params.x = target.x
            params.y = target.y
            params.width = target.width
            params.height = target.height
            runCatching { wm.updateViewLayout(root, params) }
            updateAdaptiveFontScale(target.width)
        }
    }

    private fun removeOverlayWindow() {
        val root = rootFrame
        val wm = windowManager
        if (root != null && wm != null) {
            runCatching { wm.removeView(root) }
        }
        rootFrame = null
        cardBackgroundDrawable = null
        windowParams = null
        controlBar = null
        resizeHandleViews.clear()
        playPauseButton = null
        hideButton = null
        lockButton = null
        openAppButton = null
        exitAppButton = null
        coverImageView = null
        titleTextView = null
        artistTextView = null
        recyclerView = null
        emptyTextView = null
        adapter = null
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()
}
