package io.github.kasuganobot.stream.player

import android.content.Context
import android.media.MediaCodec
import android.net.Uri
import android.view.SurfaceView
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
import io.github.kasuganobot.stream.core.model.DecodeMode
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.model.StreamCandidateUrl
import io.github.kasuganobot.stream.core.model.StreamFormat
import io.github.kasuganobot.stream.core.model.VideoAspectMode
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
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
 * - Instant [VideoAspectMode] switching and non-destructive [setSleepTimer] auto-pause
 */
@OptIn(UnstableApi::class)
class StreamPlayerController(
    context: Context,
    private val callFactory: Call.Factory = NetworkClientFactory.streamCallFactory
) {
    private val appContext: Context = context.applicationContext
    private val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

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

    private val _currentStream = MutableStateFlow<PlayableStream?>(null)
    val currentStream: StateFlow<PlayableStream?> = _currentStream.asStateFlow()

    private val _exoPlayer = MutableStateFlow<ExoPlayer?>(null)
    val exoPlayer: StateFlow<ExoPlayer?> = _exoPlayer.asStateFlow()

    val player: ExoPlayer?
        get() = _exoPlayer.value

    private var attachedSurfaceView: SurfaceView? = null
    private var activeCandidates: List<StreamCandidateUrl> = emptyList()
    private var activeCandidateIndex: Int = 0
    private var onRenewCallback: (suspend () -> PlayableStream?)? = null
    private var networkRenewAttempts: Int = 0
    private var hlsRenewalJob: Job? = null
    private var sleepTimerJob: Job? = null
    private var currentVolume: Float = 1.0f
    private var isMuted: Boolean = false
    private var released: Boolean = false

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _isPlaying.value = isPlaying
            if (isPlaying) {
                _playerError.value = null
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            _isBuffering.value = playbackState == Player.STATE_BUFFERING
            if (playbackState == Player.STATE_READY) {
                _playerError.value = null
                networkRenewAttempts = 0
            } else if (playbackState == Player.STATE_ENDED) {
                // Live stream unexpected EOF (e.g. HLS playlist ended or CDN disconnect): attempt renewal
                handleLiveStreamEnded()
            }
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width > 0 && videoSize.height > 0) {
                val par = if (videoSize.pixelWidthHeightRatio > 0f) videoSize.pixelWidthHeightRatio else 1f
                val effectiveWidth = (videoSize.width * par).toInt().coerceAtLeast(1)
                _videoSize.value = effectiveWidth to videoSize.height
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            handlePlaybackError(error)
        }
    }

    private val analyticsListener = object : AnalyticsListener {
        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long
        ) {
            _activeVideoDecoderName.value = decoderName
            _isSoftwareDecodingActive.value =
                AdaptiveDecodeCodecSelector.isSoftwareDecoderName(decoderName) ||
                    _decodeMode.value == DecodeMode.SOFTWARE_ONLY
        }
    }

    init {
        _exoPlayer.value = buildExoPlayer(_decodeMode.value)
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
        hlsRenewalJob?.cancel()
        hlsRenewalJob = null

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

        activeCandidates = buildOrderedCandidates(stream)
        activeCandidateIndex = 0
        prepareCurrentCandidate(stream)
    }

    fun play() {
        if (released) return
        val exo = ensurePlayer()
        if (exo.playbackState == Player.STATE_IDLE && _currentStream.value != null) {
            reload()
            return
        }
        exo.playWhenReady = true
        exo.play()
    }

    fun pause() {
        _exoPlayer.value?.let { exo ->
            exo.playWhenReady = false
            exo.pause()
        }
        _isPlaying.value = false
    }

    fun togglePlayPause() {
        val exo = _exoPlayer.value ?: return
        if (exo.isPlaying || exo.playWhenReady) {
            pause()
        } else {
            play()
        }
    }

    fun reload() {
        if (released) return
        val stream = _currentStream.value ?: return
        val renewer = onRenewCallback
        if (renewer != null) {
            _isBuffering.value = true
            _playerError.value = null
            controllerScope.launch {
                val fresh = withContext(Dispatchers.IO) {
                    runCatching { renewer.invoke() }.getOrNull()
                }
                playStream(fresh ?: stream, renewer)
            }
        } else {
            playStream(stream, null)
        }
    }

    fun stop() {
        hlsRenewalJob?.cancel()
        hlsRenewalJob = null
        _exoPlayer.value?.let { exo ->
            exo.stop()
            exo.clearMediaItems()
        }
        _isPlaying.value = false
        _isBuffering.value = false
        _activeVideoDecoderName.value = ""
    }

    /**
     * Switches between [DecodeMode.HARDWARE_DEFAULT] and [DecodeMode.SOFTWARE_ONLY] at runtime,
     * rebuilding the renderer pipeline and seamlessly resuming the active stream.
     */
    fun setDecodeMode(mode: DecodeMode) {
        if (released) return
        preferredDecodeMode = mode
        if (_decodeMode.value == mode && _exoPlayer.value != null) return

        _decodeMode.value = mode
        codecSelector.mode = mode
        _activeVideoDecoderName.value = ""
        _isSoftwareDecodingActive.value = mode == DecodeMode.SOFTWARE_ONLY
        _playerError.value = null

        rebuildPlayerPreservingSurface(mode)
        val stream = _currentStream.value
        if (stream != null) {
            prepareCurrentCandidate(stream)
        }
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

    internal fun bindSurfaceView(surfaceView: SurfaceView) {
        attachedSurfaceView = surfaceView
        _exoPlayer.value?.setVideoSurfaceView(surfaceView)
    }

    internal fun unbindSurfaceView(surfaceView: SurfaceView) {
        if (attachedSurfaceView === surfaceView) {
            attachedSurfaceView = null
        }
        _exoPlayer.value?.clearVideoSurfaceView(surfaceView)
    }

    fun release() {
        if (released) return
        released = true
        hlsRenewalJob?.cancel()
        sleepTimerJob?.cancel()
        controllerScope.cancel()
        val old = _exoPlayer.value
        _exoPlayer.value = null
        attachedSurfaceView?.let { old?.clearVideoSurfaceView(it) }
        attachedSurfaceView = null
        old?.removeListener(playerListener)
        old?.removeAnalyticsListener(analyticsListener)
        old?.release()
        _isPlaying.value = false
        _isBuffering.value = false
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
                attachedSurfaceView?.let { exo.setVideoSurfaceView(it) }
            }
    }

    private fun rebuildPlayerPreservingSurface(mode: DecodeMode): ExoPlayer {
        val surface = attachedSurfaceView
        val old = _exoPlayer.value
        if (old != null) {
            old.removeListener(playerListener)
            old.removeAnalyticsListener(analyticsListener)
            surface?.let { old.clearVideoSurfaceView(it) }
            old.release()
        }
        val fresh = buildExoPlayer(mode)
        _exoPlayer.value = fresh
        return fresh
    }

    private fun prepareCurrentCandidate(baseStream: PlayableStream) {
        val candidate = activeCandidates.getOrNull(activeCandidateIndex) ?: return
        val exo = ensurePlayer()
        _isBuffering.value = true
        _playerError.value = null

        val mediaSource = createMediaSourceForCandidate(baseStream, candidate)
        exo.setMediaSource(mediaSource)
        exo.prepare()
        exo.playWhenReady = true
    }

    private fun createMediaSourceForCandidate(
        baseStream: PlayableStream,
        candidate: StreamCandidateUrl
    ): MediaSource {
        val isHls = candidate.format == StreamFormat.HLS ||
            candidate.url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)

        return if (isHls) {
            scheduleHlsProactiveRenewalIfNeeded(baseStream)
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
            hlsRenewalJob?.cancel()
            hlsRenewalJob = null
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
            val flvDataSourceFactory = SeamlessFlvRenewalDataSource.Factory(
                callFactory = callFactory,
                initialStream = effectiveStream,
                onRenewStream = onRenewCallback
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

        val nowMs = System.currentTimeMillis()
        val delayMs = (expiresAtSec * 1000L - nowMs - 12_000L).coerceAtLeast(15_000L)
        hlsRenewalJob = controllerScope.launch {
            delay(delayMs)
            val fresh = withContext(Dispatchers.IO) {
                runCatching { renewer.invoke() }.getOrNull()
            } ?: return@launch
            if (!released && _currentStream.value?.roomId == stream.roomId) {
                _currentStream.value = fresh
                activeCandidates = buildOrderedCandidates(fresh)
                activeCandidateIndex = 0
                prepareCurrentCandidate(fresh)
            }
        }
    }

    private fun handlePlaybackError(error: PlaybackException) {
        if (released) return
        val stream = _currentStream.value

        // 1. Automatic Hardware -> Software decoder fallback!
        if (isDecoderPlaybackError(error) && _decodeMode.value == DecodeMode.HARDWARE_DEFAULT && stream != null) {
            _decodeMode.value = DecodeMode.SOFTWARE_ONLY
            codecSelector.mode = DecodeMode.SOFTWARE_ONLY
            _activeVideoDecoderName.value = ""
            _isSoftwareDecodingActive.value = true
            _playerError.value = null
            rebuildPlayerPreservingSurface(DecodeMode.SOFTWARE_ONLY)
            prepareCurrentCandidate(stream)
            return
        }

        // 2. Automatic CDN candidate failover (HTTP 403/404/network stall or format fallback FLV -> HLS)
        if (stream != null && activeCandidateIndex + 1 < activeCandidates.size) {
            activeCandidateIndex += 1
            prepareCurrentCandidate(stream)
            return
        }

        // 3. Automatic stream URL renewal via extractor callback
        val renewer = onRenewCallback
        if (stream != null && renewer != null && networkRenewAttempts < MAX_CONTROLLER_RENEW_ATTEMPTS) {
            networkRenewAttempts += 1
            _isBuffering.value = true
            controllerScope.launch {
                delay(400L * networkRenewAttempts)
                val fresh = withContext(Dispatchers.IO) {
                    runCatching { renewer.invoke() }.getOrNull()
                }
                if (fresh != null && !released) {
                    _currentStream.value = fresh
                    activeCandidates = buildOrderedCandidates(fresh)
                    activeCandidateIndex = 0
                    prepareCurrentCandidate(fresh)
                } else if (!released) {
                    _isBuffering.value = false
                    _isPlaying.value = false
                    _playerError.value = formatPlaybackError(error)
                }
            }
            return
        }

        _isBuffering.value = false
        _isPlaying.value = false
        _playerError.value = formatPlaybackError(error)
    }

    private fun handleLiveStreamEnded() {
        val stream = _currentStream.value ?: return
        val renewer = onRenewCallback ?: return
        if (networkRenewAttempts >= MAX_CONTROLLER_RENEW_ATTEMPTS) return
        networkRenewAttempts += 1
        controllerScope.launch {
            val fresh = withContext(Dispatchers.IO) {
                runCatching { renewer.invoke() }.getOrNull()
            } ?: return@launch
            if (!released) {
                _currentStream.value = fresh
                activeCandidates = buildOrderedCandidates(fresh)
                activeCandidateIndex = 0
                prepareCurrentCandidate(fresh)
            }
        }
    }

    companion object {
        private const val MAX_CONTROLLER_RENEW_ATTEMPTS = 2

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
