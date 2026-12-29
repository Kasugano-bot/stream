package io.github.kasuganobot.stream.player.diagnostics

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsManifest
import io.github.kasuganobot.stream.BuildConfig
import io.github.kasuganobot.stream.core.log.AppLog
import io.github.kasuganobot.stream.core.log.PlaybackNetwork
import io.github.kasuganobot.stream.core.model.AppPreferences
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.player.LivePlaybackService
import io.github.kasuganobot.stream.player.StreamPlayerController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * One monitor per room, including resolution and every subsequent player rebuild. All mutable
 * state except OkHttp timings is confined to the player application thread. Binder / settings
 * reads run on IO, coalesced across lifecycle events. Only active playback needs a heartbeat.
 */
@OptIn(UnstableApi::class)
internal class PlaybackMonitor(
    private val context: Context,
    private val controller: StreamPlayerController,
    platform: Platform,
    private val preferences: () -> AppPreferences,
    private val recording: () -> Boolean,
    private val mixedPower: MixedPower?,
    private val windowBrightness: () -> Float?,
    private val displayStatus: () -> String
) : Player.Listener {
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val requests = Channel<String>(Channel.CONFLATED)
    private val sampler = DeviceSampler(context)
    private val opened = SystemClock.elapsedRealtime()
    private val prefix = "run=${System.currentTimeMillis()} platform=${platform.id} v=${BuildConfig.VERSION_NAME}"
    private val connections = PlaybackNetwork.open(platform)
    private val health = SessionHealth(opened)
    private val power = PowerWindows()
    private val media = WatchMedia(health, ::codec, ::audioIssue)
    val hlsLoads get() = media.loads
    private var player: ExoPlayer? = null
    private var visible = Visibility.APP
    private var currentCodec: String? = null
    private var lastVideoDecoder: String? = null
    private var decoderBeforeError: String? = null
    private var lastErrorReport: Long? = null
    private var decoder = WatchMode.VIDEO_UNKNOWN
    private var lastReading: DeviceReading? = null
    private var previousTotals: StreamTotals? = null
    private var preparing = false
    private var started = false
    private var generation = 0L
    private var lastReport = opened
    private var playHours = 0L
    private var continuousHours = 0L
    private var samples = 0
    private var peakHeap = 0L
    private var peakNative = 0L
    private var firstTemp: Int? = null
    private var firstPct: Int? = null
    private var pluggedSeen = false
    private var serviceFailures = 0
    private var serviceTimeouts = 0
    private var taskRemoved = false
    private var keptOriginalStream = 0
    private var hlsEdgeSeeks = 0
    private var hlsEdgeRetries = 0
    private var lastHost = "active"
    private var lastService = "none"
    private var lastActivity = "none"
    private var lastLeaveHintMs: Long? = null
    private var lastMediaAction = "none"
    private var lastMediaAtMs: Long? = null
    private var lastStopCause = "none"
    private var lastStopAtMs: Long? = null
    private var lastTrim: Int? = null
    private var peakTemp: Int? = null
    private var peakThermal: Int? = null
    private var networkChanges = 0
    private var closed = false

    private val events = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (closed) return
            val action = intent.action ?: return
            val screen = when (action) {
                Intent.ACTION_SCREEN_OFF -> false
                Intent.ACTION_SCREEN_ON -> true
                else -> health.state.interactive
            }
            if (screen != null && screen != health.state.interactive) controller.onScreenInteractiveChanged(screen)
            if (isIdlePausedInBackground()) {
                // Keep offMs / offPauseMs accounting accurate silently without waking DeviceSampler
                // or flooding logs on every lockscreen notification/alarm bounce overnight.
                advance(SystemClock.elapsedRealtime(), health.state.copy(interactive = screen))
                return
            }
            val why = action.substringAfterLast('.')
            breakWindow()
            transition(health.state.copy(interactive = screen), why)
            requests.trySend(why)
        }
    }

    init {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            if (Build.VERSION.SDK_INT >= 33) addAction(PowerManager.ACTION_LOW_POWER_STANDBY_ENABLED_CHANGED)
        }
        runCatching { ContextCompat.registerReceiver(context, events, filter, ContextCompat.RECEIVER_NOT_EXPORTED) }
            .onFailure { AppLog.w("WatchEvent", "$prefix systemEvents=unavailable") }
        AppLog.i("WatchSession", "$prefix why=open pid=${Process.myPid()}")
        scope.launch {
            for (why in requests) {
                val atGeneration = generation
                val history = AppLog.logGeneration
                val brightness = windowBrightness()
                val reading = withContext(Dispatchers.IO) { sampler.sample(brightness) }
                if (closed) break
                // Don't attribute an in-flight reading to a different decoder, screen or power state.
                if (atGeneration != generation) {
                    delay(GENERATION_RETRY_COOLDOWN_MS)
                    if (closed) break
                    requests.trySend("changed")
                    continue
                }
                if (history != AppLog.logGeneration) continue
                recordSample(why, reading)
                mixedPower?.sample(opened, history, reading)?.let { AppLog.i("WatchMixed", "$prefix $it") }
            }
        }
        requests.trySend("open")
        scope.launch {
            while (isActive) {
                delay(60_000L)
                if (player != null && health.state.phase != Phase.PAUSED) requests.trySend("minute")
            }
        }
    }

    fun preparing(exo: ExoPlayer, hls: Boolean) {
        if (player !== exo) {
            detach()
            player = exo
            exo.addListener(this)
            exo.addAnalyticsListener(media)
        }
        media.isHls = hls
        preparing = true
        breakWindow()
        transition(state(Phase.PREPARING), "prepare")
    }

    fun detach() {
        val old = player ?: return
        health.restore.cancel()
        old.removeListener(this)
        old.removeAnalyticsListener(media)
        media.detach()
        player = null
        currentCodec = null
        decoder = WatchMode.VIDEO_UNKNOWN
    }

    fun close(why: String) {
        if (closed) return
        closed = true
        val now = SystemClock.elapsedRealtime()
        advance(now, health.state)
        health.audioPulse(now, media.audioOutput())
        mixedPower?.report(AppLog.logGeneration)?.let { AppLog.i("WatchMixed", "$prefix $it") }
        report("end", now, " endReason=$why")
        PlaybackNetwork.close(connections)
        detach()
        scope.cancel()
        requests.close()
        val _ = runCatching { context.unregisterReceiver(events) }
    }

    fun visibility(value: Visibility) {
        if (visible == value) return
        visible = value
        lastHost = value.name
        transition(state(health.state.phase), value.name)
        // Save a cumulative checkpoint before the OS can reclaim a stopped process.
        if (value == Visibility.BACKGROUND) report("background", SystemClock.elapsedRealtime())
        requests.trySend(value.name)
    }

    fun hostDestroyed(changing: Boolean, finishing: Boolean, inPiP: Boolean, keep: Boolean) {
        lastHost = when {
            changing -> "recreating"
            finishing -> "finishing"
            inPiP -> "pipDestroyed"
            keep -> "retained"
            else -> "destroyed"
        }
        val now = SystemClock.elapsedRealtime()
        advance(now, health.state)
        AppLog.i("WatchEvent", "$prefix event=hostDestroyed host=$lastHost keep=${keep.flag()} atMs=${now - opened}")
        if (keep) report("hostDestroyed", now)
    }

    fun trimMemory(level: Int) {
        lastTrim = level
        if (isIdlePausedInBackground()) return
        AppLog.i("WatchEvent", "$prefix event=trimMemory trim=$level atMs=${SystemClock.elapsedRealtime() - opened}")
    }

    private val serviceActive: Boolean
        get() = !BuildConfig.IS_TV && LivePlaybackService.isForegroundActive

    fun activity(why: String) {
        if (closed) return
        val at = SystemClock.elapsedRealtime() - opened
        lastActivity = why
        if (why == "userLeaveHint") lastLeaveHintMs = at
        if (why == "activityResume") lastLeaveHintMs = null
        AppLog.i("WatchEvent", "$prefix event=$why activityEvent=$why leaveHintAtMs=${lastLeaveHintMs.value()} atMs=$at")
    }

    fun mediaControl(action: String) {
        if (closed) return
        lastMediaAction = action
        lastMediaAtMs = SystemClock.elapsedRealtime() - opened
        AppLog.i("WatchEvent", "$prefix event=$action mediaAction=$action mediaAtMs=$lastMediaAtMs atMs=$lastMediaAtMs")
    }

    fun service(why: String, stopCause: String? = null) {
        if (closed) return
        lastService = why
        val extra = if (stopCause != null) {
            lastStopCause = stopCause
            lastStopAtMs = SystemClock.elapsedRealtime() - opened
            " stopCause=$lastStopCause stopAtMs=$lastStopAtMs"
        } else ""
        when (why) {
            "serviceRejected", "serviceFailed" -> serviceFailures++
            "serviceTimeout" -> serviceTimeouts++
            "taskRemoved" -> taskRemoved = true
        }
        val before = health.state
        transition(state(before.phase), why, extra)
        if (before == health.state) {
            AppLog.i("WatchEvent", "$prefix event=$why fgs=${serviceActive.flag()} atMs=${SystemClock.elapsedRealtime() - opened}$extra")
        }
    }

    fun networkChanged(why: String) {
        if (closed) return
        breakWindow()
        if (isIdlePausedInBackground()) return
        AppLog.i("WatchEvent", "$prefix event=$why atMs=${SystemClock.elapsedRealtime() - opened}")
        requests.trySend(why)
    }

    fun stall() {
        health.refresh()
        if (health.state.phase != Phase.BUFFERING) transition(state(Phase.RECOVERING), "watchdog")
    }

    fun originalStreamRecovered() {
        keptOriginalStream++
        AppLog.i("WatchEvent", "$prefix event=keptSource atMs=${SystemClock.elapsedRealtime() - opened}")
    }

    fun hlsWindowRecovery(afterError: Boolean) {
        if (afterError) hlsEdgeRetries++ else hlsEdgeSeeks++
        val event = if (afterError) "hlsEdgeRetry" else "hlsEdgeSeek"
        AppLog.i("WatchEvent", "$prefix event=$event atMs=${SystemClock.elapsedRealtime() - opened}")
    }

    fun playerError(code: Int) {
        val now = SystemClock.elapsedRealtime()
        health.playerError(now, code)
        // Media3 can release a decoder before dispatching its playback error.
        decoderBeforeError = lastVideoDecoder
        transition(state(Phase.RECOVERING), "error_$code")
        if (lastErrorReport?.let { now - it < 30_000L } != true) {
            lastErrorReport = now
            report("playerError", now)
        }
    }

    fun resolveError(code: Int) {
        if (closed) return
        val now = SystemClock.elapsedRealtime()
        val before = health.state
        health.playerError(now, code)
        val nextPhase = resolveErrorPhase(before.phase)
        val next = state(nextPhase)
        if (before == next) {
            advance(now, before)
            AppLog.i("WatchEvent", "$prefix event=resolveError_$code ${before.describe()} atMs=${now - opened}")
        } else {
            transition(next, "resolveError_$code")
        }
        if (lastErrorReport?.let { now - it < 30_000L } != true) {
            lastErrorReport = now
            report("resolveError", now)
        }
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        AppLog.i("WatchEvent", "$prefix readyIntent=${playWhenReady.flag()} reason=$reason view=$visible")
    }

    private fun audioIssue(now: Long, kind: String) {
        if (closed) return
        AppLog.i("WatchAudio", "$prefix atMs=${(now - opened).coerceAtLeast(0L)} issue=$kind " +
            "${health.audio.summary()} ${health.state.describe()}")
    }

    fun videoRestoreRequested() {
        if (closed) return
        val now = SystemClock.elapsedRealtime()
        health.restore.request(now)
        AppLog.i("WatchEvent", "$prefix event=videoRestoreRequested atMs=${now - opened}")
    }

    override fun onRenderedFirstFrame() {
        val now = SystemClock.elapsedRealtime()
        val restoring = health.restore.pending
        health.frame(now)
        if (restoring) {
            AppLog.i("WatchEvent", "$prefix event=videoRestoreFrame atMs=${now - opened}${health.restore.summary()}")
        }
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState == Player.STATE_ENDED) health.unexpectedEnds++
    }

    override fun onEvents(player: Player, events: Player.Events) {
        if (closed || player !== this.player) return
        if (events.containsAny(
                Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_PLAY_WHEN_READY_CHANGED,
                Player.EVENT_PLAYBACK_SUPPRESSION_REASON_CHANGED, Player.EVENT_IS_PLAYING_CHANGED,
                Player.EVENT_TRACKS_CHANGED, Player.EVENT_PLAYER_ERROR, Player.EVENT_VOLUME_CHANGED
            )
        ) syncState("player")
    }

    private fun codec(name: String?) {
        currentCodec = name?.take(72)?.filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "._-" }
            ?.takeIf { it.isNotEmpty() }
        if (currentCodec != null) lastVideoDecoder = currentCodec
        decoder = when (name?.let(controller.codecSelector::actualVideoHardware)) {
            true -> WatchMode.HW
            false -> WatchMode.SW
            null -> WatchMode.VIDEO_UNKNOWN
        }
        breakWindow()
        syncState("codec")
    }

    private fun isIdlePausedInBackground(): Boolean = shouldSuppressIdleBackgroundTelemetry(
        phase = health.state.phase,
        visibility = visible,
        foregroundServiceActive = health.state.service,
        isRecording = recording()
    )

    private fun syncState(why: String) {
        val exo = player ?: return
        val phase = resolvePlaybackPhase(
            playWhenReady = exo.playWhenReady,
            isPlaying = exo.isPlaying,
            playbackState = exo.playbackState,
            playbackSuppressionReason = exo.playbackSuppressionReason,
            isAudioFocusInterrupted = controller.isAudioFocusInterrupted.value,
            preparing = preparing
        )
        if (phase == Phase.PLAYING) preparing = false
        transition(state(phase), why)
    }

    private fun state(phase: Phase): WatchState {
        val exo = player
        val tracks = exo?.currentTracks
        val mode = when {
            controller.currentStream.value?.currentQuality?.isAudioOnly == true -> WatchMode.AUDIO_ONLY
            controller.videoDisabled -> WatchMode.VIDEO_DISABLED
            else -> decoder
        }
        return health.state.copy(
            phase = phase, mode = mode, visibility = visible,
            audio = tracks?.isTypeSelected(C.TRACK_TYPE_AUDIO) == true,
            video = tracks?.isTypeSelected(C.TRACK_TYPE_VIDEO) == true,
            muted = exo?.volume == 0f,
            backgroundAllowed = !BuildConfig.IS_TV && preferences().backgroundPlay,
            service = serviceActive
        )
    }

    private fun breakWindow() {
        generation++
        power.interrupt()
    }

    private fun advance(now: Long, next: WatchState) {
        val gap = health.update(now, next)
        if (gap > 0) {
            breakWindow()
            AppLog.w("WatchEvent", "$prefix gapMs=$gap ${next.describe()}")
        }
    }

    private fun transition(next: WatchState, why: String, extra: String = "") {
        val before = health.state
        if (before == next) return
        val now = SystemClock.elapsedRealtime()
        if (before.interactive == false && (!next.playing || next.interactive != false)) {
            health.audioPulse(now, media.audioOutput())
        }
        advance(now, next)
        if (!before.keepsPowerWindow(next)) breakWindow()
        AppLog.i("WatchEvent", "$prefix event=$why ${next.describe()} atMs=${now - opened}$extra")
        if (next.playing && (!started || before.mode != next.mode || before.phase == Phase.PAUSED ||
                before.phase == Phase.PREPARING || before.phase == Phase.SUPPRESSED)) {
            started = true
            requests.trySend("playing")
        }
    }

    private fun workload(): Workload {
        val f = player?.videoFormat
        val protocol = if (media.isHls) "HLS" else "FLV"
        val format = if (player == null) "pending" else if (health.state.listening) protocol else {
            val mime = f?.sampleMimeType?.substringAfter('/')?.filter { it.isLetterOrDigit() }?.take(16) ?: "?"
            val width = f?.width?.takeIf { it > 0 }?.toString() ?: "?"
            val height = f?.height?.takeIf { it > 0 }?.toString() ?: "?"
            val fps = cadenceLabel(f?.frameRate, controller.currentStream.value?.currentQuality?.name)
            "$protocol-$mime-${width}x$height@$fps"
        }
        return Workload(health.state.mode, format, visible, preferences().danmakuConfig.enabled, recording(), health.state.muted)
    }

    /** Read the published live configuration. The media item can still carry the pre-playlist default. */
    private fun hlsSample(): String {
        if (!media.isHls) return ""
        val exo = player ?: return ""
        val timeline = exo.currentTimeline
        val index = exo.currentMediaItemIndex
        if (index !in 0 until timeline.windowCount) return ""
        val window = timeline.getWindow(index, Timeline.Window())
        val playlist = (window.manifest as? HlsManifest)?.mediaPlaylist ?: return ""
        val live = window.liveConfiguration ?: return ""
        if (!window.isDynamic || playlist.hasEndTag) return ""
        val segmentMs = playlist.targetDurationUs.takeIf { it > 0L }?.div(1_000L)
        val targetMs = live.targetOffsetMs.takeIf { it >= 0L }
        val offsetMs = exo.currentLiveOffset.takeIf { playlist.hasProgramDateTime && it >= 0L }
        return " hlsSegmentTargetMs=${segmentMs.value()} hlsTargetMs=${targetMs.value()} hlsOffsetMs=${offsetMs.value()}"
    }

    private fun recordSample(why: String, r: DeviceReading) {
        val now = SystemClock.elapsedRealtime()
        syncState("recheck")
        if (r.interactive != null && r.interactive != health.state.interactive) {
            controller.onScreenInteractiveChanged(r.interactive)
        }
        val next = state(health.state.phase).copy(
            interactive = r.interactive, keyguard = r.keyguard, saver = r.saver, idle = r.idle,
            restricted = r.restricted, lowPowerStandby = r.lowPowerStandby
        )
        advance(now, next)
        health.audioPulse(now, media.audioOutput())
        val prior = lastReading
        val dt = if (prior == null) 0L else r.atMs - prior.atMs
        val cpu = if (prior != null && dt >= 1_000L) (r.cpuMs - prior.cpuMs) * 1000L / dt else null
        if (prior != null && r.network != prior.network) networkChanges++
        lastReading = r
        samples++
        peakHeap = maxOf(peakHeap, r.heapMiB)
        peakNative = maxOf(peakNative, r.nativeMiB)
        if (firstTemp == null) firstTemp = r.batteryDeciC
        if (firstPct == null) firstPct = r.batteryPct
        if (r.plugged == true) pluggedSeen = true
        r.batteryDeciC?.let { peakTemp = maxOf(peakTemp ?: it, it) }
        r.thermal?.let { peakThermal = maxOf(peakThermal ?: it, it) }
        val work = workload()
        val eligible = next.playing && (if (next.listening) next.audio && !next.video else next.video)
        val totals = controller.streamTotals(now)
        val rates = totals.since(previousTotals)
        previousTotals = totals
        val fps = rates?.renderedFps?.takeIf { next.video }
        val kbps = rates?.mediaKbps
        val window = power.sample(work.takeIf { eligible }, r, fps, kbps, health.bufferingMs)
        val bufferMs = player?.totalBufferedDuration?.coerceAtLeast(0L)
        AppLog.i("WatchSample", "$prefix why=$why atMs=${now - opened} ${work.label()} state=${next.phase}" +
            " decoder=${currentCodec ?: "-"} ${r.status()} fgs=${next.service.flag()} bgAllowed=${next.backgroundAllowed.flag()}" +
            " ${r.power()} ${displayStatus()} cpuPermille=${cpu.value()} heapMiB=${r.heapMiB} nativeMiB=${r.nativeMiB}" +
            " rateMs=${rates?.elapsedMs.value()} renderFps=${fps.value()} mediaKbps=${kbps.value()}" +
            " netBytesPerSec=${rates?.networkBytesPerSec.value()}" +
            " bufferMs=${bufferMs.value()}${hlsSample()} ${media.summary()} ${health.checkpoint()} keptSource=$keptOriginalStream")
        if (window != null) AppLog.i("WatchPower", "$prefix atMs=${now - opened} $window")

        val hours = health.playedMs / SessionHealth.HOUR_MS
        val streak = health.longestMs / SessionHealth.HOUR_MS
        val reason = when {
            hours > playHours || streak > continuousHours -> "hour"
            now - lastReport >= PowerWindows.WINDOW_MS -> "interval"
            prior != null && !isIdlePausedInBackground() &&
                (r.interactive != prior.interactive || r.keyguard != prior.keyguard) -> "screen"
            next.playing && lastReport == opened -> "started"
            else -> null
        }
        if (reason != null) {
            playHours = hours
            continuousHours = streak
            report(reason, now)
        }
    }

    private fun report(why: String, now: Long, extra: String = "") {
        lastReport = now
        val r = lastReading
        val lastAge = r?.let { now - it.atMs }
        if (health.audio.hasEvents) health.audio.observe(now, media.audioOutput())
        AppLog.i("WatchSession", "$prefix why=$why pid=${Process.myPid()}$extra ${health.summary()} ${media.summary()}" +
            " ${health.state.describe()} decoder=${currentCodec ?: "-"} samples=$samples sampleAgeMs=${lastAge.value()}" +
            " lastVideoBeforeError=${decoderBeforeError ?: "-"}" +
            " heapPeakMiB=$peakHeap nativePeakMiB=$peakNative netChanges=$networkChanges" +
            " save=${r?.saver.flag()} idle=${r?.idle.flag()} bgRestricted=${r?.restricted.flag()} exempt=${r?.exempt.flag()}" +
            " fgsFailures=$serviceFailures fgsTimeouts=$serviceTimeouts taskRemoved=${taskRemoved.flag()} keptSource=$keptOriginalStream" +
            " hlsEdgeSeeks=$hlsEdgeSeeks hlsEdgeRetries=$hlsEdgeRetries" +
            " host=$lastHost serviceEvent=$lastService trim=${lastTrim.value()}" +
            " activityEvent=$lastActivity leaveHintAtMs=${lastLeaveHintMs.value()}" +
            " mediaAction=$lastMediaAction mediaAtMs=${lastMediaAtMs.value()}" +
            " stopCause=$lastStopCause stopAtMs=${lastStopAtMs.value()}" +
            " pctStart=${firstPct.value()} pctLast=${r?.batteryPct.value()} plugSeen=${pluggedSeen.flag()}" +
            " battStartDc=${firstTemp.value()} battLastDc=${r?.batteryDeciC.value()} peakDc=${peakTemp.value()}" +
            " thermalMax=${peakThermal.value()} ${power.summary()}")
        if (connections != null || media.sawHls || media.isHls) {
            val http = connections?.summary() ?: ""
            AppLog.i("WatchNet", "$prefix why=$why net=${r?.network ?: "unknown"} ${media.loads.summary()} $http")
        }
    }

    companion object {
        private const val GENERATION_RETRY_COOLDOWN_MS = 250L

        internal fun resolvePlaybackPhase(
            playWhenReady: Boolean,
            isPlaying: Boolean,
            playbackState: Int,
            playbackSuppressionReason: Int,
            isAudioFocusInterrupted: Boolean,
            preparing: Boolean
        ): Phase = when {
            !playWhenReady && !isAudioFocusInterrupted -> Phase.PAUSED
            playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE ||
                isAudioFocusInterrupted -> Phase.SUPPRESSED
            !playWhenReady -> Phase.PAUSED
            isPlaying -> Phase.PLAYING
            preparing -> Phase.PREPARING
            playbackState == Player.STATE_BUFFERING -> Phase.BUFFERING
            else -> Phase.STOPPED
        }

        internal fun resolveErrorPhase(current: Phase): Phase =
            if (current == Phase.OPEN) Phase.STOPPED else current

        internal fun shouldSuppressIdleBackgroundTelemetry(
            phase: Phase,
            visibility: Visibility,
            foregroundServiceActive: Boolean,
            isRecording: Boolean
        ): Boolean = phase == Phase.PAUSED &&
            visibility == Visibility.BACKGROUND &&
            !foregroundServiceActive &&
            !isRecording
    }
}
