package io.github.kasuganobot.stream.ui

import android.graphics.Rect
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import io.github.kasuganobot.stream.BuildConfig
import io.github.kasuganobot.stream.core.model.AppPreferences
import io.github.kasuganobot.stream.core.model.BackupPreview
import io.github.kasuganobot.stream.core.model.DanmakuConfig
import io.github.kasuganobot.stream.core.model.DanmakuMessage
import io.github.kasuganobot.stream.core.model.DanmakuSendCapability
import io.github.kasuganobot.stream.core.model.DanmakuSendResult
import io.github.kasuganobot.stream.core.model.DecodeMode
import io.github.kasuganobot.stream.core.model.DirectRoomTarget
import io.github.kasuganobot.stream.core.model.LiveCategory
import io.github.kasuganobot.stream.core.model.LiveCategoryGroup
import io.github.kasuganobot.stream.core.model.FollowGroup
import io.github.kasuganobot.stream.core.model.FollowGroupEdit
import io.github.kasuganobot.stream.core.model.FollowGroups
import io.github.kasuganobot.stream.core.model.followKey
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
import io.github.kasuganobot.stream.core.platform.QrLoginSession
import io.github.kasuganobot.stream.core.platform.QrPollStatus
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow

/**
 * UI-layer representation of GitHub Release update checking, downloading, and installation.
 * Decoupled from the updater implementation package so parallel modules merge cleanly.
 */
sealed interface UiUpdateState {
    data object Idle : UiUpdateState
    data object Checking : UiUpdateState
    data class UpToDate(val currentVersion: String = BuildConfig.VERSION_NAME) : UiUpdateState
    data class Available(val info: ReleaseUpdateInfo) : UiUpdateState
    data class Downloading(
        val info: ReleaseUpdateInfo,
        val bytesRead: Long,
        val totalBytes: Long,
        val progress: Float
    ) : UiUpdateState
    data class ReadyToInstall(
        val info: ReleaseUpdateInfo,
        val apkFilePath: String
    ) : UiUpdateState
    data class Error(
        val message: String,
        val isPrivateOrNotFound: Boolean = false
    ) : UiUpdateState
}

/**
 * 3-state adaptive LTPO / high-refresh display policy:
 * - [HIGH_120HZ]: Full 120Hz+ smoothness while browsing UI, player chrome/sheets open, >65fps video, or danmaku flying.
 * - [ADAPTIVE_VIDEO_60HZ]: Seamless-only 60Hz step-down during steady portrait/fullscreen/PiP <=65fps video-only playback (after 3.5s quiet debounce).
 * - [SAVER_60HZ]: Explicit 60Hz power-saving lock when user turns off 120Hz in Settings.
 */
enum class DisplayRefreshPolicy {
    HIGH_120HZ,
    ADAPTIVE_VIDEO_60HZ,
    SAVER_60HZ
}

private val EmptyDanmakuMessagesStateFlow: StateFlow<List<DanmakuMessage>> =
    MutableStateFlow(emptyList())

private val DefaultDisplayRefreshPolicyStateFlow: StateFlow<DisplayRefreshPolicy> =
    MutableStateFlow(DisplayRefreshPolicy.HIGH_120HZ)

private val EmptyVideoBoundsStateFlow: StateFlow<Rect?> =
    MutableStateFlow(null)

private val DefaultPlatformAuthHealthStateFlow: StateFlow<Map<Platform, PlatformAuthHealth>> =
    MutableStateFlow(
        Platform.entries.associateWith { platform ->
            PlatformAuthHealth(platform = platform, status = PlatformAuthStatus.NOT_LOGGED_IN)
        }
    )

/**
 * 5-second rolling-average real stream telemetry (media bitrate, actual network download speed,
 * and rendered video FPS) decoupled from [LiveRoomUiState] so hidden fullscreen chrome & PiP
 * incur 0.0 recompositions/sec.
 */
@Immutable
data class LiveStreamTelemetryUi(
    val mediaBitrateBps: Long = 0L,
    val networkBytesPerSec: Long = 0L,
    val renderedFps: Float = 0f,
    val hasSample: Boolean = false
)

private val EmptyStreamTelemetryStateFlow: StateFlow<LiveStreamTelemetryUi> =
    MutableStateFlow(LiveStreamTelemetryUi())

