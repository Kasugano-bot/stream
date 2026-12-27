package io.github.kasuganobot.stream.ui

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import io.github.kasuganobot.stream.core.model.PlaybackSleepTimer
import io.github.kasuganobot.stream.core.model.AppPreferences
import io.github.kasuganobot.stream.core.model.BackupPreview
import io.github.kasuganobot.stream.core.model.DanmakuConfig
import io.github.kasuganobot.stream.core.model.DanmakuMessage
import io.github.kasuganobot.stream.core.model.DecodeMode
import io.github.kasuganobot.stream.core.model.FollowGroup
import io.github.kasuganobot.stream.core.model.FollowGroupEdit
import io.github.kasuganobot.stream.core.model.FollowGroups
import io.github.kasuganobot.stream.core.model.LiveCategory
import io.github.kasuganobot.stream.core.model.LiveCategoryGroup
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlatformAuthHealth
import io.github.kasuganobot.stream.core.model.PlatformAuthStatus
import io.github.kasuganobot.stream.core.model.RecordedVideoItem
import io.github.kasuganobot.stream.core.model.RecordingState
import io.github.kasuganobot.stream.core.model.ReleaseUpdateInfo
import io.github.kasuganobot.stream.core.model.StreamLine
import io.github.kasuganobot.stream.core.model.StreamQuality
import io.github.kasuganobot.stream.core.model.VideoAspectMode
import io.github.kasuganobot.stream.core.model.followKey
import io.github.kasuganobot.stream.core.model.matchesRoomId
import io.github.kasuganobot.stream.core.model.matchesSameRoom
import io.github.kasuganobot.stream.core.platform.QrLoginSession
import io.github.kasuganobot.stream.core.platform.QrPollStatus
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * In-memory unit-test fake implementation of [StreamUiBridge] with zero external side effects,
 * kept exclusively in `src/test` out of the production `src/main` source set.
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
    override val recordingProgress = MutableStateFlow<RecordingState>(RecordingState.Idle)
    override val sleepTimer = MutableStateFlow<PlaybackSleepTimer?>(null)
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
    ): Result<List<LiveCategoryGroup>> = Result.success(emptyList())

    override suspend fun loadCategoryRooms(
        category: LiveCategory,
        page: Int,
        forceRefresh: Boolean
    ): Result<List<LiveRoom>> = Result.success(emptyList())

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
        val idx = current.indexOfFirst { it.matchesSameRoom(room) }
        if (idx >= 0) {
            val removed = current.removeAt(idx)
            followGroups.value = followGroups.value.map { it.copy(roomKeys = it.roomKeys - removed.followKey) }
        } else {
            current.add(0, room.copy(isFollowed = true))
        }
        followedRooms.value = current
    }

    override fun setFollow(room: LiveRoom, follow: Boolean) {
        val current = followedRooms.value.toMutableList()
        val existingIndices = current.indices.filter { current[it].matchesSameRoom(room) }
        if (follow) {
            if (existingIndices.isEmpty()) {
                current.add(0, room.copy(isFollowed = true))
                followedRooms.value = current
            }
        } else if (existingIndices.isNotEmpty()) {
            val removedKeys = existingIndices.map { current[it].followKey }.toSet()
            followedRooms.value = current.filterIndexed { index, _ -> index !in existingIndices }
            followGroups.value = followGroups.value.map { it.copy(roomKeys = it.roomKeys - removedKeys) }
        }
    }

    override suspend fun editFollowGroups(edit: FollowGroupEdit) {
        followGroups.value = FollowGroups.applyEdit(followGroups.value, followedRooms.value, edit)
    }

    override fun togglePinRoom(platform: Platform, roomId: String) {
        followedRooms.value = followedRooms.value.map {
            if (it.matchesRoomId(platform, roomId)) {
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

    override suspend fun deleteRecording(item: RecordedVideoItem): Result<Unit> {
        recordings.value = recordings.value.filterNot { it.id == item.id }
        return Result.success(Unit)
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

    override fun togglePlayStop() {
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
        sleepTimer.value = minutes?.takeIf { it > 0 }?.let {
            PlaybackSleepTimer(it, System.nanoTime() / 1_000_000L + it * 60_000L)
        }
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
        recordingProgress.value = liveRoomState.value.recordingState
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

    override suspend fun exportBackup(uri: Uri): Result<Unit> = Result.success(Unit)

    override suspend fun previewBackup(uri: Uri): Result<BackupPreview> =
        Result.failure(UnsupportedOperationException("预览环境无法读取本机文件"))

    override suspend fun restoreBackup(preview: BackupPreview, merge: Boolean): Result<Int> = Result.success(0)

    override fun checkForUpdate(githubToken: String) {
        updateState.value = UiUpdateState.UpToDate()
    }

    override fun downloadUpdate(info: ReleaseUpdateInfo, githubToken: String) {}

    override fun installUpdate(apkFilePath: String) {}
}
