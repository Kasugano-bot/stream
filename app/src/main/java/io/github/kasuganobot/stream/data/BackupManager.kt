package io.github.kasuganobot.stream.data

import android.content.Context
import android.net.Uri
import io.github.kasuganobot.stream.core.model.AppPreferences
import io.github.kasuganobot.stream.core.model.LiveCategory
import io.github.kasuganobot.stream.core.model.LiveRoom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

@Serializable
data class PureStreamBackupPayload(
    val schemaVersion: Int = BackupManager.CURRENT_SCHEMA_VERSION,
    val appName: String = "PureStream",
    val exportedAtEpochMs: Long = System.currentTimeMillis(),
    val preferences: AppPreferences = AppPreferences(),
    val followedRooms: List<LiveRoom> = emptyList(),
    val favoriteCategories: List<LiveCategory> = emptyList(),
    val watchHistory: List<LiveRoom> = emptyList(),
    val searchHistory: List<String> = emptyList()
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
            preferences = prefsRepo.preferencesFlow.value,
            followedRooms = libraryRepo.followedRooms.value,
            favoriteCategories = libraryRepo.favoriteCategories.value,
            watchHistory = libraryRepo.watchHistory.value,
            searchHistory = libraryRepo.searchHistory.value
        )
        return backupJson.encodeToString(PureStreamBackupPayload.serializer(), payload)
    }

    /**
     * Restores preferences, followed rooms, favorite categories, and watch history from JSON.
     *
     * @return `Result.success(restoredItemCount)` where `restoredItemCount` is the total count of
     * restored followed rooms, favorite categories, and watch history items, or `Result.failure`
     * if the JSON document is malformed or not a valid PureStream backup payload.
     */
    suspend fun importBackupJson(jsonString: String): Result<Int> {
        return importBackupJson(jsonString, merge = false)
    }

    suspend fun importBackupJson(jsonString: String, merge: Boolean): Result<Int> = runCatching {
        val trimmed = jsonString.trim().removePrefix("\uFEFF")
        require(trimmed.isNotEmpty()) { "备份文件内容为空" }

        val rootElement = backupJson.parseToJsonElement(trimmed)
        val rootObject = rootElement as? JsonObject
            ?: throw IllegalArgumentException("无效的备份 JSON 结构（根节点必须为对象）")

        val hasRecognizedKeys = RECOGNIZED_KEYS.any { it in rootObject }
        require(hasRecognizedKeys) { "未识别的 PureStream 备份文件格式" }

        val payload = backupJson.decodeFromJsonElement(
            PureStreamBackupPayload.serializer(),
            rootObject
        )
        require(payload.schemaVersion > 0) {
            "不支持的备份文件版本号: ${payload.schemaVersion}"
        }

        if ("preferences" in rootObject || !merge) {
            prefsRepo.replacePreferences(payload.preferences)
        }

        val searchesToRestore = if ("searchHistory" in rootObject) payload.searchHistory else null
        libraryRepo.restoreLibrarySnapshot(
            followed = payload.followedRooms,
            categories = payload.favoriteCategories,
            history = payload.watchHistory,
            searches = searchesToRestore,
            merge = merge
        )
    }

    fun suggestedBackupFileName(nowEpochMs: Long = System.currentTimeMillis()): String {
        val formatter = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
        return "PureStream-backup-${formatter.format(Date(nowEpochMs))}.json"
    }

    suspend fun exportToUri(context: Context, uri: Uri): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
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

    suspend fun importFromUri(context: Context, uri: Uri): Result<Int> {
        val rawResult = withContext(Dispatchers.IO) {
            runCatching {
                val input = context.contentResolver.openInputStream(uri)
                    ?: error("无法读取所选备份文件")
                input.bufferedReader(Charsets.UTF_8).use { it.readText() }
            }
        }
        return rawResult.fold(
            onSuccess = { text -> importBackupJson(text) },
            onFailure = { err -> Result.failure(err) }
        )
    }

    companion object {
        const val CURRENT_SCHEMA_VERSION = 1

        private val RECOGNIZED_KEYS = setOf(
            "schemaVersion",
            "preferences",
            "followedRooms",
            "favoriteCategories",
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