/**
 * Complete reactive playback, decoder, recording, and live chat state for [LiveRoomScreen].
 */
@Immutable
data class LiveRoomUiState(
    val room: LiveRoom? = null,
    val isLoadingRoom: Boolean = false,
    val stream: PlayableStream? = null,
    val isResolvingStream: Boolean = false,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val errorMessage: String? = null,
    val stallRecoveryNotice: String? = null,
    val videoSize: Pair<Int, Int> = 0 to 0,
    val decodeMode: DecodeMode = DecodeMode.HARDWARE_DEFAULT,
    val activeVideoDecoderName: String = "",
    val isSoftwareDecodingActive: Boolean = false,
    val aspectMode: VideoAspectMode = VideoAspectMode.CONTAIN,
    val sleepTimerRemainingSec: Long? = null,
    val recordingState: RecordingState = RecordingState.Idle,
    val danmakuConnected: Boolean = false,
    val livePopularity: Long = 0L,
    val chatMessages: List<DanmakuMessage> = emptyList(),
    val isInPictureInPicture: Boolean = false,
    val videoTrackDisabled: Boolean = false,
    val hasSelectedAudio: Boolean = false,
    val roomRetryAtMs: Long? = null,
    val roomDetailFailed: Boolean = false
) {
    fun canRecheckRoom(nowMs: Long): Boolean =
        !isLoadingRoom && !isResolvingStream && (roomRetryAtMs?.let { nowMs >= it } ?: roomDetailFailed)

    val canResumeRoom: Boolean
        get() = room != null && room.status != LiveStatus.OFFLINE && !roomDetailFailed && roomRetryAtMs == null

    /** null hides connection-specific UI while both playback and chat are unavailable. */
    val chatConnection: Boolean? get() = danmakuConnected.takeIf { canResumeRoom }

    val isListening: Boolean get() = videoTrackDisabled || stream?.currentQuality?.isAudioOnly == true
    val canEnterPiP: Boolean get() = room != null && !isListening && (isPlaying || isBuffering)

    // Never swap away the video source underneath an active recording. A paused
    // player can change tracks in place without an implicit play() on re-resolve.
    val dedicatedAudio: StreamQuality?
        get() = if (isPlaying && recordingState !is RecordingState.Recording) {
            stream?.audioOnlyQuality ?: stream?.qualities?.firstOrNull { it.isAudioOnly }
        } else null
    val canToggleListening: Boolean
        get() = stream != null && !isInPictureInPicture && !isResolvingStream &&
            (isListening || hasSelectedAudio || dedicatedAudio != null)

    fun videoQualityForReturn(previousId: String?): StreamQuality? {
        val choices = stream?.qualities ?: return null
        return choices.firstOrNull { !it.isAudioOnly && it.id == previousId }
            ?: choices.firstOrNull { !it.isAudioOnly }
    }

    val effectiveViewerText: String
        get() = when {
            livePopularity > 0L -> LiveRoom.formatViewerCount(livePopularity)
            room != null && room.onlineText.isNotBlank() && room.onlineText != "0" -> room.onlineText
            room != null && room.viewerCount > 0L -> LiveRoom.formatViewerCount(room.viewerCount)
            else -> "直播"
        }

    val decoderBadgeLabel: String
        get() {
            val isSoft = isSoftwareDecodingActive || decodeMode == DecodeMode.SOFTWARE_ONLY
            val modePrefix = if (isSoft) "软解" else "硬解"
            val shortCodec = shortenCodecName(activeVideoDecoderName)
            return if (shortCodec.isNotEmpty()) "$modePrefix · $shortCodec" else modePrefix
        }

    companion object {
        fun shortenCodecName(decoderName: String): String {
            val lower = decoderName.trim().lowercase()
            if (lower.isEmpty()) return ""
            return when {
                "hevc" in lower || "h265" in lower -> "HEVC"
                "avc" in lower || "h264" in lower -> "AVC"
                "av1" in lower || "av01" in lower || "dav1d" in lower -> "AV1"
                "vp9" in lower -> "VP9"
                else -> decoderName.substringAfterLast('.').uppercase().take(10)
            }
        }
    }
}

