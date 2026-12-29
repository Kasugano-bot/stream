package io.github.kasuganobot.stream.ui

import android.graphics.Rect
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.ui.Modifier
import io.github.kasuganobot.stream.BuildConfig
import io.github.kasuganobot.stream.core.model.PlaybackSleepTimer
import io.github.kasuganobot.stream.core.model.AppPreferences
import io.github.kasuganobot.stream.core.model.BackupPreview
import io.github.kasuganobot.stream.core.model.DanmakuConfig
import io.github.kasuganobot.stream.core.model.DanmakuMessage
import io.github.kasuganobot.stream.core.model.DecodeMode
import io.github.kasuganobot.stream.core.model.DirectRoomTarget
import io.github.kasuganobot.stream.core.model.FollowGroup
import io.github.kasuganobot.stream.core.model.FollowGroupEdit
import io.github.kasuganobot.stream.core.model.LiveCategory
import io.github.kasuganobot.stream.core.model.LiveCategoryGroup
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
import io.github.kasuganobot.stream.core.platform.RoomPageResult
import java.util.Locale
import io.github.kasuganobot.stream.player.diagnostics.PlaybackDetails
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow

/**
 * Non-composable snapshot helper allowing `Flow.collectAsState(initial = ...)` to compute
 * an initial value inside `remember(this)` without reading [StateFlow.value] directly inside composition.
 */
internal fun <T, R> StateFlow<T>.snapshotMapped(mapper: (T) -> R): R = mapper(value)

