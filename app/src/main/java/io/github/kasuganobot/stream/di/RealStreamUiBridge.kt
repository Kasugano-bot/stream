package io.github.kasuganobot.stream.di

import android.content.ComponentCallbacks2
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import android.net.Uri
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.ExoPlayer
import io.github.kasuganobot.stream.BuildConfig
import io.github.kasuganobot.stream.PureStreamApp
import io.github.kasuganobot.stream.core.log.AppLog
import io.github.kasuganobot.stream.core.media.TV_FULL_HD_RANK
import io.github.kasuganobot.stream.core.media.TV_FULL_HD_UNAVAILABLE
import io.github.kasuganobot.stream.core.media.rankedVideoQuality
import io.github.kasuganobot.stream.core.model.AppPreferences
import io.github.kasuganobot.stream.core.model.BackupPreview
import io.github.kasuganobot.stream.core.model.DanmakuConfig
import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.DanmakuMessage
import io.github.kasuganobot.stream.core.model.DecodeMode
import io.github.kasuganobot.stream.core.model.DirectRoomTarget
import io.github.kasuganobot.stream.core.model.LiveCategory
import io.github.kasuganobot.stream.core.model.LiveCategoryGroup
import io.github.kasuganobot.stream.core.model.FollowGroup
import io.github.kasuganobot.stream.core.model.FollowGroupEdit
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.matchesRoomId
import io.github.kasuganobot.stream.core.model.matchesSameRoom
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlatformAuthHealth
import io.github.kasuganobot.stream.core.model.PlatformAuthStatus
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.model.RecordedVideoItem
import io.github.kasuganobot.stream.core.model.RecordingState
import io.github.kasuganobot.stream.core.model.ReleaseUpdateInfo
import io.github.kasuganobot.stream.core.model.StreamFormat
import io.github.kasuganobot.stream.core.model.StreamLine
import io.github.kasuganobot.stream.core.model.StreamQuality
import io.github.kasuganobot.stream.core.model.VideoAspectMode
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.network.runCatchingCancellable
import io.github.kasuganobot.stream.core.platform.DanmakuClient
import io.github.kasuganobot.stream.core.platform.LivePlatformExtractor
import io.github.kasuganobot.stream.core.platform.LivePlatformRegistry
import io.github.kasuganobot.stream.core.platform.LiveStreamEmptyException
import io.github.kasuganobot.stream.core.platform.QrLoginCapable
import io.github.kasuganobot.stream.core.platform.QrLoginSession
import io.github.kasuganobot.stream.core.platform.QrPollStatus
import io.github.kasuganobot.stream.core.platform.RoomPageResult
import io.github.kasuganobot.stream.core.platform.RoomUnavailableException
import io.github.kasuganobot.stream.core.text.LiveTextUtils
import io.github.kasuganobot.stream.danmaku.DanmakuFilter
import io.github.kasuganobot.stream.danmaku.DanmakuStage
import io.github.kasuganobot.stream.data.AppPreferencesRepository
import io.github.kasuganobot.stream.data.BackupManager
import io.github.kasuganobot.stream.data.UserLibraryRepository
import io.github.kasuganobot.stream.platform.bilibili.BilibiliExtractor
import io.github.kasuganobot.stream.platform.douyin.DouyinExtractor
import io.github.kasuganobot.stream.platform.douyu.DouyuExtractor
import io.github.kasuganobot.stream.platform.huya.HuyaExtractor
import io.github.kasuganobot.stream.platform.kick.KickExtractor
import io.github.kasuganobot.stream.platform.kuaishou.KuaishouExtractor
import io.github.kasuganobot.stream.platform.twitch.TwitchExtractor
import io.github.kasuganobot.stream.player.LivePlaybackServiceController
import io.github.kasuganobot.stream.player.LiveVideoSurface
import io.github.kasuganobot.stream.player.StreamPlayerController
import io.github.kasuganobot.stream.player.StreamRenewResult
import io.github.kasuganobot.stream.player.diagnostics.MixedPower
import io.github.kasuganobot.stream.player.diagnostics.PlaybackMonitor
import io.github.kasuganobot.stream.player.diagnostics.Visibility
import io.github.kasuganobot.stream.player.diagnostics.advertisedFrameRate
import io.github.kasuganobot.stream.player.flvDeadline
import io.github.kasuganobot.stream.recorder.LiveStreamRecorder
import io.github.kasuganobot.stream.recorder.RecordingStopReason
import io.github.kasuganobot.stream.ui.DisplayRefreshPolicy
import io.github.kasuganobot.stream.ui.LiveRoomUiState
import io.github.kasuganobot.stream.ui.OpeningNetworkWait
import io.github.kasuganobot.stream.ui.LiveStreamTelemetryUi
import io.github.kasuganobot.stream.ui.StreamUiBridge
import io.github.kasuganobot.stream.ui.UiUpdateState
import io.github.kasuganobot.stream.ui.snapshotMapped
import io.github.kasuganobot.stream.updater.GithubReleaseUpdater
import io.github.kasuganobot.stream.updater.UpdateDownloadState
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun retainPlaybackOnDestroy(
    changingConfiguration: Boolean, finishing: Boolean, inPiP: Boolean, serviceOwnsPlayback: Boolean
): Boolean = changingConfiguration || (!finishing && !inPiP && serviceOwnsPlayback)

// Use the same timestamp conventions as initial playback. Some CDNs put an
// issue time immediately before the real expiry, so try remaining fields too.
internal fun lineExpiryEpochSec(
    platform: Platform,
    url: String,
    previous: Long?,
    nowSec: Long = System.currentTimeMillis() / 1000L
): Long? {
    val resolved = when (platform) {
        Platform.DOUYIN -> DouyinExtractor.resolveFutureStreamExpireEpochSec(url, nowSec)
        Platform.KUAISHOU -> KuaishouExtractor.resolveFutureStreamExpiryEpochSec(url, nowSec)
        else -> return previous
    }
    return resolved ?: LiveTextUtils.parseCdnExpiryEpochSec(url, nowSec)
}

/** Null means the explicit choice needs a fresh resolution, never a silent switch to another CDN. */
internal fun PlayableStream.cachedLineForPlayback(
    line: StreamLine, nowSec: Long = System.currentTimeMillis() / 1000L
): PlayableStream? {
    if (platform == Platform.DOUYU || platform == Platform.HUYA) return null
    val candidate = candidateUrls.firstOrNull { it.line.id == line.id } ?: return null
    if (candidate.url.isBlank()) return null
    val expiry = when {
        platform == Platform.BILIBILI -> flvDeadline(this, candidate.url).takeUnless { it == Long.MAX_VALUE }
        else -> lineExpiryEpochSec(platform, candidate.url, expiresAtEpochSec, nowSec)
    }
    // Keep enough time for a connection. The FLV source rechecks just before opening.
    if (expiry != null && expiry <= nowSec + 5L) return null
    if (candidate.format == StreamFormat.FLV && flvDeadline(this, candidate.url) <= nowSec + 5L) return null
    return copy(
        currentLine = candidate.line,
        url = candidate.url,
        format = candidate.format,
        // The FLV source applies per-line headers at open. Promoting them into shared headers
        // here would send the selected CDN's headers to every other candidate on failover.
        headers = if (candidate.format == StreamFormat.FLV) headers else headers + candidate.headers,
        candidateUrls = listOf(candidate) + candidateUrls.filterNot { it.url.trim() == candidate.url.trim() },
        expiresAtEpochSec = expiry,
        hasExternalDemuxedAudio = candidate.hasExternalDemuxedAudio
    )
}

internal fun playbackRefreshPolicy(
    highRefresh: Boolean, idle: Boolean, movingChat: Boolean, inPiP: Boolean, fps: Float, quality: String? = null
): DisplayRefreshPolicy {
    if (!highRefresh) return DisplayRefreshPolicy.SAVER_60HZ
    if (!idle || movingChat && !inPiP) return DisplayRefreshPolicy.HIGH_120HZ
    val cadence = fps.takeIf { it > 0f } ?: advertisedFrameRate(quality)?.toFloat() ?: 0f
    return if (cadence > 65f) DisplayRefreshPolicy.HIGH_120HZ else DisplayRefreshPolicy.ADAPTIVE_VIDEO_60HZ
}

