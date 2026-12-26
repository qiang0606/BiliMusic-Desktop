package app.bilimusic.player

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricsOverlayTest {
    @Test
    fun parseOverlayLyricsFiltersBlankLinesAndPreservesTranslation() {
        val raw =
            JSONArray()
                .put(JSONObject().put("timeMs", 1200).put("text", "  起风了 ").put("translation", " The wind rises "))
                .put(JSONObject().put("timeMs", 2400).put("text", "   "))
                .put(JSONObject().put("timeMs", 3600).put("text", "慢慢听"))
        val parsed = parseOverlayLyrics(raw)
        assertEquals(2, parsed.size)
        assertEquals(OverlayLyricLine(1200L, "起风了", "The wind rises"), parsed[0])
        assertEquals(OverlayLyricLine(3600L, "慢慢听", null), parsed[1])
    }

    @Test
    fun findActiveOverlayLyricIndexTracksPlaybackTime() {
        val lines =
            listOf(
                OverlayLyricLine(1000L, "line 1"),
                OverlayLyricLine(5000L, "line 2"),
                OverlayLyricLine(9000L, "line 3"),
            )
        assertEquals(-1, findActiveOverlayLyricIndex(lines, 500L))
        assertEquals(0, findActiveOverlayLyricIndex(lines, 1000L))
        assertEquals(0, findActiveOverlayLyricIndex(lines, 4999L))
        assertEquals(1, findActiveOverlayLyricIndex(lines, 5000L))
        assertEquals(2, findActiveOverlayLyricIndex(lines, 15000L))
    }

    @Test
    fun estimatePlaybackPositionAdvancesOnlyWhenPlaying() {
        assertEquals(
            12_500L,
            LyricsOverlayService.estimatePlaybackPositionMs(
                basePositionMs = 10_000L,
                syncedAtMs = 1_000L,
                nowMs = 3_000L,
                playing = true,
                rate = 1.25f,
            ),
        )
        assertEquals(
            10_000L,
            LyricsOverlayService.estimatePlaybackPositionMs(
                basePositionMs = 10_000L,
                syncedAtMs = 1_000L,
                nowMs = 3_000L,
                playing = false,
                rate = 1.0f,
            ),
        )
    }

    @Test
    fun computeDefaultGeometryAdaptsToLandscapeCarAndPortraitPhoneScreens() {
        // 1920x720 car head-unit at 1.5x density (1280x480dp) with status + dock insets.
        val carBounds =
            OverlayDisplayBounds(
                screenWidth = 1920,
                screenHeight = 720,
                insetStart = 0,
                insetTop = 48,
                insetEnd = 0,
                insetBottom = 72,
            )
        val car = LyricsOverlayService.computeDefaultGeometry(carBounds, density = 1.5f)
        // Usable width 1920 * 0.22 = 422px (281dp, within 240dp..380dp)
        assertEquals(422, car.width)
        // Usable height 600 * 0.68 = 408px
        assertEquals(408, car.height)
        assertEquals(30, car.x)

        // 1080x2400 phone at 3.0x density (360x800dp).
        val phoneBounds =
            OverlayDisplayBounds(
                screenWidth = 1080,
                screenHeight = 2400,
                insetStart = 0,
                insetTop = 96,
                insetEnd = 0,
                insetBottom = 144,
            )
        val phone = LyricsOverlayService.computeDefaultGeometry(phoneBounds, density = 3.0f)
        // Usable width 1080 * 0.72 = 778px; usable height 2160 * 0.40 = 864px
        assertEquals(778, phone.width)
        assertEquals(864, phone.height)
        assertTrue(phone.y >= phoneBounds.insetTop)
    }

    @Test
    fun resizeFromBottomRightKeepsTopLeftAnchoredAndClampsWithinScreenBounds() {
        val bounds =
            OverlayDisplayBounds(
                screenWidth = 1280,
                screenHeight = 720,
                insetStart = 0,
                insetTop = 36,
                insetEnd = 0,
                insetBottom = 48,
            )
        val initial = OverlayGeometry(x = 120, y = 80, width = 300, height = 400)
        val grown = LyricsOverlayService.resizeFromBottomRight(initial, dx = 60f, dy = 50f, bounds = bounds, density = 1.0f)
        assertEquals(360, grown.width)
        assertEquals(450, grown.height)
        // Top-left stayed at screenWidth - x - width = 1280 - 120 - 300 = 860
        assertEquals(860, bounds.screenWidth - grown.x - grown.width)
        assertEquals(80, grown.y)

        // Left-edge drag leftward (dx = -80) widens while keeping right edge x anchored at 120
        val leftGrown =
            LyricsOverlayService.resizeOverlay(
                initial = initial,
                edge = OverlayResizeEdge.LEFT,
                dx = -80f,
                dy = 0f,
                bounds = bounds,
                density = 1.0f,
            )
        assertEquals(380, leftGrown.width)
        assertEquals(120, leftGrown.x)
        assertEquals(400, leftGrown.height)

        // Right-edge drag rightward (dx = +50) widens while keeping left edge anchored at 860
        val rightGrown =
            LyricsOverlayService.resizeOverlay(
                initial = initial,
                edge = OverlayResizeEdge.RIGHT,
                dx = 50f,
                dy = 0f,
                bounds = bounds,
                density = 1.0f,
            )
        assertEquals(350, rightGrown.width)
        assertEquals(70, rightGrown.x)
        assertEquals(860, bounds.screenWidth - rightGrown.x - rightGrown.width)

        // Bottom-left drag expands both leftward and downward while keeping x anchored
        val bottomLeftGrown =
            LyricsOverlayService.resizeOverlay(
                initial = initial,
                edge = OverlayResizeEdge.BOTTOM_LEFT,
                dx = -60f,
                dy = 70f,
                bounds = bounds,
                density = 1.0f,
            )
        assertEquals(360, bottomLeftGrown.width)
        assertEquals(470, bottomLeftGrown.height)
        assertEquals(120, bottomLeftGrown.x)
    }

    @Test
    fun snapHorizontalMarginSnapsNearEitherEdgeAndKeepsMiddleFree() {
        assertEquals(20, LyricsOverlayService.snapHorizontalMargin(x = 30, minX = 0, maxX = 1000, edgeMarginPx = 20, snapThresholdPx = 48))
        assertEquals(980, LyricsOverlayService.snapHorizontalMargin(x = 970, minX = 0, maxX = 1000, edgeMarginPx = 20, snapThresholdPx = 48))
        assertEquals(420, LyricsOverlayService.snapHorizontalMargin(x = 420, minX = 0, maxX = 1000, edgeMarginPx = 20, snapThresholdPx = 48))
    }

    @Test
    fun adaptiveFontScaleRespondsToWindowWidthAndUserSlider() {
        assertEquals(1.0f, computeAdaptiveOverlayFontScale(300f, 100), 0.01f)
        assertTrue(computeAdaptiveOverlayFontScale(360f, 100) > computeAdaptiveOverlayFontScale(240f, 100))
        assertTrue(computeAdaptiveOverlayFontScale(300f, 130) > computeAdaptiveOverlayFontScale(300f, 80))
    }

    @Test
    fun hidingOverlayIsDisabledWhileLocked() {
        assertTrue(LyricsOverlayService.canHideOverlay(locked = false))
        assertEquals(false, LyricsOverlayService.canHideOverlay(locked = true))
    }
}
