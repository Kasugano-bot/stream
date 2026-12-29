package io.github.kasuganobot.stream.player

import android.content.Context
import android.media.MediaCodec
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultLivePlaybackSpeedControl
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.hls.HlsManifest
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.mediacodec.MediaCodecRenderer
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.flv.FlvExtractor
import io.github.kasuganobot.stream.BuildConfig
import io.github.kasuganobot.stream.core.log.AppLog
import io.github.kasuganobot.stream.core.model.PlaybackSleepTimer
import io.github.kasuganobot.stream.core.model.DecodeMode
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.model.StreamCandidateUrl
import io.github.kasuganobot.stream.core.model.StreamFormat
import io.github.kasuganobot.stream.core.model.StreamLine
import io.github.kasuganobot.stream.core.model.VideoAspectMode
import io.github.kasuganobot.stream.core.network.IpRegion
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.network.OfflineRegions
import io.github.kasuganobot.stream.core.network.PlaybackConnectionInterceptor
import io.github.kasuganobot.stream.core.network.PlaybackEndpoint
import io.github.kasuganobot.stream.core.network.runCatchingCancellable
import io.github.kasuganobot.stream.core.platform.FlvStreamTapListener
import io.github.kasuganobot.stream.core.platform.FlvTapAttachment
import io.github.kasuganobot.stream.core.platform.FlvTapBootstrap
import io.github.kasuganobot.stream.core.platform.HlsStreamTapListener
import io.github.kasuganobot.stream.core.platform.HlsTapAttachment
import io.github.kasuganobot.stream.core.platform.LiveStreamTapProvider
import io.github.kasuganobot.stream.core.platform.LiveStreamTapSubscription
import io.github.kasuganobot.stream.player.diagnostics.HlsLoadListener
import io.github.kasuganobot.stream.player.diagnostics.PlaybackDetails
import io.github.kasuganobot.stream.player.diagnostics.PlaybackMonitor
import io.github.kasuganobot.stream.player.diagnostics.PlaybackRoutes
import io.github.kasuganobot.stream.player.diagnostics.SpeedWindow
import io.github.kasuganobot.stream.player.diagnostics.StreamTotals
import io.github.kasuganobot.stream.player.diagnostics.readPlayerDetails
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.Condition
import java.util.concurrent.locks.ReentrantLock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Typed stream-renewal outcome distinguishing live-stream replacement from confirmed room
 * unavailability (offline / replay) and retryable transient errors.
 */
sealed interface StreamRenewResult {
    data class Success(val stream: PlayableStream) : StreamRenewResult
    data class Unavailable(
        val status: LiveStatus,
        val message: String? = null
    ) : StreamRenewResult
    data class TransientError(
        val message: String? = null,
        val isNetworkError: Boolean = true
    ) : StreamRenewResult
}

/**
 * Immutable snapshot of the active live room's display metadata used to populate Media3
 * [MediaMetadata], Android 13–17 system media controls, and foreground playback notifications.
 */
data class RoomMediaMetadata(
    val title: String = "",
    val subtitle: String = "",
    val artworkUri: String? = null
)

/**
 * 5-second rolling average live stream telemetry combining real CDN socket receive speed,
 * demuxed elementary media payload, and actual rendered picture cadence.
 */
data class PlayerStreamTelemetry(
    val mediaBitrateBps: Long = 0L,
    val networkBytesPerSec: Long = 0L,
    val renderedFps: Float = 0f,
    val hasSample: Boolean = false
)

/**
 * Reactive Media3 live stream playback controller featuring:
 * - Hardware-default / Software-only decoder switching via [AdaptiveDecodeCodecSelector]
 * - Automatic Hardware -> Software decoder fallback on init/runtime codec exceptions
 * - Per-stream dynamic headers (`Referer`, `Origin`, `User-Agent`, `Cookie`) via [NetworkClientFactory.streamCallFactory]
 * - Multi-CDN `candidateUrls` automatic failover + Douyu 285s/290s seamless FLV tag splicing renewal
 * - Dual-mode 2,000 ms live stall detection (mid-playback buffering + silent frozen video frame) with auto-refresh
 * - Zero-stale-buffer live-edge resync after phone calls (`AUDIOFOCUS_GAIN`), pauses >= 4.5s, OS cgroup freezes, and network restore
 * - Screen-off background audio mode (suppresses video-frame freeze false positives while keeping network stall recovery)
 * - Instant [VideoAspectMode] switching and non-destructive [setSleepTimer] auto-pause
 */
