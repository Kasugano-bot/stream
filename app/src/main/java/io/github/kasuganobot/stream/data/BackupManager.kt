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
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    private val restoreMutex = Mutex()

    init {
        prefsRepo.pendingRestoreReconciler = { reconcilePendingRestore() }
    }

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

    /**
     * Reconciles any leftover two-phase backup restore transaction left on disk after a crash
     * or failed immediate rollback. Safe to call repeatedly at startup or before a restore.
     */
    suspend fun reconcilePendingRestore() {
        restoreMutex.withLock {
            prefsRepo.awaitLoaded()
            libraryRepo.awaitLoaded()
            reconcilePendingRestoreLocked()
        }
    }

    private suspend fun reconcilePendingRestoreLocked() {
        prefsRepo.withRestoreLock { prefsTx ->
            val prefsSnapshot = prefsTx.readCurrentSnapshot()
            val pending = prefsTx.decodePendingRestore(prefsSnapshot) ?: return@withRestoreLock
            val libSnapshot = libraryRepo.withRestoreLock { libTx ->
                libTx.readPersistedRestoreSnapshotResult().getOrThrow().also { snapshot ->
                    libTx.applySnapshot(snapshot)
                }
            }
            val lastLibraryTxId = libSnapshot[UserLibraryRepository.KEY_LAST_RESTORE_TX]
            if (lastLibraryTxId == pending.txId) {
                val committedPrefs = prefsTx.decodeRawPreferences(prefsSnapshot)
                prefsTx.publishCommittedRestore(pending.txId, committedPrefs)
                prefsTx.clearPendingJournal(pending.txId)
            } else {
                prefsTx.rollbackPreparedRestore(pending.txId, pending.previousPreferences)
            }
        }
    }

    suspend fun restore(preview: BackupPreview, merge: Boolean): Result<Int> = runCatchingCancellable {
        restoreMutex.withLock {
            prefsRepo.awaitLoaded()
            libraryRepo.awaitLoaded()
            reconcilePendingRestoreLocked()

            val shouldUpdatePrefs = preview.preferences != null && (!merge || preview.filters != null)
            val shouldUpdateLibrary = preview.followed != null ||
                preview.groups != null ||
                preview.categories != null ||
                preview.history != null ||
                preview.searches != null

            when {
                !shouldUpdatePrefs && !shouldUpdateLibrary -> 0

                shouldUpdatePrefs && !shouldUpdateLibrary -> {
                    prefsRepo.withRestoreLock { prefsTx ->
                        val prefsSnapshot = prefsTx.readCurrentSnapshot()
                        val previousPrefs = prefsTx.decodeRawPreferences(prefsSnapshot)
                        val nextPrefs = computeRestoredPreferences(previousPrefs, preview, merge)
                        prefsTx.applySingleStoreRestore(nextPrefs)
                    }
                    0
                }

                !shouldUpdatePrefs && shouldUpdateLibrary -> {
                    libraryRepo.withRestoreLock { libTx ->
                        val libSnapshot = libTx.readCurrentSnapshot()
                        val preparedLib = libTx.prepareRestore(
                            currentPrefs = libSnapshot,
                            followed = preview.followed,
                            categories = preview.categories,
                            history = preview.history,
                            searches = preview.searches,
                            merge = merge,
                            groups = preview.groups
                        )
                        libTx.commitRestore(preparedLib, txId = null)
                    }
                }

                else -> {
                    // Fixed lock order (prefsRepo -> libraryRepo) prevents interleaving & deadlocks.
                    prefsRepo.withRestoreLock { prefsTx ->
                        libraryRepo.withRestoreLock { libTx ->
                            // 1. Pre-validate both stores from fresh on-disk snapshots BEFORE writing either.
                            val prefsSnapshot = prefsTx.readCurrentSnapshot()
                            val previousPrefs = prefsTx.decodeRawPreferences(prefsSnapshot)
                            val nextPrefs = computeRestoredPreferences(previousPrefs, preview, merge)

                            val libSnapshot = libTx.readCurrentSnapshot()
                            val preparedLib = libTx.prepareRestore(
                                currentPrefs = libSnapshot,
                                followed = preview.followed,
                                categories = preview.categories,
                                history = preview.history,
                                searches = preview.searches,
                                merge = merge,
                                groups = preview.groups
                            )

                            val txId = UUID.randomUUID().toString()

                            // 2. Phase 1 (Prepare on prefsRepo): write nextPrefs + persistent rollback journal
                            // without publishing nextPrefs to preferencesFlow yet.
                            prefsTx.prepareTwoPhaseRestore(
                                txId = txId,
                                previousPreferences = previousPrefs,
                                nextPreferences = nextPrefs
                            )

                            // 3. Phase 2 (Commit on libraryRepo): atomically commit library + txId marker.
                            val count = try {
                                libTx.commitRestore(preparedLib, txId = txId)
                            } catch (t: Throwable) {
                                withContext(NonCancellable) {
                                    // Authoritatively probe whether libraryRepo actually persisted txId
                                    // before deciding to commit-forward, roll back, or leave journal intact.
                                    val probeResult = libTx.readPersistedRestoreSnapshotResult()
                                    if (probeResult.isSuccess) {
                                        val persistedSnapshot = probeResult.getOrThrow()
                                        val persistedTxId =
                                            persistedSnapshot[UserLibraryRepository.KEY_LAST_RESTORE_TX]
                                        if (persistedTxId == txId) {
                                            // Phase 2 ALREADY COMMITTED on disk! Never roll back prefsRepo.
                                            libTx.applySnapshot(persistedSnapshot)
                                            prefsTx.publishCommittedRestore(txId, nextPrefs)
                                            if (t is CancellationException) {
                                                runCatching {
                                                    prefsTx.clearPendingJournal(txId)
                                                }.exceptionOrNull()?.let { cleanupErr ->
                                                    t.addSuppressed(cleanupErr)
                                                }
                                                throw t
                                            }
                                            preparedLib.restoredCount
                                        } else {
                                            // Phase 2 definitely did NOT commit -> safe to roll back prefsRepo.
                                            runCatching {
                                                prefsTx.rollbackPreparedRestore(txId, previousPrefs)
                                            }.exceptionOrNull()?.let { rollbackErr ->
                                                t.addSuppressed(rollbackErr)
                                            }
                                            throw t
                                        }
                                    } else {
                                        // Outcome UNKNOWN because libraryRepo could not be read:
                                        // preserve KEY_PENDING_BACKUP_RESTORE on disk for deterministic reconciliation.
                                        probeResult.exceptionOrNull()?.let { probeErr ->
                                            if (probeErr !== t) {
                                                t.addSuppressed(probeErr)
                                            }
                                        }
                                        throw t
                                    }
                                }
                            }

                            // Both stores are durably committed; publish nextPrefs in memory immediately.
                            prefsTx.publishCommittedRestore(txId, nextPrefs)

                            // 4. Phase 3 (Best-effort journal cleanup): failure here never reverts a committed restore.
                            withContext(NonCancellable) {
                                runCatching {
                                    prefsTx.clearPendingJournal(txId)
                                }
                            }
                            count
                        }
                    }
                }
            }
        }
    }

    private fun computeRestoredPreferences(
        local: AppPreferences,
        preview: BackupPreview,
        merge: Boolean
    ): AppPreferences {
        val filters = preview.filters?.let { rules ->
            if (merge) local.danmakuFilters.mergedWith(rules) else rules
        }
        val base = if (merge) local else requireNotNull(preview.preferences)
        val restored = base.copy(danmakuFilters = filters ?: local.danmakuFilters)
        // Never bind local credentials to a repository supplied in the file.
        return if (local.githubToken.isBlank()) {
            restored.copy(githubToken = "")
        } else {
            restored.copy(
                githubOwner = local.githubOwner,
                githubRepo = local.githubRepo,
                githubToken = local.githubToken
            )
        }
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