/**
 * UI-layer representation of GitHub Release update checking, downloading, and installation.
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

enum class OpeningNetworkWait { ROOM, STREAM }

/**
 * Complete reactive playback, decoder, recording, and connection state for [LiveRoomScreen].
 * High-frequency chat messages are strictly isolated on [StreamUiBridge.liveChatMessages].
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
    /** Session transitions only. Read live counters from [StreamUiBridge.recordingProgress]. */
    val recordingState: RecordingState = RecordingState.Idle,
    val danmakuConnected: Boolean = false,
    val livePopularity: Long = 0L,
    val isInPictureInPicture: Boolean = false,
    val videoTrackDisabled: Boolean = false,
    val hasSelectedAudio: Boolean = false,
    val roomRetryAtMs: Long? = null,
    val roomDetailFailed: Boolean = false,
    val unavailableMessage: String? = null,
    val resolveRetryAtMs: Long? = null,
    val isResolveError: Boolean = false,
    val wantsPlayback: Boolean = false,
    val activePlaybackLine: StreamLine? = null,
    val hasPlayer: Boolean = false,
    val openingNetworkWait: OpeningNetworkWait? = null
) {
    internal fun withRecordingTransition(next: RecordingState): LiveRoomUiState {
        val current = recordingState
        if (current is RecordingState.Recording && next is RecordingState.Recording &&
            current.startedAtMs == next.startedAtMs && current.fileName == next.fileName
        ) return this
        return if (current == next) this else copy(recordingState = next)
    }

    val displayedLine: StreamLine?
        get() = stream?.let { activePlaybackLine ?: it.currentLine }

    fun canRecheckRoom(nowMs: Long): Boolean =
        !isLoadingRoom && !isResolvingStream && (roomRetryAtMs?.let { nowMs >= it } ?: roomDetailFailed)

    fun canRetryResolve(nowMs: Long): Boolean =
        !isLoadingRoom && !isResolvingStream && (resolveRetryAtMs == null || nowMs >= resolveRetryAtMs)

    val canResumeRoom: Boolean
        get() = room != null && room.status != LiveStatus.OFFLINE && !roomDetailFailed && roomRetryAtMs == null

    /** Leave the retry action accessible on failure, but allow inspection during a normal pause. */
    val canShowPlaybackDetails: Boolean
        get() = canResumeRoom && stream != null && hasPlayer && errorMessage == null &&
            resolveRetryAtMs == null && !isInPictureInPicture

    /** null hides connection-specific UI while both playback and chat are unavailable. */
    val chatConnection: Boolean? get() = danmakuConnected.takeIf { canResumeRoom && resolveRetryAtMs == null }

    val isListening: Boolean get() = videoTrackDisabled || stream?.currentQuality?.isAudioOnly == true
    fun hasPlaybackRequest(wantsPlayback: Boolean = this.wantsPlayback): Boolean =
        isPlaying || isBuffering || isResolvingStream || openingNetworkWait != null ||
            (wantsPlayback && errorMessage == null)

    val checkingOfflineRoom: Boolean
        get() = isLoadingRoom && stream == null && room?.status == LiveStatus.OFFLINE

    val showPlaybackProgress: Boolean
        get() = !isPlaying && (checkingOfflineRoom || isResolvingStream || isBuffering) && errorMessage == null

    val canTapToResume: Boolean
        get() = !isListening && !hasPlaybackRequest() && errorMessage == null && roomRetryAtMs == null &&
            (stream != null || roomDetailFailed || (!isLoadingRoom && canResumeRoom))

    internal fun afterPlaybackStop(): LiveRoomUiState {
        val cancelledDetail = openingNetworkWait == OpeningNetworkWait.ROOM
        return copy(
            isLoadingRoom = isLoadingRoom && !cancelledDetail,
            roomDetailFailed = roomDetailFailed || cancelledDetail,
            openingNetworkWait = null,
            isResolvingStream = false,
            isPlaying = false,
            isBuffering = false,
            stallRecoveryNotice = null
        )
    }

    // Failed quality/line lookups must not cover a working stream or disable zoom controls.
    internal fun afterResolveFailure(
        message: String,
        retryAtMs: Long?,
        playerError: String?,
        willResumeOnForeground: Boolean = false
    ): LiveRoomUiState {
        if (playerError != null) {
            return copy(isResolvingStream = false, errorMessage = playerError, isResolveError = false, resolveRetryAtMs = null)
        }
        if (stream != null && (isPlaying || isBuffering || wantsPlayback || willResumeOnForeground)) {
            return copy(isResolvingStream = false, errorMessage = null, isResolveError = false, resolveRetryAtMs = null)
        }
        return copy(
            isResolvingStream = false,
            danmakuConnected = stream != null && danmakuConnected,
            errorMessage = message,
            resolveRetryAtMs = retryAtMs,
            isResolveError = true
        )
    }

    val canEnterPiP: Boolean
        get() = canResumeRoom && stream != null && !isListening && (isPlaying || isBuffering)

    // Never swap away the video source underneath an active recording.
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
            val isSoft = isSoftwareDecodingActive ||
                (decodeMode == DecodeMode.SOFTWARE_ONLY && (!BuildConfig.IS_TV || activeVideoDecoderName.isBlank()))
            val modePrefix = if (isSoft) "软解" else "硬解"
            val shortCodec = shortenCodecName(activeVideoDecoderName)
            return if (shortCodec.isNotEmpty()) "$modePrefix · $shortCodec" else modePrefix
        }

    companion object {
        fun shortenCodecName(decoderName: String): String {
            val lower = decoderName.trim().lowercase(Locale.ROOT)
            if (lower.isEmpty()) return ""
            return when {
                "hevc" in lower || "h265" in lower -> "HEVC"
                "avc" in lower || "h264" in lower -> "AVC"
                "av1" in lower || "av01" in lower || "dav1d" in lower -> "AV1"
                "vp9" in lower -> "VP9"
                else -> decoderName.substringAfterLast('.').uppercase(Locale.ROOT).take(10)
            }
        }
    }
}

