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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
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
     *
     * Deterministically reconciles any pending two-phase restore journal first and reads both stores
     * under the fixed lock order (`restoreMutex -> prefsRepo.writeMutex -> libraryRepo.writeMutex`)
     * behind actor-fenced snapshots (with every repo write guarded by `NonCancellable` under its
     * `writeMutex`), guaranteeing a real linearizable point-in-time snapshot across both stores.
     */
    suspend fun exportBackupJson(): String = restoreMutex.withLock {
        prefsRepo.awaitLoaded()
        libraryRepo.awaitLoaded()
        reconcilePendingRestoreLocked()
        prefsRepo.withLockedSnapshot { prefs ->
            libraryRepo.withLockedLibrarySnapshot { lib ->
                val payload = PureStreamBackupPayload(
                    schemaVersion = CURRENT_SCHEMA_VERSION,
                    appName = "PureStream",
                    exportedAtEpochMs = System.currentTimeMillis(),
                    preferences = prefs.copy(githubToken = ""),
                    followedRooms = lib.followedRooms.forBackup(),
                    followGroups = lib.followGroups,
                    favoriteCategories = lib.favoriteCategories,
                    watchHistory = lib.watchHistory.forBackup(),
                    searchHistory = lib.searchHistory
                )
                encodeBackup(payload)
            }
        }
    }

    internal suspend fun hasPendingRestore(): Boolean = prefsRepo.withRestoreLock { tx ->
        tx.decodePendingRestore(tx.readCurrentSnapshot()) != null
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
                // Never delete KEY_PENDING_BACKUP_RESTORE unless libraryRepo read succeeds cleanly.
                libTx.readPersistedRestoreSnapshotResult().getOrThrow().also { snapshot ->
                    libTx.applySnapshot(snapshot)
                }
            }
            val lastLibraryTxId = libSnapshot[UserLibraryRepository.KEY_LAST_RESTORE_TX]
            withContext(NonCancellable) {
                if (lastLibraryTxId == pending.txId) {
                    val committedPrefs = prefsTx.decodeRawPreferences(prefsSnapshot)
                    prefsTx.publishCommittedRestore(pending.txId, committedPrefs)
                    prefsTx.clearPendingJournal(pending.txId)
                } else {
                    prefsTx.rollbackPreparedRestore(pending.txId, pending.previousPreferences)
                }
            }
            currentCoroutineContext().ensureActive()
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
                            currentCoroutineContext().ensureActive()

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

                            // Abort cleanly BEFORE touching prefsRepo if caller was already cancelled.
                            currentCoroutineContext().ensureActive()

                            // 2. Phase 1 (Prepare on prefsRepo): write nextPrefs + persistent rollback journal
                            // inside NonCancellable so caller cancellation never detaches an in-flight
                            // DataStore actor write without publishing nextPrefs to preferencesFlow yet.
                            withContext(NonCancellable) {
                                prefsTx.prepareTwoPhaseRestore(
                                    txId = txId,
                                    previousPreferences = previousPrefs,
                                    nextPreferences = nextPrefs
                                )
                            }

                            // Abort cleanly BEFORE Phase 2 ever submits an update to libraryRepo if the
                            // caller was cancelled prior to or during Phase 1!
                            if (!currentCoroutineContext().isActive) {
                                withContext(NonCancellable) {
                                    runCatching {
                                        prefsTx.rollbackPreparedRestore(txId, previousPrefs)
                                    }
                                }
                                currentCoroutineContext().ensureActive()
                            }

                            // 3. Phase 2 (Commit on libraryRepo): run inside NonCancellable so caller
                            // coroutine cancellation NEVER detaches from DataStore's internal actor while
                            // the library write is in flight.
                            var phase2Error: Throwable? = null
                            var count = 0
                            withContext(NonCancellable) {
                                try {
                                    count = libTx.commitRestore(preparedLib, txId = txId)
                                } catch (t: Throwable) {
                                    phase2Error = t
                                }
                            }

                            val err = phase2Error
                            if (err != null) {
                                count = withContext(NonCancellable) {
                                    // Authoritatively probe libraryRepo behind a DataStore actor barrier
                                    // before deciding to commit-forward, roll back, or keep the journal.
                                    val probeResult = libTx.readPersistedRestoreSnapshotResult(
                                        serializeWithActor = true
                                    )
                                    if (probeResult.isSuccess) {
                                        val persistedSnapshot = probeResult.getOrThrow()
                                        val persistedTxId =
                                            persistedSnapshot[UserLibraryRepository.KEY_LAST_RESTORE_TX]
                                        if (persistedTxId == txId) {
                                            // Phase 2 ALREADY COMMITTED on disk! Never roll back prefsRepo.
                                            libTx.applySnapshot(persistedSnapshot)
                                            prefsTx.publishCommittedRestore(txId, nextPrefs)
                                            if (err is CancellationException) {
                                                runCatching {
                                                    prefsTx.clearPendingJournal(txId)
                                                }.exceptionOrNull()?.let { cleanupErr ->
                                                    err.addSuppressed(cleanupErr)
                                                }
                                                throw err
                                            }
                                            preparedLib.restoredCount
                                        } else if (err !is CancellationException) {
                                            // Phase 2 ran inside NonCancellable and deterministically failed
                                            // without committing txId -> safe to roll back prefsRepo cleanly.
                                            runCatching {
                                                prefsTx.rollbackPreparedRestore(txId, previousPrefs)
                                            }.exceptionOrNull()?.let { rollbackErr ->
                                                err.addSuppressed(rollbackErr)
                                            }
                                            throw err
                                        } else {
                                            // CancellationException (e.g. store scope cancelled) with
                                            // unconfirmed commit outcome -> preserve journal on disk!
                                            throw err
                                        }
                                    } else {
                                        // Outcome UNKNOWN because libraryRepo could not be read:
                                        // preserve KEY_PENDING_BACKUP_RESTORE on disk for deterministic reconciliation.
                                        probeResult.exceptionOrNull()?.let { probeErr ->
                                            if (probeErr !== err) {
                                                err.addSuppressed(probeErr)
                                            }
                                        }
                                        throw err
                                    }
                                }
                            }

                            // 4. Both stores are durably committed; publish nextPrefs in memory and run
                            // best-effort journal cleanup inside NonCancellable before checking caller cancellation.
                            withContext(NonCancellable) {
                                prefsTx.publishCommittedRestore(txId, nextPrefs)
                                runCatching {
                                    prefsTx.clearPendingJournal(txId)
                                }
                            }

                            // Propagate caller cancellation ONLY AFTER both stores are 100% consistent!
                            currentCoroutineContext().ensureActive()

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
            val output = try {
                context.contentResolver.openOutputStream(uri, "wt")
            } catch (_: java.io.FileNotFoundException) {
                null // Some document providers accept only the default write mode.
            }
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

        // Never report success for a file the restore reader will reject. Large libraries
        // may fit without indentation, retaining every field and the same JSON schema.
        internal fun encodeBackup(
            payload: PureStreamBackupPayload,
            limit: Int = MAX_BACKUP_CHARS
        ): String {
            val serializer = PureStreamBackupPayload.serializer()
            val pretty = backupJson.encodeToString(serializer, payload)
            if (pretty.length <= limit) return pretty
            val compact = Json(backupJson) { prettyPrint = false }.encodeToString(serializer, payload)
            require(compact.length <= limit) { "备份内容超过可恢复的大小限制，请精简历史记录后重试" }
            return compact
        }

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
