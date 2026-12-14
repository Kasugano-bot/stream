package io.github.kasuganobot.stream.danmaku

import io.github.kasuganobot.stream.core.model.DanmakuConfig
import io.github.kasuganobot.stream.core.model.DanmakuMessage
import io.github.kasuganobot.stream.core.model.DanmakuType
import io.github.kasuganobot.stream.core.model.Platform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

class DanmakuLaneAllocatorTest {

    private fun msg(
        id: Long,
        text: String,
        type: DanmakuType = DanmakuType.SCROLL,
        colorRgb: Int = 0xFFFFFF
    ) = DanmakuMessage(
        id = id,
        platform = Platform.BILIBILI,
        userName = "tester",
        content = text,
        colorRgb = colorRgb,
        type = type,
        timestampMs = 1_000L + id
    )

    private val fakeMeasurer: (String) -> DanmakuLaneAllocator.MeasuredGlyph<String> = { text ->
        DanmakuLaneAllocator.MeasuredGlyph(
            widthPx = text.length * 24f,
            heightPx = 30f,
            payload = text
        )
    }

    @Test
    fun areaFractionStrictlyBoundsTrackCountAndViewportClipHeight() {
        // Viewport height = 1000px, fontSizePx = 30px -> laneHeightPx = ceil(30 * 1.42) = 43px
        val quarter = DanmakuKinematics.computeLaneMetrics(
            viewportHeightPx = 1000f,
            fontSizePx = 30f,
            areaFraction = 0.25f
        )
        assertEquals(43f, quarter.laneHeightPx, 0.01f)
        // floor(250 / 43) = 5 lanes strictly in top 250px!
        assertEquals(5, quarter.laneCount)
        assertEquals(250f, quarter.maxViewportClipHeightPx, 0.01f)

        val half = DanmakuKinematics.computeLaneMetrics(
            viewportHeightPx = 1000f,
            fontSizePx = 30f,
            areaFraction = 0.5f
        )
        // floor(500 / 43) = 11 lanes
        assertEquals(11, half.laneCount)
        assertEquals(500f, half.maxViewportClipHeightPx, 0.01f)

        val full = DanmakuKinematics.computeLaneMetrics(
            viewportHeightPx = 1000f,
            fontSizePx = 30f,
            areaFraction = 1.0f
        )
        // floor(1000 / 43) = 23 lanes
        assertEquals(23, full.laneCount)
        assertEquals(1000f, full.maxViewportClipHeightPx, 0.01f)
    }

    @Test
    fun landscapeWidthCompensationAppliesPowerCurveAndSpeedFactor() {
        val portraitDur = DanmakuKinematics.computeScrollDurationSec(widthDp = 360f, speedFactor = 1.0f)
        assertEquals(DanmakuKinematics.BASE_SCROLL_DURATION_SEC, portraitDur, 0.001f)

        val landscapeWidthDp = 820f
        val expectedRatio = (landscapeWidthDp / 360f).pow(0.45f)
        val landscapeDur = DanmakuKinematics.computeScrollDurationSec(widthDp = landscapeWidthDp, speedFactor = 1.0f)
        assertEquals(portraitDur * expectedRatio, landscapeDur, 0.001f)

        val fasterDur = DanmakuKinematics.computeScrollDurationSec(widthDp = landscapeWidthDp, speedFactor = 2.0f)
        assertEquals(landscapeDur / 2.0f, fasterDur, 0.001f)
    }

    @Test
    fun canFitScrollLanePreventsImmediateOverlapAndFastBulletCatchUpCollision() {
        val viewportW = 1080f

        // 1. Previous bullet just spawned at x = 1000, width = 120 -> right = 1120 > 1080 -> blocked!
        val justSpawned = DanmakuKinematics.ScrollBulletSnapshot(x = 1000f, width = 120f, speedPxPerSec = 180f)
        assertFalse(DanmakuKinematics.canFitScrollLane(justSpawned, viewportW, newSpeedPxPerSec = 180f, gapPx = 20f))

        // 2. Previous bullet moved to x = 900, width = 120 -> right = 1020 (+20 = 1040 <= 1080).
        //    Equal or slower new bullet -> safe!
        val clearedSlow = DanmakuKinematics.ScrollBulletSnapshot(x = 900f, width = 120f, speedPxPerSec = 180f)
        assertTrue(DanmakuKinematics.canFitScrollLane(clearedSlow, viewportW, newSpeedPxPerSec = 180f, gapPx = 20f))

        // 3. Much faster long bullet (newSpeed = 260 px/s):
        //    timeToExit = 1020 / 180 = 5.667s -> newLeftAtExit = 1080 - 260 * 5.667 = -393 < 20 -> catches up! Must block!
        assertFalse(DanmakuKinematics.canFitScrollLane(clearedSlow, viewportW, newSpeedPxPerSec = 260f, gapPx = 20f))

        // 4. Once previous bullet reaches x = 500, width = 120 -> right = 620:
        //    timeToExit = 620 / 180 = 3.444s -> newLeftAtExit = 1080 - 260 * 3.444 = 184.4 >= 20 -> collision-free!
        val farAhead = DanmakuKinematics.ScrollBulletSnapshot(x = 500f, width = 120f, speedPxPerSec = 180f)
        assertTrue(DanmakuKinematics.canFitScrollLane(farAhead, viewportW, newSpeedPxPerSec = 260f, gapPx = 20f))
    }