/**
 * Single clean contract binding [PureStreamRootApp] to:
 * - Platform extractors (`LivePlatformRegistry`)
 * - Media3 player (`StreamPlayerController`), 120Hz `DanmakuStage`, and `LiveStreamRecorder`
 * - Persistence, Auth Cookies, JSON Backup/Restore, and GitHub Release In-App Updater.
 */
@Stable
interface StreamUiBridge {
    // --- Reactive Preferences, Auth & Library State ---
    val preferences: StateFlow<AppPreferences>
    val platformCookies: StateFlow<Map<Platform, String>>
    val platformAuthHealth: StateFlow<Map<Platform, PlatformAuthHealth>>
        get() = DefaultPlatformAuthHealthStateFlow
    val followedRooms: StateFlow<List<LiveRoom>>
    val followGroups: StateFlow<List<FollowGroup>>
    val favoriteCategories: StateFlow<List<LiveCategory>>
    val watchHistory: StateFlow<List<LiveRoom>>
    val searchHistory: StateFlow<List<String>>
    val recordings: StateFlow<List<RecordedVideoItem>>

    // --- Live Room Player, Danmaku & Recording Slot ---
    val liveRoomState: StateFlow<LiveRoomUiState>

    /**
     * Coalesced, 200-capacity live chat history stream decoupled from [liveRoomState]
     * so fullscreen / PiP / video player chrome experience 0 recompositions from chat traffic.
     */
    val liveChatMessages: StateFlow<List<DanmakuMessage>>
        get() = EmptyDanmakuMessagesStateFlow

    /**
     * 5-second rolling-average real stream bitrate & network download speed telemetry.
     * Decoupled from [liveRoomState] so hidden fullscreen chrome and PiP experience 0 recompositions.
     */
    val streamTelemetry: StateFlow<LiveStreamTelemetryUi>
        get() = EmptyStreamTelemetryStateFlow

    /**
     * Reactive 3-state display refresh policy computed from user preference, cinema video-only state,
     * active flying danmaku, and video stream FPS.
     */
    val displayRefreshPolicy: StateFlow<DisplayRefreshPolicy>
        get() = DefaultDisplayRefreshPolicyStateFlow

    /**
     * Current window-space bounds of the active video viewport used for smooth Android 12–17 PiP `sourceRectHint`.
     */
    val videoBoundsInWindow: StateFlow<Rect?>
        get() = EmptyVideoBoundsStateFlow

    /**
     * Optional real-time danmaku stream for the 120Hz [DanmakuStage] overlay.
     */
    val incomingDanmakuFlow: Flow<DanmakuMessage>
        get() = emptyFlow()

    val externalRoomNavigationEvents: Flow<DirectRoomTarget>
        get() = emptyFlow()

    /**
     * Emits when the active live room is closed externally by system UI (e.g. dismissing the PiP
     * window via 'X'/swipe or tapping "关闭" on the background media notification), signaling
     * [PureStreamRootApp] to pop the `room/...` route back to the previous screen immediately.
     */
    val roomDismissedEvents: Flow<Unit>
        get() = emptyFlow()

    /** A media control can dismiss playback while no Activity is observing navigation. */
    val roomClosedExternally: Boolean get() = false

    /**
     * Composable slot mounting `LiveVideoSurface` + 120Hz `DanmakuStage` directly inside [LiveRoomScreen].
     */
    val videoAndDanmakuContent: @Composable (Modifier) -> Unit

    // --- GitHub Release In-App Updater State ---
    val updateState: StateFlow<UiUpdateState>

    // --- Discovery, Categories & Search ---
    /**
     * Loads trending rooms. When [platform] is `null`, returns cross-platform interleaved trending rooms ("精选聚合").
     */
    suspend fun loadExploreRooms(
        platform: Platform?,
        page: Int = 1,
        forceRefresh: Boolean = false
    ): Result<List<LiveRoom>>
    suspend fun loadCategories(
        platform: Platform,
        forceRefresh: Boolean = false
    ): Result<List<LiveCategoryGroup>>
    suspend fun loadCategoryRooms(
        category: LiveCategory,
        page: Int = 1,
        forceRefresh: Boolean = false
    ): Result<List<LiveRoom>>
    suspend fun searchAllPlatforms(keyword: String, page: Int = 1): Result<Map<Platform, List<LiveRoom>>>
    suspend fun searchPlatform(platform: Platform, keyword: String, page: Int = 1): Result<List<LiveRoom>>
    suspend fun fetchRoomDetail(platform: Platform, roomId: String): Result<LiveRoom>

