package io.github.kasuganobot.stream.di

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import io.github.kasuganobot.stream.core.media.TV_FULL_HD_RANK
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.model.StreamLine
import io.github.kasuganobot.stream.core.model.StreamQuality
import io.github.kasuganobot.stream.ui.LiveRoomUiState
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(UnstableApi::class)
class TvFullHdSessionTest {
    private val original = StreamQuality("source", "原画", 0)
    private val ultra = StreamQuality("4k", "4K", 4_000)
    private val full = StreamQuality("400", "蓝光", 4_000)
    private val lower = StreamQuality("250", "超清", 2_500)
    private val line = StreamLine("a", "测试")
    private val source = PlayableStream(
        Platform.BILIBILI, "42", "42", listOf(ultra, original, full, lower), listOf(line),
        original, line, "https://example.test/video.flv"
    )

    @Test
    fun confirmingCurrentQualityDuringAnotherRequestKeepsOnlyAnActiveHealthySource() {
        val playing = LiveRoomUiState(stream = source, isPlaying = true, isResolvingStream = true)
        val waiting = playing.copy(isPlaying = false)
        val current = source.currentQuality.id
        assertTrue(playing.canPinTvQuality(current, source, null))
        assertTrue(waiting.copy(isBuffering = true).canPinTvQuality(current, source, null))
        assertFalse(waiting.canPinTvQuality(current, source, null))
        assertFalse(playing.canPinTvQuality(current, source, "Failed"))
        assertFalse(playing.copy(errorMessage = "Failed").canPinTvQuality(current, source, null))
        assertFalse(playing.canPinTvQuality(current, null, null))
        assertFalse(playing.canPinTvQuality(current, source.copy(currentQuality = lower), null))
        assertFalse(playing.canPinTvQuality(lower.id, source, null))
    }

    @Test
    fun bilibiliRequestsBlueRayAndSkipsAMissingTierOnRenewal() {
        assertEquals("400", bilibiliQualityForRank(TV_FULL_HD_RANK, isTv = true))
        assertEquals("80", bilibiliQualityForRank(TV_FULL_HD_RANK, isTv = false))
        val session = TvFullHdSession()
        assertFalse(session.accepts(ultra))
        assertFalse(session.accepts(StreamQuality("audio_only", "音频")))
        val substituted = source.copy(currentQuality = ultra, qualities = listOf(ultra, full, lower))
        assertEquals(lower, session.replacement(substituted, full.id))
        assertEquals(full, session.replacement(substituted, "expired"))
        assertNull(session.replacement(substituted.copy(qualities = listOf(ultra, full)), full.id))
    }

    @Test
    fun actualOversizeIsDowngradedOnceAndNeverRestoredByRenewal() {
        val session = TvFullHdSession()
        assertTrue(session.accepts(original))
        assertEquals(full, session.rejectOversize(source))
        assertFalse(session.accepts(original))
        assertTrue(session.accepts(full))
        assertNull(session.rejectOversize(source.copy(currentQuality = full)))
        assertEquals(lower, session.replacement(source.copy(currentQuality = ultra), full.id))
        assertTrue(TvFullHdSession().accepts(original))
    }

    @Test
    fun correctionSkipsTheRequestedTierWhenThePlatformActuallyDeliveredAnOversizedSource() = runTest {
        val session = TvFullHdSession()
        assertEquals(source, session.resolveInitial(source, full.id) { error("unexpected lookup") }.getOrThrow())
        assertEquals(lower, session.rejectOversize(source))
        assertNull(session.rejectOversize(source))
    }

    @Test
    fun disappearedFullHdRenditionCanBeReplacedOnceUsingTheNewPlaylist() = runTest {
        val initial = source.copy(currentQuality = ultra, qualities = listOf(ultra, full))
        val updated = initial.copy(qualities = listOf(ultra, lower))
        val requests = mutableListOf<String>()
        val result = TvFullHdSession().resolveInitial(initial, null) { id ->
            requests.add(id)
            Result.success(if (id == full.id) updated else updated.copy(currentQuality = lower))
        }
        assertEquals(listOf(full.id, lower.id), requests)
        assertEquals(lower, result.getOrThrow().currentQuality)
        requests.clear()
        val session = TvFullHdSession()
        val unavailable = session.resolveInitial(initial, null) { id ->
            requests.add(id)
            Result.success(updated)
        }
        assertEquals(listOf(full.id, lower.id), requests)
        assertFalse(session.accepts(unavailable.getOrThrow().currentQuality))
    }

