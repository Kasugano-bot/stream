package io.github.kasuganobot.stream.data

import android.annotation.SuppressLint
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.core.net.toUri
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import io.github.kasuganobot.stream.core.model.FollowGroup
import io.github.kasuganobot.stream.core.model.FollowGroupEdit
import io.github.kasuganobot.stream.core.model.FollowGroups
import io.github.kasuganobot.stream.core.model.followKey
import io.github.kasuganobot.stream.core.model.identityKeys
import io.github.kasuganobot.stream.core.model.isMeaningfulRoomAlias
import io.github.kasuganobot.stream.core.model.LiveCategory
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.matchesRoomId
import io.github.kasuganobot.stream.core.model.matchesSameRoom
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.RecordedVideoItem
import io.github.kasuganobot.stream.core.network.runCatchingCancellable
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.net.URI
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

private val Context.userLibraryDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "pure_stream_user_library"
)

class UserLibraryRepository(
    private val dataStore: DataStore<Preferences>,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    preloadInitial: Boolean = false
) {

    constructor(context: Context) : this(
        dataStore = (context.applicationContext ?: context).userLibraryDataStore,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        preloadInitial = true
    )

    private val writeMutex = Mutex()

    private val _followedRooms = MutableStateFlow<List<LiveRoom>>(emptyList())
    val followedRooms: StateFlow<List<LiveRoom>> = _followedRooms.asStateFlow()

    private val _followGroups = MutableStateFlow<List<FollowGroup>>(emptyList())
    val followGroups: StateFlow<List<FollowGroup>> = _followGroups.asStateFlow()

    private val _favoriteCategories = MutableStateFlow<List<LiveCategory>>(emptyList())
    val favoriteCategories: StateFlow<List<LiveCategory>> = _favoriteCategories.asStateFlow()

    private val _watchHistory = MutableStateFlow<List<LiveRoom>>(emptyList())
    val watchHistory: StateFlow<List<LiveRoom>> = _watchHistory.asStateFlow()

    private val _searchHistory = MutableStateFlow<List<String>>(emptyList())
    val searchHistory: StateFlow<List<String>> = _searchHistory.asStateFlow()

    private val _recordings = MutableStateFlow<List<RecordedVideoItem>>(emptyList())
    val recordings: StateFlow<List<RecordedVideoItem>> = _recordings.asStateFlow()

    private val initialLoadComplete = CompletableDeferred<Unit>()

    init {
        if (preloadInitial) {
            runCatching {
                runBlocking(Dispatchers.IO) {
                    withTimeoutOrNull(PRELOAD_TIMEOUT_MS) {
                        dataStore.data
                            .catch { e ->
                                if (e is IOException) emit(emptyPreferences()) else throw e
                            }
                            .first()
                    }
                }
            }.getOrNull()?.let { snapshot ->
                applyPreferencesSnapshot(snapshot)
                initialLoadComplete.complete(Unit)
            }
        }

        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            dataStore.data
                .catch { e ->
                    if (e is IOException) emit(emptyPreferences()) else throw e
                }
                .collect { prefs ->
                    if (!initialLoadComplete.isCompleted) {
                        writeMutex.withLock {
                            if (!initialLoadComplete.isCompleted) {
                                applyPreferencesSnapshot(prefs)
                                initialLoadComplete.complete(Unit)
                            }
                        }
                    } else if (!writeMutex.isLocked) {
                        writeMutex.withLock {
                            val latest = withTimeoutOrNull(50L) {
                                dataStore.data
                                    .catch { e ->
                                        if (e is IOException) emit(emptyPreferences()) else throw e
                                    }
                                    .first()
                            } ?: prefs
                            applyPreferencesSnapshot(latest)
                        }
                    }
                }
        }
    }

    suspend fun awaitLoaded() {
        initialLoadComplete.await()
    }

    fun findFollowed(room: LiveRoom): LiveRoom? {
        return _followedRooms.value.firstOrNull { it.matchesSameRoom(room) }
    }

    fun isFollowed(room: LiveRoom): Boolean {
        return findFollowed(room) != null
    }

    fun isFollowed(platform: Platform, roomId: String): Boolean {
        return _followedRooms.value.any { it.matchesRoomId(platform, roomId) }
    }

    fun isPinned(room: LiveRoom): Boolean {
        return findFollowed(room)?.isPinned == true
    }

    fun isPinned(platform: Platform, roomId: String): Boolean {
        return _followedRooms.value.firstOrNull { it.matchesRoomId(platform, roomId) }?.isPinned == true
    }

    suspend fun editFollowGroups(edit: FollowGroupEdit) {
        writeMutex.withLock {
            val snapshot = dataStore.edit { prefs ->
                val groups = decodeList(prefs, KEY_FOLLOW_GROUPS, groupListSerializer)
                val rooms = decodeList(prefs, KEY_FOLLOWED_ROOMS, roomListSerializer)
                prefs[KEY_FOLLOW_GROUPS] = encodeList(FollowGroups.applyEdit(groups, rooms, edit), groupListSerializer)
            }
            _followGroups.value = decodeList(snapshot, KEY_FOLLOW_GROUPS, groupListSerializer)
        }
    }

    suspend fun setFollow(room: LiveRoom, follow: Boolean): Boolean {
        return writeMutex.withLock {
            var nowFollowed = follow
            val snapshot = dataStore.edit { prefs ->
                nowFollowed = mutateFollowInPrefs(prefs, room, targetFollow = follow)
            }
            _followedRooms.value = sortFollowedRooms(decodeList(snapshot, KEY_FOLLOWED_ROOMS, roomListSerializer))
            if (!nowFollowed) {
                _followGroups.value = decodeList(snapshot, KEY_FOLLOW_GROUPS, groupListSerializer)
            }
            nowFollowed
        }
    }

    suspend fun toggleFollow(room: LiveRoom): Boolean {
        return writeMutex.withLock {
            var nowFollowed = false
            val snapshot = dataStore.edit { prefs ->
                nowFollowed = mutateFollowInPrefs(prefs, room, targetFollow = null)
            }
            _followedRooms.value = sortFollowedRooms(decodeList(snapshot, KEY_FOLLOWED_ROOMS, roomListSerializer))
            if (!nowFollowed) {
                _followGroups.value = decodeList(snapshot, KEY_FOLLOW_GROUPS, groupListSerializer)
            }
            nowFollowed
        }
    }

    private fun mutateFollowInPrefs(
        prefs: MutablePreferences,
        room: LiveRoom,
        targetFollow: Boolean?
    ): Boolean {
        val current = decodeList(prefs, KEY_FOLLOWED_ROOMS, roomListSerializer)
        val matchingIndices = current.indices.filter { current[it].matchesSameRoom(room) }
        val shouldFollow = targetFollow ?: matchingIndices.isEmpty()

        if (!shouldFollow) {
            if (matchingIndices.isNotEmpty()) {
                val removedKeys = matchingIndices.mapTo(hashSetOf()) { current[it].followKey }
                val groups = decodeList(prefs, KEY_FOLLOW_GROUPS, groupListSerializer)
                if (groups.any { g -> removedKeys.any { it in g.roomKeys } }) {
                    val cleaned = groups.map { it.copy(roomKeys = it.roomKeys - removedKeys) }
                    prefs[KEY_FOLLOW_GROUPS] = encodeList(cleaned, groupListSerializer)
                }
                val next = current.filterNot { it.matchesSameRoom(room) }
                prefs[KEY_FOLLOWED_ROOMS] = encodeList(next, roomListSerializer)
            }
            return false
        }

        if (matchingIndices.isNotEmpty()) {
            val existingIndex = matchingIndices.first()
            val saved = current[existingIndex]
            val merged = mergeRoomAliases(saved, room).copy(
                roomId = saved.roomId,
                isFollowed = true,
                isPinned = saved.isPinned
            )
            if (merged != saved) {
                val mutated = current.toMutableList().apply {
                    this[existingIndex] = merged
                }
                prefs[KEY_FOLLOWED_ROOMS] = encodeList(sortFollowedRooms(mutated), roomListSerializer)
            }
            return true
        }

        val next = sortFollowedRooms(current + room.copy(isFollowed = true))
        prefs[KEY_FOLLOWED_ROOMS] = encodeList(next, roomListSerializer)
        return true
    }

    suspend fun togglePin(platform: Platform, roomId: String): Boolean {
        return writeMutex.withLock {
            var nowPinned = false
            val snapshot = dataStore.edit { prefs ->
                nowPinned = false
                val current = decodeList(prefs, KEY_FOLLOWED_ROOMS, roomListSerializer)
                val targetIndex = current.indexOfFirst { it.matchesRoomId(platform, roomId) }
                if (targetIndex >= 0) {
                    val toggled = current[targetIndex].let {
                        nowPinned = !it.isPinned
                        it.copy(isPinned = nowPinned, isFollowed = true)
                    }
                    val mutated = current.toMutableList().apply {
                        this[targetIndex] = toggled
                    }
                    val sorted = sortFollowedRooms(mutated)
                    prefs[KEY_FOLLOWED_ROOMS] = encodeList(sorted, roomListSerializer)
                }
            }
            _followedRooms.value = sortFollowedRooms(decodeList(snapshot, KEY_FOLLOWED_ROOMS, roomListSerializer))
            nowPinned
        }
    }

    /**
     * Updates followed rooms with fresh status metadata while strictly preserving `isPinned`
     * and sorting: pinned first -> LIVE -> REPLAY -> OFFLINE.
     */
    suspend fun updateRefreshedRooms(freshList: List<LiveRoom>) {
        writeMutex.withLock {
            val snapshot = dataStore.edit { prefs ->
                val current = decodeList(prefs, KEY_FOLLOWED_ROOMS, roomListSerializer)
                // A request in flight must not resurrect the last room after an unfollow.
                val merged = current.map { saved ->
                    val fresh = freshList.firstOrNull { candidate -> saved.matchesSameRoom(candidate) }
                    if (fresh != null) {
                        mergeRoomAliases(fresh, saved).copy(
                            roomId = saved.roomId,
                            isFollowed = true,
                            isPinned = saved.isPinned
                        )
                    } else {
                        saved.copy(roomId = saved.roomId, isFollowed = true, isPinned = saved.isPinned)
                    }
                }
                val sorted = sortFollowedRooms(merged)
                prefs[KEY_FOLLOWED_ROOMS] = encodeList(sorted, roomListSerializer)
            }
            _followedRooms.value = sortFollowedRooms(decodeList(snapshot, KEY_FOLLOWED_ROOMS, roomListSerializer))
        }
    }

    fun isFavoriteCategory(category: LiveCategory): Boolean {
        return _favoriteCategories.value.any { it.uniqueKey == category.uniqueKey }
    }

    suspend fun toggleFavoriteCategory(category: LiveCategory): Boolean {
        return writeMutex.withLock {
            var nowFavorite = false
            val snapshot = dataStore.edit { prefs ->
                val current = decodeList(prefs, KEY_FAVORITE_CATEGORIES, categoryListSerializer)
                val exists = current.any { it.uniqueKey == category.uniqueKey }
                val next = if (exists) {
                    nowFavorite = false
                    current.filterNot { it.uniqueKey == category.uniqueKey }
                } else {
                    nowFavorite = true
                    current + category
                }
                prefs[KEY_FAVORITE_CATEGORIES] = encodeList(next, categoryListSerializer)
            }
            _favoriteCategories.value = decodeList(snapshot, KEY_FAVORITE_CATEGORIES, categoryListSerializer)
            nowFavorite
        }
    }

    suspend fun recordWatch(room: LiveRoom) {
        writeMutex.withLock {
            val snapshot = dataStore.edit { prefs ->
                val current = decodeList(prefs, KEY_WATCH_HISTORY, roomListSerializer)
                val filtered = current.filterNot { it.matchesSameRoom(room) }
                val isCurrentlyFollowed = decodeList(prefs, KEY_FOLLOWED_ROOMS, roomListSerializer)
                    .firstOrNull { it.matchesSameRoom(room) }
                val entry = room.copy(
                    isFollowed = isCurrentlyFollowed != null,
                    isPinned = isCurrentlyFollowed?.isPinned ?: room.isPinned
                )
                val next = (listOf(entry) + filtered).take(MAX_WATCH_HISTORY)
                prefs[KEY_WATCH_HISTORY] = encodeList(next, roomListSerializer)
            }
            _watchHistory.value = decodeList(snapshot, KEY_WATCH_HISTORY, roomListSerializer)
                .take(MAX_WATCH_HISTORY)
        }
    }

    suspend fun clearHistory() {
        writeMutex.withLock {
            val snapshot = dataStore.edit { prefs ->
                prefs.remove(KEY_WATCH_HISTORY)
            }
            _watchHistory.value = decodeList(snapshot, KEY_WATCH_HISTORY, roomListSerializer)
                .take(MAX_WATCH_HISTORY)
        }
    }

    suspend fun addSearchQuery(q: String) {
        val trimmed = q.trim()
        if (trimmed.isEmpty()) return
        writeMutex.withLock {
            val snapshot = dataStore.edit { prefs ->
                val current = decodeList(prefs, KEY_SEARCH_HISTORY, stringListSerializer)
                val next = (listOf(trimmed) + current.filterNot { it == trimmed })
                    .take(MAX_SEARCH_HISTORY)
                prefs[KEY_SEARCH_HISTORY] = encodeList(next, stringListSerializer)
            }
            _searchHistory.value = decodeList(snapshot, KEY_SEARCH_HISTORY, stringListSerializer)
                .take(MAX_SEARCH_HISTORY)
        }
    }

    suspend fun removeSearchQuery(q: String) {
        val trimmed = q.trim()
        writeMutex.withLock {
            val snapshot = dataStore.edit { prefs ->
                val current = decodeList(prefs, KEY_SEARCH_HISTORY, stringListSerializer)
                val next = current.filterNot { it == q || it == trimmed }
                prefs[KEY_SEARCH_HISTORY] = encodeList(next, stringListSerializer)
            }
            _searchHistory.value = decodeList(snapshot, KEY_SEARCH_HISTORY, stringListSerializer)
                .take(MAX_SEARCH_HISTORY)
        }
    }

    suspend fun clearSearchHistory() {
        writeMutex.withLock {
            val snapshot = dataStore.edit { prefs ->
                prefs.remove(KEY_SEARCH_HISTORY)
            }
            _searchHistory.value = decodeList(snapshot, KEY_SEARCH_HISTORY, stringListSerializer)
                .take(MAX_SEARCH_HISTORY)
        }
    }

    suspend fun addRecording(item: RecordedVideoItem) {
        writeMutex.withLock {
            val snapshot = dataStore.edit { prefs ->
                val current = decodeList(prefs, KEY_RECORDINGS, recordingListSerializer)
                val next = listOf(item) + current.filterNot { it.id == item.id }
                prefs[KEY_RECORDINGS] = encodeList(next, recordingListSerializer)
            }
            _recordings.value = decodeList(snapshot, KEY_RECORDINGS, recordingListSerializer)
        }
    }

    internal enum class StoragePresence {
        EXISTS,
        ABSENT,
        UNKNOWN
    }

    internal interface RecordingStorageAccess {
        fun deleteContentUri(uriString: String): Int
        fun probeContentUri(uriString: String): StoragePresence
        fun fileExists(file: File): Boolean = file.exists()
        fun probeFile(file: File): StoragePresence =
            if (fileExists(file)) StoragePresence.EXISTS else StoragePresence.ABSENT
        fun deleteFile(file: File): Boolean = file.delete()
    }

    internal class AndroidRecordingStorageAccess(
        private val context: Context
    ) : RecordingStorageAccess {
        private fun requireResolver(): ContentResolver =
            context.contentResolver ?: throw IOException("无法访问系统存储服务，未能删除录像文件")

        override fun deleteContentUri(uriString: String): Int {
            return requireResolver().delete(uriString.toUri(), null, null)
        }

        override fun probeContentUri(uriString: String): StoragePresence {
            return Companion.probeContentUri(requireResolver(), uriString.toUri())
        }

        override fun probeFile(file: File): StoragePresence {
            return probeFileWith(
                fileExists = { fileExists(file) },
                externalStorageStateProvider = { resolveExternalStorageState(file) },
                isExternalStoragePath = { isExternalStorageFile(context, file) },
                parentDirReadable = {
                    val parent = file.parentFile
                    parent != null && parent.exists() && parent.isDirectory && parent.canRead()
                },
                storageRootAvailable = { isStorageRootAvailable(context, file) }
            )
        }
    }

    suspend fun deleteRecording(context: Context, item: RecordedVideoItem): Result<Unit> {
        return deleteRecording(item, AndroidRecordingStorageAccess(context))
    }

    internal suspend fun deleteRecording(
        item: RecordedVideoItem,
        storage: RecordingStorageAccess
    ): Result<Unit> = runCatchingCancellable {
        withContext(Dispatchers.IO) {
            val rawUri = item.uriString.trim()
            val isContentUri = rawUri.startsWith("content:", ignoreCase = true)
            val isFileUri = rawUri.startsWith("file:", ignoreCase = true)

            if (isContentUri) {
                val deleted = storage.deleteContentUri(rawUri)
                if (deleted <= 0) {
                    when (storage.probeContentUri(rawUri)) {
                        StoragePresence.ABSENT -> Unit
                        StoragePresence.EXISTS ->
                            throw IOException("无法删除录像文件，请检查系统存储权限")
                        StoragePresence.UNKNOWN ->
                            throw IOException("无法确认系统相册中的录像状态，已保留记录，请稍后重试")
                    }
                }
            }

            val fileTargets = LinkedHashMap<String, File>()
            fun addFileTarget(file: File) {
                val key = runCatching { file.canonicalFile.path }.getOrElse { file.absoluteFile.path }
                fileTargets.putIfAbsent(key, file)
            }

            if (isFileUri) {
                resolveFileFromFileUri(rawUri)?.let(::addFileTarget)
            }

            val rawFilePath = item.filePath.trim()
            if (rawFilePath.isNotEmpty()) {
                val candidate = File(rawFilePath)
                // Ignore relative MediaStore display paths (e.g. "Movies/PureStream/foo.flv") when backed by content://
                if (!isContentUri || candidate.isAbsolute) {
                    addFileTarget(candidate)
                }
            }

            for (file in fileTargets.values) {
                when (storage.probeFile(file)) {
                    StoragePresence.ABSENT -> continue
                    StoragePresence.UNKNOWN ->
                        throw IOException("外部存储卷当前不可访问，已保留录像记录，请挂载后重试")
                    StoragePresence.EXISTS -> {
                        val deleted = storage.deleteFile(file)
                        if (!deleted) {
                            when (storage.probeFile(file)) {
                                StoragePresence.ABSENT -> Unit
                                StoragePresence.EXISTS ->
                                    throw IOException("无法删除录像文件：${file.name}")
                                StoragePresence.UNKNOWN ->
                                    throw IOException("外部存储卷当前不可访问，已保留录像记录，请挂载后重试")
                            }
                        } else if (storage.fileExists(file)) {
                            throw IOException("无法删除录像文件：${file.name}")
                        }
                    }
                }
            }
        }

        writeMutex.withLock {
            val snapshot = dataStore.edit { prefs ->
                val current = decodeList(prefs, KEY_RECORDINGS, recordingListSerializer)
                val next = current.filterNot { existing ->
                    existing.id == item.id ||
                        (item.uriString.isNotBlank() && existing.uriString == item.uriString)
                }
                prefs[KEY_RECORDINGS] = encodeList(next, recordingListSerializer)
            }
            _recordings.value = decodeList(snapshot, KEY_RECORDINGS, recordingListSerializer)
        }
    }

    internal data class PreparedLibraryRestore(
        val followed: List<LiveRoom>,
        val groups: List<FollowGroup>,
        val categories: List<LiveCategory>,
        val history: List<LiveRoom>,
        val searches: List<String>?,
        val restoredCount: Int
    )

    internal suspend fun readPersistedRestoreTxIdResult(): Result<String?> =
        runCatchingCancellable { dataStore.data.first()[KEY_LAST_RESTORE_TX] }

    internal suspend fun reloadFromDisk(): Result<Unit> =
        runCatchingCancellable {
            val snapshot = dataStore.data.first()
            applyPreferencesSnapshot(snapshot)
        }

    internal inner class RestoreTransaction {
        suspend fun readCurrentSnapshot(): Preferences = dataStore.data.first()

        suspend fun readLastRestoreTxId(): String? = dataStore.data.first()[KEY_LAST_RESTORE_TX]

        suspend fun readPersistedRestoreSnapshotResult(
            serializeWithActor: Boolean = false
        ): Result<Preferences> = runCatchingCancellable {
            if (serializeWithActor) {
                // Fence behind any queued DataStore actor update without mutating preferences on disk.
                try {
                    dataStore.edit { }
                } catch (ce: CancellationException) {
                    // Only rethrow if the caller coroutine itself is cancelled; ignore synthetic/store
                    // CancellationException when running inside NonCancellable so direct read still probes.
                    currentCoroutineContext().ensureActive()
                } catch (_: Throwable) {
                    // Fall through to authoritative read for read-only or write-failing stores.
                }
            }
            dataStore.data.first()
        }

        suspend fun readPersistedRestoreTxIdResult(
            serializeWithActor: Boolean = false
        ): Result<String?> =
            readPersistedRestoreSnapshotResult(serializeWithActor).map { it[KEY_LAST_RESTORE_TX] }

        fun applySnapshot(snapshot: Preferences) {
            applyPreferencesSnapshot(snapshot)
        }

        fun prepareRestore(
            currentPrefs: Preferences,
            followed: List<LiveRoom>?,
            categories: List<LiveCategory>?,
            history: List<LiveRoom>?,
            searches: List<String>? = null,
            merge: Boolean = false,
            groups: List<FollowGroup>? = null
        ): PreparedLibraryRestore {
            val previousRooms = decodeList(currentPrefs, KEY_FOLLOWED_ROOMS, roomListSerializer)
            val baseFollowed = if (merge || followed == null) previousRooms else emptyList()
            val baseCategories = if (merge || categories == null) {
                decodeList(currentPrefs, KEY_FAVORITE_CATEGORIES, categoryListSerializer)
            } else {
                emptyList()
            }
            val baseHistory = if (merge || history == null) {
                decodeList(currentPrefs, KEY_WATCH_HISTORY, roomListSerializer)
            } else {
                emptyList()
            }

            val rawFollowed = (followed.orEmpty() + baseFollowed).map { it.copy(isFollowed = true) }
            val nextFollowed = sortFollowedRooms(
                deduplicateRooms(
                    rawFollowed,
                    keepPins = merge
                )
            )
            // Old backups have no group field. Retain local assignments for surviving rooms.
            val baseGroups = if (merge || groups == null) {
                decodeList(currentPrefs, KEY_FOLLOW_GROUPS, groupListSerializer)
            } else {
                emptyList()
            }
            val nextGroups = FollowGroups.restore(
                imported = groups.orEmpty(),
                rooms = nextFollowed,
                existing = baseGroups,
                previousRooms = previousRooms,
                aliasRooms = rawFollowed
            )
            val nextCategories = deduplicateCategories(categories.orEmpty() + baseCategories)
            // Backups have no per-entry timestamps. Keep recent on-device items when a list is full.
            val nextHistory = deduplicateRooms(baseHistory + history.orEmpty()).take(MAX_WATCH_HISTORY)
            val nextSearches = searches?.let { incoming ->
                val baseSearches = if (merge) {
                    decodeList(currentPrefs, KEY_SEARCH_HISTORY, stringListSerializer)
                } else {
                    emptyList()
                }
                (baseSearches + incoming.map { it.trim() }.filter { it.isNotEmpty() })
                    .distinct()
                    .take(MAX_SEARCH_HISTORY)
            }

            // Do not count untouched local data as imported when reading a partial / older backup.
            val restoredCount = (if (followed != null) nextFollowed.size else 0) +
                (if (categories != null) nextCategories.size else 0) +
                (if (history != null) nextHistory.size else 0)

            return PreparedLibraryRestore(
                followed = nextFollowed,
                groups = nextGroups,
                categories = nextCategories,
                history = nextHistory,
                searches = nextSearches,
                restoredCount = restoredCount
            )
        }

        suspend fun commitRestore(prepared: PreparedLibraryRestore, txId: String? = null): Int {
            val snapshot = dataStore.edit { prefs ->
                prefs[KEY_FOLLOW_GROUPS] = encodeList(prepared.groups, groupListSerializer)
                prefs[KEY_FOLLOWED_ROOMS] = encodeList(prepared.followed, roomListSerializer)
                prefs[KEY_FAVORITE_CATEGORIES] = encodeList(prepared.categories, categoryListSerializer)
                prefs[KEY_WATCH_HISTORY] = encodeList(prepared.history, roomListSerializer)
                if (prepared.searches != null) {
                    prefs[KEY_SEARCH_HISTORY] = encodeList(prepared.searches, stringListSerializer)
                }
                if (txId != null) {
                    prefs[KEY_LAST_RESTORE_TX] = txId
                }
            }
            applyPreferencesSnapshot(snapshot)
            return prepared.restoredCount
        }
    }

    internal data class LibraryBackupSnapshot(
        val followedRooms: List<LiveRoom>,
        val followGroups: List<FollowGroup>,
        val favoriteCategories: List<LiveCategory>,
        val watchHistory: List<LiveRoom>,
        val searchHistory: List<String>
    )

    internal suspend fun <T> withLockedLibrarySnapshot(
        block: suspend (LibraryBackupSnapshot) -> T
    ): T {
        return writeMutex.withLock {
            val prefs = dataStore.data.first()
            val snapshot = LibraryBackupSnapshot(
                followedRooms = sortFollowedRooms(
                    decodeList(prefs, KEY_FOLLOWED_ROOMS, roomListSerializer)
                ),
                followGroups = decodeList(prefs, KEY_FOLLOW_GROUPS, groupListSerializer),
                favoriteCategories = decodeList(prefs, KEY_FAVORITE_CATEGORIES, categoryListSerializer),
                watchHistory = decodeList(prefs, KEY_WATCH_HISTORY, roomListSerializer)
                    .take(MAX_WATCH_HISTORY),
                searchHistory = decodeList(prefs, KEY_SEARCH_HISTORY, stringListSerializer)
                    .take(MAX_SEARCH_HISTORY)
            )
            block(snapshot)
        }
    }

    internal suspend fun <T> withRestoreLock(block: suspend (RestoreTransaction) -> T): T {
        return writeMutex.withLock {
            block(RestoreTransaction())
        }
    }

    internal suspend fun restoreLibrarySnapshot(
        followed: List<LiveRoom>?,
        categories: List<LiveCategory>?,
        history: List<LiveRoom>?,
        searches: List<String>? = null,
        merge: Boolean = false,
        groups: List<FollowGroup>? = null
    ): Int {
        return withRestoreLock { tx ->
            val current = tx.readCurrentSnapshot()
            val prepared = tx.prepareRestore(
                currentPrefs = current,
                followed = followed,
                categories = categories,
                history = history,
                searches = searches,
                merge = merge,
                groups = groups
            )
            tx.commitRestore(prepared, txId = null)
        }
    }

    private fun applyPreferencesSnapshot(prefs: Preferences) {
        _followedRooms.value = sortFollowedRooms(
            decodeList(prefs, KEY_FOLLOWED_ROOMS, roomListSerializer)
        )
        _followGroups.value = decodeList(prefs, KEY_FOLLOW_GROUPS, groupListSerializer)
        _favoriteCategories.value = decodeList(prefs, KEY_FAVORITE_CATEGORIES, categoryListSerializer)
        _watchHistory.value = decodeList(prefs, KEY_WATCH_HISTORY, roomListSerializer)
            .take(MAX_WATCH_HISTORY)
        _searchHistory.value = decodeList(prefs, KEY_SEARCH_HISTORY, stringListSerializer)
            .take(MAX_SEARCH_HISTORY)
        _recordings.value = decodeList(prefs, KEY_RECORDINGS, recordingListSerializer)
    }

    private fun <T> decodeList(
        prefs: Preferences,
        key: Preferences.Key<String>,
        serializer: KSerializer<List<T>>
    ): List<T> {
        val raw = prefs[key] ?: return emptyList()
        return runCatching {
            AppPreferencesRepository.json.decodeFromString(serializer, raw)
        }.getOrElse { emptyList() }
    }

    private fun <T> encodeList(
        items: List<T>,
        serializer: KSerializer<List<T>>
    ): String = AppPreferencesRepository.json.encodeToString(serializer, items)

    companion object {
        const val MAX_WATCH_HISTORY = 100
        const val MAX_SEARCH_HISTORY = 20
        private const val PRELOAD_TIMEOUT_MS = 500L

        private val KEY_FOLLOWED_ROOMS = stringPreferencesKey("followed_rooms_json")
        private val KEY_FOLLOW_GROUPS = stringPreferencesKey("follow_groups_json")
        private val KEY_FAVORITE_CATEGORIES = stringPreferencesKey("favorite_categories_json")
        private val KEY_WATCH_HISTORY = stringPreferencesKey("watch_history_json")
        private val KEY_SEARCH_HISTORY = stringPreferencesKey("search_history_json")
        private val KEY_RECORDINGS = stringPreferencesKey("recorded_videos_json")
        internal val KEY_LAST_RESTORE_TX = stringPreferencesKey("last_backup_restore_tx_id")

        private val roomListSerializer = ListSerializer(LiveRoom.serializer())
        private val groupListSerializer = ListSerializer(FollowGroup.serializer())
        private val categoryListSerializer = ListSerializer(LiveCategory.serializer())
        private val stringListSerializer = ListSerializer(String.serializer())
        private val recordingListSerializer = ListSerializer(RecordedVideoItem.serializer())

        internal fun sortFollowedRooms(rooms: List<LiveRoom>): List<LiveRoom> {
            return rooms.sortedWith(
                compareByDescending<LiveRoom> { it.isPinned }
                    .thenBy { statusPriority(it.status) }
            )
        }

        private fun statusPriority(status: LiveStatus): Int = when (status) {
            LiveStatus.LIVE -> 0
            LiveStatus.REPLAY -> 1
            LiveStatus.OFFLINE -> 2
        }

        internal fun probeContentUriWith(
            queryHasRow: () -> Boolean?,
            openReadableAfd: () -> AutoCloseable?
        ): StoragePresence {
            val queryResult = try {
                queryHasRow()
            } catch (_: FileNotFoundException) {
                return StoragePresence.ABSENT
            } catch (_: Exception) {
                return StoragePresence.UNKNOWN
            }
            if (queryResult != null) {
                return if (queryResult) StoragePresence.EXISTS else StoragePresence.ABSENT
            }
            return try {
                val afd = openReadableAfd()
                if (afd != null) {
                    afd.use { StoragePresence.EXISTS }
                } else {
                    StoragePresence.UNKNOWN
                }
            } catch (_: FileNotFoundException) {
                StoragePresence.ABSENT
            } catch (_: Exception) {
                StoragePresence.UNKNOWN
            }
        }

        private fun probeContentUri(resolver: ContentResolver, uri: Uri): StoragePresence {
            return probeContentUriWith(
                queryHasRow = {
                    resolver.query(uri, arrayOf(MediaStore.MediaColumns._ID), null, null, null)
                        ?.use { it.moveToFirst() }
                },
                openReadableAfd = {
                    resolver.openAssetFileDescriptor(uri, "r")
                }
            )
        }

        private val GENERIC_MOUNT_CONTAINERS = setOf(
            "",
            "/",
            "/storage",
            "/storage/emulated",
            "/mnt",
            "/mnt/media_rw",
            "/mnt/runtime"
        )

        internal fun probeFileWith(
            fileExists: () -> Boolean,
            externalStorageStateProvider: () -> String?,
            isExternalStoragePath: () -> Boolean,
            parentDirReadable: () -> Boolean,
            storageRootAvailable: () -> Boolean
        ): StoragePresence {
            val exists = try {
                fileExists()
            } catch (_: Exception) {
                return StoragePresence.UNKNOWN
            }
            if (exists) return StoragePresence.EXISTS

            val isExternal = try {
                isExternalStoragePath()
            } catch (_: Exception) {
                return StoragePresence.UNKNOWN
            }
            if (isExternal) {
                val state = try {
                    externalStorageStateProvider()
                } catch (_: Exception) {
                    return StoragePresence.UNKNOWN
                }
                if (state != Environment.MEDIA_MOUNTED && state != Environment.MEDIA_MOUNTED_READ_ONLY) {
                    return StoragePresence.UNKNOWN
                }
            }

            val parentReadable = try {
                parentDirReadable()
            } catch (_: Exception) {
                return StoragePresence.UNKNOWN
            }
            if (parentReadable) return StoragePresence.ABSENT

            val rootAvailable = try {
                storageRootAvailable()
            } catch (_: Exception) {
                return StoragePresence.UNKNOWN
            }
            return if (rootAvailable) StoragePresence.ABSENT else StoragePresence.UNKNOWN
        }

        private fun normalizedPath(file: File): String {
            val raw = runCatching { file.canonicalFile.path }.getOrElse { file.absoluteFile.path }
            return raw.trimEnd('/')
        }

        private fun isWithinDir(filePath: String, dir: File?): Boolean {
            if (dir == null) return false
            val dirPath = normalizedPath(dir)
            if (dirPath.isEmpty()) return false
            return filePath == dirPath || filePath.startsWith("$dirPath/")
        }

        private fun resolveExternalStorageState(file: File): String? {
            return runCatching { Environment.getExternalStorageState(file) }.getOrNull()
        }

        @SuppressLint("SdCardPath")
        private fun resolveExternalVolumeMountPoint(filePath: String): File? {
            return when {
                filePath.startsWith("/storage/emulated/") -> {
                    val parts = filePath.split('/').filter { it.isNotEmpty() }
                    if (parts.size >= 3) File("/${parts[0]}/${parts[1]}/${parts[2]}") else null
                }
                filePath.startsWith("/storage/") -> {
                    val parts = filePath.split('/').filter { it.isNotEmpty() }
                    if (parts.size >= 2) File("/${parts[0]}/${parts[1]}") else null
                }
                filePath.startsWith("/mnt/media_rw/") -> {
                    val parts = filePath.split('/').filter { it.isNotEmpty() }
                    if (parts.size >= 3) File("/${parts[0]}/${parts[1]}/${parts[2]}") else null
                }
                filePath == "/sdcard" || filePath.startsWith("/sdcard/") -> File("/sdcard")
                else -> null
            }
        }

        @SuppressLint("SdCardPath")
        internal fun isExternalStorageFile(context: Context, file: File): Boolean {
            val filePath = normalizedPath(file)
            val internalDirs = listOfNotNull(
                runCatching { context.filesDir }.getOrNull(),
                runCatching { context.cacheDir }.getOrNull(),
                runCatching { context.dataDir }.getOrNull()
            )
            if (internalDirs.any { isWithinDir(filePath, it) }) {
                return false
            }

            val externalDirs = buildList {
                runCatching { context.getExternalFilesDirs(null) }.getOrNull()
                    ?.filterNotNull()
                    ?.let(::addAll)
                runCatching { context.getExternalFilesDir(null) }.getOrNull()?.let(::add)
                runCatching { context.externalCacheDir }.getOrNull()?.let(::add)
                runCatching { Environment.getExternalStorageDirectory() }.getOrNull()?.let(::add)
            }
            if (externalDirs.any { isWithinDir(filePath, it) }) {
                return true
            }

            return filePath == "/sdcard" ||
                filePath.startsWith("/sdcard/") ||
                filePath.startsWith("/storage/") ||
                filePath.startsWith("/mnt/media_rw/") ||
                filePath.startsWith("/mnt/sdcard/") ||
                filePath.startsWith("/mnt/runtime/") ||
                filePath.startsWith("/mnt/extsd/") ||
                filePath.contains("/Android/data/") ||
                filePath.contains("/Android/media/")
        }

        internal fun isStorageRootAvailable(context: Context, file: File): Boolean {
            val filePath = normalizedPath(file)

            val externalRoots = buildList {
                runCatching { context.getExternalFilesDirs(null) }.getOrNull()
                    ?.filterNotNull()
                    ?.let(::addAll)
                runCatching { context.getExternalFilesDir(null) }.getOrNull()?.let(::add)
                runCatching { context.externalCacheDir }.getOrNull()?.let(::add)
                runCatching { Environment.getExternalStorageDirectory() }.getOrNull()?.let(::add)
            }
            val matchedExtRoot = externalRoots.firstOrNull { isWithinDir(filePath, it) }
            if (matchedExtRoot != null) {
                val state = resolveExternalStorageState(matchedExtRoot)
                val mounted = state == Environment.MEDIA_MOUNTED ||
                    state == Environment.MEDIA_MOUNTED_READ_ONLY
                return mounted &&
                    matchedExtRoot.exists() &&
                    matchedExtRoot.isDirectory &&
                    matchedExtRoot.canRead()
            }

            val internalRoots = listOfNotNull(
                runCatching { context.filesDir }.getOrNull(),
                runCatching { context.cacheDir }.getOrNull(),
                runCatching { context.dataDir }.getOrNull()
            )
            val matchedInternalRoot = internalRoots.firstOrNull { isWithinDir(filePath, it) }
            if (matchedInternalRoot != null) {
                return matchedInternalRoot.exists() &&
                    matchedInternalRoot.isDirectory &&
                    matchedInternalRoot.canRead()
            }

            if (isExternalStorageFile(context, file)) {
                val volumeRoot = resolveExternalVolumeMountPoint(filePath) ?: return false
                val state = resolveExternalStorageState(volumeRoot)
                val mounted = state == Environment.MEDIA_MOUNTED ||
                    state == Environment.MEDIA_MOUNTED_READ_ONLY
                return mounted &&
                    volumeRoot.exists() &&
                    volumeRoot.isDirectory &&
                    volumeRoot.canRead()
            }

            var cursor = file.parentFile
            while (cursor != null && !cursor.exists()) {
                cursor = cursor.parentFile
            }
            if (cursor == null || cursor.parentFile == null) return false
            val cursorPath = normalizedPath(cursor)
            if (cursorPath in GENERIC_MOUNT_CONTAINERS) return false
            return cursor.isDirectory && cursor.canRead()
        }

        private fun resolveFileFromFileUri(rawUri: String): File? {
            val fromJavaUri = runCatching {
                val parsed = URI(rawUri)
                if (parsed.scheme.equals("file", ignoreCase = true) && !parsed.path.isNullOrBlank()) {
                    File(parsed)
                } else {
                    null
                }
            }.getOrNull()
            if (fromJavaUri != null) return fromJavaUri

            val fromAndroidUri = runCatching {
                rawUri.toUri().path?.takeIf { it.isNotBlank() }?.let(::File)
            }.getOrNull()
            if (fromAndroidUri != null) return fromAndroidUri

            if (rawUri.startsWith("file://", ignoreCase = true)) {
                val stripped = rawUri.substring("file://".length)
                if (stripped.isNotBlank()) return File(stripped)
            }
            return null
        }

        internal fun mergeRoomAliases(primary: LiveRoom, donor: LiveRoom): LiveRoom {
            var realRoomId = primary.realRoomId
            val primaryNeedsBetterRealId = !isMeaningfulRoomAlias(primary.realRoomId) ||
                primary.realRoomId.trim().equals(primary.roomId.trim(), ignoreCase = true)
            if (primaryNeedsBetterRealId &&
                isMeaningfulRoomAlias(donor.realRoomId) &&
                !donor.realRoomId.trim().equals(primary.roomId.trim(), ignoreCase = true)
            ) {
                realRoomId = donor.realRoomId.trim()
            }

            var extraData = primary.extraData
            val donorShortId = donor.extraData["short_id"]
            if (!isMeaningfulRoomAlias(extraData["short_id"])) {
                val preservedAlias = when {
                    isMeaningfulRoomAlias(donorShortId) -> donorShortId!!.trim()
                    isMeaningfulRoomAlias(donor.roomId) &&
                        !donor.roomId.trim().equals(primary.roomId.trim(), ignoreCase = true) &&
                        !donor.roomId.trim().equals(realRoomId.trim(), ignoreCase = true) ->
                        donor.roomId.trim()
                    else -> null
                }
                if (preservedAlias != null) {
                    extraData = extraData + ("short_id" to preservedAlias)
                }
            }

            return if (realRoomId == primary.realRoomId && extraData === primary.extraData) {
                primary
            } else {
                primary.copy(realRoomId = realRoomId, extraData = extraData)
            }
        }

        private fun deduplicateRooms(rooms: List<LiveRoom>, keepPins: Boolean = false): List<LiveRoom> {
            // Backups may contain thousands of follows. Index all canonical identity keys instead of
            // rescanning the list for each alias during import.
            val index = HashMap<String, Int>(rooms.size * 2)
            val result = ArrayList<LiveRoom>(rooms.size)
            for (candidate in rooms) {
                val keys = candidate.identityKeys().ifEmpty { setOf(candidate.followKey) }
                val savedIdx = keys.firstNotNullOfOrNull { index[it] }
                if (savedIdx == null) {
                    val newIdx = result.size
                    result.add(candidate)
                    for (key in keys) {
                        index.putIfAbsent(key, newIdx)
                    }
                } else {
                    var merged = mergeRoomAliases(result[savedIdx], candidate)
                    if (keepPins && candidate.isPinned && !merged.isPinned) {
                        merged = merged.copy(isPinned = true)
                    }
                    result[savedIdx] = merged
                    for (key in keys) {
                        index.putIfAbsent(key, savedIdx)
                    }
                    for (key in merged.identityKeys().ifEmpty { setOf(merged.followKey) }) {
                        index.putIfAbsent(key, savedIdx)
                    }
                }
            }
            return result
        }

        private fun deduplicateCategories(categories: List<LiveCategory>): List<LiveCategory> {
            val seen = HashSet<String>(categories.size)
            return categories.filter { seen.add(it.uniqueKey) }
        }
    }
}