    // --- Library & Persistence Actions ---
    suspend fun refreshFollowedRooms(force: Boolean = true): Result<List<LiveRoom>>
    fun toggleFollow(room: LiveRoom)
    suspend fun editFollowGroups(edit: FollowGroupEdit)
    fun togglePinRoom(platform: Platform, roomId: String)
    fun toggleFavoriteCategory(category: LiveCategory)
    fun clearWatchHistory()
    fun addSearchQuery(query: String)
    fun removeSearchQuery(query: String)
    fun clearSearchHistory()
    fun deleteRecording(item: RecordedVideoItem)

    // --- Live Room Playback, Decoder, Aspect, Sleep Timer & Recording Controls ---
    fun openLiveRoom(platform: Platform, roomId: String, initialRoom: LiveRoom? = null)
    fun closeLiveRoom()
    fun togglePlayPause()
    fun reloadStream()
    fun selectQuality(quality: StreamQuality)
    fun selectLine(line: StreamLine)
    fun setListenOnly(enabled: Boolean)
    fun setDecodeMode(mode: DecodeMode)
    fun setAspectMode(mode: VideoAspectMode)
    fun setSleepTimer(minutes: Int?)
    fun toggleRecording()
    fun enterPictureInPicture()

    // --- Authenticated Live Danmaku Sending ---
    fun danmakuSendCapability(platform: Platform): DanmakuSendCapability =
        if (platform.supportsAccountLogin) {
            DanmakuSendCapability.Supported(requiresIsolatedWebView = platform == Platform.DOUYIN)
        } else {
            DanmakuSendCapability.Unsupported("${platform.displayName} 暂不支持发送弹幕")
        }

    suspend fun sendLiveDanmaku(content: String): DanmakuSendResult =
        DanmakuSendResult.Unsupported("当前模式暂不支持发送弹幕")

    fun prewarmDanmakuSender() {}

    fun notifyExternalDanmakuSent(content: String, updatedCookie: String? = null) {}
    fun notifyExternalDanmakuAuthExpired(reason: String) {}

    // --- App Lifecycle & Adaptive LTPO / Memory Trim Callbacks ---
    fun onAppForegrounded() {}
    fun onAppBackgrounded(inPiP: Boolean) {}
    fun onTrimMemory(level: Int) {}
    fun setCinemaVideoOnlyState(active: Boolean) {}
    fun setDanmakuActiveWork(active: Boolean) {}
    fun setActiveVideoFrameRate(fps: Float) {}
    fun updateVideoBoundsInWindow(bounds: Rect?) {}

    // --- Preferences, High Refresh Rate, Auth, Backup & Update Actions ---
    fun updatePreferences(transform: (AppPreferences) -> AppPreferences)
    fun updateDanmakuConfig(transform: (DanmakuConfig) -> DanmakuConfig)
    fun applyHighRefreshRate(enabled: Boolean) {}

    suspend fun savePlatformCookie(platform: Platform, cookie: String)
    suspend fun clearPlatformCookie(platform: Platform)
    suspend fun verifyPlatformSession(
        platform: Platform,
        force: Boolean = true
    ): PlatformAuthHealth =
        platformAuthHealth.value[platform]
            ?: PlatformAuthHealth(platform = platform, status = PlatformAuthStatus.NOT_LOGGED_IN)

    suspend fun verifyAllPlatformSessions(
        force: Boolean = true
    ): Map<Platform, PlatformAuthHealth> = platformAuthHealth.value

    fun supportsQrLogin(platform: Platform): Boolean = platform.supportsAccountLogin
    suspend fun createQrLoginSession(platform: Platform): Result<QrLoginSession>
    suspend fun pollQrLoginSession(platform: Platform, session: QrLoginSession): Result<QrPollStatus>

    suspend fun exportBackupJson(): Result<String>
    suspend fun previewBackup(uri: Uri): Result<BackupPreview>
    suspend fun restoreBackup(preview: BackupPreview, merge: Boolean): Result<Int>

