package io.github.kasuganobot.stream.tv

import android.os.SystemClock
import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kasuganobot.stream.core.model.DecodeMode
import io.github.kasuganobot.stream.core.model.VideoAspectMode
import io.github.kasuganobot.stream.core.model.matchesSameRoom
import io.github.kasuganobot.stream.player.LocalTvTextureOutput
import io.github.kasuganobot.stream.ui.StreamUiBridge
import kotlinx.coroutines.delay

@Composable
internal fun TvPlayer(
    bridge: StreamUiBridge,
    session: Int,
    canZap: Boolean,
    onZap: (Int) -> Unit,
    onExit: () -> Unit
) {
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        val prefs = bridge.preferences.collectAsStateWithLifecycle()
        val textureOutput by remember(prefs) { derivedStateOf { prefs.value.tvTextureOutput } }
        // The video surface stays mounted while menus, stream details and focus change.
        CompositionLocalProvider(LocalTvTextureOutput provides textureOutput) {
            bridge.videoAndDanmakuContent(Modifier.fillMaxSize())
        }
        // Keep the surface and IR repeat history across a zap. Only the OSD belongs to the room.
        val gate = remember { TvPlayerRepeatGate() }
        key(session) { TvPlayerRemote(bridge, gate, textureOutput, canZap, onZap, onExit) }
    }
}

