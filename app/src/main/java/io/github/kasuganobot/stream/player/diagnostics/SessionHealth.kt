package io.github.kasuganobot.stream.player.diagnostics

internal enum class Phase { OPEN, PREPARING, PLAYING, PAUSED, SUPPRESSED, BUFFERING, RECOVERING, STOPPED }

internal data class WatchState(
    val phase: Phase = Phase.OPEN,
    val mode: WatchMode = WatchMode.VIDEO_UNKNOWN,
    val visibility: Visibility = Visibility.APP,
    val audio: Boolean = false,
    val video: Boolean = false,
    val muted: Boolean = false,
    val backgroundAllowed: Boolean = false,
    val service: Boolean = false,
    val interactive: Boolean? = null,
    val keyguard: Boolean? = null,
    val saver: Boolean? = null,
    val idle: Boolean? = null,
    val restricted: Boolean? = null,
    val lowPowerStandby: Boolean? = null
) {
    val playing get() = phase == Phase.PLAYING
    val listening get() = mode == WatchMode.AUDIO_ONLY || mode == WatchMode.VIDEO_DISABLED

    // Bound brief, completed buffers in PowerWindows. A pause, retry or changed workload
    // always starts over, even if the two adjacent minute readings otherwise look alike.
    fun keepsPowerWindow(next: WatchState): Boolean {
        if (mode != next.mode || visibility != next.visibility || video != next.video ||
            audio != next.audio || muted != next.muted || interactive != next.interactive
        ) return false
        return phase == next.phase || (playing && next.phase == Phase.BUFFERING) ||
            (phase == Phase.BUFFERING && next.playing)
    }

    fun describe() = "state=$phase mode=$mode view=$visibility screen=${interactive.flag()} lock=${keyguard.flag()}" +
        " bgAllowed=${backgroundAllowed.flag()} fgs=${service.flag()} audio=${audio.flag()} video=${video.flag()} mute=${muted.flag()}"
}

/**
 * Monotonic, main-thread session accounting. Include startup in wall time, never in rebuffer time.
 * A suspended app cannot observe whether playback continued, so long gaps break streaks and
 * are explicitly excluded rather than silently extrapolated from either endpoint.
 */
internal class SessionHealth(private val startMs: Long) {
    var state = WatchState()
        private set
    private var last = startMs
    private var firstPlay: Long? = null
    private var firstFrame: Long? = null
    var playedMs = 0L
        private set
    private var streak = 0L
    var longestMs = 0L
        private set
    private var pausedMs = 0L
    private var suppressedMs = 0L
    var bufferingMs = 0L
        private set
    private var buffering = 0L
    private var maxBufferingMs = 0L
    private var rebuffers = 0
    private var interruptions = 0
    // An interrupted source may enter STOPPED and PREPARING several times before it plays
    // again. Count that whole wait separately from time spent in Media3's BUFFERING state.
    private var currentRecoveryWaitMs = -1L
    private var recoveryWaitMs = 0L
    private var maxRecoveryWaitMs = 0L
    private var offRecoveryWaitMs = 0L
    private var backgroundPlayedMs = 0L
    private var offMs = 0L
    private var offPlayedMs = 0L
    private var offListenMs = 0L
    private var offWithoutServiceMs = 0L
    private var lockedPlayedMs = 0L
    private var offSaverMs = 0L
    private var offIdleMs = 0L
    private var offRestrictedMs = 0L
    private var offStandbyEnabledMs = 0L
    private var offBgDisabledMs = 0L
    private var offPauseMs = 0L
    private var offBufferMs = 0L
    private var offSuppressedMs = 0L
    private var offInterruptions = 0
    private var gaps = 0
    private var gapMs = 0L
    private var longestGap = 0L
    private val modes = LongArray(WatchMode.entries.size)
    private var lastOutput: Int? = null
    private var lastPulseMs = startMs
    private var pulseOff = false
    private var offAudioAdvanced = 0
    private var offAudioFlat = 0
    private var offUnobserved = 0
    private var recovering = false
    private var recovered = 0
    var refreshes = 0
        private set
    private var errors = 0
    private var lastErrorCode: Int? = null
    private var lastErrorAt: Long? = null
    private var lastErrorResumeMs: Long? = null
    private var resumedAfterError = 0
    val audio = AudioHealth(startMs)
    val restore = VideoRestoreHealth()
    var videoErrors = 0
    var unexpectedEnds = 0

