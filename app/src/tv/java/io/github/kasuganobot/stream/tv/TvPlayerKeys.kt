package io.github.kasuganobot.stream.tv

import io.github.kasuganobot.stream.core.media.TV_FULL_HD_UNAVAILABLE
import io.github.kasuganobot.stream.core.model.DecodeMode
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.PlaybackSleepTimer
import io.github.kasuganobot.stream.core.model.VideoAspectMode
import io.github.kasuganobot.stream.player.forVideoOutput
import io.github.kasuganobot.stream.ui.LiveRoomUiState

internal enum class TvPlayerKey {
    OK, MENU, BACK, LEFT, RIGHT, UP, DOWN, PREVIOUS, NEXT, TOGGLE, PLAY, STOP
}

internal enum class TvPlayerControl(val title: String) {
    HIDE("收起"), PLAYBACK("播放"), QUALITY("清晰度"), LINE("线路"), ASPECT("画面"),
    DECODE("解码"), DANMAKU("弹幕"), FOLLOW("关注"), NODE("节点"), TIMER("定时")
}

internal enum class TvTransport(val label: String) {
    STOP("停止"), PLAY("播放"), RETRY("重试"), WAIT("稍候")
}

internal fun LiveRoomUiState.tvTransport(nowMs: Long): TvTransport = when {
    room == null -> TvTransport.WAIT
    roomDetailFailed || roomRetryAtMs != null || room.status == LiveStatus.OFFLINE ->
        if (canRecheckRoom(nowMs)) TvTransport.RETRY else TvTransport.WAIT
    errorMessage != null || resolveRetryAtMs != null ->
        if (canRetryResolve(nowMs)) TvTransport.RETRY else TvTransport.WAIT
    hasPlaybackRequest() -> TvTransport.STOP
    else -> TvTransport.PLAY
}

internal data class TvPlayerChoice(val id: String, val label: String, val selected: Boolean)

internal const val TOGGLE_TV_OUTPUT = "toggle_output"

internal fun TvPlayerControl.choices(
    live: LiveRoomUiState,
    timer: PlaybackSleepTimer?,
    textureOutput: Boolean = false,
    textureAvailable: Boolean = true
): List<TvPlayerChoice> = when (this) {
    TvPlayerControl.QUALITY -> live.stream?.qualities.orEmpty()
        .filterNot { it.isAudioOnly }
        .map {
            val rate = if (it.bitrate > 0) "  ·  ${it.bitrate} kbps" else ""
            val active = live.errorMessage != TV_FULL_HD_UNAVAILABLE && it.id == live.stream?.currentQuality?.id
            TvPlayerChoice(it.id, it.name + rate, active)
        }
    TvPlayerControl.LINE -> live.stream?.lines.orEmpty().map {
        TvPlayerChoice(it.id, it.name, it.id == live.displayedLine?.id)
    }
    TvPlayerControl.ASPECT -> buildList {
        val active = live.aspectMode.forVideoOutput(textureAvailable)
        for (mode in VideoAspectMode.entries) {
            if (mode == mode.forVideoOutput(textureAvailable)) add(TvPlayerChoice(mode.name, mode.displayName, mode == active))
        }
        if (textureAvailable) {
            add(TvPlayerChoice(TOGGLE_TV_OUTPUT, if (textureOutput) "恢复系统输出" else "切换兼容显示（黑屏时）", false))
        }
    }
    TvPlayerControl.DECODE -> DecodeMode.entries.map {
        TvPlayerChoice(it.name, it.displayName, it == live.decodeMode)
    }
    TvPlayerControl.NODE -> if (live.canShowPlaybackDetails) {
        listOf(TvPlayerChoice("node", "查看播放节点", false))
    } else emptyList()
    TvPlayerControl.TIMER -> listOf(0, 15, 30, 45, 60, 90, 120).map {
        TvPlayerChoice(it.toString(), if (it == 0) "关闭定时" else "$it 分钟", it == (timer?.minutes ?: 0))
    }
    else -> emptyList()
}

internal sealed interface TvPlayerEffect {
    data object Exit : TvPlayerEffect
    data object TogglePlayback : TvPlayerEffect
    data object Retry : TvPlayerEffect
    data object ToggleFollow : TvPlayerEffect
    data object ToggleDanmaku : TvPlayerEffect
    data object QueryNode : TvPlayerEffect
    data class Zap(val delta: Int) : TvPlayerEffect
    data class Choose(val control: TvPlayerControl, val id: String) : TvPlayerEffect
}

internal data class TvPlayerMove(val focus: TvPlayerFocus, val effect: TvPlayerEffect? = null)