    @Test
    fun preserveUsableInitialVideoOnFailureAndDoNotRetryTheSameNetworkError() = runTest {
        val failures = mutableListOf<String>()
        val failure = IllegalStateException("temporary")
        for (quality in listOf(lower, ultra)) {
            val initial = source.copy(currentQuality = quality, qualities = listOf(ultra, full, lower))
            val result = TvFullHdSession().resolveInitial(initial, null) {
                failures.add(it)
                Result.failure(failure)
            }
            if (quality == lower) assertEquals(initial, result.getOrThrow())
            else assertEquals(failure, result.exceptionOrNull())
        }
        assertEquals(listOf(full.id, full.id), failures)
    }

    @Test
    fun sustainedSoftwareDropsUseOneLighterTierButNeverLoopOrRaiseResolution() {
        val smooth = StreamQuality("500", "流畅", 500)
        val active = source.copy(qualities = listOf(
            ultra, original, full, lower, smooth, StreamQuality("audio_only", "音频", 950)
        ))
        val session = TvFullHdSession()
        assertNull(session.onSoftwareFrames(active, 0, 1_500, 1080, 5, 50))
        assertNull(session.onSoftwareFrames(active, 0, 6_500, 1080, 20, 155))
        val step = requireNotNull(session.onSoftwareFrames(active, 0, 11_500, 1080, 35, 265))
        assertEquals(smooth, step.target)
        assertTrue(step.canApply(active, 0, smooth))
        assertFalse(step.canApply(active.copy(), 0, smooth))
        assertFalse(step.canApply(active, 1, smooth))
        assertFalse(step.canApply(active, 0, null))
        assertFalse(step.canApply(active, 0, full))
        assertFalse(step.canApply(active, 0, smooth.copy(width = 1920, height = 1080)))
        assertNull(session.onSoftwareFrames(active, 0, 16_500, 1080, 50, 390))
        assertNull(session.onSoftwareFrames(active, 0, 21_500, 1080, 60, 500))
        val moderate = TvFullHdSession()
        assertNull(moderate.onSoftwareFrames(active, 1, 0, 1080, 0, 0))
        assertNull(moderate.onSoftwareFrames(active, 1, 5_000, 1080, 45, 100))
        assertEquals(lower, moderate.onSoftwareFrames(active, 1, 10_000, 1080, 90, 200)?.target)
        val onlyHigh = active.copy(qualities = listOf(original, ultra, full, smooth.copy(width = 1920, height = 1080)))
        val noAlternative = TvFullHdSession()
        for (n in 0..4) {
            assertNull(noAlternative.onSoftwareFrames(onlyHigh, 1, n * 5_000L, 1080, n * 10, n * 100))
        }
        assertEquals(smooth, noAlternative.onSoftwareFrames(active, 1, 25_000L, 1080, 50, 500)?.target)
    }

    @Test
    fun aDecoderBatchAcrossAShortRebufferCountsOnlyWithSustainedLowOutput() {
        val smooth = StreamQuality("500", "流畅", 500)
        val active = source.copy(qualities = source.qualities + smooth)
        fun scenario(before: Int, gapMs: Long, missed: Int, after: Int, paused: Boolean = false): TvSoftwareStep? {
            val session = TvFullHdSession()
            assertNull(session.onSoftwareFrames(active, 2, 0, 1080, 100, 0))
            assertNull(session.onSoftwareFrames(active, 2, 5_019, 1080, 100 + before, 0))
            if (paused) session.resetFrameWindow()
            return session.onSoftwareFrames(active, 2, 5_019 + gapMs, 1080, 100 + before + after, missed)
        }
        // Android 6 ARMv7: ~3 fps, with Media3 accounting for 1,143 drops at a keyframe.
        assertEquals(smooth, scenario(17, 8_530, 1_143, 24)?.target)
        assertNull(scenario(145, 8_530, 1_143, 24))
        assertNull(scenario(17, 8_530, 1_143, 168))
        assertNull(scenario(17, 8_530, 1_143, 24, paused = true))
        assertNull(scenario(17, 16_000, 1_143, 24))
        assertNull(scenario(17, 8_530, 0, 24))
        assertNull(scenario(17, 8_530, 100, 24))
        assertNull(scenario(54, 8_530, 200, 72))
    }

