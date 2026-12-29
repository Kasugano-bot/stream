package io.github.kasuganobot.stream.di

import io.github.kasuganobot.stream.core.media.rankedVideoQuality
import io.github.kasuganobot.stream.core.model.DanmakuConfig
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.model.StreamLine
import io.github.kasuganobot.stream.core.model.StreamQuality
import io.github.kasuganobot.stream.imageMemoryBudgetBytes
import io.github.kasuganobot.stream.limitedTvMemory
import io.github.kasuganobot.stream.ui.LiveRoomUiState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TvPlaybackPolicyTest {
    @Test
    fun lowMemoryUsesReportedRamEvenWhenTheFirmwareDoesNotFlagIt() {
        val gib = 1024L * 1024 * 1024
        assertEquals(true, limitedTvMemory(false, gib))
        assertEquals(true, limitedTvMemory(true, 2 * gib))
        assertEquals(false, limitedTvMemory(false, 2 * gib))
        assertEquals(false, limitedTvMemory(false, 0))
    }

    private val room = LiveRoom(Platform.BILIBILI, "6", "5279", title = "A", streamerName = "B")
    private val line = StreamLine("cdn", "CDN")
    private val ultra = StreamQuality("250", "超清", 2500)
    private val audio = StreamQuality("audio_only", "仅音频")
    private val stream = PlayableStream(
        room.platform, room.realRoomId, room.realRoomId, listOf(ultra), listOf(line),
        ultra, line, "https://example.test/stream.flv"
    )
    private val playing = LiveRoomUiState(room = room, stream = stream, wantsPlayback = true, isPlaying = true)

    @Test
    fun tvImageCacheIsBoundedEvenOnHighMemoryDevicesAndPhoneBudgetIsUnchanged() {
        val mib = 1024L * 1024L
        assertEquals(2 * mib, imageMemoryBudgetBytes(64, isTv = true, lowRam = false))
        assertEquals(128 * mib * 3 / 100, imageMemoryBudgetBytes(128, isTv = true, lowRam = false))
        assertEquals(4 * mib, imageMemoryBudgetBytes(512, isTv = true, lowRam = false))
        assertEquals(2 * mib, imageMemoryBudgetBytes(256, isTv = true, lowRam = true))
        assertEquals(4 * mib, imageMemoryBudgetBytes(64, isTv = false, lowRam = true))
        assertEquals(128 * mib * 5 / 100, imageMemoryBudgetBytes(128, isTv = false, lowRam = false))
        assertEquals(8 * mib, imageMemoryBudgetBytes(512, isTv = false, lowRam = false))
    }

    @Test
    fun tvRankTwoRequestsBilibiliUltraAndSkipsAudioWhenCountingVideoTiers() {
        assertEquals(listOf(null, "400", "250", "80"), (0..3).map(::bilibiliQualityForRank))
        val source = StreamQuality("source", "原画", 8000)
        val bluray = StreamQuality("hd", "蓝光", 4000)
        val variants = listOf(source, audio, bluray, ultra, StreamQuality("sd", "流畅", 800))
        assertEquals(ultra, rankedVideoQuality(variants, 2, isTv = true))
        assertEquals(bluray, rankedVideoQuality(variants.take(3), 2, isTv = true))
        assertEquals(source, rankedVideoQuality(variants, 0, isTv = true))
        assertNull(rankedVideoQuality(listOf(audio), 2, isTv = true))
        assertNull(rankedVideoQuality(emptyList(), 2, isTv = true))
        assertEquals(audio, rankedVideoQuality(listOf(audio), 2, isTv = false))
    }

    @Test
    fun tvPresetsUseReportedBitratesWhilePhoneKeepsItsOrdinalSelection() {
        val rates = listOf(0, 20_000, 8_000, 4_000, 2_000, 500).map { StreamQuality("$it", "$it", it) }
        assertEquals(listOf(0, 4_000, 2_000, 500), (0..3).map { rank ->
            rankedVideoQuality(rates + audio, rank, isTv = true)?.bitrate
        })
        assertEquals(8_000, rankedVideoQuality(rates, 2, isTv = false)?.bitrate)
        assertEquals(4_000, rankedVideoQuality(rates.take(4), 2, isTv = true)?.bitrate)
        val unknown = rates.map { it.copy(bitrate = 0) }
        assertEquals(unknown[2], rankedVideoQuality(unknown, 2, isTv = true))
        assertEquals(unknown.last(), rankedVideoQuality(unknown + audio, 3, isTv = true))
    }

    @Test
    fun onlyConfirmedMatchingVideoCanStartTvDanmaku() {
        val unavailable = listOf(
            LiveRoomUiState(), playing.copy(stream = null), playing.copy(isLoadingRoom = true),
            playing.copy(roomDetailFailed = true), playing.copy(roomRetryAtMs = 1L),
            playing.copy(resolveRetryAtMs = 1L), playing.copy(room = room.copy(status = LiveStatus.OFFLINE)),
            playing.copy(isInPictureInPicture = true), playing.copy(wantsPlayback = false),
            playing.copy(isPlaying = false, errorMessage = "播放失败"),
            playing.copy(videoTrackDisabled = true), playing.copy(stream = stream.copy(currentQuality = audio)),
            playing.copy(stream = stream.copy(platform = Platform.HUYA)),
            playing.copy(stream = stream.copy(roomId = "123", realRoomId = "123"))
        )
        for (state in unavailable) assertNull(state.tvDanmakuRoom(enabled = true, foreground = true))
        assertNull(playing.tvDanmakuRoom(enabled = false, foreground = true))
        assertNull(playing.tvDanmakuRoom(enabled = true, foreground = false))
        assertEquals(room, playing.tvDanmakuRoom(enabled = true, foreground = true))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun switchWhileLoadingForegroundAndReentryUseOnlyTheLatestRoomWithoutDuplicateConnections() = runTest {
        val states = MutableStateFlow(playing.copy(isLoadingRoom = true))
        val foreground = MutableStateFlow(true)
        val config = MutableStateFlow(DanmakuConfig(enabled = false))
        val targets = mutableListOf<LiveRoom?>()
        backgroundScope.launch { tvDanmakuTargets(states, foreground, config).collect { targets += it } }
        runCurrent()
        assertEquals(0, states.subscriptionCount.value)
        assertEquals(0, foreground.subscriptionCount.value)
        config.value = config.value.copy(enabled = true)
        runCurrent()
        assertEquals(1, states.subscriptionCount.value)
        assertEquals(1, foreground.subscriptionCount.value)
        assertEquals(listOf<LiveRoom?>(null, null), targets)
        states.value = playing
        runCurrent()
        states.value = playing.copy(isPlaying = false, isBuffering = true)
        config.value = config.value.copy(opacity = 0.5f)
        runCurrent()
        assertEquals(listOf(null, null, room), targets)

        foreground.value = false
        runCurrent()
        val beforeDisable = targets.size
        assertNull(targets.last())
        config.value = config.value.copy(enabled = false)
        runCurrent()
        // Do not conflate an explicit stop with an earlier background signal.
        assertEquals(beforeDisable + 1, targets.size)
        assertNull(targets.last())
        assertEquals(0, states.subscriptionCount.value)
        assertEquals(0, foreground.subscriptionCount.value)
        foreground.value = true
        runCurrent()
        assertEquals(beforeDisable + 1, targets.size)
        config.value = config.value.copy(enabled = true)
        runCurrent()
        config.value = config.value.copy(enabled = false)
        runCurrent()
        assertEquals(0, states.subscriptionCount.value)
        assertEquals(0, foreground.subscriptionCount.value)
        val next = room.copy(roomId = "7", realRoomId = "5280")
        states.value = playing.copy(room = next, isLoadingRoom = true)
        config.value = config.value.copy(enabled = true)
        runCurrent()
        states.value = playing.copy(room = next, stream = stream.copy(roomId = "5280", realRoomId = "5280"))
        runCurrent()
        states.value = LiveRoomUiState()
        runCurrent()
        states.value = playing
        runCurrent()
        assertEquals(listOf(room, null, null, next, null, room), targets.drop(beforeDisable + 1))
    }
}
