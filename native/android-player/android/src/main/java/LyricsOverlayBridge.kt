package app.bilimusic.player

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.util.Log
import app.tauri.plugin.JSObject
import org.json.JSONObject
import kotlin.math.roundToLong

internal object LyricsOverlayBridge {
    private const val TAG = "BiliMusicCarOverlay"

    @Volatile
    var listener: ((JSObject) -> Unit)? = null

    @Volatile
    var activityFinisher: (() -> Unit)? = null

    internal fun finishActivity() {
        runCatching { activityFinisher?.invoke() }
    }

    fun command(
        context: Context,
        raw: String,
    ): JSONObject {
        require(raw.length <= 16 * 1024 * 1024)
        val args = JSONObject(raw)
        val appContext = context.applicationContext
        when (args.optString("action")) {
            "showOverlay" -> {
                if (!Settings.canDrawOverlays(appContext)) {
                    val adbCmd = "adb shell appops set ${appContext.packageName} SYSTEM_ALERT_WINDOW allow"
                    Log.w(TAG, "SYSTEM_ALERT_WINDOW not granted. Grant via Settings or run: $adbCmd")
                    if (args.optBoolean("requestPermission", true)) {
                        runCatching {
                            context.startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:${appContext.packageName}"),
                                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                        }.onFailure { error ->
                            Log.w(TAG, "Failed to open overlay permission settings; fallback ADB: $adbCmd", error)
                        }
                    }
                    return status(appContext).put(
                        "reason",
                        "请先授予悬浮窗权限后再开启（车机无权限页时可使用 ADB：$adbCmd）",
                    )
                }
                LyricsOverlayService.show(appContext)
            }

            "hideOverlay" -> {
                LyricsOverlayService.hide(appContext)
            }

            "setOverlayLocked" -> {
                LyricsOverlayService.setLocked(appContext, args.optBoolean("locked", false))
            }

            "setOverlayHidden" -> {
                val wantHidden = args.optBoolean("hidden", false)
                if (wantHidden && !LyricsOverlayService.canHideOverlay(LyricsOverlayService.isLocked)) {
                    return status(appContext).put("reason", "悬浮窗已锁定，请先解锁后再隐藏")
                }
                LyricsOverlayService.setHidden(appContext, wantHidden)
            }

            "configureOverlay" -> {
                val fontScalePercent = if (args.has("fontScalePercent")) args.optInt("fontScalePercent", 100) else null
                val backgroundOpacity = if (args.has("backgroundOpacity")) args.optInt("backgroundOpacity", 85) else null
                LyricsOverlayService.configureAppearance(
                    context = appContext,
                    fontScalePercent = fontScalePercent,
                    backgroundOpacity = backgroundOpacity,
                )
            }

            "updateTrackMeta" -> {
                LyricsOverlayService.updateTrackMeta(
                    title = args.optString("title", ""),
                    artist = args.optString("artist", ""),
                    coverUrl = args.optString("coverUrl", "").takeIf { it.isNotBlank() },
                )
            }

            "updateLyrics" -> {
                val lines = parseOverlayLyrics(args.optJSONArray("lines"))
                LyricsOverlayService.updateLyrics(lines)
            }

            "syncPlaybackState" -> {
                val currentTimeMs =
                    args
                        .optDouble("currentTimeMs", 0.0)
                        .takeIf { it.isFinite() }
                        ?.roundToLong()
                        ?.coerceAtLeast(0L) ?: 0L
                val isPlaying = args.optBoolean("isPlaying", false)
                val rate =
                    args
                        .optDouble("rate", 1.0)
                        .takeIf { it.isFinite() && it > 0.0 }
                        ?.toFloat()
                        ?.coerceIn(0.25f, 4.0f) ?: 1.0f
                LyricsOverlayService.syncPlaybackState(currentTimeMs, isPlaying, rate)
            }

            "status" -> Unit
        }
        return status(appContext)
    }

    fun status(context: Context): JSONObject {
        val appearance = LyricsOverlayService.readAppearance(context)
        return JSONObject()
            .put("supported", true)
            .put("visible", LyricsOverlayService.isVisible)
            .put("locked", LyricsOverlayService.isLocked)
            .put("hidden", LyricsOverlayService.isHidden)
            .put("permissionRequired", !Settings.canDrawOverlays(context))
            .put("fontScalePercent", appearance.first)
            .put("backgroundOpacity", appearance.second)
    }

    internal fun emitState(
        visible: Boolean,
        locked: Boolean,
        hidden: Boolean = false,
    ) {
        listener?.invoke(
            JSObject()
                .put("action", "state")
                .put("visible", visible)
                .put("locked", locked)
                .put("hidden", hidden),
        )
    }

    internal fun dispatchControl(action: String) {
        val service = PlaybackService.instance
        if (service != null && service.handleWidgetAction(action)) {
            return
        }
        listener?.invoke(JSObject().put("action", action))
    }

    internal fun dispatchSeek(positionMs: Long) {
        val targetMs = positionMs.coerceAtLeast(0L)
        val currentListener = listener
        if (currentListener != null) {
            currentListener.invoke(
                JSObject()
                    .put("action", "seek")
                    .put("positionMs", targetMs),
            )
            return
        }
        PlaybackService.instance?.control("seek", targetMs / 1000.0)
    }
}