    fun frame(now: Long) {
        if (firstFrame == null) firstFrame = (now - startMs).coerceAtLeast(0L)
        restore.frame(now, state)
    }

    fun refresh() {
        refreshes++
        recovering = true
    }

    fun playerError(now: Long, code: Int) {
        errors++
        lastErrorCode = code
        lastErrorAt = now
        lastErrorResumeMs = null
    }

    fun resetAudio() {
        lastOutput = null
        audio.resetDecoder()
    }

    /** A decoder output increment is evidence of audio progress, not of speaker audibility. */
    fun audioPulse(now: Long, output: Int?) {
        audio.observe(now, output)
        val prior = lastOutput
        if (pulseOff && state.interactive == false && state.playing && now - lastPulseMs in 1_000..PowerWindows.MAX_SAMPLE_GAP_MS) {
            when {
                prior == null || output == null || output < prior -> offUnobserved++
                output > prior -> offAudioAdvanced++
                else -> offAudioFlat++
            }
        }
        lastOutput = output
        pulseOff = state.interactive == false && state.playing
        lastPulseMs = now
    }

    /** Returns the unobserved interval in ms, if any. */
    fun update(now: Long, next: WatchState): Long {
        val before = state
        val dt = (now - last).coerceAtLeast(0L)
        last = maxOf(now, last)
        // The minute sampler deliberately sleeps during intentional pauses.
        val gap = before.phase != Phase.PAUSED && dt > PowerWindows.MAX_SAMPLE_GAP_MS
        restore.update(now, dt, before, next, gap)
        if (gap) {
            gaps++
            gapMs += dt
            longestGap = maxOf(longestGap, dt)
            streak = 0
            buffering = 0
            if (currentRecoveryWaitMs >= 0L) currentRecoveryWaitMs = 0L
            pulseOff = false
        } else {
            if (currentRecoveryWaitMs >= 0L) {
                currentRecoveryWaitMs += dt
                recoveryWaitMs += dt
                maxRecoveryWaitMs = maxOf(maxRecoveryWaitMs, currentRecoveryWaitMs)
                if (before.interactive == false) offRecoveryWaitMs += dt
            }
            if (before.interactive == false) {
                offMs += dt
                if (before.saver == true) offSaverMs += dt
                if (before.idle == true) offIdleMs += dt
                if (before.restricted == true) offRestrictedMs += dt
                if (before.lowPowerStandby == true) offStandbyEnabledMs += dt
                if (!before.backgroundAllowed) offBgDisabledMs += dt
                if (before.phase == Phase.PAUSED) offPauseMs += dt
                if (before.phase == Phase.BUFFERING) offBufferMs += dt
                if (before.phase == Phase.SUPPRESSED) offSuppressedMs += dt
            }
            when (before.phase) {
                Phase.PLAYING -> {
                    playedMs += dt
                    streak += dt
                    longestMs = maxOf(longestMs, streak)
                    modes[before.mode.ordinal] += dt
                    if (before.visibility == Visibility.BACKGROUND) backgroundPlayedMs += dt
                    if (before.keyguard == true) lockedPlayedMs += dt
                    if (before.interactive == false) {
                        offPlayedMs += dt
                        if (before.listening) offListenMs += dt
                        if (!before.service) offWithoutServiceMs += dt
                    }
                }
                Phase.PAUSED -> pausedMs += dt
                Phase.SUPPRESSED -> suppressedMs += dt
                Phase.BUFFERING -> {
                    bufferingMs += dt
                    buffering += dt
                    maxBufferingMs = maxOf(maxBufferingMs, buffering)
                }
                else -> Unit
            }
        }
        if (before.playing && !next.playing) {
            streak = 0
            if (next.phase != Phase.PREPARING && next.phase != Phase.PAUSED) {
                interruptions++
                if (before.interactive == false) offInterruptions++
            }
        }
        if (before.interactive != next.interactive || !next.playing || !before.playing) pulseOff = false
        if (next.phase == Phase.BUFFERING && before.phase != Phase.BUFFERING) rebuffers++
        if (next.phase != Phase.BUFFERING) buffering = 0
        when (next.phase) {
            Phase.BUFFERING, Phase.RECOVERING -> {
                if (firstPlay != null && currentRecoveryWaitMs < 0L) currentRecoveryWaitMs = 0L
            }
            // A standalone quality change or initial preparation doesn't start a wait.
            Phase.PREPARING, Phase.STOPPED -> Unit
            else -> currentRecoveryWaitMs = -1L
        }
        if (next.playing) {
            if (firstPlay == null) firstPlay = last - startMs
            val errorAt = lastErrorAt
            if (!before.playing && errorAt != null && lastErrorResumeMs == null) {
                lastErrorResumeMs = (last - errorAt).coerceAtLeast(0L)
                resumedAfterError++
            }
            if (recovering && !before.playing) {
                recovered++
                recovering = false
            }
        }
        state = next
        return if (gap) dt else 0L
    }

