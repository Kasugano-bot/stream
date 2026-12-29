package io.github.kasuganobot.stream.tv

import android.view.KeyEvent
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.model.PlaybackSleepTimer
import io.github.kasuganobot.stream.core.model.StreamLine
import io.github.kasuganobot.stream.core.model.StreamQuality
import io.github.kasuganobot.stream.ui.LiveRoomUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