@OptIn(UnstableApi::class)
class StreamPlayerController internal constructor(
    context: Context,
    private val callFactory: Call.Factory,
    private val mainDispatcher: CoroutineDispatcher,
    private val ioDispatcher: CoroutineDispatcher,
    private val exoPlayerFactory: ((DecodeMode) -> ExoPlayer)? = null,
    private val mediaSourceBuilder: ((PlayableStream, StreamCandidateUrl) -> MediaSource)? = null,
    private val clockMs: () -> Long = ::defaultMonotonicClockMs
) : LiveStreamTapProvider {
    constructor(
        context: Context,
        callFactory: Call.Factory = NetworkClientFactory.streamCallFactory
    ) : this(
        context = context,
        callFactory = callFactory,
        mainDispatcher = Dispatchers.Main.immediate,
        ioDispatcher = Dispatchers.IO,
        exoPlayerFactory = null,
        mediaSourceBuilder = null
    )

    private val appContext: Context = context.applicationContext ?: context
    private val controllerScope = CoroutineScope(SupervisorJob() + mainDispatcher)

    val codecSelector = AdaptiveDecodeCodecSelector(DecodeMode.HARDWARE_DEFAULT)
    internal var monitor: PlaybackMonitor? = null

    internal fun endMonitoring(reason: String) {
        monitor?.close(reason)
        monitor = null
        onScreenInteractiveChanged(true)
    }

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _isBuffering = MutableStateFlow(false)
    val isBuffering: StateFlow<Boolean> = _isBuffering.asStateFlow()

    private val _wantsActivePlayback = MutableStateFlow(false)
    val wantsActivePlayback: StateFlow<Boolean> = _wantsActivePlayback.asStateFlow()

    private val _isAudioFocusInterrupted = MutableStateFlow(false)
    val isAudioFocusInterrupted: StateFlow<Boolean> = _isAudioFocusInterrupted.asStateFlow()

    private val _isAwaitingAudioFocusResume = MutableStateFlow(false)
    val isAwaitingAudioFocusResume: StateFlow<Boolean> = _isAwaitingAudioFocusResume.asStateFlow()

    private val _isAwaitingNetworkRestore = MutableStateFlow(false)
    val isAwaitingNetworkRestore: StateFlow<Boolean> = _isAwaitingNetworkRestore.asStateFlow()

    private val _isHostInForeground = MutableStateFlow(true)
    val isHostInForeground: StateFlow<Boolean> = _isHostInForeground.asStateFlow()

    private val _roomMetadata = MutableStateFlow(RoomMediaMetadata())
    val roomMetadata: StateFlow<RoomMediaMetadata> = _roomMetadata.asStateFlow()

    private val _playerError = MutableStateFlow<String?>(null)
    val playerError: StateFlow<String?> = _playerError.asStateFlow()

    private val _videoSize = MutableStateFlow(0 to 0)
    val videoSize: StateFlow<Pair<Int, Int>> = _videoSize.asStateFlow()

    // Session-local. A dedicated audio rendition has no video track to disable.
    private val _videoTrackDisabled = MutableStateFlow(false)
    val videoTrackDisabled: StateFlow<Boolean> = _videoTrackDisabled.asStateFlow()
    // Invisible playback is temporary. Keep the viewer's explicit listen preference
    // independent so returning via PiP never changes their mode, zoom or quality.
    @Volatile private var backgroundVideoSuspended = false
    private var selectedAudioAndVideo = false
    private var recordingActive = false
    private var backgroundVideoJob: Job? = null
    private var backgroundVideoEligibleAtMs = -1L
    private var screenInteractive = true
    private var awaitingRestoredFrame = false
    private var restoredFrameJob: Job? = null
    private var unsupportedVideoJob: Job? = null
    // A TV format failure narrows this playback session, including future signed URLs.
    private var avcFallbackActive = false
    internal val videoDisabled: Boolean
        get() = backgroundVideoSuspended || _videoTrackDisabled.value
    private val listening: Boolean
        get() = videoDisabled || _currentStream.value?.currentQuality?.isAudioOnly == true

    private val _isFirstFrameRendered = MutableStateFlow(false)
    val isFirstFrameRendered: StateFlow<Boolean> = _isFirstFrameRendered.asStateFlow()

    private val _videoFrameRate = MutableStateFlow(0f)
    val videoFrameRate: StateFlow<Float> = _videoFrameRate.asStateFlow()

    private val _activePlaybackSpeed = MutableStateFlow(1.0f)
    val activePlaybackSpeed: StateFlow<Float> = _activePlaybackSpeed.asStateFlow()

    private var preferredDecodeMode: DecodeMode = DecodeMode.HARDWARE_DEFAULT
    private val _decodeMode = MutableStateFlow(DecodeMode.HARDWARE_DEFAULT)
    val decodeMode: StateFlow<DecodeMode> = _decodeMode.asStateFlow()

    private val _activeVideoDecoderName = MutableStateFlow("")
    val activeVideoDecoderName: StateFlow<String> = _activeVideoDecoderName.asStateFlow()

    private val _isSoftwareDecodingActive = MutableStateFlow(false)
    val isSoftwareDecodingActive: StateFlow<Boolean> = _isSoftwareDecodingActive.asStateFlow()

    private val _aspectMode = MutableStateFlow(VideoAspectMode.CONTAIN)
    val aspectMode: StateFlow<VideoAspectMode> = _aspectMode.asStateFlow()

    private val _sleepTimer = MutableStateFlow<PlaybackSleepTimer?>(null)
    val sleepTimer: StateFlow<PlaybackSleepTimer?> = _sleepTimer.asStateFlow()
    /** Runs on the controller's main dispatcher after a natural expiry, even if already paused. */
    internal var onSleepTimerExpired: (() -> Unit)? = null
    internal var onMediaPlaybackRequest: ((Boolean) -> Unit)? = null

    // An explicit headset / system transport pause must leave a route for the next Play command.
    // Do not start a service on pause or extend this window on transient focus changes.
    private val _mediaResumeWindow = MutableStateFlow(false)
    internal val mediaResumeWindow: StateFlow<Boolean> = _mediaResumeWindow.asStateFlow()
    private var mediaResumeTimeout: Job? = null

    private fun setMediaResumeWindow(enabled: Boolean) {
        mediaResumeTimeout?.cancel()
        mediaResumeTimeout = null
        _mediaResumeWindow.value = enabled
        if (enabled) {
            mediaResumeTimeout = controllerScope.launch {
                delay(MEDIA_RESUME_WINDOW_MS)
                _mediaResumeWindow.value = false
                mediaResumeTimeout = null
            }
        }
    }

    internal fun setPlaybackFromMediaControl(playing: Boolean) {
        if (released || _currentStream.value == null) return
        if (playing) clearExpiredTimerBeforeExplicitPlay()
        onMediaPlaybackRequest?.invoke(playing)
        if (playing) play() else pauseInternal(fromMediaControl = true)
    }

    private val _autoRefreshOnStall = MutableStateFlow(true)
    val autoRefreshOnStall: StateFlow<Boolean> = _autoRefreshOnStall.asStateFlow()

    private val _stallRecoveryCount = MutableStateFlow(0)
    val stallRecoveryCount: StateFlow<Int> = _stallRecoveryCount.asStateFlow()

    private val _stallRecoveryNotice = MutableStateFlow<String?>(null)
    val stallRecoveryNotice: StateFlow<String?> = _stallRecoveryNotice.asStateFlow()

    private val _streamTelemetry = MutableStateFlow(PlayerStreamTelemetry())
    val streamTelemetry: StateFlow<PlayerStreamTelemetry> = _streamTelemetry.asStateFlow()

    private val _currentStream = MutableStateFlow<PlayableStream?>(null)
    val currentStream: StateFlow<PlayableStream?> = _currentStream.asStateFlow()

    private val _exoPlayer = MutableStateFlow<ExoPlayer?>(null)
    val exoPlayer: StateFlow<ExoPlayer?> = _exoPlayer.asStateFlow()

    @Volatile
    private var activeAllocator: DefaultAllocator? = null

    fun trimMemory() {
        controllerScope.launch {
            try {
                activeAllocator?.trim()
                synchronized(tapLock) { activeFlvSplicer?.requestBufferTrim() }
            } catch (_: RuntimeException) {
                AppLog.w("Player", "Unable to trim playback buffers")
            }
        }
    }

    val player: ExoPlayer?
        get() = _exoPlayer.value

    private val playbackGeneration = AtomicLong(0L)
    private val mediaSourceGeneration = AtomicLong(0L)
    @Volatile private var playbackRoutes: PlaybackRoutes? = null
    private val _activePlaybackLine = MutableStateFlow<StreamLine?>(null)
    internal val activePlaybackLine = _activePlaybackLine.asStateFlow()
    internal val currentPlaybackGeneration: Long
        get() = playbackGeneration.get()
    internal val currentMediaSourceGeneration: Long
        get() = mediaSourceGeneration.get()

    private val tapLock = Any()
    @Volatile
    private var activeFlvTapListener: FlvStreamTapListener? = null
    private var activeFlvTapRegistration: FlvTapListenerRegistration? = null
    private var activeFlvTapSubscription: FlvTapSubscriptionHandle? = null
    private val drainingFlvRegistrations = ArrayList<FlvTapListenerRegistration>(2)
    private var activeFlvSplicer: FlvTagSplicer? = null
    private var activeFlvSourceGeneration: Long = 0L
    private var activeRecordingStream: PlayableStream? = null
    internal val hlsTapHub = HlsStreamTapHub()
    private var activeHlsTapSubscription: HlsTapSubscriptionHandle? = null
    private var attachedSurfaceView: SurfaceView? = null
    private var attachedTextureView: TextureView? = null
    private var videoViewDeferred = false
    private var candidateListAtMs = -1L
    private var activeCandidates: List<StreamCandidateUrl> = emptyList()
        set(value) {
            // A failed renewal, a manual line change or a reload can reorder the
            // same signed URLs. Reusing one must not grant another freshness window.
            val oldUrls = field.mapTo(HashSet()) { it.url }
            candidateListAtMs = when {
                value.isEmpty() -> -1L
                value.any { it.url in oldUrls } -> candidateListAtMs
                else -> clockMs()
            }
            field = value
            resetFlvStallBurst()
        }
    private val flvRouteHealth = FlvRouteHealth(clockMs)
    private var manualFlvLine = false
    private var activeFlvFactory: SeamlessFlvRenewalDataSource.Factory? = null
    private var candidatePreparedAtMs = -1L
    private var lastPlaylistLoadedAtMs = -1L
    private var hlsTargetOffsetMs = HLS_LIVE_TARGET_OFFSET_MS
    private var kickStartupOffsetMs = 0L
    private var lastHlsEdgeSeekMs = -1L
    private var lastHlsEdgeRetryMs = -1L
    private var activeCandidateIndex: Int = 0
    @Volatile
    private var activeCandidateIsHls: Boolean = false
    @Volatile
    private var appliedCatchUpSpeed: Float = 1.0f
    private var consecutiveHighBufferSamples: Int = 0
    private var lastBufferingStateAtMs: Long = -1L
    private var onRenewResultCallback: (suspend () -> StreamRenewResult)? = null
    private var onStreamUnavailableCallback: ((LiveStatus) -> Unit)? = null
    internal var eofRenewBackoffMs: (Int) -> Long = ::defaultEofRenewBackoffMs
    internal var stablePlaybackResetMs: Long = STABLE_PLAYBACK_RESET_MS
    private var networkRenewAttempts: Int = 0
    private var becameReadyAtMonoMs: Long = -1L
    private var stablePlaybackResetJob: Job? = null
    private var pendingAsyncPlayJob: Job? = null
    private var hlsRenewalJob: Job? = null
    private var requiresPrepareAfterPause = false
    private var flvCatchUpJob: Job? = null
    private var streamTelemetryJob: Job? = null
    private var sleepTimerJob: Job? = null
    private var bufferingStallJob: Job? = null
    private var stallWatchdogJob: Job? = null

    private val networkBytesReceived = AtomicLong(0L)
    private val flvTelemetryCounters = FlvTelemetryCounters()
    private val hlsLoadedMediaBytes = AtomicLong(0L)
    private val hlsLoadedMediaDurationMs = AtomicLong(0L)
    private val lastHlsSegmentBitrateBps = AtomicLong(0L)
    private val renderedVideoFrames = AtomicLong(0L)
    private val renderedMediaDurationUs = AtomicLong(0L)
    private val lastRenderedPtsUs = AtomicLong(C.TIME_UNSET)
    private val lastRenderedFrameWallMs = AtomicLong(-1L)
    private var lastFlvAvgBytesPerFrame: Double = 0.0
    private var activeBufferingTimeoutMs: Long = 0L
    private var activeBufferingIsMidPlayback: Boolean = false
    private var lastSlowFlvRecoveryAtMs: Long = -1L
    // Main thread only. Count completed, visible playback stalls on this source,
    // not startup, decoder changes or the first frame after a background listen.
    private var visibleFlvStallAtMs = -1L
    private var previousFlvStallAtMs = -1L
    private var latestFlvStallAtMs = -1L
    private var lastFlvBurstLookupAtMs = -1L
    @Volatile
    private var userWantsPlay: Boolean = false
        set(value) {
            field = value
            _wantsActivePlayback.value = value
            if (value) setMediaResumeWindow(false)
            syncAwaitingAudioFocusResumeState()
            syncAwaitingNetworkRestoreState()
        }
    @Volatile
    private var lastKnownExoPlayWhenReady: Boolean = false
    @Volatile
    private var currentPlaybackState: Int = Player.STATE_IDLE
    @Volatile
    private var currentSuppressionReason: Int = Player.PLAYBACK_SUPPRESSION_REASON_NONE
        set(value) {
            field = value
            syncAwaitingAudioFocusResumeState()
        }
    private var pausedOrInterruptedSinceMs: Long = -1L
    @Volatile
    private var pendingResyncAfterAudioFocusGain: Boolean = false
        set(value) {
            field = value
            syncAwaitingAudioFocusResumeState()
        }
    @Volatile
    private var pendingResyncAfterNetworkRestore: Boolean = false
        set(value) {
            field = value
            syncAwaitingNetworkRestoreState()
            if (value) networkRestoreGate.waiting()
        }
    private var lastErrorWasNetworkRelated: Boolean = false
    private var liveEdgeResyncInFlight: Boolean = false
    private var hasEnteredReadyForAttempt: Boolean = false
    private var readyEnteredAtMs: Long = -1L
    private val hasRenderedFirstFrameForAttempt = AtomicBoolean(false)
    internal val flvInPlaceRecoveryActive = AtomicBoolean(false)
    @Volatile
    private var lastVideoFrameAtMs: Long = 0L
    @Volatile
    private var smoothRenderStartedAtMs: Long = -1L
    private var consecutiveStallRecoveries: Int = 0
    @Volatile
    private var stallWatchdogExhausted: Boolean = false
    private enum class StallType { STARTUP, REBUFFER, FROZEN }
    private data class StallRefresh(val job: Job, val type: StallType, val usedFlvTransferGrace: Boolean)
    private var stallRefresh: StallRefresh? = null
    private val stallRefreshInFlight get() = stallRefresh != null
    @Volatile
    private var released: Boolean = false

    private var connectivityManager: ConnectivityManager? = null
    private var registeredNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private var networkMonitor23: AutoCloseable? = null
    private val defaultNetwork = DefaultNetworkValidation<Network>()
    internal val validatedNetwork = defaultNetwork.validated
    private val networkRestoreGate = NetworkRestoreGate<Network>(
        controllerScope,
        { !released && (pendingResyncAfterNetworkRestore || (stallWatchdogExhausted && userWantsPlay)) },
        ::handleNetworkRestoredOnMain
    )

    private val videoFrameMetadataListener = VideoFrameMetadataListener { presentationTimeUs, _, _, _ ->
        onVideoFrameRendered(presentationTimeUs)
    }

    private val playerListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (BuildConfig.IS_TV && (events.contains(Player.EVENT_TRACKS_CHANGED) ||
                    events.contains(Player.EVENT_PLAYBACK_STATE_CHANGED) ||
                    events.contains(Player.EVENT_IS_PLAYING_CHANGED))
            ) {
                checkUnsupportedVideo(player)
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying && reconcileSleepTimer()) return
            val effectivePlaying = isPlaying && !isAudioFocusSuppressed()
            val wasPlaying = _isPlaying.value
            _isPlaying.value = effectivePlaying
            syncBackgroundVideo()
            if (effectivePlaying) {
                _playerError.value = null
                cancelRecoveredBufferingRefresh()
                if (!wasPlaying) {
                    lastVideoFrameAtMs = clockMs()
                }
            } else {
                smoothRenderStartedAtMs = -1L
                resetCatchUpPlaybackSpeed(cancelPollJob = true)
            }
            syncStablePlaybackResetTimer()
            syncStallWatchdogState()
            syncLiveCatchUpState()
            syncStreamTelemetryState()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val prevState = currentPlaybackState
            if (prevState == Player.STATE_READY && playbackState != Player.STATE_READY) {
                checkAndResetStablePlaybackBudget()
            }
            currentPlaybackState = playbackState
            if (!userWantsPlay || isAudioFocusSuppressed()) {
                _isBuffering.value = false
            } else if (!liveEdgeResyncInFlight) {
                _isBuffering.value = playbackState == Player.STATE_BUFFERING
            }
            when (playbackState) {
                Player.STATE_BUFFERING -> {
                    lastBufferingStateAtMs = clockMs()
                    if (prevState != Player.STATE_BUFFERING) {
                        visibleFlvStallAtMs = if (prevState == Player.STATE_READY && canRotateVisibleFlv()) {
                            lastBufferingStateAtMs
                        } else -1L
                    }
                    resetCatchUpPlaybackSpeed(cancelPollJob = true)
                    smoothRenderStartedAtMs = -1L
                    if (!isAudioFocusSuppressed()) {
                        startBufferingStallTimer(forceRestart = prevState != Player.STATE_BUFFERING)
                    } else {
                        cancelStallWatchdogJobs()
                    }
                }
                Player.STATE_READY -> {
                    if (prevState == Player.STATE_BUFFERING || lastBufferingStateAtMs < 0L) {
                        lastBufferingStateAtMs = clockMs()
                        if (prevState == Player.STATE_BUFFERING && visibleFlvStallAtMs >= 0L &&
                            lastBufferingStateAtMs - visibleFlvStallAtMs >= FLV_BURST_MIN_STALL_MS &&
                            activeBufferingIsMidPlayback && canRotateVisibleFlv()
                        ) {
                            previousFlvStallAtMs = latestFlvStallAtMs
                            latestFlvStallAtMs = visibleFlvStallAtMs
                        }
                        visibleFlvStallAtMs = -1L
                        // Count only a completed rebuffer which used the active-transfer grace.
                        // Startup, HLS playlists and an in-place FLV splice have separate deadlines.
                        if (prevState == Player.STATE_BUFFERING && activeBufferingIsMidPlayback &&
                            !activeCandidateIsHls && activeBufferingTimeoutMs == ACTIVE_REBUFFER_TIMEOUT_MS &&
                            !flvInPlaceRecoveryActive.get()
                        ) {
                            lastSlowFlvRecoveryAtMs = lastBufferingStateAtMs
                        }
                    }
                    if (!hasEnteredReadyForAttempt) {
                        readyEnteredAtMs = clockMs()
                    }
                    hasEnteredReadyForAttempt = true
                    cancelRecoveredBufferingRefresh()
                    networkRestoreGate.reset()
                    pendingResyncAfterNetworkRestore = false
                    lastErrorWasNetworkRelated = false
                    bufferingStallJob?.cancel()
                    bufferingStallJob = null
                    activeBufferingTimeoutMs = 0L
                    activeBufferingIsMidPlayback = false
                    _playerError.value = null
                    if (prevState != Player.STATE_READY) {
                        lastVideoFrameAtMs = clockMs()
                    }
                }
                Player.STATE_ENDED -> {
                    resetCatchUpPlaybackSpeed(cancelPollJob = true)
                    bufferingStallJob?.cancel()
                    bufferingStallJob = null
                    activeBufferingTimeoutMs = 0L
                    activeBufferingIsMidPlayback = false
                    smoothRenderStartedAtMs = -1L
                    // Live stream unexpected EOF (e.g. HLS playlist ended or CDN disconnect): attempt renewal
                    handleLiveStreamEnded()
                }
                Player.STATE_IDLE -> {
                    resetCatchUpPlaybackSpeed(cancelPollJob = true)
                    bufferingStallJob?.cancel()
                    bufferingStallJob = null
                    activeBufferingTimeoutMs = 0L
                    activeBufferingIsMidPlayback = false
                    smoothRenderStartedAtMs = -1L
                }
            }
            syncStablePlaybackResetTimer()
            syncStallWatchdogState()
            syncLiveCatchUpState()
            syncStreamTelemetryState()
        }

        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
            _activePlaybackSpeed.value = playbackParameters.speed
        }

        override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
            if (released) return
            if (playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
                if (!userWantsPlay && !isAudioFocusSuppressed()) {
                    // Already paused by user (e.g. idle in background while an alarm fires):
                    // never transition into ghost SUPPRESSED state or overwrite pause timestamp.
                    return
                }
                val wasSuppressed = isAudioFocusSuppressed()
                currentSuppressionReason = playbackSuppressionReason
                setAudioFocusInterrupted(true)
                smoothRenderStartedAtMs = -1L
                resetCatchUpPlaybackSpeed(cancelPollJob = true)
                if (!wasSuppressed || pausedOrInterruptedSinceMs < 0L) {
                    pausedOrInterruptedSinceMs = clockMs()
                }
                // Cancel any in-flight async renewal or stall refresh so we never prepare/play mid-call
                if (stallRefreshInFlight || liveEdgeResyncInFlight || pendingAsyncPlayJob != null) {
                    playbackGeneration.incrementAndGet()
                    pendingAsyncPlayJob?.cancel()
                    pendingAsyncPlayJob = null
                    stallRefresh = null
                    liveEdgeResyncInFlight = false
                    if (userWantsPlay && _currentStream.value != null) {
                        pendingResyncAfterAudioFocusGain = true
                    }
                }
                cancelStallWatchdogJobs()
                cancelStablePlaybackResetTimer()
                _stallRecoveryNotice.value = null
                _isBuffering.value = false
                _isPlaying.value = false
                syncStreamTelemetryState()
                AppLog.i(
                    "Player",
                    "Playback suppressed by transient audio focus / route event (reason=$playbackSuppressionReason); keeping ExoPlayer suspended without stopping"
                )
            } else {
                val wasSuppressed = isAudioFocusSuppressed()
                val interruptedSince = pausedOrInterruptedSinceMs
                val interruptedMs = if (interruptedSince >= 0L) {
                    (clockMs() - interruptedSince).coerceAtLeast(0L)
                } else {
                    0L
                }
                val exoStateAtGain = _exoPlayer.value?.playbackState ?: currentPlaybackState
                val needsLiveEdgeResync = wasSuppressed &&
                    userWantsPlay &&
                    _currentStream.value != null &&
                    (pendingResyncAfterAudioFocusGain ||
                        pendingResyncAfterNetworkRestore ||
                        exoStateAtGain == Player.STATE_ENDED ||
                        (hasEnteredReadyForAttempt && interruptedMs >= LIVE_PAUSE_RESYNC_THRESHOLD_MS))
                if (needsLiveEdgeResync) {
                    // Keep pendingResyncAfterAudioFocusGain true until resyncLiveEdgePreservingSelection
                    // synchronously stops ExoPlayer (leaving STATE_ENDED), avoiding any transient window
                    // where LivePlaybackServiceController could observe STATE_ENDED with !awaitingFocusResume.
                    pendingResyncAfterAudioFocusGain = true
                }
                currentSuppressionReason = Player.PLAYBACK_SUPPRESSION_REASON_NONE
                setAudioFocusInterrupted(false)
                if (!wasSuppressed || reconcileSleepTimer()) return

                if (userWantsPlay && _currentStream.value != null) {
                    pausedOrInterruptedSinceMs = -1L
                    if (needsLiveEdgeResync) {
                        resyncLiveEdgePreservingSelection("audio_focus_gain_${interruptedMs}ms")
                    } else {
                        pendingResyncAfterAudioFocusGain = false
                        // Brief audio dip (< 4.5s, e.g. notification chime): resume from buffer without reload
                        lastVideoFrameAtMs = clockMs()
                        val exo = _exoPlayer.value
                        if (exo != null && exo.isPlaying) {
                            _isPlaying.value = true
                        }
                        _isBuffering.value = currentPlaybackState == Player.STATE_BUFFERING
                        if (_isBuffering.value) {
                            startBufferingStallTimer(forceRestart = true)
                        }
                        syncStablePlaybackResetTimer()
                        syncStallWatchdogState()
                        syncLiveCatchUpState()
                        syncStreamTelemetryState()
                    }
                } else {
                    pendingResyncAfterAudioFocusGain = false
                }
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            lastKnownExoPlayWhenReady = playWhenReady
            if (released) return
            // A resync stops ExoPlayer itself (USER_REQUEST). A simultaneous external stop
            // still wins over the pending renewal and any asynchronous room/quality lookup.
            if (!playWhenReady && _currentStream.value != null &&
                (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS ||
                    reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY ||
                    reason == Player.PLAY_WHEN_READY_CHANGE_REASON_SUPPRESSED_TOO_LONG ||
                    reason == Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE)
            ) {
                onMediaPlaybackRequest?.invoke(false)
                pauseInternal(fromMediaControl = reason == Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE)
                AppLog.i("Player", "Playback paused by system or external control (reason=$reason)")
                return
            }
            if (playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE) {
                clearExpiredTimerBeforeExplicitPlay()
            }
            if (playWhenReady && reconcileSleepTimer()) return
            if (liveEdgeResyncInFlight) return
            if (!playWhenReady) {
                resetCatchUpPlaybackSpeed(cancelPollJob = true)
                cancelStallWatchdogJobs()
                syncStreamTelemetryState()
            } else {
                val stream = _currentStream.value ?: return
                if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE) onMediaPlaybackRequest?.invoke(true)
                val pausedSince = pausedOrInterruptedSinceMs
                val pausedMs = if (pausedSince >= 0L) {
                    (clockMs() - pausedSince).coerceAtLeast(0L)
                } else {
                    0L
                }
                userWantsPlay = true
                stallWatchdogExhausted = false
                pausedOrInterruptedSinceMs = -1L
                val needsResync = requiresPrepareAfterPause || pendingResyncAfterAudioFocusGain ||
                    pendingResyncAfterNetworkRestore ||
                    (hasEnteredReadyForAttempt && pausedMs >= LIVE_PAUSE_RESYNC_THRESHOLD_MS)
                if (needsResync) {
                    resyncLiveEdgePreservingSelection("play_when_ready_resume_${pausedMs}ms")
                } else {
                    pendingResyncAfterAudioFocusGain = false
                    lastVideoFrameAtMs = clockMs()
                    _exoPlayer.value?.let { exo ->
                        if (!exo.playWhenReady) {
                            lastKnownExoPlayWhenReady = true
                            exo.playWhenReady = true
                        }
                    }
                    if (!isAudioFocusSuppressed() && currentPlaybackState == Player.STATE_BUFFERING) {
                        _isBuffering.value = true
                        startBufferingStallTimer(forceRestart = true)
                    }
                    syncStallWatchdogState()
                    syncLiveCatchUpState()
                    syncStreamTelemetryState()
                    AppLog.i("Player", "Playback resumed on ${stream.platform.id}/${stream.roomId} (reason=$reason, pausedMs=$pausedMs)")
                }
            }
        }

        override fun onRenderedFirstFrame() {
            if (listening) return
            val preparedAt = candidatePreparedAtMs
            if (preparedAt >= 0L) {
                candidatePreparedAtMs = -1L
                val format = if (activeCandidateIsHls) "HLS" else "FLV"
                AppLog.i("Player", "First frame: $format candidate=${activeCandidateIndex + 1}/${activeCandidates.size} elapsedMs=${clockMs() - preparedAt}")
            }
            onVideoFrameRendered(
                presentationTimeUs = C.TIME_UNSET,
                countForTelemetry = renderedVideoFrames.get() == 0L
            )
            syncStallWatchdogState()
        }

        override fun onSurfaceSizeChanged(width: Int, height: Int) {
            if (!released && width > 0 && height > 0) {
                if (_isPlaying.value) {
                    lastVideoFrameAtMs = clockMs()
                }
                syncStallWatchdogState()
            }
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width > 0 && videoSize.height > 0) {
                val par = if (videoSize.pixelWidthHeightRatio > 0f) videoSize.pixelWidthHeightRatio else 1f
                val effectiveWidth = (videoSize.width * par).toInt().coerceAtLeast(1)
                _videoSize.value = effectiveWidth to videoSize.height
                syncStallWatchdogState()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            monitor?.playerError(error.errorCode)
            handlePlaybackError(error)
        }
    }

    private val analyticsListener = object : AnalyticsListener {
        override fun onRenderedFirstFrame(
            eventTime: AnalyticsListener.EventTime,
            output: Any,
            renderTimeMs: Long
        ) {
            onVideoFrameRendered(
                presentationTimeUs = C.TIME_UNSET,
                countForTelemetry = renderedVideoFrames.get() == 0L
            )
        }

        override fun onVideoInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?
        ) {
            _videoFrameRate.value = format.frameRate.takeIf { it in 10f..240f } ?: 0f
        }

        override fun onVideoDecoderReleased(eventTime: AnalyticsListener.EventTime, decoderName: String) {
            _activeVideoDecoderName.compareAndSet(decoderName, "")
        }

        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long
        ) {
            _activeVideoDecoderName.value = decoderName
            val hardware = if (BuildConfig.IS_TV) codecSelector.actualVideoHardware(decoderName) else null
            val isSoft = hardware?.not() ?: (AdaptiveDecodeCodecSelector.isSoftwareDecoderName(decoderName) ||
                _decodeMode.value == DecodeMode.SOFTWARE_ONLY)
            _isSoftwareDecodingActive.value = isSoft
            AppLog.i(
                "Player",
                "Video decoder initialized: $decoderName (mode=${_decodeMode.value}, software=$isSoft, initMs=$initializationDurationMs)"
            )
        }
    }

    init {
        registerNetworkCallbackIfAvailable()
    }

    /**
     * Records a decoded/rendered video frame timestamp for silent frozen-frame stall detection
     * and 5-second average picture telemetry.
     * Allocation-free on steady-state 60/120fps playback and callable directly in unit tests.
     */
    internal fun onVideoFrameRendered(
        presentationTimeUs: Long = C.TIME_UNSET,
        countForTelemetry: Boolean = true
    ) {
        if (released || videoDisabled) return
        val now = clockMs()
        val prevFrameWallMs = lastRenderedFrameWallMs.getAndSet(now)
        lastVideoFrameAtMs = now
        if (smoothRenderStartedAtMs < 0L) {
            smoothRenderStartedAtMs = now
        }
        if (countForTelemetry) {
            renderedVideoFrames.incrementAndGet()
            if (presentationTimeUs != C.TIME_UNSET) {
                val prevPts = lastRenderedPtsUs.getAndSet(presentationTimeUs)
                if (prevPts != C.TIME_UNSET) {
                    val deltaUs = presentationTimeUs - prevPts
                    if (deltaUs in 1_000L..500_000L) {
                        renderedMediaDurationUs.addAndGet(deltaUs)
                    }
                }
            } else if (prevFrameWallMs >= 0L) {
                val deltaWallMs = now - prevFrameWallMs
                if (deltaWallMs in 1L..500L) {
                    renderedMediaDurationUs.addAndGet(deltaWallMs * 1_000L)
                }
            }
        }
        if (!_isFirstFrameRendered.value) {
            _isFirstFrameRendered.value = true
        }
        if (appliedCatchUpSpeed != 1.0f && flvInPlaceRecoveryActive.get()) {
            val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
            if (mainLooper == null || Looper.myLooper() === mainLooper) {
                resetCatchUpPlaybackSpeed(cancelPollJob = false)
            } else {
                controllerScope.launch {
                    if (!released && flvInPlaceRecoveryActive.get()) {
                        resetCatchUpPlaybackSpeed(cancelPollJob = false)
                    }
                }
            }
        }
        if (hasRenderedFirstFrameForAttempt.compareAndSet(false, true)) {
            controllerScope.launch {
                if (released) return@launch
                if (_isBuffering.value || currentPlaybackState == Player.STATE_BUFFERING) {
                    startBufferingStallTimer(forceRestart = false)
                }
                syncStallWatchdogState()
            }
        }
    }

    /**
     * Updates the host UI visibility state (`true` when `MainActivity` is visible in foreground or PiP;
     * `false` when screen-off or backgrounded without PiP).
     *
     * When `false`, the video-frame freeze watchdog is suspended so background audio listening never
     * false-triggers `frozen_frame_2000ms` while no UI Surface is consuming video frames, whereas
     * `bufferingStallJob` continues monitoring real network stalls.
     */
    fun setHostForegroundState(inForegroundOrPiP: Boolean) {
        if (inForegroundOrPiP) {
            onHostForegrounded()
        } else if (_isHostInForeground.value) {
            _isHostInForeground.value = false
            resetFlvStallBurst()
            cancelRestoredFrameCheck()
            syncBackgroundVideo()
            if (released || listening) return
            stallWatchdogJob?.cancel()
            stallWatchdogJob = null
            syncStallWatchdogState()
        }
    }

    /**
     * Marks the host Activity as foregrounded / visible, resetting the video-frame watchdog baseline
     * and automatically resyncing to the live edge if playback died while backgrounded.
     */
    fun onHostForegrounded() {
        val wasBackgrounded = !_isHostInForeground.value
        _isHostInForeground.value = true
        if (released) return
        if (wasBackgrounded) {
            syncBackgroundVideo()
            if (reconcileSleepTimer()) return
            lastVideoFrameAtMs = clockMs()
            if (!listening) {
                // The one-shot background timer shares the frame watchdog's job slot.
                // Resume checking frames immediately, with a fresh rendering baseline.
                stallWatchdogJob?.cancel()
                stallWatchdogJob = null
                smoothRenderStartedAtMs = -1L
            }
        }
        val awaitingRestore = pendingResyncAfterNetworkRestore
        if (!userWantsPlay && !awaitingRestore) return
        val stream = _currentStream.value
        if (stream != null &&
            !isAudioFocusSuppressed() &&
            !liveEdgeResyncInFlight &&
            !stallRefreshInFlight
        ) {
            val exo = _exoPlayer.value
            val exoState = exo?.playbackState ?: currentPlaybackState
            val fellIntoDeadState = awaitingRestore ||
                stallWatchdogExhausted ||
                _playerError.value != null ||
                exo == null ||
                (pendingAsyncPlayJob == null && (exoState == Player.STATE_IDLE || exoState == Player.STATE_ENDED))
            if (fellIntoDeadState) {
                if (!userWantsPlay) {
                    userWantsPlay = true
                }
                consecutiveStallRecoveries = 0
                stallWatchdogExhausted = false
                networkRenewAttempts = 0
                resyncLiveEdgePreservingSelection(REASON_HOST_FOREGROUNDED)
                return
            }
        }
        if (_isBuffering.value || currentPlaybackState == Player.STATE_BUFFERING) {
            startBufferingStallTimer(forceRestart = false)
        }
        syncStallWatchdogState()
    }

    /**
     * An explicit host signal can request immediate recovery. System callbacks go through
     * [NetworkRestoreGate] to avoid retrying before DNS is available. Resync the live edge if
     * playback previously failed due to a network outage or stall cap exhaustion.
     */
    fun onNetworkRestored() {
        if (released) return
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        val currentLooper = runCatching { Looper.myLooper() }.getOrNull()
        if (mainLooper != null && currentLooper !== mainLooper) {
            controllerScope.launch {
                networkRestoreGate.reset()
                handleNetworkRestoredOnMain()
            }
        } else {
            networkRestoreGate.reset()
            handleNetworkRestoredOnMain()
        }
    }

    private fun handleNetworkRestoredOnMain() {
        if (released || reconcileSleepTimer() || _currentStream.value == null) return
        val awaitingRestore = pendingResyncAfterNetworkRestore
        if (!userWantsPlay && !awaitingRestore) return
        if (isAudioFocusSuppressed()) {
            if (awaitingRestore || stallWatchdogExhausted || _playerError.value != null) {
                if (awaitingRestore) {
                    userWantsPlay = true
                }
                pendingResyncAfterAudioFocusGain = true
            }
            return
        }
        if (liveEdgeResyncInFlight || stallRefreshInFlight) return
        val shouldRecover = awaitingRestore ||
            stallWatchdogExhausted ||
            (_playerError.value != null && lastErrorWasNetworkRelated)
        if (shouldRecover) {
            if (!userWantsPlay) {
                userWantsPlay = true
            }
            consecutiveStallRecoveries = 0
            stallWatchdogExhausted = false
            networkRenewAttempts = 0
            resyncLiveEdgePreservingSelection(REASON_NETWORK_RESTORED)
        }
    }

    /**
     * Registers a default [ConnectivityManager.NetworkCallback] when a system [ConnectivityManager]
     * is available (no-op in pure JVM unit tests where `Context` has no system services).
     */
    private fun registerNetworkCallbackIfAvailable() {
        if (released || registeredNetworkCallback != null || networkMonitor23 != null) return
        try {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    flvRouteHealth.networkChanged()
                    defaultNetwork.available(network)
                    controllerScope.launch {
                        resetFlvStallBurst()
                        monitor?.networkChanged("netAvailable")
                        networkRestoreGate.available(network)
                    }
                }

                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities
                ) {
                    val validated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    if (!defaultNetwork.update(network, validated)) return
                    controllerScope.launch {
                        monitor?.networkChanged(if (validated) "netValidated" else "netUnvalidated")
                        networkRestoreGate.validationChanged(network, validated)
                    }
                }

                override fun onLost(network: Network) {
                    defaultNetwork.lost(network)
                    controllerScope.launch {
                        monitor?.networkChanged("netLost")
                        networkRestoreGate.lost(network)
                    }
                }
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
                networkMonitor23 = watchDefaultNetwork23(appContext, cm, controllerScope, callback)
                return
            }
            cm.registerDefaultNetworkCallback(callback)
            connectivityManager = cm
            registeredNetworkCallback = callback
        } catch (_: Throwable) {
            // No-op in JVM unit tests or restricted contexts without ConnectivityManager
        }
    }

    private fun unregisterNetworkCallbackIfNeeded() {
        networkMonitor23?.close()
        networkMonitor23 = null
        val cm = connectivityManager
        val cb = registeredNetworkCallback
        connectivityManager = null
        registeredNetworkCallback = null
        flvRouteHealth.networkChanged()
        defaultNetwork.clear()
        if (cm != null && cb != null) {
            try {
                cm.unregisterNetworkCallback(cb)
            } catch (_: Throwable) {
                // Already unregistered
            }
        }
    }

    /**
     * Updates the room display metadata exposed to Media3 [MediaItem.mediaMetadata], [MediaSession],
     * and Android 13–17 lockscreen / notification media controls without rebuffering active streams.
     */
    fun updateRoomMetadata(
        title: String,
        subtitle: String,
        artworkUri: String? = null
    ) {
        val next = RoomMediaMetadata(
            title = title.trim(),
            subtitle = subtitle.trim(),
            artworkUri = artworkUri?.trim()?.takeIf { it.isNotEmpty() }
        )
        if (_roomMetadata.value != next) {
            _roomMetadata.value = next
        }
    }

    /**
     * Builds a Media3 [MediaMetadata] snapshot combining [_roomMetadata] with fallback stream labels.
     */
    fun buildCurrentMediaMetadata(streamOverride: PlayableStream? = _currentStream.value): MediaMetadata {
        return buildMedia3Metadata(_roomMetadata.value, streamOverride)
    }

    /**
     * Enables or disables automatic 2-second live stall detection & stream refresh recovery.
     */
    fun setAutoRefreshOnStall(enabled: Boolean) {
        _autoRefreshOnStall.value = enabled
        if (released) return
        if (!enabled) {
            if (stallRefreshInFlight) {
                cancelStallRefresh()
                _isBuffering.value = currentPlaybackState == Player.STATE_BUFFERING
            }
            cancelStallWatchdogJobs()
            _stallRecoveryNotice.value = null
        } else {
            lastVideoFrameAtMs = clockMs()
            if (_isBuffering.value || currentPlaybackState == Player.STATE_BUFFERING) {
                startBufferingStallTimer(forceRestart = true)
            }
            syncStallWatchdogState()
        }
    }

    /**
     * Starts or switches playback to [stream], supporting both HTTP-FLV (with seamless Douyu 290s
     * FLV tag splicing via [SeamlessFlvRenewalDataSource]) and HLS (`.m3u8`).
     */
    fun playStream(
        stream: PlayableStream,
        onRenewStream: (suspend () -> PlayableStream?)? = null,
        roomTitle: String? = null,
        roomSubtitle: String? = null,
        roomArtworkUri: String? = null,
        onRenewStreamResult: (suspend () -> StreamRenewResult)? = null,
        onStreamUnavailable: ((LiveStatus) -> Unit)? = null,
        manualLineSelection: Boolean = false
    ) {
        if (released) return
        networkRestoreGate.reset()
        if (roomTitle != null || roomSubtitle != null || roomArtworkUri != null) {
            val prevMeta = _roomMetadata.value
            updateRoomMetadata(
                title = roomTitle ?: prevMeta.title,
                subtitle = roomSubtitle ?: prevMeta.subtitle,
                artworkUri = roomArtworkUri ?: prevMeta.artworkUri
            )
        }

        playbackGeneration.incrementAndGet()
        pendingAsyncPlayJob?.cancel()
        pendingAsyncPlayJob = null
        cancelHlsRenewal()
        cancelStablePlaybackResetTimer()
        resetCatchUpPlaybackSpeed(cancelPollJob = true)
        resetStreamTelemetryState()
        cancelStallWatchdogJobs()

        val previousStream = _currentStream.value
        val isSameRoom = isSameLiveRoom(previousStream, stream)
        // Only a new play request gets another fallback, never an automatic URL refresh.
        avcFallbackActive = false
        // Resolving a native audio variant (or restoring video from it) is asynchronous.
        // Respect a pause made before or during that lookup, including a background pause.
        val keepPaused = isSameRoom && !userWantsPlay && (listening || stream.currentQuality.isAudioOnly)
        if (!isSameRoom) {
            hlsTargetOffsetMs = HLS_LIVE_TARGET_OFFSET_MS
            lastHlsEdgeSeekMs = -1L
            lastHlsEdgeRetryMs = -1L
        }
        if (!isSameRoom || stream.currentQuality.isAudioOnly) {
            setVideoTrackDisabled(false)
            resetBackgroundTracks()
        }
        if (stream.currentQuality.isAudioOnly || previousStream?.currentQuality?.isAudioOnly == true) {
            _isFirstFrameRendered.value = false
            _videoFrameRate.value = 0f
        }
        val orderedCandidates = buildOrderedCandidates(stream)
        val nextPrimaryIsHls = orderedCandidates.firstOrNull()?.let(::isHlsCandidate) ?: isHlsStream(stream)
        if (previousStream != null && !isSameRoom) {
            detachActiveTap(REASON_TAP_DETACHED_ROOM_CHANGED, clearHlsCache = true)
        } else if (previousStream != null && activeCandidateIsHls != nextPrimaryIsHls) {
            detachActiveTap(REASON_TAP_DETACHED_FORMAT_CHANGED, clearHlsCache = true)
        }
        if (!isSameRoom) {
            _stallRecoveryCount.value = 0
            _isFirstFrameRendered.value = false
            _videoFrameRate.value = 0f
        }

        userWantsPlay = !keepPaused
        currentSuppressionReason = Player.PLAYBACK_SUPPRESSION_REASON_NONE
        setAudioFocusInterrupted(false)
        pausedOrInterruptedSinceMs = if (keepPaused) clockMs() else -1L
        pendingResyncAfterAudioFocusGain = false
        pendingResyncAfterNetworkRestore = false
        lastErrorWasNetworkRelated = false
        liveEdgeResyncInFlight = false
        stallRefresh = null
        stallWatchdogExhausted = false
        consecutiveStallRecoveries = 0
        readyEnteredAtMs = -1L
        flvInPlaceRecoveryActive.set(false)
        _stallRecoveryNotice.value = null
        manualFlvLine = manualLineSelection
        activeCandidates = orderedCandidates
        activeCandidateIndex = 0
        activeCandidateIsHls = nextPrimaryIsHls
        onRenewResultCallback = onRenewStreamResult ?: onRenewStream?.let { legacy ->
            {
                val renewed = legacy.invoke()
                if (renewed != null) {
                    StreamRenewResult.Success(renewed)
                } else {
                    StreamRenewResult.TransientError(message = null, isNetworkError = false)
                }
            }
        }
        onStreamUnavailableCallback = onStreamUnavailable
        networkRenewAttempts = 0
        _playerError.value = null
        // Media3 can keep the decoder across line/quality changes without another
        // initialization event. Clear it on release or replacement of the player.
        if (!isSameRoom || stream.currentQuality.isAudioOnly) _activeVideoDecoderName.value = ""
        _currentStream.value = stream

        // Restore user's preferred decode mode on fresh stream load if previously auto-degraded
        if (_decodeMode.value != preferredDecodeMode) {
            _decodeMode.value = preferredDecodeMode
            codecSelector.mode = preferredDecodeMode
            _isSoftwareDecodingActive.value = preferredDecodeMode == DecodeMode.SOFTWARE_ONLY
            rebuildPlayerPreservingSurface(preferredDecodeMode)
        }

        AppLog.i(
            "Player",
            "playStream: platform=${stream.platform.id} room=${stream.roomId} quality=${stream.currentQuality.name} line=${stream.currentLine.name} format=${stream.format} mode=$preferredDecodeMode"
        )
        prepareCurrentCandidate(stream)
    }

    fun play() {
        if (released || _currentStream.value == null) return
        networkRestoreGate.reset()
        val pausedSince = pausedOrInterruptedSinceMs
        val pausedMs = if (pausedSince >= 0L) {
            (clockMs() - pausedSince).coerceAtLeast(0L)
        } else {
            0L
        }
        userWantsPlay = true
        stallWatchdogExhausted = false
        pausedOrInterruptedSinceMs = -1L

        val needsLiveEdgeResync = requiresPrepareAfterPause || pendingResyncAfterAudioFocusGain ||
            pendingResyncAfterNetworkRestore ||
            (hasEnteredReadyForAttempt && pausedMs >= LIVE_PAUSE_RESYNC_THRESHOLD_MS)
        if (needsLiveEdgeResync) {
            resyncLiveEdgePreservingSelection("resume_after_pause_${pausedMs}ms")
            return
        }
        pendingResyncAfterAudioFocusGain = false

        val exo = _exoPlayer.value
        if (exo == null || exo.playbackState == Player.STATE_IDLE || exo.playbackState == Player.STATE_ENDED) {
            resyncLiveEdgePreservingSelection("resume_from_idle_or_ended")
            return
        }
        lastVideoFrameAtMs = clockMs()
        lastKnownExoPlayWhenReady = true
        exo.playWhenReady = true
        exo.play()
        if (userWantsPlay && !isAudioFocusSuppressed() && currentPlaybackState == Player.STATE_BUFFERING) {
            _isBuffering.value = true
            startBufferingStallTimer(forceRestart = true)
        }
        syncStallWatchdogState()
        syncLiveCatchUpState()
        syncStreamTelemetryState()
    }

    fun pause() = pauseInternal(fromMediaControl = false)

    private fun pauseInternal(fromMediaControl: Boolean) {
        networkRestoreGate.reset()
        setMediaResumeWindow(fromMediaControl)
        if (_currentStream.value != null && pausedOrInterruptedSinceMs < 0L) {
            pausedOrInterruptedSinceMs = clockMs()
        }
        userWantsPlay = false
        currentSuppressionReason = Player.PLAYBACK_SUPPRESSION_REASON_NONE
        setAudioFocusInterrupted(false)
        pendingResyncAfterAudioFocusGain = false
        pendingResyncAfterNetworkRestore = false
        lastErrorWasNetworkRelated = false
        smoothRenderStartedAtMs = -1L
        resetCatchUpPlaybackSpeed(cancelPollJob = true)
        // A watchdog refresh leaves the old MediaSource usable until it commits.
        // Cancelling just its job preserves the FLV loader across a brief pause.
        cancelStallRefresh()
        if (liveEdgeResyncInFlight || pendingAsyncPlayJob != null) {
            requiresPrepareAfterPause = true
            playbackGeneration.incrementAndGet()
            pendingAsyncPlayJob?.cancel()
            pendingAsyncPlayJob = null
            liveEdgeResyncInFlight = false
        }
        _isBuffering.value = false
        cancelStallWatchdogJobs()
        cancelStablePlaybackResetTimer()
        _stallRecoveryNotice.value = null
        lastKnownExoPlayWhenReady = false
        _exoPlayer.value?.let { exo ->
            if (exo.playWhenReady) exo.pause()
        }
        _isPlaying.value = false
        syncStreamTelemetryState()
        _streamTelemetry.value = PlayerStreamTelemetry()
    }

    fun togglePlayPause() {
        if (released || _currentStream.value == null) return
        val exo = _exoPlayer.value
        if (userWantsPlay && exo != null && (exo.isPlaying || exo.playWhenReady)) {
            pause()
        } else {
            play()
        }
    }

    /**
     * Explicit user Stop action: halts live playback, cancels active FLV/HLS network streams,
     * detaches any active recording tap (allowing the recorder's standalone bridge to continue),
     * clears & hides the video surface, and releases [ExoPlayer] + hardware decoders while
     * preserving the current room session, quality, and CDN line so [play] resumes cleanly at
     * the real-time live edge.
     */
    fun stopPlayback(reason: String = "user_stop") {
        if (released) return
        pause()
        releaseExoPlayerPreservingSession(reason = reason, detachTap = true)
    }

    fun togglePlayStop() {
        if (released || _currentStream.value == null) return
        if (userWantsPlay) {
            stopPlayback("user_toggle_stop")
        } else {
            play()
        }
    }

    fun reload() {
        if (released) return
        val stream = _currentStream.value ?: return
        networkRestoreGate.reset()
        userWantsPlay = true
        pausedOrInterruptedSinceMs = -1L
        pendingResyncAfterAudioFocusGain = false
        pendingResyncAfterNetworkRestore = false
        lastErrorWasNetworkRelated = false
        liveEdgeResyncInFlight = false
        stallRefresh = null
        stallWatchdogExhausted = false
        consecutiveStallRecoveries = 0
        networkRenewAttempts = 0
        _stallRecoveryNotice.value = null
        resetStreamTelemetryState()
        cancelStallWatchdogJobs()
        cancelStablePlaybackResetTimer()
        val richRenewer = onRenewResultCallback
        val unavailableCb = onStreamUnavailableCallback
        if (richRenewer != null) {
            pendingAsyncPlayJob?.cancel()
            val gen = playbackGeneration.incrementAndGet()
            _isBuffering.value = true
            _playerError.value = null
            pendingAsyncPlayJob = controllerScope.launch {
                val result = withContext(ioDispatcher) {
                    runCatchingCancellable { richRenewer.invoke() }.getOrElse { err ->
                        StreamRenewResult.TransientError(
                            message = err.localizedMessage,
                            isNetworkError = true
                        )
                    }
                }
                if (released || playbackGeneration.get() != gen || !userWantsPlay) return@launch
                pendingAsyncPlayJob = null
                when (result) {
                    is StreamRenewResult.Success -> {
                        playStream(
                            stream = result.stream,
                            onRenewStream = null,
                            onRenewStreamResult = richRenewer,
                            onStreamUnavailable = unavailableCb
                        )
                    }

                    is StreamRenewResult.Unavailable -> {
                        terminateAfterStreamUnavailable(result.status, result.message)
                    }

                    is StreamRenewResult.TransientError -> {
                        playStream(
                            stream = stream,
                            onRenewStream = null,
                            onRenewStreamResult = richRenewer,
                            onStreamUnavailable = unavailableCb
                        )
                    }
                }
            }
        } else {
            playStream(
                stream = stream,
                onRenewStream = null,
                onRenewStreamResult = null,
                onStreamUnavailable = unavailableCb
            )
        }
    }

    /**
     * Immediately stops and clears any stale buffered pre-call / pre-pause media from [ExoPlayer]
     * (guaranteeing 0 ms of stale audio/video playback), resolves a fresh live-edge URL via
     * [onRenewResultCallback], and resumes playback while preserving the user's current CDN line
     * (`TX` stays `TX`) without incrementing [_stallRecoveryCount] or flashing [_stallRecoveryNotice].
     */
    internal fun resyncLiveEdgePreservingSelection(reason: String) {
        if (released) return
        val stream = _currentStream.value ?: return
        if (!userWantsPlay) return

        val previousCandidate = activeCandidates.getOrNull(activeCandidateIndex)
        AppLog.i(
            "Player",
            "Live-edge resync ($reason) on ${stream.platform.id}/${stream.roomId} preserving line=${previousCandidate?.line?.id ?: stream.currentLine.id}"
        )

        val gen = playbackGeneration.incrementAndGet()
        pendingAsyncPlayJob?.cancel()
        pendingAsyncPlayJob = null
        cancelHlsRenewal()
        cancelStablePlaybackResetTimer()
        resetCatchUpPlaybackSpeed(cancelPollJob = true)
        resetStreamTelemetryState()
        cancelStallWatchdogJobs()

        stallRefresh = null
        stallWatchdogExhausted = false
        val wasAwaitingNetworkRestore = pendingResyncAfterNetworkRestore
        // Keep transient errors covered by the network wait until they are cleared.
        _playerError.value = null
        pendingResyncAfterNetworkRestore = false
        lastErrorWasNetworkRelated = false
        if (wasAwaitingNetworkRestore ||
            reason == REASON_NETWORK_RESTORED ||
            reason == REASON_HOST_FOREGROUNDED ||
            reason.startsWith("resume_")
        ) {
            networkRenewAttempts = 0
        }
        pausedOrInterruptedSinceMs = -1L
        hasEnteredReadyForAttempt = false
        readyEnteredAtMs = -1L
        hasRenderedFirstFrameForAttempt.set(false)
        _isFirstFrameRendered.value = false
        flvInPlaceRecoveryActive.set(false)
        smoothRenderStartedAtMs = -1L
        lastVideoFrameAtMs = clockMs()
        _stallRecoveryNotice.value = null

        // Synchronously halt & flush ExoPlayer so 0 ms of stale pre-call/pre-pause buffer can play
        liveEdgeResyncInFlight = true
        try {
            lastKnownExoPlayWhenReady = false
            _exoPlayer.value?.let { exo ->
                hlsTapHub.markPlaybackStoppingOrSwitching()
                exo.playWhenReady = false
                exo.stop()
                exo.clearMediaItems()
            }
        } finally {
            liveEdgeResyncInFlight = false
        }
        currentPlaybackState = Player.STATE_IDLE
        _isPlaying.value = false
        // Clear pending audio-focus resync flag AFTER exo.stop() has moved ExoPlayer out of STATE_ENDED.
        pendingResyncAfterAudioFocusGain = false

        val renewer = onRenewResultCallback
        if (renewer != null) {
            liveEdgeResyncInFlight = true
            _isBuffering.value = true
            pendingAsyncPlayJob = controllerScope.launch {
                try {
                    val result = withContext(ioDispatcher) {
                        runCatchingCancellable { renewer.invoke() }.getOrElse { err ->
                            StreamRenewResult.TransientError(
                                message = err.localizedMessage,
                                isNetworkError = true
                            )
                        }
                    }
                    if (released || playbackGeneration.get() != gen || !userWantsPlay) {
                        return@launch
                    }
                    if (isAudioFocusSuppressed()) {
                        pendingResyncAfterAudioFocusGain = true
                        _isBuffering.value = false
                        return@launch
                    }
                    pendingAsyncPlayJob = null
                    when (result) {
                        is StreamRenewResult.Unavailable -> {
                            liveEdgeResyncInFlight = false
                            terminateAfterStreamUnavailable(result.status, result.message)
                        }

                        is StreamRenewResult.Success -> {
                            val targetStream = result.stream
                            _currentStream.value = targetStream
                            val ordered = sessionCandidates(targetStream)
                            activeCandidates = ordered
                            activeCandidateIndex = selectPreservedCandidateIndex(
                                candidates = ordered,
                                previousCandidate = previousCandidate,
                                targetStream = targetStream
                            )
                            liveEdgeResyncInFlight = false
                            prepareCurrentCandidate(targetStream)
                        }

                        is StreamRenewResult.TransientError -> {
                            _currentStream.value = stream
                            val ordered = sessionCandidates(stream)
                            activeCandidates = ordered
                            activeCandidateIndex = selectPreservedCandidateIndex(
                                candidates = ordered,
                                previousCandidate = previousCandidate,
                                targetStream = stream
                            )
                            liveEdgeResyncInFlight = false
                            prepareCurrentCandidate(stream)
                        }
                    }
                } finally {
                    if (playbackGeneration.get() == gen) {
                        liveEdgeResyncInFlight = false
                    }
                }
            }
        } else {
            if (activeCandidates.isEmpty()) {
                activeCandidates = sessionCandidates(stream)
            }
            activeCandidateIndex = selectPreservedCandidateIndex(
                candidates = activeCandidates,
                previousCandidate = previousCandidate,
                targetStream = stream
            )
            prepareCurrentCandidate(stream)
        }
    }

    /**
     * Releases the underlying [ExoPlayer] instance, hardware MediaCodec pipeline, and stale buffered
     * media while the stream is already paused (e.g. backgrounded without an active background FGS or
     * recording tap), preserving the live room session, selected quality/CDN candidates, metadata,
     * video aspect dimensions, and pause timestamp so calling [play] seamlessly resyncs at the live edge.
     */
    fun suspendPausedPlayer(reason: String = "background_paused"): Boolean {
        if (released || userWantsPlay || isAudioFocusSuppressed()) return false
        if (_currentStream.value == null) return false
        val hasActiveTap = synchronized(tapLock) {
            activeFlvTapSubscription != null || activeHlsTapSubscription != null
        }
        if (hasActiveTap) return false
        return releaseExoPlayerPreservingSession(reason = reason, detachTap = false)
    }

    private fun releaseExoPlayerPreservingSession(
        reason: String,
        detachTap: Boolean
    ): Boolean {
        if (detachTap) {
            detachActiveTap(REASON_TAP_DETACHED_STOPPED, clearHlsCache = true)
        }
        activeAllocator?.trim()
        activeAllocator = null
        val old = _exoPlayer.value
        resetBackgroundTracks()

        playbackGeneration.incrementAndGet()
        cancelActiveFlvRequests()
        pendingAsyncPlayJob?.cancel()
        pendingAsyncPlayJob = null
        cancelHlsRenewal()
        cancelStablePlaybackResetTimer()
        resetCatchUpPlaybackSpeed(cancelPollJob = true)
        cancelStallWatchdogJobs()
        resetStreamTelemetryState()
        stallRefresh = null
        liveEdgeResyncInFlight = false
        currentPlaybackState = Player.STATE_IDLE
        lastKnownExoPlayWhenReady = false
        hasEnteredReadyForAttempt = false
        readyEnteredAtMs = -1L
        hasRenderedFirstFrameForAttempt.set(false)
        _isFirstFrameRendered.value = false
        flvInPlaceRecoveryActive.set(false)
        smoothRenderStartedAtMs = -1L
        candidatePreparedAtMs = -1L
        if (_currentStream.value != null && pausedOrInterruptedSinceMs < 0L) {
            pausedOrInterruptedSinceMs = clockMs()
        }
        _isPlaying.value = false
        _isBuffering.value = false
        _stallRecoveryNotice.value = null
        _activeVideoDecoderName.value = ""
        _videoFrameRate.value = 0f
        _activePlaybackSpeed.value = 1.0f

        if (old == null) {
            attachedSurfaceView?.let { sv ->
                sv.keepScreenOn = false
                sv.visibility = View.GONE
            }
            attachedTextureView?.let { tv ->
                tv.keepScreenOn = false
                tv.visibility = View.GONE
            }
            return false
        }

        monitor?.detach()
        _exoPlayer.value = null
        attachedSurfaceView?.let { sv ->
            sv.keepScreenOn = false
            sv.visibility = View.GONE
            old.clearVideoSurfaceView(sv)
        }
        attachedTextureView?.let { tv ->
            tv.keepScreenOn = false
            tv.visibility = View.GONE
            old.clearVideoTextureView(tv)
        }
        AppLog.i(
            "Player",
            "Released ExoPlayer ($reason); stopped decoder and stream buffer while preserving live room session"
        )
        old.removeListener(playerListener)
        old.removeAnalyticsListener(analyticsListener)
        old.clearVideoFrameMetadataListener(videoFrameMetadataListener)
        hlsTapHub.markPlaybackStoppingOrSwitching()
        old.playWhenReady = false
        old.stop()
        old.clearMediaItems()
        old.release()
        return true
    }

    fun stop() {
        endMonitoring("stop")
        discardStream()
    }

    /** Clear the fast-start source and its renewer while keeping the room's monitor. */
    internal fun discardStream() {
        networkRestoreGate.reset()
        setMediaResumeWindow(false)
        monitor?.detach()
        resetBackgroundTracks()
        _videoTrackDisabled.value = false
        playbackGeneration.incrementAndGet()
        cancelActiveFlvRequests()
        candidatePreparedAtMs = -1L
        _stallRecoveryCount.value = 0
        lastKnownExoPlayWhenReady = false
        detachActiveTap(REASON_TAP_DETACHED_STOPPED, clearHlsCache = true)
        pendingAsyncPlayJob?.cancel()
        pendingAsyncPlayJob = null
        cancelHlsRenewal()
        resetCatchUpPlaybackSpeed(cancelPollJob = true)
        activeCandidateIsHls = false
        lastBufferingStateAtMs = -1L
        userWantsPlay = false
        currentSuppressionReason = Player.PLAYBACK_SUPPRESSION_REASON_NONE
        setAudioFocusInterrupted(false)
        pausedOrInterruptedSinceMs = -1L
        pendingResyncAfterAudioFocusGain = false
        pendingResyncAfterNetworkRestore = false
        lastErrorWasNetworkRelated = false
        liveEdgeResyncInFlight = false
        stallRefresh = null
        stallWatchdogExhausted = false
        consecutiveStallRecoveries = 0
        currentPlaybackState = Player.STATE_IDLE
        hasEnteredReadyForAttempt = false
        readyEnteredAtMs = -1L
        hasRenderedFirstFrameForAttempt.set(false)
        _isFirstFrameRendered.value = false
        flvInPlaceRecoveryActive.set(false)
        smoothRenderStartedAtMs = -1L
        cancelStallWatchdogJobs()
        cancelStablePlaybackResetTimer()
        _stallRecoveryNotice.value = null

        _currentStream.value = null
        _roomMetadata.value = RoomMediaMetadata()
        activeCandidates = emptyList()
        activeCandidateIndex = 0
        onRenewResultCallback = null
        onStreamUnavailableCallback = null
        networkRenewAttempts = 0
        _playerError.value = null
        _isPlaying.value = false
        _isBuffering.value = false
        _activeVideoDecoderName.value = ""
        _videoSize.value = 0 to 0
        _videoFrameRate.value = 0f
        _activePlaybackSpeed.value = 1.0f
        resetStreamTelemetryState()

        activeAllocator?.trim()
        activeAllocator = null
        val old = _exoPlayer.value
        _exoPlayer.value = null
        attachedSurfaceView?.let { sv ->
            sv.keepScreenOn = false
            sv.visibility = View.GONE
            old?.clearVideoSurfaceView(sv)
        }
        attachedTextureView?.let { tv ->
            tv.keepScreenOn = false
            tv.visibility = View.GONE
            old?.clearVideoTextureView(tv)
        }
        if (old != null) {
            AppLog.i("Player", "Stopping and releasing ExoPlayer instance")
            old.removeListener(playerListener)
            old.removeAnalyticsListener(analyticsListener)
            old.clearVideoFrameMetadataListener(videoFrameMetadataListener)
            old.playWhenReady = false
            old.stop()
            old.clearMediaItems()
            old.release()
        }
    }

    /**
     * Switches between [DecodeMode.HARDWARE_DEFAULT] and [DecodeMode.SOFTWARE_ONLY] at runtime,
     * rebuilding the renderer pipeline and seamlessly resuming the active stream when one is open.
     */
    fun setDecodeMode(mode: DecodeMode) {
        if (released) return
        preferredDecodeMode = mode
        val stream = _currentStream.value
        if (stream == null) {
            _decodeMode.value = mode
            codecSelector.mode = mode
            _activeVideoDecoderName.value = ""
            _isSoftwareDecodingActive.value = mode == DecodeMode.SOFTWARE_ONLY
            _playerError.value = null
            return
        }
        if (_decodeMode.value == mode && _exoPlayer.value != null) return
        if (!userWantsPlay && _exoPlayer.value == null) {
            _decodeMode.value = mode
            codecSelector.mode = mode
            _activeVideoDecoderName.value = ""
            _isSoftwareDecodingActive.value = mode == DecodeMode.SOFTWARE_ONLY
            _playerError.value = null
            return
        }

        playbackGeneration.incrementAndGet()
        pendingAsyncPlayJob?.cancel()
        pendingAsyncPlayJob = null

        _decodeMode.value = mode
        codecSelector.mode = mode
        _activeVideoDecoderName.value = ""
        _isSoftwareDecodingActive.value = mode == DecodeMode.SOFTWARE_ONLY
        _playerError.value = null

        rebuildPlayerPreservingSurface(mode)
        prepareCurrentCandidate(stream)
    }

    internal fun onSelectedTracksChanged(audio: Boolean, video: Boolean, hasVideoTrack: Boolean) {
        selectedAudioAndVideo = audio && video
        if (!audio && hasVideoTrack && videoDisabled) {
            // A renewed line can lose its audio track. Never strand the user with no renderer.
            setVideoTrackDisabled(false)
        }
        syncBackgroundVideo()
        syncRestoredFrameCheck()
    }

    internal fun onRecordingChanged(active: Boolean) {
        if (recordingActive == active) return
        recordingActive = active
        if (active) resetFlvStallBurst()
        syncBackgroundVideo()
    }

    // One continuous period of invisible, eligible playback. Changing the screen state
    // changes the deadline without extending it on each broadcast or track update.
    internal fun onScreenInteractiveChanged(screenOn: Boolean) {
        if (screenInteractive == screenOn || released) return
        screenInteractive = screenOn
        if (backgroundVideoEligibleAtMs < 0L) return
        backgroundVideoJob?.cancel()
        backgroundVideoJob = null
        syncBackgroundVideo()
    }

    private fun cancelBackgroundVideoWait() {
        backgroundVideoJob?.cancel()
        backgroundVideoJob = null
        backgroundVideoEligibleAtMs = -1L
    }

    private fun resetBackgroundTracks() {
        cancelBackgroundVideoWait()
        selectedAudioAndVideo = false
        backgroundVideoSuspended = false
    }

    private fun canSuspendVideo(): Boolean =
        !released && !_isHostInForeground.value && !recordingActive && !listening &&
            selectedAudioAndVideo && _isPlaying.value && userWantsPlay && !isAudioFocusSuppressed() &&
            _currentStream.value != null && _exoPlayer.value != null

    private fun syncBackgroundVideo() {
        if (!canSuspendVideo()) {
            cancelBackgroundVideoWait()
            if (backgroundVideoSuspended && (_isHostInForeground.value || recordingActive)) {
                setVideoTrackDisabled(false)
            }
            return
        }
        if (backgroundVideoJob?.isActive == true) return
        val now = clockMs()
        if (backgroundVideoEligibleAtMs < 0L) backgroundVideoEligibleAtMs = now
        val grace = if (screenInteractive) BACKGROUND_VIDEO_GRACE_MS else SCREEN_OFF_VIDEO_GRACE_MS
        val elapsed = (now - backgroundVideoEligibleAtMs).coerceAtLeast(0L)
        backgroundVideoJob = controllerScope.launch {
            delay((grace - elapsed).coerceAtLeast(0L))
            backgroundVideoJob = null
            backgroundVideoEligibleAtMs = -1L
            if (!canSuspendVideo()) return@launch
            if (synchronized(tapLock) { activeFlvTapSubscription != null || activeHlsTapSubscription != null }) {
                return@launch
            }
            val exo = _exoPlayer.value ?: return@launch
            if (!exo.playWhenReady || exo.playbackState != Player.STATE_READY) return@launch
            backgroundVideoSuspended = true
            updateVideoDecoding(exo, disabled = true)
        }
    }

    /** Stop or restore decoding while keeping the live source, audio focus and recording tap intact. */
    internal fun setVideoTrackDisabled(disabled: Boolean) {
        if (released || (disabled == _videoTrackDisabled.value && !backgroundVideoSuspended)) return
        val wasDisabled = videoDisabled
        cancelRestoredFrameCheck()
        awaitingRestoredFrame = !disabled && backgroundVideoSuspended && _isHostInForeground.value &&
            userWantsPlay && renderedVideoFrames.get() > 0L
        backgroundVideoSuspended = false
        val exo = _exoPlayer.value
        if (exo == null) {
            // Stop keeps the room, but releases the player. Allow returning to video
            // for the next Play without starting a new connection or decoder here.
            if (!disabled) _videoTrackDisabled.value = false
            return
        }
        if (disabled && (_currentStream.value == null || _currentStream.value?.currentQuality?.isAudioOnly == true)) return
        _videoTrackDisabled.value = disabled
        if (wasDisabled != disabled) updateVideoDecoding(exo, disabled)
    }

    private fun updateVideoDecoding(exo: ExoPlayer, disabled: Boolean) {
        resetFlvStallBurst()
        stallWatchdogJob?.cancel()
        stallWatchdogJob = null
        hasRenderedFirstFrameForAttempt.set(false)
        _isFirstFrameRendered.value = false
        _activeVideoDecoderName.value = ""
        _videoFrameRate.value = 0f
        smoothRenderStartedAtMs = -1L
        lastVideoFrameAtMs = clockMs()
        candidatePreparedAtMs = if (disabled) -1L else lastVideoFrameAtMs
        if (!disabled && awaitingRestoredFrame) monitor?.videoRestoreRequested()
        applyVideoTrackSelection(exo, disabled)
        if (!disabled && videoViewDeferred) attachActiveVideoView(exo)
        AppLog.i("Player", "Video decoding disabled=$disabled background=$backgroundVideoSuspended")
        syncStallWatchdogState()
    }

    private fun applyVideoTrackSelection(exo: ExoPlayer, disabled: Boolean) {
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, disabled)
            .build()
    }

    /** Applies [VideoAspectMode] instantaneously without rebuffering or restarting the stream. */
    fun setAspectMode(mode: VideoAspectMode) {
        _aspectMode.value = mode
    }

    /**
     * Starts or updates a graceful sleep countdown timer.
     * Passing `minutes <= 0` cancels the timer. On reaching zero, playback pauses cleanly
     * without terminating the app or releasing user context.
     */
    fun setSleepTimer(minutes: Int) {
        if (released) return
        val timer = if (minutes > 0) PlaybackSleepTimer(minutes, clockMs() + minutes * 60_000L) else null
        _sleepTimer.value = timer
        scheduleSleepTimer(_sleepTimer.value)
    }

    private fun clearExpiredTimerBeforeExplicitPlay() {
        val timer = _sleepTimer.value ?: return
        if (timer.deadlineMs <= clockMs()) cancelSleepTimer()
    }

    // Handler delays use uptime, but the user's deadline includes deep sleep.
    // Re-arm on a wake/resume edge even when the Activity is still invisible.
    // Expiry must cancel pending auto-resume before it can reopen a live source.
    private fun reconcileSleepTimer(): Boolean {
        val timer = _sleepTimer.value ?: return false
        return scheduleSleepTimer(timer)
    }

    private fun scheduleSleepTimer(timer: PlaybackSleepTimer?): Boolean {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        if (timer == null) return false
        val remaining = timer.deadlineMs - clockMs()
        if (remaining <= 0L) {
            expireSleepTimer(timer)
            return true
        }
        sleepTimerJob = controllerScope.launch {
            delay(remaining)
            expireSleepTimer(timer)
        }
        return false
    }

    private fun expireSleepTimer(timer: PlaybackSleepTimer) {
        if (released || _sleepTimer.value !== timer) return
        sleepTimerJob = null
        _sleepTimer.value = null
        pause()
        onSleepTimerExpired?.invoke()
    }

    fun cancelSleepTimer() = setSleepTimer(0)

    internal fun bindSurfaceView(surfaceView: SurfaceView) {
        val switchingView = attachedSurfaceView !== surfaceView || attachedTextureView != null
        attachedTextureView?.let { tv ->
            _exoPlayer.value?.clearVideoTextureView(tv)
            attachedTextureView = null
        }
        if (attachedSurfaceView != null && attachedSurfaceView !== surfaceView) {
            _exoPlayer.value?.clearVideoSurfaceView(attachedSurfaceView)
        }
        attachedSurfaceView = surfaceView
        if (_currentStream.value != null && surfaceView.visibility != View.VISIBLE) {
            surfaceView.visibility = View.VISIBLE
        }
        // Both AndroidView.factory and the screen's lifecycle effect can present
        // the same view. A new ExoPlayer is bound separately by attachActiveVideoView.
        if (switchingView) {
            videoViewDeferred = videoDisabled
            if (!videoViewDeferred) _exoPlayer.value?.setVideoSurfaceView(surfaceView)
        }
        if (switchingView && _isPlaying.value) {
            lastVideoFrameAtMs = clockMs()
        }
        syncStallWatchdogState()
    }

    internal fun unbindSurfaceView(surfaceView: SurfaceView) {
        if (attachedSurfaceView === surfaceView) {
            attachedSurfaceView = null
            _exoPlayer.value?.clearVideoSurfaceView(surfaceView)
        } else if (attachedSurfaceView == null && attachedTextureView == null) {
            _exoPlayer.value?.clearVideoSurfaceView(surfaceView)
        }
        syncStallWatchdogState()
    }

    internal fun bindTextureView(textureView: TextureView) {
        val switchingView = attachedTextureView !== textureView || attachedSurfaceView != null
        attachedSurfaceView?.let { sv ->
            _exoPlayer.value?.clearVideoSurfaceView(sv)
            attachedSurfaceView = null
        }
        if (attachedTextureView != null && attachedTextureView !== textureView) {
            _exoPlayer.value?.clearVideoTextureView(attachedTextureView)
        }
        attachedTextureView = textureView
        if (_currentStream.value != null && textureView.visibility != View.VISIBLE) {
            textureView.visibility = View.VISIBLE
        }
        if (switchingView) {
            videoViewDeferred = videoDisabled
            if (!videoViewDeferred) _exoPlayer.value?.setVideoTextureView(textureView)
        }
        if (switchingView && _isPlaying.value) {
            lastVideoFrameAtMs = clockMs()
        }
        syncStallWatchdogState()
    }

    internal fun unbindTextureView(textureView: TextureView) {
        if (attachedTextureView === textureView) {
            attachedTextureView = null
            _exoPlayer.value?.clearVideoTextureView(textureView)
        } else if (attachedTextureView == null && attachedSurfaceView == null) {
            _exoPlayer.value?.clearVideoTextureView(textureView)
        }
        syncStallWatchdogState()
    }

    fun release() {
        if (released) return
        networkRestoreGate.reset()
        endMonitoring("release")
        setMediaResumeWindow(false)
        resetBackgroundTracks()
        _videoTrackDisabled.value = false
        released = true
        cancelActiveFlvRequests()
        candidatePreparedAtMs = -1L
        _stallRecoveryCount.value = 0
        lastKnownExoPlayWhenReady = false
        detachActiveTap(REASON_TAP_DETACHED_RELEASED, clearHlsCache = true)
        unregisterNetworkCallbackIfNeeded()
        userWantsPlay = false
        currentSuppressionReason = Player.PLAYBACK_SUPPRESSION_REASON_NONE
        setAudioFocusInterrupted(false)
        pausedOrInterruptedSinceMs = -1L
        pendingResyncAfterAudioFocusGain = false
        pendingResyncAfterNetworkRestore = false
        lastErrorWasNetworkRelated = false
        liveEdgeResyncInFlight = false
        stallRefresh = null
        stallWatchdogExhausted = false
        consecutiveStallRecoveries = 0
        currentPlaybackState = Player.STATE_IDLE
        hasEnteredReadyForAttempt = false
        readyEnteredAtMs = -1L
        hasRenderedFirstFrameForAttempt.set(false)
        _isFirstFrameRendered.value = false
        flvInPlaceRecoveryActive.set(false)
        smoothRenderStartedAtMs = -1L
        playbackGeneration.incrementAndGet()
        pendingAsyncPlayJob?.cancel()
        pendingAsyncPlayJob = null
        cancelHlsRenewal()
        resetCatchUpPlaybackSpeed(cancelPollJob = true)
        activeCandidateIsHls = false
        lastBufferingStateAtMs = -1L
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        _sleepTimer.value = null
        onSleepTimerExpired = null
        onMediaPlaybackRequest = null
        cancelStallWatchdogJobs()
        cancelStablePlaybackResetTimer()
        _stallRecoveryNotice.value = null
        controllerScope.cancel()
        _currentStream.value = null
        _roomMetadata.value = RoomMediaMetadata()
        activeCandidates = emptyList()
        activeCandidateIndex = 0
        onRenewResultCallback = null
        onStreamUnavailableCallback = null
        networkRenewAttempts = 0
        _isAwaitingNetworkRestore.value = false
        _playerError.value = null
        activeAllocator?.trim()
        activeAllocator = null
        val old = _exoPlayer.value
        _exoPlayer.value = null
        attachedSurfaceView?.let { sv ->
            sv.keepScreenOn = false
            sv.visibility = View.GONE
            old?.clearVideoSurfaceView(sv)
        }
        attachedSurfaceView = null
        attachedTextureView?.let { tv ->
            tv.keepScreenOn = false
            tv.visibility = View.GONE
            old?.clearVideoTextureView(tv)
        }
        attachedTextureView = null
        if (old != null) {
            old.removeListener(playerListener)
            old.removeAnalyticsListener(analyticsListener)
            old.clearVideoFrameMetadataListener(videoFrameMetadataListener)
            old.playWhenReady = false
            old.stop()
            old.clearMediaItems()
            old.release()
        }
        _isPlaying.value = false
        _isBuffering.value = false
        _activeVideoDecoderName.value = ""
        _videoSize.value = 0 to 0
        _videoFrameRate.value = 0f
        _activePlaybackSpeed.value = 1.0f
        resetStreamTelemetryState()
    }

    private fun ensurePlayer(): ExoPlayer {
        val existing = _exoPlayer.value
        if (existing != null) return existing
        val created = buildExoPlayer(_decodeMode.value)
        _exoPlayer.value = created
        return created
    }

    private fun attachActiveVideoView(exo: ExoPlayer) {
        videoViewDeferred = videoDisabled
        if (videoViewDeferred) {
            applyVideoTrackSelection(exo, true)
            return
        }
        val sv = attachedSurfaceView
        val tv = attachedTextureView
        when {
            sv != null -> {
                if (_currentStream.value != null && sv.visibility != View.VISIBLE) {
                    sv.visibility = View.VISIBLE
                }
                exo.setVideoSurfaceView(sv)
            }
            tv != null -> {
                if (_currentStream.value != null && tv.visibility != View.VISIBLE) {
                    tv.visibility = View.VISIBLE
                }
                exo.setVideoTextureView(tv)
            }
        }
    }

    private fun buildExoPlayer(mode: DecodeMode): ExoPlayer {
        codecSelector.mode = mode
        exoPlayerFactory?.let { factory ->
            return factory(mode).also { exo ->
                exo.addListener(playerListener)
                exo.addAnalyticsListener(analyticsListener)
                exo.setVideoFrameMetadataListener(videoFrameMetadataListener)
                attachActiveVideoView(exo)
            }
        }
        val renderersFactory = StreamRenderersFactory(appContext)
            .setMediaCodecSelector(codecSelector)
            .setEnableDecoderFallback(true)

        // Pass an explicit FLV-only MediaSource.Factory so ExoPlayer.Builder never instantiates
        // DefaultMediaSourceFactory -> DefaultExtractorsFactory (which drags MKV/AVI/OGG/WAV/AMR/FLAC/TTML/DVB/SSA).
        val minimalMediaSourceFactory: MediaSource.Factory = ProgressiveMediaSource.Factory(
            OkHttpDataSource.Factory(callFactory),
            ExtractorsFactory { arrayOf(FlvExtractor(), HevcFlvExtractor()) }
        )

        val allocator = DefaultAllocator(
            /* trimOnReset = */ true,
            /* individualAllocationSize = */ LOAD_CONTROL_ALLOCATION_SEGMENT_BYTES
        )
        activeAllocator = allocator

        val loadControl = DefaultLoadControl.Builder()
            .setAllocator(allocator)
            .setBufferDurationsMs(
                /* minBufferMs = */ LOAD_CONTROL_MIN_BUFFER_MS,
                /* maxBufferMs = */ LOAD_CONTROL_MAX_BUFFER_MS,
                /* bufferForPlaybackMs = */ LOAD_CONTROL_BUFFER_FOR_PLAYBACK_MS,
                /* bufferForPlaybackAfterRebufferMs = */ LOAD_CONTROL_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS
            )
            .setTargetBufferBytes(LOAD_CONTROL_TARGET_BUFFER_BYTES)
            .setBackBuffer(/* backBufferDurationMs = */ 0, /* retainBackBufferFromKeyframe = */ false)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

        val livePlaybackSpeedControl = DefaultLivePlaybackSpeedControl.Builder()
            .setFallbackMinPlaybackSpeed(1.0f)
            .setFallbackMaxPlaybackSpeed(LIVE_CATCH_UP_SPEED)
            .setMaxLiveOffsetErrorMsForUnitSpeed(500L)
            .setMinUpdateIntervalMs(1_000L)
            .build()

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        return ExoPlayer.Builder(appContext, renderersFactory, minimalMediaSourceFactory)
            .setLoadControl(loadControl)
            .setLivePlaybackSpeedControl(livePlaybackSpeedControl)
            .setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS)
            .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
            .also { exo ->
                exo.addListener(playerListener)
                exo.addAnalyticsListener(analyticsListener)
                exo.setVideoFrameMetadataListener(videoFrameMetadataListener)
                attachActiveVideoView(exo)
            }
    }

    private fun cancelActiveFlvRequests() {
        activeFlvFactory?.cancel()
        activeFlvFactory = null
    }

    private fun rebuildPlayerPreservingSurface(mode: DecodeMode): ExoPlayer {
        _activeVideoDecoderName.value = ""
        monitor?.detach()
        cancelActiveFlvRequests()
        val surfaceView = attachedSurfaceView
        val textureView = attachedTextureView
        activeAllocator?.trim()
        activeAllocator = null
        val old = _exoPlayer.value
        if (old != null) {
            old.removeListener(playerListener)
            old.removeAnalyticsListener(analyticsListener)
            old.clearVideoFrameMetadataListener(videoFrameMetadataListener)
            surfaceView?.let { old.clearVideoSurfaceView(it) }
            textureView?.let { old.clearVideoTextureView(it) }
        }
        val fresh = buildExoPlayer(mode)
        _exoPlayer.value = fresh
        if (old != null) {
            hlsTapHub.markPlaybackStoppingOrSwitching()
            old.release()
        }
        return fresh
    }

    private fun prepareCurrentCandidate(baseStream: PlayableStream) {
        cancelRestoredFrameCheck()
        cancelUnsupportedVideoCheck()
        if (reconcileSleepTimer()) {
            requiresPrepareAfterPause = true
            return
        }
        val candidate = activeCandidates.getOrNull(activeCandidateIndex)
        if (candidate == null) {
            // A renewal can remove all compatible variants. Do not spin on an empty
            // playlist or re-enter a codec already rejected by this device.
            if (avcFallbackActive) {
                cancelHlsRenewal()
                terminateAfterEof(UNSUPPORTED_VIDEO, isNetworkError = false)
            }
            return
        }
        requiresPrepareAfterPause = false
        val exo = ensurePlayer()
        val wasHlsWithNonUnitSpeed = activeCandidateIsHls && _activePlaybackSpeed.value != 1.0f
        resetCatchUpPlaybackSpeed(cancelPollJob = true)
        if (wasHlsWithNonUnitSpeed) {
            exo.setPlaybackParameters(PlaybackParameters.DEFAULT)
            _activePlaybackSpeed.value = 1.0f
        }
        cancelStallRefresh()
        cancelStablePlaybackResetTimer()
        liveEdgeResyncInFlight = false
        hasEnteredReadyForAttempt = false
        readyEnteredAtMs = -1L
        hasRenderedFirstFrameForAttempt.set(false)
        flvInPlaceRecoveryActive.set(false)
        smoothRenderStartedAtMs = -1L
        val now = clockMs()
        candidatePreparedAtMs = now
        lastPlaylistLoadedAtMs = -1L
        lastVideoFrameAtMs = now
        lastBufferingStateAtMs = now
        lastSlowFlvRecoveryAtMs = -1L
        resetFlvStallBurst()
        currentPlaybackState = Player.STATE_BUFFERING
        _isBuffering.value = userWantsPlay && !isAudioFocusSuppressed()
        _playerError.value = null
        resetStreamTelemetryState()
        stallWatchdogJob?.cancel()
        stallWatchdogJob = null

        val mediaSource = createMediaSourceForCandidate(baseStream, candidate)
        monitor?.preparing(exo, activeCandidateIsHls)
        lastKnownExoPlayWhenReady = userWantsPlay
        exo.playWhenReady = userWantsPlay
        exo.setMediaSource(mediaSource)
        exo.prepare()
        startBufferingStallTimer(forceRestart = true)
    }

    private fun isAudioFocusSuppressed(): Boolean {
        return currentSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE ||
            _isAudioFocusInterrupted.value
    }

    private fun setAudioFocusInterrupted(interrupted: Boolean) {
        _isAudioFocusInterrupted.value = interrupted
        syncAwaitingAudioFocusResumeState()
    }

    private fun syncAwaitingAudioFocusResumeState() {
        _isAwaitingAudioFocusResume.value = !released &&
            userWantsPlay &&
            (isAudioFocusSuppressed() || pendingResyncAfterAudioFocusGain)
    }

    private fun syncAwaitingNetworkRestoreState() {
        _isAwaitingNetworkRestore.value = !released &&
            _currentStream.value != null &&
            pendingResyncAfterNetworkRestore
    }

    private fun cancelStablePlaybackResetTimer() {
        becameReadyAtMonoMs = -1L
        stablePlaybackResetJob?.cancel()
        stablePlaybackResetJob = null
    }

    private fun checkAndResetStablePlaybackBudget() {
        val startedAt = becameReadyAtMonoMs
        if (startedAt >= 0L && (clockMs() - startedAt) >= stablePlaybackResetMs) {
            networkRenewAttempts = 0
        }
    }

    private fun syncStablePlaybackResetTimer() {
        val stablyPlaying = !released &&
            currentPlaybackState == Player.STATE_READY &&
            _isPlaying.value &&
            !isAudioFocusSuppressed()
        if (!stablyPlaying) {
            cancelStablePlaybackResetTimer()
            return
        }
        val now = clockMs()
        if (becameReadyAtMonoMs < 0L) {
            becameReadyAtMonoMs = now
        }
        if (networkRenewAttempts <= 0) {
            stablePlaybackResetJob?.cancel()
            stablePlaybackResetJob = null
            return
        }
        val elapsed = (now - becameReadyAtMonoMs).coerceAtLeast(0L)
        if (elapsed >= stablePlaybackResetMs) {
            networkRenewAttempts = 0
            stablePlaybackResetJob?.cancel()
            stablePlaybackResetJob = null
            return
        }
        if (stablePlaybackResetJob?.isActive == true) return
        val gen = playbackGeneration.get()
        val remainingMs = (stablePlaybackResetMs - elapsed).coerceAtLeast(1L)
        stablePlaybackResetJob = controllerScope.launch {
            delay(remainingMs)
            if (released || playbackGeneration.get() != gen) return@launch
            val startedAt = becameReadyAtMonoMs
            if (startedAt >= 0L &&
                currentPlaybackState == Player.STATE_READY &&
                _isPlaying.value &&
                !isAudioFocusSuppressed() &&
                (clockMs() - startedAt) >= stablePlaybackResetMs
            ) {
                networkRenewAttempts = 0
            }
            stablePlaybackResetJob = null
        }
    }

    private fun shouldRunStallWatchdog(): Boolean {
        val exo = _exoPlayer.value
        val exoPlayWhenReady = exo?.playWhenReady ?: userWantsPlay
        return !released &&
            userWantsPlay &&
            exoPlayWhenReady &&
            !isAudioFocusSuppressed() &&
            _autoRefreshOnStall.value &&
            _currentStream.value != null &&
            !stallWatchdogExhausted &&
            !stallRefreshInFlight &&
            !liveEdgeResyncInFlight
    }

    private fun hasValidRenderSurfaceForWatchdog(): Boolean {
        val sv = attachedSurfaceView
        if (sv != null) {
            return sv.holder?.surface?.isValid == true
        }
        val tv = attachedTextureView
        if (tv != null) {
            return tv.isAvailable
        }
        return exoPlayerFactory != null
    }

    private fun shouldRunFrameWatchdogLoop(): Boolean {
        return shouldRunStallWatchdog() &&
            !listening &&
            _isHostInForeground.value &&
            hasValidRenderSurfaceForWatchdog() &&
            currentPlaybackState == Player.STATE_READY &&
            !_isBuffering.value &&
            _isPlaying.value &&
            hasRenderedFirstFrameForAttempt.get() &&
            (_videoSize.value.first > 0 || _stallRecoveryNotice.value != null || consecutiveStallRecoveries > 0)
    }

    private fun cancelRestoredFrameCheck() {
        awaitingRestoredFrame = false
        restoredFrameJob?.cancel()
        restoredFrameJob = null
    }

    private fun shouldExpectRestoredFrame() =
        awaitingRestoredFrame && !hasRenderedFirstFrameForAttempt.get() &&
            _isHostInForeground.value && !listening && selectedAudioAndVideo &&
            currentPlaybackState == Player.STATE_READY && _isPlaying.value && !_isBuffering.value &&
            shouldRunStallWatchdog() && hasValidRenderSurfaceForWatchdog()

    // The ordinary freeze watchdog needs a first frame. After a successful video
    // session returns from background audio, also catch READY + audio but no picture.
    private fun syncRestoredFrameCheck() {
        if (!awaitingRestoredFrame) return
        if (hasRenderedFirstFrameForAttempt.get()) {
            cancelRestoredFrameCheck()
        } else if (!shouldExpectRestoredFrame()) {
            restoredFrameJob?.cancel()
            restoredFrameJob = null
        } else if (restoredFrameJob?.isActive != true) {
            val generation = playbackGeneration.get()
            restoredFrameJob = controllerScope.launch {
                delay(RESTORED_FRAME_TIMEOUT_MS)
                restoredFrameJob = null
                if (generation == playbackGeneration.get() && shouldExpectRestoredFrame()) {
                    awaitingRestoredFrame = false
                    triggerStallAutoRefresh("missing_restored_frame", StallType.FROZEN)
                }
            }
        }
    }

    // Media3 may enter READY and play only audio when no decoder accepts the video.
    // Check again after track selection settles. Never treat unknown formats as a failure.
    internal fun checkUnsupportedVideo(player: Player) {
        cancelUnsupportedVideoCheck()
        if (!shouldCheckUnsupportedVideo(player)) return
        val source = mediaSourceGeneration.get()
        unsupportedVideoJob = controllerScope.launch {
            delay(1_000)
            unsupportedVideoJob = null
            if (source != mediaSourceGeneration.get() || !shouldCheckUnsupportedVideo(player)) return@launch
            val stream = _currentStream.value ?: return@launch
            cancelHlsRenewal()
            if (!tryAvcFallback(stream)) {
                terminateAfterEof(UNSUPPORTED_VIDEO, isNetworkError = false)
            }
        }
    }

    private fun cancelUnsupportedVideoCheck() {
        unsupportedVideoJob?.cancel()
        unsupportedVideoJob = null
    }

    private fun shouldCheckUnsupportedVideo(player: Player): Boolean {
        if (released || !userWantsPlay || !_isHostInForeground.value || listening || isAudioFocusSuppressed() ||
            player !== _exoPlayer.value || player.playbackState != Player.STATE_READY || !player.playWhenReady ||
            _playerError.value != null || _currentStream.value == null || stallRefreshInFlight
        ) return false
        val tracks: Tracks = player.currentTracks
        if (tracks.isTypeSelected(C.TRACK_TYPE_VIDEO) || tracks.isTypeSupported(C.TRACK_TYPE_VIDEO)) return false
        return tracks.groups.any { group ->
            group.type == C.TRACK_TYPE_VIDEO && (0 until group.length).any { index ->
                group.getTrackFormat(index).sampleMimeType?.startsWith("video/") == true
            }
        }
    }

    private fun tryAvcFallback(stream: PlayableStream): Boolean {
        if (avcFallbackActive || !userWantsPlay || listening || !_isHostInForeground.value) return false
        val current = activeCandidates.getOrNull(activeCandidateIndex) ?: return false
        if (current.line.isAvc()) return false
        // Continue forward through the untried CDNs. A new signature can make
        // previously failed AVC endpoints usable again.
        val compatible = activeCandidates.drop(activeCandidateIndex + 1).filter { it.line.isAvc() }
        if (compatible.isEmpty()) return false
        avcFallbackActive = true
        activeCandidates = compatible
        activeCandidateIndex = 0
        prepareCurrentCandidate(stream)
        return true
    }

    private fun sessionCandidates(stream: PlayableStream, servingFlvUrl: String? = null): List<StreamCandidateUrl> {
        if (!avcFallbackActive) return buildOrderedCandidates(stream)
        // A fully expired FLV list keeps its first entry for one guarded refresh.
        // Exclude incompatible codecs first so HEVC cannot displace that AVC entry.
        val ordered = candidatesWithHeaders(stream)
        val advertised = ordered.filter { it.line.isAvc() }
        val unmarked = ordered.filter { it.line.videoCodec.isNullOrBlank() }
        if (unmarked.isEmpty()) return usableFlvCandidates(stream, advertised)
        val usable = usableFlvCandidates(stream, advertised + unmarked)
        val avc = usable.takeWhile { it.line.isAvc() }
        if (avc.isEmpty()) return usable
        // An in-place FLV renewal may still be serving an unmarked line. Keep
        // it at index zero so the next network error tries the first new AVC.
        if (servingFlvUrl != null) {
            val serving = unmarked.firstOrNull { it.url == servingFlvUrl }
            if (serving != null) return listOf(serving) + avc
        }
        return avc
    }

    private fun StreamLine.isAvc(): Boolean = when (videoCodec?.lowercase()?.substringBefore('.')) {
        "avc", "avc1", "avc3", "h264" -> true
        else -> false
    }

    private fun cancelStallWatchdogJobs() {
        cancelUnsupportedVideoCheck()
        cancelRestoredFrameCheck()
        lastSlowFlvRecoveryAtMs = -1L
        resetFlvStallBurst()
        bufferingStallJob?.cancel()
        bufferingStallJob = null
        activeBufferingTimeoutMs = 0L
        activeBufferingIsMidPlayback = false
        stallWatchdogJob?.cancel()
        stallWatchdogJob = null
    }

    private fun currentMidPlaybackStallTimeoutMs(): Long =
        if (flvInPlaceRecoveryActive.get()) IN_PLACE_RECOVERY_STALL_TIMEOUT_MS else STALL_AUTO_REFRESH_TIMEOUT_MS

    // A single Huya line may also have a second FLV URL or an HLS fallback. Shorten the
    // wait only when the normal candidate rotation would try a distinct FLV line.
    private fun nextCandidateIsAnotherFlvLine(): Boolean {
        val current = activeCandidates.getOrNull(activeCandidateIndex) ?: return false
        val next = activeCandidates[(activeCandidateIndex + 1) % activeCandidates.size]
        return compatibleBackup(current, next)
    }

    private fun resetFlvStallBurst() {
        visibleFlvStallAtMs = -1L
        previousFlvStallAtMs = -1L
        latestFlvStallAtMs = -1L
        lastFlvBurstLookupAtMs = -1L
    }

    private fun recentFlvList(now: Long): Boolean =
        candidateListAtMs >= 0L && now - candidateListAtMs in 0L..STALE_CANDIDATE_SKIP_THRESHOLD_MS

    private fun compatibleBackup(current: StreamCandidateUrl, next: StreamCandidateUrl): Boolean =
        next.line.id != current.line.id && next.line.videoCodec == current.line.videoCodec && !isHlsCandidate(next)

    private fun canRotateVisibleFlv(): Boolean {
        if (activeCandidateIsHls || videoDisabled || !_isHostInForeground.value ||
            !hasRenderedFirstFrameForAttempt.get() || recordingActive || flvInPlaceRecoveryActive.get() ||
            consecutiveStallRecoveries >= MAX_CONSECUTIVE_STALL_RECOVERIES ||
            synchronized(tapLock) { activeFlvTapSubscription != null }
        ) return false
        val current = activeCandidates.getOrNull(activeCandidateIndex) ?: return false
        val now = clockMs()
        if (!recentFlvList(now)) {
            // Reloading an old list must not start a new early failover window. Only a
            // long-running source with a resolver can request genuinely new addresses.
            return readyEnteredAtMs >= 0L && now - readyEnteredAtMs > STALE_CANDIDATE_SKIP_THRESHOLD_MS &&
                onRenewResultCallback != null && activeCandidates.any { compatibleBackup(current, it) }
        }
        val next = activeCandidates.getOrNull(activeCandidateIndex + 1) ?: return false
        val stream = _currentStream.value ?: return false
        return compatibleBackup(current, next) &&
            flvDeadline(stream, next.url) > (System.currentTimeMillis() + INITIAL_CONNECT_MAX_TIMEOUT_MS) / 1_000L
    }

    private fun hasVisibleFlvStallBurst(): Boolean =
        visibleFlvStallAtMs >= 0L && previousFlvStallAtMs >= 0L &&
            clockMs() - previousFlvStallAtMs in 0L..FLV_BURST_WINDOW_MS && canRotateVisibleFlv()

    private data class FlvBackup(val stream: PlayableStream, val ordered: List<StreamCandidateUrl>, val index: Int)

    // FLV data sources try the selected index and subsequent candidates. Moving a newly
    // resolved URL to the front keeps usable backups even if it arrived last.
    private fun preferFlv(ordered: List<StreamCandidateUrl>, next: StreamCandidateUrl): List<StreamCandidateUrl> =
        if (ordered.firstOrNull() === next) ordered else listOf(next) + ordered.filterNot { it === next }

    private fun freshFlvBackup(fresh: PlayableStream): FlvBackup? {
        val stream = _currentStream.value ?: return null
        if (!isSameLiveRoom(stream, fresh) || fresh.currentQuality.id != stream.currentQuality.id) return null
        val current = activeCandidates.getOrNull(activeCandidateIndex) ?: return null
        val ordered = sessionCandidates(fresh)
        val deferred = flvRouteHealth.deprioritized(fresh.platform)
        val needValidUntil = (System.currentTimeMillis() + INITIAL_CONNECT_MAX_TIMEOUT_MS) / 1_000L
        val next = ordered.firstOrNull { candidate ->
            compatibleBackup(current, candidate) && activeCandidates.none { it.url == candidate.url } &&
                candidate.url.toHttpUrlOrNull()?.host.orEmpty() !in deferred &&
                flvDeadline(fresh, candidate.url) > needValidUntil
        } ?: return null
        return FlvBackup(fresh, preferFlv(ordered, next), 0)
    }

    private suspend fun resolveForStall(renewer: suspend () -> StreamRenewResult): StreamRenewResult =
        withContext(ioDispatcher) {
            runCatchingCancellable { renewer() }.getOrElse { err ->
                StreamRenewResult.TransientError(message = err.localizedMessage, isNetworkError = true)
            }
        }

    private fun startBufferingStallTimer(forceRestart: Boolean) {
        if (!shouldRunStallWatchdog()) {
            bufferingStallJob?.cancel()
            bufferingStallJob = null
            activeBufferingTimeoutMs = 0L
            activeBufferingIsMidPlayback = false
            return
        }
        val isMidPlayback = hasEnteredReadyForAttempt || hasRenderedFirstFrameForAttempt.get()
        val initialTimeoutMs = if (isMidPlayback) {
            currentMidPlaybackStallTimeoutMs()
        } else if (activeCandidateIsHls && _currentStream.value?.platform == Platform.TWITCH) {
            // Keep the first connection fast. Repeatedly discarding an in-flight Twitch
            // playlist after six seconds can exhaust every retry during one network dip.
            INITIAL_CONNECT_STALL_TIMEOUT_MS + consecutiveStallRecoveries.coerceIn(0, 3) * 3_000L
        } else {
            INITIAL_CONNECT_STALL_TIMEOUT_MS
        }
        val initialReason = if (isMidPlayback) {
            "buffering_stall_${initialTimeoutMs}ms"
        } else {
            "initial_connect_stall_${initialTimeoutMs}ms"
        }
        if (!forceRestart &&
            bufferingStallJob?.isActive == true &&
            activeBufferingIsMidPlayback == isMidPlayback &&
            activeBufferingTimeoutMs >= initialTimeoutMs
        ) {
            return
        }
        bufferingStallJob?.cancel()
        activeBufferingTimeoutMs = initialTimeoutMs
        activeBufferingIsMidPlayback = isMidPlayback
        val startedAtMs = clockMs()
        val bytesAtStart = networkBytesReceived.get()
        val gen = playbackGeneration.get()
        bufferingStallJob = controllerScope.launch {
            var targetTimeoutMs = initialTimeoutMs
            val maxTimeoutMs = maxOf(initialTimeoutMs, INITIAL_CONNECT_MAX_TIMEOUT_MS)
            var finalReason = initialReason
            var activeNetGraceApplied = false
            var lastSampledBytes = bytesAtStart
            var bytesSinceLastProgress = 0L
            var lastMeaningfulProgressAtMs = -1L
            var playlistGraceApplied = false
            val network = flvRouteHealth.network
            var checkedRenewal: StreamRenewResult? = null
            var waitedMs = 0L
            while (waitedMs < targetTimeoutMs) {
                // Two recovered 1–2 s stalls in quick succession otherwise buy the
                // same full transfer grace forever. Recheck all guards at the early
                // deadline: a recording or an in-place splice may have just started.
                val checkBurst = isMidPlayback && waitedMs == 0L && hasVisibleFlvStallBurst() &&
                    (lastFlvBurstLookupAtMs < 0L || startedAtMs - lastFlvBurstLookupAtMs >= FLV_BURST_WINDOW_MS)
                val expectedDelay = if (checkBurst) {
                    FLV_BURST_CHECK_MS
                } else if (isMidPlayback) {
                    targetTimeoutMs - waitedMs
                } else {
                    (targetTimeoutMs - waitedMs).coerceAtMost(INITIAL_CONNECT_POLL_INTERVAL_MS)
                }
                val beforeDelayMs = clockMs()
                delay(expectedDelay)
                if (released || playbackGeneration.get() != gen) return@launch
                if (!shouldRunStallWatchdog()) return@launch
                val actualElapsed = (clockMs() - beforeDelayMs).coerceAtLeast(0L)
                if (actualElapsed >= expectedDelay + LIVE_PAUSE_RESYNC_THRESHOLD_MS) {
                    resyncLiveEdgePreservingSelection(REASON_OS_CGROUP_UNFREEZE)
                    return@launch
                }
                val stillBuffering = _isBuffering.value || currentPlaybackState == Player.STATE_BUFFERING
                if (!stillBuffering) return@launch
                if (checkBurst && clockMs() - startedAtMs >= FLV_BURST_CHECK_MS && hasVisibleFlvStallBurst()) {
                    val renewer = onRenewResultCallback
                    val backup = if (recentFlvList(clockMs())) {
                        FlvBackup(_currentStream.value ?: return@launch, activeCandidates, activeCandidateIndex + 1)
                    } else if (renewer != null && network === flvRouteHealth.network) {
                        // This is just a lookup. READY, stop, pause or a different source cancels
                        // this timer and its child request. Do not open a second playback stream.
                        lastFlvBurstLookupAtMs = clockMs()
                        val result = resolveForStall(renewer)
                        if (!isActive || playbackGeneration.get() != gen || !shouldRunStallWatchdog() ||
                            currentPlaybackState != Player.STATE_BUFFERING
                        ) return@launch
                        if (network === flvRouteHealth.network &&
                            (result !is StreamRenewResult.Success || isSameLiveRoom(_currentStream.value, result.stream))
                        ) checkedRenewal = result
                        if (checkedRenewal != null && result is StreamRenewResult.Success && hasVisibleFlvStallBurst()) {
                            freshFlvBackup(result.stream)
                        } else null
                    } else null
                    if (backup != null) {
                        triggerStallAutoRefresh(
                            "repeated_flv_buffering_${FLV_BURST_CHECK_MS}ms", StallType.REBUFFER, backup
                        )
                        return@launch
                    }
                }
                val nowMs = clockMs()
                val elapsedSinceStart = (nowMs - startedAtMs).coerceAtLeast(0L)
                if (checkBurst) {
                    // A delayed main-thread callback may already have crossed the
                    // normal deadline. Still apply the transfer and splice guards below.
                    if (elapsedSinceStart < targetTimeoutMs) {
                        waitedMs = elapsedSinceStart.coerceAtLeast(FLV_BURST_CHECK_MS)
                        continue
                    }
                }
                if (!isMidPlayback) {
                    val currentBytes = networkBytesReceived.get()
                    val deltaBytes = (currentBytes - lastSampledBytes).coerceAtLeast(0L)
                    lastSampledBytes = currentBytes
                    bytesSinceLastProgress += deltaBytes
                    if (bytesSinceLastProgress >= INITIAL_CONNECT_MIN_PROGRESS_BYTES) {
                        lastMeaningfulProgressAtMs = nowMs
                        bytesSinceLastProgress = 0L
                    }
                    waitedMs = if (actualElapsed > 0L) {
                        elapsedSinceStart
                    } else {
                        maxOf(elapsedSinceStart, waitedMs + expectedDelay)
                    }
                    if (waitedMs >= targetTimeoutMs && targetTimeoutMs < maxTimeoutMs) {
                        val hasRecentBytes = lastMeaningfulProgressAtMs >= startedAtMs &&
                            (nowMs - lastMeaningfulProgressAtMs) in 0L..INITIAL_CONNECT_PROGRESS_RECENCY_MS
                        val playlistJustLoaded = activeCandidateIsHls &&
                            !playlistGraceApplied &&
                            lastPlaylistLoadedAtMs >= startedAtMs &&
                            (nowMs - lastPlaylistLoadedAtMs) in 0L..INITIAL_CONNECT_HLS_PLAYLIST_GRACE_MS
                        if (hasRecentBytes || playlistJustLoaded) {
                            if (!hasRecentBytes && playlistJustLoaded) {
                                playlistGraceApplied = true
                            }
                            val extendedTimeoutMs = (elapsedSinceStart + INITIAL_CONNECT_PROGRESS_GRACE_MS)
                                .coerceAtLeast(targetTimeoutMs)
                                .coerceAtMost(maxTimeoutMs)
                            if (extendedTimeoutMs > targetTimeoutMs) {
                                targetTimeoutMs = extendedTimeoutMs
                                finalReason = "initial_connect_stall_${targetTimeoutMs}ms"
                                activeBufferingTimeoutMs = targetTimeoutMs
                            }
                        }
                    }
                } else {
                    waitedMs = if (elapsedSinceStart in (targetTimeoutMs - 50L) until targetTimeoutMs) {
                        elapsedSinceStart
                    } else {
                        elapsedSinceStart.coerceAtLeast(targetTimeoutMs)
                    }
                    val inPlaceTimeoutMs = currentMidPlaybackStallTimeoutMs()
                    if (inPlaceTimeoutMs > targetTimeoutMs) {
                        targetTimeoutMs = inPlaceTimeoutMs
                        finalReason = "buffering_stall_${targetTimeoutMs}ms"
                    }
                    val bytesDelta = (networkBytesReceived.get() - bytesAtStart).coerceAtLeast(0L)
                    // Small HLS playlists rarely reach the active-media byte threshold.
                    // If a playlist just arrived, let the next segment start once.
                    // Bound the deadline relative to the original stall, even on repeated reloads.
                    if (activeCandidateIsHls && lastPlaylistLoadedAtMs >= startedAtMs &&
                        nowMs - lastPlaylistLoadedAtMs in 0L..HLS_PLAYLIST_GRACE_MS &&
                        targetTimeoutMs == STALL_AUTO_REFRESH_TIMEOUT_MS
                    ) {
                        targetTimeoutMs += HLS_PLAYLIST_GRACE_MS
                        finalReason = "buffering_stall_${targetTimeoutMs}ms"
                    }
                    // A trickle of bytes can otherwise buy another 2.5 s on every short play/stall
                    // cycle. Keep the normal grace when there is no fallback or a recording is attached.
                    val repeatedFlvStall = !activeCandidateIsHls && !recordingActive && !videoDisabled &&
                        _isHostInForeground.value && lastSlowFlvRecoveryAtMs >= 0L &&
                        startedAtMs - lastSlowFlvRecoveryAtMs in 0L until FLV_REBUFFER_RECURRENCE_MS &&
                        nextCandidateIsAnotherFlvLine() && consecutiveStallRecoveries < MAX_CONSECUTIVE_STALL_RECOVERIES &&
                        synchronized(tapLock) { activeFlvTapSubscription == null }
                    if (!activeNetGraceApplied && !repeatedFlvStall && bytesDelta >= ACTIVE_REBUFFER_MIN_BYTES_THRESHOLD) {
                        activeNetGraceApplied = true
                        val extendedTimeoutMs = ACTIVE_REBUFFER_TIMEOUT_MS
                        if (extendedTimeoutMs > targetTimeoutMs) {
                            targetTimeoutMs = extendedTimeoutMs
                            finalReason = "buffering_stall_${extendedTimeoutMs}ms"
                        }
                    }
                    activeBufferingTimeoutMs = targetTimeoutMs
                }
            }
            val stillBuffering = _isBuffering.value || currentPlaybackState == Player.STATE_BUFFERING
            if (stillBuffering && clockMs() - startedAtMs >= targetTimeoutMs) {
                triggerStallAutoRefresh(
                    finalReason, if (isMidPlayback) StallType.REBUFFER else StallType.STARTUP,
                    checkedRenewal = checkedRenewal.takeIf { network === flvRouteHealth.network }
                )
            }
        }
    }

    private fun isPlayingWithoutExpectedFrames(): Boolean =
        (listening || !_isHostInForeground.value) &&
            currentPlaybackState == Player.STATE_READY && _isPlaying.value &&
            !_isBuffering.value && shouldRunStallWatchdog()

    private fun syncStallWatchdogState() {
        syncRestoredFrameCheck()
        // Ordinary video can keep playing in the background without a surface. Use
        // the same uninterrupted READY + playing window as explicit listen mode.
        if (isPlayingWithoutExpectedFrames()) {
            _stallRecoveryNotice.value = null
            if (consecutiveStallRecoveries > 0 && stallWatchdogJob?.isActive != true) {
                val gen = playbackGeneration.get()
                stallWatchdogJob = controllerScope.launch {
                    delay(SMOOTH_PLAYBACK_RESET_MS)
                    if (gen == playbackGeneration.get() && isPlayingWithoutExpectedFrames()) {
                        consecutiveStallRecoveries = 0
                    }
                }
            }
            return
        }
        if (!shouldRunFrameWatchdogLoop()) {
            stallWatchdogJob?.cancel()
            stallWatchdogJob = null
            return
        }
        if (stallWatchdogJob?.isActive == true) return

        val gen = playbackGeneration.get()
        stallWatchdogJob = controllerScope.launch {
            var lastObservedRenderedFrames = renderedVideoFrames.get()
            var lastObservedFrameAtMs = lastVideoFrameAtMs
            var bytesAtStallWindowStart = networkBytesReceived.get()
            while (isActive && playbackGeneration.get() == gen && shouldRunFrameWatchdogLoop()) {
                if (appliedCatchUpSpeed != 1.0f && flvInPlaceRecoveryActive.get()) {
                    resetCatchUpPlaybackSpeed(cancelPollJob = false)
                }
                val currentRenderedFrames = renderedVideoFrames.get()
                val currentLastFrameAtMs = lastVideoFrameAtMs
                if (currentRenderedFrames != lastObservedRenderedFrames ||
                    currentLastFrameAtMs != lastObservedFrameAtMs
                ) {
                    lastObservedRenderedFrames = currentRenderedFrames
                    lastObservedFrameAtMs = currentLastFrameAtMs
                    bytesAtStallWindowStart = networkBytesReceived.get()
                }
                val now = clockMs()
                val sinceLastFrameMs = (now - lastVideoFrameAtMs).coerceAtLeast(0L)
                val smoothStart = smoothRenderStartedAtMs

                if (_stallRecoveryNotice.value != null &&
                    smoothStart >= 0L &&
                    sinceLastFrameMs < STALL_AUTO_REFRESH_TIMEOUT_MS &&
                    now - smoothStart >= STALL_NOTICE_CLEAR_DELAY_MS
                ) {
                    _stallRecoveryNotice.value = null
                }

                if (consecutiveStallRecoveries > 0 &&
                    smoothStart >= 0L &&
                    sinceLastFrameMs < STALL_AUTO_REFRESH_TIMEOUT_MS &&
                    now - smoothStart >= SMOOTH_PLAYBACK_RESET_MS
                ) {
                    consecutiveStallRecoveries = 0
                }

                val bytesDelta = (networkBytesReceived.get() - bytesAtStallWindowStart).coerceAtLeast(0L)
                val networkAwareTimeoutMs = if (bytesDelta >= ACTIVE_REBUFFER_MIN_BYTES_THRESHOLD) {
                    ACTIVE_NET_FROZEN_FRAME_TIMEOUT_MS
                } else {
                    STALL_AUTO_REFRESH_TIMEOUT_MS
                }
                val effectiveStallTimeoutMs = maxOf(currentMidPlaybackStallTimeoutMs(), networkAwareTimeoutMs)
                if (_videoSize.value.first > 0 && sinceLastFrameMs >= effectiveStallTimeoutMs) {
                    triggerStallAutoRefresh("frozen_frame_${effectiveStallTimeoutMs}ms", StallType.FROZEN)
                    break
                }

                if (!shouldRunFrameWatchdogLoop()) break

                val remainingToStallMs = effectiveStallTimeoutMs - sinceLastFrameMs
                val expectedDelay = if (_videoSize.value.first > 0 &&
                    remainingToStallMs in 1L until STALL_WATCHDOG_POLL_INTERVAL_MS
                ) {
                    remainingToStallMs
                } else {
                    STALL_WATCHDOG_POLL_INTERVAL_MS
                }
                val beforeDelayMs = clockMs()
                delay(expectedDelay)
                if (released || playbackGeneration.get() != gen) break
                if (!shouldRunStallWatchdog()) break
                val actualElapsed = (clockMs() - beforeDelayMs).coerceAtLeast(0L)
                if (actualElapsed >= expectedDelay + LIVE_PAUSE_RESYNC_THRESHOLD_MS) {
                    resyncLiveEdgePreservingSelection(REASON_OS_CGROUP_UNFREEZE)
                    break
                }
            }
        }
    }

    private fun shouldRunFlvCatchUpLoop(): Boolean {
        return !released &&
            !activeCandidateIsHls &&
            userWantsPlay &&
            _currentStream.value != null &&
            _exoPlayer.value != null &&
            currentPlaybackState == Player.STATE_READY &&
            _isPlaying.value &&
            !_isBuffering.value &&
            !isAudioFocusSuppressed() &&
            !liveEdgeResyncInFlight &&
            !stallRefreshInFlight
    }

    private fun resetCatchUpPlaybackSpeed(cancelPollJob: Boolean = false) {
        if (cancelPollJob) {
            flvCatchUpJob?.cancel()
            flvCatchUpJob = null
        }
        consecutiveHighBufferSamples = 0
        val neededReset = appliedCatchUpSpeed != 1.0f || (!activeCandidateIsHls && _activePlaybackSpeed.value != 1.0f)
        appliedCatchUpSpeed = 1.0f
        if (!activeCandidateIsHls || _exoPlayer.value == null || cancelPollJob) {
            _activePlaybackSpeed.value = 1.0f
        }
        if (neededReset && !activeCandidateIsHls) {
            _exoPlayer.value?.setPlaybackParameters(PlaybackParameters.DEFAULT)
        }
    }

    internal fun syncLiveCatchUpState() {
        if (!shouldRunFlvCatchUpLoop()) {
            resetCatchUpPlaybackSpeed(cancelPollJob = true)
            return
        }
        if (flvInPlaceRecoveryActive.get()) {
            resetCatchUpPlaybackSpeed(cancelPollJob = false)
        }
        if (flvCatchUpJob?.isActive == true) return

        val gen = playbackGeneration.get()
        flvCatchUpJob = controllerScope.launch {
            while (isActive && playbackGeneration.get() == gen && shouldRunFlvCatchUpLoop()) {
                delay(FLV_CATCH_UP_POLL_INTERVAL_MS)
                if (released || playbackGeneration.get() != gen || !shouldRunFlvCatchUpLoop()) {
                    resetCatchUpPlaybackSpeed(cancelPollJob = false)
                    break
                }
                if (flvInPlaceRecoveryActive.get()) {
                    resetCatchUpPlaybackSpeed(cancelPollJob = false)
                    continue
                }
                val exo = _exoPlayer.value ?: break
                val bufferedDurationMs = exo.totalBufferedDuration.coerceAtLeast(0L)
                evaluateFlvCatchUpSample(exo, bufferedDurationMs, clockMs())
            }
        }
    }

    private fun evaluateFlvCatchUpSample(
        exo: ExoPlayer,
        bufferedDurationMs: Long,
        nowMs: Long
    ) {
        if (bufferedDurationMs < FLV_CATCH_UP_EMERGENCY_RESET_BUFFER_MS) {
            resetCatchUpPlaybackSpeed(cancelPollJob = false)
            return
        }
        if (appliedCatchUpSpeed > 1.0f) {
            if (bufferedDurationMs <= FLV_CATCH_UP_SETTLE_BUFFER_MS) {
                resetCatchUpPlaybackSpeed(cancelPollJob = false)
            }
            return
        }
        if (bufferedDurationMs >= FLV_CATCH_UP_ENTER_BUFFER_MS) {
            consecutiveHighBufferSamples += 1
            val sinceLastBufferingMs = if (lastBufferingStateAtMs >= 0L) {
                (nowMs - lastBufferingStateAtMs).coerceAtLeast(0L)
            } else {
                Long.MAX_VALUE
            }
            if (consecutiveHighBufferSamples >= FLV_CATCH_UP_REQUIRED_CONSECUTIVE_SAMPLES &&
                sinceLastBufferingMs >= FLV_CATCH_UP_POST_REBUFFER_HOLD_MS
            ) {
                appliedCatchUpSpeed = LIVE_CATCH_UP_SPEED
                _activePlaybackSpeed.value = LIVE_CATCH_UP_SPEED
                exo.setPlaybackParameters(CATCH_UP_PLAYBACK_PARAMETERS)
            }
        } else {
            consecutiveHighBufferSamples = 0
        }
    }

    private fun shouldRunStreamTelemetryLoop(): Boolean {
        return !released &&
            userWantsPlay &&
            _currentStream.value != null &&
            !isAudioFocusSuppressed() &&
            !liveEdgeResyncInFlight &&
            !stallRefreshInFlight &&
            currentPlaybackState == Player.STATE_READY &&
            _isPlaying.value &&
            !_isBuffering.value
    }

    private var telemetryGeneration = 0L

    internal fun streamTotals(now: Long) = StreamTotals(
        atMs = now,
        generation = telemetryGeneration,
        networkBytes = networkBytesReceived.get(),
        mediaBytes = if (activeCandidateIsHls) hlsLoadedMediaBytes.get() else flvTelemetryCounters.demuxedMediaBytes.get(),
        mediaDurationMs = if (activeCandidateIsHls) hlsLoadedMediaDurationMs.get() else flvTelemetryCounters.demuxedMediaDurationMs.get(),
        videoFrames = renderedVideoFrames.get()
    )

    // Cold flow: sample Media3 on the application thread and read the offline table
    // on IO only when the actual peer changes. Never poll in PiP, background or lock mode.
    internal fun playbackDetails(): Flow<PlaybackDetails?> = flow {
        val window = SpeedWindow()
        var lastPeer: java.net.InetAddress? = null
        var region: IpRegion? = null
        while (!released) {
            val routes = playbackRoutes
            val exo = _exoPlayer.value
            if (routes != null && routes.generation == mediaSourceGeneration.get() &&
                exo != null && _currentStream.value != null
            ) {
                val active = routes.active
                val transport = active.media ?: active.playback
                val peer = transport.address?.takeUnless { transport.viaProxy }
                if (peer != lastPeer) {
                    lastPeer = peer
                    // The offline IP index is packaged only with the phone diagnostics UI.
                    region = if (BuildConfig.IS_TV || peer == null) null else withContext(ioDispatcher) {
                        OfflineRegions.lookup(peer) {
                            appContext.assets.open("regions.psip", android.content.res.AssetManager.ACCESS_RANDOM)
                        }
                    }
                }
                if (released) break
                if (routes !== playbackRoutes || exo !== _exoPlayer.value || active !== routes.active) continue
                val bytes = networkBytesReceived.get()
                emit(
                    readPlayerDetails(
                        exo, routes, active, region?.place.orEmpty(), region?.network.orEmpty(),
                        window.record(routes.generation, clockMs(), bytes), _streamTelemetry.value, bytes,
                        listening, _stallRecoveryCount.value
                    )
                )
            } else {
                emit(null)
            }
            delay(1_000L)
        }
    }.flowOn(mainDispatcher)

    private fun resetStreamTelemetryState() {
        telemetryGeneration++
        streamTelemetryJob?.cancel()
        streamTelemetryJob = null
        networkBytesReceived.set(0L)
        flvTelemetryCounters.reset()
        hlsLoadedMediaBytes.set(0L)
        hlsLoadedMediaDurationMs.set(0L)
        lastHlsSegmentBitrateBps.set(0L)
        renderedVideoFrames.set(0L)
        renderedMediaDurationUs.set(0L)
        lastRenderedPtsUs.set(C.TIME_UNSET)
        lastRenderedFrameWallMs.set(-1L)
        lastFlvAvgBytesPerFrame = 0.0
        if (_streamTelemetry.value != PlayerStreamTelemetry()) {
            _streamTelemetry.value = PlayerStreamTelemetry()
        }
    }

    private fun syncStreamTelemetryState() {
        if (!shouldRunStreamTelemetryLoop()) {
            streamTelemetryJob?.cancel()
            streamTelemetryJob = null
            return
        }
        if (streamTelemetryJob?.isActive == true) return

        val gen = playbackGeneration.get()
        streamTelemetryJob = controllerScope.launch {
            var windowStartMs = clockMs()
            var prevNetBytes = networkBytesReceived.get()
            var prevDemuxMediaBytes = flvTelemetryCounters.demuxedMediaBytes.get()
            var prevDemuxFrames = flvTelemetryCounters.demuxedVideoFrames.get()
            var prevDemuxMediaMs = flvTelemetryCounters.demuxedMediaDurationMs.get()
            var prevHlsMediaBytes = hlsLoadedMediaBytes.get()
            var prevHlsMediaDurMs = hlsLoadedMediaDurationMs.get()
            var prevRenderedFrames = renderedVideoFrames.get()
            var prevRenderedMediaUs = renderedMediaDurationUs.get()
            var isInitialWarmup = !_streamTelemetry.value.hasSample

            while (isActive && playbackGeneration.get() == gen && shouldRunStreamTelemetryLoop()) {
                val intervalMs = if (isInitialWarmup) {
                    STREAM_TELEMETRY_INITIAL_WARMUP_MS
                } else {
                    STREAM_TELEMETRY_INTERVAL_MS
                }
                delay(intervalMs)
                if (released || playbackGeneration.get() != gen || !shouldRunStreamTelemetryLoop()) {
                    break
                }
                isInitialWarmup = false

                val nowMs = clockMs()
                val deltaWallMs = (nowMs - windowStartMs).coerceAtLeast(1L)
                // Long suspension can leave the player READY without an edge.
                if (deltaWallMs > intervalMs + 1_000L && reconcileSleepTimer()) break
                windowStartMs = nowMs

                val curNetBytes = networkBytesReceived.get()
                val deltaNetBytes = (curNetBytes - prevNetBytes).coerceAtLeast(0L)
                prevNetBytes = curNetBytes

                val curDemuxMediaBytes = flvTelemetryCounters.demuxedMediaBytes.get()
                val deltaDemuxMediaBytes = (curDemuxMediaBytes - prevDemuxMediaBytes).coerceAtLeast(0L)
                prevDemuxMediaBytes = curDemuxMediaBytes

                val curDemuxFrames = flvTelemetryCounters.demuxedVideoFrames.get()
                val deltaDemuxFrames = (curDemuxFrames - prevDemuxFrames).coerceAtLeast(0L)
                prevDemuxFrames = curDemuxFrames

                val curDemuxMediaMs = flvTelemetryCounters.demuxedMediaDurationMs.get()
                val deltaDemuxMediaMs = (curDemuxMediaMs - prevDemuxMediaMs).coerceAtLeast(0L)
                prevDemuxMediaMs = curDemuxMediaMs

                val curHlsMediaBytes = hlsLoadedMediaBytes.get()
                val deltaHlsMediaBytes = (curHlsMediaBytes - prevHlsMediaBytes).coerceAtLeast(0L)
                prevHlsMediaBytes = curHlsMediaBytes

                val curHlsMediaDurMs = hlsLoadedMediaDurationMs.get()
                val deltaHlsMediaDurMs = (curHlsMediaDurMs - prevHlsMediaDurMs).coerceAtLeast(0L)
                prevHlsMediaDurMs = curHlsMediaDurMs

                val curRenderedFrames = renderedVideoFrames.get()
                val deltaRenderedFrames = (curRenderedFrames - prevRenderedFrames).coerceAtLeast(0L)
                prevRenderedFrames = curRenderedFrames

                val curRenderedMediaUs = renderedMediaDurationUs.get()
                val deltaRenderedMediaUs = (curRenderedMediaUs - prevRenderedMediaUs).coerceAtLeast(0L)
                prevRenderedMediaUs = curRenderedMediaUs

                val networkBytesPerSec = ((deltaNetBytes * 1_000L) / deltaWallMs).coerceAtLeast(0L)
                val streamHasVideo = _videoSize.value.first > 0 || deltaDemuxFrames > 0L

                val mediaBitrateBps: Long
                // PTS excludes time spent waiting for frames. Keep it for media bitrate,
                // but use elapsed time for the number of frames actually shown per second.
                val renderedFps = deltaRenderedFrames * 1_000f / deltaWallMs
                if (_isHostInForeground.value && !listening && streamHasVideo && deltaRenderedFrames == 0L) {
                    mediaBitrateBps = 0L
                } else {
                    val rawRenderedMediaMs = deltaRenderedMediaUs / 1_000L
                    val renderedMediaMs = if (deltaRenderedFrames > 0L && rawRenderedMediaMs < 200L) {
                        deltaWallMs
                    } else {
                        rawRenderedMediaMs
                    }
                    mediaBitrateBps = if (!activeCandidateIsHls) {
                        if (deltaDemuxFrames > 0L && deltaDemuxMediaBytes > 0L) {
                            lastFlvAvgBytesPerFrame = deltaDemuxMediaBytes.toDouble() / deltaDemuxFrames.toDouble()
                        }
                        when {
                            deltaDemuxFrames > 0L && deltaRenderedFrames > 0L && renderedMediaMs >= 250L -> {
                                val avgBytesPerFrame = deltaDemuxMediaBytes.toDouble() / deltaDemuxFrames.toDouble()
                                val actualFps = (deltaRenderedFrames.toDouble() * 1_000.0) / renderedMediaMs.toDouble()
                                (avgBytesPerFrame * actualFps * 8.0).toLong().coerceAtLeast(0L)
                            }

                            deltaDemuxMediaMs >= 250L -> {
                                ((deltaDemuxMediaBytes * 8_000L) / deltaDemuxMediaMs).coerceAtLeast(0L)
                            }

                            deltaNetBytes > 0L -> {
                                ((deltaNetBytes * 8_000L) / deltaWallMs).coerceAtLeast(0L)
                            }

                            deltaRenderedFrames > 0L && renderedMediaMs >= 250L && lastFlvAvgBytesPerFrame > 0.0 -> {
                                val actualFps = (deltaRenderedFrames.toDouble() * 1_000.0) / renderedMediaMs.toDouble()
                                (lastFlvAvgBytesPerFrame * actualFps * 8.0).toLong().coerceAtLeast(0L)
                            }

                            else -> 0L
                        }
                    } else {
                        when {
                            deltaHlsMediaDurMs >= 250L -> {
                                (deltaHlsMediaBytes * 8_000L) / deltaHlsMediaDurMs
                            }

                            // A playlist-only refresh is network traffic, never the stream's bitrate.
                            deltaRenderedFrames > 0L && lastHlsSegmentBitrateBps.get() > 0L -> {
                                lastHlsSegmentBitrateBps.get().coerceAtLeast(0L)
                            }

                            else -> 0L
                        }
                    }
                }

                _streamTelemetry.value = PlayerStreamTelemetry(
                    mediaBitrateBps = mediaBitrateBps,
                    networkBytesPerSec = networkBytesPerSec,
                    renderedFps = renderedFps,
                    hasSample = true
                )
            }
        }
    }

    internal fun recordSimulatedNetworkBytesForTest(bytes: Long) {
        if (!released && bytes > 0L) {
            networkBytesReceived.addAndGet(bytes)
        }
    }

    internal fun recordSimulatedPlaylistLoadedForTest() {
        if (!released && activeCandidateIsHls) {
            lastPlaylistLoadedAtMs = clockMs()
        }
    }

    internal fun recordSimulatedFlvDemuxForTest(
        mediaBytes: Long,
        videoFrames: Long,
        mediaDurationMs: Long = 0L
    ) {
        if (released) return
        if (mediaBytes > 0L) flvTelemetryCounters.demuxedMediaBytes.addAndGet(mediaBytes)
        if (videoFrames > 0L) flvTelemetryCounters.demuxedVideoFrames.addAndGet(videoFrames)
        if (mediaDurationMs > 0L) flvTelemetryCounters.demuxedMediaDurationMs.addAndGet(mediaDurationMs)
    }

    /**
     * A regular HLS playlist may declare a six-second reload interval even when each
     * segment lasts only two seconds. Reopening at the same live edge after starvation
     * can exhaust the buffer before the next playlist. Respect the server's cadence.
     */
    private fun adjustHlsOffsetAfterRebuffer() {
        val playlist = (_exoPlayer.value?.currentManifest as? HlsManifest)?.mediaPlaylist ?: return
        if (playlist.hasEndTag || playlist.serverControl.canBlockReload ||
            playlist.partTargetDurationUs != C.TIME_UNSET
        ) return
        val refreshMs = playlist.targetDurationUs / 1_000L
        val ageAtLoadMs = if (playlist.hasProgramDateTime && lastPlaylistLoadedAtMs >= 0L) {
            val sinceLoadMs = (clockMs() - lastPlaylistLoadedAtMs).coerceAtLeast(0L)
            System.currentTimeMillis() - sinceLoadMs - playlist.endTimeUs / 1_000L
        } else 0L
        val target = hlsRecoveryOffsetMs(maxOf(hlsTargetOffsetMs, kickStartupOffsetMs), refreshMs, ageAtLoadMs)
        if (target <= hlsTargetOffsetMs) return
        AppLog.i("Player", "HLS rebuffer: reloadMs=$refreshMs targetMs=$hlsTargetOffsetMs->$target")
        hlsTargetOffsetMs = target
    }

    private fun cancelStallRefresh() {
        val refresh = stallRefresh ?: return
        stallRefresh = null
        if (pendingAsyncPlayJob === refresh.job) pendingAsyncPlayJob = null
        refresh.job.cancel()
    }

    /**
     * At very low throughput the old segment may soon leave Twitch's sliding window. Only
     * jump while actually stalled, using positions in the same window (no wall-clock math).
     * A confirmed error 1002 needs prepare() as well, even if a preventive seek just failed.
     * Limit both paths so a stuck source can still fall through to CDN or URL renewal.
     */
    private fun recoverHlsWindow(afterError: Boolean): Boolean {
        if (!activeCandidateIsHls || liveEdgeResyncInFlight || pendingAsyncPlayJob?.isActive == true) return false
        val exo = player ?: return false
        val now = clockMs()
        val last = if (afterError) lastHlsEdgeRetryMs else lastHlsEdgeSeekMs
        if (last >= 0L && now - last < HLS_EDGE_RETRY_INTERVAL_MS) return false
        if (!exo.playWhenReady || exo.isPlayingAd || !exo.isCommandAvailable(Player.COMMAND_SEEK_TO_DEFAULT_POSITION)) {
            return false
        }
        if (!afterError) {
            if (_currentStream.value?.platform != Platform.TWITCH || exo.isPlaying ||
                exo.playbackState != Player.STATE_BUFFERING || !exo.isCurrentMediaItemLive ||
                synchronized(tapLock) { activeHlsTapSubscription != null }
            ) return false
            val timeline = exo.currentTimeline
            val index = exo.currentMediaItemIndex
            if (index !in 0 until timeline.windowCount) return false
            val window = timeline.getWindow(index, Timeline.Window())
            if (!window.isDynamic || !window.isSeekable ||
                !nearExpiredHlsSegment(exo.currentPosition, window.defaultPositionMs)
            ) return false
        } else if (!exo.isCommandAvailable(Player.COMMAND_PREPARE)) return false

        lastHlsEdgeSeekMs = now
        if (afterError) lastHlsEdgeRetryMs = now
        try {
            exo.seekToDefaultPosition()
            if (afterError) {
                monitor?.preparing(exo, hls = true)
                exo.prepare()
            }
        } catch (_: IllegalStateException) {
            return false
        }
        monitor?.hlsWindowRecovery(afterError)
        _stallRecoveryNotice.value = null
        _playerError.value = null
        lastVideoFrameAtMs = now
        if (exo.playbackState == Player.STATE_BUFFERING) {
            _isBuffering.value = true
            startBufferingStallTimer(forceRestart = true)
        }
        return true
    }

    /** An initial load or rebuffer may finish during renewal. A frozen video can report
     * isPlaying throughout, so its refresh must still run. */
    private fun cancelRecoveredBufferingRefresh(): Boolean {
        val refresh = stallRefresh?.takeUnless { it.type == StallType.FROZEN } ?: return false
        val job = refresh.job
        val exo = player ?: return false
        if (pendingAsyncPlayJob !== job || !userWantsPlay ||
            isAudioFocusSuppressed() || exo.playbackState != Player.STATE_READY || !exo.isPlaying
        ) return false
        // The timer is cleared when we dispatch a renewal. If the old FLV wins
        // that race, its slow recovery still counts for the recurrence window.
        if (refresh.usedFlvTransferGrace && !flvInPlaceRecoveryActive.get()) {
            lastSlowFlvRecoveryAtMs = clockMs()
        }
        cancelStallRefresh()
        _isBuffering.value = false
        _stallRecoveryNotice.value = null
        consecutiveStallRecoveries = (consecutiveStallRecoveries - 1).coerceAtLeast(0)
        monitor?.originalStreamRecovered()
        AppLog.i("StallWatchdog", "Original stream resumed during renewal, keeping current source")
        syncStallWatchdogState()
        syncLiveCatchUpState()
        syncStreamTelemetryState()
        return true
    }

    private fun triggerStallAutoRefresh(
        reason: String, type: StallType,
        flvBackup: FlvBackup? = null, checkedRenewal: StreamRenewResult? = null
    ) {
        if (!shouldRunStallWatchdog()) return
        val stream = _currentStream.value ?: return

        resetCatchUpPlaybackSpeed(cancelPollJob = true)

        if (consecutiveStallRecoveries >= MAX_CONSECUTIVE_STALL_RECOVERIES) {
            stallWatchdogExhausted = true
            pendingResyncAfterNetworkRestore = true
            lastErrorWasNetworkRelated = true
            cancelStallWatchdogJobs()
            _stallRecoveryNotice.value = null
            _isBuffering.value = false
            _isPlaying.value = false
            _isFirstFrameRendered.value = false
            currentPlaybackState = Player.STATE_IDLE
            resetStreamTelemetryState()
            lastKnownExoPlayWhenReady = false
            _exoPlayer.value?.let { exo ->
                hlsTapHub.markPlaybackStoppingOrSwitching()
                exo.playWhenReady = false
                exo.stop()
            }
            AppLog.w(
                "StallWatchdog",
                "Live stall recovery cap ($MAX_CONSECUTIVE_STALL_RECOVERIES) exceeded ($reason) on ${stream.platform.id}/${stream.roomId}; pausing automatic retries"
            )
            _playerError.value = "直播画面持续卡顿，已自动刷新 $MAX_CONSECUTIVE_STALL_RECOVERIES 次仍未恢复，请手动重试或切换线路"
            return
        }

        if (type == StallType.REBUFFER && activeCandidateIsHls) {
            adjustHlsOffsetAfterRebuffer()
            if (recoverHlsWindow(afterError = false)) return
        }
        monitor?.stall()
        consecutiveStallRecoveries += 1
        val count = _stallRecoveryCount.value + 1
        _stallRecoveryCount.value = count
        _stallRecoveryNotice.value = STALL_RECOVERY_NOTICE_TEXT
        AppLog.w(
            "StallWatchdog",
            "Live stall detected ($reason) on ${stream.platform.id}/${stream.roomId}; auto-refreshing live stream (#$count)"
        )

        val previousCandidate = activeCandidates.getOrNull(activeCandidateIndex)
        val previousCandidateIndex = activeCandidateIndex
        val usedFlvTransferGrace = type == StallType.REBUFFER && !activeCandidateIsHls &&
            activeBufferingTimeoutMs == ACTIVE_REBUFFER_TIMEOUT_MS && !flvInPlaceRecoveryActive.get()

        // Keep the active source, frame watchdog history, FLV renewal guard and HLS expiry
        // timer valid until there really is a replacement. prepareCurrentCandidate resets them.
        val gen = playbackGeneration.get()
        val sourceGen = mediaSourceGeneration.get()
        pendingAsyncPlayJob?.cancel()
        pendingAsyncPlayJob = null
        cancelStallWatchdogJobs()

        if (flvBackup != null) {
            playbackGeneration.incrementAndGet()
            _currentStream.value = flvBackup.stream
            activeCandidates = flvBackup.ordered
            activeCandidateIndex = flvBackup.index
            prepareCurrentCandidate(flvBackup.stream)
            return
        }
        val renewer = onRenewResultCallback
        if (renewer != null) {
            _isBuffering.value = true
            _playerError.value = null
            val job = controllerScope.launch(start = CoroutineStart.LAZY) {
                try {
                    val result = checkedRenewal ?: resolveForStall(renewer)
                    if (!isActive || released || playbackGeneration.get() != gen || !userWantsPlay ||
                        !_autoRefreshOnStall.value || mediaSourceGeneration.get() != sourceGen ||
                        pendingAsyncPlayJob !== coroutineContext[Job]
                    ) {
                        return@launch
                    }
                    if (cancelRecoveredBufferingRefresh()) return@launch
                    if (isAudioFocusSuppressed()) {
                        pendingResyncAfterAudioFocusGain = true
                        _isBuffering.value = false
                        return@launch
                    }
                    pendingAsyncPlayJob = null
                    when (result) {
                        is StreamRenewResult.Unavailable -> {
                            stallRefresh = null
                            terminateAfterStreamUnavailable(result.status, result.message)
                        }

                        is StreamRenewResult.Success -> {
                            playbackGeneration.incrementAndGet()
                            val targetStream = result.stream
                            _currentStream.value = targetStream
                            val ordered = sessionCandidates(targetStream)
                            val next = selectNextCandidateIndexAfterStall(ordered, previousCandidate, previousCandidateIndex)
                            // Some resolvers update the primary but echo an old backup. Prefer the
                            // new URL at the ordinary deadline too, retaining every usable fallback.
                            val chosen = ordered.getOrNull(next)
                            val fresh = when {
                                chosen == null || isHlsCandidate(chosen) || recentFlvList(clockMs()) -> null
                                activeCandidates.none { it.url == chosen.url } -> chosen
                                else -> ordered.firstOrNull { candidate ->
                                    !isHlsCandidate(candidate) && candidate.line.videoCodec == chosen.line.videoCodec &&
                                        activeCandidates.none { it.url == candidate.url }
                                }
                            }
                            activeCandidates = if (fresh != null) preferFlv(ordered, fresh) else ordered
                            activeCandidateIndex = if (fresh != null) 0 else next
                            stallRefresh = null
                            prepareCurrentCandidate(targetStream)
                        }

                        is StreamRenewResult.TransientError -> {
                            playbackGeneration.incrementAndGet()
                            _currentStream.value = stream
                            val ordered = sessionCandidates(stream)
                            activeCandidates = ordered
                            activeCandidateIndex = selectNextCandidateIndexAfterStall(
                                candidates = ordered,
                                previousCandidate = previousCandidate,
                                previousIndex = previousCandidateIndex
                            )
                            stallRefresh = null
                            prepareCurrentCandidate(stream)
                        }
                    }
                } finally {
                    if (stallRefresh?.job === coroutineContext[Job]) stallRefresh = null
                    if (pendingAsyncPlayJob === coroutineContext[Job]) pendingAsyncPlayJob = null
                }
            }
            pendingAsyncPlayJob = job
            stallRefresh = StallRefresh(job, type, usedFlvTransferGrace)
            job.start()
        } else {
            playbackGeneration.incrementAndGet()
            activeCandidates = if (activeCandidates.isEmpty()) {
                sessionCandidates(stream)
            } else {
                usableFlvCandidates(stream, activeCandidates)
            }
            activeCandidateIndex = selectNextCandidateIndexAfterStall(
                activeCandidates, previousCandidate, previousCandidateIndex
            )
            prepareCurrentCandidate(stream)
        }
    }

    private class FlvTapListenerRegistration(
        val listener: FlvStreamTapListener,
        val videoCodec: String?
    ) {
        @Volatile var latestStream: PlayableStream? = null
        val closed = AtomicBoolean(false)
        val inFlightCount = AtomicInteger(0)
        private val drainLock = ReentrantLock()
        private val drainedCondition: Condition = drainLock.newCondition()

        fun awaitInFlightCallbacks() {
            if ((flvTapCallbackDepth.get() ?: 0) > 0) return
            if (inFlightCount.get() == 0) return
            var interrupted = false
            drainLock.lock()
            try {
                while (inFlightCount.get() > 0) {
                    try {
                        drainedCondition.await()
                    } catch (_: InterruptedException) {
                        interrupted = true
                    }
                }
            } finally {
                drainLock.unlock()
            }
            if (interrupted) {
                Thread.currentThread().interrupt()
            }
        }

        fun onCallbackFinished() {
            if (inFlightCount.decrementAndGet() == 0) {
                drainLock.lock()
                try {
                    drainedCondition.signalAll()
                } finally {
                    drainLock.unlock()
                }
            }
        }
    }

    private inline fun dispatchFlvWithBarrier(
        reg: FlvTapListenerRegistration,
        block: (FlvStreamTapListener) -> Unit
    ) {
        val prevDepth = flvTapCallbackDepth.get() ?: 0
        flvTapCallbackDepth.set(prevDepth + 1)
        try {
            block(reg.listener)
        } finally {
            if (prevDepth == 0) {
                flvTapCallbackDepth.remove()
            } else {
                flvTapCallbackDepth.set(prevDepth)
            }
            reg.onCallbackFinished()
        }
    }

    private fun pruneDrainingFlvRegistrationsLocked() {
        if (drainingFlvRegistrations.isEmpty()) return
        drainingFlvRegistrations.removeAll { it.inFlightCount.get() == 0 }
    }

    private fun trackDrainingFlvLocked(reg: FlvTapListenerRegistration) {
        if (reg.inFlightCount.get() > 0 && drainingFlvRegistrations.none { it === reg }) {
            drainingFlvRegistrations.add(reg)
        }
    }

    private inner class FlvTapSubscriptionHandle(
        val registration: FlvTapListenerRegistration
    ) : LiveStreamTapSubscription {
        private val attached = AtomicBoolean(true)

        val listener: FlvStreamTapListener
            get() = registration.listener

        override val isAttached: Boolean
            get() = attached.get()

        fun markDetached(): Boolean = attached.getAndSet(false)

        override fun close() {
            markDetached()
            synchronized(tapLock) {
                pruneDrainingFlvRegistrationsLocked()
                registration.closed.set(true)
                if (activeFlvTapSubscription === this) {
                    activeFlvTapSubscription = null
                    activeFlvTapRegistration = null
                    activeFlvTapListener = null
                }
                trackDrainingFlvLocked(registration)
            }
            // UNCONDITIONALLY await the shared registration completion barrier outside all locks
            // so concurrent closers (e.g. player detach + recorder close) never return early before
            // an in-flight callback finishes delivering.
            registration.awaitInFlightCallbacks()
        }
    }

    private inner class HlsTapSubscriptionHandle(
        val registration: HlsStreamTapHub.ListenerRegistration
    ) : LiveStreamTapSubscription {
        private val attached = AtomicBoolean(true)

        val listener: HlsStreamTapListener
            get() = registration.listener

        override val isAttached: Boolean
            get() = attached.get()

        fun markDetached(): Boolean = attached.getAndSet(false)

        override fun close() {
            markDetached()
            synchronized(tapLock) {
                registration.closed.set(true)
                if (activeHlsTapSubscription === this) {
                    activeHlsTapSubscription = null
                }
                hlsTapHub.beginDetachRegistration(registration)
            }
            // UNCONDITIONALLY await the shared registration completion barrier outside all locks
            // so concurrent closers (e.g. player detach + recorder close) never return early before
            // an in-flight callback finishes delivering.
            registration.awaitInFlightCallbacks()
        }
    }

    private fun isExoPlayWhenReadyActive(): Boolean {
        val exo = _exoPlayer.value ?: return true
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        val canReadExoDirectly = mainLooper == null || Looper.myLooper() === mainLooper
        return if (canReadExoDirectly) {
            runCatching { exo.playWhenReady }.getOrDefault(lastKnownExoPlayWhenReady)
        } else {
            lastKnownExoPlayWhenReady
        }
    }

    internal fun recordingSource(room: LiveRoom, selected: PlayableStream): PlayableStream =
        synchronized(tapLock) {
            activeRecordingStream?.takeIf {
                !released && activeCandidateIsHls == isHlsStream(it) && !it.currentQuality.isAudioOnly &&
                    isSameLiveRoom(it, room, selected)
            } ?: selected
        }

    override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean {
        if (released) return false
        val current = _currentStream.value ?: return false
        if (!isSameLiveRoom(current, room, stream)) return false
        if (isHlsStream(stream) != activeCandidateIsHls) return false
        if (!activeCandidateIsHls && _activePlaybackLine.value?.videoCodec != stream.currentLine.videoCodec) {
            return false
        }
        if (!userWantsPlay || isAudioFocusSuppressed()) return false
        val state = currentPlaybackState
        if (state == Player.STATE_IDLE || state == Player.STATE_ENDED) return false
        return isExoPlayWhenReadyActive()
    }

    override fun attachFlvTap(
        room: LiveRoom,
        stream: PlayableStream,
        listener: FlvStreamTapListener
    ): FlvTapAttachment? {
        if (released || isHlsStream(stream)) return null
        var replacedFlv: FlvStreamTapListener? = null
        val replacedFlvRegs = ArrayList<FlvTapListenerRegistration>(2)
        var replacedHls: HlsStreamTapListener? = null
        val replacedHlsRegs = ArrayList<HlsStreamTapHub.ListenerRegistration>(2)
        val attachment: FlvTapAttachment?
        synchronized(tapLock) {
            pruneDrainingFlvRegistrationsLocked()
            val current = _currentStream.value
            if (released ||
                current == null ||
                activeCandidateIsHls ||
                !isSameLiveRoom(current, room, stream) ||
                !isActivelyStreamingForTap(room, stream)
            ) {
                return null
            }
            activeFlvTapSubscription?.let { prev ->
                activeFlvTapSubscription = null
                activeFlvTapRegistration?.let { reg ->
                    reg.closed.set(true)
                    trackDrainingFlvLocked(reg)
                    replacedFlvRegs.add(reg)
                }
                activeFlvTapRegistration = null
                activeFlvTapListener = null
                if (prev.markDetached()) {
                    replacedFlv = prev.listener
                }
            }
            activeHlsTapSubscription?.let { prev ->
                activeHlsTapSubscription = null
                replacedHlsRegs.add(hlsTapHub.beginDetachRegistration(prev.registration))
                if (prev.markDetached()) {
                    replacedHls = prev.listener
                }
            }

            val sourceGen = mediaSourceGeneration.get()
            // Dekker store-before-load ordering: publish activeFlvTapListener BEFORE taking
            // snapshotBootstrap so concurrent Segment-0 header / codec sequence-header commits
            // on ExoPlayer's Loader thread can never slip between snapshot and listener publish!
            val reg = FlvTapListenerRegistration(listener, stream.currentLine.videoCodec)
            reg.latestStream = activeRecordingStream
            val sub = FlvTapSubscriptionHandle(reg)
            activeFlvTapRegistration = reg
            activeFlvTapSubscription = sub
            activeFlvTapListener = listener
            val splicer = activeFlvSplicer?.takeIf { activeFlvSourceGeneration == sourceGen }
            val bootstrap = splicer?.snapshotBootstrap(sourceGen)
                ?: FlvTapBootstrap(
                    sourceGeneration = sourceGen,
                    flvHeaderBytes = null,
                    scriptTagRaw = null,
                    videoSeqHeaderTagRaw = null,
                    audioSeqHeaderTagRaw = null,
                    hasVideoTrack = false,
                    hasAudioTrack = false
                )
            attachment = FlvTapAttachment(
                subscription = sub,
                initialBootstrap = bootstrap,
                latestStream = { reg.latestStream }
            )
        }
        for (reg in replacedFlvRegs) reg.awaitInFlightCallbacks()
        for (reg in replacedHlsRegs) reg.awaitInFlightCallbacks()
        replacedFlv?.onTapDetached(REASON_TAP_DETACHED_REPLACED)
        replacedHls?.onTapDetached(REASON_TAP_DETACHED_REPLACED)
        return attachment
    }

    override fun attachHlsTap(
        room: LiveRoom,
        stream: PlayableStream,
        listener: HlsStreamTapListener
    ): HlsTapAttachment? {
        if (released || !isHlsStream(stream)) return null
        var replacedFlv: FlvStreamTapListener? = null
        val replacedFlvRegs = ArrayList<FlvTapListenerRegistration>(2)
        var replacedHls: HlsStreamTapListener? = null
        val replacedHlsRegs = ArrayList<HlsStreamTapHub.ListenerRegistration>(2)
        val attachment: HlsTapAttachment?
        synchronized(tapLock) {
            pruneDrainingFlvRegistrationsLocked()
            val current = _currentStream.value
            if (released ||
                current == null ||
                !activeCandidateIsHls ||
                !isSameLiveRoom(current, room, stream) ||
                !isActivelyStreamingForTap(room, stream)
            ) {
                return null
            }
            activeFlvTapSubscription?.let { prev ->
                activeFlvTapSubscription = null
                activeFlvTapRegistration?.let { reg ->
                    reg.closed.set(true)
                    trackDrainingFlvLocked(reg)
                    replacedFlvRegs.add(reg)
                }
                activeFlvTapRegistration = null
                activeFlvTapListener = null
                if (prev.markDetached()) {
                    replacedFlv = prev.listener
                }
            }
            activeHlsTapSubscription?.let { prev ->
                activeHlsTapSubscription = null
                replacedHlsRegs.add(hlsTapHub.beginDetachRegistration(prev.registration))
                if (prev.markDetached()) {
                    replacedHls = prev.listener
                }
            }

            val sourceGen = mediaSourceGeneration.get()
            val attachResult = hlsTapHub.attachListenerNoWait(listener, fallbackSourceGeneration = sourceGen)
            for (prevReg in attachResult.replacedRegistrations) {
                if (replacedHlsRegs.none { it === prevReg }) {
                    replacedHlsRegs.add(prevReg)
                }
            }
            val sub = HlsTapSubscriptionHandle(attachResult.registration)
            activeHlsTapSubscription = sub
            attachment = HlsTapAttachment(
                subscription = sub,
                initialBootstrap = attachResult.bootstrap
            )
        }
        for (reg in replacedFlvRegs) reg.awaitInFlightCallbacks()
        for (reg in replacedHlsRegs) reg.awaitInFlightCallbacks()
        replacedFlv?.onTapDetached(REASON_TAP_DETACHED_REPLACED)
        replacedHls?.onTapDetached(REASON_TAP_DETACHED_REPLACED)
        return attachment
    }

    private fun detachActiveTap(reason: String, clearHlsCache: Boolean) {
        var flvToNotify: FlvStreamTapListener? = null
        val flvRegsToAwait = ArrayList<FlvTapListenerRegistration>(2)
        var hlsToNotify: HlsStreamTapListener? = null
        val hlsRegsToAwait = ArrayList<HlsStreamTapHub.ListenerRegistration>(2)
        synchronized(tapLock) {
            pruneDrainingFlvRegistrationsLocked()
            val flvSub = activeFlvTapSubscription
            activeFlvTapSubscription = null
            val flvReg = activeFlvTapRegistration?.also {
                it.closed.set(true)
                trackDrainingFlvLocked(it)
            }
            activeFlvTapRegistration = null
            activeFlvTapListener = null
            if (flvReg != null) {
                flvRegsToAwait.add(flvReg)
            }
            for (draining in drainingFlvRegistrations) {
                if (flvRegsToAwait.none { it === draining }) {
                    flvRegsToAwait.add(draining)
                }
            }
            if (flvSub != null && flvSub.markDetached()) {
                flvToNotify = flvSub.listener
            }

            val hlsSub = activeHlsTapSubscription
            activeHlsTapSubscription = null
            if (clearHlsCache) {
                mediaSourceGeneration.incrementAndGet()
                playbackRoutes = null
                _activePlaybackLine.value = null
                activeRecordingStream = null
                activeFlvSplicer = null
                activeFlvSourceGeneration = 0L
                hlsRegsToAwait.addAll(hlsTapHub.clearNoWait(detachActiveListener = true))
            } else if (hlsSub != null) {
                hlsRegsToAwait.add(hlsTapHub.beginDetachRegistration(hlsSub.registration))
                for (draining in hlsTapHub.collectDrainingRegistrations(null)) {
                    if (hlsRegsToAwait.none { it === draining }) {
                        hlsRegsToAwait.add(draining)
                    }
                }
            } else {
                hlsRegsToAwait.addAll(hlsTapHub.collectDrainingRegistrations(null))
            }
            if (hlsSub != null && hlsSub.markDetached()) {
                hlsToNotify = hlsSub.listener
            }
        }
        for (reg in flvRegsToAwait) reg.awaitInFlightCallbacks()
        for (reg in hlsRegsToAwait) reg.awaitInFlightCallbacks()
        flvToNotify?.onTapDetached(reason)
        hlsToNotify?.onTapDetached(reason)
    }

    internal fun onFlvSplicerReady(sourceGen: Long, splicer: FlvTagSplicer) {
        if (released || activeCandidateIsHls || mediaSourceGeneration.get() != sourceGen) return
        var notifyReg: FlvTapListenerRegistration? = null
        var bootstrap: FlvTapBootstrap? = null
        synchronized(tapLock) {
            if (released || activeCandidateIsHls || mediaSourceGeneration.get() != sourceGen) return
            activeFlvSplicer = splicer
            activeFlvSourceGeneration = sourceGen
            val reg = activeFlvTapRegistration
            if (reg != null && !reg.closed.get()) {
                bootstrap = splicer.snapshotBootstrap(sourceGen)
                reg.inFlightCount.incrementAndGet()
                notifyReg = reg
            }
        }
        val reg = notifyReg ?: return
        val boot = bootstrap ?: return
        dispatchFlvWithBarrier(reg) { listener ->
            listener.onSourceReset(boot)
        }
    }

    private fun onFlvHeaderFromSplicer(sourceGen: Long, headerBytes: ByteArray) {
        if (activeFlvTapListener == null) return
        if (released || activeCandidateIsHls || mediaSourceGeneration.get() != sourceGen) return
        val reg: FlvTapListenerRegistration
        synchronized(tapLock) {
            if (released || activeCandidateIsHls || mediaSourceGeneration.get() != sourceGen) return
            val active = activeFlvTapRegistration ?: return
            if (active.closed.get()) return
            active.inFlightCount.incrementAndGet()
            reg = active
        }
        dispatchFlvWithBarrier(reg) { listener ->
            listener.onFlvHeader(sourceGen, headerBytes)
        }
    }

    private fun onFlvTagFromSplicer(
        sourceGen: Long,
        buffer: ByteArray,
        offset: Int,
        length: Int,
        type: Int,
        timestampMs: Long,
        ptsMs: Long,
        isKeyframe: Boolean,
        isSequenceHeader: Boolean,
        segmentIndex: Int
    ) {
        if (activeFlvTapListener == null) return
        if (released || activeCandidateIsHls || mediaSourceGeneration.get() != sourceGen) return
        val reg: FlvTapListenerRegistration
        synchronized(tapLock) {
            if (released || activeCandidateIsHls || mediaSourceGeneration.get() != sourceGen) return
            val active = activeFlvTapRegistration ?: return
            if (active.closed.get()) return
            active.inFlightCount.incrementAndGet()
            reg = active
        }
        dispatchFlvWithBarrier(reg) { listener ->
            listener.onFlvTagSlice(
                sourceGeneration = sourceGen,
                buffer = buffer,
                offset = offset,
                length = length,
                type = type,
                timestampMs = timestampMs,
                ptsMs = ptsMs,
                isKeyframe = isKeyframe,
                isSequenceHeader = isSequenceHeader,
                segmentIndex = segmentIndex
            )
        }
    }

    internal fun buildHlsDataSourceFactory(
        baseStream: PlayableStream,
        candidate: StreamCandidateUrl,
        sourceGen: Long,
        upstreamFactoryOverride: DataSource.Factory? = null
    ): DataSource.Factory {
        val routes = playbackRoutes?.takeIf { it.generation == sourceGen }
        val upstreamFactory = upstreamFactoryOverride ?: DataSource.Factory {
            // Each DataSource opens one request at a time, even with simultaneous
            // playlist, audio, video and init-map downloads on separate loaders.
            val response = AtomicReference<PlaybackEndpoint?>()
            val userAgent = candidate.headers["User-Agent"]
                ?: baseStream.headers["User-Agent"]
                ?: NetworkClientFactory.DESKTOP_CHROME_UA
            val hlsTransferListener = object : TransferListener {
                override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
                    response.set(null)
                }

                override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
                    response.getAndSet(null)?.let { routes?.remember(it, dataSpec) }
                }
                override fun onBytesTransferred(
                    source: DataSource,
                    dataSpec: DataSpec,
                    isNetwork: Boolean,
                    bytesTransferred: Int
                ) {
                    if (isNetwork && bytesTransferred > 0 && !released && mediaSourceGeneration.get() == sourceGen) {
                        networkBytesReceived.addAndGet(bytesTransferred.toLong())
                    }
                }

                override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
            }
            val calls = if (routes == null) callFactory else PlaybackConnectionInterceptor.observe(callFactory, response::set)
            OkHttpDataSource.Factory(calls)
                .setUserAgent(userAgent)
                .setDefaultRequestProperties(candidate.headers)
                .setTransferListener(hlsTransferListener)
                .createDataSource()
        }
        return TeeingHlsDataSource.Factory(
            delegateFactory = upstreamFactory,
            hub = hlsTapHub,
            sourceGeneration = sourceGen
        )
    }

    internal fun buildFlvDataSourceFactory(
        baseStream: PlayableStream,
        candidate: StreamCandidateUrl,
        playbackGen: Long,
        sourceGen: Long
    ): SeamlessFlvRenewalDataSource.Factory {
        val remainingFlvCandidates = activeCandidates
            .drop(activeCandidateIndex)
            .filter {
                it.format == StreamFormat.FLV &&
                    !it.url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)
            }
        val effectiveStream = baseStream.copy(
            currentLine = candidate.line,
            url = candidate.url,
            // Only common headers apply across CDNs. The selected line is in remainingFlvCandidates.
            format = StreamFormat.FLV,
            candidateUrls = remainingFlvCandidates
        )
        val guardedRenewer: (suspend () -> PlayableStream?)? = onRenewResultCallback?.let { cb ->
            {
                if (released ||
                    playbackGeneration.get() != playbackGen ||
                    mediaSourceGeneration.get() != sourceGen ||
                    !userWantsPlay ||
                    isAudioFocusSuppressed()
                ) {
                    if (isAudioFocusSuppressed()) {
                        pendingResyncAfterAudioFocusGain = true
                    }
                    null
                } else {
                    when (val res = cb.invoke()) {
                        is StreamRenewResult.Success -> res.stream.takeIf {
                            !released && isSameLiveRoom(baseStream, it) &&
                                playbackGeneration.get() == playbackGen &&
                                mediaSourceGeneration.get() == sourceGen &&
                                userWantsPlay &&
                                !isAudioFocusSuppressed()
                        }

                        is StreamRenewResult.Unavailable -> {
                            controllerScope.launch {
                                if (!released &&
                                    playbackGeneration.get() == playbackGen &&
                                    mediaSourceGeneration.get() == sourceGen &&
                                    userWantsPlay
                                ) {
                                    terminateAfterStreamUnavailable(res.status, res.message)
                                }
                            }
                            null
                        }

                        is StreamRenewResult.TransientError -> null
                    }
                }
            }
        }
        val routes = playbackRoutes?.takeIf { it.generation == sourceGen }
        return SeamlessFlvRenewalDataSource.Factory(
            callFactory = routes?.observe(callFactory) ?: callFactory,
            routes = FlvSourceRoutes(flvRouteHealth, manualFlvLine && candidate.url == baseStream.url.trim()),
            onUpstreamActivated = activation@{ requested, resolved, line, opened ->
                if (opened !== effectiveStream && !isSameLiveRoom(opened, baseStream)) return@activation
                val active = routes?.activate(resolved, line = line) ?: return@activation
                // Capture the request that succeeded, before a stop can clear the UI line.
                // The redirected URL may be short-lived. Keep per-CDN headers with their
                // original candidates rather than applying one backup's headers to all.
                val recordingStream = opened.copy(
                    currentLine = line, url = requested, format = StreamFormat.FLV,
                    expiresAtEpochSec = flvDeadline(opened, requested).takeUnless { it == Long.MAX_VALUE },
                    candidateUrls = opened.candidateUrls.filter {
                        !isHlsCandidate(it) && it.line.videoCodec == line.videoCodec
                    }
                )
                synchronized(tapLock) {
                    if (released || playbackGeneration.get() != playbackGen || playbackRoutes !== routes ||
                        mediaSourceGeneration.get() != sourceGen || routes.active !== active
                    ) return@activation
                    activeRecordingStream = recordingStream
                    activeFlvTapRegistration?.latestStream = recordingStream
                }
                controllerScope.launch {
                    if (released || playbackGeneration.get() != playbackGen || playbackRoutes !== routes ||
                        mediaSourceGeneration.get() != sourceGen || routes.active !== active
                    ) return@launch
                    // Redirects belong in diagnostics. Candidate rotation uses the original URL,
                    // including the distinct backups that can share a line identifier.
                    // Only an activated renewal has the new unfiltered candidate list and
                    // headers. The initial effectiveStream excludes other formats by design.
                    if (opened !== effectiveStream && (opened !== _currentStream.value || avcFallbackActive)) {
                        activeCandidates = sessionCandidates(opened, servingFlvUrl = requested)
                        _currentStream.value = opened
                    }
                    resetFlvStallBurst()
                    val index = matchingCandidateIndex(activeCandidates, requested, line, StreamFormat.FLV)
                    if (index >= 0) activeCandidateIndex = index
                    _activePlaybackLine.value = line
                }
            },
            initialStream = effectiveStream,
            onRenewStream = guardedRenewer,
            inPlaceRecoveryActive = flvInPlaceRecoveryActive,
            isCancelled = {
                released || playbackGeneration.get() != playbackGen || mediaSourceGeneration.get() != sourceGen
            },
            shouldSuppressRecovery = {
                if (isAudioFocusSuppressed()) {
                    pendingResyncAfterAudioFocusGain = true
                    true
                } else {
                    false
                }
            },
            onInPlaceRecoveryStarted = {
                if (appliedCatchUpSpeed != 1.0f) {
                    controllerScope.launch {
                        if (!released) {
                            resetCatchUpPlaybackSpeed(cancelPollJob = false)
                        }
                    }
                }
            },
            onNetworkBytesRead = { bytes ->
                if (bytes > 0 && !released && mediaSourceGeneration.get() == sourceGen) {
                    networkBytesReceived.addAndGet(bytes.toLong())
                }
            },
            flvTelemetryCounters = flvTelemetryCounters,
            sourceGeneration = sourceGen,
            onSplicerReady = ::onFlvSplicerReady,
            onFlvHeaderEmitted = ::onFlvHeaderFromSplicer,
            onFlvTagEmitted = ::onFlvTagFromSplicer
        )
    }

    internal fun hlsLoadListener(): HlsLoadListener? {
        if (!activeCandidateIsHls) return null
        val sourceGen = mediaSourceGeneration.get()
        val routes = playbackRoutes?.takeIf { it.generation == sourceGen }
        return HlsLoadListener(monitor?.hlsLoads, onDiscard = { routes?.discard(it.dataSpec) }) { loadEventInfo, mediaLoadData ->
            if (released || mediaSourceGeneration.get() != sourceGen) return@HlsLoadListener
            val isManifest = mediaLoadData.dataType == C.DATA_TYPE_MANIFEST
            val isVideoOrMuxed = mediaLoadData.trackType == C.TRACK_TYPE_VIDEO ||
                mediaLoadData.trackType == C.TRACK_TYPE_DEFAULT || mediaLoadData.trackType == C.TRACK_TYPE_UNKNOWN
            // A missing URI in a synthetic load must not suppress the timing and byte counters.
            val resolvedUri: android.net.Uri? = loadEventInfo.uri
            val spec: DataSpec? = loadEventInfo.dataSpec
            val selectedTrack = isVideoOrMuxed || (listening && mediaLoadData.trackType == C.TRACK_TYPE_AUDIO)
            if (resolvedUri != null && loadEventInfo.bytesLoaded > 0L && selectedTrack) {
                routes?.activateHls(resolvedUri.toString(), isManifest, spec, listening, hlsTapHub)
            } else {
                routes?.discard(spec)
            }
            if (isManifest && loadEventInfo.bytesLoaded > 0L) {
                lastPlaylistLoadedAtMs = clockMs()
            }
            if (mediaLoadData.dataType == C.DATA_TYPE_MEDIA && loadEventInfo.bytesLoaded > 0L) {
                hlsLoadedMediaBytes.addAndGet(loadEventInfo.bytesLoaded)
                val isDemuxedAudioOnVideoStream =
                    mediaLoadData.trackType == C.TRACK_TYPE_AUDIO && !listening && _videoSize.value.first > 0
                if (!isDemuxedAudioOnVideoStream) {
                    val startMs = mediaLoadData.mediaStartTimeMs
                    val endMs = mediaLoadData.mediaEndTimeMs
                    if (startMs != C.TIME_UNSET && endMs != C.TIME_UNSET) {
                        val segDurMs = endMs - startMs
                        if (segDurMs in 100L..30_000L) {
                            hlsLoadedMediaDurationMs.addAndGet(segDurMs)
                            lastHlsSegmentBitrateBps.set((loadEventInfo.bytesLoaded * 8_000L) / segDurMs)
                        }
                    }
                }
            }
        }
    }

    private fun createMediaSourceForCandidate(
        baseStream: PlayableStream,
        candidate: StreamCandidateUrl
    ): MediaSource {
        val isHls = isHlsCandidate(candidate)
        val hasIncompatibleAttachedTap = synchronized(tapLock) {
            activeFlvTapRegistration?.let { isHls || it.videoCodec != candidate.line.videoCodec } == true ||
                (!isHls && activeHlsTapSubscription != null)
        }
        if (hasIncompatibleAttachedTap) {
            detachActiveTap(REASON_TAP_DETACHED_FORMAT_CHANGED, clearHlsCache = true)
        }
        activeCandidateIsHls = isHls
        kickStartupOffsetMs = 0L
        val sourceGen = mediaSourceGeneration.incrementAndGet()
        playbackRoutes = PlaybackRoutes(sourceGen, candidate.url, isHls, candidate.line)
        _activePlaybackLine.value = candidate.line
        cancelActiveFlvRequests()

        if (isHls) {
            val initialDemuxedAudio = candidate.hasExternalDemuxedAudio ||
                (candidate.url == baseStream.url.trim() && baseStream.hasExternalDemuxedAudio)
            synchronized(tapLock) {
                activeRecordingStream = if (candidate.url == baseStream.url && isHlsStream(baseStream) &&
                    candidate.line == baseStream.currentLine && initialDemuxedAudio == baseStream.hasExternalDemuxedAudio
                ) baseStream else baseStream.copy(
                    url = candidate.url, currentLine = candidate.line, format = StreamFormat.HLS,
                    headers = candidate.headers, hasExternalDemuxedAudio = initialDemuxedAudio
                )
                activeFlvSplicer = null
                activeFlvSourceGeneration = 0L
            }
            hlsTapHub.advanceSourceGeneration(
                sourceGeneration = sourceGen,
                initialIncompatibleExternalAudio = initialDemuxedAudio
            )
            scheduleHlsProactiveRenewalIfNeeded(baseStream)
        } else {
            synchronized(tapLock) {
                activeRecordingStream = null
                activeFlvSplicer = null
                activeFlvSourceGeneration = sourceGen
            }
            hlsTapHub.clear(detachActiveListener = false)
            cancelHlsRenewal()
        }

        mediaSourceBuilder?.let { customBuilder ->
            return customBuilder(baseStream, candidate)
        }

        val mediaMetadata = buildMedia3Metadata(_roomMetadata.value, baseStream)

        return if (isHls) {
            val hlsDataSourceFactory = buildHlsDataSourceFactory(
                baseStream = baseStream,
                candidate = candidate,
                sourceGen = sourceGen
            )
            val liveConfiguration = MediaItem.LiveConfiguration.Builder()
                .setTargetOffsetMs(hlsTargetOffsetMs)
                .setMinOffsetMs(HLS_LIVE_MIN_OFFSET_MS)
                .setMaxOffsetMs(HLS_LIVE_MAX_OFFSET_MS)
                .setMinPlaybackSpeed(1.0f)
                .setMaxPlaybackSpeed(LIVE_CATCH_UP_SPEED)
                .build()
            val mediaItem = MediaItem.Builder()
                .setUri(candidate.url.toUri())
                .setMimeType(MimeTypes.APPLICATION_M3U8)
                .setLiveConfiguration(liveConfiguration)
                .setMediaMetadata(mediaMetadata)
                .build()
            val source = HlsMediaSource.Factory(hlsDataSourceFactory)
                .setAllowChunklessPreparation(true)
                .createMediaSource(mediaItem)
            source.addEventListener(Handler(Looper.getMainLooper()), checkNotNull(hlsLoadListener()))
            if (baseStream.platform == Platform.KICK) {
                KickLiveOffsetSource(source, hlsTargetOffsetMs) { reloadMs, targetMs ->
                    controllerScope.launch {
                        if (released || mediaSourceGeneration.get() != sourceGen) return@launch
                        // Keep startup tuning local to this playlist. An audio-only or low-latency
                        // variant selected later in the room can have a very different cadence.
                        kickStartupOffsetMs = targetMs
                        AppLog.i("Player", "Kick HLS startup reloadMs=$reloadMs targetMs=$targetMs")
                    }
                }
            } else source
        } else {
            val flvDataSourceFactory = buildFlvDataSourceFactory(
                baseStream = baseStream,
                candidate = candidate,
                playbackGen = playbackGeneration.get(),
                sourceGen = sourceGen
            )
            activeFlvFactory = flvDataSourceFactory
            val mediaItem = MediaItem.Builder()
                .setUri(candidate.url.toUri())
                .setMediaMetadata(mediaMetadata)
                .build()
            val progressive = if (candidate.line.videoCodec == "hevc") {
                ProgressiveMediaSource.Factory(flvDataSourceFactory, ExtractorsFactory { arrayOf(HevcFlvExtractor()) })
            } else {
                ProgressiveMediaSource.Factory(flvDataSourceFactory, ExtractorsFactory { arrayOf(FlvExtractor()) })
            }
            progressive.createMediaSource(mediaItem)
        }
    }

    private fun cancelHlsRenewal() {
        hlsRenewalJob?.cancel()
        hlsRenewalJob = null
    }

    private fun scheduleHlsProactiveRenewalIfNeeded(stream: PlayableStream) {
        cancelHlsRenewal()
        val expiresAtSec = stream.expiresAtEpochSec ?: return
        val renewer = onRenewResultCallback ?: return

        val gen = playbackGeneration.get()
        val nowMs = System.currentTimeMillis()
        val nowSec = nowMs / 1000L
        if (expiresAtSec !in (nowSec + 25L)..(nowSec + 30L * 86_400L)) return
        val delayMs = (expiresAtSec * 1000L - nowMs - 12_000L).coerceAtLeast(15_000L)
        hlsRenewalJob = controllerScope.launch {
            // A short pause can straddle the deadline or the response. Keep this one
            // source-scoped task parked. Stop, replacement and long resumes cancel it.
            suspend fun canRenew(): Boolean {
                while (!userWantsPlay) {
                    _wantsActivePlayback.first { it }
                    // Let play() decide whether this resume needs a fresh live edge first.
                    kotlinx.coroutines.yield()
                }
                if (!isActive || released || playbackGeneration.get() != gen) return false
                if (isAudioFocusSuppressed()) {
                    pendingResyncAfterAudioFocusGain = true
                    return false
                }
                return true
            }
            delay(delayMs)
            if (!canRenew()) return@launch
            val result = withContext(ioDispatcher) {
                runCatchingCancellable { renewer.invoke() }.getOrElse { err ->
                    StreamRenewResult.TransientError(
                        message = err.localizedMessage,
                        isNetworkError = true
                    )
                }
            }
            if (!canRenew()) return@launch
            when (result) {
                is StreamRenewResult.Success -> {
                    if (_currentStream.value?.roomId == stream.roomId) {
                        val previous = activeCandidates.getOrNull(activeCandidateIndex)
                        val renewed = sessionCandidates(result.stream)
                        // An expired FLV address may trigger a guarded lookup on a forced
                        // reopen, but should never displace a still playable HLS source.
                        if (avcFallbackActive) {
                            val now = System.currentTimeMillis() / 1_000L
                            if (renewed.none { isHlsCandidate(it) || flvDeadline(result.stream, it.url) > now }) {
                                return@launch
                            }
                        }
                        _currentStream.value = result.stream
                        activeCandidates = renewed
                        activeCandidateIndex = selectPreservedCandidateIndex(activeCandidates, previous, result.stream)
                        prepareCurrentCandidate(result.stream)
                    }
                }

                is StreamRenewResult.Unavailable -> {
                    if (_currentStream.value?.roomId == stream.roomId) {
                        terminateAfterStreamUnavailable(result.status, result.message)
                    }
                }

                is StreamRenewResult.TransientError -> Unit
            }
        }
    }

    private fun handlePlaybackError(error: PlaybackException) {
        if (released) return
        cancelStallRefresh()
        resetCatchUpPlaybackSpeed(cancelPollJob = true)
        val stream = _currentStream.value ?: return

        // While suppressed by a phone call / transient audio focus loss, never retry or steal audio focus mid-call
        if (isAudioFocusSuppressed()) {
            AppLog.i(
                "Player",
                "Deferring mid-call playback error (${error.errorCodeName}) on ${stream.platform.id}/${stream.roomId} until audio focus returns"
            )
            pendingResyncAfterAudioFocusGain = true
            cancelStallWatchdogJobs()
            _stallRecoveryNotice.value = null
            _isBuffering.value = false
            _isPlaying.value = false
            _playerError.value = null
            return
        }

        if (!userWantsPlay) {
            cancelStallWatchdogJobs()
            _stallRecoveryNotice.value = null
            _isBuffering.value = false
            _isPlaying.value = false
            return
        }

        // 1. Automatic Hardware -> Software decoder fallback!
        val format = if (activeCandidateIsHls) "HLS" else "FLV"
        AppLog.w("Player", "Playback error: ${error.errorCodeName} $format candidate=${activeCandidateIndex + 1}/${activeCandidates.size} mode=${_decodeMode.value}")
        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW && recoverHlsWindow(afterError = true)) {
            return
        }
        // Error recovery owns this source now. A proactive response must never
        // start a second prepare or terminate the stream selected by the retry.
        cancelHlsRenewal()
        if (BuildConfig.IS_TV && error.isUnsupportedFormat() && tryAvcFallback(stream)) return
        if (isDecoderPlaybackError(error) && _decodeMode.value == DecodeMode.HARDWARE_DEFAULT) {
            _decodeMode.value = DecodeMode.SOFTWARE_ONLY
            codecSelector.mode = DecodeMode.SOFTWARE_ONLY
            _activeVideoDecoderName.value = ""
            _isSoftwareDecodingActive.value = true
            _playerError.value = null
            rebuildPlayerPreservingSurface(DecodeMode.SOFTWARE_ONLY)
            prepareCurrentCandidate(stream)
            return
        }

        checkAndResetStablePlaybackBudget()
        cancelStablePlaybackResetTimer()
        val isNetworkError = isNetworkOrIoPlaybackError(error)
        val isLocalRendererFailure = error.errorCode in 5000..5999 || isDecoderPlaybackError(error)
        val playedHealthilyLongEnough = hasEnteredReadyForAttempt &&
            readyEnteredAtMs >= 0L &&
            (clockMs() - readyEnteredAtMs) > STALE_CANDIDATE_SKIP_THRESHOLD_MS
        val skipStaleCandidates = playedHealthilyLongEnough && onRenewResultCallback != null

        // 2. Automatic CDN candidate failover (skip for local AudioTrack/decoder hardware failures)
        if (!isLocalRendererFailure && !skipStaleCandidates && activeCandidateIndex + 1 < activeCandidates.size) {
            activeCandidateIndex += 1
            prepareCurrentCandidate(stream)
            return
        }

        // 3. Automatic stream URL renewal via typed extractor callback
        val renewer = onRenewResultCallback
        if (!isLocalRendererFailure && renewer != null && networkRenewAttempts < MAX_CONTROLLER_RENEW_ATTEMPTS) {
            networkRenewAttempts += 1
            _isBuffering.value = true
            cancelStallWatchdogJobs()
            pendingAsyncPlayJob?.cancel()
            val gen = playbackGeneration.get()
            val attempt = networkRenewAttempts
            pendingAsyncPlayJob = controllerScope.launch {
                delay(400L * attempt)
                if (released || playbackGeneration.get() != gen || !userWantsPlay) return@launch
                if (isAudioFocusSuppressed()) {
                    pendingResyncAfterAudioFocusGain = true
                    _isBuffering.value = false
                    return@launch
                }
                val result = withContext(ioDispatcher) {
                    runCatchingCancellable { renewer.invoke() }.getOrElse { err ->
                        StreamRenewResult.TransientError(
                            message = err.localizedMessage,
                            isNetworkError = true
                        )
                    }
                }
                if (released || playbackGeneration.get() != gen || !userWantsPlay) return@launch
                if (isAudioFocusSuppressed()) {
                    pendingResyncAfterAudioFocusGain = true
                    _isBuffering.value = false
                    return@launch
                }
                pendingAsyncPlayJob = null
                when (result) {
                    is StreamRenewResult.Success -> {
                        _currentStream.value = result.stream
                        activeCandidates = sessionCandidates(result.stream)
                        activeCandidateIndex = 0
                        prepareCurrentCandidate(result.stream)
                    }

                    is StreamRenewResult.Unavailable -> {
                        terminateAfterStreamUnavailable(result.status, result.message)
                    }

                    is StreamRenewResult.TransientError -> {
                        currentPlaybackState = Player.STATE_IDLE
                        cancelStallWatchdogJobs()
                        _stallRecoveryNotice.value = null
                        _isBuffering.value = false
                        _isPlaying.value = false
                        resetStreamTelemetryState()
                        lastErrorWasNetworkRelated = isNetworkError
                        if (isNetworkError && userWantsPlay) {
                            pendingResyncAfterNetworkRestore = true
                        }
                        _playerError.value = formatPlaybackError(error)
                    }
                }
            }
            return
        }

        currentPlaybackState = Player.STATE_IDLE
        cancelStallWatchdogJobs()
        _stallRecoveryNotice.value = null
        _isBuffering.value = false
        _isPlaying.value = false
        resetStreamTelemetryState()
        lastErrorWasNetworkRelated = isNetworkError
        if (isNetworkError && userWantsPlay) {
            pendingResyncAfterNetworkRestore = true
        }
        _playerError.value = formatPlaybackError(error)
    }

    private fun handleLiveStreamEnded() {
        if (released) return
        val stream = _currentStream.value ?: return
        cancelHlsRenewal()
        if (isAudioFocusSuppressed()) {
            AppLog.i(
                "Player",
                "Deferring mid-call live stream EOF on ${stream.platform.id}/${stream.roomId} until audio focus returns"
            )
            pendingResyncAfterAudioFocusGain = true
            cancelStallWatchdogJobs()
            _stallRecoveryNotice.value = null
            _isBuffering.value = false
            _isPlaying.value = false
            return
        }
        if (!userWantsPlay) return

        checkAndResetStablePlaybackBudget()
        cancelStablePlaybackResetTimer()
        val renewer = onRenewResultCallback
        if (renewer == null || networkRenewAttempts >= MAX_CONTROLLER_RENEW_ATTEMPTS) {
            val preserveNetworkRestore = renewer != null &&
                (lastErrorWasNetworkRelated || pendingResyncAfterNetworkRestore)
            terminateAfterEof(
                errorMessage = DEFAULT_EOF_ERROR_MESSAGE,
                isNetworkError = preserveNetworkRestore,
                awaitNetworkRestore = preserveNetworkRestore
            )
            return
        }

        cancelStallRefresh()
        cancelStallWatchdogJobs()
        _stallRecoveryNotice.value = null
        _isBuffering.value = true
        _isPlaying.value = false
        _playerError.value = null

        pendingAsyncPlayJob?.cancel()
        val gen = playbackGeneration.get()
        val remainingBudget = (MAX_CONTROLLER_RENEW_ATTEMPTS - networkRenewAttempts)
            .coerceAtMost(MAX_EOF_RENEW_RETRIES)
            .coerceAtLeast(1)

        pendingAsyncPlayJob = controllerScope.launch {
            var lastTransient: StreamRenewResult.TransientError? = null
            try {
                for (attemptIndex in 0 until remainingBudget) {
                    if (attemptIndex > 0) {
                        val backoffMs = eofRenewBackoffMs(attemptIndex)
                        if (backoffMs > 0L) {
                            delay(backoffMs)
                        }
                    }
                    if (released || playbackGeneration.get() != gen || !userWantsPlay ||
                        !isSameLiveRoom(_currentStream.value, stream)
                    ) {
                        return@launch
                    }
                    if (isAudioFocusSuppressed()) {
                        pendingResyncAfterAudioFocusGain = true
                        _isBuffering.value = false
                        return@launch
                    }

                    networkRenewAttempts += 1
                    val result = withContext(ioDispatcher) {
                        runCatchingCancellable { renewer.invoke() }.getOrElse { err ->
                            StreamRenewResult.TransientError(
                                message = err.localizedMessage,
                                isNetworkError = true
                            )
                        }
                    }

                    if (released || playbackGeneration.get() != gen || !userWantsPlay ||
                        !isSameLiveRoom(_currentStream.value, stream)
                    ) {
                        return@launch
                    }
                    if (isAudioFocusSuppressed()) {
                        pendingResyncAfterAudioFocusGain = true
                        _isBuffering.value = false
                        return@launch
                    }

                    when (result) {
                        is StreamRenewResult.Success -> {
                            pendingAsyncPlayJob = null
                            if (isSameLiveRoom(_currentStream.value, result.stream) ||
                                isSameLiveRoom(stream, result.stream)
                            ) {
                                _currentStream.value = result.stream
                                activeCandidates = sessionCandidates(result.stream)
                                activeCandidateIndex = 0
                                prepareCurrentCandidate(result.stream)
                            } else {
                                terminateAfterEof(
                                    errorMessage = DEFAULT_EOF_ERROR_MESSAGE,
                                    isNetworkError = false
                                )
                            }
                            return@launch
                        }

                        is StreamRenewResult.Unavailable -> {
                            pendingAsyncPlayJob = null
                            terminateAfterStreamUnavailable(result.status, result.message)
                            return@launch
                        }

                        is StreamRenewResult.TransientError -> {
                            lastTransient = result
                            if (networkRenewAttempts >= MAX_CONTROLLER_RENEW_ATTEMPTS) {
                                break
                            }
                        }
                    }
                }

                if (released || playbackGeneration.get() != gen || !userWantsPlay ||
                    !isSameLiveRoom(_currentStream.value, stream)
                ) {
                    return@launch
                }
                pendingAsyncPlayJob = null
                val errMsg = lastTransient?.message?.takeIf { it.isNotBlank() }
                    ?: DEFAULT_EOF_ERROR_MESSAGE
                val transientNetErr = lastTransient?.isNetworkError == true
                terminateAfterEof(
                    errorMessage = errMsg,
                    isNetworkError = transientNetErr,
                    awaitNetworkRestore = transientNetErr
                )
            } finally {
                if (pendingAsyncPlayJob === coroutineContext[Job]) {
                    pendingAsyncPlayJob = null
                }
            }
        }
    }

    private fun terminateAfterStreamUnavailable(
        status: LiveStatus,
        message: String?
    ) {
        val unavailableMsg = message?.takeIf { it.isNotBlank() }
            ?: formatUnavailableStatusMessage(status)
        terminateAfterEof(
            errorMessage = unavailableMsg,
            isNetworkError = false,
            awaitNetworkRestore = false
        )
        onStreamUnavailableCallback?.invoke(status)
    }

    private fun terminateAfterEof(
        errorMessage: String,
        isNetworkError: Boolean,
        awaitNetworkRestore: Boolean = false
    ) {
        if (released) return
        cancelStallRefresh()
        cancelStallWatchdogJobs()
        cancelStablePlaybackResetTimer()
        resetCatchUpPlaybackSpeed(cancelPollJob = true)
        resetStreamTelemetryState()
        _stallRecoveryNotice.value = null
        lastErrorWasNetworkRelated = isNetworkError
        pendingResyncAfterNetworkRestore = awaitNetworkRestore &&
            isNetworkError &&
            onRenewResultCallback != null &&
            _currentStream.value != null
        if (!pendingResyncAfterNetworkRestore) networkRestoreGate.reset()
        _isBuffering.value = false
        _isPlaying.value = false
        userWantsPlay = false
        lastKnownExoPlayWhenReady = false
        currentPlaybackState = Player.STATE_IDLE
        _exoPlayer.value?.let { exo ->
            hlsTapHub.markPlaybackStoppingOrSwitching()
            exo.playWhenReady = false
            exo.stop()
        }
        _playerError.value = errorMessage
    }

    companion object {
        internal const val UNSUPPORTED_VIDEO = "设备不支持当前视频格式"

        private fun PlaybackException.isUnsupportedFormat() =
            errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ||
                errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES

        internal const val BACKGROUND_VIDEO_GRACE_MS = 12_000L
        internal const val SCREEN_OFF_VIDEO_GRACE_MS = 5_000L
        internal const val RESTORED_FRAME_TIMEOUT_MS = 8_000L
        internal const val MEDIA_RESUME_WINDOW_MS = 120_000L
        private val flvTapCallbackDepth = ThreadLocal<Int>()
        private const val MAX_CONTROLLER_RENEW_ATTEMPTS = 2
        internal const val MAX_EOF_RENEW_RETRIES = 2
        internal const val STABLE_PLAYBACK_RESET_MS = 15_000L
        private const val DEFAULT_EOF_ERROR_MESSAGE = "直播流已中断，请点击重试或切换线路"

        private fun defaultEofRenewBackoffMs(retryIndex: Int): Long = when {
            retryIndex <= 0 -> 0L
            retryIndex == 1 -> 1_500L
            else -> 3_000L
        }

        private fun formatUnavailableStatusMessage(status: LiveStatus): String = when (status) {
            LiveStatus.OFFLINE -> "主播已下播"
            LiveStatus.REPLAY -> "当前直播间为轮播状态"
            LiveStatus.LIVE -> DEFAULT_EOF_ERROR_MESSAGE
        }
        internal const val LOAD_CONTROL_ALLOCATION_SEGMENT_BYTES = 32 * 1024
        internal const val LOAD_CONTROL_MIN_BUFFER_MS = 3_000
        internal const val LOAD_CONTROL_MAX_BUFFER_MS = 6_000
        internal const val LOAD_CONTROL_BUFFER_FOR_PLAYBACK_MS = 500
        internal const val LOAD_CONTROL_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS = 1_200
        internal const val LOAD_CONTROL_TARGET_BUFFER_BYTES = 10 * 1024 * 1024
        internal const val HLS_LIVE_TARGET_OFFSET_MS = 4_500L
        internal const val HLS_LIVE_MIN_OFFSET_MS = 2_500L
        internal const val HLS_LIVE_MAX_OFFSET_MS = 10_000L
        private const val HLS_EDGE_RETRY_INTERVAL_MS = 30_000L

        // Two typical 6 s playlist reloads of margin at each end. Ignore unset positions.
        internal fun nearExpiredHlsSegment(positionMs: Long, defaultMs: Long): Boolean =
            positionMs in 0L..12_000L && defaultMs >= positionMs + 12_000L

        internal fun hlsRecoveryOffsetMs(currentMs: Long, refreshMs: Long, ageAtLoadMs: Long): Long {
            if (refreshMs <= 0L) return currentMs
            // Ignore bogus date tags / device clock skew. Allow time to fetch the next segment.
            val ageMs = ageAtLoadMs.takeIf { it in 0L..HLS_LIVE_MAX_OFFSET_MS } ?: 0L
            return (refreshMs.coerceAtMost(HLS_LIVE_MAX_OFFSET_MS) + ageMs + HLS_PLAYLIST_GRACE_MS)
                .coerceIn(currentMs, HLS_LIVE_MAX_OFFSET_MS)
        }

        internal const val LIVE_CATCH_UP_SPEED = 1.04f
        internal const val FLV_CATCH_UP_POLL_INTERVAL_MS = 1_000L
        internal const val FLV_CATCH_UP_ENTER_BUFFER_MS = 6_500L
        internal const val FLV_CATCH_UP_SETTLE_BUFFER_MS = 3_000L
        internal const val FLV_CATCH_UP_EMERGENCY_RESET_BUFFER_MS = 2_500L
        internal const val FLV_CATCH_UP_REQUIRED_CONSECUTIVE_SAMPLES = 3
        internal const val FLV_CATCH_UP_POST_REBUFFER_HOLD_MS = 5_000L
        internal const val STREAM_TELEMETRY_INITIAL_WARMUP_MS = 1_500L
        internal const val STREAM_TELEMETRY_INTERVAL_MS = 5_000L
        private val CATCH_UP_PLAYBACK_PARAMETERS = PlaybackParameters(LIVE_CATCH_UP_SPEED, 1.0f)
        internal const val STALL_AUTO_REFRESH_TIMEOUT_MS = 2_000L
        internal const val ACTIVE_REBUFFER_MIN_BYTES_THRESHOLD = 32 * 1024L
        internal const val HLS_PLAYLIST_GRACE_MS = 1_000L
        internal const val ACTIVE_REBUFFER_GRACE_EXTENSION_MS = 2_500L
        private const val ACTIVE_REBUFFER_TIMEOUT_MS = STALL_AUTO_REFRESH_TIMEOUT_MS + ACTIVE_REBUFFER_GRACE_EXTENSION_MS
        private const val FLV_REBUFFER_RECURRENCE_MS = 4_000L
        private const val FLV_BURST_WINDOW_MS = 20_000L
        private const val FLV_BURST_MIN_STALL_MS = 1_000L
        private const val FLV_BURST_CHECK_MS = 1_200L
        internal const val ACTIVE_NET_FROZEN_FRAME_TIMEOUT_MS = 3_500L
        internal const val IN_PLACE_RECOVERY_STALL_TIMEOUT_MS = 5_500L
        internal const val LIVE_PAUSE_RESYNC_THRESHOLD_MS = 4_500L
        internal const val STALE_CANDIDATE_SKIP_THRESHOLD_MS = 20_000L
        internal const val INITIAL_CONNECT_STALL_TIMEOUT_MS = 6_000L
        internal const val INITIAL_CONNECT_POLL_INTERVAL_MS = 1_000L
        internal const val INITIAL_CONNECT_MIN_PROGRESS_BYTES = 16 * 1024L
        internal const val INITIAL_CONNECT_PROGRESS_RECENCY_MS = 2_500L
        internal const val INITIAL_CONNECT_PROGRESS_GRACE_MS = 3_000L
        internal const val INITIAL_CONNECT_HLS_PLAYLIST_GRACE_MS = 2_000L
        internal const val INITIAL_CONNECT_MAX_TIMEOUT_MS = 12_000L
        internal const val STALL_WATCHDOG_POLL_INTERVAL_MS = 250L
        internal const val STALL_NOTICE_CLEAR_DELAY_MS = 2_500L
        internal const val SMOOTH_PLAYBACK_RESET_MS = 8_000L
        internal const val MAX_CONSECUTIVE_STALL_RECOVERIES = 5
        internal const val STALL_RECOVERY_NOTICE_TEXT = "检测到直播卡顿，正在自动刷新恢复..."
        internal const val REASON_OS_CGROUP_UNFREEZE = "os_cgroup_unfreeze"
        internal const val REASON_NETWORK_RESTORED = "network_restored"
        internal const val REASON_HOST_FOREGROUNDED = "host_foregrounded_recovery"
        internal const val REASON_TAP_DETACHED_STOPPED = "player_stopped"
        internal const val REASON_TAP_DETACHED_RELEASED = "player_released"
        internal const val REASON_TAP_DETACHED_ROOM_CHANGED = "room_changed"
        internal const val REASON_TAP_DETACHED_FORMAT_CHANGED = "format_changed"
        internal const val REASON_TAP_DETACHED_REPLACED = "tap_replaced"

        internal fun isHlsCandidate(candidate: StreamCandidateUrl): Boolean =
            candidate.format == StreamFormat.HLS ||
                candidate.url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)

        internal fun isHlsStream(stream: PlayableStream): Boolean =
            stream.format == StreamFormat.HLS ||
                stream.url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)

        internal fun isSameLiveRoom(
            current: PlayableStream?,
            room: LiveRoom,
            stream: PlayableStream
        ): Boolean {
            if (current == null || current.platform != room.platform) return false
            val c0 = current.roomId.trim()
            val c1 = current.realRoomId.trim()
            if (c0.isEmpty() && c1.isEmpty()) return false

            fun matchesCurrent(candidateId: String): Boolean {
                val id = candidateId.trim()
                return id.isNotEmpty() && (id == c0 || id == c1)
            }

            return matchesCurrent(room.roomId) ||
                matchesCurrent(room.realRoomId) ||
                matchesCurrent(stream.roomId) ||
                matchesCurrent(stream.realRoomId)
        }

        internal fun isSameLiveRoom(first: PlayableStream?, second: PlayableStream?): Boolean {
            if (first == null || second == null || first.platform != second.platform) return false
            val a0 = first.roomId.trim()
            val a1 = first.realRoomId.trim()
            val b0 = second.roomId.trim()
            val b1 = second.realRoomId.trim()
            return (a0.isNotEmpty() && (a0 == b0 || a0 == b1)) ||
                (a1.isNotEmpty() && (a1 == b0 || a1 == b1))
        }

        internal fun defaultMonotonicClockMs(): Long {
            val bootTimeMs = runCatching { SystemClock.elapsedRealtime() }.getOrDefault(0L)
            return if (bootTimeMs > 0L) bootTimeMs else (System.nanoTime() / 1_000_000L)
        }

        internal fun buildMedia3Metadata(
            meta: RoomMediaMetadata,
            stream: PlayableStream?
        ): MediaMetadata {
            val effectiveTitle = meta.title.ifBlank {
                stream?.let { "${it.platform.shortName} 直播间 #${it.roomId}" } ?: "流光直播"
            }
            val effectiveSubtitle = meta.subtitle.ifBlank {
                stream?.let { "${it.platform.displayName} · ${it.currentQuality.name}" } ?: ""
            }
            val builder = MediaMetadata.Builder()
                .setTitle(effectiveTitle)
                .setDisplayTitle(effectiveTitle)
                .setMediaType(MediaMetadata.MEDIA_TYPE_TV_CHANNEL)
            if (effectiveSubtitle.isNotEmpty()) {
                builder.setArtist(effectiveSubtitle)
                builder.setSubtitle(effectiveSubtitle)
            }
            meta.artworkUri?.takeIf { it.isNotBlank() }?.let { raw ->
                runCatching { raw.toUri() }.getOrNull()?.let { uri ->
                    builder.setArtworkUri(uri)
                }
            }
            return builder.build()
        }

        private fun matchingCandidateIndex(
            candidates: List<StreamCandidateUrl>,
            requested: String,
            line: StreamLine,
            format: StreamFormat
        ): Int {
            var first = -1
            var samePath = -1
            val base = requested.substringBefore('?')
            for ((i, candidate) in candidates.withIndex()) {
                if (candidate.format != format || candidate.line.id != line.id) continue
                if (candidate.url == requested) return i
                if (first < 0) first = i
                if (samePath < 0 && candidate.url.substringBefore('?') == base) samePath = i
            }
            return if (samePath >= 0) samePath else first
        }

        internal fun selectPreservedCandidateIndex(
            candidates: List<StreamCandidateUrl>,
            previousCandidate: StreamCandidateUrl?,
            targetStream: PlayableStream
        ): Int {
            if (candidates.size <= 1) return 0
            if (previousCandidate != null) {
                val sameLineAndFormat = matchingCandidateIndex(
                    candidates, previousCandidate.url, previousCandidate.line, previousCandidate.format
                )
                if (sameLineAndFormat >= 0) return sameLineAndFormat
                val sameLine = candidates.indexOfFirst { it.line.id == previousCandidate.line.id }
                if (sameLine >= 0) return sameLine
            }
            val streamLineIdx = candidates.indexOfFirst { it.line.id == targetStream.currentLine.id }
            return if (streamLineIdx >= 0) streamLineIdx else 0
        }

        internal fun selectNextCandidateIndexAfterStall(
            candidates: List<StreamCandidateUrl>,
            previousCandidate: StreamCandidateUrl?,
            previousIndex: Int
        ): Int {
            if (candidates.size <= 1) return 0
            if (previousCandidate == null) {
                return (previousIndex + 1).mod(candidates.size)
            }
            val exactIdx = candidates.indexOfFirst { it.url == previousCandidate.url }
            if (exactIdx >= 0) {
                return (exactIdx + 1) % candidates.size
            }
            val prevBaseUrl = previousCandidate.url.substringBefore('?')
            val baseIdx = candidates.indexOfFirst { it.url.substringBefore('?') == prevBaseUrl }
            if (baseIdx >= 0) {
                return (baseIdx + 1) % candidates.size
            }
            val lineIdx = candidates.indexOfFirst {
                it.line.id == previousCandidate.line.id && it.format == previousCandidate.format
            }
            if (lineIdx >= 0) {
                return (lineIdx + 1) % candidates.size
            }
            return 0
        }

        internal fun isNetworkOrIoPlaybackError(error: PlaybackException): Boolean {
            if (isDecoderPlaybackError(error)) return false
            if (error.errorCode in 2000..2999) return true
            var cause: Throwable? = error.cause
            var depth = 0
            while (cause != null && depth < 6) {
                if (cause is IOException) return true
                cause = cause.cause
                depth += 1
            }
            return false
        }

        internal fun isDecoderPlaybackError(error: PlaybackException): Boolean {
            if (error.errorCode in setOf(
                    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                    PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
                    PlaybackException.ERROR_CODE_DECODING_FAILED,
                    PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
                    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                    PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED
                )
            ) {
                return true
            }
            var cause: Throwable? = error.cause
            var depth = 0
            while (cause != null && depth < 6) {
                if (cause is MediaCodecRenderer.DecoderInitializationException ||
                    cause is MediaCodec.CodecException
                ) {
                    return true
                }
                cause = cause.cause
                depth += 1
            }
            return false
        }

        internal fun buildOrderedCandidates(stream: PlayableStream): List<StreamCandidateUrl> =
            usableFlvCandidates(stream, candidatesWithHeaders(stream))

        private fun candidatesWithHeaders(stream: PlayableStream): List<StreamCandidateUrl> {
            val seen = LinkedHashSet<String>()
            val list = ArrayList<StreamCandidateUrl>()

            fun mergeHeaders(candidateHeaders: Map<String, String>): Map<String, String> {
                val merged = LinkedHashMap<String, String>()
                merged["User-Agent"] = NetworkClientFactory.DESKTOP_CHROME_UA
                merged.putAll(stream.headers)
                merged.putAll(candidateHeaders)
                return merged
            }

            val primaryUrl = stream.url.trim()
            if (primaryUrl.isNotEmpty() && seen.add(primaryUrl)) {
                val primary = if (stream.format == StreamFormat.FLV) stream.candidateUrls.firstOrNull {
                    it.url.trim() == primaryUrl && it.format == stream.format && it.line == stream.currentLine
                } else null
                list.add(
                    StreamCandidateUrl(
                        line = stream.currentLine,
                        url = primaryUrl,
                        format = stream.format,
                        headers = mergeHeaders(primary?.headers.orEmpty()),
                        hasExternalDemuxedAudio = stream.hasExternalDemuxedAudio
                    )
                )
            }

            for (cand in stream.candidateUrls) {
                val trimmed = cand.url.trim()
                if (trimmed.isNotEmpty() && seen.add(trimmed)) {
                    list.add(cand.copy(url = trimmed, headers = mergeHeaders(cand.headers)))
                }
            }
            return list
        }

        private fun usableFlvCandidates(
            stream: PlayableStream,
            candidates: List<StreamCandidateUrl>
        ): List<StreamCandidateUrl> {
            if (candidates.size < 2 || candidates.none { it.format == StreamFormat.FLV }) return candidates
            val now = System.currentTimeMillis() / 1_000L
            val valid = candidates.filter { isHlsCandidate(it) || flvDeadline(stream, it.url) > now }
            // A fully expired FLV list still needs a source for one guarded renewal on open.
            return valid.ifEmpty { candidates.take(1) }
        }

        private fun formatPlaybackError(error: PlaybackException): String {
            if (BuildConfig.IS_TV && error.isUnsupportedFormat()) return UNSUPPORTED_VIDEO
            return when (error.errorCode) {
                PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
                PlaybackException.ERROR_CODE_DECODING_FAILED ->
                    "视频解码器异常 (${error.errorCodeName})"

                PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ->
                    "直播线路连接被拒绝或已过期 (${error.errorCodeName})"

                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
                    "网络连接超时，请检查网络或切换线路"

                else ->
                    "播放出错：${error.localizedMessage ?: error.errorCodeName}"
            }
        }
    }
}