/** Keep the focused ID across source refreshes. A stale index must never select a different CDN. */
internal data class TvPlayerFocus(
    val control: TvPlayerControl? = null,
    val optionId: String? = null
) {
    fun move(
        key: TvPlayerKey,
        canZap: Boolean,
        transport: TvTransport,
        options: List<TvPlayerChoice> = emptyList()
    ): TvPlayerMove {
        val hidden = TvPlayerFocus()
        val start = if (transport == TvTransport.STOP) TvPlayerControl.HIDE else TvPlayerControl.PLAYBACK
        val bar = copy(optionId = null)
        fun zap(delta: Int) = if (canZap) {
            TvPlayerMove(hidden, TvPlayerEffect.Zap(delta))
        } else {
            TvPlayerMove(if (control == null) TvPlayerFocus(start) else this)
        }
        fun playback() = when (transport) {
            TvTransport.STOP, TvTransport.PLAY -> TvPlayerMove(hidden, TvPlayerEffect.TogglePlayback)
            TvTransport.RETRY -> TvPlayerMove(hidden, TvPlayerEffect.Retry)
            TvTransport.WAIT -> TvPlayerMove(this)
        }

        when (key) {
            TvPlayerKey.BACK -> return when {
                optionId != null -> TvPlayerMove(bar)
                control != null -> TvPlayerMove(hidden)
                else -> TvPlayerMove(hidden, TvPlayerEffect.Exit)
            }
            TvPlayerKey.MENU -> return TvPlayerMove(if (control == null) TvPlayerFocus(start) else hidden)
            TvPlayerKey.PREVIOUS -> return zap(-1)
            TvPlayerKey.NEXT -> return zap(1)
            TvPlayerKey.TOGGLE -> return playback()
            TvPlayerKey.STOP -> return if (transport == TvTransport.STOP) playback() else TvPlayerMove(this)
            TvPlayerKey.PLAY -> return if (transport != TvTransport.STOP) playback() else TvPlayerMove(this)
            else -> Unit
        }
        if (control != null && optionId != null) {
            val index = options.indexOfFirst { it.id == optionId }
            if (index < 0 || key == TvPlayerKey.LEFT) return TvPlayerMove(bar)
            // Unlike a setting, sending the displayed node IP requires an explicit confirmation.
            if (control == TvPlayerControl.NODE) {
                return TvPlayerMove(this, if (key == TvPlayerKey.OK) TvPlayerEffect.QueryNode else null)
            }
            if (key == TvPlayerKey.OK || key == TvPlayerKey.RIGHT) {
                // Confirming the current quality pins it against a pending automatic change.
                val unchanged = options[index].selected &&
                    control != TvPlayerControl.TIMER && control != TvPlayerControl.QUALITY
                return TvPlayerMove(bar, if (unchanged) null else TvPlayerEffect.Choose(control, optionId))
            }
            val delta = if (key == TvPlayerKey.UP) -1 else 1
            return TvPlayerMove(copy(optionId = options[(index + delta).coerceIn(options.indices)].id))
        }
        if (key == TvPlayerKey.UP) return zap(-1)
        if (key == TvPlayerKey.DOWN) return zap(1)
        if (key == TvPlayerKey.LEFT || key == TvPlayerKey.RIGHT) {
            val controls = TvPlayerControl.entries
            val direction = if (key == TvPlayerKey.LEFT) -1 else 1
            val index = ((control?.ordinal ?: 0) + direction + controls.size) % controls.size
            return TvPlayerMove(TvPlayerFocus(controls[index]))
        }
        return when (control) {
            null -> TvPlayerMove(TvPlayerFocus(start))
            TvPlayerControl.HIDE -> TvPlayerMove(hidden)
            TvPlayerControl.PLAYBACK -> playback()
            TvPlayerControl.DANMAKU -> TvPlayerMove(this, TvPlayerEffect.ToggleDanmaku)
            TvPlayerControl.FOLLOW -> TvPlayerMove(this, TvPlayerEffect.ToggleFollow)
            else -> {
                val current = options.firstOrNull { it.selected } ?: options.firstOrNull()
                TvPlayerMove(copy(optionId = current?.id))
            }
        }
    }
}

/** Only held navigation keys may repeat, never channel changes or actions. */
internal class TvPlayerRepeatGate {
    private var lastKey: TvPlayerKey? = null
    private var lastTime = 0L
    private var allowHold = false

    fun accept(key: TvPlayerKey, repeats: Int, timeMs: Long, focus: TvPlayerFocus): Boolean {
        val navigating = when (key) {
            TvPlayerKey.LEFT, TvPlayerKey.RIGHT -> focus.optionId == null
            TvPlayerKey.UP, TvPlayerKey.DOWN -> focus.optionId != null
            else -> false
        }
        if (repeats > 0) {
            if (!allowHold || !navigating || lastKey != key || timeMs - lastTime < 140L) return false
        } else {
            // Some IR receivers report a second key-down with a zero repeat count.
            if (!navigating && lastKey == key && timeMs - lastTime in 0L..119L) return false
            allowHold = navigating
        }
        lastKey = key
        lastTime = timeMs
        return true
    }
}