// TV has no separate chat panel. Wait for confirmed room metadata and a video
// source so a cached alias, failed lookup or stopped player never opens a socket.
internal fun LiveRoomUiState.tvDanmakuRoom(enabled: Boolean, foreground: Boolean): LiveRoom? {
    if (!enabled || !foreground || isInPictureInPicture || !canResumeRoom || isLoadingRoom ||
        !wantsPlayback || isListening || errorMessage != null || resolveRetryAtMs != null
    ) return null
    val video = stream ?: return null
    return room?.takeIf {
        it.matchesRoomId(video.platform, video.roomId) || it.matchesRoomId(video.platform, video.realRoomId)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun tvDanmakuTargets(
    states: Flow<LiveRoomUiState>, foreground: Flow<Boolean>, config: Flow<DanmakuConfig>
): Flow<LiveRoom?> = config.map { it.enabled }.distinctUntilChanged().flatMapLatest { enabled ->
    // Always deliver the explicit stop. A foreground callback may have opened a
    // session before the corresponding non-null target reached this collector.
    if (!enabled) flowOf(null)
    else combine(states, foreground) { state, visible -> state.tvDanmakuRoom(enabled, visible) }
        .distinctUntilChanged()
}

internal fun bilibiliQualityForRank(rank: Int, isTv: Boolean = BuildConfig.IS_TV): String? = when {
    rank <= 0 -> null
    rank == 1 || (isTv && rank == TV_FULL_HD_RANK) -> BilibiliExtractor.QN_BLURAY.toString()
    rank == 2 -> BilibiliExtractor.QN_ULTRA.toString()
    else -> BilibiliExtractor.QN_SMOOTH.toString()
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
    val updater by lazy { GithubReleaseUpdater(appContext, NetworkClientFactory.apiClient) }

    val bilibiliExtractor = BilibiliExtractor(prefsRepo, NetworkClientFactory.apiClient)
    val huyaExtractor = HuyaExtractor(prefsRepo, NetworkClientFactory.apiClient)
    val douyuExtractor = DouyuExtractor(prefsRepo, NetworkClientFactory.apiClient)
    val douyinExtractor = DouyinExtractor(prefsRepo, NetworkClientFactory.apiClient)
    val kuaishouExtractor = KuaishouExtractor(prefsRepo, NetworkClientFactory.apiClient)
    val twitchExtractor = TwitchExtractor(NetworkClientFactory.apiClient, networkPeriod = ::networkPeriod)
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

    private val accountChanges = Platform.entries.associateWith { PlatformAccountChanges() }
    internal val sessionCoordinator = PlatformSessionCoordinator(
        authStore = prefsRepo,
        registry = registry,
        ioDispatcher = Dispatchers.IO,
        nowEpochMsProvider = { System.currentTimeMillis() },
        monotonicNowMsProvider = { monotonicNowMs() }
    )

    private val recordingIndex = RecordingIndexWriter(libraryRepo::addRecording) { error ->
        notifyLibrarySaveError("录像已保存，未能更新录像列表", error)
    }
    private fun networkPeriod(): Any? = playerController.validatedNetwork.value

    val playerController = StreamPlayerController(appContext, NetworkClientFactory.streamCallFactory)
    val streamRecorder = LiveStreamRecorder(
        context = appContext,
        callFactory = NetworkClientFactory.streamCallFactory,
        tapProvider = playerController,
        onSaved = { item -> appScope.launch(Dispatchers.IO) { recordingIndex.save(item) } }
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

    override val recordingProgress = streamRecorder.state
    override val sleepTimer = playerController.sleepTimer

    private val chatSequence = ChatSequence()
    private val chatGeneration = MutableStateFlow(0L)
    private val chatHistory = ChatHistory()
    override val liveChatMessages = chatHistory.messages

    private val _streamTelemetry = MutableStateFlow(LiveStreamTelemetryUi())
    override val streamTelemetry: StateFlow<LiveStreamTelemetryUi> = _streamTelemetry.asStateFlow()
    override fun playbackDetails() = playerController.playbackDetails()

    private val _isCinemaVideoOnly = MutableStateFlow(false)
    private val touchingWindow = MutableStateFlow(false)
    private val _isDanmakuActivelyAnimating = MutableStateFlow(false)
    private val _activeVideoFps = MutableStateFlow(0f)
    private var lastVideoQualityId: String? = null
    @Volatile private var tvFullHd: TvFullHdSession? = null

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

    private val roomSessionTokenSeq = AtomicLong(0L)
    @Volatile
    internal var activeRoomSessionToken: Long = 0L
        private set
    private val playbackIntent = RoomPlaybackIntent()

    // The TV app pauses on Home and has no foreground service or notification controls.
    private val playbackServiceController = if (BuildConfig.IS_TV) null else LivePlaybackServiceController(
        context = appContext,
        playerController = playerController,
        backgroundPlayFlow = prefsRepo.preferencesFlow.map { it.backgroundPlay }.distinctUntilChanged(),
        roomActiveFlow = _liveRoomState.map { it.room != null }.distinctUntilChanged(),
        initialBackgroundPlay = prefsRepo.preferencesFlow.value.backgroundPlay,
        initialRoomActive = false,
        onCloseRoom = { dismissLiveRoomFromSystem("media_notification_close") },
        roomSession = { activeRoomSessionToken },
        reconcileBackgroundPlayback = ::reconcileBackgroundPlayback,
        scope = appScope
    )

    private fun ownsBackgroundPlayback(): Boolean = playbackServiceController?.ownsBackgroundPlayback() == true

    private val _danmakuBus = MutableSharedFlow<DanmakuMessage>(
        replay = 0,
        extraBufferCapacity = if (BuildConfig.IS_TV) 64 else 256,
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

    private val _isAppInForeground = MutableStateFlow(true)
    private val feedVisible = combine(_isAppInForeground, _liveRoomState) { foreground, state ->
        foreground && state.room == null && !state.isInPictureInPicture
    }
    @Volatile
    private var danmakuSuspendedForPiP = false
    @Volatile
    private var danmakuSuspendedForBackground = false

    private val fallbackNanoOrigin = System.nanoTime()

    internal val feedCacheCoordinator = UiFeedCacheCoordinator(
        scope = appScope,
        ioDispatcher = Dispatchers.IO,
        clockMs = { monotonicNowMs() }
    )

    private val didRunStartupUpdateCheck = AtomicBoolean(false)
    private val didCompleteColdStartAuthInspect = AtomicBoolean(false)

    private var roomSessionJob: Job? = null
    private var foregroundAuthRecheckJob: Job? = null
    private var streamResolveJob: Job? = null
    private var danmakuSessionJob: Job? = null
    @Volatile
    private var activeDanmakuClient: DanmakuClient? = null

    private fun launchLibraryWrite(
        errorMessage: String? = null,
        write: suspend () -> Unit
    ) {
        appScope.launch {
            val _ = executeBridgeMutation(onError = { error ->
                if (errorMessage == null) AppLog.w("Library", "Could not save history", error)
                else notifyLibrarySaveError(errorMessage, error)
            }, block = write)
        }
    }

    private fun notifyLibrarySaveError(message: String, error: Throwable) {
        AppLog.w("Library", message, error)
        appScope.launch(Dispatchers.Main.immediate) {
            val _ = runCatching {
                Toast.makeText(appContext, "$message，请检查存储空间", Toast.LENGTH_SHORT).show()
            }
        }
    }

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

    private fun nextRoomSessionToken(): Long {
        tvFullHd = null
        val next = roomSessionTokenSeq.incrementAndGet()
        activeRoomSessionToken = next
        return next
    }

    override val videoAndDanmakuContent: @androidx.compose.runtime.Composable (Modifier) -> Unit = { modifier ->
        val danmakuConfig by danmakuConfigFlow.collectAsState(
            initial = remember { preferences.snapshotMapped { it.danmakuConfig } }
        )
        val isInPiP by isInPiPFlow.collectAsState(
            initial = remember { _liveRoomState.snapshotMapped { it.isInPictureInPicture } }
        )
        Box(modifier = modifier) {
            LiveVideoSurface(
                controller = playerController,
                modifier = Modifier.fillMaxSize(),
                allowZoom = !BuildConfig.IS_TV && !isInPiP
            )
            if (BuildConfig.IS_TV && !danmakuConfig.enabled) return@Box
            val isDanmakuPaused by isDanmakuPausedFlow.collectAsState(
                initial = remember { _liveRoomState.snapshotMapped { !it.isPlaying } }
            )
            val wantsPlayback by playerController.wantsActivePlayback.collectAsState()
            val generation by chatGeneration.collectAsState()
            // Drop already flying sprites on a rule change without touching the video surface.
            val filters by danmakuFiltersFlow.collectAsState(
                initial = remember { preferences.snapshotMapped { it.danmakuFilters } }
            )
            // A deliberate stop releases the stage and its frozen sprites. Transient
            // buffering or a phone call only pauses the existing animation.
            if (!isInPiP && wantsPlayback) key(filters, generation) {
                DanmakuStage(
                    messages = incomingDanmakuFlow,
                    config = danmakuConfig,
                    isPaused = isDanmakuPaused,
                    modifier = Modifier.fillMaxSize(),
                    isVisible = !isInPiP,
                    onActiveStateChanged = { active -> setDanmakuActiveWork(active) }
                )
            }
        }
    }

    init {
        if (BuildConfig.IS_TV) {
            appScope.launch {
                tvDanmakuTargets(_liveRoomState, _isAppInForeground, danmakuConfigFlow).collect {
                    // Read current values again in case a room switch or Home overtook
                    // a queued settings update. Never retain the previous room in a job.
                    val target = currentTvDanmakuRoom()
                    if (target == null) stopDanmakuSession()
                    else if (activeDanmakuClient == null) startDanmakuSession(target)
                }
            }
        } else {
            appScope.launch { chatHistory.observePanel() }
        }
        // Reconcile any interrupted two-phase backup restore transaction on startup
        appScope.launch(Dispatchers.IO) {
            try {
                backupManager.reconcilePendingRestore()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                AppLog.w("Backup", "Deferred startup pending backup reconciliation: ${t.message}", t)
            }
        }

        // Sync initial decode mode & stall auto-refresh setting from persisted user preferences
        playerController.setDecodeMode(prefsRepo.preferencesFlow.value.decodeMode)
        playerController.setAutoRefreshOnStall(prefsRepo.preferencesFlow.value.autoRefreshOnStall)
        playerController.onSleepTimerExpired = ::cancelPlaybackIntent
        playerController.onMediaPlaybackRequest = { playing ->
            if (playing) playbackIntent.request() else cancelPlaybackIntent()
        }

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
            playerController.wantsActivePlayback.collect { wants ->
                if (!wants) tvFullHd?.resetFrameWindow()
                _liveRoomState.update { it.copy(wantsPlayback = wants) }
            }
        }
        appScope.launch {
            playerController.isPlaying.collect { playing ->
                // Some decoders only report a large batch of drops at the next keyframe,
                // just as Media3 re-enters BUFFERING. Keep a bounded window across that gap.
                if (!playing && tvFullHd != null &&
                    playerController.exoPlayer.value?.playbackState != Player.STATE_BUFFERING
                ) tvFullHd?.resetFrameWindow()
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
                _liveRoomState.update { state ->
                    if (err != null) {
                        state.copy(
                            errorMessage = err,
                            isResolveError = false,
                            resolveRetryAtMs = null
                        )
                    } else if (state.isResolveError || state.roomDetailFailed) {
                        state
                    } else {
                        state.copy(errorMessage = null)
                    }
                }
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
            playerController.activePlaybackLine.collect { line ->
                _liveRoomState.update { it.copy(activePlaybackLine = line) }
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
            playerController.streamTelemetry.collect { sample ->
                _streamTelemetry.value = LiveStreamTelemetryUi(
                    mediaBitrateBps = sample.mediaBitrateBps,
                    networkBytesPerSec = sample.networkBytesPerSec,
                    renderedFps = sample.renderedFps,
                    hasSample = sample.hasSample
                )
                if (BuildConfig.IS_TV && tvFullHd != null) {
                    if (!sample.hasSample || !playerController.isSoftwareDecodingActive.value) {
                        tvFullHd?.resetFrameWindow()
                    } else {
                        playerController.exoPlayer.value?.let { checkTvFullHd(it, sampleDrops = true) }
                    }
                }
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
                _liveRoomState.update { it.copy(hasPlayer = exo != null) }
                if (exo == null) return@collectLatest
                updateSelectedTracks(exo.currentTracks)
                val listener = object : Player.Listener {
                    override fun onTracksChanged(tracks: Tracks) {
                        updateSelectedTracks(tracks)
                    }

                    override fun onEvents(player: Player, events: Player.Events) {
                        if (BuildConfig.IS_TV && tvFullHd != null &&
                            (events.contains(Player.EVENT_TRACKS_CHANGED) ||
                                events.contains(Player.EVENT_VIDEO_SIZE_CHANGED) ||
                                events.contains(Player.EVENT_RENDERED_FIRST_FRAME) ||
                                events.contains(Player.EVENT_IS_PLAYING_CHANGED))
                        ) checkTvFullHd(exo)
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

        // Mirror presentation state only. The completion callback handles indexing.
        appScope.launch {
            streamRecorder.state.collect { recState ->
                playerController.onRecordingChanged(recState is RecordingState.Recording)
                _liveRoomState.update { state ->
                    // Never leak a finishing background recording's Saved state into a newly switched room
                    if (recState is RecordingState.Saved &&
                        state.room != null &&
                        !state.room.matchesRoomId(recState.item.platform, recState.item.roomId)
                    ) {
                        state
                    } else {
                        state.withRecordingTransition(recState)
                    }
                }
            }
        }

        // Mirror GitHub Release updater state into UI contract
        if (!BuildConfig.IS_TV) appScope.launch {
            updater.state.collect { st ->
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

        // TV only refreshes on demand. A timed reorder would move the focused card under the remote.
        if (!BuildConfig.IS_TV) appScope.launch {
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

        // Optional silent startup GitHub update check when enabled (at-most-once + 60s (repo, token) dedup).
        // Defer checking autoCheckUpdate until triggerSilentStartupUpdateCheck() reconciles any pending backup restore.
        if (!BuildConfig.IS_TV) appScope.launch {
            prefsRepo.awaitLoaded()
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
                    try {
                        if (backupManager.hasPendingRestore()) {
                            backupManager.reconcilePendingRestore()
                        }
                        sessionCoordinator.verifyAllPlatformSessions(force = false)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        AppLog.w("Auth", "Deferred cold-start auth inspection: ${t.message}", t)
                    }
                }
            }
        }

        // ③ Passive auth degradation / guest-fallback immediate verification (60s per-platform debounce)
        appScope.launch {
            prefsRepo.awaitLoaded()
            prefsRepo.authAnomalyEvents.collect { anomaly ->
                launch(Dispatchers.IO) {
                    val updated = try {
                        if (backupManager.hasPendingRestore()) {
                            backupManager.reconcilePendingRestore()
                        }
                        sessionCoordinator.handleAuthAnomaly(anomaly)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        AppLog.w("Auth", "Deferred passive auth inspection for ${anomaly.platform.id}: ${t.message}", t)
                        null
                    } ?: return@launch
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
        val prefs = try {
            withContext(Dispatchers.IO) {
                prefsRepo.readReconciledPreferences()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            AppLog.w("Update", "Deferred silent startup update check until backup restore reconciles: ${t.message}", t)
            return
        }
        if (!prefs.autoCheckUpdate) return
        if (_updateState.value !is UiUpdateState.Idle) return

        val owner = prefs.githubOwner.ifBlank { BuildConfig.GITHUB_OWNER }.trim()
        val repo = prefs.githubRepo.ifBlank { BuildConfig.GITHUB_REPO }.trim()
        val token = prefs.githubToken.trim()
        if (!feedCacheCoordinator.tryAcquireSilentUpdateCheckSlot("$owner/$repo#$token")) {
            return
        }

        // A slow startup check must never overwrite a manual check, download or install.
        // Share OkHttp connections, but isolate the one-shot check's progress and errors.
        val available = GithubReleaseUpdater(appContext, NetworkClientFactory.apiClient)
            .checkForUpdate(owner = owner, repo = repo, githubToken = token)
            .getOrNull()?.takeIf { it.hasUpdate } ?: return
        if (updater.state.value == UpdateDownloadState.Idle) {
            _updateState.compareAndSet(UiUpdateState.Idle, UiUpdateState.Available(available))
        }
    }

    fun onPictureInPictureEntered(interactive: Boolean) {
        _liveRoomState.update { it.copy(isInPictureInPicture = true) }
        // A screen-off activity recreation only restores the window mode. onStart or
        // the deferred interactive signal will consume the pending resume, if any.
        if (!interactive) return
        playerController.monitor?.visibility(Visibility.PIP)
        playerController.setHostForegroundState(inForegroundOrPiP = true)
        resumeAfterBackground()
        _isDanmakuActivelyAnimating.value = false
        (appContext as? PureStreamApp)?.trimImageMemoryCache(0L)
        feedCacheCoordinator.clearAll(cancelInFlight = true)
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
        resumeAfterBackground()
        if (room != null &&
            state.canResumeRoom &&
            state.resolveRetryAtMs == null &&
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

    private fun resumeAfterBackground() {
        playbackIntent.onForeground {
            val state = _liveRoomState.value
            if (state.canResumeRoom && (!state.isLoadingRoom || state.stream != null)) {
                playerController.play()
            }
        }
    }

    override fun onAppForegrounded() {
        playerController.monitor?.visibility(if (_liveRoomState.value.isInPictureInPicture) Visibility.PIP else Visibility.APP)
        _isAppInForeground.value = true
        playerController.onHostForegrounded()
        val state = _liveRoomState.value
        val room = state.room
        resumeAfterBackground()
        if (state.isInPictureInPicture) {
            if (room != null &&
                !state.isLoadingRoom &&
                state.canResumeRoom &&
                state.resolveRetryAtMs == null &&
                activeDanmakuClient == null
            ) {
                danmakuSuspendedForPiP = true
            }
        } else if (room != null &&
            (!state.isLoadingRoom || danmakuSessionJob != null || danmakuSuspendedForBackground || danmakuSuspendedForPiP) &&
            state.canResumeRoom &&
            state.resolveRetryAtMs == null &&
            (danmakuSuspendedForBackground || danmakuSuspendedForPiP || (!state.isLoadingRoom && activeDanmakuClient == null))
        ) {
            danmakuSuspendedForBackground = false
            danmakuSuspendedForPiP = false
            if (!BuildConfig.IS_TV) {
                AppLog.i("Danmaku", "App foregrounded: restoring danmaku immediately for ${room.platform.id}#${room.realRoomId}")
            }
            startDanmakuSession(room, token = activeRoomSessionToken)
        }

        // ② Foreground re-check when >= 30m elapsed, any configured platform is UNVERIFIED, or expires in <= 15m
        if (didCompleteColdStartAuthInspect.get() && sessionCoordinator.shouldRunForegroundRecheck()) {
            foregroundAuthRecheckJob?.cancel()
            foregroundAuthRecheckJob = appScope.launch(Dispatchers.IO) {
                try {
                    if (backupManager.hasPendingRestore()) {
                        backupManager.reconcilePendingRestore()
                    }
                    sessionCoordinator.verifyAllPlatformSessions(force = false)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    AppLog.w("Auth", "Deferred foreground auth re-check: ${t.message}", t)
                }
            }
        }
    }

    internal fun onHostDestroyed(changingConfiguration: Boolean, finishing: Boolean, inPiP: Boolean) {
        val keep = retainPlaybackOnDestroy(
            changingConfiguration, finishing, inPiP,
            preferences.value.backgroundPlay && ownsBackgroundPlayback()
        )
        playerController.monitor?.hostDestroyed(changingConfiguration, finishing, inPiP, keep)
        if (!keep) closeLiveRoom()
    }

    /** Also run after a delayed foreground-service rejection, when Home has already returned. */
    private fun reconcileBackgroundPlayback() {
        if (playerController.isHostInForeground.value) return
        // Foreground network failure or a rejected FGS start can leave the preference
        // enabled without a service. Defer recovery until the activity is visible again.
        if (!playbackIntent.mayPlayInBackground(
                preferences.value.backgroundPlay, ownsBackgroundPlayback()
            )
        ) {
            playbackIntent.pauseForBackground(
                wantsPlayback = playerController.wantsActivePlayback.value,
                awaitingNetwork = playerController.isAwaitingNetworkRestore.value
            )
            playerController.pause()
        }
        if (!playerController.wantsActivePlayback.value &&
            !playerController.isAudioFocusInterrupted.value &&
            !streamRecorder.isRecording &&
            !ownsBackgroundPlayback()
        ) {
            playerController.suspendPausedPlayer("app_backgrounded_paused")
        }
    }

    override fun onAppBackgrounded(inPiP: Boolean) {
        playerController.setHostForegroundState(inForegroundOrPiP = inPiP)
        if (!inPiP) {
            _isAppInForeground.value = false
            foregroundAuthRecheckJob?.cancel()
            foregroundAuthRecheckJob = null
            _isDanmakuActivelyAnimating.value = false
            (appContext as? PureStreamApp)?.trimImageMemoryCache(0L)
            feedCacheCoordinator.clearAll(cancelInFlight = true)
            reconcileBackgroundPlayback()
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
            val saved = libraryRepo.findFollowed(room)
            val followed = saved != null
            val pinned = saved?.isPinned == true
            if (room.isFollowed == followed && room.isPinned == pinned) {
                room
            } else {
                room.copy(isFollowed = followed, isPinned = pinned)
            }
        }
    }

    override suspend fun loadExploreRoomPage(
        platform: Platform?,
        page: Int,
        forceRefresh: Boolean,
        onPreview: ((List<LiveRoom>) -> Unit)?
    ): Result<RoomPageResult> = loadVisibleFeed(feedVisible) {
        feedCacheCoordinator.loadExploreRoomPage(
            platform = platform,
            page = page,
            forceRefresh = forceRefresh,
            annotator = ::annotateFollowState,
            onPreview = onPreview.takeIf { platform == null }
        ) { publish ->
            registry.getAggregatedPopularRoomPage(platform = platform, page = page, onPreview = publish)
        }
    }

    override suspend fun loadExploreRooms(
        platform: Platform?,
        page: Int,
        forceRefresh: Boolean
    ): Result<List<LiveRoom>> = loadExploreRoomPage(
        platform = platform,
        page = page,
        forceRefresh = forceRefresh
    ).map { it.rooms }

    override suspend fun loadCategories(
        platform: Platform,
        forceRefresh: Boolean
    ): Result<List<LiveCategoryGroup>> = loadVisibleFeed(feedVisible) {
        feedCacheCoordinator.loadCategories(
            platform = platform,
            forceRefresh = forceRefresh
        ) {
            registry.get(platform).getCategories()
        }
    }

    override suspend fun loadCategoryRoomPage(
        category: LiveCategory,
        page: Int,
        forceRefresh: Boolean
    ): Result<RoomPageResult> = loadVisibleFeed(feedVisible) {
        feedCacheCoordinator.loadCategoryRoomPage(
            category = category,
            page = page,
            forceRefresh = forceRefresh,
            annotator = ::annotateFollowState
        ) {
            registry.getCategoryRoomPage(category = category, page = page)
        }
    }

    override suspend fun loadCategoryRooms(
        category: LiveCategory,
        page: Int,
        forceRefresh: Boolean
    ): Result<List<LiveRoom>> = loadCategoryRoomPage(
        category = category,
        page = page,
        forceRefresh = forceRefresh
    ).map { it.rooms }

    override suspend fun searchAllPlatforms(
        keyword: String,
        page: Int
    ): Result<Map<Platform, List<LiveRoom>>> = withContext(Dispatchers.IO) {
        runCatchingCancellable {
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
        launchLibraryWrite("关注状态保存失败") {
            val nowFollowed = libraryRepo.toggleFollow(room)
            _liveRoomState.update { st ->
                val active = st.room
                if (active != null && active.matchesSameRoom(room)) {
                    st.copy(room = active.copy(isFollowed = nowFollowed))
                } else {
                    st
                }
            }
        }
    }

    override fun setFollow(room: LiveRoom, follow: Boolean) {
        launchLibraryWrite("关注状态保存失败") {
            val nowFollowed = libraryRepo.setFollow(room, follow)
            _liveRoomState.update { st ->
                val active = st.room
                if (active != null && active.matchesSameRoom(room)) {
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
        launchLibraryWrite("置顶状态保存失败") {
            val nowPinned = libraryRepo.togglePin(platform, roomId)
            _liveRoomState.update { st ->
                val active = st.room
                if (active != null && active.matchesRoomId(platform, roomId)) {
                    st.copy(room = active.copy(isPinned = nowPinned))
                } else {
                    st
                }
            }
        }
    }

    override fun toggleFavoriteCategory(category: LiveCategory) {
        launchLibraryWrite("收藏分类保存失败") {
            libraryRepo.toggleFavoriteCategory(category)
        }
    }

    override fun clearWatchHistory() {
        launchLibraryWrite("清空观看历史失败") {
            libraryRepo.clearHistory()
        }
    }

    override fun addSearchQuery(query: String) {
        launchLibraryWrite {
            libraryRepo.addSearchQuery(query)
        }
    }

    override fun removeSearchQuery(query: String) {
        launchLibraryWrite("删除搜索历史失败") {
            libraryRepo.removeSearchQuery(query)
        }
    }

    override fun clearSearchHistory() {
        launchLibraryWrite("清空搜索历史失败") {
            libraryRepo.clearSearchHistory()
        }
    }

    override suspend fun deleteRecording(item: RecordedVideoItem): Result<Unit> {
        // File deletion relies on NOFOLLOW_LINKS and accurate file-absence probes.
        if (BuildConfig.IS_TV || Build.VERSION.SDK_INT < 26) {
            return Result.failure(UnsupportedOperationException("此版本不支持管理录像"))
        }
        return appScope.async(Dispatchers.IO) {
            libraryRepo.deleteRecording(appContext, item)
        }.await()
    }

    override fun openLiveRoom(platform: Platform, roomId: String, initialRoom: LiveRoom?) {
        val cleanId = roomId.trim()
        if (cleanId.isEmpty()) return
        roomClosedExternally = false

        val token = nextRoomSessionToken()
        danmakuSuspendedForPiP = false
        danmakuSuspendedForBackground = false
        playbackIntent.request()
        AppLog.i("LiveRoom", "Opening live room: platform=${platform.id} roomId=$cleanId sessionToken=$token")
        // Proactively reclaim explore/category cover textures and cached feed pages on entering live playback
        (appContext as? PureStreamApp)?.trimImageMemoryCache(if (BuildConfig.IS_TV) 0L else 1024L * 1024L)
        feedCacheCoordinator.clearAll(cancelInFlight = true)

        // Stop any previous room playback, recording, and danmaku cleanly
        roomSessionJob?.cancel()
        roomSessionJob = null
        streamResolveJob?.cancel()
        streamResolveJob = null
        stopDanmakuSession()
        val stoppingSessionId = streamRecorder.prepareStop()
        if (stoppingSessionId != null) {
            appScope.launch(Dispatchers.IO) {
                streamRecorder.stopRecording(expectedSessionId = stoppingSessionId)?.let { recordingIndex.save(it) }
                if (activeRoomSessionToken == token) {
                    streamRecorder.resetState(expectedSessionId = stoppingSessionId)
                }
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
        chatHistory.clear()

        val preservePiP = _liveRoomState.value.isInPictureInPicture
        _liveRoomState.value = LiveRoomUiState(
            room = placeholder,
            isLoadingRoom = true,
            isResolvingStream = initialRoom?.status != LiveStatus.OFFLINE,
            decodeMode = prefDecode,
            aspectMode = playerController.aspectMode.value,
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
            val detailResult = openingLookup(token, OpeningNetworkWait.ROOM, eligible = !canFastStart) {
                extractor.getRoomDetailForPlayback(cleanId)
            }
            if (token != activeRoomSessionToken) return@launch

            val resolvedRoom = detailResult.getOrElse { err ->
                AppLog.e("LiveRoom", "Failed to load room detail for ${platform.id}#$cleanId", err)
                // An old offline entry is not confirmation of the current status.
                if (initialRoom == null || initialRoom.status == LiveStatus.OFFLINE) {
                    playerController.monitor?.resolveError(ROOM_DETAIL_FAILURE_ERROR_CODE)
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
                val enrichedRoom = fresh.copy(extraData = enrichedExtra)
                val saved = libraryRepo.findFollowed(enrichedRoom)
                enrichedRoom.copy(
                    isFollowed = saved != null,
                    isPinned = saved?.isPinned == true
                )
            }

            if (token != activeRoomSessionToken) return@launch

            val targetChanged = canFastStart &&
                streamTargetRoomId(resolvedRoom) != streamTargetRoomId(initialRoom)
            val chatChanged = canFastStart && (targetChanged || chatTargetChanged(initialRoom, resolvedRoom))
            if (chatChanged) {
                stopDanmakuSession()
                chatGeneration.value++
                chatHistory.clear()
            }
            if (targetChanged) {
                // A confirmed room may differ from a cached alias. Never renew, resume
                // or append a recording from that obsolete preliminary source.
                streamResolveJob?.cancel()
                streamResolveJob = null
                playbackIntent.discardSource()
                stopActiveRecordingAsync(RecordingStopReason.STREAM_UNAVAILABLE)
                playerController.discardStream()
                tvFullHd = null
                lastVideoQualityId = null
                _liveRoomState.update {
                    it.copy(
                        stream = null, livePopularity = 0L, hasSelectedAudio = false,
                        isResolvingStream = playbackIntent.requested, errorMessage = null,
                        isResolveError = false, resolveRetryAtMs = null
                    )
                }
            }
            _liveRoomState.update { prev ->
                prev.copy(
                    room = resolvedRoom,
                    isLoadingRoom = false,
                    livePopularity = if (!chatChanged && prev.livePopularity > 0L) {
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
            launchLibraryWrite {
                libraryRepo.recordWatch(resolvedRoom)
            }

            if (resolvedRoom.status == LiveStatus.OFFLINE) {
                streamResolveJob?.cancel()
                markUnavailable(resolvedRoom, LiveStatus.OFFLINE)
                return@launch
            }

            if ((!canFastStart || chatChanged) && _liveRoomState.value.resolveRetryAtMs == null) {
                if (_liveRoomState.value.isInPictureInPicture) {
                    danmakuSuspendedForPiP = true
                } else if (_isAppInForeground.value) {
                    startDanmakuSession(resolvedRoom, token = token)
                } else {
                    danmakuSuspendedForBackground = true
                }
            }

            // A stop followed by Play can cancel a fast lookup before metadata finishes.
            if (!canFastStart || targetChanged || (streamResolveJob == null && _liveRoomState.value.stream == null)) {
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

    private suspend fun <T> openingLookup(
        token: Long,
        phase: OpeningNetworkWait,
        eligible: Boolean,
        lookup: suspend () -> Result<T>
    ): Result<T> {
        if (!eligible || playbackIntent.openingRetryUsed) return withContext(Dispatchers.IO) { lookup() }
        return loadOnOpeningNetwork(
            validatedNetwork = playerController.validatedNetwork,
            hostVisible = playerController.isHostInForeground,
            canRetry = {
                token == activeRoomSessionToken && playbackIntent.requested && _liveRoomState.value.stream == null
            },
            onWaiting = { waiting ->
                if (token == activeRoomSessionToken) {
                    if (waiting) playbackIntent.openingRetryUsed = true
                    _liveRoomState.update { state ->
                        when {
                            waiting -> state.copy(openingNetworkWait = phase)
                            state.openingNetworkWait == phase -> state.copy(openingNetworkWait = null)
                            else -> state
                        }
                    }
                }
            }
        ) { withContext(Dispatchers.IO) { lookup() } }
    }

    private fun stopActiveRecordingAsync(reason: RecordingStopReason = RecordingStopReason.USER_STOP) {
        val stoppingSessionId = streamRecorder.prepareStop(reason) ?: return
        appScope.launch(Dispatchers.IO) {
            val saved = streamRecorder.stopRecording(expectedSessionId = stoppingSessionId)
            if (saved != null) recordingIndex.save(saved)
        }
    }

    private fun markUnavailable(room: LiveRoom, status: LiveStatus, message: String? = null) {
        playbackIntent.stop()
        streamResolveJob?.cancel()
        streamResolveJob = null
        stopDanmakuSession()
        stopActiveRecordingAsync(RecordingStopReason.STREAM_UNAVAILABLE)
        chatHistory.clear()
        val endReason = when (status) {
            LiveStatus.REPLAY -> "replayUnavailable"
            LiveStatus.LIVE -> "streamUnavailable"
            LiveStatus.OFFLINE -> "offline"
        }
        playerController.endMonitoring(endReason)
        playerController.stop()
        val retryAt = monotonicNowMs() + ROOM_RECHECK_MS
        _liveRoomState.update {
            it.copy(
                room = room.copy(status = status),
                stream = null, isLoadingRoom = false, isResolvingStream = false,
                isPlaying = false, isBuffering = false, danmakuConnected = false,
                videoTrackDisabled = false, hasSelectedAudio = false, stallRecoveryNotice = null,
                livePopularity = 0L, errorMessage = null,
                resolveRetryAtMs = null,
                unavailableMessage = message?.trim()?.takeIf { it.isNotEmpty() },
                roomRetryAtMs = retryAt,
                isResolveError = false
            )
        }
        AppLog.i("LiveRoom", "Room unavailable on ${room.platform.id} ($status)")
    }

    private fun streamTargetRoomId(room: LiveRoom): String = when (room.platform) {
        Platform.DOUYIN, Platform.TWITCH, Platform.KICK -> room.roomId.ifBlank { room.realRoomId }
        else -> room.realRoomId.ifBlank { room.roomId }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun checkTvFullHd(exo: ExoPlayer, sampleDrops: Boolean = false) {
        val session = tvFullHd ?: return
        val token = activeRoomSessionToken
        val source = playerController.currentMediaSourceGeneration
        val active = playerController.currentStream.value ?: return
        // Leave Media3's event dispatch before replacing a source. A pending manual
        // selection, stop, source refresh or room switch always wins.
        appScope.launch {
            kotlinx.coroutines.yield()
            val state = _liveRoomState.value
            val room = state.room ?: return@launch
            if (session !== tvFullHd || token != activeRoomSessionToken ||
                source != playerController.currentMediaSourceGeneration || playerController.player !== exo ||
                active !== playerController.currentStream.value || active != state.stream ||
                !state.canResumeRoom || state.isResolvingStream || state.isListening ||
                !playbackIntent.requested || !playerController.wantsActivePlayback.value ||
                !playerController.isHostInForeground.value || !exo.playWhenReady
            ) return@launch
            val input = exo.videoFormat
            if (exo.currentTracks.aboveFullHd(input)) {
                val next = session.rejectOversize(active)
                if (next == null) {
                    showFullHdUnavailable(active)
                    return@launch
                }
                playerController.discardStream()
                resolveAndPlayStream(room, next.id, active.currentLine.id, token = token)
                return@launch
            }
            if (!sampleDrops || !exo.isPlaying || input == null ||
                !playerController.isSoftwareDecodingActive.value
            ) return@launch
            val counts = exo.videoDecoderCounters ?: return@launch
            counts.ensureUpdated()
            val step = session.onSoftwareFrames(
                active, source, monotonicNowMs(), minOf(input.width, input.height),
                counts.renderedOutputBufferCount, counts.droppedBufferCount
            ) ?: return@launch
            resolveAndPlayStream(room, step.target.id, active.currentLine.id, token = token, softwareStep = step)
        }
    }

    private fun showFullHdUnavailable(stream: PlayableStream) {
        playerController.discardStream()
        _liveRoomState.update {
            it.copy(
                stream = stream, isResolvingStream = false, isPlaying = false, isBuffering = false,
                errorMessage = TV_FULL_HD_UNAVAILABLE, isResolveError = true, resolveRetryAtMs = null
            )
        }
    }

    private suspend fun renewStreamForPlayback(
        token: Long,
        extractor: LivePlatformExtractor,
        targetId: String,
        preferredQualityId: String?,
        preferredLineId: String?,
        fullHd: TvFullHdSession? = null
    ): StreamRenewResult {
        if (token != activeRoomSessionToken) {
            return StreamRenewResult.TransientError(null, isNetworkError = false)
        }
        val result = extractor.resolvePlayableStream(
            roomId = targetId,
            preferredQualityId = preferredQualityId,
            preferredLineId = preferredLineId
        )
        if (token != activeRoomSessionToken) {
            return StreamRenewResult.TransientError(null, isNetworkError = false)
        }
        val fresh = result.getOrNull()
        if (fresh != null) {
            if (fullHd != null && fullHd === tvFullHd && !fullHd.accepts(fresh.currentQuality)) {
                val replacement = fullHd.replacement(fresh, preferredQualityId)?.let { lower ->
                    extractor.resolvePlayableStream(targetId, lower.id, preferredLineId).getOrNull()
                }
                return if (token == activeRoomSessionToken && replacement != null &&
                    fullHd.accepts(replacement.currentQuality)
                ) StreamRenewResult.Success(replacement)
                else StreamRenewResult.TransientError(TV_FULL_HD_UNAVAILABLE, isNetworkError = false)
            }
            return StreamRenewResult.Success(fresh)
        }
        val err = result.exceptionOrNull()
        if (err is RoomUnavailableException) {
            return StreamRenewResult.Unavailable(err.status, err.message)
        }
        if (err !is IOException) {
            val detail = runCatchingCancellable { extractor.getRoomDetail(targetId) }
                .getOrNull()
                ?.getOrNull()
            if (token != activeRoomSessionToken) {
                return StreamRenewResult.TransientError(null, isNetworkError = false)
            }
            if (detail != null && detail.status != LiveStatus.LIVE) {
                return StreamRenewResult.Unavailable(detail.status)
            }
        }
        return StreamRenewResult.TransientError(
            message = err?.message,
            isNetworkError = err is IOException
        )
    }

    private fun resolveAndPlayStream(
        room: LiveRoom,
        preferredQualityId: String?,
        preferredLineId: String?,
        applyRankPreference: Boolean = false,
        token: Long = activeRoomSessionToken,
        requestingAudio: Boolean = false,
        manualLineSelection: Boolean = false,
        softwareStep: TvSoftwareStep? = null
    ) {
        if (token != activeRoomSessionToken || !_liveRoomState.value.canResumeRoom || !playbackIntent.requested) return
        streamResolveJob?.cancel()
        val retry = {
            resolveAndPlayStream(
                room, preferredQualityId, preferredLineId, applyRankPreference, token, requestingAudio,
                manualLineSelection = manualLineSelection, softwareStep = softwareStep
            )
        }
        fun canStart() = playbackIntent.canStart(
            hostVisible = playerController.isHostInForeground.value,
            backgroundPlay = preferences.value.backgroundPlay,
            hasPlaybackService = ownsBackgroundPlayback(),
            retry = retry
        )
        _liveRoomState.update {
            it.copy(
                isResolvingStream = true,
                errorMessage = null,
                resolveRetryAtMs = null,
                unavailableMessage = null,
                isResolveError = false
            )
        }

        if (!canStart()) return
        streamResolveJob = appScope.launch {
            if (token != activeRoomSessionToken) return@launch
            val extractor = registry.get(room.platform)
            val targetId = streamTargetRoomId(room)
            val rank = preferences.value.preferredQualityRank
            if (BuildConfig.IS_TV && applyRankPreference) {
                tvFullHd = if (rank == TV_FULL_HD_RANK) TvFullHdSession() else null
            }
            val fullHd = tvFullHd

            // Pre-select preferredQualityId when rank > 0 so Huya/Bilibili resolve directly in one pass
            val preselectedQualityId: String? = if (applyRankPreference && rank > 0 && preferredQualityId == null) {
                when (room.platform) {
                    Platform.HUYA -> withContext(Dispatchers.IO) {
                        huyaExtractor.resolveQualityIdForRank(targetId, rank, isTv = BuildConfig.IS_TV)
                    }
                    Platform.BILIBILI -> bilibiliQualityForRank(rank)
                    Platform.DOUYU, Platform.DOUYIN, Platform.KUAISHOU, Platform.TWITCH, Platform.KICK -> null
                }
            } else {
                preferredQualityId
            }
            if (token != activeRoomSessionToken) return@launch

            var streamResult = openingLookup(
                token, OpeningNetworkWait.STREAM, eligible = applyRankPreference && _liveRoomState.value.stream == null
            ) {
                extractor.resolvePlayableStream(
                    roomId = targetId,
                    preferredQualityId = preselectedQualityId,
                    preferredLineId = preferredLineId
                )
            }
            if (token != activeRoomSessionToken) return@launch

            val initial = streamResult.getOrNull()
            if (applyRankPreference && rank > 0 && initial != null) {
                suspend fun resolveTier(id: String) = withContext(Dispatchers.IO) {
                    extractor.resolvePlayableStream(targetId, id, preferredLineId)
                }
                if (fullHd != null) {
                    streamResult = fullHd.resolveInitial(initial, preselectedQualityId, ::resolveTier)
                } else if (preselectedQualityId == null && initial.qualities.size > 1) {
                    val chosen = rankedVideoQuality(initial.qualities, rank, BuildConfig.IS_TV)
                    if (chosen != null && chosen.id != initial.currentQuality.id) {
                        val result = resolveTier(chosen.id)
                        if (result.isSuccess) streamResult = result
                    }
                }
            }

            if (!isActive || token != activeRoomSessionToken || !_liveRoomState.value.canResumeRoom) return@launch

            if (softwareStep != null && (fullHd == null || fullHd !== tvFullHd ||
                    !playerController.isHostInForeground.value || !playerController.isSoftwareDecodingActive.value ||
                    !playerController.wantsActivePlayback.value || !softwareStep.canApply(
                        playerController.currentStream.value, playerController.currentMediaSourceGeneration,
                        streamResult.getOrNull()?.currentQuality
                    ))
            ) {
                _liveRoomState.update { it.copy(isResolvingStream = false) }
                return@launch
            }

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
            val liveEmpty = streamResult.exceptionOrNull() as? LiveStreamEmptyException
            if ((unavailable != null || liveEmpty != null) && _liveRoomState.value.stream == null) {
                // Fast resolution can finish before room metadata. A different real room ID or
                // an offline detail cancels this job. Do not let late metadata revive stale chat.
                stopDanmakuSession()
                roomSessionJob?.join()
                val current = _liveRoomState.value.room ?: return@launch
                if (token == activeRoomSessionToken && targetId == streamTargetRoomId(current)) {
                    when {
                        unavailable != null -> markUnavailable(current, unavailable.status)
                        current.status == LiveStatus.OFFLINE || current.status == LiveStatus.REPLAY ->
                            markUnavailable(current, current.status)
                        else -> markUnavailable(current, LiveStatus.LIVE, liveEmpty!!.message)
                    }
                }
                return@launch
            }
            streamResult.fold(
                onSuccess = { playable ->
                    // Check again after the network round trip, before publishing or starting the stream.
                    if (!canStart()) return@fold
                    if (fullHd != null && !fullHd.accepts(playable.currentQuality)) {
                        showFullHdUnavailable(playable)
                        return@fold
                    }
                    if (softwareStep != null) {
                        Toast.makeText(appContext, "软件解码持续丢帧，已降低清晰度", Toast.LENGTH_SHORT).show()
                    }
                    _liveRoomState.update {
                        it.copy(
                            stream = playable,
                            isResolvingStream = false,
                            errorMessage = null,
                            resolveRetryAtMs = null,
                            unavailableMessage = null,
                            isResolveError = false
                        )
                    }
                    if (activeDanmakuClient == null && _liveRoomState.value.canResumeRoom) {
                        if (_liveRoomState.value.isInPictureInPicture) {
                            danmakuSuspendedForPiP = true
                        } else if (_isAppInForeground.value) {
                            danmakuSuspendedForPiP = false
                            danmakuSuspendedForBackground = false
                            startDanmakuSession(_liveRoomState.value.room ?: room, token = token)
                        } else {
                            danmakuSuspendedForBackground = true
                        }
                    }
                    playerController.playStream(
                        stream = playable,
                        manualLineSelection = manualLineSelection,
                        onRenewStreamResult = {
                            val active = _liveRoomState.value.stream ?: playable
                            renewStreamForPlayback(
                                token = token,
                                extractor = extractor,
                                targetId = targetId,
                                preferredQualityId = active.currentQuality.id,
                                preferredLineId = active.currentLine.id,
                                fullHd = fullHd
                            )
                        },
                        onStreamUnavailable = { status ->
                            val current = _liveRoomState.value.room
                            if (token == activeRoomSessionToken && current != null) {
                                markUnavailable(current, status)
                            }
                        }
                    )
                },
                onFailure = { err ->
                    if (token != activeRoomSessionToken || _liveRoomState.value.room == null) return@fold
                    val active = _liveRoomState.value.stream
                    if (active != null && fullHd != null && !fullHd.accepts(active.currentQuality)) {
                        showFullHdUnavailable(active)
                        return@fold
                    }
                    AppLog.e("LiveRoom", "Failed to resolve stream for ${room.platform.id}#${room.roomId}", err)
                    playerController.monitor?.resolveError(RESOLVE_FAILURE_ERROR_CODE)
                    val hadNoActiveStream = _liveRoomState.value.stream == null
                    if (hadNoActiveStream) {
                        stopDanmakuSession()
                    }
                    val retryAt = if (hadNoActiveStream) monotonicNowMs() + ROOM_RECHECK_MS else null
                    val fallbackHint = if (room.platform.supportsAccountLogin) {
                        "请尝试切换线路或登录账号"
                    } else {
                        "请检查网络连接或稍后重试"
                    }
                    _liveRoomState.update {
                        it.afterResolveFailure(
                            "解析直播流失败：${err.message ?: fallbackHint}", retryAt, playerController.playerError.value,
                            willResumeOnForeground = playbackIntent.willResumeOnForeground
                        )
                    }
                    if (_liveRoomState.value.errorMessage == null && _isAppInForeground.value &&
                        !_liveRoomState.value.isInPictureInPicture
                    ) {
                        Toast.makeText(appContext, "切换失败，保留原线路", Toast.LENGTH_SHORT).show()
                    }
                }
            )
        }
    }

    private fun currentTvDanmakuRoom(): LiveRoom? = _liveRoomState.value.tvDanmakuRoom(
        preferences.value.danmakuConfig.enabled, _isAppInForeground.value
    )

    private fun startDanmakuSession(
        room: LiveRoom,
        token: Long = activeRoomSessionToken,
        refreshCredentials: Boolean = false
    ) {
        if (token != activeRoomSessionToken || !_liveRoomState.value.canResumeRoom) return
        if (BuildConfig.IS_TV) {
            if (currentTvDanmakuRoom() != room) return
            if (!refreshCredentials && activeDanmakuClient != null) return
        }
        stopDanmakuSession()
        val client = registry.get(room.platform).createDanmakuClient(room)
        activeDanmakuClient = client

        danmakuSessionJob = appScope.launch {
            var filter = DanmakuFilter(preferences.value.danmakuFilters, room.platform)
            if (!BuildConfig.IS_TV) chatHistory.removeBlocked(filter::blocks)
            // Both collectors run on the same main dispatcher. Re-filter retained chat
            // even when the room is quiet, without reconnecting or polling.
            launch {
                danmakuFiltersFlow.collect { rules ->
                    if (token != activeRoomSessionToken || activeDanmakuClient !== client) return@collect
                    filter = DanmakuFilter(rules, room.platform)
                    if (!BuildConfig.IS_TV) chatHistory.removeBlocked(filter::blocks)
                }
            }
            val chatFlushSignal = if (BuildConfig.IS_TV) null else Channel<Unit>(Channel.CONFLATED)
            var lastPopularityUpdateAtMs = 0L

            // Coalesce chat list snapshots: 0ms flush after idle, 110ms window during bursts (<= 9 Hz UI updates, 0% CPU when quiet)
            if (chatFlushSignal != null) launch {
                var lastFlushAtMs = 0L
                for (signal in chatFlushSignal) {
                    if (token != activeRoomSessionToken || activeDanmakuClient !== client) break
                    val now = monotonicNowMs()
                    val elapsed = if (lastFlushAtMs == 0L) {
                        CHAT_BATCH_WINDOW_MS
                    } else {
                        (now - lastFlushAtMs).coerceAtLeast(0L)
                    }
                    if (elapsed < CHAT_BATCH_WINDOW_MS) {
                        delay(CHAT_BATCH_WINDOW_MS - elapsed)
                    }
                    if (token != activeRoomSessionToken || activeDanmakuClient !== client) break
                    chatFlushSignal.tryReceive()
                    chatHistory.publish()
                    lastFlushAtMs = monotonicNowMs()
                }
            }

            // Subscribe before connect(), including clients that signal readiness synchronously.
            launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                client.events.collect { event ->
                    if (token != activeRoomSessionToken || activeDanmakuClient !== client) return@collect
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
                            if (filter.blocks(event.message)) return@collect
                            // 0ms immediate delivery to 120Hz DanmakuStage Canvas
                            val state = _liveRoomState.value
                            if (!state.isListening && state.isPlaying && preferences.value.danmakuConfig.enabled) {
                                _danmakuBus.tryEmit(event.message)
                            }

                            // Decoupled 200-capacity ring buffer + conflated wakeup for chat UI panel
                            if (chatFlushSignal != null && chatHistory.append(chatSequence.append(event.message))) {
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
        val oldClient = activeDanmakuClient
        activeDanmakuClient = null
        if (_liveRoomState.value.danmakuConnected) {
            _liveRoomState.update { it.copy(danmakuConnected = false) }
        }
        if (oldClient != null) {
            if (BuildConfig.IS_TV) {
                _isDanmakuActivelyAnimating.value = false
                chatGeneration.value++
            }
            appScope.launch(Dispatchers.IO) {
                try {
                    oldClient.disconnect()
                } catch (_: Exception) {
                }
            }
        }
    }

    override fun closeLiveRoom() {
        val prevRoom = _liveRoomState.value.room
        val hasActiveResources = prevRoom != null ||
            roomSessionJob != null ||
            streamResolveJob != null ||
            activeDanmakuClient != null ||
            playerController.currentStream.value != null ||
            streamRecorder.isRecording
        if (!hasActiveResources) return

        playerController.endMonitoring("close")
        if (prevRoom != null) {
            AppLog.i("LiveRoom", "Closing live room: ${prevRoom.platform.id}#${prevRoom.roomId}")
        }
        val closeToken = nextRoomSessionToken()
        danmakuSuspendedForPiP = false
        danmakuSuspendedForBackground = false
        playbackIntent.stop()
        roomSessionJob?.cancel()
        roomSessionJob = null
        streamResolveJob?.cancel()
        streamResolveJob = null
        stopDanmakuSession()
        val stoppingSessionId = streamRecorder.prepareStop()
        if (stoppingSessionId != null) {
            appScope.launch(Dispatchers.IO) {
                streamRecorder.stopRecording(expectedSessionId = stoppingSessionId)?.let { recordingIndex.save(it) }
                if (activeRoomSessionToken == closeToken) {
                    streamRecorder.resetState(expectedSessionId = stoppingSessionId)
                }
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
        chatHistory.clear()
        _liveRoomState.value = LiveRoomUiState(decodeMode = preferences.value.decodeMode)
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun updateSelectedTracks(tracks: Tracks) {
        val audio = tracks.isTypeSelected(C.TRACK_TYPE_AUDIO)
        val video = tracks.isTypeSelected(C.TRACK_TYPE_VIDEO)
        if (!tracks.isEmpty) {
            AppLog.i("Player", "Selected tracks: audio=$audio video=$video")
        }
        playerController.onSelectedTracksChanged(audio, video, tracks.containsType(C.TRACK_TYPE_VIDEO))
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
            NetworkClientFactory.trimImageConnections()
        }
        @Suppress("DEPRECATION")
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN && _liveRoomState.value.room == null)
        ) {
            registry.clearAllMemoryCaches()
        }
        @Suppress("DEPRECATION")
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN && _liveRoomState.value.room == null) {
            chatHistory.clear()
        }
    }

    private fun cancelPlaybackIntent() {
        playbackIntent.stop()
        val cancelDetail = _liveRoomState.value.openingNetworkWait == OpeningNetworkWait.ROOM
        _liveRoomState.update { it.afterPlaybackStop() }
        if (cancelDetail) {
            roomSessionJob?.cancel()
            roomSessionJob = null
        }
        streamResolveJob?.cancel()
        streamResolveJob = null
    }

    override fun togglePlayStop() {
        val state = _liveRoomState.value
        val failed = state.errorMessage != null || playerController.playerError.value != null
        val active = state.hasPlaybackRequest(!failed && playerController.wantsActivePlayback.value)
        if (active) {
            cancelPlaybackIntent()
            playerController.stopPlayback("user_stop_button")
        } else if (state.roomDetailFailed) {
            reloadStream()
        } else if (failed) {
            if (state.canResumeRoom) {
                reloadStream()
            }
        } else if (playerController.currentStream.value != null) {
            playbackIntent.request()
            playerController.play()
        } else if (state.isLoadingRoom && state.canResumeRoom) {
            playbackIntent.request()
            _liveRoomState.update { it.copy(isResolvingStream = true) }
        } else if (state.canResumeRoom) {
            reloadStream()
        }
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
        if (!upgradeToPreferredQuality && !state.canRetryResolve(monotonicNowMs())) return
        if (!upgradeToPreferredQuality) playbackIntent.request()
        val currentStream = state.stream
        // An explicit retry must rediscover the renditions. The previous one may
        // have vanished or been rejected after the actual decoder format arrived.
        val reselect = currentStream == null || tvFullHd != null ||
            (upgradeToPreferredQuality && !(BuildConfig.IS_TV && preferences.value.preferredQualityRank == TV_FULL_HD_RANK))
        resolveAndPlayStream(
            room = currentRoom,
            preferredQualityId = if (reselect) null else currentStream.currentQuality.id,
            preferredLineId = currentStream?.currentLine?.id,
            applyRankPreference = reselect,
            token = token
        )
    }

    private fun hotUpgradeActiveRoomForPlatform(platform: Platform, change: PlatformAccountChanges.Change) {
        appScope.launch {
            change.ensureCurrent()
            val token = activeRoomSessionToken
            val currentRoom = _liveRoomState.value.room ?: return@launch
            if (currentRoom.platform != platform ||
                _liveRoomState.value.isLoadingRoom ||
                !_liveRoomState.value.canResumeRoom
            ) {
                return@launch
            }
            AppLog.i("Auth", "In-place hot upgrade for ${platform.id}#${currentRoom.realRoomId} after login")
            if (playbackIntent.requested) reloadStreamInternal(upgradeToPreferredQuality = true)
            if (_liveRoomState.value.isInPictureInPicture) {
                danmakuSuspendedForPiP = true
                stopDanmakuSession()
                _liveRoomState.update { it.copy(danmakuConnected = false) }
            } else if (_isAppInForeground.value) {
                danmakuSuspendedForPiP = false
                danmakuSuspendedForBackground = false
                startDanmakuSession(currentRoom, token = token, refreshCredentials = true)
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
        val state = _liveRoomState.value
        val currentRoom = state.room ?: return
        val currentStream = state.stream
        if (BuildConfig.IS_TV && state.canPinTvQuality(
                quality.id, playerController.currentStream.value, playerController.playerError.value
            )
        ) {
            // The last selection wins, even if a previous *manual* request is still pending.
            tvFullHd = null
            if (state.isResolvingStream) {
                streamResolveJob?.cancel()
                streamResolveJob = null
                _liveRoomState.update { it.copy(isResolvingStream = false) }
            }
            return
        }
        tvFullHd = null
        playbackIntent.request()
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
        tvFullHd = null
        playbackIntent.request()
        val updatedStream = currentStream?.takeIf { it.platform == currentRoom.platform }?.cachedLineForPlayback(line)
        if (updatedStream != null &&
            (playerController.isHostInForeground.value ||
                (preferences.value.backgroundPlay && ownsBackgroundPlayback()))
        ) {
            streamResolveJob?.cancel()
            streamResolveJob = null
            _liveRoomState.update {
                it.copy(
                    stream = updatedStream,
                    isResolvingStream = false,
                    errorMessage = null,
                    resolveRetryAtMs = null,
                    isResolveError = false
                )
            }
            val extractor = registry.get(currentRoom.platform)
            val targetId = streamTargetRoomId(currentRoom)
            playerController.playStream(
                stream = updatedStream,
                manualLineSelection = true,
                onRenewStreamResult = {
                    renewStreamForPlayback(
                        token = token,
                        extractor = extractor,
                        targetId = targetId,
                        preferredQualityId = updatedStream.currentQuality.id,
                        preferredLineId = updatedStream.currentLine.id
                    )
                },
                onStreamUnavailable = { status ->
                    val current = _liveRoomState.value.room
                    if (token == activeRoomSessionToken && current != null) {
                        markUnavailable(current, status)
                    }
                }
            )
        } else {
            resolveAndPlayStream(
                room = currentRoom,
                preferredQualityId = currentStream?.currentQuality?.id,
                preferredLineId = line.id,
                manualLineSelection = true,
                token = token
            )
        }
    }

    override fun setDecodeMode(mode: DecodeMode) {
        val previousDecode = prefsRepo.preferencesFlow.value.decodeMode
        playerController.setDecodeMode(mode)
        appScope.launch {
            val saved = executeBridgeMutation(
                onError = { err ->
                    playerController.setDecodeMode(prefsRepo.preferencesFlow.value.decodeMode)
                    notifyPreferenceSaveError("切换解码模式失败", err)
                }
            ) {
                prefsRepo.updatePreferences { it.copy(decodeMode = mode) }
            }
            if (!saved && prefsRepo.preferencesFlow.value.decodeMode == previousDecode) {
                playerController.setDecodeMode(previousDecode)
            }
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
        if (streamRecorder.isRecording) {
            stopActiveRecordingAsync()
            return
        }
        val room = _liveRoomState.value.room ?: return
        val selected = _liveRoomState.value.stream ?: return
        if (selected.currentQuality.isAudioOnly) return
        val stream = playerController.recordingSource(room, selected)
        val extractor = registry.get(room.platform)
        val targetId = streamTargetRoomId(room)
        streamRecorder.startRecording(
            room = room,
            stream = stream,
            streamRenewer = { source ->
                // A stopped player may have been using a fallback FLV CDN. Its last
                // successful request travels with the tap even after the UI is gone.
                val active = if (LiveStreamRecorder.isHlsStream(source)) {
                    _liveRoomState.value.stream?.takeIf {
                        LiveStreamRecorder.isHlsStream(it) && !it.currentQuality.isAudioOnly &&
                            StreamPlayerController.isSameLiveRoom(it, room, source)
                    } ?: source
                } else source
                extractor.resolvePlayableStream(
                    roomId = targetId,
                    preferredQualityId = active.currentQuality.id,
                    preferredLineId = active.currentLine.id
                ).getOrNull()
            }
        )
    }

    override fun enterPictureInPicture() {
        if (!_liveRoomState.value.isListening) onEnterPiP?.invoke()
    }

    override fun updatePreferences(transform: (AppPreferences) -> AppPreferences) {
        appScope.launch {
            val previousDecode = prefsRepo.preferencesFlow.value.decodeMode
            val saved = executeBridgeMutation(
                onError = { err -> notifyPreferenceSaveError("保存设置失败", err) }
            ) {
                prefsRepo.updatePreferences(transform)
            }
            if (saved) {
                val updated = prefsRepo.preferencesFlow.value
                if (updated.decodeMode != previousDecode) {
                    playerController.setDecodeMode(updated.decodeMode)
                }
            }
        }
    }

    override fun updateDanmakuConfig(transform: (DanmakuConfig) -> DanmakuConfig) {
        appScope.launch {
            val _ = executeBridgeMutation(
                onError = { err -> notifyPreferenceSaveError("保存弹幕设置失败", err) }
            ) {
                prefsRepo.updateDanmakuConfig(transform)
            }
        }
    }

    private fun notifyPreferenceSaveError(prefix: String, err: Throwable) {
        AppLog.w("Prefs", "$prefix: ${err.message}", err)
        val detail = err.message?.takeIf { it.isNotBlank() } ?: "请检查存储状态后重试"
        val message = "$prefix：$detail，请稍后重试"
        appScope.launch(Dispatchers.Main.immediate) {
            val _ = runCatching {
                Toast.makeText(appContext, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun applyHighRefreshRate(enabled: Boolean) {
        updatePreferences { it.copy(highRefreshRate = enabled) }
    }

    override suspend fun savePlatformCookie(platform: Platform, cookie: String) {
        if (!platform.supportsAccountLogin) return
        val cleaned = cookie.trim()
        if (cleaned.isEmpty()) {
            clearPlatformCookie(platform)
            return
        }
        saveLogin(platform, cleaned, accountChanges.getValue(platform).begin())
    }

    private suspend fun saveLogin(
        platform: Platform,
        cleaned: String,
        change: PlatformAccountChanges.Change,
        qrSummary: String? = null
    ) {
        appScope.async {
            prefsRepo.awaitLoaded()
            change.ensureCurrent()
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
            change.write {
                prefsRepo.setCookie(platform, enrichedCookie)
                sessionCoordinator.resetPlatformCooldowns(platform)
                feedCacheCoordinator.invalidatePlatform(platform)
            }
            val health = sessionCoordinator.verifyPlatformSession(platform = platform, force = true)
            change.ensureCurrent()
            val needsQrHealth = health.status == PlatformAuthStatus.UNVERIFIED ||
                (!qrSummary.isNullOrEmpty() && health.accountName.isBlank())
            if (qrSummary != null && needsQrHealth) {
                change.write {
                    saveConfirmedQrHealth(platform, enrichedCookie, qrSummary)
                }
            }
            if (qrSummary != null || (!health.hasExpiredAlert && health.status != PlatformAuthStatus.NOT_LOGGED_IN)) {
                hotUpgradeActiveRoomForPlatform(platform, change)
            }
        }.await()
        change.ensureCurrent()
    }

    private suspend fun saveConfirmedQrHealth(platform: Platform, expectedCookie: String, summary: String) {
        // Bind the summary to the confirmed account even if a restore or renewal changed the store.
        val now = System.currentTimeMillis()
        try {
            prefsRepo.updateAuthHealth(platform, expectedCookie = expectedCookie) { prev ->
                val named = prev.copy(platform = platform, accountName = prev.accountName.ifBlank { summary })
                if (prev.status == PlatformAuthStatus.UNVERIFIED) {
                    // Honor the confirmed scan if the first account check hit a transient network error.
                    named.copy(
                        status = PlatformAuthStatus.VALID,
                        statusMessage = "",
                        lastCheckedAtEpochMs = now,
                        lastVerifiedValidAtEpochMs = now
                    )
                } else named
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            AppLog.w("Auth", "Failed to persist confirmed QR health for ${platform.id}: ${t.message}", t)
        }
    }

    override suspend fun clearPlatformCookie(platform: Platform) {
        if (!platform.supportsAccountLogin) return
        val change = accountChanges.getValue(platform).begin()
        appScope.async {
            change.write {
                prefsRepo.clearCookie(platform)
                sessionCoordinator.resetPlatformCooldowns(platform)
                feedCacheCoordinator.invalidatePlatform(platform)
                registry.clearMemoryCaches(platform)
            }
            if (_liveRoomState.value.room?.platform == platform) {
                hotUpgradeActiveRoomForPlatform(platform, change)
            }
        }.await()
        change.ensureCurrent()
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
    ): Result<QrPollStatus> {
        val qrCapable = registry.get(platform) as? QrLoginCapable
            ?: return Result.failure(UnsupportedOperationException("${platform.displayName}暂不支持扫码登录"))
        val changes = accountChanges.getValue(platform)
        val observedVersion = changes.version
        val result = withContext(Dispatchers.IO) { qrCapable.pollQrLoginSession(session) }
        val confirmed = result.getOrNull() as? QrPollStatus.Success ?: return result
        val cookie = confirmed.cookie.trim()
        if (cookie.isEmpty()) return Result.success(QrPollStatus.Error("未获取到登录信息，请重新扫码"))
        try {
            saveLogin(platform, cookie, changes.confirmQr(observedVersion), confirmed.userSummary.trim())
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            return Result.success(QrPollStatus.Error("保存登录信息失败，请稍后重试"))
        }
        return result
    }

    override suspend fun exportBackup(uri: Uri): Result<Unit> =
        backupManager.exportToUri(appContext, uri)

    override suspend fun previewBackup(uri: Uri): Result<BackupPreview> =
        backupManager.previewFromUri(appContext, uri)

    override suspend fun restoreBackup(preview: BackupPreview, merge: Boolean): Result<Int> =
        // Once confirmed, finish the two DataStore writes even if the settings screen closes.
        appScope.async(Dispatchers.IO) { backupManager.restore(preview, merge) }.await()

    override fun checkForUpdate(githubToken: String) {
        appScope.launch {
            var effectivePrefs: AppPreferences? = null
            val reconciled = executeBridgeMutation(
                onError = { err -> notifyPreferenceSaveError("检查更新失败", err) }
            ) {
                effectivePrefs = withContext(Dispatchers.IO) {
                    prefsRepo.readReconciledPreferences()
                }
            }
            if (!reconciled) return@launch
            val currentPrefs = effectivePrefs ?: return@launch

            val trimmedInputToken = githubToken.trim()
            val committedPrefs = if (trimmedInputToken.isNotEmpty() && trimmedInputToken != currentPrefs.githubToken) {
                var updatedSnapshot: AppPreferences? = null
                val saved = executeBridgeMutation(
                    onError = { err -> notifyPreferenceSaveError("保存更新令牌失败", err) }
                ) {
                    updatedSnapshot = withContext(Dispatchers.IO) {
                        prefsRepo.updatePreferencesReturning { it.copy(githubToken = trimmedInputToken) }
                    }
                }
                if (!saved) return@launch
                updatedSnapshot ?: return@launch
            } else {
                currentPrefs
            }

            val token = trimmedInputToken.ifEmpty { committedPrefs.githubToken }
            val owner = committedPrefs.githubOwner.ifBlank { BuildConfig.GITHUB_OWNER }
            val repo = committedPrefs.githubRepo.ifBlank { BuildConfig.GITHUB_REPO }
            updater.checkForUpdate(owner = owner, repo = repo, githubToken = token, force = true)
        }
    }

    override fun downloadUpdate(info: ReleaseUpdateInfo, githubToken: String) {
        if (BuildConfig.IS_TV || Build.VERSION.SDK_INT < 26) return
        appScope.launch {
            val prefs = preferences.value
            val token = githubToken.ifBlank { prefs.githubToken }
            updater.downloadUpdate(info = info, githubToken = token)
        }
    }

    override fun installUpdate(apkFilePath: String) {
        if (BuildConfig.IS_TV || Build.VERSION.SDK_INT < 26) return
        updater.launchInstaller(File(apkFilePath)) { intent ->
            onLaunchIntent?.invoke(intent) ?: appContext.startActivity(intent)
        }
    }

    companion object {
        private const val RESOLVE_FAILURE_ERROR_CODE = -1001
        private const val ROOM_DETAIL_FAILURE_ERROR_CODE = -1002
        private const val CHAT_BATCH_WINDOW_MS = 110L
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
 * Runs a fire-and-forget persistence mutation from the UI bridge while propagating coroutine
 * cancellation and routing persistence/reconciliation errors to a user-visible handler instead of
 * crashing `appScope`.
 */
internal suspend fun executeBridgeMutation(
    onError: (Throwable) -> Unit,
    block: suspend () -> Unit
): Boolean {
    return try {
        block()
        true
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Exception) {
        onError(t)
        false
    }
}