    @Test
    fun luminanceContrastOutlineUsesBlackForBrightAndWhiteForDarkColors() {
        assertEquals(0x000000, DanmakuKinematics.selectContrastOutlineRgb(0xFFFFFF)) // White -> Black stroke
        assertEquals(0x000000, DanmakuKinematics.selectContrastOutlineRgb(0x66FF00)) // Bright green -> Black stroke
        assertEquals(0x000000, DanmakuKinematics.selectContrastOutlineRgb(0x00CCFF)) // Cyan -> Black stroke
        assertEquals(0xFFFFFF, DanmakuKinematics.selectContrastOutlineRgb(0x000000)) // Black -> White stroke
        assertEquals(0xFFFFFF, DanmakuKinematics.selectContrastOutlineRgb(0x120A2A)) // Deep dark indigo -> White stroke
    }

    @Test
    fun allocatorStepsAt120HzAndDynamicallyAdaptsToLiveConfigChanges() {
        val allocator = DanmakuLaneAllocator<String>()
        val initialConfig = DanmakuConfig(
            enabled = true,
            areaFraction = 0.5f,
            opacity = 0.85f,
            fontSizeSp = 16f,
            speedFactor = 1.0f,
            showScroll = true,
            showTop = true,
            showBottom = true,
            maxOnScreen = 10
        )

        // 1920x1080 viewport, font 30px -> laneHeight = 43px, 50% area = 540px -> 12 lanes (0..11)
        allocator.updateEnvironment(
            viewportWidthPx = 1920f,
            viewportHeightPx = 1080f,
            widthDp = 640f,
            fontSizePx = 30f,
            config = initialConfig,
            remeasureActive = fakeMeasurer
        )
        assertEquals(12, allocator.currentLaneMetrics.laneCount)

        // Enqueue 12 scroll bullets + 1 bottom bullet (total 13, capped by maxOnScreen = 10)
        for (i in 1L..12L) {
            allocator.enqueue(msg(i, "弹幕测试$i", DanmakuType.SCROLL), nowMs = 1_000L)
        }
        allocator.stepFrame(dtSec = 0f, nowMs = 1_000L, measurer = fakeMeasurer)
        assertEquals(10, allocator.activeBullets.size)
        assertEquals(2, allocator.queuedCount)

        // Step 12 frames at 120Hz (100ms total) and verify smooth leftward motion
        val initialX = allocator.activeBullets.first().x
        repeat(12) {
            allocator.stepFrame(dtSec = 1f / 120f, nowMs = 1_050L, measurer = fakeMeasurer)
        }
        assertTrue(allocator.activeBullets.first().x < initialX)

        // Dynamically shrink areaFraction to 0.2f (216px -> floor(216 / 43) = 5 lanes: 0..4)!
        val shrunkConfig = initialConfig.copy(areaFraction = 0.2f)
        allocator.updateEnvironment(
            viewportWidthPx = 1920f,
            viewportHeightPx = 1080f,
            widthDp = 640f,
            fontSizePx = 30f,
            config = shrunkConfig,
            remeasureActive = fakeMeasurer
        )
        assertEquals(5, allocator.currentLaneMetrics.laneCount)
        assertTrue(
            "All remaining active bullets must strictly reside in lanes 0..4",
            allocator.activeBullets.all { it.lane in 0 until 5 }
        )

        // Toggling enabled = false clears active and queued bullets immediately
        allocator.updateEnvironment(
            viewportWidthPx = 1920f,
            viewportHeightPx = 1080f,
            widthDp = 640f,
            fontSizePx = 30f,
            config = shrunkConfig.copy(enabled = false),
            remeasureActive = fakeMeasurer
        )
        assertEquals(0, allocator.activeBullets.size)
        assertFalse(allocator.hasWork)
    }
}