@Composable
private fun TvPlayerRemote(
    bridge: StreamUiBridge,
    gate: TvPlayerRepeatGate,
    textureOutput: Boolean,
    canZap: Boolean,
    onZap: (Int) -> Unit,
    onExit: () -> Unit
) {
    val live by bridge.liveRoomState.collectAsStateWithLifecycle()
    val timer by bridge.sleepTimer.collectAsStateWithLifecycle()
    val requester = remember { FocusRequester() }
    var focus by remember { mutableStateOf(TvPlayerFocus()) }
    var intro by remember { mutableStateOf(true) }
    var interaction by remember { mutableIntStateOf(0) }

    // A single wakeup enables retry. The stream and the UI share the elapsed-realtime deadline.
    val retryAt = live.roomRetryAtMs ?: live.resolveRetryAtMs
    var now by remember(retryAt) { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(retryAt) {
        if (retryAt != null) {
            delay((retryAt - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            now = SystemClock.elapsedRealtime()
        }
    }
    val transport = live.tvTransport(now)
    val textureAvailable = LocalView.current.isHardwareAccelerated
    val options = remember(
        focus.control, live.stream, live.displayedLine, live.aspectMode, live.decodeMode, timer,
        live.canShowPlaybackDetails, live.errorMessage, textureOutput, textureAvailable
    ) {
        focus.control?.choices(live, timer, textureOutput, textureAvailable).orEmpty()
    }
    val nodePanel = if (focus.control == TvPlayerControl.NODE && focus.optionId != null && live.canShowPlaybackDetails) {
        key(bridge, live.displayedLine?.id, live.stream?.currentQuality?.id) {
            rememberTvPlayerNodePanel(bridge)
        }
    } else null
    // A socket change can arrive between drawing the prompt and receiving the key.
    val displayedNode = nodePanel?.node
    LaunchedEffect(focus.optionId, options) {
        if (focus.optionId != null && options.none { it.id == focus.optionId }) {
            focus = focus.copy(optionId = null)
        }
    }
    LaunchedEffect(interaction) {
        if (intro || focus.control != null) {
            delay(when {
                intro -> 3_500L
                focus.optionId != null -> 20_000L
                else -> 7_000L
            })
            intro = false
            focus = TvPlayerFocus()
        }
    }
    val cinema = !intro && focus.control == null && live.isPlaying &&
        live.stallRecoveryNotice == null && live.errorMessage == null
    DisposableEffect(bridge, cinema) {
        if (cinema) bridge.setCinemaVideoOnlyState(true)
        onDispose { if (cinema) bridge.setCinemaVideoOnlyState(false) }
    }

    fun dispatch(key: TvPlayerKey, from: TvPlayerFocus = focus) {
        val move = bridge.playerMove(key, from, canZap, textureAvailable)
        if (move.focus.optionId == null) nodePanel?.close()
        intro = false
        interaction++
        focus = move.focus
        when (val effect = move.effect) {
            TvPlayerEffect.Exit -> onExit()
            is TvPlayerEffect.Zap -> onZap(effect.delta)
            TvPlayerEffect.TogglePlayback -> bridge.togglePlayStop()
            TvPlayerEffect.Retry -> bridge.reloadStream()
            TvPlayerEffect.ToggleDanmaku -> bridge.updateDanmakuConfig { it.copy(enabled = !it.enabled) }
            TvPlayerEffect.ToggleFollow -> bridge.toggleTvFollow()
            TvPlayerEffect.QueryNode -> nodePanel?.confirm(displayedNode)
            is TvPlayerEffect.Choose -> bridge.applyTvChoice(effect)
            null -> Unit
        }
    }

    BackHandler { dispatch(TvPlayerKey.BACK) }
    LaunchedEffect(requester) { requester.requestFocus() }
    val toggleMenu by rememberUpdatedState { dispatch(TvPlayerKey.MENU) }
    Box(
        Modifier.fillMaxSize()
            .focusRequester(requester)
            .onPreviewKeyEvent { event ->
                val native = event.nativeKeyEvent
                val key = tvPlayerKey(native.keyCode) ?: return@onPreviewKeyEvent false
                if (native.action == KeyEvent.ACTION_DOWN && gate.accept(key, native.repeatCount, native.eventTime, focus)) {
                    dispatch(key)
                }
                // Consume both edges so the same media key cannot also reach the default handler.
                true
            }
            .focusable()
            .pointerInput(Unit) { detectTapGestures { toggleMenu() } }
    ) {
        if (!cinema) {
            TvPlayerPanels(bridge, live, timer, transport, focus, options, canZap, intro, nodePanel) {
                dispatch(TvPlayerKey.OK, it)
            }
        }
    }
}

// Read again at dispatch in case a decoder fallback, renewal or user stop raced recomposition.
private fun StreamUiBridge.playerMove(
    key: TvPlayerKey, focus: TvPlayerFocus, canZap: Boolean, textureAvailable: Boolean
): TvPlayerMove {
    val live = liveRoomState.value
    val options = focus.control?.choices(live, sleepTimer.value, preferences.value.tvTextureOutput, textureAvailable).orEmpty()
    return focus.move(key, canZap, live.tvTransport(SystemClock.elapsedRealtime()), options)
}

private fun StreamUiBridge.toggleTvFollow() {
    val live = liveRoomState.value
    val room = live.room ?: return
    if (live.isLoadingRoom || live.roomDetailFailed) return
    setFollow(room, followedRooms.value.none { it.matchesSameRoom(room) })
}

private fun StreamUiBridge.applyTvChoice(choice: TvPlayerEffect.Choose) {
    val stream = liveRoomState.value.stream
    when (choice.control) {
        TvPlayerControl.QUALITY -> stream?.qualities?.firstOrNull { it.id == choice.id && !it.isAudioOnly }?.let(::selectQuality)
        TvPlayerControl.LINE -> stream?.lines?.firstOrNull { it.id == choice.id }?.let(::selectLine)
        TvPlayerControl.ASPECT -> if (choice.id == TOGGLE_TV_OUTPUT) {
            updatePreferences { it.copy(tvTextureOutput = !it.tvTextureOutput) }
        } else setAspectMode(VideoAspectMode.valueOf(choice.id))
        TvPlayerControl.DECODE -> setDecodeMode(DecodeMode.valueOf(choice.id))
        TvPlayerControl.TIMER -> setSleepTimer(choice.id.toInt().takeIf { it > 0 })
        else -> Unit
    }
}

internal fun tvPlayerKey(code: Int): TvPlayerKey? = when (code) {
    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
    KeyEvent.KEYCODE_BUTTON_A -> TvPlayerKey.OK
    KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO -> TvPlayerKey.MENU
    KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_BUTTON_B -> TvPlayerKey.BACK
    KeyEvent.KEYCODE_DPAD_LEFT -> TvPlayerKey.LEFT
    KeyEvent.KEYCODE_DPAD_RIGHT -> TvPlayerKey.RIGHT
    KeyEvent.KEYCODE_DPAD_UP -> TvPlayerKey.UP
    KeyEvent.KEYCODE_DPAD_DOWN -> TvPlayerKey.DOWN
    KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_PAGE_UP -> TvPlayerKey.PREVIOUS
    KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_PAGE_DOWN -> TvPlayerKey.NEXT
    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE -> TvPlayerKey.TOGGLE
    KeyEvent.KEYCODE_MEDIA_PLAY -> TvPlayerKey.PLAY
    KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP -> TvPlayerKey.STOP
    else -> null // Android handles BackHandler, system volume, Home and unclaimed keys.
}
