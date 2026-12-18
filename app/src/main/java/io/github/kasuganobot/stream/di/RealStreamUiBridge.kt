package io.github.kasuganobot.stream.di

import android.content.ComponentCallbacks2
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import android.net.Uri
import android.graphics.Rect
import android.os.SystemClock
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.ExoPlayer
import io.github.kasuganobot.stream.BuildConfig
import io.github.kasuganobot.stream.PureStreamApp
import io.github.kasuganobot.stream.core.log.AppLog
import io.github.kasuganobot.stream.core.model.AppPreferences
import io.github.kasuganobot.stream.core.model.BackupPreview
import io.github.kasuganobot.stream.core.model.DanmakuConfig
import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.DanmakuMessage
import io.github.kasuganobot.stream.core.model.DanmakuSendCapability
import io.github.kasuganobot.stream.core.model.DanmakuSendResult
import io.github.kasuganobot.stream.core.model.DecodeMode
import io.github.kasuganobot.stream.core.model.DirectRoomTarget
import io.github.kasuganobot.stream.core.model.LiveCategory
import io.github.kasuganobot.stream.core.model.LiveCategoryGroup
import io.github.kasuganobot.stream.core.model.FollowGroup
import io.github.kasuganobot.stream.core.model.FollowGroupEdit
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlatformAuthHealth
import io.github.kasuganobot.stream.core.model.PlatformAuthStatus
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.model.RecordedVideoItem
import io.github.kasuganobot.stream.core.model.RecordingState
import io.github.kasuganobot.stream.core.model.ReleaseUpdateInfo
import io.github.kasuganobot.stream.core.model.StreamLine
import io.github.kasuganobot.stream.core.model.StreamQuality
import io.github.kasuganobot.stream.core.model.VideoAspectMode
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.platform.DanmakuClient
import io.github.kasuganobot.stream.core.platform.DanmakuSendCapableClient
import io.github.kasuganobot.stream.core.platform.LivePlatformRegistry
import io.github.kasuganobot.stream.core.platform.RoomUnavailableException
import io.github.kasuganobot.stream.core.platform.QrLoginCapable
import io.github.kasuganobot.stream.core.platform.QrLoginSession
import io.github.kasuganobot.stream.core.platform.QrPollStatus
import io.github.kasuganobot.stream.danmaku.DanmakuFilter
import io.github.kasuganobot.stream.danmaku.DanmakuStage
import io.github.kasuganobot.stream.data.AppPreferencesRepository
import io.github.kasuganobot.stream.data.BackupManager
import io.github.kasuganobot.stream.data.UserLibraryRepository
import io.github.kasuganobot.stream.platform.bilibili.BilibiliExtractor
import io.github.kasuganobot.stream.platform.douyin.DouyinCookieHelper
import io.github.kasuganobot.stream.platform.douyin.DouyinExtractor
import io.github.kasuganobot.stream.platform.douyu.DouyuExtractor
import io.github.kasuganobot.stream.platform.huya.HuyaExtractor
import io.github.kasuganobot.stream.platform.kick.KickExtractor
import io.github.kasuganobot.stream.platform.kuaishou.KuaishouExtractor
import io.github.kasuganobot.stream.platform.twitch.TwitchExtractor
import io.github.kasuganobot.stream.player.LivePlaybackServiceController
import io.github.kasuganobot.stream.player.LiveVideoSurface
import io.github.kasuganobot.stream.player.StreamPlayerController
import io.github.kasuganobot.stream.player.diagnostics.MixedPower
import io.github.kasuganobot.stream.player.diagnostics.PlaybackMonitor
import io.github.kasuganobot.stream.player.diagnostics.Visibility
import io.github.kasuganobot.stream.player.diagnostics.advertisedFrameRate
import io.github.kasuganobot.stream.recorder.LiveStreamRecorder
import io.github.kasuganobot.stream.ui.DisplayRefreshPolicy
import io.github.kasuganobot.stream.ui.LiveRoomUiState
import io.github.kasuganobot.stream.ui.LiveStreamTelemetryUi
import io.github.kasuganobot.stream.ui.StreamUiBridge
import io.github.kasuganobot.stream.ui.UiUpdateState
import io.github.kasuganobot.stream.ui.webview.DouyinSilentChatClient
import io.github.kasuganobot.stream.updater.GithubReleaseUpdater
import io.github.kasuganobot.stream.updater.UpdateDownloadState
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun retainPlaybackOnDestroy(
    changingConfiguration: Boolean, finishing: Boolean, inPiP: Boolean, serviceOwnsPlayback: Boolean
): Boolean = changingConfiguration || (!finishing && !inPiP && serviceOwnsPlayback)

internal fun playbackRefreshPolicy(
    highRefresh: Boolean, idle: Boolean, movingChat: Boolean, inPiP: Boolean, fps: Float, quality: String? = null
): DisplayRefreshPolicy {
    if (!highRefresh) return DisplayRefreshPolicy.SAVER_60HZ
    if (!idle || movingChat && !inPiP) return DisplayRefreshPolicy.HIGH_120HZ
    val cadence = fps.takeIf { it > 0f } ?: advertisedFrameRate(quality)?.toFloat() ?: 0f
    return if (cadence > 65f) DisplayRefreshPolicy.HIGH_120HZ else DisplayRefreshPolicy.ADAPTIVE_VIDEO_60HZ
}