    private fun recoverySummary() = "recoveryWaitMs=$recoveryWaitMs maxRecoveryWaitMs=$maxRecoveryWaitMs" +
        " offRecoveryWaitMs=$offRecoveryWaitMs"

    /** Keep the last minute useful if the process disappears before its five-minute report. */
    fun checkpoint() = "playMs=$playedMs longestPlayMs=$longestMs rebuffer=$rebuffers rebufferMs=$bufferingMs" +
        " ${recoverySummary()}" +
        " offPlayMs=$offPlayedMs offListenMs=$offListenMs offInterrupt=$offInterruptions" +
        " offAudioAdvanced=$offAudioAdvanced offAudioFlat=$offAudioFlat gaps=$gaps" +
        " refresh=$refreshes resumedAfterRefresh=$recovered" + restore.summary() +
        if (audio.hasEvents) " ${audio.summary()}" else ""

    fun summary(): String = "wallMs=${last - startMs} playMs=$playedMs longestPlayMs=$longestMs" +
        " playHours=${playedMs / HOUR_MS} uninterruptedHours=${longestMs / HOUR_MS}" +
        " firstPlayMs=${firstPlay.value()} firstFrameMs=${firstFrame.value()}" +
        " hwMs=${modes[WatchMode.HW.ordinal]} swMs=${modes[WatchMode.SW.ordinal]}" +
        " unknownVideoMs=${modes[WatchMode.VIDEO_UNKNOWN.ordinal]} audioOnlyMs=${modes[WatchMode.AUDIO_ONLY.ordinal]}" +
        " videoDisabledMs=${modes[WatchMode.VIDEO_DISABLED.ordinal]} pauseMs=$pausedMs suppressedMs=$suppressedMs" +
        " rebuffer=$rebuffers rebufferMs=$bufferingMs maxRebufferMs=$maxBufferingMs interruptions=$interruptions" +
        " ${recoverySummary()}" +
        " refresh=$refreshes resumedAfterRefresh=$recovered errors=$errors unexpectedEnd=$unexpectedEnds" +
        " lastErrorCode=${lastErrorCode.value()} lastErrorAtMs=${lastErrorAt?.minus(startMs).value()}" +
        " resumedAfterError=$resumedAfterError lastErrorResumeMs=${lastErrorResumeMs.value()}" +
        " ${audio.summary()} videoCodecErrors=$videoErrors" + restore.summary() +
        " bgPlayMs=$backgroundPlayedMs lockedPlayMs=$lockedPlayedMs offMs=$offMs offPlayMs=$offPlayedMs" +
        " offListenMs=$offListenMs offNoFgsPlayMs=$offWithoutServiceMs offInterrupt=$offInterruptions" +
        " offSaverMs=$offSaverMs offIdleMs=$offIdleMs offRestrictedMs=$offRestrictedMs" +
        " offStandbyEnabledMs=$offStandbyEnabledMs offBgDisabledMs=$offBgDisabledMs" +
        " offPauseMs=$offPauseMs offBufferMs=$offBufferMs offSuppressedMs=$offSuppressedMs" +
        " offAudioAdvanced=$offAudioAdvanced offAudioFlat=$offAudioFlat offAudioUnknown=$offUnobserved" +
        " gaps=$gaps unobservedMs=$gapMs longestGapMs=$longestGap"

    companion object { const val HOUR_MS = 3_600_000L }
}