    @Test
    fun aBatchInTheFirstSlowIntervalNeedsAnotherSlowIntervalBeforeSteppingDown() {
        val session = TvFullHdSession()
        assertNull(session.onSoftwareFrames(source, 2, 0, 1080, 100, 0))
        assertNull(session.onSoftwareFrames(source, 2, 6_000, 1080, 114, 310))
        assertEquals(lower, session.onSoftwareFrames(source, 2, 11_000, 1080, 130, 310)?.target)
        assertNull(session.onSoftwareFrames(source, 2, 16_000, 1080, 145, 800))
    }

    @Test
    fun healthyVideoLowFpsAndInterruptedCountersNeverTriggerAQualityChange() {
        val session = TvFullHdSession()
        fun observe(second: Int, shown: Int, dropped: Int, generation: Long = 1, edge: Int = 1080) {
            assertNull(session.onSoftwareFrames(source, generation, second * 1000L, edge, shown, dropped))
        }
        observe(0, 0, 0)
        observe(5, 150, 3)
        observe(10, 300, 7)
        observe(15, 315, 7)
        observe(20, 330, 7)
        observe(25, 350, 120)
        observe(30, 490, 122)
        observe(35, 510, 236)
        observe(40, 520, 340, generation = 2)
        observe(45, 540, 450, generation = 2)
        observe(70, 555, 550, generation = 2)
        observe(75, 575, 650, generation = 2)
        observe(80, 5, 0, generation = 2)
        observe(85, 25, 110, generation = 2)
        observe(90, 40, 210, generation = 2, edge = 450)
        observe(95, 60, 320, generation = 2, edge = 450)
    }

    @Test
    fun pauseRenditionChangeAndResizeWithTheSamePlayerEachRestartTheFrameWindow() {
        val session = TvFullHdSession()
        val switched = source.copy(currentQuality = full)
        fun sample(tick: Int, stream: PlayableStream, edge: Int) =
            session.onSoftwareFrames(stream, 42, tick * 5_000L, edge, tick * 20, tick * 100)
        assertNull(sample(0, source, 1080))
        assertNull(sample(1, source, 1080))
        session.resetFrameWindow()
        assertNull(sample(2, source, 1080))
        assertNull(sample(3, source, 1080))
        assertNull(sample(4, switched, 1080))
        assertNull(sample(5, switched, 1080))
        assertNull(sample(6, switched, 900))
        assertNull(sample(7, switched, 900))
        assertEquals(lower, sample(8, switched, 900)?.target)
        session.resetFrameWindow()
        for (tick in 9..12) assertNull(sample(tick, switched, 900))
    }

    @Test
    fun anOversizedSourceWithoutAlternativesIsRejected() {
        val session = TvFullHdSession()
        assertNull(session.rejectOversize(source.copy(qualities = listOf(original))))
        assertFalse(session.accepts(original))
    }

    private fun format(width: Int, height: Int) = Format.Builder().setSampleMimeType("video/avc")
        .setWidth(width).setHeight(height).build()

    private fun tracks(vararg formats: Format, selected: Boolean = true) =
        Tracks(listOf(Tracks.Group(
            TrackGroup(*formats), formats.size > 1, IntArray(formats.size) { C.FORMAT_HANDLED },
            BooleanArray(formats.size) { selected }
        )))

    @Test
    fun playerChecksTheActualInputAndDoesNotRejectMixedOrUnknownGroupsPrematurely() {
        val small = format(1080, 1920)
        val large = format(2560, 1440)
        val unknown = format(-1, -1)
        assertFalse(Tracks.EMPTY.aboveFullHd(large))
        assertFalse(tracks(small).aboveFullHd(null))
        assertFalse(tracks(large, small).aboveFullHd(null))
        assertTrue(tracks(large, small).aboveFullHd(large))
        assertTrue(tracks(large).aboveFullHd(null))
        assertTrue(tracks(large, selected = false).aboveFullHd(null))
        assertFalse(tracks(large, unknown, selected = false).aboveFullHd(large))
        assertFalse(tracks(unknown).aboveFullHd(null))
    }
}