class RealStreamUiBridge(
    context: Context
) : StreamUiBridge {

    private val appContext: Context = context.applicationContext

    // One application-lifetime receiver catches plug changes even in between rooms. If the
    // receiver is unavailable, skip the mixed estimate instead of bridging an unobserved charge.
    private val mixedPower: MixedPower? by lazy {
        val meter = MixedPower()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = meter.reset()
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        runCatching {
            ContextCompat.registerReceiver(appContext, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            meter
        }.getOrNull()
    }
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val prefsRepo = AppPreferencesRepository(appContext)
    val libraryRepo = UserLibraryRepository(appContext)
    val backupManager = BackupManager(prefsRepo, libraryRepo)
    val updater = GithubReleaseUpdater(appContext, NetworkClientFactory.apiClient)

    val bilibiliExtractor = BilibiliExtractor(prefsRepo, NetworkClientFactory.apiClient)
    val huyaExtractor = HuyaExtractor(prefsRepo, NetworkClientFactory.apiClient)
    val douyuExtractor = DouyuExtractor(prefsRepo, NetworkClientFactory.apiClient)
    val douyinExtractor = DouyinExtractor(prefsRepo, NetworkClientFactory.apiClient)
    val kuaishouExtractor = KuaishouExtractor(prefsRepo, NetworkClientFactory.apiClient)
    val twitchExtractor = TwitchExtractor(NetworkClientFactory.apiClient)
    val kickExtractor = KickExtractor(NetworkClientFactory.apiClient)

    val registry = LivePlatformRegistry(
        listOf(
            bilibiliExtractor,
            huyaExtractor,
            douyuExtractor,
            douyinExtractor,
            kuaishouExtractor,
            twitchExtractor,
            kickExtractor
        )
    )

    internal val sessionCoordinator = PlatformSessionCoordinator(
        authStore = prefsRepo,
        registry = registry,
        ioDispatcher = Dispatchers.IO,
        nowEpochMsProvider = { System.currentTimeMillis() },
        monotonicNowMsProvider = { monotonicNowMs() }
    )

    val playerController = StreamPlayerController(appContext, NetworkClientFactory.streamCallFactory)
    val streamRecorder = LiveStreamRecorder(
        context = appContext,
        callFactory = NetworkClientFactory.streamCallFactory,
        tapProvider = playerController
    )
    private val douyinSilentChatClient = DouyinSilentChatClient(
        appContext = appContext,
        scope = appScope
    )

    override val preferences: StateFlow<AppPreferences> = prefsRepo.preferencesFlow
    override val platformCookies: StateFlow<Map<Platform, String>> = prefsRepo.cookiesFlow
    override val platformAuthHealth: StateFlow<Map<Platform, PlatformAuthHealth>> = prefsRepo.authHealthFlow
    override val followedRooms: StateFlow<List<LiveRoom>> = libraryRepo.followedRooms
    override val followGroups: StateFlow<List<FollowGroup>> = libraryRepo.followGroups
    override val favoriteCategories: StateFlow<List<LiveCategory>> = libraryRepo.favoriteCategories
    override val watchHistory: StateFlow<List<LiveRoom>> = libraryRepo.watchHistory
    override val searchHistory: StateFlow<List<String>> = libraryRepo.searchHistory
    override val recordings: StateFlow<List<RecordedVideoItem>> = libraryRepo.recordings

    private val _liveRoomState = MutableStateFlow(
        LiveRoomUiState(decodeMode = prefsRepo.preferencesFlow.value.decodeMode)
    )
    override val liveRoomState: StateFlow<LiveRoomUiState> = _liveRoomState.asStateFlow()

    private val _liveChatMessages = MutableStateFlow<List<DanmakuMessage>>(emptyList())
    override val liveChatMessages: StateFlow<List<DanmakuMessage>> = _liveChatMessages.asStateFlow()

    private val _streamTelemetry = MutableStateFlow(LiveStreamTelemetryUi())
    override val streamTelemetry: StateFlow<LiveStreamTelemetryUi> = _streamTelemetry.asStateFlow()

    private val _isCinemaVideoOnly = MutableStateFlow(false)
    private val touchingWindow = MutableStateFlow(false)
    private val _isDanmakuActivelyAnimating = MutableStateFlow(false)
    private val _activeVideoFps = MutableStateFlow(0f)
    private var lastVideoQualityId: String? = null

    private val _videoBoundsInWindow = MutableStateFlow<Rect?>(null)
    override val videoBoundsInWindow: StateFlow<Rect?> = _videoBoundsInWindow.asStateFlow()

    private val _displayRefreshPolicy = MutableStateFlow(
        if (prefsRepo.preferencesFlow.value.highRefreshRate) {
            DisplayRefreshPolicy.HIGH_120HZ
        } else {
            DisplayRefreshPolicy.SAVER_60HZ
        }
    )
    override val displayRefreshPolicy: StateFlow<DisplayRefreshPolicy> = _displayRefreshPolicy.asStateFlow()

    private val danmakuConfigFlow: Flow<DanmakuConfig> =
        prefsRepo.preferencesFlow.map { it.danmakuConfig }.distinctUntilChanged()

    private val danmakuFiltersFlow = prefsRepo.preferencesFlow.map { it.danmakuFilters }.distinctUntilChanged()

    private val isInPiPFlow: Flow<Boolean> =
        _liveRoomState.map { it.isInPictureInPicture }.distinctUntilChanged()

    private val isDanmakuPausedFlow: Flow<Boolean> =
        _liveRoomState.map { !it.isPlaying }.distinctUntilChanged()

    val playbackServiceController = LivePlaybackServiceController(
        context = appContext,
        playerController = playerController,
        backgroundPlayFlow = prefsRepo.preferencesFlow.map { it.backgroundPlay }.distinctUntilChanged(),
        roomActiveFlow = _liveRoomState.map { it.room != null }.distinctUntilChanged(),
        initialBackgroundPlay = prefsRepo.preferencesFlow.value.backgroundPlay,
        initialRoomActive = false,
        onCloseRoom = { dismissLiveRoomFromSystem("media_notification_close") },
        scope = appScope
    )

    private val _danmakuBus = MutableSharedFlow<DanmakuMessage>(
        replay = 0,
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val incomingDanmakuFlow: Flow<DanmakuMessage> = _danmakuBus.asSharedFlow()

    // A delivered link is a one-shot action, including when the Activity is recreated.
    private val _externalRoomNavEvents = Channel<DirectRoomTarget>(Channel.CONFLATED)
    override val externalRoomNavigationEvents: Flow<DirectRoomTarget> = _externalRoomNavEvents.receiveAsFlow()

    override var roomClosedExternally = false
        private set

    private val _roomDismissedEvents = MutableSharedFlow<Unit>(
        replay = 0,
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val roomDismissedEvents: Flow<Unit> = _roomDismissedEvents.asSharedFlow()

    fun requestExternalRoomNavigation(platform: Platform, roomId: String) {
        val cleaned = roomId.trim()
        if (cleaned.isNotEmpty()) {
            _externalRoomNavEvents.trySend(DirectRoomTarget(platform, cleaned))
        }
    }

    private val _updateState = MutableStateFlow<UiUpdateState>(UiUpdateState.Idle)
    override val updateState: StateFlow<UiUpdateState> = _updateState.asStateFlow()

    internal var readWindowBrightness: (() -> Float)? = null

    @Volatile
    var onEnterPiP: (() -> Unit)? = null

    @Volatile
    var onLaunchIntent: ((android.content.Intent) -> Unit)? = null

    private val roomSessionTokenSeq = AtomicLong(0L)
    @Volatile
    private var activeRoomSessionToken: Long = 0L

    private val _isAppInForeground = MutableStateFlow(true)
    @Volatile
    private var danmakuSuspendedForPiP = false
    @Volatile
    private var danmakuSuspendedForBackground = false
    @Volatile
    private var autoPausedForBackground = false

    private val fallbackNanoOrigin = System.nanoTime()

    internal val feedCacheCoordinator = UiFeedCacheCoordinator(
        scope = appScope,
        ioDispatcher = Dispatchers.IO,
        clockMs = { monotonicNowMs() }
    )

    private val didRunStartupUpdateCheck = AtomicBoolean(false)
    @Volatile
    private var silentStartupUpdateCheckActive: Boolean = false
    private val didCompleteColdStartAuthInspect = AtomicBoolean(false)

    private var roomSessionJob: Job? = null
    private var foregroundAuthRecheckJob: Job? = null
    private var streamResolveJob: Job? = null
    private var danmakuSessionJob: Job? = null
    @Volatile
    private var activeDanmakuClient: DanmakuClient? = null
    @Volatile
    private var activeLocalDanmakuSink: ((DanmakuMessage) -> Unit)? = null
    private val selfDanmakuLock = Any()
    private val recentSelfDanmakuEchoes = ArrayDeque<Pair<String, Long>>(8)
    private val selfDanmakuIdGen = AtomicLong(-1L)
    private var persistedRecordingIds = HashSet<String>()

    private fun monotonicNowMs(): Long {
        val elapsed = try {
            SystemClock.elapsedRealtime()
        } catch (_: Throwable) {
            0L
        }
        return if (elapsed > 0L) {
            elapsed
        } else {
            ((System.nanoTime() - fallbackNanoOrigin) / 1_000_000L).coerceAtLeast(0L) + 1L
        }
    }

    private suspend inline fun <T> runCatchingSuspend(crossinline block: suspend () -> T): Result<T> {
        return try {
            Result.success(block())
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    private fun nextRoomSessionToken(): Long {
        val next = roomSessionTokenSeq.incrementAndGet()
        activeRoomSessionToken = next
        return next
    }

    override val videoAndDanmakuContent: @androidx.compose.runtime.Composable (Modifier) -> Unit = { modifier ->
        val danmakuConfig by danmakuConfigFlow.collectAsState(
            initial = preferences.value.danmakuConfig
        )
        val isDanmakuPaused by isDanmakuPausedFlow.collectAsState(
            initial = !_liveRoomState.value.isPlaying
        )
        val isInPiP by isInPiPFlow.collectAsState(
            initial = _liveRoomState.value.isInPictureInPicture
        )
        Box(modifier = modifier) {
            LiveVideoSurface(
                controller = playerController,
                modifier = Modifier.fillMaxSize()
            )
            // Drop already flying sprites on a rule change without touching the video surface.
            val filters by danmakuFiltersFlow.collectAsState(initial = preferences.value.danmakuFilters)
            if (!isInPiP) key(filters) {
                DanmakuStage(
                    messages = incomingDanmakuFlow,
                    config = danmakuConfig,
                    isPaused = isDanmakuPaused,
                    isVisible = !isInPiP,
                    onActiveStateChanged = { active -> setDanmakuActiveWork(active) },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }

    init {
        // Sync initial decode mode & stall auto-refresh setting from persisted user preferences
        playerController.setDecodeMode(prefsRepo.preferencesFlow.value.decodeMode)
        playerController.setAutoRefreshOnStall(prefsRepo.preferencesFlow.value.autoRefreshOnStall)

        appScope.launch {
            prefsRepo.preferencesFlow
                .map { it.autoRefreshOnStall }
                .distinctUntilChanged()
                .collect { enabled ->
                    playerController.setAutoRefreshOnStall(enabled)
                }
        }

        // Mirror player controller reactive state into LiveRoomUiState
        appScope.launch {
            playerController.isPlaying.collect { playing ->
                _liveRoomState.update { it.copy(isPlaying = playing) }
            }
        }
        appScope.launch {
            playerController.isBuffering.collect { buffering ->
                _liveRoomState.update { it.copy(isBuffering = buffering) }
            }
        }
        appScope.launch {
            playerController.playerError.collect { err ->
                _liveRoomState.update { it.copy(errorMessage = err) }
            }
        }
        appScope.launch {
            playerController.stallRecoveryNotice.collect { notice ->
                _liveRoomState.update { state ->
                    state.copy(stallRecoveryNotice = if (state.room != null) notice else null)
                }
            }
        }
        appScope.launch {
            playerController.videoSize.collect { size ->
                _liveRoomState.update { it.copy(videoSize = size) }
            }
        }
        appScope.launch {
            playerController.decodeMode.collect { mode ->
                _liveRoomState.update { it.copy(decodeMode = mode) }
            }
        }
        appScope.launch {
            playerController.activeVideoDecoderName.collect { codec ->
                _liveRoomState.update { it.copy(activeVideoDecoderName = codec) }
            }
        }
        appScope.launch {
            playerController.isSoftwareDecodingActive.collect { soft ->
                _liveRoomState.update { it.copy(isSoftwareDecodingActive = soft) }
            }
        }
        appScope.launch {
            playerController.aspectMode.collect { aspect ->
                _liveRoomState.update { it.copy(aspectMode = aspect) }
            }
        }
        appScope.launch {
            playerController.sleepTimerRemainingSec.collect { rem ->
                _liveRoomState.update { it.copy(sleepTimerRemainingSec = rem) }
            }
        }
        appScope.launch {
            playerController.streamTelemetry.collect { sample ->
                _streamTelemetry.value = LiveStreamTelemetryUi(
                    mediaBitrateBps = sample.mediaBitrateBps,
                    networkBytesPerSec = sample.networkBytesPerSec,
                    renderedFps = sample.renderedFps,
                    hasSample = sample.hasSample
                )
            }
        }
        appScope.launch {
            playerController.videoTrackDisabled.collect { disabled ->
                _liveRoomState.update { it.copy(videoTrackDisabled = disabled) }
            }
        }
        appScope.launch {
            playerController.currentStream.collect { activeStream ->
                if (activeStream != null) {
                    if (!activeStream.currentQuality.isAudioOnly) lastVideoQualityId = activeStream.currentQuality.id
                    _liveRoomState.update { state ->
                        if (state.room != null) state.copy(stream = activeStream) else state
                    }
                }
            }
        }

        // Observe active ExoPlayer video track frame rate for 120fps vs <=65fps LTPO step-down awareness
        appScope.launch {
            playerController.videoFrameRate.collect { fps ->
                if (fps > 0f) {
                    setActiveVideoFrameRate(fps)
                }
            }
        }
        appScope.launch {
            playerController.exoPlayer.collectLatest { exo ->
                if (exo == null) return@collectLatest
                updateSelectedTracks(exo.currentTracks)
                val listener = object : Player.Listener {
                    override fun onTracksChanged(tracks: Tracks) {
                        updateSelectedTracks(tracks)
                    }
                }
                exo.addListener(listener)
                try {
                    kotlinx.coroutines.awaitCancellation()
                } finally {
                    val _ = runCatching { exo.removeListener(listener) }
                }
            }
        }

        // Seamless 3-State Adaptive LTPO Refresh-Rate Controller:
        // - !highRefreshRate -> SAVER_60HZ immediately (0ms)
        // - cinema video-only && (!danmakuEnabled || !isDanmakuActivelyAnimating || isInPiP) && videoFps <= 65 -> debounce 3,500ms -> ADAPTIVE_VIDEO_60HZ
        // - otherwise (browsing UI, controls/sheet visible, >65fps stream, or flying danmaku) -> HIGH_120HZ immediately (0ms)
        appScope.launch {
            val prefRefreshAndDanmakuFlow = prefsRepo.preferencesFlow
                .map { it.highRefreshRate to it.danmakuConfig.enabled }
                .distinctUntilChanged()
            val inPiPFlow = _liveRoomState
                .map { it.isInPictureInPicture }
                .distinctUntilChanged()

            combine(
                prefRefreshAndDanmakuFlow,
                combine(_isCinemaVideoOnly, touchingWindow) { idle, touched -> idle && !touched }
                    .distinctUntilChanged(),
                _isDanmakuActivelyAnimating,
                inPiPFlow,
                combine(_activeVideoFps, playerController.currentStream) { fps, stream ->
                    fps to stream?.currentQuality?.name
                }.distinctUntilChanged()
            ) { (highRefreshEnabled, danmakuEnabled), isCinemaOnly, isDanmakuFlying, isInPiP, (videoFps, quality) ->
                playbackRefreshPolicy(
                    highRefreshEnabled, isCinemaOnly, danmakuEnabled && isDanmakuFlying, isInPiP, videoFps, quality
                )
            }
                .distinctUntilChanged()
                .collectLatest { targetPolicy ->
                    if (targetPolicy == DisplayRefreshPolicy.ADAPTIVE_VIDEO_60HZ &&
                        _displayRefreshPolicy.value != DisplayRefreshPolicy.ADAPTIVE_VIDEO_60HZ
                    ) {
                        delay(LTPO_STEP_DOWN_DEBOUNCE_MS)
                    }
                    if (_displayRefreshPolicy.value != targetPolicy) {
                        _displayRefreshPolicy.value = targetPolicy
                    }
                }
        }

        // Mirror recorder state and auto-persist completed recordings into UserLibraryRepository
        appScope.launch {
            streamRecorder.state.collect { recState ->
                _liveRoomState.update { it.copy(recordingState = recState) }
                if (recState is RecordingState.Saved && persistedRecordingIds.add(recState.item.id)) {
                    libraryRepo.addRecording(recState.item)
                }
            }
        }

        // Mirror GitHub Release updater state into UI contract
        appScope.launch {
            updater.state.collect { st ->
                if (silentStartupUpdateCheckActive &&
                    st !is UpdateDownloadState.Available &&
                    st !is UpdateDownloadState.Downloading &&
                    st !is UpdateDownloadState.ReadyToInstall
                ) {
                    return@collect
                }
                _updateState.value = when (st) {
                    is UpdateDownloadState.Idle -> UiUpdateState.Idle
                    is UpdateDownloadState.Checking -> UiUpdateState.Checking
                    is UpdateDownloadState.UpToDate -> UiUpdateState.UpToDate(st.version)
                    is UpdateDownloadState.Available -> UiUpdateState.Available(st.info)
                    is UpdateDownloadState.Downloading -> UiUpdateState.Downloading(
                        info = st.info,
                        bytesRead = st.bytesRead,
                        totalBytes = st.totalBytes,
                        progress = st.progress
                    )
                    is UpdateDownloadState.ReadyToInstall -> UiUpdateState.ReadyToInstall(
                        info = st.info,
                        apkFilePath = st.apkFile.absolutePath
                    )
                    is UpdateDownloadState.Error -> UiUpdateState.Error(
                        message = st.message,
                        isPrivateOrNotFound = st.isPrivateOrNotFound
                    )
                }
            }
        }

        // Periodic followed-rooms live status polling (gated by foreground & non-live-room state)
        appScope.launch {
            libraryRepo.awaitLoaded()
            val intervalFlow = prefsRepo.preferencesFlow
                .map { it.favoritesRefreshIntervalSec.coerceIn(15, 300) * 1000L }
                .distinctUntilChanged()
            val isWatchingLiveRoomFlow = _liveRoomState
                .map { it.room != null }
                .distinctUntilChanged()

            combine(
                _isAppInForeground,
                isWatchingLiveRoomFlow,
                intervalFlow
            ) { inForeground, isWatchingLiveRoom, intervalMs ->
                (inForeground && !isWatchingLiveRoom) to intervalMs
            }
                .distinctUntilChanged()
                .collectLatest { (shouldPoll, intervalMs) ->
                    if (!shouldPoll) return@collectLatest
                    while (isActive) {
                        val now = monotonicNowMs()
                        val lastRefresh = feedCacheCoordinator.lastFollowedRefreshCompletedAtMs
                        val effectiveMinGap = maxOf(intervalMs, MIN_AUTO_FOLLOWED_REFRESH_GAP_MS)
                        val elapsed = if (lastRefresh == 0L) Long.MAX_VALUE else (now - lastRefresh).coerceAtLeast(0L)
                        if (lastRefresh == 0L || elapsed >= effectiveMinGap) {
                            if (libraryRepo.followedRooms.value.isNotEmpty()) {
                                refreshFollowedRooms(force = false).exceptionOrNull()?.let { err ->
                                    AppLog.w("Library", "Periodic followed rooms refresh failed: ${err.message}")
                                }
                            } else {
                                feedCacheCoordinator.markFollowedRefreshCompletedNow()
                            }
                            delay(intervalMs)
                        } else {
                            delay((effectiveMinGap - elapsed).coerceAtLeast(1L))
                        }
                    }
                }
        }

        // Optional silent startup GitHub update check when enabled (at-most-once + 60s (repo, token) dedup)
        appScope.launch {
            prefsRepo.awaitLoaded()
            if (!prefsRepo.preferencesFlow.value.autoCheckUpdate) return@launch
            if (!didRunStartupUpdateCheck.compareAndSet(false, true)) return@launch
            delay(2000L)
            triggerSilentStartupUpdateCheck()
        }

        // ① Cold-start low-frequency platform auth session inspection & silent renewal (zero background timer)
        appScope.launch {
            prefsRepo.awaitLoaded()
            delay(PlatformSessionCoordinator.STARTUP_AUTH_INSPECT_DELAY_MS)
            didCompleteColdStartAuthInspect.set(true)
            if (Platform.loginSupportedEntries.any { !prefsRepo.cookiesFlow.value[it].isNullOrBlank() }) {
                withContext(Dispatchers.IO) {
                    sessionCoordinator.verifyAllPlatformSessions(force = false)
                }
            }
        }

        // ③ Passive auth degradation / guest-fallback immediate verification (60s per-platform debounce)
        appScope.launch {
            prefsRepo.awaitLoaded()
            prefsRepo.authAnomalyEvents.collect { anomaly ->
                launch(Dispatchers.IO) {
                    val updated = sessionCoordinator.handleAuthAnomaly(anomaly) ?: return@launch
                    if (updated.status == PlatformAuthStatus.VALID && updated.lastAutoRenewedAtEpochMs > 0L) {
                        val watchingSamePlatform = _liveRoomState.value.room?.platform == anomaly.platform
                        if (watchingSamePlatform && !streamRecorder.isRecording) {
                            AppLog.i(
                                "Auth",
                                "Auto-renewed ${anomaly.platform.id} session after passive anomaly; fresh credentials ready for next stream renewal"
                            )
                        }
                    } else if (updated.hasExpiredAlert) {
                        AppLog.w(
                            "Auth",
                            "Confirmed ${anomaly.platform.id} session expired after passive anomaly (${anomaly.reason}): ${updated.statusMessage}"
                        )
                    }
                }
            }
        }
    }

    private suspend fun triggerSilentStartupUpdateCheck() {
        val prefs = prefsRepo.preferencesFlow.value
        if (!prefs.autoCheckUpdate) return
        if (_updateState.value !is UiUpdateState.Idle) return

        val owner = prefs.githubOwner.ifBlank { BuildConfig.GITHUB_OWNER }.trim()
        val repo = prefs.githubRepo.ifBlank { BuildConfig.GITHUB_REPO }.trim()
        val token = prefs.githubToken.trim()
        if (!feedCacheCoordinator.tryAcquireSilentUpdateCheckSlot("$owner/$repo#$token")) {
            return
        }

        // Silent check: reuse shared updater instance without surfacing transient 404/rate-limit errors at startup
        silentStartupUpdateCheckActive = true
        val available = try {
            withContext(Dispatchers.IO) {
                try {
                    updater.checkForUpdate(owner = owner, repo = repo, githubToken = token)
                        .getOrNull()
                        ?.takeIf { it.hasUpdate }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
            }
        } finally {
            silentStartupUpdateCheckActive = false
        }

        if (available != null) {
            if (_updateState.value is UiUpdateState.Idle) {
                _updateState.value = UiUpdateState.Available(available)
            }
        } else if (_updateState.value is UiUpdateState.Idle &&
            updater.state.value !is UpdateDownloadState.Downloading &&
            updater.state.value !is UpdateDownloadState.ReadyToInstall
        ) {
            updater.resetState()
        }
    }

    fun setPictureInPictureState(inPiP: Boolean) {
        if (inPiP) {
            onPictureInPictureEntered()
        } else {
            onPictureInPictureExpanded()
        }
    }

    fun onPictureInPictureEntered() {
        playerController.monitor?.visibility(Visibility.PIP)
        _liveRoomState.update { it.copy(isInPictureInPicture = true) }
        playerController.setHostForegroundState(inForegroundOrPiP = true)
        _isDanmakuActivelyAnimating.value = false
        (appContext as? PureStreamApp)?.trimImageMemoryCache(0L)
        feedCacheCoordinator.clearAll()
        if (_liveRoomState.value.room != null && (activeDanmakuClient != null || danmakuSessionJob != null)) {
            danmakuSuspendedForPiP = true
            AppLog.i("Danmaku", "Entered PiP mode: hiding & suspending danmaku session")
            stopDanmakuSession()
            _liveRoomState.update { it.copy(danmakuConnected = false) }
        }
    }

    fun onPictureInPictureUiExitedPending() {
        _liveRoomState.update { it.copy(isInPictureInPicture = false) }
    }

    fun onPictureInPictureExpanded() {
        playerController.monitor?.visibility(Visibility.APP)
        _liveRoomState.update { it.copy(isInPictureInPicture = false) }
        _isAppInForeground.value = true
        playerController.onHostForegrounded()
        val state = _liveRoomState.value
        val room = state.room
        if (autoPausedForBackground) {
            autoPausedForBackground = false
            if (room != null && (!state.isLoadingRoom || state.stream != null) && state.canResumeRoom) {
                playerController.play()
            }
        }
        if (room != null &&
            state.canResumeRoom &&
            (!state.isLoadingRoom || danmakuSessionJob != null || danmakuSuspendedForPiP || danmakuSuspendedForBackground) &&
            (danmakuSuspendedForPiP || danmakuSuspendedForBackground || (!state.isLoadingRoom && activeDanmakuClient == null))
        ) {
            danmakuSuspendedForPiP = false
            danmakuSuspendedForBackground = false
            AppLog.i("Danmaku", "Expanded from PiP: restoring danmaku immediately for ${room.platform.id}#${room.realRoomId}")
            startDanmakuSession(room, token = activeRoomSessionToken)
        }
    }

    fun onPictureInPictureDismissed() {
        danmakuSuspendedForPiP = false
        _isAppInForeground.value = false
        playerController.setHostForegroundState(inForegroundOrPiP = false)
        dismissLiveRoomFromSystem("pip_window_dismissed")
    }

    fun dismissLiveRoomFromSystem(reason: String) {
        if (_liveRoomState.value.room != null ||
            _liveRoomState.value.isInPictureInPicture ||
            playerController.currentStream.value != null
        ) {
            AppLog.i("LiveRoom", "System dismissed live room ($reason): stopping playback and closing session")
            roomClosedExternally = true
            playerController.endMonitoring("system")
            closeLiveRoom()
            _roomDismissedEvents.tryEmit(Unit)
        } else {
            _liveRoomState.update { it.copy(isInPictureInPicture = false) }
        }
    }

    override fun onAppForegrounded() {
        playerController.monitor?.visibility(if (_liveRoomState.value.isInPictureInPicture) Visibility.PIP else Visibility.APP)
        _isAppInForeground.value = true
        playerController.onHostForegrounded()
        val state = _liveRoomState.value
        val room = state.room
        if (autoPausedForBackground) {
            autoPausedForBackground = false
            if (room != null && (!state.isLoadingRoom || state.stream != null) && state.canResumeRoom) {
                playerController.play()
            }
        }
        if (state.isInPictureInPicture) {
            if (room != null && !state.isLoadingRoom && state.canResumeRoom && activeDanmakuClient == null) {
                danmakuSuspendedForPiP = true
            }
        } else if (room != null &&
            (!state.isLoadingRoom || danmakuSessionJob != null || danmakuSuspendedForBackground || danmakuSuspendedForPiP) &&
            state.canResumeRoom &&
            (danmakuSuspendedForBackground || danmakuSuspendedForPiP || (!state.isLoadingRoom && activeDanmakuClient == null))
        ) {
            danmakuSuspendedForBackground = false
            danmakuSuspendedForPiP = false
            AppLog.i("Danmaku", "App foregrounded: restoring danmaku immediately for ${room.platform.id}#${room.realRoomId}")
            startDanmakuSession(room, token = activeRoomSessionToken)
        }

        // ② Foreground re-check when >= 30m elapsed, any configured platform is UNVERIFIED, or expires in <= 15m
        if (didCompleteColdStartAuthInspect.get() && sessionCoordinator.shouldRunForegroundRecheck()) {
            foregroundAuthRecheckJob?.cancel()
            foregroundAuthRecheckJob = appScope.launch(Dispatchers.IO) {
                sessionCoordinator.verifyAllPlatformSessions(force = false)
            }
        }
    }

    internal fun onHostDestroyed(changingConfiguration: Boolean, finishing: Boolean, inPiP: Boolean) {
        val keep = retainPlaybackOnDestroy(
            changingConfiguration, finishing, inPiP,
            preferences.value.backgroundPlay && playbackServiceController.ownsBackgroundPlayback()
        )
        playerController.monitor?.hostDestroyed(changingConfiguration, finishing, inPiP, keep)
        if (!keep) closeLiveRoom()
    }

    override fun onAppBackgrounded(inPiP: Boolean) {
        playerController.setHostForegroundState(inForegroundOrPiP = inPiP)
        if (!inPiP) {
            _isAppInForeground.value = false
            foregroundAuthRecheckJob?.cancel()
            foregroundAuthRecheckJob = null
            feedCacheCoordinator.cancelNonCriticalInFlightRefreshes()
            (appContext as? PureStreamApp)?.trimImageMemoryCache(0L)
            feedCacheCoordinator.clearAll()
            if (!preferences.value.backgroundPlay) {
                if (playerController.wantsActivePlayback.value) {
                    autoPausedForBackground = true
                }
                playerController.pause()
            } else {
                autoPausedForBackground = false
            }
            if (!playerController.wantsActivePlayback.value &&
                !playerController.isAudioFocusInterrupted.value &&
                !streamRecorder.isRecording &&
                !playbackServiceController.ownsBackgroundPlayback()
            ) {
                playerController.suspendPausedPlayer("app_backgrounded_paused")
            }
            if (_liveRoomState.value.room != null && (activeDanmakuClient != null || danmakuSessionJob != null)) {
                danmakuSuspendedForBackground = true
                AppLog.i("Danmaku", "App backgrounded (non-PiP): suspending danmaku session")
                stopDanmakuSession()
                _liveRoomState.update { it.copy(danmakuConnected = false) }
            }
        }
        playerController.monitor?.visibility(if (inPiP) Visibility.PIP else Visibility.BACKGROUND)
    }

    private fun annotateFollowState(rooms: List<LiveRoom>): List<LiveRoom> {
        return rooms.map { room ->
            val followed = libraryRepo.isFollowed(room.platform, room.roomId) ||
                libraryRepo.isFollowed(room.platform, room.realRoomId)
            val pinned = libraryRepo.isPinned(room.platform, room.roomId) ||
                libraryRepo.isPinned(room.platform, room.realRoomId)
            if (room.isFollowed == followed && room.isPinned == pinned) {
                room
            } else {
                room.copy(isFollowed = followed, isPinned = pinned)
            }
        }
    }

    override suspend fun loadExploreRooms(
        platform: Platform?,
        page: Int,
        forceRefresh: Boolean
    ): Result<List<LiveRoom>> = feedCacheCoordinator.loadExploreRooms(
        platform = platform,
        page = page,
        forceRefresh = forceRefresh,
        annotator = ::annotateFollowState
    ) {
        if (platform == null) {
            runCatchingSuspend { registry.getAggregatedPopularRooms(page) }
        } else {
            registry.get(platform).getPopularRooms(page)
        }
    }

    override suspend fun loadCategories(
        platform: Platform,
        forceRefresh: Boolean
    ): Result<List<LiveCategoryGroup>> = feedCacheCoordinator.loadCategories(
        platform = platform,
        forceRefresh = forceRefresh
    ) {
        registry.get(platform).getCategories()
    }

    override suspend fun loadCategoryRooms(
        category: LiveCategory,
        page: Int,
        forceRefresh: Boolean
    ): Result<List<LiveRoom>> = feedCacheCoordinator.loadCategoryRooms(
        category = category,
        page = page,
        forceRefresh = forceRefresh,
        annotator = ::annotateFollowState
    ) {
        registry.get(category.platform).getCategoryRooms(category, page)
    }

    override suspend fun searchAllPlatforms(
        keyword: String,
        page: Int
    ): Result<Map<Platform, List<LiveRoom>>> = withContext(Dispatchers.IO) {
        runCatchingSuspend {
            registry.searchAllPlatforms(keyword, page).mapValues { (_, list) ->
                annotateFollowState(list)
            }
        }
    }

    override suspend fun searchPlatform(
        platform: Platform,
        keyword: String,
        page: Int
    ): Result<List<LiveRoom>> = withContext(Dispatchers.IO) {
        registry.get(platform).searchRooms(keyword, page).map { annotateFollowState(it) }
    }

    override suspend fun fetchRoomDetail(platform: Platform, roomId: String): Result<LiveRoom> =
        withContext(Dispatchers.IO) {
            registry.get(platform).getRoomDetail(roomId).map { room ->
                annotateFollowState(listOf(room)).first()
            }
        }

    override suspend fun refreshFollowedRooms(force: Boolean): Result<List<LiveRoom>> =
        feedCacheCoordinator.refreshFollowedRooms(
            force = force,
            currentFollowedProvider = { libraryRepo.followedRooms.value }
        ) {
            val saved = libraryRepo.followedRooms.value
            if (saved.isEmpty()) {
                Result.success(emptyList())
            } else {
                val refreshed = registry.refreshRoomsStatus(saved, concurrency = 6)
                libraryRepo.updateRefreshedRooms(refreshed)
                Result.success(libraryRepo.followedRooms.value)
            }
        }

    override fun toggleFollow(room: LiveRoom) {
        appScope.launch {
            val nowFollowed = libraryRepo.toggleFollow(room)
            _liveRoomState.update { st ->
                val active = st.room
                if (active != null && active.platform == room.platform &&
                    (active.roomId.equals(room.roomId, ignoreCase = true) ||
                        active.realRoomId.equals(room.realRoomId, ignoreCase = true))
                ) {
                    st.copy(room = active.copy(isFollowed = nowFollowed))
                } else {
                    st
                }
            }
        }
    }

    override suspend fun editFollowGroups(edit: FollowGroupEdit) {
        libraryRepo.editFollowGroups(edit)
    }

    override fun togglePinRoom(platform: Platform, roomId: String) {
        appScope.launch {
            val nowPinned = libraryRepo.togglePin(platform, roomId)
            _liveRoomState.update { st ->
                val active = st.room
                if (active != null && active.platform == platform &&
                    (active.roomId.equals(roomId, ignoreCase = true) ||
                        active.realRoomId.equals(roomId, ignoreCase = true))
                ) {
                    st.copy(room = active.copy(isPinned = nowPinned))
                } else {
                    st
                }
            }
        }
    }

    override fun toggleFavoriteCategory(category: LiveCategory) {
        appScope.launch {
            libraryRepo.toggleFavoriteCategory(category)
        }
    }

    override fun clearWatchHistory() {
        appScope.launch {
            libraryRepo.clearHistory()
        }
    }

    override fun addSearchQuery(query: String) {
        appScope.launch {
            libraryRepo.addSearchQuery(query)
        }
    }

    override fun removeSearchQuery(query: String) {
        appScope.launch {
            libraryRepo.removeSearchQuery(query)
        }
    }

    override fun clearSearchHistory() {
        appScope.launch {
            libraryRepo.clearSearchHistory()
        }
    }

    override fun deleteRecording(item: RecordedVideoItem) {
        appScope.launch {
            libraryRepo.deleteRecording(appContext, item)
        }
    }

    override fun openLiveRoom(platform: Platform, roomId: String, initialRoom: LiveRoom?) {
        val cleanId = roomId.trim()
        if (cleanId.isEmpty()) return
        roomClosedExternally = false

        val token = nextRoomSessionToken()
        danmakuSuspendedForPiP = false
        danmakuSuspendedForBackground = false
        autoPausedForBackground = false
        AppLog.i("LiveRoom", "Opening live room: platform=${platform.id} roomId=$cleanId sessionToken=$token")
        // Proactively reclaim explore/category cover textures and cached feed pages on entering live playback
        (appContext as? PureStreamApp)?.trimImageMemoryCache(1L * 1024L * 1024L)
        feedCacheCoordinator.clearAll()

        // Stop any previous room playback, recording, and danmaku cleanly
        roomSessionJob?.cancel()
        roomSessionJob = null
        streamResolveJob?.cancel()
        streamResolveJob = null
        stopDanmakuSession()
        if (streamRecorder.isRecording) {
            streamRecorder.prepareStop()
            appScope.launch(Dispatchers.IO) {
                streamRecorder.stopRecording()?.let { item ->
                    if (persistedRecordingIds.add(item.id)) {
                        libraryRepo.addRecording(item)
                    }
                }
                streamRecorder.resetState()
            }
        } else {
            streamRecorder.resetState()
        }
        playerController.endMonitoring("switch")
        playerController.stop()
        playerController.monitor = PlaybackMonitor(
            appContext, playerController, platform,
            preferences = { preferences.value },
            recording = { streamRecorder.isRecording },
            mixedPower = mixedPower,
            windowBrightness = { readWindowBrightness?.invoke() },
            displayStatus = {
                "refreshPolicy=${displayRefreshPolicy.value} movingChat=${if (_isDanmakuActivelyAnimating.value) 1 else 0}" +
                    " viewIdle=${if (_isCinemaVideoOnly.value && !touchingWindow.value) 1 else 0}"
            }
        )
        lastVideoQualityId = null

        val placeholder = initialRoom ?: LiveRoom(
            platform = platform,
            roomId = cleanId,
            realRoomId = cleanId,
            title = "${platform.shortName} 直播间 #$cleanId",
            streamerName = "加载中..."
        )
        playerController.updateRoomMetadata(
            title = placeholder.title,
            subtitle = "${placeholder.platform.shortName} · ${placeholder.streamerName}",
            artworkUri = placeholder.coverUrl.ifBlank { placeholder.streamerAvatar }
        )

        val prefDecode = preferences.value.decodeMode
        playerController.setDecodeMode(prefDecode)

        _isDanmakuActivelyAnimating.value = false
        _activeVideoFps.value = 0f
        _streamTelemetry.value = LiveStreamTelemetryUi()
        _liveChatMessages.value = emptyList()

        val preservePiP = _liveRoomState.value.isInPictureInPicture
        _liveRoomState.value = LiveRoomUiState(
            room = placeholder,
            isLoadingRoom = true,
            isResolvingStream = initialRoom?.status != LiveStatus.OFFLINE,
            decodeMode = prefDecode,
            aspectMode = playerController.aspectMode.value,
            sleepTimerRemainingSec = playerController.sleepTimerRemainingSec.value,
            isInPictureInPicture = preservePiP
        )

        val canFastStart = initialRoom != null &&
            initialRoom.status != LiveStatus.OFFLINE &&
            (platform != Platform.BILIBILI || initialRoom.realRoomId.isNotBlank())

        if (canFastStart) {
            if (_liveRoomState.value.isInPictureInPicture) {
                danmakuSuspendedForPiP = true
            } else if (_isAppInForeground.value) {
                startDanmakuSession(initialRoom, token = token)
            } else {
                danmakuSuspendedForBackground = true
            }
            resolveAndPlayStream(
                room = initialRoom,
                preferredQualityId = null,
                preferredLineId = null,
                applyRankPreference = true,
                token = token
            )
        }

        roomSessionJob = appScope.launch {
            if (token != activeRoomSessionToken) return@launch
            val extractor = registry.get(platform)
            val detailResult = withContext(Dispatchers.IO) {
                extractor.getRoomDetail(cleanId)
            }
            if (token != activeRoomSessionToken) return@launch

            val resolvedRoom = detailResult.getOrElse { err ->
                // An old offline entry is not confirmation of the current status.
                if (initialRoom == null || initialRoom.status == LiveStatus.OFFLINE) {
                    _liveRoomState.update {
                        it.copy(
                            isLoadingRoom = false,
                            isResolvingStream = false,
                            roomDetailFailed = true,
                            errorMessage = "获取直播间信息失败：${err.message ?: "网络异常"}"
                        )
                    }
                    return@launch
                }
                initialRoom
            }.let { fresh ->
                val enrichedExtra = if (!fresh.roomId.equals(cleanId, ignoreCase = true) &&
                    !fresh.realRoomId.equals(cleanId, ignoreCase = true)
                ) {
                    fresh.extraData + ("requestedRoomId" to cleanId)
                } else {
                    fresh.extraData
                }
                fresh.copy(
                    isFollowed = libraryRepo.isFollowed(platform, fresh.roomId) ||
                        libraryRepo.isFollowed(platform, fresh.realRoomId),
                    isPinned = libraryRepo.isPinned(platform, fresh.roomId) ||
                        libraryRepo.isPinned(platform, fresh.realRoomId),
                    extraData = enrichedExtra
                )
            }

            if (token != activeRoomSessionToken) return@launch

            _liveRoomState.update { prev ->
                prev.copy(
                    room = resolvedRoom,
                    isLoadingRoom = false,
                    livePopularity = if (prev.livePopularity > 0L) {
                        prev.livePopularity
                    } else {
                        resolvedRoom.viewerCount
                    }
                )
            }
            playerController.updateRoomMetadata(
                title = resolvedRoom.title,
                subtitle = "${resolvedRoom.platform.shortName} · ${resolvedRoom.streamerName}",
                artworkUri = resolvedRoom.coverUrl.ifBlank { resolvedRoom.streamerAvatar }
            )

            // Record into Watch History
            appScope.launch {
                libraryRepo.recordWatch(resolvedRoom)
            }

            if (resolvedRoom.status == LiveStatus.OFFLINE) {
                streamResolveJob?.cancel()
                markUnavailable(resolvedRoom, LiveStatus.OFFLINE)
                return@launch
            }

            val needsSessionStartOrRestart = !canFastStart ||
                streamTargetRoomId(resolvedRoom) != streamTargetRoomId(initialRoom)

            if (needsSessionStartOrRestart) {
                if (_liveRoomState.value.isInPictureInPicture) {
                    danmakuSuspendedForPiP = true
                } else if (_isAppInForeground.value) {
                    startDanmakuSession(resolvedRoom, token = token)
                } else {
                    danmakuSuspendedForBackground = true
                }

                resolveAndPlayStream(
                    room = resolvedRoom,
                    preferredQualityId = null,
                    preferredLineId = null,
                    applyRankPreference = true,
                    token = token
                )
            }
        }
    }

    private fun markUnavailable(room: LiveRoom, status: LiveStatus) {
        streamResolveJob = null
        stopDanmakuSession()
        _liveChatMessages.value = emptyList()
        playerController.endMonitoring(if (status == LiveStatus.REPLAY) "replayUnavailable" else "offline")
        playerController.stop()
        val retryAt = monotonicNowMs() + ROOM_RECHECK_MS
        _liveRoomState.update {
            it.copy(
                room = room.copy(status = status),
                stream = null, isLoadingRoom = false, isResolvingStream = false,
                isPlaying = false, isBuffering = false, danmakuConnected = false,
                videoTrackDisabled = false, hasSelectedAudio = false, stallRecoveryNotice = null,
                livePopularity = 0L, errorMessage = null, roomRetryAtMs = retryAt
            )
        }
        AppLog.i("LiveRoom", "Room unavailable on ${room.platform.id} ($status)")
    }

    private fun streamTargetRoomId(room: LiveRoom): String = when (room.platform) {
        Platform.DOUYIN, Platform.TWITCH, Platform.KICK -> room.roomId.ifBlank { room.realRoomId }
        else -> room.realRoomId.ifBlank { room.roomId }
    }

    private fun resolveAndPlayStream(
        room: LiveRoom,
        preferredQualityId: String?,
        preferredLineId: String?,
        applyRankPreference: Boolean = false,
        token: Long = activeRoomSessionToken,
        requestingAudio: Boolean = false
    ) {
        if (token != activeRoomSessionToken || !_liveRoomState.value.canResumeRoom) return
        streamResolveJob?.cancel()
        _liveRoomState.update { it.copy(isResolvingStream = true, errorMessage = null) }

        streamResolveJob = appScope.launch {
            if (token != activeRoomSessionToken) return@launch
            val extractor = registry.get(room.platform)
            val targetId = streamTargetRoomId(room)
            val rank = preferences.value.preferredQualityRank

            // Pre-select preferredQualityId when rank > 0 so Huya/Bilibili resolve directly in one pass
            val preselectedQualityId: String? = if (applyRankPreference && rank > 0 && preferredQualityId == null) {
                when (room.platform) {
                    Platform.HUYA -> withContext(Dispatchers.IO) {
                        huyaExtractor.resolveQualityIdForRank(targetId, rank)
                    }
                    Platform.BILIBILI -> when (rank) {
                        1 -> BilibiliExtractor.QN_BLURAY.toString()
                        2 -> BilibiliExtractor.QN_ULTRA.toString()
                        else -> BilibiliExtractor.QN_SMOOTH.toString()
                    }
                    Platform.DOUYU, Platform.DOUYIN, Platform.KUAISHOU, Platform.TWITCH, Platform.KICK -> null
                }
            } else {
                preferredQualityId
            }
            if (token != activeRoomSessionToken) return@launch

            var streamResult = withContext(Dispatchers.IO) {
                extractor.resolvePlayableStream(
                    roomId = targetId,
                    preferredQualityId = preselectedQualityId,
                    preferredLineId = preferredLineId
                )
            }
            if (token != activeRoomSessionToken) return@launch

            // Apply preferred quality rank (0=原画/最高, 1=蓝光, 2=超清, 3=流畅) if platform required discovering multirates first
            if (applyRankPreference && rank > 0 && preselectedQualityId == null) {
                val initial = streamResult.getOrNull()
                if (initial != null && initial.qualities.size > 1) {
                    val videoQualities = initial.qualities
                        .filterNot { it.isAudioOnly }
                        .ifEmpty { initial.qualities }
                    val chosenQuality = videoQualities[rank.coerceAtMost(videoQualities.lastIndex)]
                    if (chosenQuality.id != initial.currentQuality.id) {
                        val rankedResult = withContext(Dispatchers.IO) {
                            extractor.resolvePlayableStream(
                                roomId = targetId,
                                preferredQualityId = chosenQuality.id,
                                preferredLineId = preferredLineId
                            )
                        }
                        if (token != activeRoomSessionToken) return@launch
                        if (rankedResult.isSuccess) {
                            streamResult = rankedResult
                        }
                    }
                }
            }

            if (token != activeRoomSessionToken || _liveRoomState.value.room == null) return@launch

            if (requestingAudio) {
                val state = _liveRoomState.value
                val nativeAvailable = streamResult.getOrNull()?.currentQuality?.isAudioOnly == true
                if (streamRecorder.isRecording || !state.isPlaying || !nativeAvailable && state.hasSelectedAudio) {
                    // The old source stays alive throughout resolution. Keep it if the
                    // variant disappeared, the viewer paused or a recording just started.
                    if (state.hasSelectedAudio) playerController.setVideoTrackDisabled(true)
                    _liveRoomState.update { it.copy(isResolvingStream = false) }
                    return@launch
                }
            }

            val unavailable = streamResult.exceptionOrNull() as? RoomUnavailableException
            if (unavailable != null && _liveRoomState.value.stream == null) {
                // Fast resolution can finish before room metadata. A different real room ID or
                // an offline detail cancels this job. Do not let late metadata revive stale chat.
                stopDanmakuSession()
                roomSessionJob?.join()
                val current = _liveRoomState.value.room ?: return@launch
                if (token == activeRoomSessionToken && targetId == streamTargetRoomId(current)) {
                    markUnavailable(current, unavailable.status)
                }
                return@launch
            }
            streamResult.fold(
                onSuccess = { playable ->
                    if (token != activeRoomSessionToken || _liveRoomState.value.room == null) return@fold
                    _liveRoomState.update {
                        it.copy(
                            stream = playable,
                            isResolvingStream = false,
                            errorMessage = null
                        )
                    }
                    playerController.playStream(
                        stream = playable,
                        onRenewStream = {
                            if (token != activeRoomSessionToken) {
                                null
                            } else {
                                val active = _liveRoomState.value.stream ?: playable
                                extractor.resolvePlayableStream(
                                    roomId = targetId,
                                    preferredQualityId = active.currentQuality.id,
                                    preferredLineId = active.currentLine.id
                                ).getOrNull()?.takeIf { token == activeRoomSessionToken }
                            }
                        }
                    )
                },
                onFailure = { err ->
                    if (token != activeRoomSessionToken || _liveRoomState.value.room == null) return@fold
                    AppLog.e("LiveRoom", "Failed to resolve stream for ${room.platform.id}#${room.roomId}", err)
                    val fallbackHint = if (room.platform.supportsAccountLogin) {
                        "请尝试切换线路或登录账号"
                    } else {
                        "请检查网络连接或稍后重试"
                    }
                    _liveRoomState.update {
                        it.copy(
                            isResolvingStream = false,
                            errorMessage = "解析直播流失败：${err.message ?: fallbackHint}"
                        )
                    }
                }
            )
        }
    }

    private fun startDanmakuSession(room: LiveRoom, token: Long = activeRoomSessionToken) {
        if (token != activeRoomSessionToken || !_liveRoomState.value.canResumeRoom) return
        stopDanmakuSession()
        val client = registry.get(room.platform).createDanmakuClient(room)
        activeDanmakuClient = client

        danmakuSessionJob = appScope.launch {
            val chatLock = Any()
            var filter = DanmakuFilter(preferences.value.danmakuFilters, room.platform)
            val chatDeque = ArrayDeque<DanmakuMessage>(CHAT_HISTORY_CAPACITY + 1)
            for (existing in _liveChatMessages.value.takeLast(CHAT_HISTORY_CAPACITY)) {
                if (!filter.blocks(existing)) chatDeque.addLast(existing)
            }
            // Both collectors run on the same main dispatcher. Re-filter retained chat
            // even when the room is quiet, without reconnecting or polling.
            launch {
                danmakuFiltersFlow.collect { rules ->
                    if (token != activeRoomSessionToken) return@collect
                    filter = DanmakuFilter(rules, room.platform)
                    synchronized(chatLock) {
                        chatDeque.removeAll(filter::blocks)
                        _liveChatMessages.value = chatDeque.toList()
                    }
                }
            }
            val chatFlushSignal = Channel<Unit>(Channel.CONFLATED)
            var lastPopularityUpdateAtMs = 0L

            activeLocalDanmakuSink = { localMsg ->
                if (token == activeRoomSessionToken) {
                    if (!_liveRoomState.value.isListening) {
                        _danmakuBus.tryEmit(localMsg)
                    }
                    synchronized(chatLock) {
                        if (chatDeque.size >= CHAT_HISTORY_CAPACITY) {
                            chatDeque.removeFirst()
                        }
                        chatDeque.addLast(localMsg)
                        chatFlushSignal.trySend(Unit)
                    }
                }
            }

            // Coalesce chat list snapshots: 0ms flush after idle, 110ms window during bursts (<= 9 Hz UI updates, 0% CPU when quiet)
            launch {
                var lastFlushAtMs = 0L
                for (signal in chatFlushSignal) {
                    if (token != activeRoomSessionToken) break
                    val now = monotonicNowMs()
                    val elapsed = if (lastFlushAtMs == 0L) {
                        CHAT_BATCH_WINDOW_MS
                    } else {
                        (now - lastFlushAtMs).coerceAtLeast(0L)
                    }
                    if (elapsed < CHAT_BATCH_WINDOW_MS) {
                        delay(CHAT_BATCH_WINDOW_MS - elapsed)
                    }
                    if (token != activeRoomSessionToken) break
                    val snapshot = synchronized(chatLock) {
                        chatFlushSignal.tryReceive()
                        chatDeque.toList()
                    }
                    _liveChatMessages.value = snapshot
                    lastFlushAtMs = monotonicNowMs()
                }
            }

            launch {
                client.events.collect { event ->
                    if (token != activeRoomSessionToken) return@collect
                    when (event) {
                        is DanmakuEvent.Connected -> {
                            AppLog.i("Danmaku", "Connected: ${room.platform.id}#${room.realRoomId}")
                            _liveRoomState.update { it.copy(danmakuConnected = true) }
                        }
                        is DanmakuEvent.Disconnected -> {
                            AppLog.i("Danmaku", "Disconnected: ${room.platform.id}#${room.realRoomId}")
                            _liveRoomState.update { it.copy(danmakuConnected = false) }
                        }
                        is DanmakuEvent.Popularity -> {
                            val now = monotonicNowMs()
                            if (event.count > 0L &&
                                event.count != _liveRoomState.value.livePopularity &&
                                (lastPopularityUpdateAtMs == 0L || now - lastPopularityUpdateAtMs >= POPULARITY_THROTTLE_MS)
                            ) {
                                lastPopularityUpdateAtMs = now
                                _liveRoomState.update { it.copy(livePopularity = event.count) }
                            }
                        }
                        is DanmakuEvent.Message -> {
                            if (consumeMatchingSelfEcho(event.message.content)) return@collect
                            if (filter.blocks(event.message)) return@collect
                            // 0ms immediate delivery to 120Hz DanmakuStage Canvas
                            if (!_liveRoomState.value.isListening) {
                                _danmakuBus.tryEmit(event.message)
                            }

                            // Decoupled 200-capacity ring buffer + conflated wakeup for chat UI panel
                            synchronized(chatLock) {
                                if (chatDeque.size >= CHAT_HISTORY_CAPACITY) {
                                    chatDeque.removeFirst()
                                }
                                chatDeque.addLast(event.message)
                                chatFlushSignal.trySend(Unit)
                            }
                        }
                        is DanmakuEvent.Error -> {
                            AppLog.w("Danmaku", "Event error on ${room.platform.id}#${room.realRoomId}: ${event.reason}")
                        }
                    }
                }
            }
            withContext(Dispatchers.IO) {
                if (isActive && token == activeRoomSessionToken && activeDanmakuClient === client) {
                    client.connect()
                }
                if (!isActive || token != activeRoomSessionToken || activeDanmakuClient !== client) {
                    try {
                        client.disconnect()
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    private fun stopDanmakuSession() {
        danmakuSessionJob?.cancel()
        danmakuSessionJob = null
        activeLocalDanmakuSink = null
        douyuExtractor.danmakuSender.close()
        douyinSilentChatClient.close()
        synchronized(selfDanmakuLock) {
            recentSelfDanmakuEchoes.clear()
        }
        val oldClient = activeDanmakuClient
        activeDanmakuClient = null
        if (oldClient != null) {
            appScope.launch(Dispatchers.IO) {
                try {
                    oldClient.disconnect()
                } catch (_: Throwable) {
                }
            }
        }
    }

    override fun danmakuSendCapability(platform: Platform): DanmakuSendCapability =
        registry.danmakuSendCapability(platform)

    override fun prewarmDanmakuSender() {
        val room = _liveRoomState.value.room ?: return
        if (room.platform != Platform.DOUYIN) return
        val health = platformAuthHealth.value[Platform.DOUYIN]
        if (health?.hasExpiredAlert == true) return
        val currentCookie = prefsRepo.getCookie(Platform.DOUYIN)
        if (!DouyinCookieHelper.hasAuthenticatedToken(currentCookie)) return
        val targetWebRid = room.roomId.ifBlank { room.realRoomId }
        if (targetWebRid.isNotBlank()) {
            douyinSilentChatClient.prewarmRoom(webRid = targetWebRid, cookie = currentCookie)
        }
    }

    override suspend fun sendLiveDanmaku(content: String): DanmakuSendResult {
        val room = _liveRoomState.value.room
            ?: return DanmakuSendResult.Rejected("当前未进入直播间")
        val trimmed = content.trim()
        if (trimmed.isEmpty()) {
            return DanmakuSendResult.Rejected("弹幕内容不能为空")
        }
        val capability = danmakuSendCapability(room.platform)
        if (capability is DanmakuSendCapability.Unsupported) {
            return DanmakuSendResult.Unsupported(capability.reason)
        }
        val maxLen = (capability as DanmakuSendCapability.Supported).maxLength
        if (trimmed.length > maxLen) {
            return DanmakuSendResult.Rejected("弹幕最多 $maxLen 个字符")
        }
        val currentCookie = prefsRepo.getCookie(room.platform)
        if (currentCookie.isBlank()) {
            return DanmakuSendResult.AuthRequired("请先登录 ${room.platform.displayName} 账号后再发送弹幕")
        }

        val activeSender = activeDanmakuClient as? DanmakuSendCapableClient
        val result = when {
            room.platform == Platform.DOUYIN -> {
                if (!DouyinCookieHelper.hasAuthenticatedToken(currentCookie)) {
                    DanmakuSendResult.AuthRequired("请先登录抖音账号后再发送弹幕")
                } else {
                    val targetWebRid = room.roomId.ifBlank { room.realRoomId }
                    val reply = douyinSilentChatClient.sendDanmaku(
                        webRid = targetWebRid,
                        cookie = currentCookie,
                        content = trimmed
                    )
                    val mapped = reply.toDanmakuSendResult()
                    if (mapped is DanmakuSendResult.Success && reply.updatedCookie.isNotBlank()) {
                        mergeUpdatedDouyinCookieAsync(reply.updatedCookie)
                    } else if (mapped is DanmakuSendResult.AuthExpired) {
                        prefsRepo.notifyAuthAnomaly(Platform.DOUYIN, currentCookie, mapped.message)
                    }
                    mapped
                }
            }
            activeSender != null && room.platform == Platform.HUYA -> {
                val wsRes = activeSender.sendDanmakuMessage(trimmed)
                if (wsRes is DanmakuSendResult.NetworkError &&
                    (wsRes.message.contains("尚未连接") || wsRes.message.contains("已断开"))
                ) {
                    registry.sendDanmaku(room, trimmed)
                } else {
                    wsRes
                }
            }
            else -> registry.sendDanmaku(room, trimmed)
        }

        if (result is DanmakuSendResult.Success) {
            emitOptimisticSelfDanmaku(room, trimmed)
            AppLog.i("Danmaku", "Sent danmaku on ${room.platform.id}#${room.realRoomId} (len=${trimmed.length})")
        } else {
            AppLog.w("Danmaku", "Send danmaku failed on ${room.platform.id}: $result")
        }
        return result
    }

    private fun mergeUpdatedDouyinCookieAsync(updatedCookie: String) {
        if (updatedCookie.isBlank()) return
        appScope.launch(Dispatchers.IO) {
            val existing = prefsRepo.getCookie(Platform.DOUYIN)
            if (existing.isNotBlank() && DouyinCookieHelper.hasAuthenticatedToken(updatedCookie)) {
                val sanitized = DouyinCookieHelper.stripTransientAcCookies(updatedCookie)
                val merged = DouyinCookieHelper.mergeCookieStrings(existing, sanitized, overwriteExisting = true)
                if (merged != existing) {
                    prefsRepo.updateCookieIfMatch(Platform.DOUYIN, existing, merged)
                }
            }
        }
    }

    override fun notifyExternalDanmakuSent(content: String, updatedCookie: String?) {
        val room = _liveRoomState.value.room ?: return
        val trimmed = content.trim()
        if (trimmed.isNotEmpty()) {
            emitOptimisticSelfDanmaku(room, trimmed)
            AppLog.i("Danmaku", "Sent isolated-webview danmaku on ${room.platform.id}#${room.realRoomId} (len=${trimmed.length})")
        }
        if (room.platform == Platform.DOUYIN && !updatedCookie.isNullOrBlank()) {
            mergeUpdatedDouyinCookieAsync(updatedCookie)
        }
    }

    override fun notifyExternalDanmakuAuthExpired(reason: String) {
        val room = _liveRoomState.value.room ?: return
        val failedCookie = prefsRepo.getCookie(room.platform)
        if (failedCookie.isNotBlank()) {
            prefsRepo.notifyAuthAnomaly(room.platform, failedCookie, reason)
        }
    }

    private fun emitOptimisticSelfDanmaku(room: LiveRoom, content: String) {
        val now = monotonicNowMs()
        synchronized(selfDanmakuLock) {
            while (recentSelfDanmakuEchoes.size >= 8) {
                recentSelfDanmakuEchoes.removeFirst()
            }
            recentSelfDanmakuEchoes.addLast(content to now)
        }
        val accountName = platformAuthHealth.value[room.platform]?.accountName?.trim().orEmpty()
            .ifEmpty { "我" }
        val localMsg = DanmakuMessage(
            id = selfDanmakuIdGen.getAndDecrement(),
            platform = room.platform,
            userName = accountName,
            content = content,
            colorRgb = 0xFFFFFF,
            timestampMs = System.currentTimeMillis(),
            isSelf = true
        )
        val sink = activeLocalDanmakuSink
        if (sink != null) {
            sink(localMsg)
        } else {
            if (!_liveRoomState.value.isListening) {
                _danmakuBus.tryEmit(localMsg)
            }
            _liveChatMessages.update { prev ->
                (prev + localMsg).takeLast(CHAT_HISTORY_CAPACITY)
            }
        }
    }

    private fun consumeMatchingSelfEcho(incomingContent: String): Boolean {
        val trimmed = incomingContent.trim()
        if (trimmed.isEmpty()) return false
        val now = monotonicNowMs()
        synchronized(selfDanmakuLock) {
            val iterator = recentSelfDanmakuEchoes.iterator()
            while (iterator.hasNext()) {
                val (text, sentAtMs) = iterator.next()
                if (now - sentAtMs > SELF_ECHO_DEDUPE_WINDOW_MS) {
                    iterator.remove()
                } else if (text == trimmed) {
                    iterator.remove()
                    return true
                }
            }
            return false
        }
    }

    override fun closeLiveRoom() {
        playerController.endMonitoring("close")
        val prevRoom = _liveRoomState.value.room
        if (prevRoom != null) {
            AppLog.i("LiveRoom", "Closing live room: ${prevRoom.platform.id}#${prevRoom.roomId}")
        }
        nextRoomSessionToken()
        danmakuSuspendedForPiP = false
        danmakuSuspendedForBackground = false
        autoPausedForBackground = false
        roomSessionJob?.cancel()
        roomSessionJob = null
        streamResolveJob?.cancel()
        streamResolveJob = null
        stopDanmakuSession()
        if (streamRecorder.isRecording) {
            streamRecorder.prepareStop()
            appScope.launch(Dispatchers.IO) {
                streamRecorder.stopRecording()?.let { item ->
                    if (persistedRecordingIds.add(item.id)) {
                        libraryRepo.addRecording(item)
                    }
                }
                streamRecorder.resetState()
            }
        } else {
            streamRecorder.resetState()
        }
        playerController.stop()
        lastVideoQualityId = null
        touchingWindow.value = false
        _isCinemaVideoOnly.value = false
        _isDanmakuActivelyAnimating.value = false
        _activeVideoFps.value = 0f
        _videoBoundsInWindow.value = null
        _streamTelemetry.value = LiveStreamTelemetryUi()
        _liveChatMessages.value = emptyList()
        _liveRoomState.value = LiveRoomUiState(decodeMode = preferences.value.decodeMode)
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun updateSelectedTracks(tracks: Tracks) {
        val audio = tracks.isTypeSelected(C.TRACK_TYPE_AUDIO)
        val video = tracks.isTypeSelected(C.TRACK_TYPE_VIDEO)
        if (!tracks.isEmpty) {
            AppLog.i("Player", "Selected tracks: audio=$audio video=$video")
            if (playerController.videoTrackDisabled.value && !audio && tracks.containsType(C.TRACK_TYPE_VIDEO)) {
                // A renewed line lost its audio track. Don't leave the viewer with a silent blank player.
                playerController.setVideoTrackDisabled(false)
            }
        }
        _liveRoomState.update { if (it.hasSelectedAudio == audio) it else it.copy(hasSelectedAudio = audio) }
        var detectedFps = 0f
        for (group in tracks.groups) {
            if (group.type == C.TRACK_TYPE_VIDEO && group.isSelected) {
                for (i in 0 until group.length) {
                    if (group.isTrackSelected(i)) {
                        val fps = group.getTrackFormat(i).frameRate
                        if (fps > detectedFps) {
                            detectedFps = fps
                        }
                    }
                }
            }
        }
        // Zero clears any stale cadence after switching to a variant without FPS metadata.
        setActiveVideoFrameRate(detectedFps)
    }

    fun onWindowTouch(active: Boolean) {
        touchingWindow.value = active
    }

    override fun setCinemaVideoOnlyState(active: Boolean) {
        _isCinemaVideoOnly.value = active
        if (active) {
            (appContext as? PureStreamApp)?.trimImageMemoryCache(0L)
        }
    }

    override fun setDanmakuActiveWork(active: Boolean) {
        _isDanmakuActivelyAnimating.value = active
    }

    override fun setActiveVideoFrameRate(fps: Float) {
        if (!fps.isNaN() && !fps.isInfinite() && fps >= 0f) {
            _activeVideoFps.value = fps
        }
    }

    override fun updateVideoBoundsInWindow(bounds: Rect?) {
        val sanitized = bounds?.takeIf { !it.isEmpty && it.width() >= 32 && it.height() >= 32 }?.let { Rect(it) }
        val prev = _videoBoundsInWindow.value
        if (sanitized == null || prev == null) {
            if (prev != sanitized) {
                _videoBoundsInWindow.value = sanitized
            }
            return
        }
        // Ignore <= 3px subpixel transition jitter to avoid unnecessary PiP sourceRectHint IPC
        if (abs(prev.left - sanitized.left) >= 4 ||
            abs(prev.top - sanitized.top) >= 4 ||
            abs(prev.right - sanitized.right) >= 4 ||
            abs(prev.bottom - sanitized.bottom) >= 4
        ) {
            _videoBoundsInWindow.value = sanitized
        }
    }

    override fun onTrimMemory(level: Int) {
        playerController.monitor?.trimMemory(level)
        playerController.trimMemory()
        feedCacheCoordinator.clearAll()
        val _ = runCatching {
            NetworkClientFactory.apiClient.connectionPool.evictAll()
        }
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN && _liveRoomState.value.room == null)
        ) {
            douyinSilentChatClient.close()
            bilibiliExtractor.clearMemoryCaches()
            huyaExtractor.clearMemoryCaches()
            douyuExtractor.clearMemoryCaches()
            douyinExtractor.clearMemoryCaches()
            kuaishouExtractor.clearMemoryCaches()
            twitchExtractor.clearMemoryCaches()
            kickExtractor.clearMemoryCaches()
        }
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN && _liveRoomState.value.room == null) {
            _liveChatMessages.value = emptyList()
        }
    }

    override fun togglePlayPause() {
        playerController.togglePlayPause()
    }

    override fun reloadStream() {
        reloadStreamInternal(upgradeToPreferredQuality = false)
    }

    private fun reloadStreamInternal(upgradeToPreferredQuality: Boolean) {
        val token = activeRoomSessionToken
        val state = _liveRoomState.value
        val currentRoom = state.room ?: return
        if (state.roomDetailFailed || state.roomRetryAtMs != null || currentRoom.status == LiveStatus.OFFLINE) {
            if (!upgradeToPreferredQuality && state.canRecheckRoom(monotonicNowMs())) {
                // An unconfirmed placeholder must not fast-start streams or chat.
                val id = currentRoom.extraData["requestedRoomId"] ?: currentRoom.roomId
                openLiveRoom(currentRoom.platform, id, currentRoom.takeIf { it.status == LiveStatus.OFFLINE })
            }
            return
        }
        val currentStream = state.stream
        resolveAndPlayStream(
            room = currentRoom,
            preferredQualityId = if (upgradeToPreferredQuality) null else currentStream?.currentQuality?.id,
            preferredLineId = currentStream?.currentLine?.id,
            applyRankPreference = upgradeToPreferredQuality,
            token = token
        )
    }

    private fun hotUpgradeActiveRoomForPlatform(platform: Platform) {
        appScope.launch {
            val token = activeRoomSessionToken
            val currentRoom = _liveRoomState.value.room ?: return@launch
            if (currentRoom.platform != platform ||
                _liveRoomState.value.isLoadingRoom ||
                !_liveRoomState.value.canResumeRoom
            ) {
                return@launch
            }
            AppLog.i("Auth", "In-place hot upgrade for ${platform.id}#${currentRoom.realRoomId} after login")
            reloadStreamInternal(upgradeToPreferredQuality = true)
            if (_liveRoomState.value.isInPictureInPicture) {
                danmakuSuspendedForPiP = true
                stopDanmakuSession()
                _liveRoomState.update { it.copy(danmakuConnected = false) }
            } else if (_isAppInForeground.value) {
                danmakuSuspendedForPiP = false
                danmakuSuspendedForBackground = false
                startDanmakuSession(currentRoom, token = token)
            } else {
                danmakuSuspendedForBackground = true
            }
        }
    }

    override fun setListenOnly(enabled: Boolean) {
        val state = _liveRoomState.value
        val current = state.stream ?: return
        if (!state.canToggleListening || enabled == state.isListening) return
        when {
            enabled -> {
                val dedicated = state.dedicatedAudio
                if (dedicated != null && !streamRecorder.isRecording) selectQuality(dedicated)
                else if (state.hasSelectedAudio) playerController.setVideoTrackDisabled(true)
            }
            current.currentQuality.isAudioOnly -> {
                val video = state.videoQualityForReturn(lastVideoQualityId)
                if (video != null) selectQuality(video) else reloadStreamInternal(upgradeToPreferredQuality = true)
            }
            else -> playerController.setVideoTrackDisabled(false)
        }
    }

    override fun selectQuality(quality: StreamQuality) {
        if (quality.isAudioOnly && streamRecorder.isRecording) return
        val token = activeRoomSessionToken
        val currentRoom = _liveRoomState.value.room ?: return
        val currentStream = _liveRoomState.value.stream
        resolveAndPlayStream(
            room = currentRoom,
            preferredQualityId = quality.id,
            preferredLineId = currentStream?.currentLine?.id,
            token = token,
            requestingAudio = quality.isAudioOnly && currentStream?.currentQuality?.isAudioOnly == false
        )
    }

    override fun selectLine(line: StreamLine) {
        val token = activeRoomSessionToken
        val currentRoom = _liveRoomState.value.room ?: return
        val currentStream = _liveRoomState.value.stream
        // Fast path: if candidateUrls already has a signed URL for this line at the current quality, switch directly or re-resolve
        // (Douyu & Huya CDN tokens are short-lived / single-use per connection, so always mint fresh signatures via resolvePlayableStream)
        val candidate = currentStream?.candidateUrls?.firstOrNull { it.line.id == line.id }
        if (currentStream != null &&
            candidate != null &&
            currentRoom.platform != Platform.DOUYU &&
            currentRoom.platform != Platform.HUYA
        ) {
            val reorderedCandidates = listOf(candidate) + currentStream.candidateUrls.filterNot { it.line.id == line.id }
            val updatedExpiresAt = when (currentRoom.platform) {
                Platform.DOUYIN -> DouyinExtractor.resolveFutureStreamExpireEpochSec(candidate.url)
                Platform.KUAISHOU -> KuaishouExtractor.resolveFutureStreamExpiryEpochSec(candidate.url)
                else -> currentStream.expiresAtEpochSec
            }
            val updatedStream = currentStream.copy(
                currentLine = line,
                url = candidate.url,
                format = candidate.format,
                headers = currentStream.headers + candidate.headers,
                candidateUrls = reorderedCandidates,
                expiresAtEpochSec = updatedExpiresAt
            )
            _liveRoomState.update { it.copy(stream = updatedStream, errorMessage = null) }
            val extractor = registry.get(currentRoom.platform)
            val targetId = streamTargetRoomId(currentRoom)
            playerController.playStream(
                stream = updatedStream,
                onRenewStream = {
                    if (token != activeRoomSessionToken) {
                        null
                    } else {
                        extractor.resolvePlayableStream(
                            roomId = targetId,
                            preferredQualityId = updatedStream.currentQuality.id,
                            preferredLineId = updatedStream.currentLine.id
                        ).getOrNull()?.takeIf { token == activeRoomSessionToken }
                    }
                }
            )
        } else {
            resolveAndPlayStream(
                room = currentRoom,
                preferredQualityId = currentStream?.currentQuality?.id,
                preferredLineId = line.id,
                token = token
            )
        }
    }

    override fun setDecodeMode(mode: DecodeMode) {
        playerController.setDecodeMode(mode)
        appScope.launch {
            prefsRepo.updatePreferences { it.copy(decodeMode = mode) }
        }
    }

    override fun setAspectMode(mode: VideoAspectMode) {
        playerController.setAspectMode(mode)
    }

    override fun setSleepTimer(minutes: Int?) {
        if (minutes == null || minutes <= 0) {
            playerController.cancelSleepTimer()
        } else {
            playerController.setSleepTimer(minutes)
        }
    }

    override fun toggleRecording() {
        val room = _liveRoomState.value.room ?: return
        val stream = _liveRoomState.value.stream ?: return

        if (streamRecorder.isRecording) {
            streamRecorder.prepareStop()
            appScope.launch(Dispatchers.IO) {
                val saved = streamRecorder.stopRecording()
                if (saved != null && persistedRecordingIds.add(saved.id)) {
                    libraryRepo.addRecording(saved)
                }
            }
        } else {
            if (stream.currentQuality.isAudioOnly) return
            val extractor = registry.get(room.platform)
            val targetId = streamTargetRoomId(room)
            streamRecorder.startRecording(
                room = room,
                stream = stream,
                streamRenewer = {
                    val active = _liveRoomState.value.stream ?: stream
                    extractor.resolvePlayableStream(
                        roomId = targetId,
                        preferredQualityId = active.currentQuality.id,
                        preferredLineId = active.currentLine.id
                    ).getOrNull()
                }
            )
        }
    }

    override fun enterPictureInPicture() {
        if (!_liveRoomState.value.isListening) onEnterPiP?.invoke()
    }

    override fun updatePreferences(transform: (AppPreferences) -> AppPreferences) {
        appScope.launch {
            val previousDecode = prefsRepo.preferencesFlow.value.decodeMode
            val previousAutoRefreshOnStall = prefsRepo.preferencesFlow.value.autoRefreshOnStall
            prefsRepo.updatePreferences(transform)
            val updated = prefsRepo.preferencesFlow.value
            if (updated.decodeMode != previousDecode) {
                playerController.setDecodeMode(updated.decodeMode)
            }
            if (updated.autoRefreshOnStall != previousAutoRefreshOnStall) {
                playerController.setAutoRefreshOnStall(updated.autoRefreshOnStall)
            }
        }
    }

    override fun updateDanmakuConfig(transform: (DanmakuConfig) -> DanmakuConfig) {
        appScope.launch {
            prefsRepo.updateDanmakuConfig(transform)
        }
    }

    override fun applyHighRefreshRate(enabled: Boolean) {
        val policy = if (enabled) {
            DisplayRefreshPolicy.HIGH_120HZ
        } else {
            DisplayRefreshPolicy.SAVER_60HZ
        }
        _displayRefreshPolicy.value = policy
    }

    override suspend fun savePlatformCookie(platform: Platform, cookie: String) {
        if (!platform.supportsAccountLogin) return
        val cleaned = cookie.trim()
        if (cleaned.isEmpty()) {
            clearPlatformCookie(platform)
            return
        }
        appScope.async {
            prefsRepo.awaitLoaded()
            sessionCoordinator.resetPlatformCooldowns(platform)
            val enrichedCookie = withContext(Dispatchers.IO) {
                try {
                    registry.get(platform).enrichSavedCookie(cleaned).trim().ifEmpty { cleaned }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    AppLog.w("Auth", "enrichSavedCookie fallback for ${platform.id}: ${t.message}")
                    cleaned
                }
            }
            prefsRepo.setCookie(platform, enrichedCookie)
            if (platform == Platform.DOUYIN) {
                douyinSilentChatClient.close()
            }
            feedCacheCoordinator.invalidatePlatform(platform)
            val health = sessionCoordinator.verifyPlatformSession(platform = platform, force = true)
            if (!health.hasExpiredAlert && health.status != PlatformAuthStatus.NOT_LOGGED_IN) {
                hotUpgradeActiveRoomForPlatform(platform)
            }
        }.await()
    }

    override suspend fun clearPlatformCookie(platform: Platform) {
        sessionCoordinator.resetPlatformCooldowns(platform)
        feedCacheCoordinator.invalidatePlatform(platform)
        if (platform == Platform.BILIBILI) {
            (registry.get(Platform.BILIBILI) as? BilibiliExtractor)?.clearMemoryCaches()
        } else if (platform == Platform.DOUYIN) {
            douyinSilentChatClient.close()
        }
        prefsRepo.clearCookie(platform)
    }

    override suspend fun verifyPlatformSession(
        platform: Platform,
        force: Boolean
    ): PlatformAuthHealth {
        prefsRepo.awaitLoaded()
        return sessionCoordinator.verifyPlatformSession(platform = platform, force = force)
    }

    override suspend fun verifyAllPlatformSessions(
        force: Boolean
    ): Map<Platform, PlatformAuthHealth> {
        prefsRepo.awaitLoaded()
        return sessionCoordinator.verifyAllPlatformSessions(force = force)
    }

    override fun supportsQrLogin(platform: Platform): Boolean {
        return platform.supportsAccountLogin && registry.get(platform) is QrLoginCapable
    }

    override suspend fun createQrLoginSession(platform: Platform): Result<QrLoginSession> =
        withContext(Dispatchers.IO) {
            val qrCapable = registry.get(platform) as? QrLoginCapable
                ?: return@withContext Result.failure(UnsupportedOperationException("${platform.displayName}暂不支持扫码登录，请使用网页登录"))
            qrCapable.createQrLoginSession()
        }

    override suspend fun pollQrLoginSession(
        platform: Platform,
        session: QrLoginSession
    ): Result<QrPollStatus> = withContext(Dispatchers.IO) {
        val qrCapable = registry.get(platform) as? QrLoginCapable
            ?: return@withContext Result.failure(UnsupportedOperationException("${platform.displayName}暂不支持扫码登录"))
        val res = qrCapable.pollQrLoginSession(session)
        res.getOrNull()?.let { status ->
            if (status is QrPollStatus.Success && status.cookie.isNotBlank()) {
                appScope.async(Dispatchers.IO) {
                    prefsRepo.awaitLoaded()
                    sessionCoordinator.resetPlatformCooldowns(platform)
                    val rawTrimmed = status.cookie.trim()
                    val enrichedCookie = try {
                        registry.get(platform).enrichSavedCookie(rawTrimmed).trim().ifEmpty { rawTrimmed }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        AppLog.w("Auth", "QR enrichSavedCookie fallback for ${platform.id}: ${t.message}")
                        rawTrimmed
                    }
                    prefsRepo.setCookie(platform, enrichedCookie)
                    feedCacheCoordinator.invalidatePlatform(platform)
                    val verified = sessionCoordinator.verifyPlatformSession(platform = platform, force = true)
                    val qrSummary = status.userSummary.trim()
                    if (qrSummary.isNotEmpty() && verified.accountName.isBlank()) {
                        val latestCookie = prefsRepo.getCookie(platform)
                        prefsRepo.updateAuthHealth(platform, expectedCookie = latestCookie) { prev ->
                            prev.copy(
                                platform = platform,
                                status = if (prev.status == PlatformAuthStatus.UNVERIFIED) {
                                    PlatformAuthStatus.VALID
                                } else {
                                    prev.status
                                },
                                accountName = qrSummary
                            )
                        }
                    } else if (verified.status == PlatformAuthStatus.UNVERIFIED) {
                        // Transient network hiccup right after confirmed QR scan: honor confirmed QR session
                        val now = System.currentTimeMillis()
                        val latestCookie = prefsRepo.getCookie(platform)
                        prefsRepo.updateAuthHealth(platform, expectedCookie = latestCookie) { prev ->
                            prev.copy(
                                platform = platform,
                                status = PlatformAuthStatus.VALID,
                                accountName = qrSummary.ifBlank { prev.accountName },
                                statusMessage = "",
                                lastCheckedAtEpochMs = now,
                                lastVerifiedValidAtEpochMs = now
                            )
                        }
                    }
                    hotUpgradeActiveRoomForPlatform(platform)
                }.await()
            }
        }
        res
    }

    override suspend fun exportBackupJson(): Result<String> = withContext(Dispatchers.IO) {
        runCatchingSuspend { backupManager.exportBackupJson() }
    }

    override suspend fun previewBackup(uri: Uri): Result<BackupPreview> =
        backupManager.previewFromUri(appContext, uri)

    override suspend fun restoreBackup(preview: BackupPreview, merge: Boolean): Result<Int> =
        // Once confirmed, finish the two DataStore writes even if the settings screen closes.
        appScope.async(Dispatchers.IO) { backupManager.restore(preview, merge) }.await()

    override fun checkForUpdate(githubToken: String) {
        silentStartupUpdateCheckActive = false
        appScope.launch {
            val prefs = preferences.value
            val token = githubToken.ifBlank { prefs.githubToken }
            if (githubToken.isNotBlank() && githubToken != prefs.githubToken) {
                prefsRepo.updatePreferences { it.copy(githubToken = githubToken.trim()) }
            }
            val owner = prefs.githubOwner.ifBlank { BuildConfig.GITHUB_OWNER }
            val repo = prefs.githubRepo.ifBlank { BuildConfig.GITHUB_REPO }
            updater.checkForUpdate(owner = owner, repo = repo, githubToken = token, force = true)
        }
    }

    override fun downloadUpdate(info: ReleaseUpdateInfo, githubToken: String) {
        appScope.launch {
            val prefs = preferences.value
            val token = githubToken.ifBlank { prefs.githubToken }
            updater.downloadUpdate(info = info, githubToken = token)
        }
    }

    override fun installUpdate(apkFilePath: String) {
        val apkFile = File(apkFilePath)
        if (!apkFile.exists()) return
        val intent = updater.installApk(apkFile)
        val launcher = onLaunchIntent
        if (launcher != null) {
            launcher(intent)
        } else {
            appContext.startActivity(intent)
        }
    }

    companion object {
        private const val CHAT_HISTORY_CAPACITY = 200
        private const val CHAT_BATCH_WINDOW_MS = 110L
        private const val SELF_ECHO_DEDUPE_WINDOW_MS = 8_000L
        private const val POPULARITY_THROTTLE_MS = 2_000L
        private const val ROOM_RECHECK_MS = 5_000L
        private const val LTPO_STEP_DOWN_DEBOUNCE_MS = 3_500L
        internal const val EXPLORE_CACHE_TTL_MS = 90_000L
        internal const val CATEGORIES_CACHE_TTL_MS = 600_000L
        internal const val MAX_CATEGORY_ROOMS_CACHE_ENTRIES = 16
        internal const val MIN_AUTO_FOLLOWED_REFRESH_GAP_MS = 25_000L
        internal const val SILENT_UPDATE_CHECK_COOLDOWN_MS = 60_000L
    }
}

/**
 * Bounded, thread-safe in-memory feed & category TTL caches with in-flight [Deferred] coalescing,
 * `onTrimMemory` / cookie-change invalidation, and automatic followed-rooms refresh throttling.
 */
internal class UiFeedCacheCoordinator(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long
) {
    private data class TimedEntry<T>(
        val value: T,
        val cachedAtMs: Long
    )

    private val cacheLock = Any()
    private var globalEpoch: Long = 0L
    private var anyPlatformEpoch: Long = 0L
    private val platformEpochs = HashMap<Platform, Long>()

    private val explorePage1Cache = HashMap<Platform?, TimedEntry<List<LiveRoom>>>()
    private val inFlightExplorePage1 = HashMap<Platform?, Deferred<Result<List<LiveRoom>>>>()

    private val categoriesCache = HashMap<Platform, TimedEntry<List<LiveCategoryGroup>>>()
    private val inFlightCategories = HashMap<Platform, Deferred<Result<List<LiveCategoryGroup>>>>()

    private val categoryRoomsPage1Cache = object : LinkedHashMap<Pair<Platform, String>, TimedEntry<List<LiveRoom>>>(
        16,
        0.75f,
        true
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<Pair<Platform, String>, TimedEntry<List<LiveRoom>>>?
        ): Boolean = size > RealStreamUiBridge.MAX_CATEGORY_ROOMS_CACHE_ENTRIES
    }
    private val inFlightCategoryRoomsPage1 =
        HashMap<Pair<Platform, String>, Deferred<Result<List<LiveRoom>>>>()

    private val followedRefreshLock = Any()
    private var inFlightFollowedRefresh: Deferred<Result<List<LiveRoom>>>? = null

    @Volatile
    var lastFollowedRefreshCompletedAtMs: Long = 0L
        private set

    private val silentUpdateLock = Any()
    private var lastSilentUpdateKey: String = ""
    private var lastSilentUpdateAtMs: Long = 0L

    private fun currentEpochFor(platform: Platform?): Pair<Long, Long> {
        val g = globalEpoch
        val p = if (platform != null) (platformEpochs[platform] ?: 0L) else anyPlatformEpoch
        return g to p
    }

    private fun isSameEpoch(platform: Platform?, snapshot: Pair<Long, Long>): Boolean {
        if (globalEpoch != snapshot.first) return false
        val currentPlatformEpoch =
            if (platform != null) (platformEpochs[platform] ?: 0L) else anyPlatformEpoch
        if (currentPlatformEpoch != snapshot.second) return false
        return true
    }

    fun cancelNonCriticalInFlightRefreshes() {
        val toCancel = ArrayList<Deferred<*>>()
        synchronized(cacheLock) {
            toCancel.addAll(inFlightExplorePage1.values)
            inFlightExplorePage1.clear()
            toCancel.addAll(inFlightCategories.values)
            inFlightCategories.clear()
            toCancel.addAll(inFlightCategoryRoomsPage1.values)
            inFlightCategoryRoomsPage1.clear()
        }
        synchronized(followedRefreshLock) {
            inFlightFollowedRefresh?.let { toCancel.add(it) }
            inFlightFollowedRefresh = null
        }
        for (job in toCancel) {
            job.cancel()
        }
    }

    fun clearAll() {
        synchronized(cacheLock) {
            globalEpoch += 1L
            anyPlatformEpoch += 1L
            explorePage1Cache.clear()
            inFlightExplorePage1.clear()
            categoriesCache.clear()
            inFlightCategories.clear()
            categoryRoomsPage1Cache.clear()
            inFlightCategoryRoomsPage1.clear()
        }
    }

    fun invalidatePlatform(platform: Platform) {
        synchronized(cacheLock) {
            platformEpochs[platform] = (platformEpochs[platform] ?: 0L) + 1L
            anyPlatformEpoch += 1L
            explorePage1Cache.remove(platform)
            explorePage1Cache.remove(null)
            inFlightExplorePage1.remove(platform)
            inFlightExplorePage1.remove(null)
            categoriesCache.remove(platform)
            inFlightCategories.remove(platform)
            val iter = categoryRoomsPage1Cache.entries.iterator()
            while (iter.hasNext()) {
                if (iter.next().key.first == platform) {
                    iter.remove()
                }
            }
            val inFlightIter = inFlightCategoryRoomsPage1.entries.iterator()
            while (inFlightIter.hasNext()) {
                if (inFlightIter.next().key.first == platform) {
                    inFlightIter.remove()
                }
            }
        }
    }

    suspend fun loadExploreRooms(
        platform: Platform?,
        page: Int,
        forceRefresh: Boolean,
        annotator: (List<LiveRoom>) -> List<LiveRoom>,
        fetcher: suspend () -> Result<List<LiveRoom>>
    ): Result<List<LiveRoom>> {
        if (page != 1) {
            return withContext(ioDispatcher) {
                fetcher().map(annotator)
            }
        }

        val deferred: Deferred<Result<List<LiveRoom>>> = synchronized(cacheLock) {
            val now = clockMs()
            if (!forceRefresh) {
                val cached = explorePage1Cache[platform]
                if (cached != null && (now - cached.cachedAtMs) in 0 until RealStreamUiBridge.EXPLORE_CACHE_TTL_MS) {
                    return Result.success(annotator(cached.value))
                }
                val existing = inFlightExplorePage1[platform]
                if (existing != null && existing.isActive) {
                    existing
                } else {
                    startExplorePage1FetchLocked(platform, fetcher)
                }
            } else {
                startExplorePage1FetchLocked(platform, fetcher)
            }
        }

        return try {
            deferred.await().map(annotator)
        } catch (ce: CancellationException) {
            currentCoroutineContext().ensureActive()
            Result.failure(IOException("已切至后台，已中断列表加载", ce))
        }
    }

    private fun startExplorePage1FetchLocked(
        platform: Platform?,
        fetcher: suspend () -> Result<List<LiveRoom>>
    ): Deferred<Result<List<LiveRoom>>> {
        val epochSnapshot = currentEpochFor(platform)
        lateinit var created: Deferred<Result<List<LiveRoom>>>
        created = scope.async(ioDispatcher) {
            try {
                val res = try {
                    fetcher()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Result.failure(t)
                }
                val rooms = res.getOrNull()
                if (!rooms.isNullOrEmpty()) {
                    synchronized(cacheLock) {
                        if (isSameEpoch(platform, epochSnapshot)) {
                            explorePage1Cache[platform] = TimedEntry(rooms, clockMs())
                        }
                    }
                }
                res
            } finally {
                synchronized(cacheLock) {
                    if (inFlightExplorePage1[platform] === created) {
                        inFlightExplorePage1.remove(platform)
                    }
                }
            }
        }
        inFlightExplorePage1[platform] = created
        return created
    }

    suspend fun loadCategories(
        platform: Platform,
        forceRefresh: Boolean,
        fetcher: suspend () -> Result<List<LiveCategoryGroup>>
    ): Result<List<LiveCategoryGroup>> {
        val deferred: Deferred<Result<List<LiveCategoryGroup>>> = synchronized(cacheLock) {
            val now = clockMs()
            if (!forceRefresh) {
                val cached = categoriesCache[platform]
                if (cached != null && (now - cached.cachedAtMs) in 0 until RealStreamUiBridge.CATEGORIES_CACHE_TTL_MS) {
                    return Result.success(cached.value)
                }
                val existing = inFlightCategories[platform]
                if (existing != null && existing.isActive) {
                    existing
                } else {
                    startCategoriesFetchLocked(platform, fetcher)
                }
            } else {
                startCategoriesFetchLocked(platform, fetcher)
            }
        }
        return try {
            deferred.await()
        } catch (ce: CancellationException) {
            currentCoroutineContext().ensureActive()
            Result.failure(IOException("已切至后台，已中断分区加载", ce))
        }
    }

    private fun startCategoriesFetchLocked(
        platform: Platform,
        fetcher: suspend () -> Result<List<LiveCategoryGroup>>
    ): Deferred<Result<List<LiveCategoryGroup>>> {
        val epochSnapshot = currentEpochFor(platform)
        lateinit var created: Deferred<Result<List<LiveCategoryGroup>>>
        created = scope.async(ioDispatcher) {
            try {
                val res = try {
                    fetcher()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Result.failure(t)
                }
                val groups = res.getOrNull()
                if (!groups.isNullOrEmpty()) {
                    synchronized(cacheLock) {
                        if (isSameEpoch(platform, epochSnapshot)) {
                            categoriesCache[platform] = TimedEntry(groups, clockMs())
                        }
                    }
                }
                res
            } finally {
                synchronized(cacheLock) {
                    if (inFlightCategories[platform] === created) {
                        inFlightCategories.remove(platform)
                    }
                }
            }
        }
        inFlightCategories[platform] = created
        return created
    }

    suspend fun loadCategoryRooms(
        category: LiveCategory,
        page: Int,
        forceRefresh: Boolean,
        annotator: (List<LiveRoom>) -> List<LiveRoom>,
        fetcher: suspend () -> Result<List<LiveRoom>>
    ): Result<List<LiveRoom>> {
        if (page != 1) {
            return withContext(ioDispatcher) {
                fetcher().map(annotator)
            }
        }

        val key = category.platform to category.uniqueKey
        val deferred: Deferred<Result<List<LiveRoom>>> = synchronized(cacheLock) {
            val now = clockMs()
            if (!forceRefresh) {
                val cached = categoryRoomsPage1Cache[key]
                if (cached != null && (now - cached.cachedAtMs) in 0 until RealStreamUiBridge.EXPLORE_CACHE_TTL_MS) {
                    return Result.success(annotator(cached.value))
                }
                val existing = inFlightCategoryRoomsPage1[key]
                if (existing != null && existing.isActive) {
                    existing
                } else {
                    startCategoryRoomsPage1FetchLocked(key, fetcher)
                }
            } else {
                startCategoryRoomsPage1FetchLocked(key, fetcher)
            }
        }
        return try {
            deferred.await().map(annotator)
        } catch (ce: CancellationException) {
            currentCoroutineContext().ensureActive()
            Result.failure(IOException("已切至后台，已中断分区房间加载", ce))
        }
    }

    private fun startCategoryRoomsPage1FetchLocked(
        key: Pair<Platform, String>,
        fetcher: suspend () -> Result<List<LiveRoom>>
    ): Deferred<Result<List<LiveRoom>>> {
        val epochSnapshot = currentEpochFor(key.first)
        lateinit var created: Deferred<Result<List<LiveRoom>>>
        created = scope.async(ioDispatcher) {
            try {
                val res = try {
                    fetcher()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Result.failure(t)
                }
                val rooms = res.getOrNull()
                if (!rooms.isNullOrEmpty()) {
                    synchronized(cacheLock) {
                        if (isSameEpoch(key.first, epochSnapshot)) {
                            categoryRoomsPage1Cache[key] = TimedEntry(rooms, clockMs())
                        }
                    }
                }
                res
            } finally {
                synchronized(cacheLock) {
                    if (inFlightCategoryRoomsPage1[key] === created) {
                        inFlightCategoryRoomsPage1.remove(key)
                    }
                }
            }
        }
        inFlightCategoryRoomsPage1[key] = created
        return created
    }

    fun markFollowedRefreshCompletedNow() {
        synchronized(followedRefreshLock) {
            lastFollowedRefreshCompletedAtMs = clockMs()
        }
    }

    suspend fun refreshFollowedRooms(
        force: Boolean,
        currentFollowedProvider: () -> List<LiveRoom>,
        fetcher: suspend () -> Result<List<LiveRoom>>
    ): Result<List<LiveRoom>> {
        val deferred: Deferred<Result<List<LiveRoom>>> = synchronized(followedRefreshLock) {
            val active = inFlightFollowedRefresh
            if (active != null && active.isActive) {
                active
            } else {
                val now = clockMs()
                val lastDone = lastFollowedRefreshCompletedAtMs
                if (!force &&
                    lastDone > 0L &&
                    (now - lastDone) in 0 until RealStreamUiBridge.MIN_AUTO_FOLLOWED_REFRESH_GAP_MS
                ) {
                    CompletableDeferred(Result.success(currentFollowedProvider()))
                } else {
                    lateinit var created: Deferred<Result<List<LiveRoom>>>
                    created = scope.async(ioDispatcher) {
                        var completedNormally = false
                        try {
                            val res = try {
                                fetcher()
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                Result.failure(t)
                            }
                            completedNormally = true
                            res
                        } finally {
                            synchronized(followedRefreshLock) {
                                if (completedNormally) {
                                    lastFollowedRefreshCompletedAtMs = clockMs()
                                }
                                if (inFlightFollowedRefresh === created) {
                                    inFlightFollowedRefresh = null
                                }
                            }
                        }
                    }
                    inFlightFollowedRefresh = created
                    created
                }
            }
        }
        return try {
            deferred.await()
        } catch (ce: CancellationException) {
            currentCoroutineContext().ensureActive()
            Result.success(currentFollowedProvider())
        }
    }

    fun tryAcquireSilentUpdateCheckSlot(repoAndTokenKey: String): Boolean =
        synchronized(silentUpdateLock) {
            val now = clockMs()
            if (repoAndTokenKey == lastSilentUpdateKey &&
                lastSilentUpdateAtMs > 0L &&
                (now - lastSilentUpdateAtMs) in 0 until RealStreamUiBridge.SILENT_UPDATE_CHECK_COOLDOWN_MS
            ) {
                false
            } else {
                lastSilentUpdateKey = repoAndTokenKey
                lastSilentUpdateAtMs = now
                true
            }
        }
}