    fun checkForUpdate(githubToken: String = "")
    fun downloadUpdate(info: ReleaseUpdateInfo, githubToken: String = "")
    fun installUpdate(apkFilePath: String)
}

/**
 * In-memory preview/test implementation of [StreamUiBridge] with zero external side effects.
 */
class PreviewStreamUiBridge(
    initialPreferences: AppPreferences = AppPreferences(),
    initialFollowed: List<LiveRoom> = emptyList(),
    initialExplore: List<LiveRoom> = emptyList()
) : StreamUiBridge {
    override val preferences = MutableStateFlow(initialPreferences)
    override val platformCookies = MutableStateFlow<Map<Platform, String>>(emptyMap())
    override val platformAuthHealth = MutableStateFlow(
        Platform.entries.associateWith { platform ->
            PlatformAuthHealth(platform = platform, status = PlatformAuthStatus.NOT_LOGGED_IN)
        }
    )
    override val followedRooms = MutableStateFlow(initialFollowed)
    override val followGroups = MutableStateFlow<List<FollowGroup>>(emptyList())
    override val favoriteCategories = MutableStateFlow<List<LiveCategory>>(emptyList())
    override val watchHistory = MutableStateFlow<List<LiveRoom>>(emptyList())
    override val searchHistory = MutableStateFlow<List<String>>(emptyList())
    override val recordings = MutableStateFlow<List<RecordedVideoItem>>(emptyList())
    override val liveRoomState = MutableStateFlow(LiveRoomUiState())
    override val liveChatMessages = MutableStateFlow<List<DanmakuMessage>>(emptyList())
    override val streamTelemetry = MutableStateFlow(LiveStreamTelemetryUi())
    override val updateState = MutableStateFlow<UiUpdateState>(UiUpdateState.Idle)
    private val exploreRooms = initialExplore

    override val videoAndDanmakuContent: @Composable (Modifier) -> Unit = { modifier ->
        Box(
            modifier = modifier.background(Color.Black),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "流光直播 · 120Hz 视频与弹幕渲染层",
                color = Color.White.copy(alpha = 0.78f),
                style = MaterialTheme.typography.bodyMedium
            )
        }
    }

    override suspend fun loadExploreRooms(
        platform: Platform?,
        page: Int,
        forceRefresh: Boolean
    ): Result<List<LiveRoom>> {
        val list = if (platform == null) exploreRooms else exploreRooms.filter { it.platform == platform }
        return Result.success(if (page == 1) list else emptyList())
    }

    override suspend fun loadCategories(
        platform: Platform,
        forceRefresh: Boolean
    ): Result<List<LiveCategoryGroup>> =
        Result.success(emptyList())

    override suspend fun loadCategoryRooms(
        category: LiveCategory,
        page: Int,
        forceRefresh: Boolean
    ): Result<List<LiveRoom>> =
        Result.success(emptyList())

    override suspend fun searchAllPlatforms(keyword: String, page: Int): Result<Map<Platform, List<LiveRoom>>> =
        Result.success(
            Platform.entries.associateWith { p ->
                exploreRooms.filter {
                    it.platform == p && (it.title.contains(keyword, true) || it.streamerName.contains(keyword, true))
                }
            }
        )

    override suspend fun searchPlatform(platform: Platform, keyword: String, page: Int): Result<List<LiveRoom>> =
        Result.success(
            exploreRooms.filter {
                it.platform == platform && (it.title.contains(keyword, true) || it.streamerName.contains(keyword, true))
            }
        )

    override suspend fun fetchRoomDetail(platform: Platform, roomId: String): Result<LiveRoom> {
        val found = exploreRooms.firstOrNull {
            it.platform == platform && it.roomId.equals(roomId, ignoreCase = true)
        } ?: LiveRoom(
            platform = platform,
            roomId = roomId,
            title = "${platform.displayName} #$roomId",
            streamerName = "主播 $roomId"
        )
        return Result.success(found)
    }

    override suspend fun refreshFollowedRooms(force: Boolean): Result<List<LiveRoom>> =
        Result.success(followedRooms.value)

    override fun toggleFollow(room: LiveRoom) {
        val current = followedRooms.value.toMutableList()
        val idx = current.indexOfFirst { it.uniqueKey.equals(room.uniqueKey, ignoreCase = true) }
        if (idx >= 0) {
            current.removeAt(idx)
            followGroups.value = followGroups.value.map { it.copy(roomKeys = it.roomKeys - room.followKey) }
        } else {
            current.add(0, room.copy(isFollowed = true))
        }
        followedRooms.value = current
    }

    override suspend fun editFollowGroups(edit: FollowGroupEdit) {
        followGroups.value = FollowGroups.applyEdit(followGroups.value, followedRooms.value, edit)
    }

    override fun togglePinRoom(platform: Platform, roomId: String) {
        followedRooms.value = followedRooms.value.map {
            if (it.platform == platform && it.roomId.equals(roomId, ignoreCase = true)) {
                it.copy(isPinned = !it.isPinned)
            } else {
                it
            }
        }.sortedWith(compareByDescending<LiveRoom> { it.isPinned }.thenBy { it.status.ordinal })
    }

    override fun toggleFavoriteCategory(category: LiveCategory) {
        val current = favoriteCategories.value.toMutableList()
        val idx = current.indexOfFirst { it.uniqueKey == category.uniqueKey }
        if (idx >= 0) current.removeAt(idx) else current.add(0, category)
        favoriteCategories.value = current
    }

    override fun clearWatchHistory() {
        watchHistory.value = emptyList()
    }

    override fun addSearchQuery(query: String) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return
        searchHistory.value = listOf(trimmed) + searchHistory.value.filterNot { it == trimmed }.take(19)
    }

    override fun removeSearchQuery(query: String) {
        searchHistory.value = searchHistory.value.filterNot { it == query }
    }

    override fun clearSearchHistory() {
        searchHistory.value = emptyList()
    }

    override fun deleteRecording(item: RecordedVideoItem) {
        recordings.value = recordings.value.filterNot { it.id == item.id }
    }

    override fun openLiveRoom(platform: Platform, roomId: String, initialRoom: LiveRoom?) {
        val target = initialRoom ?: LiveRoom(
            platform = platform,
            roomId = roomId,
            title = "${platform.shortName} 直播间 #$roomId",
            streamerName = "主播 $roomId"
        )
        liveChatMessages.value = emptyList()
        liveRoomState.value = liveRoomState.value.copy(
            room = target,
            isPlaying = true,
            decodeMode = preferences.value.decodeMode
        )
    }

    override fun closeLiveRoom() {
        liveChatMessages.value = emptyList()
        streamTelemetry.value = LiveStreamTelemetryUi()
        liveRoomState.value = LiveRoomUiState()
    }

    override fun togglePlayPause() {
        liveRoomState.value = liveRoomState.value.copy(isPlaying = !liveRoomState.value.isPlaying)
    }

    override fun reloadStream() {}

    override fun selectQuality(quality: StreamQuality) {
        val s = liveRoomState.value.stream ?: return
        liveRoomState.value = liveRoomState.value.copy(stream = s.copy(currentQuality = quality))
    }

    override fun selectLine(line: StreamLine) {
        val s = liveRoomState.value.stream ?: return
        liveRoomState.value = liveRoomState.value.copy(stream = s.copy(currentLine = line))
    }

    override fun setListenOnly(enabled: Boolean) {
        liveRoomState.value = liveRoomState.value.copy(videoTrackDisabled = enabled)
    }

    override fun setDecodeMode(mode: DecodeMode) {
        liveRoomState.value = liveRoomState.value.copy(
            decodeMode = mode,
            isSoftwareDecodingActive = mode == DecodeMode.SOFTWARE_ONLY
        )
    }

    override fun setAspectMode(mode: VideoAspectMode) {
        liveRoomState.value = liveRoomState.value.copy(aspectMode = mode)
    }

    override fun setSleepTimer(minutes: Int?) {
        liveRoomState.value = liveRoomState.value.copy(
            sleepTimerRemainingSec = minutes?.takeIf { it > 0 }?.let { it * 60L }
        )
    }

    override fun toggleRecording() {
        val current = liveRoomState.value.recordingState
        liveRoomState.value = liveRoomState.value.copy(
            recordingState = if (current is RecordingState.Recording) {
                RecordingState.Idle
            } else {
                RecordingState.Recording(
                    fileName = "PureStream_preview.flv",
                    startedAtMs = System.currentTimeMillis(),
                    bytesWritten = 18_400_000L,
                    durationSec = 84L
                )
            }
        )
    }

    override fun enterPictureInPicture() {}

    override fun updatePreferences(transform: (AppPreferences) -> AppPreferences) {
        preferences.value = transform(preferences.value)
    }

    override fun updateDanmakuConfig(transform: (DanmakuConfig) -> DanmakuConfig) {
        preferences.value = preferences.value.copy(
            danmakuConfig = transform(preferences.value.danmakuConfig)
        )
    }

    override suspend fun savePlatformCookie(platform: Platform, cookie: String) {
        if (!platform.supportsAccountLogin) return
        val trimmed = cookie.trim()
        if (trimmed.isEmpty()) {
            clearPlatformCookie(platform)
            return
        }
        platformCookies.value = platformCookies.value + (platform to trimmed)
        val now = System.currentTimeMillis()
        platformAuthHealth.value = platformAuthHealth.value + (
            platform to PlatformAuthHealth(
                platform = platform,
                status = PlatformAuthStatus.VALID,
                accountName = "${platform.shortName}测试用户",
                lastCheckedAtEpochMs = now,
                lastVerifiedValidAtEpochMs = now
            )
        )
    }

    override suspend fun clearPlatformCookie(platform: Platform) {
        platformCookies.value = platformCookies.value - platform
        platformAuthHealth.value = platformAuthHealth.value + (
            platform to PlatformAuthHealth(
                platform = platform,
                status = PlatformAuthStatus.NOT_LOGGED_IN
            )
        )
    }

    override suspend fun verifyPlatformSession(
        platform: Platform,
        force: Boolean
    ): PlatformAuthHealth {
        if (!platform.supportsAccountLogin) {
            return PlatformAuthHealth(platform = platform, status = PlatformAuthStatus.NOT_LOGGED_IN)
        }
        val cookie = platformCookies.value[platform].orEmpty().trim()
        val now = System.currentTimeMillis()
        val existing = platformAuthHealth.value[platform]
            ?: PlatformAuthHealth(platform = platform, status = PlatformAuthStatus.NOT_LOGGED_IN)
        val updated = if (cookie.isEmpty()) {
            PlatformAuthHealth(platform = platform, status = PlatformAuthStatus.NOT_LOGGED_IN)
        } else if (existing.status == PlatformAuthStatus.UNVERIFIED ||
            existing.status == PlatformAuthStatus.NOT_LOGGED_IN
        ) {
            existing.copy(
                status = PlatformAuthStatus.VALID,
                accountName = existing.accountName.ifBlank { "${platform.shortName}测试用户" },
                lastCheckedAtEpochMs = now,
                lastVerifiedValidAtEpochMs = now
            )
        } else {
            existing.copy(lastCheckedAtEpochMs = now)
        }
        platformAuthHealth.value = platformAuthHealth.value + (platform to updated)
        return updated
    }

    override suspend fun verifyAllPlatformSessions(
        force: Boolean
    ): Map<Platform, PlatformAuthHealth> {
        for (p in Platform.loginSupportedEntries) {
            if (!platformCookies.value[p].isNullOrBlank()) {
                verifyPlatformSession(p, force = force)
            }
        }
        return platformAuthHealth.value
    }

    override suspend fun createQrLoginSession(platform: Platform): Result<QrLoginSession> =
        Result.failure(UnsupportedOperationException("Preview bridge"))

    override suspend fun pollQrLoginSession(
        platform: Platform,
        session: QrLoginSession
    ): Result<QrPollStatus> = Result.success(QrPollStatus.WaitingScan)

    override suspend fun exportBackupJson(): Result<String> = Result.success("{}")

    override suspend fun previewBackup(uri: Uri): Result<BackupPreview> =
        Result.failure(UnsupportedOperationException("预览环境无法读取本机文件"))
    override suspend fun restoreBackup(preview: BackupPreview, merge: Boolean): Result<Int> = Result.success(0)

    override fun checkForUpdate(githubToken: String) {
        updateState.value = UiUpdateState.UpToDate()
    }

    override fun downloadUpdate(info: ReleaseUpdateInfo, githubToken: String) {}

    override fun installUpdate(apkFilePath: String) {}
}
