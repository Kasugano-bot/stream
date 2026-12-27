package io.github.kasuganobot.stream.danmaku

import io.github.kasuganobot.stream.core.model.DanmakuConfig
import io.github.kasuganobot.stream.core.model.DanmakuMessage
import io.github.kasuganobot.stream.core.model.DanmakuType
import io.github.kasuganobot.stream.core.model.Platform
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

class DanmakuLaneAllocatorTest {

    private class FakeSpriteRef(val label: String)

    private fun msg(
        id: Long,
        text: String,
        type: DanmakuType = DanmakuType.SCROLL,
        colorRgb: Int = 0xFFFFFF,
        priceText: String? = null
    ) = DanmakuMessage(
        id = id,
        platform = Platform.BILIBILI,
        userName = "tester",
        content = text,
        colorRgb = colorRgb,
        type = type,
        priceText = priceText,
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
    fun crowdedLaneProbesWidthsOnceAndBakesOnlyCommentsThatCanEnter() {
        val config = DanmakuConfig(areaFraction = 0.1f)
        var probes = 0
        fun width(text: String) = if (text.length == 1) 24f else 900f
        val baseline = DanmakuLaneAllocator<String>()
        val optimized = DanmakuLaneAllocator<String> { probes++; width(it) }
        val calls = IntArray(2)
        for ((index, allocator) in listOf(baseline, optimized).withIndex()) {
            val bake: (String) -> DanmakuLaneAllocator.MeasuredGlyph<String> = { text ->
                calls[index]++
                DanmakuLaneAllocator.MeasuredGlyph(width(text), 20f, text)
            }
            allocator.updateEnvironment(360f, 200f, 360f, 16f, config)
            allocator.enqueue(msg(1, "x"), 0L)
            allocator.stepFrame(0f, 0L, measurer = bake)
            repeat(9) { allocator.stepFrame(0.1f, 100L * (it + 1), measurer = bake) }
            calls[index] = 0
            repeat(100) { allocator.enqueue(msg(2L + it, "wide $it"), 900L) }
            repeat(12) {
                val before = probes
                allocator.stepFrame(1f / 120, 900L + 8 * it, measurer = bake)
                assertTrue(probes - before <= DanmakuLaneAllocator.MAX_NEW_WIDTH_PROBES_PER_FRAME)
            }
            assertEquals(100, allocator.queuedCount)
            assertEquals(1, allocator.activeBullets.size)
            assertEquals(if (index == 0) 1_200 else 0, calls[index])
            if (index == 1) assertEquals(100, probes)
            // A shorter message may safely follow even with all long messages waiting.
            allocator.enqueue(msg(102, "y"), 1_000L)
            allocator.stepFrame(1f / 120, 1_000L, measurer = bake)
            assertEquals(listOf("x", "y"), allocator.activeBullets.map { it.text })
        }
        assertEquals(101, probes)
        assertEquals(1, calls[1])
    }

    @Test
    fun changingTextStyleInvalidatesQueuedWidths() {
        val config = DanmakuConfig(areaFraction = 0.1f)
        var wide = true
        var probes = 0
        val allocator = DanmakuLaneAllocator<String> { probes++; if (wide) 900f else 24f }
        allocator.updateEnvironment(360f, 200f, 360f, 16f, config)
        allocator.enqueue(msg(1, "x"), 0)
        allocator.stepFrame(0f, 0L, measurer = fakeMeasurer)
        repeat(9) { allocator.stepFrame(0.1f, 100L * (it + 1), measurer = fakeMeasurer) }
        allocator.enqueue(msg(2, "y"), 900)
        allocator.stepFrame(0f, 900L, measurer = fakeMeasurer)
        assertEquals(1, probes)
        assertEquals(1, allocator.queuedCount)
        wide = false
        allocator.updateEnvironment(360f, 200f, 360f, 12f, config, remeasureActive = fakeMeasurer)
        allocator.stepFrame(0f, 910L, measurer = fakeMeasurer)
        assertEquals(2, probes)
        assertEquals(0, allocator.queuedCount)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun resizeAndBufferingKeepOnlyTheUnplayedPartOfAFixedComment() = runTest {
        for (pauseMs in listOf(0L, 5_000L)) {
            val config = DanmakuConfig(areaFraction = 0.1f)
            val allocator = DanmakuLaneAllocator<String>()
            allocator.updateEnvironment(360f, 200f, 360f, 16f, config)
            val start = testScheduler.currentTime
            allocator.enqueue(msg(1, "top", DanmakuType.TOP), start)
            allocator.stepFrame(0f, start, measurer = fakeMeasurer)
            val observer = launch(start = CoroutineStart.UNDISPATCHED) {
                waitForStationaryChange(
                    allocator, Channel(Channel.CONFLATED), start * 1_000_000L,
                    nanoTime = { testScheduler.currentTime * 1_000_000L }
                ) { error("Still visible") }
            }
            advanceTimeBy(3_500)
            observer.cancelAndJoin()
            advanceTimeBy(pauseMs)
            allocator.updateEnvironment(400f, 240f, 400f, 16f, config)
            assertEquals(500L, allocator.stationaryWaitMs(testScheduler.currentTime))
            assertTrue(allocator.stepFrame(0.5f, testScheduler.currentTime + 500, measurer = fakeMeasurer))
            assertTrue(allocator.activeBullets.isEmpty())
        }
    }

    @Test
    fun stationaryLaneSleepsUntilExpiryOrQueueDeadlineAndDoesNotDelayNewMotion() {
        val allocator = DanmakuLaneAllocator<String>()
        allocator.updateEnvironment(360f, 200f, 360f, 16f, DanmakuConfig(areaFraction = 0.1f))
        assertEquals(0L, allocator.stationaryWaitMs(0))
        allocator.enqueue(msg(1, "top", DanmakuType.TOP), 0L)
        assertTrue(allocator.stepFrame(0f, 0L, measurer = fakeMeasurer))
        assertEquals(4_000L, allocator.stationaryWaitMs(0))
        allocator.enqueue(msg(2, "stale"), 500)
        assertFalse(allocator.stepFrame(0.5f, 500L, measurer = fakeMeasurer))
        assertEquals(1_601L, allocator.stationaryWaitMs(500L))
        assertFalse(allocator.stepFrame(1.601f, 2_101L, measurer = fakeMeasurer))
        assertEquals(0, allocator.queuedCount)
        assertTrue(allocator.stationaryWaitMs(2_101L) in 1_899L..1_900L)
        allocator.enqueue(msg(3, "fresh"), 3_750L)
        assertFalse(allocator.stepFrame(1.649f, 3_750L, measurer = fakeMeasurer))
        assertTrue(allocator.stationaryWaitMs(3_750L) in 250L..251L)
        assertTrue(allocator.stepFrame(0.251f, 4_001L, measurer = fakeMeasurer))
        assertTrue(allocator.hasScrollingBullets)
        assertEquals("fresh", allocator.activeBullets.single().text)
        assertEquals(0L, allocator.stationaryWaitMs(4_001L))
    }

    @Test
    fun singleLaneNeverOverlaysFixedAndMovingCommentsInEitherOrder() {
        val modes = listOf(DanmakuType.TOP, DanmakuType.BOTTOM, DanmakuType.SCROLL)
        for (first in modes) {
            val allocator = DanmakuLaneAllocator<String>()
            allocator.updateEnvironment(360f, 200f, 360f, 16f, DanmakuConfig(areaFraction = 0.1f))
            assertEquals(1, allocator.currentLaneMetrics.laneCount)
            allocator.enqueue(msg(1, "first", first), 0L)
            modes.filter { it != first }.forEachIndexed { i, mode ->
                allocator.enqueue(msg(2L + i, "second $i", mode), 0L)
            }
            var measured = 0
            val measure: (String) -> DanmakuLaneAllocator.MeasuredGlyph<String> = {
                measured++
                fakeMeasurer(it)
            }
            allocator.stepFrame(0f, 0L, measurer = measure)
            assertEquals(first, allocator.activeBullets.single().mode)
            assertEquals(1, measured)
            repeat(10) { allocator.stepFrame(0.1f, 100L * (it + 1), measurer = measure) }
            assertEquals(first, allocator.activeBullets.single().mode)
            assertEquals(1, measured)
            repeat(120) { allocator.stepFrame(0.1f, 1_100L + 100L * it, measurer = measure) }
            assertTrue(allocator.activeBullets.isEmpty())
            allocator.enqueue(msg(10, "new", DanmakuType.TOP), 14_000L)
            allocator.stepFrame(0f, 14_000L, measurer = measure)
            assertEquals("new", allocator.activeBullets.single().text)
        }
    }

    @Test
    fun twoLanesShareFixedOccupancyAndDoNotLetAScrollThrough() {
        val allocator = DanmakuLaneAllocator<String>()
        allocator.updateEnvironment(360f, 200f, 360f, 16f, DanmakuConfig(areaFraction = 0.25f))
        assertEquals(2, allocator.currentLaneMetrics.laneCount)
        allocator.enqueue(msg(1, "top", DanmakuType.TOP), 100L)
        allocator.enqueue(msg(2, "bottom", DanmakuType.BOTTOM), 100L)
        allocator.enqueue(msg(3, "moving"), 100L)
        allocator.stepFrame(0f, 100L, measurer = fakeMeasurer)
        assertEquals(listOf(0, 1), allocator.activeBullets.map { it.lane })
        allocator.stepFrame(0.1f, 200L, measurer = fakeMeasurer)
        assertFalse(allocator.hasScrollingBullets)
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

        // Enqueue 12 scroll bullets (total 12, capped by maxOnScreen = 10)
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

    @Test
    fun activeBulletPoolReusesInstancesAndClearsPayloadReferencesOnExpiryAndClear() {
        val allocator = DanmakuLaneAllocator<FakeSpriteRef>()
        val config = DanmakuConfig(enabled = true, speedFactor = 3.0f, maxOnScreen = 20)
        val spriteMeasurer: (String, Int) -> DanmakuLaneAllocator.MeasuredGlyph<FakeSpriteRef> =
            { text, rgb ->
                DanmakuLaneAllocator.MeasuredGlyph(
                    widthPx = 100f,
                    heightPx = 32f,
                    payload = FakeSpriteRef("$text:$rgb")
                )
            }

        allocator.updateEnvironment(
            viewportWidthPx = 360f,
            viewportHeightPx = 720f,
            widthDp = 360f,
            fontSizePx = 28f,
            config = config,
            strokeWidthPx = 3f,
            remeasureActive = spriteMeasurer
        )

        // 1. Spawn a SCROLL bullet and step until it exits off the left edge
        allocator.enqueue(msg(1L, "滚动弹幕", DanmakuType.SCROLL), nowMs = 1_000L)
        assertTrue(allocator.stepFrame(dtSec = 0f, nowMs = 1_000L, measurer = spriteMeasurer))
        assertTrue(allocator.hasScrollingBullets)

        val firstBullet = allocator.activeBullets.single()
        assertNotNull(firstBullet._payload)

        var nowMs = 1_000L
        while (allocator.activeBullets.isNotEmpty()) {
            nowMs += 50L
            allocator.stepFrame(dtSec = 0.1f, nowMs = nowMs, measurer = spriteMeasurer)
        }
        assertFalse(allocator.hasScrollingBullets)
        assertEquals(1, allocator.pooledBulletCount)
        assertNull(
            "Expired pooled ActiveBullet must clear _payload = null so evicted sprites are never pinned",
            firstBullet._payload
        )
        assertEquals("", firstBullet.text)

        // 2. Spawn a stationary TOP bullet and verify the exact pooled ActiveBullet instance is reused
        allocator.enqueue(msg(2L, "顶部静止", DanmakuType.TOP), nowMs = nowMs)
        assertTrue(allocator.stepFrame(dtSec = 0f, nowMs = nowMs, measurer = spriteMeasurer))
        assertEquals(0, allocator.pooledBulletCount)
        assertFalse(allocator.hasScrollingBullets)

        val reusedBullet = allocator.activeBullets.single()
        assertSame(firstBullet, reusedBullet)
        assertEquals("顶部静止", reusedBullet.text)
        assertNotNull(reusedBullet._payload)

        // While stationary TOP bullet sits mid-duration (elapsed < 4.0s), stepFrame reports no visual change
        assertFalse(allocator.stepFrame(dtSec = 0.05f, nowMs = nowMs + 50L, measurer = spriteMeasurer))
        assertEquals(1, allocator.activeBullets.size)

        // 3. Clearing allocator also recycles active bullets and nulls _payload immediately
        allocator.clear()
        assertNull(reusedBullet._payload)
        assertEquals("", reusedBullet.text)
        assertEquals(1, allocator.pooledBulletCount)
    }

    @Test
    fun blockedScrollLanesSkipQueueInO1WithoutRepeatedMeasurerCalls() {
        val allocator = DanmakuLaneAllocator<String>()
        val config = DanmakuConfig(
            enabled = true,
            areaFraction = 0.25f, // 1000px * 0.25 / 43px = 5 lanes
            speedFactor = 1.0f,
            maxOnScreen = 90
        )
        allocator.updateEnvironment(
            viewportWidthPx = 1920f,
            viewportHeightPx = 1000f,
            widthDp = 640f,
            fontSizePx = 30f,
            config = config
        )
        assertEquals(5, allocator.currentLaneMetrics.laneCount)

        var measureInvocations = 0
        val countingMeasurer: (String, Int) -> DanmakuLaneAllocator.MeasuredGlyph<String> =
            { text, _ ->
                measureInvocations++
                DanmakuLaneAllocator.MeasuredGlyph(
                    widthPx = 240f,
                    heightPx = 34f,
                    payload = text
                )
            }

        // Enqueue 55 distinct SCROLL messages (so burst coalescing does not drop them)
        for (i in 1L..55L) {
            allocator.enqueue(msg(i, "独特弹幕内容编号_$i", DanmakuType.SCROLL), nowMs = 1_000L)
        }
        assertEquals(55, allocator.queuedCount)

        // Frame 0 spawns 5 bullets filling all 5 scroll lanes at x = 1920; remaining 50 items must be
        // skipped in O(1) once openScrollEdgeLanes reaches 0 without calling countingMeasurer!
        allocator.stepFrame(
            dtSec = 0f,
            nowMs = 1_000L,
            maxSpawnsPerFrame = 6,
            measurer = countingMeasurer
        )
        assertEquals(5, allocator.activeBullets.size)
        assertEquals(50, allocator.queuedCount)
        assertEquals(5, measureInvocations)

        // Step 20 consecutive 120Hz frames (~166ms). At ~250px/s, bullets move ~42px left, so right edge
        // (1878 + 240 = 2118 > 1920) still blocks all 5 lanes: measurer must be called 0 times!
        var timeMs = 1_000L
        repeat(20) {
            timeMs += 8L
            allocator.stepFrame(
                dtSec = 1f / 120f,
                nowMs = timeMs,
                maxSpawnsPerFrame = 6,
                measurer = countingMeasurer
            )
        }
        assertEquals(
            "measurer must NEVER be called while all scroll entrance edges are blocked",
            5,
            measureInvocations
        )
        assertEquals(50, allocator.queuedCount)
        // FIFO order of waiting queue must remain strictly intact after 20 in-place rotations
        assertEquals(1L, allocator.activeBullets[0].id)
    }

    @Test
    fun barrageFloodCoalescingDropsDuplicateBurstWithin450MsWhenQueueDepthAtLeast16() {
        val allocator = DanmakuLaneAllocator<String>()
        allocator.updateEnvironment(
            viewportWidthPx = 1920f,
            viewportHeightPx = 1080f,
            widthDp = 640f,
            fontSizePx = 30f,
            config = DanmakuConfig(enabled = true)
        )

        // Below queue depth 16: duplicates are NOT dropped
        for (i in 1L..4L) {
            allocator.enqueue(msg(i, "前期666"), nowMs = 1_000L + i * 10L)
        }
        assertEquals(4, allocator.queuedCount)

        // Fill queue up to threshold = 16
        for (i in 5L..16L) {
            allocator.enqueue(msg(i, "普通弹幕_$i"), nowMs = 1_100L + i)
        }
        assertEquals(16, allocator.queuedCount)

        // Flood 12 identical "666666" messages within 450ms (t = 2000..2220ms):
        // First 2 are accepted, remaining 10 must be dropped!
        for (i in 0 until 12) {
            allocator.enqueue(
                msg(100L + i, "666666", DanmakuType.SCROLL),
                nowMs = 2_000L + i * 20L
            )
        }
        assertEquals(18, allocator.queuedCount)

        // SUPER_CHAT is exempt from flood coalescing and must NEVER be dropped
        allocator.enqueue(
            msg(300L, "666666", type = DanmakuType.SUPER_CHAT),
            nowMs = 2_250L
        )
        assertEquals(19, allocator.queuedCount)

        // Once > 450ms has elapsed since the accepted "666666" items (2020 + 451 = 2471ms),
        // "666666" is allowed through again
        allocator.enqueue(
            msg(400L, "666666", DanmakuType.SCROLL),
            nowMs = 2_600L
        )
        assertEquals(20, allocator.queuedCount)
    }

    @Test
    fun strokeWidthPxChangeTriggersColorAwareActiveBulletRemeasurement() {
        val allocator = DanmakuLaneAllocator<String>()
        val baseConfig = DanmakuConfig(enabled = true, strokeWidthDp = 1.4f)
        var currentStrokePx = 3.0f
        var remeasureCalls = 0

        val colorMeasurer: (String, Int) -> DanmakuLaneAllocator.MeasuredGlyph<String> =
            { text, rgb ->
                val pad = kotlin.math.ceil(currentStrokePx).toInt() + 2
                DanmakuLaneAllocator.MeasuredGlyph(
                    widthPx = text.length * 20f + pad * 2,
                    heightPx = 32f + pad * 2,
                    payload = "$text#${rgb.toString(16)}:pad=$pad"
                )
            }

        allocator.updateEnvironment(
            viewportWidthPx = 1920f,
            viewportHeightPx = 1080f,
            widthDp = 640f,
            fontSizePx = 30f,
            config = baseConfig,
            strokeWidthPx = currentStrokePx,
            remeasureActive = { text, rgb ->
                remeasureCalls++
                colorMeasurer(text, rgb)
            }
        )

        allocator.enqueue(msg(1L, "彩色弹幕", DanmakuType.SCROLL, colorRgb = 0x00CCFF), nowMs = 1_000L)
        allocator.enqueue(
            msg(2L, "醒目留言", DanmakuType.SUPER_CHAT, colorRgb = 0xFFFFFF, priceText = "¥30"),
            nowMs = 1_000L
        )
        allocator.stepFrame(dtSec = 0f, nowMs = 1_000L, measurer = colorMeasurer)
        assertEquals(2, allocator.activeBullets.size)
        val initialWidth = allocator.activeBullets[0].widthPx
        assertEquals("彩色弹幕#ccff:pad=5", allocator.activeBullets[0].payload)
        assertEquals(0xFFD54F, allocator.activeBullets[1].fillColorRgb)

        // Calling updateEnvironment with unchanged fontSizePx and strokeWidthPx does NOT remeasure
        remeasureCalls = 0
        allocator.updateEnvironment(
            viewportWidthPx = 1920f,
            viewportHeightPx = 1080f,
            widthDp = 640f,
            fontSizePx = 30f,
            config = baseConfig.copy(opacity = 0.5f),
            strokeWidthPx = currentStrokePx,
            remeasureActive = { text, rgb ->
                remeasureCalls++
                colorMeasurer(text, rgb)
            }
        )
        assertEquals(0, remeasureCalls)

        // Updating strokeWidthPx (with unchanged fontSizePx) triggers color-aware remeasurement!
        currentStrokePx = 6.5f
        allocator.updateEnvironment(
            viewportWidthPx = 1920f,
            viewportHeightPx = 1080f,
            widthDp = 640f,
            fontSizePx = 30f,
            config = baseConfig.copy(strokeWidthDp = 2.4f),
            strokeWidthPx = currentStrokePx,
            remeasureActive = { text, rgb ->
                remeasureCalls++
                colorMeasurer(text, rgb)
            }
        )
        assertEquals(2, remeasureCalls)
        assertTrue(allocator.activeBullets[0].widthPx > initialWidth)
        assertEquals("彩色弹幕#ccff:pad=9", allocator.activeBullets[0].payload)
        assertTrue(allocator.activeBullets[1].payload.endsWith("#ffd54f:pad=9"))
    }
}
