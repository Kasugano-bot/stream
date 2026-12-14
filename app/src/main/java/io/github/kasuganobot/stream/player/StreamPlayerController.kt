package io.github.kasuganobot.stream.player

import android.content.Context
import android.media.MediaCodec
import android.net.Uri
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.mediacodec.MediaCodecRenderer
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import io.github.kasuganobot.stream.core.log.AppLog
import io.github.kasuganobot.stream.core.model.DecodeMode
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.model.StreamCandidateUrl
import io.github.kasuganobot.stream.core.model.StreamFormat
import io.github.kasuganobot.stream.core.model.VideoAspectMode
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call

/**
 * Reactive Media3 live stream playback controller featuring:
 * - Hardware-default / Software-only decoder switching via [AdaptiveDecodeCodecSelector]
 * - Automatic Hardware -> Software decoder fallback on init/runtime codec exceptions
 * - Per-stream dynamic headers (`Referer`, `Origin`, `User-Agent`, `Cookie`) via [NetworkClientFactory.streamCallFactory]
 * - Multi-CDN `candidateUrls` automatic failover + Douyu 285s/290s seamless FLV tag splicing renewal
 * - Dual-mode 2,000 ms live stall detection (mid-playback buffering + silent frozen video frame) with auto-refresh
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
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L }
) {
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

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _isBuffering = MutableStateFlow(false)
    val isBuffering: StateFlow<Boolean> = _isBuffering.asStateFlow()

    private val _playerError = MutableStateFlow<String?>(null)
    val playerError: StateFlow<String?> = _playerError.asStateFlow()

    private val _videoSize = MutableStateFlow(0 to 0)
    val videoSize: StateFlow<Pair<Int, Int>> = _videoSize.asStateFlow()

    private var preferredDecodeMode: DecodeMode = DecodeMode.HARDWARE_DEFAULT
    private val _decodeMode = MutableStateFlow(DecodeMode.HARDWARE_DEFAULT)
    val decodeMode: StateFlow<DecodeMode> = _decodeMode.asStateFlow()

    private val _activeVideoDecoderName = MutableStateFlow("")
    val activeVideoDecoderName: StateFlow<String> = _activeVideoDecoderName.asStateFlow()

    private val _isSoftwareDecodingActive = MutableStateFlow(false)
    val isSoftwareDecodingActive: StateFlow<Boolean> = _isSoftwareDecodingActive.asStateFlow()

    private val _aspectMode = MutableStateFlow(VideoAspectMode.CONTAIN)
    val aspectMode: StateFlow<VideoAspectMode> = _aspectMode.asStateFlow()

    private val _sleepTimerRemainingSec = MutableStateFlow<Long?>(null)
    val sleepTimerRemainingSec: StateFlow<Long?> = _sleepTimerRemainingSec.asStateFlow()

    private val _autoRefreshOnStall = MutableStateFlow(true)
    val autoRefreshOnStall: StateFlow<Boolean> = _autoRefreshOnStall.asStateFlow()

    private val _stallRecoveryCount = MutableStateFlow(0)
    val stallRecoveryCount: StateFlow<Int> = _stallRecoveryCount.asStateFlow()

    private val _stallRecoveryNotice = MutableStateFlow<String?>(null)
    val stallRecoveryNotice: StateFlow<String?> = _stallRecoveryNotice.asStateFlow()

    private val _currentStream = MutableStateFlow<PlayableStream?>(null)
    val currentStream: StateFlow<PlayableStream?> = _currentStream.asStateFlow()

    private val _exoPlayer = MutableStateFlow<ExoPlayer?>(null)
    val exoPlayer: StateFlow<ExoPlayer?> = _exoPlayer.asStateFlow()

    val player: ExoPlayer?
        get() = _exoPlayer.value

    private val playbackGeneration = AtomicLong(0L)
    private var attachedTextureView: TextureView? = null
    private var activeCandidates: List<StreamCandidateUrl> = emptyList()
    private var activeCandidateIndex: Int = 0
    private var onRenewCallback: (suspend () -> PlayableStream?)? = null
    private var networkRenewAttempts: Int = 0
    private var pendingAsyncPlayJob: Job? = null
    private var hlsRenewalJob: Job? = null
    private var sleepTimerJob: Job? = null
    private var bufferingStallJob: Job? = null
    private var stallWatchdogJob: Job? = null
    private var activeBufferingTimeoutMs: Long = 0L
    private var userWantsPlay: Boolean = false
    private var currentPlaybackState: Int = Player.STATE_IDLE
    private var hasEnteredReadyForAttempt: Boolean = false
    private var readyEnteredAtMs: Long = -1L
    private val hasRenderedFirstFrameForAttempt = AtomicBoolean(false)
    internal val flvInPlaceRecoveryActive = AtomicBoolean(false)
    @Volatile
    private var lastVideoFrameAtMs: Long = 0L
    @Volatile
    private var smoothRenderStartedAtMs: Long = -1L
    private var consecutiveStallRecoveries: Int = 0
    private var stallWatchdogExhausted: Boolean = false
    private var stallRefreshInFlight: Boolean = false
    private var currentVolume: Float = 1.0f
    private var isMuted: Boolean = false
    private var released: Boolean = false

    private val videoFrameMetadataListener = VideoFrameMetadataListener { _, _, _, _ ->
        onVideoFrameRendered()
    }

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            val wasPlaying = _isPlaying.value
            _isPlaying.value = isPlaying
            if (isPlaying) {
                _playerError.value = null
                if (!wasPlaying) {
                    lastVideoFrameAtMs = clockMs()
                }
            } else {
                smoothRenderStartedAtMs = -1L
            }
            syncStallWatchdogState()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val prevState = currentPlaybackState
            currentPlaybackState = playbackState
            _isBuffering.value = playbackState == Player.STATE_BUFFERING
            when (playbackState) {
                Player.STATE_BUFFERING -> {
                    smoothRenderStartedAtMs = -1L
                    startBufferingStallTimer(forceRestart = prevState != Player.STATE_BUFFERING)
                }
                Player.STATE_READY -> {
                    if (!hasEnteredReadyForAttempt) {
                        readyEnteredAtMs = clockMs()
                    }
                    hasEnteredReadyForAttempt = true
                    bufferingStallJob?.cancel()
                    bufferingStallJob = null
                    activeBufferingTimeoutMs = 0L
                    _playerError.value = null
                    networkRenewAttempts = 0
                    if (prevState != Player.STATE_READY) {
                        lastVideoFrameAtMs = clockMs()
                    }
                }
                Player.STATE_ENDED -> {
                    bufferingStallJob?.cancel()
                    bufferingStallJob = null
                    activeBufferingTimeoutMs = 0L
                    smoothRenderStartedAtMs = -1L
                    // Live stream unexpected EOF (e.g. HLS playlist ended or CDN disconnect): attempt renewal
                    handleLiveStreamEnded()
                }
                Player.STATE_IDLE -> {
                    bufferingStallJob?.cancel()
                    bufferingStallJob = null
                    activeBufferingTimeoutMs = 0L
                    smoothRenderStartedAtMs = -1L
                }
            }
            syncStallWatchdogState()
        }

        override fun onRenderedFirstFrame() {
            onVideoFrameRendered()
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
            handlePlaybackError(error)
        }
    }

    private val analyticsListener = object : AnalyticsListener {
        override fun onRenderedFirstFrame(
            eventTime: AnalyticsListener.EventTime,
            output: Any,
            renderTimeMs: Long
        ) {
            onVideoFrameRendered()
        }

        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long
        ) {
            _activeVideoDecoderName.value = decoderName
            val isSoft = AdaptiveDecodeCodecSelector.isSoftwareDecoderName(decoderName) ||
                _decodeMode.value == DecodeMode.SOFTWARE_ONLY
            _isSoftwareDecodingActive.value = isSoft
            AppLog.i(
                "Player",
                "Video decoder initialized: $decoderName (mode=${_decodeMode.value}, software=$isSoft, initMs=$initializationDurationMs)"
            )
        }
    }

    /**
     * Records a decoded/rendered video frame timestamp for silent frozen-frame stall detection.
     * Allocation-free on steady-state 60/120fps playback and callable directly in unit tests.
     */
    internal fun onVideoFrameRendered() {
        if (released) return
        val now = clockMs()
        lastVideoFrameAtMs = now
        if (smoothRenderStartedAtMs < 0L) {
            smoothRenderStartedAtMs = now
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
     * Enables or disables automatic 2-second live stall detection & stream refresh recovery.
     */
    fun setAutoRefreshOnStall(enabled: Boolean) {
        _autoRefreshOnStall.value = enabled
        if (released) return
        if (!enabled) {
            if (stallRefreshInFlight) {
                playbackGeneration.incrementAndGet()
                pendingAsyncPlayJob?.cancel()
                pendingAsyncPlayJob = null
                stallRefreshInFlight = false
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
        onRenewStream: (suspend () -> PlayableStream?)? = null
    ) {
        if (released) return
        playbackGeneration.incrementAndGet()
        pendingAsyncPlayJob?.cancel()
        pendingAsyncPlayJob = null
        hlsRenewalJob?.cancel()
        hlsRenewalJob = null
        cancelStallWatchdogJobs()

        userWantsPlay = true
        stallRefreshInFlight = false
        stallWatchdogExhausted = false
        consecutiveStallRecoveries = 0
        readyEnteredAtMs = -1L
        flvInPlaceRecoveryActive.set(false)
        _stallRecoveryNotice.value = null
        _currentStream.value = stream
        onRenewCallback = onRenewStream
        networkRenewAttempts = 0
        _playerError.value = null
        _activeVideoDecoderName.value = ""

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
        activeCandidates = buildOrderedCandidates(stream)
        activeCandidateIndex = 0
        prepareCurrentCandidate(stream)
    }

    fun play() {
        if (released || _currentStream.value == null) return
        userWantsPlay = true
        stallWatchdogExhausted = false
        val exo = _exoPlayer.value
        if (exo == null || exo.playbackState == Player.STATE_IDLE) {
            reload()
            return
        }
        lastVideoFrameAtMs = clockMs()
        exo.playWhenReady = true
        exo.play()
        if (_isBuffering.value || currentPlaybackState == Player.STATE_BUFFERING) {
            startBufferingStallTimer(forceRestart = true)
        }
        syncStallWatchdogState()
    }

    fun pause() {
        userWantsPlay = false
        smoothRenderStartedAtMs = -1L
        if (stallRefreshInFlight) {
            playbackGeneration.incrementAndGet()
            pendingAsyncPlayJob?.cancel()
            pendingAsyncPlayJob = null
            stallRefreshInFlight = false
        }
        cancelStallWatchdogJobs()
        _stallRecoveryNotice.value = null
        _exoPlayer.value?.let { exo ->
            exo.playWhenReady = false
            exo.pause()
        }
        _isPlaying.value = false
    }

    fun togglePlayPause() {
        if (released || _currentStream.value == null) return
        val exo = _exoPlayer.value
        if (exo != null && (exo.isPlaying || exo.playWhenReady)) {
            pause()
        } else {
            play()
        }
    }

    fun reload() {
        if (released) return
        val stream = _currentStream.value ?: return
        userWantsPlay = true
        stallRefreshInFlight = false
        stallWatchdogExhausted = false
        consecutiveStallRecoveries = 0
        _stallRecoveryNotice.value = null
        cancelStallWatchdogJobs()
        val renewer = onRenewCallback
        if (renewer != null) {
            pendingAsyncPlayJob?.cancel()
            val gen = playbackGeneration.incrementAndGet()
            _isBuffering.value = true
            _playerError.value = null
            pendingAsyncPlayJob = controllerScope.launch {
                val fresh = withContext(ioDispatcher) {
                    runCatching { renewer.invoke() }.getOrNull()
                }
                if (released || playbackGeneration.get() != gen || !userWantsPlay) return@launch
                pendingAsyncPlayJob = null
                playStream(fresh ?: stream, renewer)
            }
        } else {
            playStream(stream, null)
        }
    }

    fun stop() {
        playbackGeneration.incrementAndGet()
        pendingAsyncPlayJob?.cancel()
        pendingAsyncPlayJob = null
        hlsRenewalJob?.cancel()
        hlsRenewalJob = null
        userWantsPlay = false
        stallRefreshInFlight = false
        stallWatchdogExhausted = false
        consecutiveStallRecoveries = 0
        currentPlaybackState = Player.STATE_IDLE
        hasEnteredReadyForAttempt = false
        readyEnteredAtMs = -1L
        hasRenderedFirstFrameForAttempt.set(false)
        flvInPlaceRecoveryActive.set(false)
        smoothRenderStartedAtMs = -1L
        cancelStallWatchdogJobs()
        _stallRecoveryNotice.value = null

        _currentStream.value = null
        activeCandidates = emptyList()
        activeCandidateIndex = 0
        onRenewCallback = null
        networkRenewAttempts = 0
        _playerError.value = null
        _isPlaying.value = false
        _isBuffering.value = false
        _activeVideoDecoderName.value = ""
        _videoSize.value = 0 to 0

        val old = _exoPlayer.value
        _exoPlayer.value = null
        if (old != null) {
            AppLog.i("Player", "Stopping and releasing ExoPlayer instance")
            old.removeListener(playerListener)
            old.removeAnalyticsListener(analyticsListener)
            old.clearVideoFrameMetadataListener(videoFrameMetadataListener)
            old.playWhenReady = false
            old.stop()
            old.clearMediaItems()
            attachedTextureView?.let { old.clearVideoTextureView(it) }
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

    fun toggleDecodeMode() {
        val next = when (_decodeMode.value) {
            DecodeMode.HARDWARE_DEFAULT -> DecodeMode.SOFTWARE_ONLY
            DecodeMode.SOFTWARE_ONLY -> DecodeMode.HARDWARE_DEFAULT
        }
        setDecodeMode(next)
    }

    /**
     * Applies [VideoAspectMode] instantaneously without rebuffering or restarting the stream.
     */
    fun setAspectMode(mode: VideoAspectMode) {
        _aspectMode.value = mode
    }

    fun setVolume(volume: Float) {
        currentVolume = volume.coerceIn(0f, 1f)
        if (!isMuted) {
            _exoPlayer.value?.volume = currentVolume
        }
    }

    fun setMuted(muted: Boolean) {
        isMuted = muted
        _exoPlayer.value?.volume = if (muted) 0f else currentVolume
    }

    /**
     * Starts or updates a graceful sleep countdown timer.
     * Passing `minutes <= 0` cancels the timer. On reaching zero, playback pauses cleanly
     * without terminating the app or releasing user context.
     */
    fun setSleepTimer(minutes: Int) {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        if (minutes <= 0) {
            _sleepTimerRemainingSec.value = null
            return
        }

        val totalSeconds = minutes * 60L
        _sleepTimerRemainingSec.value = totalSeconds
        val endNano = System.nanoTime() + totalSeconds * 1_000_000_000L

        sleepTimerJob = controllerScope.launch {
            while (isActive) {
                delay(1_000L)
                val remainingNs = endNano - System.nanoTime()
                val remainingSec = ((remainingNs + 999_999_999L) / 1_000_000_000L).coerceAtLeast(0L)
                if (remainingSec <= 0L) {
                    _sleepTimerRemainingSec.value = null
                    pause()
                    break
                } else {
                    _sleepTimerRemainingSec.value = remainingSec
                }
            }
        }
    }

    fun cancelSleepTimer() = setSleepTimer(0)

    internal fun bindTextureView(textureView: TextureView) {
        if (attachedTextureView != null && attachedTextureView !== textureView) {
            _exoPlayer.value?.clearVideoTextureView(attachedTextureView)
        }
        attachedTextureView = textureView
        _exoPlayer.value?.setVideoTextureView(textureView)
    }

    internal fun unbindTextureView(textureView: TextureView) {
        if (attachedTextureView === textureView) {
            attachedTextureView = null
        }
        _exoPlayer.value?.clearVideoTextureView(textureView)
    }

    fun release() {
        if (released) return
        released = true
        userWantsPlay = false
        stallRefreshInFlight = false
        stallWatchdogExhausted = false
        consecutiveStallRecoveries = 0
        currentPlaybackState = Player.STATE_IDLE
        hasEnteredReadyForAttempt = false
        readyEnteredAtMs = -1L
        hasRenderedFirstFrameForAttempt.set(false)
        flvInPlaceRecoveryActive.set(false)
        smoothRenderStartedAtMs = -1L
        playbackGeneration.incrementAndGet()
        pendingAsyncPlayJob?.cancel()
        pendingAsyncPlayJob = null
        hlsRenewalJob?.cancel()
        hlsRenewalJob = null
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        cancelStallWatchdogJobs()
        _stallRecoveryNotice.value = null
        controllerScope.cancel()
        _currentStream.value = null
        activeCandidates = emptyList()
        activeCandidateIndex = 0
        onRenewCallback = null
        networkRenewAttempts = 0
        _playerError.value = null
        val old = _exoPlayer.value
        _exoPlayer.value = null
        if (old != null) {
            old.removeListener(playerListener)
            old.removeAnalyticsListener(analyticsListener)
            old.clearVideoFrameMetadataListener(videoFrameMetadataListener)
            old.playWhenReady = false
            old.stop()
            old.clearMediaItems()
            attachedTextureView?.let { old.clearVideoTextureView(it) }
            old.release()
        }
        attachedTextureView = null
        _isPlaying.value = false
        _isBuffering.value = false
        _activeVideoDecoderName.value = ""
    }

    private fun ensurePlayer(): ExoPlayer {
        val existing = _exoPlayer.value
        if (existing != null) return existing
        val created = buildExoPlayer(_decodeMode.value)
        _exoPlayer.value = created
        return created
    }

    private fun buildExoPlayer(mode: DecodeMode): ExoPlayer {
        codecSelector.mode = mode
        exoPlayerFactory?.let { factory ->
            return factory(mode).also { exo ->
                exo.volume = if (isMuted) 0f else currentVolume
                exo.addListener(playerListener)
                exo.addAnalyticsListener(analyticsListener)
                exo.setVideoFrameMetadataListener(videoFrameMetadataListener)
                attachedTextureView?.let { exo.setVideoTextureView(it) }
            }
        }
        val renderersFactory = DefaultRenderersFactory(appContext)
            .setMediaCodecSelector(codecSelector)
            .setEnableDecoderFallback(true)

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 2_500,
                /* maxBufferMs = */ 15_000,
                /* bufferForPlaybackMs = */ 800,
                /* bufferForPlaybackAfterRebufferMs = */ 1_500
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        return ExoPlayer.Builder(appContext, renderersFactory)
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
            .also { exo ->
                exo.volume = if (isMuted) 0f else currentVolume
                exo.addListener(playerListener)
                exo.addAnalyticsListener(analyticsListener)
                exo.setVideoFrameMetadataListener(videoFrameMetadataListener)
                attachedTextureView?.let { exo.setVideoTextureView(it) }
            }
    }

    private fun rebuildPlayerPreservingSurface(mode: DecodeMode): ExoPlayer {
        val textureView = attachedTextureView
        val old = _exoPlayer.value
        if (old != null) {
            old.removeListener(playerListener)
            old.removeAnalyticsListener(analyticsListener)
            old.clearVideoFrameMetadataListener(videoFrameMetadataListener)
            textureView?.let { old.clearVideoTextureView(it) }
            old.release()
        }
        val fresh = buildExoPlayer(mode)
        _exoPlayer.value = fresh
        return fresh
    }

    private fun prepareCurrentCandidate(baseStream: PlayableStream) {
        val candidate = activeCandidates.getOrNull(activeCandidateIndex) ?: return
        val exo = ensurePlayer()
        stallRefreshInFlight = false
        hasEnteredReadyForAttempt = false
        readyEnteredAtMs = -1L
        hasRenderedFirstFrameForAttempt.set(false)
        flvInPlaceRecoveryActive.set(false)
        smoothRenderStartedAtMs = -1L
        lastVideoFrameAtMs = clockMs()
        currentPlaybackState = Player.STATE_BUFFERING
        _isBuffering.value = true
        _playerError.value = null
        stallWatchdogJob?.cancel()
        stallWatchdogJob = null

        val mediaSource = createMediaSourceForCandidate(baseStream, candidate)
        exo.setMediaSource(mediaSource)
        exo.prepare()
        exo.playWhenReady = userWantsPlay
        startBufferingStallTimer(forceRestart = true)
    }

    private fun shouldRunStallWatchdog(): Boolean {
        return !released &&
            userWantsPlay &&
            _autoRefreshOnStall.value &&
            _currentStream.value != null &&
            !stallWatchdogExhausted &&
            !stallRefreshInFlight
    }

    private fun shouldRunFrameWatchdogLoop(): Boolean {
        return shouldRunStallWatchdog() &&
            currentPlaybackState == Player.STATE_READY &&
            !_isBuffering.value &&
            _isPlaying.value &&
            hasRenderedFirstFrameForAttempt.get() &&
            (_videoSize.value.first > 0 || _stallRecoveryNotice.value != null || consecutiveStallRecoveries > 0)
    }

    private fun cancelStallWatchdogJobs() {
        bufferingStallJob?.cancel()
        bufferingStallJob = null
        activeBufferingTimeoutMs = 0L
        stallWatchdogJob?.cancel()
        stallWatchdogJob = null
    }

    private fun currentMidPlaybackStallTimeoutMs(): Long =
        if (flvInPlaceRecoveryActive.get()) IN_PLACE_RECOVERY_STALL_TIMEOUT_MS else STALL_AUTO_REFRESH_TIMEOUT_MS

    private fun startBufferingStallTimer(forceRestart: Boolean) {
        if (!shouldRunStallWatchdog()) {
            bufferingStallJob?.cancel()
            bufferingStallJob = null
            activeBufferingTimeoutMs = 0L
            return
        }
        val isMidPlayback = hasEnteredReadyForAttempt || hasRenderedFirstFrameForAttempt.get()
        val initialTimeoutMs = if (isMidPlayback) {
            currentMidPlaybackStallTimeoutMs()
        } else {
            INITIAL_CONNECT_STALL_TIMEOUT_MS
        }
        val reason = if (isMidPlayback) {
            REASON_BUFFERING_STALL
        } else {
            REASON_INITIAL_CONNECT_STALL
        }
        if (!forceRestart && bufferingStallJob?.isActive == true && activeBufferingTimeoutMs == initialTimeoutMs) {
            return
        }
        bufferingStallJob?.cancel()
        activeBufferingTimeoutMs = initialTimeoutMs
        val startedAtMs = clockMs()
        val gen = playbackGeneration.get()
        bufferingStallJob = controllerScope.launch {
            var targetTimeoutMs = initialTimeoutMs
            var waitedMs = 0L
            while (waitedMs < targetTimeoutMs) {
                delay(targetTimeoutMs - waitedMs)
                if (released || playbackGeneration.get() != gen) return@launch
                if (!shouldRunStallWatchdog()) return@launch
                val stillBuffering = _isBuffering.value || currentPlaybackState == Player.STATE_BUFFERING
                if (!stillBuffering) return@launch
                waitedMs = (clockMs() - startedAtMs).coerceAtLeast(targetTimeoutMs)
                if (isMidPlayback) {
                    targetTimeoutMs = maxOf(targetTimeoutMs, currentMidPlaybackStallTimeoutMs())
                    activeBufferingTimeoutMs = targetTimeoutMs
                }
            }
            val stillBuffering = _isBuffering.value || currentPlaybackState == Player.STATE_BUFFERING
            if (stillBuffering && clockMs() - startedAtMs >= targetTimeoutMs) {
                triggerStallAutoRefresh(reason)
            }
        }
    }

    private fun syncStallWatchdogState() {
        if (!shouldRunFrameWatchdogLoop()) {
            stallWatchdogJob?.cancel()
            stallWatchdogJob = null
            return
        }
        if (stallWatchdogJob?.isActive == true) return

        val gen = playbackGeneration.get()
        stallWatchdogJob = controllerScope.launch {
            while (isActive && playbackGeneration.get() == gen && shouldRunFrameWatchdogLoop()) {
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

                val effectiveStallTimeoutMs = currentMidPlaybackStallTimeoutMs()
                if (_videoSize.value.first > 0 && sinceLastFrameMs >= effectiveStallTimeoutMs) {
                    triggerStallAutoRefresh(REASON_FROZEN_FRAME_STALL)
                    break
                }

                if (!shouldRunFrameWatchdogLoop()) break

                val remainingToStallMs = effectiveStallTimeoutMs - sinceLastFrameMs
                val nextDelayMs = if (_videoSize.value.first > 0 &&
                    remainingToStallMs in 1L until STALL_WATCHDOG_POLL_INTERVAL_MS
                ) {
                    remainingToStallMs
                } else {
                    STALL_WATCHDOG_POLL_INTERVAL_MS
                }
                delay(nextDelayMs)
            }
        }
    }

    private fun triggerStallAutoRefresh(reason: String) {
        if (!shouldRunStallWatchdog()) return
        val stream = _currentStream.value ?: return

        if (consecutiveStallRecoveries >= MAX_CONSECUTIVE_STALL_RECOVERIES) {
            stallWatchdogExhausted = true
            cancelStallWatchdogJobs()
            _stallRecoveryNotice.value = null
            _isBuffering.value = false
            _isPlaying.value = false
            currentPlaybackState = Player.STATE_IDLE
            _exoPlayer.value?.let { exo ->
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

        hasEnteredReadyForAttempt = false
        readyEnteredAtMs = -1L
        hasRenderedFirstFrameForAttempt.set(false)
        flvInPlaceRecoveryActive.set(false)
        smoothRenderStartedAtMs = -1L
        lastVideoFrameAtMs = clockMs()

        val gen = playbackGeneration.incrementAndGet()
        pendingAsyncPlayJob?.cancel()
        pendingAsyncPlayJob = null
        hlsRenewalJob?.cancel()
        hlsRenewalJob = null
        cancelStallWatchdogJobs()

        val renewer = onRenewCallback
        if (renewer != null) {
            stallRefreshInFlight = true
            _isBuffering.value = true
            _playerError.value = null
            pendingAsyncPlayJob = controllerScope.launch {
                try {
                    val fresh = withContext(ioDispatcher) {
                        runCatching { renewer.invoke() }.getOrNull()
                    }
                    if (released || playbackGeneration.get() != gen || !userWantsPlay || !_autoRefreshOnStall.value) {
                        return@launch
                    }
                    pendingAsyncPlayJob = null
                    val targetStream = fresh ?: stream
                    _currentStream.value = targetStream
                    val ordered = buildOrderedCandidates(targetStream)
                    activeCandidates = ordered
                    activeCandidateIndex = selectNextCandidateIndexAfterStall(
                        candidates = ordered,
                        previousCandidate = previousCandidate,
                        previousIndex = previousCandidateIndex
                    )
                    stallRefreshInFlight = false
                    prepareCurrentCandidate(targetStream)
                } finally {
                    if (playbackGeneration.get() == gen) {
                        stallRefreshInFlight = false
                    }
                }
            }
        } else {
            if (activeCandidates.isEmpty()) {
                activeCandidates = buildOrderedCandidates(stream)
            }
            activeCandidateIndex = if (activeCandidates.size > 1) {
                (previousCandidateIndex + 1) % activeCandidates.size
            } else {
                0
            }
            prepareCurrentCandidate(stream)
        }
    }

    private fun createMediaSourceForCandidate(
        baseStream: PlayableStream,
        candidate: StreamCandidateUrl
    ): MediaSource {
        val isHls = candidate.format == StreamFormat.HLS ||
            candidate.url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)

        if (isHls) {
            scheduleHlsProactiveRenewalIfNeeded(baseStream)
        } else {
            hlsRenewalJob?.cancel()
            hlsRenewalJob = null
        }

        mediaSourceBuilder?.let { customBuilder ->
            return customBuilder(baseStream, candidate)
        }

        return if (isHls) {
            val userAgent = candidate.headers["User-Agent"]
                ?: baseStream.headers["User-Agent"]
                ?: NetworkClientFactory.DESKTOP_CHROME_UA
            val okHttpFactory = OkHttpDataSource.Factory(callFactory)
                .setUserAgent(userAgent)
                .setDefaultRequestProperties(candidate.headers)
            val mediaItem = MediaItem.Builder()
                .setUri(Uri.parse(candidate.url))
                .setMimeType(MimeTypes.APPLICATION_M3U8)
                .build()
            HlsMediaSource.Factory(okHttpFactory)
                .setAllowChunklessPreparation(true)
                .createMediaSource(mediaItem)
        } else {
            val remainingFlvCandidates = activeCandidates
                .drop(activeCandidateIndex)
                .filter {
                    it.format == StreamFormat.FLV &&
                        !it.url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)
                }
            val effectiveStream = baseStream.copy(
                url = candidate.url,
                headers = candidate.headers,
                format = StreamFormat.FLV,
                candidateUrls = remainingFlvCandidates
            )
            val gen = playbackGeneration.get()
            val guardedRenewer: (suspend () -> PlayableStream?)? = onRenewCallback?.let { cb ->
                {
                    if (released || playbackGeneration.get() != gen) {
                        null
                    } else {
                        cb.invoke()?.takeIf { !released && playbackGeneration.get() == gen }
                    }
                }
            }
            val flvDataSourceFactory = SeamlessFlvRenewalDataSource.Factory(
                callFactory = callFactory,
                initialStream = effectiveStream,
                onRenewStream = guardedRenewer,
                inPlaceRecoveryActive = flvInPlaceRecoveryActive
            )
            val mediaItem = MediaItem.Builder()
                .setUri(Uri.parse(candidate.url))
                .build()
            ProgressiveMediaSource.Factory(flvDataSourceFactory)
                .createMediaSource(mediaItem)
        }
    }

    private fun scheduleHlsProactiveRenewalIfNeeded(stream: PlayableStream) {
        hlsRenewalJob?.cancel()
        hlsRenewalJob = null
        val expiresAtSec = stream.expiresAtEpochSec ?: return
        val renewer = onRenewCallback ?: return

        val gen = playbackGeneration.get()
        val nowMs = System.currentTimeMillis()
        val delayMs = (expiresAtSec * 1000L - nowMs - 12_000L).coerceAtLeast(15_000L)
        hlsRenewalJob = controllerScope.launch {
            delay(delayMs)
            if (released || playbackGeneration.get() != gen) return@launch
            val fresh = withContext(ioDispatcher) {
                runCatching { renewer.invoke() }.getOrNull()
            } ?: return@launch
            if (released || playbackGeneration.get() != gen) return@launch
            if (_currentStream.value?.roomId == stream.roomId) {
                _currentStream.value = fresh
                activeCandidates = buildOrderedCandidates(fresh)
                activeCandidateIndex = 0
                prepareCurrentCandidate(fresh)
            }
        }
    }

    private fun handlePlaybackError(error: PlaybackException) {
        if (released) return
        val stream = _currentStream.value ?: return

        // 1. Automatic Hardware -> Software decoder fallback!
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

        val playedHealthilyLongEnough = hasEnteredReadyForAttempt &&
            readyEnteredAtMs >= 0L &&
            (clockMs() - readyEnteredAtMs) > STALE_CANDIDATE_SKIP_THRESHOLD_MS
        val skipStaleCandidates = playedHealthilyLongEnough && onRenewCallback != null

        // 2. Automatic CDN candidate failover (skip stale cached candidates if active stream already played > 20s)
        if (!skipStaleCandidates && activeCandidateIndex + 1 < activeCandidates.size) {
            activeCandidateIndex += 1
            prepareCurrentCandidate(stream)
            return
        }

        // 3. Automatic stream URL renewal via extractor callback
        val renewer = onRenewCallback
        if (renewer != null && networkRenewAttempts < MAX_CONTROLLER_RENEW_ATTEMPTS) {
            networkRenewAttempts += 1
            _isBuffering.value = true
            cancelStallWatchdogJobs()
            pendingAsyncPlayJob?.cancel()
            val gen = playbackGeneration.get()
            val attempt = networkRenewAttempts
            pendingAsyncPlayJob = controllerScope.launch {
                delay(400L * attempt)
                if (released || playbackGeneration.get() != gen) return@launch
                val fresh = withContext(ioDispatcher) {
                    runCatching { renewer.invoke() }.getOrNull()
                }
                if (released || playbackGeneration.get() != gen) return@launch
                pendingAsyncPlayJob = null
                if (fresh != null) {
                    _currentStream.value = fresh
                    activeCandidates = buildOrderedCandidates(fresh)
                    activeCandidateIndex = 0
                    prepareCurrentCandidate(fresh)
                } else {
                    currentPlaybackState = Player.STATE_IDLE
                    cancelStallWatchdogJobs()
                    _stallRecoveryNotice.value = null
                    _isBuffering.value = false
                    _isPlaying.value = false
                    _playerError.value = formatPlaybackError(error)
                }
            }
            return
        }

        currentPlaybackState = Player.STATE_IDLE
        cancelStallWatchdogJobs()
        _stallRecoveryNotice.value = null
        _isBuffering.value = false
        _isPlaying.value = false
        _playerError.value = formatPlaybackError(error)
    }

    private fun handleLiveStreamEnded() {
        if (released) return
        val stream = _currentStream.value ?: return
        val renewer = onRenewCallback ?: return
        if (networkRenewAttempts >= MAX_CONTROLLER_RENEW_ATTEMPTS) return
        networkRenewAttempts += 1
        pendingAsyncPlayJob?.cancel()
        val gen = playbackGeneration.get()
        pendingAsyncPlayJob = controllerScope.launch {
            val fresh = withContext(ioDispatcher) {
                runCatching { renewer.invoke() }.getOrNull()
            }
            if (released || playbackGeneration.get() != gen) return@launch
            pendingAsyncPlayJob = null
            if (fresh != null && _currentStream.value?.roomId == stream.roomId) {
                _currentStream.value = fresh
                activeCandidates = buildOrderedCandidates(fresh)
                activeCandidateIndex = 0
                prepareCurrentCandidate(fresh)
            }
        }
    }

    companion object {
        private const val MAX_CONTROLLER_RENEW_ATTEMPTS = 2
        internal const val STALL_AUTO_REFRESH_TIMEOUT_MS = 2_000L
        internal const val IN_PLACE_RECOVERY_STALL_TIMEOUT_MS = 5_500L
        internal const val STALE_CANDIDATE_SKIP_THRESHOLD_MS = 20_000L
        internal const val INITIAL_CONNECT_STALL_TIMEOUT_MS = 6_000L
        internal const val STALL_WATCHDOG_POLL_INTERVAL_MS = 250L
        internal const val STALL_NOTICE_CLEAR_DELAY_MS = 2_500L
        internal const val SMOOTH_PLAYBACK_RESET_MS = 8_000L
        internal const val MAX_CONSECUTIVE_STALL_RECOVERIES = 5
        internal const val STALL_RECOVERY_NOTICE_TEXT = "检测到直播卡顿，正在自动刷新恢复..."
        private const val REASON_BUFFERING_STALL = "buffering_stall_2000ms"
        private const val REASON_INITIAL_CONNECT_STALL = "initial_connect_stall_6000ms"
        private const val REASON_FROZEN_FRAME_STALL = "frozen_frame_2000ms"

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

        internal fun buildOrderedCandidates(stream: PlayableStream): List<StreamCandidateUrl> {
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
                list.add(
                    StreamCandidateUrl(
                        line = stream.currentLine,
                        url = primaryUrl,
                        format = stream.format,
                        headers = mergeHeaders(emptyMap())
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

        private fun formatPlaybackError(error: PlaybackException): String {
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
