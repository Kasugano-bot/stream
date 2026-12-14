package io.github.kasuganobot.stream.di

import android.content.Context
import android.os.SystemClock
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import io.github.kasuganobot.stream.BuildConfig
import io.github.kasuganobot.stream.core.log.AppLog
import io.github.kasuganobot.stream.core.model.AppPreferences
import io.github.kasuganobot.stream.core.model.DanmakuConfig
import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.DanmakuMessage
import io.github.kasuganobot.stream.core.model.DecodeMode
import io.github.kasuganobot.stream.core.model.DirectRoomTarget
import io.github.kasuganobot.stream.core.model.LiveCategory
import io.github.kasuganobot.stream.core.model.LiveCategoryGroup
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.model.RecordedVideoItem
import io.github.kasuganobot.stream.core.model.RecordingState
import io.github.kasuganobot.stream.core.model.ReleaseUpdateInfo
import io.github.kasuganobot.stream.core.model.StreamLine
import io.github.kasuganobot.stream.core.model.StreamQuality
import io.github.kasuganobot.stream.core.model.VideoAspectMode
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.platform.DanmakuClient
import io.github.kasuganobot.stream.core.platform.LivePlatformRegistry
import io.github.kasuganobot.stream.core.platform.QrLoginCapable
import io.github.kasuganobot.stream.core.platform.QrLoginSession
import io.github.kasuganobot.stream.core.platform.QrPollStatus
import io.github.kasuganobot.stream.danmaku.DanmakuStage
import io.github.kasuganobot.stream.data.AppPreferencesRepository
import io.github.kasuganobot.stream.data.BackupManager
import io.github.kasuganobot.stream.data.UserLibraryRepository
import io.github.kasuganobot.stream.platform.bilibili.BilibiliExtractor
import io.github.kasuganobot.stream.platform.douyu.DouyuExtractor
import io.github.kasuganobot.stream.platform.huya.HuyaExtractor
import io.github.kasuganobot.stream.player.LivePlaybackServiceController
import io.github.kasuganobot.stream.player.LiveVideoSurface
import io.github.kasuganobot.stream.player.StreamPlayerController
import io.github.kasuganobot.stream.recorder.LiveStreamRecorder
import io.github.kasuganobot.stream.ui.LiveRoomUiState
import io.github.kasuganobot.stream.ui.StreamUiBridge
import io.github.kasuganobot.stream.ui.UiUpdateState
import io.github.kasuganobot.stream.updater.GithubReleaseUpdater
import io.github.kasuganobot.stream.updater.UpdateDownloadState
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class RealStreamUiBridge(
    context: Context
) : StreamUiBridge {

    private val appContext: Context = context.applicationContext
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val prefsRepo = AppPreferencesRepository(appContext)
    val libraryRepo = UserLibraryRepository(appContext)
    val backupManager = BackupManager(prefsRepo, libraryRepo)
    val updater = GithubReleaseUpdater(appContext, NetworkClientFactory.apiClient)

    val bilibiliExtractor = BilibiliExtractor(prefsRepo, NetworkClientFactory.apiClient)
    val huyaExtractor = HuyaExtractor(prefsRepo, NetworkClientFactory.apiClient)
    val douyuExtractor = DouyuExtractor(prefsRepo, NetworkClientFactory.apiClient)

    val registry = LivePlatformRegistry(
        listOf(bilibiliExtractor, huyaExtractor, douyuExtractor)
    )

    val playerController = StreamPlayerController(appContext, NetworkClientFactory.streamCallFactory)
    val streamRecorder = LiveStreamRecorder(appContext, NetworkClientFactory.streamCallFactory)

    override val preferences: StateFlow<AppPreferences> = prefsRepo.preferencesFlow
    override val platformCookies: StateFlow<Map<Platform, String>> = prefsRepo.cookiesFlow
    override val followedRooms: StateFlow<List<LiveRoom>> = libraryRepo.followedRooms
    override val favoriteCategories: StateFlow<List<LiveCategory>> = libraryRepo.favoriteCategories
    override val watchHistory: StateFlow<List<LiveRoom>> = libraryRepo.watchHistory
    override val searchHistory: StateFlow<List<String>> = libraryRepo.searchHistory
    override val recordings: StateFlow<List<RecordedVideoItem>> = libraryRepo.recordings

    private val _liveRoomState = MutableStateFlow(
        LiveRoomUiState(decodeMode = prefsRepo.preferencesFlow.value.decodeMode)
    )
    override val liveRoomState: StateFlow<LiveRoomUiState> = _liveRoomState.asStateFlow()

    val playbackServiceController = LivePlaybackServiceController(
        context = appContext,
        playerController = playerController,
        backgroundPlayFlow = prefsRepo.preferencesFlow.map { it.backgroundPlay }.distinctUntilChanged(),
        roomActiveFlow = _liveRoomState.map { it.room != null }.distinctUntilChanged(),
        initialBackgroundPlay = prefsRepo.preferencesFlow.value.backgroundPlay,
        initialRoomActive = false,
        onCloseRoom = { closeLiveRoom() },
        scope = appScope
    )

    private val _danmakuBus = MutableSharedFlow<DanmakuMessage>(
        replay = 0,
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val incomingDanmakuFlow: Flow<DanmakuMessage> = _danmakuBus.asSharedFlow()

    private val _externalRoomNavEvents = MutableSharedFlow<DirectRoomTarget>(
        replay = 1,
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val externalRoomNavigationEvents: Flow<DirectRoomTarget> = _externalRoomNavEvents.asSharedFlow()

    fun requestExternalRoomNavigation(platform: Platform, roomId: String) {
        val cleaned = roomId.trim()
        if (cleaned.isNotEmpty()) {
            _externalRoomNavEvents.tryEmit(DirectRoomTarget(platform, cleaned))
        }
    }

    private val _updateState = MutableStateFlow<UiUpdateState>(UiUpdateState.Idle)
    override val updateState: StateFlow<UiUpdateState> = _updateState.asStateFlow()

    //Callbacks bound by MainActivity for Activity-scoped actions (PiP, high refresh rate, install Intent)
    @Volatile
    var onApplyHighRefreshRate: ((Boolean) -> Unit)? = null

    @Volatile
    var onEnterPiP: (() -> Unit)? = null

    @Volatile
    var onLaunchIntent: ((android.content.Intent) -> Unit)? = null

    private val roomSessionTokenSeq = AtomicLong(0L)
    @Volatile
    private var activeRoomSessionToken: Long = 0L

    private val _isAppInForeground = MutableStateFlow(true)
    @Volatile
    private var danmakuSuspendedForBackground = false
    @Volatile
    private var autoPausedForBackground = false

    private val followedRefreshMutex = Mutex()
    private val fallbackNanoOrigin = System.nanoTime()
    @Volatile
    private var lastFollowedRefreshAtMs: Long = 0L

    private val didRunStartupUpdateCheck = AtomicBoolean(false)

    private var roomSessionJob: Job? = null
    private var streamResolveJob: Job? = null
    private var danmakuSessionJob: Job? = null
    private var activeDanmakuClient: DanmakuClient? = null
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
        val prefs by preferences.collectAsState()
        val roomState by liveRoomState.collectAsState()
        Box(modifier = modifier) {
            LiveVideoSurface(
                controller = playerController,
                modifier = Modifier.fillMaxSize()
            )
            DanmakuStage(
                messages = incomingDanmakuFlow,
                config = prefs.danmakuConfig,
                isPaused = !roomState.isPlaying || roomState.isInPictureInPicture,
                modifier = Modifier.fillMaxSize()
            )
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
            playerController.currentStream.collect { activeStream ->
                if (activeStream != null) {
                    _liveRoomState.update { state ->
                        if (state.room != null) state.copy(stream = activeStream) else state
                    }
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
                        val lastRefresh = lastFollowedRefreshAtMs
                        val elapsed = if (lastRefresh == 0L) Long.MAX_VALUE else (now - lastRefresh).coerceAtLeast(0L)
                        if (lastRefresh == 0L || elapsed >= intervalMs) {
                            if (libraryRepo.followedRooms.value.isNotEmpty()) {
                                refreshFollowedRooms().exceptionOrNull()?.let { err ->
                                    AppLog.w("Library", "Periodic followed rooms refresh failed: ${err.message}")
                                }
                            } else {
                                lastFollowedRefreshAtMs = now
                            }
                            delay(intervalMs)
                        } else {
                            delay((intervalMs - elapsed).coerceAtLeast(1L))
                        }
                    }
                }
        }

        // Optional silent startup GitHub update check when enabled (at-most-once)
        appScope.launch {
            prefsRepo.awaitLoaded()
            if (!prefsRepo.preferencesFlow.value.autoCheckUpdate) return@launch
            if (!didRunStartupUpdateCheck.compareAndSet(false, true)) return@launch
            delay(2000L)
            val prefs = prefsRepo.preferencesFlow.value
            if (!prefs.autoCheckUpdate) return@launch
            if (_updateState.value !is UiUpdateState.Idle) return@launch

            val owner = prefs.githubOwner.ifBlank { BuildConfig.GITHUB_OWNER }
            val repo = prefs.githubRepo.ifBlank { BuildConfig.GITHUB_REPO }
            // Silent check: only surface Available banner, don't nag on private-repo 404/rate-limit at startup
            val available = withContext(Dispatchers.IO) {
                try {
                    val tempUpdater = GithubReleaseUpdater(appContext, NetworkClientFactory.apiClient)
                    tempUpdater.checkForUpdate(owner, repo, prefs.githubToken)
                        .getOrNull()
                        ?.takeIf { it.hasUpdate }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
            }
            if (available != null && _updateState.value is UiUpdateState.Idle) {
                _updateState.value = UiUpdateState.Available(available)
            }
        }
    }

    fun setPictureInPictureState(inPiP: Boolean) {
        _liveRoomState.update { it.copy(isInPictureInPicture = inPiP) }
        if (inPiP) {
            playerController.setHostForegroundState(inForegroundOrPiP = true)
        }
    }

    override fun onAppForegrounded() {
        _isAppInForeground.value = true
        playerController.onHostForegrounded()
        val state = _liveRoomState.value
        val room = state.room
        if (autoPausedForBackground) {
            autoPausedForBackground = false
            if (room != null && !state.isLoadingRoom && room.status != LiveStatus.OFFLINE) {
                playerController.play()
            }
        }
        if (room != null &&
            !state.isLoadingRoom &&
            room.status != LiveStatus.OFFLINE &&
            (danmakuSuspendedForBackground || activeDanmakuClient == null)
        ) {
            danmakuSuspendedForBackground = false
            AppLog.i("Danmaku", "App foregrounded: restoring danmaku immediately for ${room.platform.id}#${room.realRoomId}")
            startDanmakuSession(room, token = activeRoomSessionToken)
        }
    }

    override fun onAppBackgrounded(inPiP: Boolean) {
        playerController.setHostForegroundState(inForegroundOrPiP = inPiP)
        if (!inPiP) {
            _isAppInForeground.value = false
            if (!preferences.value.backgroundPlay) {
                if (playerController.wantsActivePlayback.value) {
                    autoPausedForBackground = true
                }
                playerController.pause()
            } else {
                autoPausedForBackground = false
            }
            if (_liveRoomState.value.room != null && activeDanmakuClient != null) {
                danmakuSuspendedForBackground = true
                AppLog.i("Danmaku", "App backgrounded (non-PiP): suspending danmaku session")
                stopDanmakuSession()
                _liveRoomState.update { it.copy(danmakuConnected = false) }
            }
        }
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

    override suspend fun loadExploreRooms(platform: Platform?, page: Int): Result<List<LiveRoom>> =
        withContext(Dispatchers.IO) {
            if (platform == null) {
                runCatchingSuspend {
                    val rooms = registry.getAggregatedPopularRooms(page)
                    annotateFollowState(rooms)
                }
            } else {
                registry.get(platform).getPopularRooms(page).map { annotateFollowState(it) }
            }
        }

    override suspend fun loadCategories(platform: Platform): Result<List<LiveCategoryGroup>> =
        withContext(Dispatchers.IO) {
            registry.get(platform).getCategories()
        }

    override suspend fun loadCategoryRooms(category: LiveCategory, page: Int): Result<List<LiveRoom>> =
        withContext(Dispatchers.IO) {
            registry.get(category.platform).getCategoryRooms(category, page).map { annotateFollowState(it) }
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

    override suspend fun refreshFollowedRooms(): Result<List<LiveRoom>> =
        withContext(Dispatchers.IO) {
            followedRefreshMutex.withLock {
                try {
                    val saved = libraryRepo.followedRooms.value
                    if (saved.isEmpty()) {
                        lastFollowedRefreshAtMs = monotonicNowMs()
                        Result.success(emptyList())
                    } else {
                        val refreshed = registry.refreshRoomsStatus(saved, concurrency = 6)
                        libraryRepo.updateRefreshedRooms(refreshed)
                        lastFollowedRefreshAtMs = monotonicNowMs()
                        Result.success(libraryRepo.followedRooms.value)
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    lastFollowedRefreshAtMs = monotonicNowMs()
                    Result.failure(t)
                }
            }
        }

    override fun toggleFollow(room: LiveRoom) {
        appScope.launch {
            val nowFollowed = libraryRepo.toggleFollow(room)
            _liveRoomState.update { st ->
                val active = st.room
                if (active != null && active.platform == room.platform &&
                    (active.roomId == room.roomId || active.realRoomId == room.realRoomId)
                ) {
                    st.copy(room = active.copy(isFollowed = nowFollowed))
                } else {
                    st
                }
            }
        }
    }

    override fun togglePinRoom(platform: Platform, roomId: String) {
        appScope.launch {
            val nowPinned = libraryRepo.togglePin(platform, roomId)
            _liveRoomState.update { st ->
                val active = st.room
                if (active != null && active.platform == platform &&
                    (active.roomId == roomId || active.realRoomId == roomId)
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

        val token = nextRoomSessionToken()
        danmakuSuspendedForBackground = false
        autoPausedForBackground = false
        AppLog.i("LiveRoom", "Opening live room: platform=${platform.id} roomId=$cleanId sessionToken=$token")

        // Stop any previous room playback, recording, and danmaku cleanly
        roomSessionJob?.cancel()
        roomSessionJob = null
        streamResolveJob?.cancel()
        streamResolveJob = null
        stopDanmakuSession()
        if (streamRecorder.isRecording) {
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

        _liveRoomState.value = LiveRoomUiState(
            room = placeholder,
            isLoadingRoom = true,
            isResolvingStream = true,
            decodeMode = prefDecode,
            aspectMode = playerController.aspectMode.value,
            sleepTimerRemainingSec = playerController.sleepTimerRemainingSec.value
        )

        roomSessionJob = appScope.launch {
            if (token != activeRoomSessionToken) return@launch
            val extractor = registry.get(platform)
            val detailResult = withContext(Dispatchers.IO) {
                extractor.getRoomDetail(cleanId)
            }
            if (token != activeRoomSessionToken) return@launch

            val resolvedRoom = detailResult.getOrElse { err ->
                if (initialRoom == null) {
                    _liveRoomState.update {
                        it.copy(
                            isLoadingRoom = false,
                            isResolvingStream = false,
                            errorMessage = "获取直播间信息失败：${err.message ?: "网络异常"}"
                        )
                    }
                    return@launch
                }
                initialRoom
            }.let { fresh ->
                fresh.copy(
                    isFollowed = libraryRepo.isFollowed(platform, fresh.roomId) ||
                        libraryRepo.isFollowed(platform, fresh.realRoomId),
                    isPinned = libraryRepo.isPinned(platform, fresh.roomId) ||
                        libraryRepo.isPinned(platform, fresh.realRoomId)
                )
            }

            if (token != activeRoomSessionToken) return@launch

            _liveRoomState.update {
                it.copy(
                    room = resolvedRoom,
                    isLoadingRoom = false,
                    livePopularity = resolvedRoom.viewerCount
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
                _liveRoomState.update {
                    it.copy(
                        isResolvingStream = false,
                        errorMessage = "主播当前未开播"
                    )
                }
                return@launch
            }

            // Connect real-time Danmaku session in parallel with stream URL resolution (unless backgrounded non-PiP)
            if (_isAppInForeground.value || _liveRoomState.value.isInPictureInPicture) {
                startDanmakuSession(resolvedRoom, token = token)
            } else {
                danmakuSuspendedForBackground = true
            }

            // Resolve playable stream for user's preferred quality rank
            resolveAndPlayStream(
                room = resolvedRoom,
                preferredQualityId = null,
                preferredLineId = null,
                applyRankPreference = true,
                token = token
            )
        }
    }

    private fun resolveAndPlayStream(
        room: LiveRoom,
        preferredQualityId: String?,
        preferredLineId: String?,
        applyRankPreference: Boolean = false,
        token: Long = activeRoomSessionToken
    ) {
        if (token != activeRoomSessionToken) return
        streamResolveJob?.cancel()
        _liveRoomState.update { it.copy(isResolvingStream = true, errorMessage = null) }

        streamResolveJob = appScope.launch {
            if (token != activeRoomSessionToken) return@launch
            val extractor = registry.get(room.platform)
            val targetId = room.realRoomId.ifBlank { room.roomId }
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
                    Platform.DOUYU -> null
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
                    val chosenQuality = initial.qualities[rank.coerceAtMost(initial.qualities.lastIndex)]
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
                    _liveRoomState.update {
                        it.copy(
                            isResolvingStream = false,
                            errorMessage = "解析直播流失败：${err.message ?: "请尝试切换线路或登录账号"}"
                        )
                    }
                }
            )
        }
    }

    private fun startDanmakuSession(room: LiveRoom, token: Long = activeRoomSessionToken) {
        if (token != activeRoomSessionToken) return
        stopDanmakuSession()
        val client = registry.get(room.platform).createDanmakuClient(room)
        activeDanmakuClient = client

        danmakuSessionJob = appScope.launch {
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
                            if (event.count > 0L) {
                                _liveRoomState.update { it.copy(livePopularity = event.count) }
                            }
                        }
                        is DanmakuEvent.Message -> {
                            _danmakuBus.tryEmit(event.message)
                            _liveRoomState.update { current ->
                                val nextList = if (current.chatMessages.size >= 300) {
                                    current.chatMessages.drop(current.chatMessages.size - 299) + event.message
                                } else {
                                    current.chatMessages + event.message
                                }
                                current.copy(chatMessages = nextList)
                            }
                        }
                        is DanmakuEvent.Error -> {
                            AppLog.w("Danmaku", "Event error on ${room.platform.id}#${room.realRoomId}: ${event.reason}")
                        }
                    }
                }
            }
            withContext(Dispatchers.IO) {
                if (token == activeRoomSessionToken) {
                    client.connect()
                }
                if (token != activeRoomSessionToken) {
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
        if (oldClient != null) {
            appScope.launch(Dispatchers.IO) {
                try {
                    oldClient.disconnect()
                } catch (_: Throwable) {
                }
            }
        }
    }

    override fun closeLiveRoom() {
        val prevRoom = _liveRoomState.value.room
        if (prevRoom != null) {
            AppLog.i("LiveRoom", "Closing live room: ${prevRoom.platform.id}#${prevRoom.roomId}")
        }
        nextRoomSessionToken()
        danmakuSuspendedForBackground = false
        autoPausedForBackground = false
        roomSessionJob?.cancel()
        roomSessionJob = null
        streamResolveJob?.cancel()
        streamResolveJob = null
        stopDanmakuSession()
        if (streamRecorder.isRecording) {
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
        _liveRoomState.value = LiveRoomUiState(decodeMode = preferences.value.decodeMode)
    }

    override fun togglePlayPause() {
        playerController.togglePlayPause()
    }

    override fun reloadStream() {
        val token = activeRoomSessionToken
        val currentRoom = _liveRoomState.value.room ?: return
        val currentStream = _liveRoomState.value.stream
        resolveAndPlayStream(
            room = currentRoom,
            preferredQualityId = currentStream?.currentQuality?.id,
            preferredLineId = currentStream?.currentLine?.id,
            token = token
        )
    }

    override fun selectQuality(quality: StreamQuality) {
        val token = activeRoomSessionToken
        val currentRoom = _liveRoomState.value.room ?: return
        val currentStream = _liveRoomState.value.stream
        resolveAndPlayStream(
            room = currentRoom,
            preferredQualityId = quality.id,
            preferredLineId = currentStream?.currentLine?.id,
            token = token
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
            val updatedStream = currentStream.copy(
                currentLine = line,
                url = candidate.url,
                format = candidate.format,
                headers = currentStream.headers + candidate.headers,
                candidateUrls = reorderedCandidates
            )
            _liveRoomState.update { it.copy(stream = updatedStream, errorMessage = null) }
            val extractor = registry.get(currentRoom.platform)
            val targetId = currentRoom.realRoomId.ifBlank { currentRoom.roomId }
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
            appScope.launch(Dispatchers.IO) {
                val saved = streamRecorder.stopRecording()
                if (saved != null && persistedRecordingIds.add(saved.id)) {
                    libraryRepo.addRecording(saved)
                }
            }
        } else {
            val extractor = registry.get(room.platform)
            val targetId = room.realRoomId.ifBlank { room.roomId }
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
        onEnterPiP?.invoke()
    }

    override fun updatePreferences(transform: (AppPreferences) -> AppPreferences) {
        appScope.launch {
            val previousDecode = prefsRepo.preferencesFlow.value.decodeMode
            val previousHighRefresh = prefsRepo.preferencesFlow.value.highRefreshRate
            val previousAutoRefreshOnStall = prefsRepo.preferencesFlow.value.autoRefreshOnStall
            prefsRepo.updatePreferences(transform)
            val updated = prefsRepo.preferencesFlow.value
            if (updated.decodeMode != previousDecode) {
                playerController.setDecodeMode(updated.decodeMode)
            }
            if (updated.autoRefreshOnStall != previousAutoRefreshOnStall) {
                playerController.setAutoRefreshOnStall(updated.autoRefreshOnStall)
            }
            if (updated.highRefreshRate != previousHighRefresh) {
                onApplyHighRefreshRate?.invoke(updated.highRefreshRate)
            }
        }
    }

    override fun updateDanmakuConfig(transform: (DanmakuConfig) -> DanmakuConfig) {
        appScope.launch {
            prefsRepo.updateDanmakuConfig(transform)
        }
    }

    override fun applyHighRefreshRate(enabled: Boolean) {
        onApplyHighRefreshRate?.invoke(enabled)
    }

    override suspend fun savePlatformCookie(platform: Platform, cookie: String) {
        prefsRepo.setCookie(platform, cookie)
    }

    override suspend fun clearPlatformCookie(platform: Platform) {
        prefsRepo.clearCookie(platform)
    }

    override fun supportsQrLogin(platform: Platform): Boolean {
        return registry.get(platform) is QrLoginCapable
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
                prefsRepo.setCookie(platform, status.cookie)
            }
        }
        res
    }

    override suspend fun exportBackupJson(): Result<String> = withContext(Dispatchers.IO) {
        runCatchingSuspend { backupManager.exportBackupJson() }
    }

    override suspend fun importBackupJson(jsonString: String): Result<Int> =
        withContext(Dispatchers.IO) {
            backupManager.importBackupJson(jsonString)
        }

    override fun checkForUpdate(githubToken: String) {
        appScope.launch {
            val prefs = preferences.value
            val token = githubToken.ifBlank { prefs.githubToken }
            if (githubToken.isNotBlank() && githubToken != prefs.githubToken) {
                prefsRepo.updatePreferences { it.copy(githubToken = githubToken.trim()) }
            }
            val owner = prefs.githubOwner.ifBlank { BuildConfig.GITHUB_OWNER }
            val repo = prefs.githubRepo.ifBlank { BuildConfig.GITHUB_REPO }
            updater.checkForUpdate(owner = owner, repo = repo, githubToken = token)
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
}
