package io.github.kasuganobot.stream.tv

import android.view.KeyEvent
import io.github.kasuganobot.stream.core.media.TV_FULL_HD_UNAVAILABLE
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.model.PlaybackSleepTimer
import io.github.kasuganobot.stream.core.model.StreamLine
import io.github.kasuganobot.stream.core.model.StreamQuality
import io.github.kasuganobot.stream.core.model.VideoAspectMode
import io.github.kasuganobot.stream.core.network.IpRegion
import io.github.kasuganobot.stream.core.network.PlaybackEndpoint
import io.github.kasuganobot.stream.player.diagnostics.PlaybackDetails
import io.github.kasuganobot.stream.ui.LiveRoomUiState
import java.io.IOException
import java.net.InetAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TvPlayerKeysTest {
    private val hidden = TvPlayerFocus()
    private val bar = TvPlayerFocus(TvPlayerControl.HIDE)
    private val line = TvPlayerFocus(TvPlayerControl.LINE)
    private val choices = listOf(
        TvPlayerChoice("a", "线路一", false),
        TvPlayerChoice("b", "线路二", true),
        TvPlayerChoice("c", "线路三", false)
    )
    private val room = LiveRoom(Platform.HUYA, "100", title = "测试直播", streamerName = "测试主播")

    @Test
    fun softwareWindowRemovesBothTextureActionsEvenWithPreviouslySavedPreferences() {
        val live = LiveRoomUiState(room = room, aspectMode = VideoAspectMode.COVER)
        val options = TvPlayerControl.ASPECT.choices(live, null, textureOutput = true, textureAvailable = false)
        assertEquals(VideoAspectMode.CONTAIN.name, options.single { it.selected }.id)
        assertFalse(options.any { it.id == TOGGLE_TV_OUTPUT || it.id == VideoAspectMode.COVER.name })
        assertEquals(VideoAspectMode.entries.size - 1, options.size)
    }

    @Test
    fun platformRateLimitHintIsDistinctFromPlayerAndDecoderErrors() {
        val live = LiveRoomUiState(room = room)
        val failed = live.afterResolveFailure("解析直播流失败：请求过快，请稍后重试", 30_000L, null)
        assertTrue(failed.tvRequestLimited())
        assertEquals(TvTransport.WAIT, failed.tvTransport(10_000L))
        assertTrue(live.copy(roomDetailFailed = true, errorMessage = "HTTP 429").tvRequestLimited())
        assertFalse(live.copy(errorMessage = "HTTP 429").tvRequestLimited())
        assertFalse(failed.copy(errorMessage = "视频格式不支持").tvRequestLimited())
        assertFalse(failed.copy(errorMessage = "https://example.invalid/429").tvRequestLimited())
        assertFalse(live.tvRequestLimited())
    }

    @Test
    fun displayToggleIsAnActionIndependentOfTheSelectedAspect() {
        val live = LiveRoomUiState(room = room)
        val aspect = TvPlayerControl.ASPECT
        for (on in listOf(false, true)) {
            val options = aspect.choices(live, null, textureOutput = on)
            assertEquals(live.aspectMode.name, options.single { it.selected }.id)
            val action = options.single { it.id == TOGGLE_TV_OUTPUT }
            assertEquals(on, "恢复" in action.label)
            val focus = TvPlayerFocus(aspect, action.id)
            val move = focus.move(TvPlayerKey.OK, false, TvTransport.STOP, options)
            assertEquals(TvPlayerEffect.Choose(aspect, action.id), move.effect)
            assertEquals(TvPlayerFocus(aspect), move.focus)
        }
    }

    private fun TvPlayerFocus.press(
        key: TvPlayerKey,
        transport: TvTransport = TvTransport.STOP,
        canZap: Boolean = true
    ) = move(key, canZap, transport, choices)

    @Test fun okAndMenuOpenAndDismissWithoutInterruptingPlayback() {
        for (key in listOf(TvPlayerKey.OK, TvPlayerKey.MENU)) {
            assertEquals(TvPlayerMove(bar), hidden.press(key))
            assertEquals(TvPlayerMove(hidden), bar.press(key))
        }
        assertEquals(TvPlayerMove(hidden), line.copy(optionId = "b").press(TvPlayerKey.MENU))
    }

    @Test fun backClosesOneLayerAtATime() {
        val options = line.press(TvPlayerKey.OK).focus
        assertEquals("b", options.optionId)
        assertEquals(TvPlayerMove(line), options.press(TvPlayerKey.BACK))
        assertEquals(TvPlayerMove(hidden), line.press(TvPlayerKey.BACK))
        assertEquals(TvPlayerEffect.Exit, hidden.press(TvPlayerKey.BACK).effect)
    }

    @Test fun everyButtonIsReachableWithHorizontalKeysAndFocusWraps() {
        var current = bar
        for (control in TvPlayerControl.entries) {
            assertEquals(control, current.control)
            current = current.press(TvPlayerKey.RIGHT).focus
        }
        assertEquals(bar, current)
        assertEquals(TvPlayerControl.TIMER, bar.press(TvPlayerKey.LEFT).focus.control)
        assertEquals(TvPlayerControl.PLAYBACK, hidden.press(TvPlayerKey.RIGHT).focus.control)
    }

    @Test fun upIsPreviousAndDownIsNextExceptWhenChoosingAnOption() {
        for (focus in listOf(hidden, bar, line)) {
            assertEquals(TvPlayerEffect.Zap(-1), focus.press(TvPlayerKey.UP).effect)
            assertEquals(TvPlayerEffect.Zap(1), focus.press(TvPlayerKey.DOWN).effect)
            assertNull(focus.press(TvPlayerKey.UP, canZap = false).effect)
        }
        val menu = line.copy(optionId = "b")
        assertEquals(TvPlayerMove(line.copy(optionId = "a")), menu.press(TvPlayerKey.UP))
        assertEquals(TvPlayerMove(line.copy(optionId = "c")), menu.press(TvPlayerKey.DOWN))
        assertEquals(TvPlayerEffect.Zap(-1), menu.press(TvPlayerKey.PREVIOUS).effect)
        assertEquals(TvPlayerEffect.Zap(1), menu.press(TvPlayerKey.NEXT).effect)
        assertEquals(TvPlayerMove(menu), menu.press(TvPlayerKey.NEXT, canZap = false))
    }

    @Test fun choosingTheActiveLineOrBackingOutDoesNotReconnect() {
        val menu = line.press(TvPlayerKey.OK).focus
        assertEquals(TvPlayerMove(line), menu.press(TvPlayerKey.OK))
        val first = menu.press(TvPlayerKey.UP).focus
        assertEquals(first, first.press(TvPlayerKey.UP).focus)
        assertEquals(TvPlayerMove(line), first.press(TvPlayerKey.LEFT))
        val change = TvPlayerMove(line, TvPlayerEffect.Choose(TvPlayerControl.LINE, "a"))
        assertEquals(change, first.press(TvPlayerKey.RIGHT))
        assertEquals(change, first.move(TvPlayerKey.OK, true, TvTransport.STOP, choices.reversed()))
        assertEquals(TvPlayerMove(line), first.move(TvPlayerKey.OK, true, TvTransport.STOP, choices.drop(1)))
        assertEquals(TvPlayerMove(line), line.move(TvPlayerKey.OK, true, TvTransport.STOP))
    }

    @Test fun holdingKeysCannotDoubleToggleZapOrChangeASelection() {
        val gate = TvPlayerRepeatGate()
        assertTrue(gate.accept(TvPlayerKey.OK, 0, 100, hidden))
        assertFalse(gate.accept(TvPlayerKey.OK, 0, 130, bar))
        assertFalse(gate.accept(TvPlayerKey.OK, 1, 900, bar))
        assertTrue(gate.accept(TvPlayerKey.UP, 0, 1000, hidden))
        assertFalse(gate.accept(TvPlayerKey.UP, 1, 1900, hidden))
        assertFalse(TvPlayerRepeatGate().accept(TvPlayerKey.DOWN, 5, 2000, hidden))
        assertTrue(gate.accept(TvPlayerKey.RIGHT, 0, 2100, line.copy(optionId = "a")))
        assertFalse(gate.accept(TvPlayerKey.RIGHT, 1, 2400, line))
    }

    @Test fun holdingDirectionsScrollsAtABoundedRateInsideTheCurrentLayer() {
        val gate = TvPlayerRepeatGate()
        val menu = line.copy(optionId = "b")
        assertTrue(gate.accept(TvPlayerKey.RIGHT, 0, 0, bar))
        assertFalse(gate.accept(TvPlayerKey.RIGHT, 1, 100, bar))
        assertTrue(gate.accept(TvPlayerKey.RIGHT, 2, 140, bar))
        assertTrue(gate.accept(TvPlayerKey.DOWN, 0, 200, menu))
        assertTrue(gate.accept(TvPlayerKey.DOWN, 1, 400, menu))
        assertFalse(gate.accept(TvPlayerKey.DOWN, 2, 800, bar))
    }

    @Test fun mediaKeysDoNotInvertAnExplicitCommandOrBypassRetryCooldown() {
        assertNull(hidden.press(TvPlayerKey.PLAY).effect)
        assertNull(hidden.press(TvPlayerKey.STOP, TvTransport.PLAY).effect)
        assertEquals(TvPlayerEffect.TogglePlayback, hidden.press(TvPlayerKey.STOP).effect)
        assertEquals(TvPlayerEffect.TogglePlayback, hidden.press(TvPlayerKey.PLAY, TvTransport.PLAY).effect)
        assertEquals(TvPlayerEffect.Retry, hidden.press(TvPlayerKey.PLAY, TvTransport.RETRY).effect)
        assertNull(hidden.press(TvPlayerKey.TOGGLE, TvTransport.WAIT).effect)
        val retry = hidden.press(TvPlayerKey.OK, TvTransport.WAIT).focus
        assertEquals(TvPlayerControl.PLAYBACK, retry.control)
        assertEquals(TvPlayerMove(retry), retry.press(TvPlayerKey.OK, TvTransport.WAIT))
        assertEquals(TvPlayerMove(hidden, TvPlayerEffect.Retry), retry.press(TvPlayerKey.OK, TvTransport.RETRY))
    }

    @Test fun offlineAndResolveFailuresRespectTheBridgesMonotonicDeadlines() {
        val offline = LiveRoomUiState(room = room.copy(status = LiveStatus.OFFLINE), roomRetryAtMs = 5000)
        val failed = LiveRoomUiState(room = room, errorMessage = "网络异常", resolveRetryAtMs = 5000)
        for (state in listOf(offline, failed)) {
            assertEquals(TvTransport.WAIT, state.tvTransport(4999))
            assertEquals(TvTransport.RETRY, state.tvTransport(5000))
            assertEquals(TvTransport.WAIT, state.copy(isLoadingRoom = true).tvTransport(6000))
        }
        assertEquals(TvTransport.RETRY, offline.copy(roomDetailFailed = true, roomRetryAtMs = null).tvTransport(0))
        assertEquals(TvTransport.STOP, LiveRoomUiState(room = room, isBuffering = true).tvTransport(0))
        assertEquals(TvTransport.PLAY, LiveRoomUiState(room = room).tvTransport(0))
    }

    @Test fun fullHdFailureAllowsExplicitOverrideEvenWhenThereIsOnlyOneHigherTier() {
        val only = StreamQuality("original", "原画4K")
        val cdn = StreamLine("a", "线路一")
        val stream = PlayableStream(
            room.platform, room.roomId, room.realRoomId, listOf(only), listOf(cdn), only, cdn,
            url = "https://example.invalid/stream"
        )
        val live = LiveRoomUiState(room = room, stream = stream, errorMessage = TV_FULL_HD_UNAVAILABLE)
        val quality = TvPlayerControl.QUALITY
        val options = quality.choices(live, null)
        assertFalse(options.single().selected)
        assertEquals(TvTransport.RETRY, live.tvTransport(0))
        val move = TvPlayerFocus(quality, only.id).move(TvPlayerKey.OK, false, live.tvTransport(0), options)
        assertEquals(TvPlayerEffect.Choose(quality, only.id), move.effect)
        val playing = quality.choices(live.copy(errorMessage = null), null)
        assertTrue(playing.single().selected)
        val pin = TvPlayerFocus(quality, only.id).move(TvPlayerKey.OK, false, TvTransport.STOP, playing)
        assertEquals(TvPlayerEffect.Choose(quality, only.id), pin.effect)
    }

    @Test fun remoteCannotEnterAudioOnlyModeAndShowsTheActualFailoverLine() {
        val video = StreamQuality("720", "超清")
        val lines = listOf(StreamLine("a", "线路一"), StreamLine("b", "线路二"))
        val stream = PlayableStream(
            room.platform, room.roomId, room.realRoomId,
            listOf(video, StreamQuality("audio_only", "纯音频")), lines,
            video, lines.first(), url = "https://example.invalid/stream"
        )
        val state = LiveRoomUiState(room = room, stream = stream, activePlaybackLine = lines.last())
        assertEquals(listOf(video.id), TvPlayerControl.QUALITY.choices(state, null).map { it.id })
        assertEquals("b", TvPlayerControl.LINE.choices(state, null).single { it.selected }.id)

        val node = TvPlayerControl.NODE
        assertTrue(node.choices(state, null).isEmpty())
        val playing = state.copy(hasPlayer = true)
        assertTrue(node.choices(playing.copy(errorMessage = "断开"), null).isEmpty())
        val options = node.choices(playing, null)
        val button = TvPlayerFocus(node)
        val open = button.move(TvPlayerKey.OK, true, TvTransport.STOP, options)
        assertNull(open.effect)
        assertEquals("node", open.focus.optionId)
        val closed = open.focus.move(TvPlayerKey.OK, true, TvTransport.STOP, emptyList())
        assertEquals(TvPlayerMove(button), closed)
    }

    @Test fun nodePanelRequiresExplicitConfirmationAndKeepsRemoteBackAndChannelBindings() {
        val button = TvPlayerFocus(TvPlayerControl.NODE)
        val panel = button.press(TvPlayerKey.OK).focus
        assertEquals(TvPlayerMove(panel, TvPlayerEffect.QueryNode), panel.press(TvPlayerKey.OK))
        for (key in listOf(TvPlayerKey.RIGHT, TvPlayerKey.UP, TvPlayerKey.DOWN)) {
            assertEquals(TvPlayerMove(panel), panel.press(key))
        }
        assertEquals(TvPlayerMove(button), panel.press(TvPlayerKey.BACK))
        assertEquals(TvPlayerMove(button), panel.press(TvPlayerKey.LEFT))
        assertEquals(TvPlayerMove(hidden), panel.press(TvPlayerKey.MENU))
        assertEquals(TvPlayerEffect.Zap(1), panel.press(TvPlayerKey.NEXT).effect)
    }

    private val firstIp = InetAddress.getByAddress(byteArrayOf(1, 2, 3, 4))
    private val secondIp = InetAddress.getByAddress(byteArrayOf(5, 6, 7, 8))
    private val region = IpRegion("测试地区", "测试网络")

    private fun node(hls: Boolean = false, media: PlaybackEndpoint? = null) = PlaybackDetails(
        generation = 1, playback = PlaybackEndpoint("https://example.invalid/live?token=test", firstIp, 443),
        media = media, line = StreamLine("a", "线路一"), isHls = hls, location = "", network = "",
        speeds = emptyList(), mediaBitrateBps = null, totalBytes = 0, bufferMs = 0, liveOffsetMs = null,
        speed = 1f, videoCodec = "", videoProfile = "", width = 0, height = 0, sourceFps = null,
        renderedFps = null, rendered = null, dropped = null, audioCodec = "", sampleRate = null,
        channels = null, recoveries = 0
    ).tvPlayerNode()

    @Test fun actualSegmentPeerWinsAndChangingSignedUrlsDoesNotResetTheNode() {
        assertEquals(TvNodeTransport.FLV, node().transport)
        assertEquals(TvNodeTransport.PLAYLIST, node(hls = true).transport)
        val first = node(true, PlaybackEndpoint("https://example.invalid/1.ts?sig=a", secondIp, 443))
        val next = node(true, PlaybackEndpoint("https://example.invalid/2.ts?sig=b", secondIp, 443))
        assertEquals(first, next)
        assertEquals(TvNodeTransport.SEGMENT, first.transport)
        assertEquals(secondIp, first.address)
        assertEquals("5.6.7.8:443", first.addressLabel)
        assertFalse(first.toString().contains("sig="))
    }

    @Test fun blockedAddressesAndHlsPlaylistsNeverReachTheProvider() = runTest {
        var calls = 0
        val panel = TvPlayerNodePanel(this, { it == firstIp }) {
            calls++
            region
        }
        val current = node()
        for (item in listOf(
            null, current.copy(address = null), current.copy(viaProxy = true),
            current.copy(address = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 1))), node(hls = true)
        )) {
            panel.bind(item)
            assertFalse(panel.canQuery)
            panel.confirm(panel.node)
        }
        advanceUntilIdle()
        assertEquals(0, calls)
        assertEquals(TvNodeLookup.Idle, panel.result)
    }

    @Test fun bindingIsLocalAndConfirmingTwiceStartsOneLookupForTheDisplayedPeer() = runTest {
        val calls = mutableListOf<InetAddress>()
        val panel = TvPlayerNodePanel(this, { true }) { address ->
            calls.add(address)
            delay(500)
            region
        }
        panel.bind(node())
        advanceUntilIdle()
        assertTrue(calls.isEmpty())
        assertTrue(panel.canQuery)
        panel.confirm(panel.node)
        panel.confirm(panel.node)
        runCurrent()
        assertEquals(TvNodeLookup.Loading, panel.result)
        panel.bind(node())
        panel.confirm(panel.node)
        advanceUntilIdle()
        assertEquals(TvNodeLookup.Found(region), panel.result)
        panel.confirm(panel.node)
        advanceUntilIdle()
        assertEquals(listOf(firstIp), calls)
    }

    @Test fun networkFailuresAllowManualRetryWithoutAutomaticTraffic() = runTest {
        var calls = 0
        val panel = TvPlayerNodePanel(this, { true }) {
            when (++calls) {
                1 -> throw IOException("模拟网络错误")
                2 -> null
                3 -> IpRegion("", "")
                else -> region
            }
        }
        repeat(3) { index ->
            panel.bind(node())
            panel.confirm(panel.node)
            advanceUntilIdle()
            assertEquals(index + 1, calls)
            assertEquals(TvNodeLookup.Failed, panel.result)
            assertTrue(panel.canQuery)
        }
        panel.confirm(panel.node)
        advanceUntilIdle()
        assertEquals(TvNodeLookup.Found(region), panel.result)
    }

    @Test fun sourceChangeBackgroundAndDismissalCancelAndNeverReplayConsent() = runTest {
        var started = 0
        var cancelled = 0
        val panel = TvPlayerNodePanel(this, { true }) {
            started++
            try { awaitCancellation() } finally { cancelled++ }
        }
        val first = node()
        val newSource = first.copy(generation = 2)
        val newLine = newSource.copy(lineId = "b")
        panel.bind(first)
        for (next in listOf(newSource, newLine, newLine.copy(address = secondIp), null)) {
            val previous = started
            panel.confirm(panel.node)
            runCurrent()
            assertEquals(previous + 1, started)
            panel.bind(next)
            runCurrent()
            assertEquals(previous + 1, started)
            assertEquals(started, cancelled)
            assertEquals(TvNodeLookup.Idle, panel.result)
        }
        panel.bind(first)
        runCurrent()
        assertEquals(4, started)
        panel.confirm(panel.node)
        runCurrent()
        panel.close()
        panel.bind(first)
        panel.confirm(panel.node)
        advanceUntilIdle()
        assertEquals(5, started)
        assertEquals(5, cancelled)
        assertNull(panel.node)
        assertFalse(panel.canQuery)
    }

    @Test fun staleConfirmationAndLateResultsCannotCrossAConnectionChange() = runTest {
        val old = node()
        val current = node(true, PlaybackEndpoint("https://example.invalid/1.ts", secondIp, 443))
        val calls = mutableListOf<InetAddress>()
        val panel = TvPlayerNodePanel(this, { true }) { ip ->
            calls.add(ip)
            if (ip == firstIp) {
                try { awaitCancellation() } catch (_: CancellationException) { IpRegion("旧节点", "") }
            } else region
        }
        panel.bind(old)
        panel.confirm(old)
        runCurrent()
        panel.bind(current)
        panel.confirm(old)
        runCurrent()
        assertEquals(TvNodeLookup.Idle, panel.result)
        assertEquals(listOf(firstIp), calls)
        panel.confirm(current)
        advanceUntilIdle()
        assertEquals(listOf(firstIp, secondIp), calls)
        assertEquals(TvNodeLookup.Found(region), panel.result)
    }

    @Test fun followAndDanmakuStayOnTheirButtonAndTimerCanBeResetOrCancelled() {
        val follow = TvPlayerFocus(TvPlayerControl.FOLLOW)
        val chat = TvPlayerFocus(TvPlayerControl.DANMAKU)
        assertEquals(TvPlayerMove(follow, TvPlayerEffect.ToggleFollow), follow.press(TvPlayerKey.OK))
        assertEquals(TvPlayerMove(chat, TvPlayerEffect.ToggleDanmaku), chat.press(TvPlayerKey.OK))
        val timer = TvPlayerControl.TIMER
        val options = timer.choices(LiveRoomUiState(room = room), PlaybackSleepTimer(30, 1_800_000))
        val selected = TvPlayerFocus(timer).move(TvPlayerKey.OK, true, TvTransport.PLAY, options).focus
        assertEquals("30", selected.optionId)
        for (id in listOf("30", "0")) {
            val result = selected.copy(optionId = id).move(TvPlayerKey.OK, true, TvTransport.PLAY, options)
            assertEquals(TvPlayerEffect.Choose(timer, id), result.effect)
        }
    }

    @Test fun mapStandardRemoteAndGamepadCodesWhileLeavingSystemKeysAlone() {
        assertEquals(TvPlayerKey.OK, tvPlayerKey(KeyEvent.KEYCODE_DPAD_CENTER))
        assertEquals(TvPlayerKey.OK, tvPlayerKey(KeyEvent.KEYCODE_BUTTON_A))
        assertEquals(TvPlayerKey.PREVIOUS, tvPlayerKey(KeyEvent.KEYCODE_CHANNEL_UP))
        assertEquals(TvPlayerKey.NEXT, tvPlayerKey(KeyEvent.KEYCODE_CHANNEL_DOWN))
        assertEquals(TvPlayerKey.TOGGLE, tvPlayerKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
        assertEquals(TvPlayerKey.STOP, tvPlayerKey(KeyEvent.KEYCODE_MEDIA_PAUSE))
        for (code in listOf(
            KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent.KEYCODE_VOLUME_MUTE, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_POWER
        )) assertNull(tvPlayerKey(code))
    }
}
