package io.github.kasuganobot.stream.data

import android.content.Context
import android.net.Uri
import io.github.kasuganobot.stream.core.model.AppPreferences
import io.github.kasuganobot.stream.core.model.BackupPreview
import io.github.kasuganobot.stream.core.model.FollowGroup
import io.github.kasuganobot.stream.core.model.FollowGroups
import io.github.kasuganobot.stream.core.model.LiveCategory
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.network.runCatchingCancellable
import java.io.Reader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

@Serializable
data class PureStreamBackupPayload(
    val schemaVersion: Int = BackupManager.CURRENT_SCHEMA_VERSION,
    val appName: String = "PureStream",
    val exportedAtEpochMs: Long = System.currentTimeMillis(),
    val preferences: AppPreferences = AppPreferences(),
    val followedRooms: List<LiveRoom> = emptyList(),
    val favoriteCategories: List<LiveCategory> = emptyList(),
    val watchHistory: List<LiveRoom> = emptyList(),
    val searchHistory: List<String> = emptyList(),
    val followGroups: List<FollowGroup> = emptyList()
)

class BackupManager(
    private val prefsRepo: AppPreferencesRepository,
    private val libraryRepo: UserLibraryRepository
) {

    /**
     * Exports preferences, followed rooms, favorite categories, watch history, and search history
     * into a clean UTF-8 JSON document suitable for Android SAF `CreateDocument` without permissions.
     */
    fun exportBackupJson(): String {
        val payload = PureStreamBackupPayload(
            schemaVersion = CURRENT_SCHEMA_VERSION,
            appName = "PureStream",
            exportedAtEpochMs = System.currentTimeMillis(),
            preferences = prefsRepo.preferencesFlow.value.copy(githubToken = ""),
            followedRooms = libraryRepo.followedRooms.value.forBackup(),
            followGroups = libraryRepo.followGroups.value,
            favoriteCategories = libraryRepo.favoriteCategories.value,
            watchHistory = libraryRepo.watchHistory.value.forBackup(),
            searchHistory = libraryRepo.searchHistory.value
        )
        return backupJson.encodeToString(PureStreamBackupPayload.serializer(), payload)
    }

    suspend fun importBackupJson(jsonString: String, merge: Boolean = false): Result<Int> =
        runCatchingCancellable {
            val preview = prepareBackupJson(jsonString)
            restore(preview, merge).getOrThrow()
        }

    /** Validate before displaying the confirmation, and never reopen a potentially changed URI. */
    internal fun prepareBackupJson(jsonString: String): BackupPreview {
        require(jsonString.length <= MAX_BACKUP_CHARS) { "备份文件太大" }
        val trimmed = jsonString.trim().removePrefix("\uFEFF")
        require(trimmed.isNotEmpty()) { "备份文件内容为空" }
        val root = backupJson.parseToJsonElement(trimmed) as? JsonObject
            ?: throw IllegalArgumentException("备份文件应是 JSON 对象")
        require(RECOGNIZED_KEYS.any { it in root }) { "未识别的 PureStream 备份文件格式" }
        if ("appName" in root) {
            require((root["appName"] as? JsonPrimitive)?.content == "PureStream") { "请选择流光直播备份" }
        }
        if ("schemaVersion" in root) {
            val version = (root["schemaVersion"] as? JsonPrimitive)?.intOrNull
            require(version != null && version in 1..CURRENT_SCHEMA_VERSION) { "不支持的备份版本" }
        }
        // Coercing explicit nulls into default empty lists could wipe a library on replace.
        RECOGNIZED_KEYS.filter { it in root && it != "preferences" }.forEach { key ->
            require(root[key] is JsonArray) { "备份列表格式无效" }
        }
        val settings = root["preferences"]
        require(settings == null || settings is JsonObject) { "备份设置格式无效" }
        val filterNode = settings?.get("danmakuFilters")
        require(filterNode == null || filterNode is JsonObject) { "屏蔽规则格式无效" }
        val payload = backupJson.decodeFromJsonElement(PureStreamBackupPayload.serializer(), root)
        val followed = payload.followedRooms.takeIf { "followedRooms" in root }?.forBackup()
        val groups = payload.followGroups.takeIf { "followGroups" in root }
        if (groups != null) {
            require(followed != null) { "分组缺少对应的关注列表" }
            FollowGroups.restore(groups, followed)
        }
        val filters = payload.preferences.danmakuFilters.takeIf {
            payload.schemaVersion >= 2 && filterNode != null
        }?.normalized()
        return BackupPreview(
            preferences = payload.preferences.takeIf { settings != null }?.copy(githubToken = ""),
            filters = filters,
            followed = followed,
            groups = groups,
            categories = payload.favoriteCategories.takeIf { "favoriteCategories" in root },
            history = payload.watchHistory.takeIf { "watchHistory" in root }?.forBackup(),
            searches = payload.searchHistory.takeIf { "searchHistory" in root }
        )
    }

    suspend fun restore(preview: BackupPreview, merge: Boolean): Result<Int> = runCatchingCancellable {
        prefsRepo.awaitLoaded()
        libraryRepo.awaitLoaded()
        // Check the combined limits before the first write. A rejected import leaves the library intact.
        val filters = preview.filters?.let { rules ->
            if (merge) prefsRepo.preferencesFlow.value.danmakuFilters.mergedWith(rules) else rules
        }
        val count = libraryRepo.restoreLibrarySnapshot(
            followed = preview.followed,
            categories = preview.categories,
            history = preview.history,
            searches = preview.searches,
            merge = merge,
            groups = preview.groups
        )
        if (preview.preferences != null && (!merge || filters != null)) {
            prefsRepo.updatePreferences { local ->
                val prefs = if (merge) local else preview.preferences
                val restored = prefs.copy(danmakuFilters = filters ?: local.danmakuFilters)
                // Never bind local credentials to a repository supplied in the file.
                if (local.githubToken.isBlank()) restored.copy(githubToken = "")
                else restored.copy(
                    githubOwner = local.githubOwner, githubRepo = local.githubRepo, githubToken = local.githubToken
                )
            }
        }
        count
    }

    // The room extractor can prefill a short-lived WebSocket token and its endpoints.
    // Neither is portable. Resolve fresh chat data on the next room entry, even for v1 files.
    private fun List<LiveRoom>.forBackup(): List<LiveRoom> = map { room ->
        if (room.extraData.isEmpty()) room
        else room.copy(extraData = room.extraData.filterKeys {
            !it.equals("wsToken", ignoreCase = true) && !it.equals("wsUrls", ignoreCase = true)
        })
    }

    fun suggestedBackupFileName(nowEpochMs: Long = System.currentTimeMillis()): String {
        val formatter = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
        return "PureStream-backup-${formatter.format(Date(nowEpochMs))}.json"
    }

    suspend fun exportToUri(context: Context, uri: Uri): Result<Unit> = withContext(Dispatchers.IO) {
        runCatchingCancellable {
            val jsonBytes = exportBackupJson().toByteArray(Charsets.UTF_8)
            val output = context.contentResolver.openOutputStream(uri, "wt")
                ?: context.contentResolver.openOutputStream(uri)
                ?: error("无法写入所选备份文件路径")
            output.use { stream ->
                stream.write(jsonBytes)
                stream.flush()
            }
        }
    }

    suspend fun previewFromUri(context: Context, uri: Uri): Result<BackupPreview> = withContext(Dispatchers.IO) {
        runCatchingCancellable {
            val input = context.contentResolver.openInputStream(uri) ?: error("无法读取所选备份文件")
            val text = input.bufferedReader(Charsets.UTF_8).use { readBounded(it) }
            prepareBackupJson(text)
        }
    }

    suspend fun importFromUri(context: Context, uri: Uri): Result<Int> =
        previewFromUri(context, uri).fold(
            onSuccess = { restore(it, merge = false) },
            onFailure = { Result.failure(it) }
        )

    companion object {
        const val CURRENT_SCHEMA_VERSION = 2
        private const val MAX_BACKUP_CHARS = 8 * 1024 * 1024

        internal fun readBounded(input: Reader): String = buildString {
            val buffer = CharArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                require(length + read <= MAX_BACKUP_CHARS) { "备份文件太大" }
                append(buffer, 0, read)
            }
        }

        private val RECOGNIZED_KEYS = setOf(
            "searchHistory",
            "preferences",
            "followedRooms",
            "favoriteCategories",
            "followGroups",
            "watchHistory"
        )

        internal val backupJson = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            prettyPrint = true
            coerceInputValues = true
        }
    }
}