/**
 * Clean reactive contract binding [PureStreamRootApp] to platform extractors, Media3 playback,
 * 120Hz `DanmakuStage`, `LiveStreamRecorder`, DataStore persistence, SAF Backup, and GitHub Updater.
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
    val recordingProgress: StateFlow<RecordingState>
    val sleepTimer: StateFlow<PlaybackSleepTimer?>

    /**
     * Coalesced, 200-capacity live chat history stream decoupled from [liveRoomState]
     * so fullscreen / PiP / video player chrome experience 0 recompositions from chat traffic.
     */
    val liveChatMessages: StateFlow<List<DanmakuMessage>>
        get() = EmptyDanmakuMessagesStateFlow

    /**
     * 5-second rolling-average real stream bitrate & network download speed telemetry.
     */
    val streamTelemetry: StateFlow<LiveStreamTelemetryUi>
        get() = EmptyStreamTelemetryStateFlow

    fun playbackDetails(): Flow<PlaybackDetails?> = emptyFlow()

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
     * Real-time danmaku stream for the 120Hz `DanmakuStage` overlay.
     */
    val incomingDanmakuFlow: Flow<DanmakuMessage>
        get() = emptyFlow()

    val externalRoomNavigationEvents: Flow<DirectRoomTarget>
        get() = emptyFlow()

    /**
     * Emits when the active live room is closed externally by system UI (PiP dismissed or media notification close).
     */
    val roomDismissedEvents: Flow<Unit>
        get() = emptyFlow()

    /** A media control can dismiss playback while no Activity is observing navigation. */
    val roomClosedExternally: Boolean get() = false

    /**
     * Composable slot mounting `LiveVideoSurface` + 120Hz `DanmakuStage` directly inside `LiveRoomScreen`.
     */
    val videoAndDanmakuContent: @Composable (Modifier) -> Unit

    // --- GitHub Release In-App Updater State ---
    val updateState: StateFlow<UiUpdateState>

    // --- Discovery, Categories & Search ---
    suspend fun loadExploreRooms(
        platform: Platform?,
        page: Int = 1,
        forceRefresh: Boolean = false
    ): Result<List<LiveRoom>>
    suspend fun loadExploreRoomPage(
        platform: Platform?,
        page: Int = 1,
        forceRefresh: Boolean = false,
        onPreview: ((List<LiveRoom>) -> Unit)? = null
    ): Result<RoomPageResult> = loadExploreRooms(
        platform = platform,
        page = page,
        forceRefresh = forceRefresh
    ).map { RoomPageResult(rooms = it, hasMore = null) }
    suspend fun loadCategories(
        platform: Platform,
        forceRefresh: Boolean = false
    ): Result<List<LiveCategoryGroup>>
    suspend fun loadCategoryRooms(
        category: LiveCategory,
        page: Int = 1,
        forceRefresh: Boolean = false
    ): Result<List<LiveRoom>>
    suspend fun loadCategoryRoomPage(
        category: LiveCategory,
        page: Int = 1,
        forceRefresh: Boolean = false
    ): Result<RoomPageResult> = loadCategoryRooms(
        category = category,
        page = page,
        forceRefresh = forceRefresh
    ).map { RoomPageResult(rooms = it, hasMore = null) }
    suspend fun searchAllPlatforms(keyword: String, page: Int = 1): Result<Map<Platform, List<LiveRoom>>>
    suspend fun searchPlatform(platform: Platform, keyword: String, page: Int = 1): Result<List<LiveRoom>>
    suspend fun fetchRoomDetail(platform: Platform, roomId: String): Result<LiveRoom>

    // --- Library & Persistence Actions ---
    suspend fun refreshFollowedRooms(force: Boolean = true): Result<List<LiveRoom>>
    fun toggleFollow(room: LiveRoom)
    fun setFollow(room: LiveRoom, follow: Boolean)
    suspend fun editFollowGroups(edit: FollowGroupEdit)
    fun togglePinRoom(platform: Platform, roomId: String)
    fun toggleFavoriteCategory(category: LiveCategory)
    fun clearWatchHistory()
    fun addSearchQuery(query: String)
    fun removeSearchQuery(query: String)
    fun clearSearchHistory()
    suspend fun deleteRecording(item: RecordedVideoItem): Result<Unit>

    // --- Live Room Playback, Decoder, Aspect, Sleep Timer & Recording Controls ---
    fun openLiveRoom(platform: Platform, roomId: String, initialRoom: LiveRoom? = null)
    fun closeLiveRoom()
    fun togglePlayStop()
    fun reloadStream()
    fun selectQuality(quality: StreamQuality)
    fun selectLine(line: StreamLine)
    fun setListenOnly(enabled: Boolean)
    fun setDecodeMode(mode: DecodeMode)
    fun setAspectMode(mode: VideoAspectMode)
    fun setSleepTimer(minutes: Int?)
    fun toggleRecording()
    fun enterPictureInPicture()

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

    suspend fun exportBackup(uri: Uri): Result<Unit>
    suspend fun previewBackup(uri: Uri): Result<BackupPreview>
    suspend fun restoreBackup(preview: BackupPreview, merge: Boolean): Result<Int>

    fun checkForUpdate(githubToken: String = "")
    fun downloadUpdate(info: ReleaseUpdateInfo, githubToken: String = "")
    fun installUpdate(apkFilePath: String)
}
