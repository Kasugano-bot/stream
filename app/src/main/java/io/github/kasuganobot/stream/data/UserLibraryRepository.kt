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
import io.github.kasuganobot.stream.core.model.ROOM_ALIASES_EXTRA_KEY
import io.github.kasuganobot.stream.core.model.parsePersistedRoomAliases
import io.github.kasuganobot.stream.core.network.runCatchingCancellable
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.net.URI
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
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

    /**
     * Executes a DataStore mutation inside [NonCancellable] while [writeMutex] is held so
     * caller cancellation can never release [writeMutex] while DataStore's internal actor still
     * has the submitted write in flight.
     */
    private suspend fun editDataStoreAtomic(
        transform: suspend (MutablePreferences) -> Unit
    ): Preferences {
        currentCoroutineContext().ensureActive()
        return withContext(NonCancellable) {
            dataStore.edit(transform)
        }
    }

    /**
     * Fences behind any queued DataStore actor update (without writing to disk when unchanged)
     * before returning the settled [Preferences] snapshot.
     */
    private suspend fun readSettledSnapshot(): Preferences {
        val fenced = try {
            dataStore.edit { }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
        return fenced ?: dataStore.data.first()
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
            val snapshot = editDataStoreAtomic { prefs ->
                val groups = decodeList(prefs, KEY_FOLLOW_GROUPS, groupListSerializer)
                val rooms = decodeList(prefs, KEY_FOLLOWED_ROOMS, roomListSerializer)
                prefs[KEY_FOLLOW_GROUPS] = encodeList(FollowGroups.applyEdit(groups, rooms, edit), groupListSerializer)
            }
            _followGroups.value = decodeList(snapshot, KEY_FOLLOW_GROUPS, groupListSerializer)
            currentCoroutineContext().ensureActive()
        }
    }

    suspend fun setFollow(room: LiveRoom, follow: Boolean): Boolean {
        return writeMutex.withLock {
            var nowFollowed = follow
            val snapshot = editDataStoreAtomic { prefs ->
                nowFollowed = mutateFollowInPrefs(prefs, room, targetFollow = follow)
            }
            _followedRooms.value = sortFollowedRooms(decodeList(snapshot, KEY_FOLLOWED_ROOMS, roomListSerializer))
            _followGroups.value = decodeList(snapshot, KEY_FOLLOW_GROUPS, groupListSerializer)
            currentCoroutineContext().ensureActive()
            nowFollowed
        }
    }

    suspend fun toggleFollow(room: LiveRoom): Boolean {
        return writeMutex.withLock {
            var nowFollowed = false
            val snapshot = editDataStoreAtomic { prefs ->
                nowFollowed = mutateFollowInPrefs(prefs, room, targetFollow = null)
            }
            _followedRooms.value = sortFollowedRooms(decodeList(snapshot, KEY_FOLLOWED_ROOMS, roomListSerializer))
            _followGroups.value = decodeList(snapshot, KEY_FOLLOW_GROUPS, groupListSerializer)
            currentCoroutineContext().ensureActive()
            nowFollowed
        }
    }

    private fun mutateFollowInPrefs(
        prefs: MutablePreferences,
        room: LiveRoom,
        targetFollow: Boolean?
    ): Boolean {
        val current = decodeList(prefs, KEY_FOLLOWED_ROOMS, roomListSerializer)
        // Transitively collect every pre-existing entry bridged by `room`'s identity keys in O(N + sum|keys|)
        // using a single-pass key-to-index map and BFS so duplicate alias chains merge or unfollow linearly.
        val platformRoomIndices = ArrayList<Int>()
        val keyToIndices = HashMap<String, MutableList<Int>>()
        val candidateKeysByIndex = HashMap<Int, Set<String>>()
        for (idx in current.indices) {
            val candidate = current[idx]
            if (candidate.platform != room.platform) continue
            platformRoomIndices.add(idx)
            val candidateKeys = candidate.identityKeys()
            candidateKeysByIndex[idx] = candidateKeys
            keyToIndices.getOrPut(candidate.followKey) { ArrayList(2) }.add(idx)
            for (key in candidateKeys) {
                keyToIndices.getOrPut(key) { ArrayList(2) }.add(idx)
            }
        }
        val visitedKeys = HashSet<String>()
        val keyQueue = ArrayDeque<String>()
        fun enqueueKey(key: String) {
            if (visitedKeys.add(key)) {
                keyQueue.addLast(key)
            }
        }
        enqueueKey(room.followKey)
        for (key in room.identityKeys()) {
            enqueueKey(key)
        }
        val matchedSet = HashSet<Int>()
        while (keyQueue.isNotEmpty()) {
            val key = keyQueue.removeFirst()
            val indices = keyToIndices[key] ?: continue
            for (idx in indices) {
                if (matchedSet.add(idx)) {
                    enqueueKey(current[idx].followKey)
                    candidateKeysByIndex[idx]?.forEach(::enqueueKey)
                }
            }
        }
        val matchingIndices = ArrayList<Int>(matchedSet.size)
        if (matchedSet.isNotEmpty()) {
            for (idx in platformRoomIndices) {
                if (idx in matchedSet) {
                    matchingIndices.add(idx)
                }
            }
        }
        val shouldFollow = targetFollow ?: matchingIndices.isEmpty()

        if (!shouldFollow) {
            if (matchingIndices.isNotEmpty()) {
                val removedKeys = matchingIndices.mapTo(hashSetOf()) { current[it].followKey }
                val groups = decodeList(prefs, KEY_FOLLOW_GROUPS, groupListSerializer)
                if (groups.any { g -> removedKeys.any { it in g.roomKeys } }) {
                    val cleaned = groups.map { it.copy(roomKeys = it.roomKeys - removedKeys) }
                    prefs[KEY_FOLLOW_GROUPS] = encodeList(cleaned, groupListSerializer)
                }
                val next = current.filterIndexed { idx, _ -> idx !in matchedSet }
                prefs[KEY_FOLLOWED_ROOMS] = encodeList(next, roomListSerializer)
            }
            return false
        }

        if (matchingIndices.isNotEmpty()) {
            val survivingIndex = matchingIndices.firstOrNull { current[it].isPinned }
                ?: matchingIndices.first()
            val surviving = current[survivingIndex]
            val donors = ArrayList<LiveRoom>(matchingIndices.size)
            for (idx in matchingIndices) {
                if (idx != survivingIndex) {
                    donors.add(current[idx])
                }
            }
            donors.add(room)
            val pinnedFromExisting = matchingIndices.any { current[it].isPinned }
            val merged = mergeRoomComponent(
                primary = surviving,
                donors = donors,
                preservedRoomId = surviving.roomId,
                keepPins = false
            ).let { candidate ->
                if (candidate.isFollowed && candidate.isPinned == pinnedFromExisting) {
                    candidate
                } else {
                    candidate.copy(isFollowed = true, isPinned = pinnedFromExisting)
                }
            }

            val survivingKey = merged.followKey
            val removedKeys = matchingIndices
                .asSequence()
                .filter { it != survivingIndex }
                .map { current[it].followKey }
                .filter { it != survivingKey }
                .toSet()

            if (matchingIndices.size > 1 || merged != surviving) {
                val mutated = ArrayList<LiveRoom>(current.size - (matchingIndices.size - 1))
                for (idx in current.indices) {
                    when {
                        idx == survivingIndex -> mutated.add(merged)
                        idx in matchedSet -> Unit
                        else -> mutated.add(current[idx])
                    }
                }
                prefs[KEY_FOLLOWED_ROOMS] = encodeList(sortFollowedRooms(mutated), roomListSerializer)
            }

            if (removedKeys.isNotEmpty()) {
                val groups = decodeList(prefs, KEY_FOLLOW_GROUPS, groupListSerializer)
                if (groups.any { g -> removedKeys.any { it in g.roomKeys } }) {
                    val remapped = groups.map { group ->
                        if (removedKeys.any { it in group.roomKeys }) {
                            group.copy(roomKeys = (group.roomKeys - removedKeys) + survivingKey)
                        } else {
                            group
                        }
                    }
                    prefs[KEY_FOLLOW_GROUPS] = encodeList(remapped, groupListSerializer)
                }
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
            val snapshot = editDataStoreAtomic { prefs ->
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
            currentCoroutineContext().ensureActive()
            nowPinned
        }
    }

    /**
     * Updates followed rooms with fresh status metadata while strictly preserving `isPinned`
     * and sorting: pinned first -> LIVE -> REPLAY -> OFFLINE.
     */
    suspend fun updateRefreshedRooms(freshList: List<LiveRoom>) {
        writeMutex.withLock {
            val snapshot = editDataStoreAtomic { prefs ->
                val current = decodeList(prefs, KEY_FOLLOWED_ROOMS, roomListSerializer)
                // A request in flight must not resurrect the last room after an unfollow.
                val freshFirstIdxByKey = HashMap<String, Int>(freshList.size * 2)
                for (idx in freshList.indices) {
                    for (key in freshList[idx].identityKeys()) {
                        freshFirstIdxByKey.putIfAbsent(key, idx)
                    }
                }
                val refreshed = current.map { saved ->
                    var bestFreshIdx = Int.MAX_VALUE
                    for (key in saved.identityKeys()) {
                        val idx = freshFirstIdxByKey[key]
                        if (idx != null && idx < bestFreshIdx) {
                            bestFreshIdx = idx
                        }
                    }
                    val fresh = if (bestFreshIdx != Int.MAX_VALUE) freshList[bestFreshIdx] else null
                    if (fresh != null) {
                        mergeRoomAliases(fresh, saved, preservedRoomId = saved.roomId).copy(
                            isFollowed = true,
                            isPinned = saved.isPinned
                        )
                    } else {
                        saved.copy(roomId = saved.roomId, isFollowed = true, isPinned = saved.isPinned)
                    }
                }
                val consolidated = deduplicateRoomsWithKeyMap(refreshed, keepPins = true)
                val sorted = sortFollowedRooms(consolidated.rooms)
                prefs[KEY_FOLLOWED_ROOMS] = encodeList(sorted, roomListSerializer)
                if (consolidated.remappedKeys.isNotEmpty()) {
                    val groups = decodeList(prefs, KEY_FOLLOW_GROUPS, groupListSerializer)
                    if (groups.any { g -> g.roomKeys.any { it in consolidated.remappedKeys } }) {
                        val remapped = groups.map { group ->
                            val updatedKeys = group.roomKeys.mapTo(linkedSetOf()) { key ->
                                consolidated.remappedKeys[key] ?: key
                            }
                            if (updatedKeys == group.roomKeys) group else group.copy(roomKeys = updatedKeys)
                        }
                        prefs[KEY_FOLLOW_GROUPS] = encodeList(remapped, groupListSerializer)
                    }
                }
            }
            _followedRooms.value = sortFollowedRooms(decodeList(snapshot, KEY_FOLLOWED_ROOMS, roomListSerializer))
            _followGroups.value = decodeList(snapshot, KEY_FOLLOW_GROUPS, groupListSerializer)
            currentCoroutineContext().ensureActive()
        }
    }

    fun isFavoriteCategory(category: LiveCategory): Boolean {
        return _favoriteCategories.value.any { it.uniqueKey == category.uniqueKey }
    }

    suspend fun toggleFavoriteCategory(category: LiveCategory): Boolean {
        return writeMutex.withLock {
            var nowFavorite = false
            val snapshot = editDataStoreAtomic { prefs ->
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
            currentCoroutineContext().ensureActive()
            nowFavorite
        }
    }

    suspend fun recordWatch(room: LiveRoom) {
        writeMutex.withLock {
            val snapshot = editDataStoreAtomic { prefs ->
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
            currentCoroutineContext().ensureActive()
        }
    }

    suspend fun clearHistory() {
        writeMutex.withLock {
            val snapshot = editDataStoreAtomic { prefs ->
                prefs.remove(KEY_WATCH_HISTORY)
            }
            _watchHistory.value = decodeList(snapshot, KEY_WATCH_HISTORY, roomListSerializer)
                .take(MAX_WATCH_HISTORY)
            currentCoroutineContext().ensureActive()
        }
    }

    suspend fun addSearchQuery(q: String) {
        val trimmed = q.trim()
        if (trimmed.isEmpty()) return
        writeMutex.withLock {
            val snapshot = editDataStoreAtomic { prefs ->
                val current = decodeList(prefs, KEY_SEARCH_HISTORY, stringListSerializer)
                val next = (listOf(trimmed) + current.filterNot { it == trimmed })
                    .take(MAX_SEARCH_HISTORY)
                prefs[KEY_SEARCH_HISTORY] = encodeList(next, stringListSerializer)
            }
            _searchHistory.value = decodeList(snapshot, KEY_SEARCH_HISTORY, stringListSerializer)
                .take(MAX_SEARCH_HISTORY)
            currentCoroutineContext().ensureActive()
        }
    }

    suspend fun removeSearchQuery(q: String) {
        val trimmed = q.trim()
        writeMutex.withLock {
            val snapshot = editDataStoreAtomic { prefs ->
                val current = decodeList(prefs, KEY_SEARCH_HISTORY, stringListSerializer)
                val next = current.filterNot { it == q || it == trimmed }
                prefs[KEY_SEARCH_HISTORY] = encodeList(next, stringListSerializer)
            }
            _searchHistory.value = decodeList(snapshot, KEY_SEARCH_HISTORY, stringListSerializer)
                .take(MAX_SEARCH_HISTORY)
            currentCoroutineContext().ensureActive()
        }
    }

    suspend fun clearSearchHistory() {
        writeMutex.withLock {
            val snapshot = editDataStoreAtomic { prefs ->
                prefs.remove(KEY_SEARCH_HISTORY)
            }
            _searchHistory.value = decodeList(snapshot, KEY_SEARCH_HISTORY, stringListSerializer)
                .take(MAX_SEARCH_HISTORY)
            currentCoroutineContext().ensureActive()
        }
    }

    suspend fun addRecording(item: RecordedVideoItem) {
        writeMutex.withLock {
            val snapshot = editDataStoreAtomic { prefs ->
                val current = decodeList(prefs, KEY_RECORDINGS, recordingListSerializer)
                val next = listOf(item) + current.filterNot { it.id == item.id }
                prefs[KEY_RECORDINGS] = encodeList(next, recordingListSerializer)
            }
            _recordings.value = decodeList(snapshot, KEY_RECORDINGS, recordingListSerializer)
            currentCoroutineContext().ensureActive()
        }
    }

    internal enum class StoragePresence {
        EXISTS,
        ABSENT,
        UNKNOWN
    }

    internal enum class DirectoryProbeState {
        ACCESSIBLE,
        MISSING,
        INACCESSIBLE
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
                    parent != null && probeDirectoryAccess(parent) == DirectoryProbeState.ACCESSIBLE
                },
                storageRootAvailable = { isStorageRootAvailable(context, file) },
                parentOrAncestorState = { probeNearestExistingAncestorAccess(file) },
                targetProbe = { probeFileAttributes(file) },
                parentDirContainsTarget = {
                    val entries = file.parentFile?.list()
                    entries?.contains(file.name)
                }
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
                        throw IOException("存储目录或外部存储卷当前不可访问，已保留录像记录，请检查权限或挂载状态后重试")
                    StoragePresence.EXISTS -> {
                        val deleted = storage.deleteFile(file)
                        if (!deleted) {
                            when (storage.probeFile(file)) {
                                StoragePresence.ABSENT -> Unit
                                StoragePresence.EXISTS ->
                                    throw IOException("无法删除录像文件：${file.name}")
                                StoragePresence.UNKNOWN ->
                                    throw IOException("存储目录或外部存储卷当前不可访问，已保留录像记录，请检查权限或挂载状态后重试")
                            }
                        } else if (storage.fileExists(file)) {
                            throw IOException("无法删除录像文件：${file.name}")
                        }
                    }
                }
            }
        }

        writeMutex.withLock {
            val snapshot = editDataStoreAtomic { prefs ->
                val current = decodeList(prefs, KEY_RECORDINGS, recordingListSerializer)
                val next = current.filterNot { existing ->
                    existing.id == item.id ||
                        (item.uriString.isNotBlank() && existing.uriString == item.uriString)
                }
                prefs[KEY_RECORDINGS] = encodeList(next, recordingListSerializer)
            }
            _recordings.value = decodeList(snapshot, KEY_RECORDINGS, recordingListSerializer)
            currentCoroutineContext().ensureActive()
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
                    keepPins = true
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
            val snapshot = editDataStoreAtomic { prefs ->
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
            currentCoroutineContext().ensureActive()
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
            val prefs = readSettledSnapshot()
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

        internal fun probeFileAttributes(file: File): StoragePresence {
            return try {
                Files.readAttributes(
                    file.toPath(),
                    BasicFileAttributes::class.java,
                    LinkOption.NOFOLLOW_LINKS
                )
                StoragePresence.EXISTS
            } catch (_: NoSuchFileException) {
                StoragePresence.ABSENT
            } catch (_: AccessDeniedException) {
                StoragePresence.UNKNOWN
            } catch (_: SecurityException) {
                StoragePresence.UNKNOWN
            } catch (_: IOException) {
                StoragePresence.UNKNOWN
            } catch (_: Exception) {
                StoragePresence.UNKNOWN
            }
        }

        internal fun probeDirectoryAccess(dir: File): DirectoryProbeState {
            val attrs = try {
                Files.readAttributes(
                    dir.toPath(),
                    BasicFileAttributes::class.java,
                    LinkOption.NOFOLLOW_LINKS
                )
            } catch (_: NoSuchFileException) {
                return DirectoryProbeState.MISSING
            } catch (_: Exception) {
                return DirectoryProbeState.INACCESSIBLE
            }
            return try {
                if (attrs.isSymbolicLink) {
                    val targetAttrs = Files.readAttributes(
                        dir.toPath(),
                        BasicFileAttributes::class.java
                    )
                    if (!targetAttrs.isDirectory) {
                        return DirectoryProbeState.INACCESSIBLE
                    }
                } else if (!attrs.isDirectory) {
                    return DirectoryProbeState.INACCESSIBLE
                }
                if (!dir.isDirectory || !dir.canRead() || !dir.canExecute() || dir.list() == null) {
                    DirectoryProbeState.INACCESSIBLE
                } else {
                    DirectoryProbeState.ACCESSIBLE
                }
            } catch (_: Exception) {
                DirectoryProbeState.INACCESSIBLE
            }
        }

        internal fun probeNearestExistingAncestorAccess(file: File): DirectoryProbeState {
            val parent = file.parentFile ?: return DirectoryProbeState.INACCESSIBLE
            return when (probeDirectoryAccess(parent)) {
                DirectoryProbeState.ACCESSIBLE -> DirectoryProbeState.ACCESSIBLE
                DirectoryProbeState.INACCESSIBLE -> DirectoryProbeState.INACCESSIBLE
                DirectoryProbeState.MISSING -> {
                    var missingChild = parent
                    var cursor = parent.parentFile
                    while (cursor != null && probeDirectoryAccess(cursor) == DirectoryProbeState.MISSING) {
                        missingChild = cursor
                        cursor = cursor.parentFile
                    }
                    if (cursor == null || cursor.parentFile == null) {
                        return DirectoryProbeState.INACCESSIBLE
                    }
                    if (normalizedPath(cursor) in GENERIC_MOUNT_CONTAINERS) {
                        return DirectoryProbeState.INACCESSIBLE
                    }
                    when (probeDirectoryAccess(cursor)) {
                        DirectoryProbeState.ACCESSIBLE -> {
                            val entries = runCatching { cursor.list() }.getOrNull()
                            if (entries == null || entries.contains(missingChild.name)) {
                                DirectoryProbeState.INACCESSIBLE
                            } else {
                                DirectoryProbeState.MISSING
                            }
                        }
                        DirectoryProbeState.INACCESSIBLE,
                        DirectoryProbeState.MISSING -> DirectoryProbeState.INACCESSIBLE
                    }
                }
            }
        }

        internal fun probeFileWith(
            fileExists: () -> Boolean,
            externalStorageStateProvider: () -> String?,
            isExternalStoragePath: () -> Boolean,
            parentDirReadable: () -> Boolean,
            storageRootAvailable: () -> Boolean,
            parentOrAncestorState: (() -> DirectoryProbeState)? = null,
            targetProbe: (() -> StoragePresence)? = null,
            parentDirContainsTarget: (() -> Boolean?)? = null
        ): StoragePresence {
            if (targetProbe != null) {
                val targetState = try {
                    targetProbe()
                } catch (_: NoSuchFileException) {
                    StoragePresence.ABSENT
                } catch (_: Exception) {
                    return StoragePresence.UNKNOWN
                }
                when (targetState) {
                    StoragePresence.EXISTS -> return StoragePresence.EXISTS
                    StoragePresence.UNKNOWN -> return StoragePresence.UNKNOWN
                    StoragePresence.ABSENT -> Unit
                }
            }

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

            if (parentOrAncestorState != null) {
                val ancestorState = try {
                    parentOrAncestorState()
                } catch (_: Exception) {
                    return StoragePresence.UNKNOWN
                }
                return when (ancestorState) {
                    DirectoryProbeState.ACCESSIBLE -> {
                        if (parentDirContainsTarget != null) {
                            val listedInParent = try {
                                parentDirContainsTarget()
                            } catch (_: Exception) {
                                return StoragePresence.UNKNOWN
                            }
                            if (listedInParent == null || listedInParent) {
                                return StoragePresence.UNKNOWN
                            }
                        }
                        StoragePresence.ABSENT
                    }
                    DirectoryProbeState.INACCESSIBLE -> StoragePresence.UNKNOWN
                    DirectoryProbeState.MISSING -> {
                        val rootAvailable = try {
                            storageRootAvailable()
                        } catch (_: Exception) {
                            return StoragePresence.UNKNOWN
                        }
                        if (rootAvailable) StoragePresence.ABSENT else StoragePresence.UNKNOWN
                    }
                }
            }

            val parentReadable = try {
                parentDirReadable()
            } catch (_: Exception) {
                return StoragePresence.UNKNOWN
            }
            if (parentReadable) {
                if (parentDirContainsTarget != null) {
                    val listedInParent = try {
                        parentDirContainsTarget()
                    } catch (_: Exception) {
                        return StoragePresence.UNKNOWN
                    }
                    if (listedInParent == null || listedInParent) {
                        return StoragePresence.UNKNOWN
                    }
                }
                return StoragePresence.ABSENT
            }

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
                return mounted && probeDirectoryAccess(matchedExtRoot) == DirectoryProbeState.ACCESSIBLE
            }

            val internalRoots = listOfNotNull(
                runCatching { context.filesDir }.getOrNull(),
                runCatching { context.cacheDir }.getOrNull(),
                runCatching { context.dataDir }.getOrNull()
            )
            val matchedInternalRoot = internalRoots.firstOrNull { isWithinDir(filePath, it) }
            if (matchedInternalRoot != null) {
                return probeDirectoryAccess(matchedInternalRoot) == DirectoryProbeState.ACCESSIBLE
            }

            if (isExternalStorageFile(context, file)) {
                val volumeRoot = resolveExternalVolumeMountPoint(filePath) ?: return false
                val state = resolveExternalStorageState(volumeRoot)
                val mounted = state == Environment.MEDIA_MOUNTED ||
                    state == Environment.MEDIA_MOUNTED_READ_ONLY
                return mounted && probeDirectoryAccess(volumeRoot) == DirectoryProbeState.ACCESSIBLE
            }

            var cursor = file.parentFile
            while (cursor != null && !cursor.exists()) {
                cursor = cursor.parentFile
            }
            if (cursor == null || cursor.parentFile == null) return false
            val cursorPath = normalizedPath(cursor)
            if (cursorPath in GENERIC_MOUNT_CONTAINERS) return false
            return probeDirectoryAccess(cursor) == DirectoryProbeState.ACCESSIBLE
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

        internal fun mergeRoomComponent(
            primary: LiveRoom,
            donors: List<LiveRoom>,
            preservedRoomId: String = primary.roomId,
            keepPins: Boolean = false
        ): LiveRoom {
            if (donors.isEmpty() && preservedRoomId == primary.roomId) {
                return primary
            }

            val finalRoomId = preservedRoomId
            val finalRoomIdTrimmed = finalRoomId.trim()
            var realRoomId = primary.realRoomId
            var title = primary.title
            var coverUrl = primary.coverUrl
            var streamerName = primary.streamerName
            var streamerAvatar = primary.streamerAvatar
            var areaName = primary.areaName
            var introduction = primary.introduction
            var mergedPinned = primary.isPinned

            val allAliases = LinkedHashSet<String>()
            val seenAliasKeys = HashSet<String>()
            fun collectAlias(raw: String?) {
                if (!isMeaningfulRoomAlias(raw)) return
                val trimmed = raw!!.trim()
                if (seenAliasKeys.add(trimmed.lowercase(Locale.ROOT))) {
                    allAliases.add(trimmed)
                }
            }
            fun collectPersistedAliases(raw: String?) {
                if (raw.isNullOrBlank()) return
                for (alias in parsePersistedRoomAliases(raw)) {
                    collectAlias(alias)
                }
            }

            var needsBetterRealId = !isMeaningfulRoomAlias(realRoomId) ||
                realRoomId.trim().equals(finalRoomIdTrimmed, ignoreCase = true)

            // Collect primary's aliases first so insertion order matches earliest canonical provenance.
            collectAlias(finalRoomId)
            collectAlias(primary.roomId)
            collectAlias(primary.realRoomId)
            collectAlias(primary.extraData["short_id"])
            collectAlias(primary.extraData["requestedRoomId"])
            collectPersistedAliases(primary.extraData[ROOM_ALIASES_EXTRA_KEY])

            var firstDonorShortId: String? = null
            for (donor in donors) {
                if (keepPins && donor.isPinned) {
                    mergedPinned = true
                }
                if (needsBetterRealId &&
                    isMeaningfulRoomAlias(donor.realRoomId) &&
                    !donor.realRoomId.trim().equals(finalRoomIdTrimmed, ignoreCase = true)
                ) {
                    realRoomId = donor.realRoomId.trim()
                    needsBetterRealId = false
                }
                if (title.isBlank() && donor.title.isNotBlank()) title = donor.title
                if (coverUrl.isBlank() && donor.coverUrl.isNotBlank()) coverUrl = donor.coverUrl
                if (streamerName.isBlank() && donor.streamerName.isNotBlank()) streamerName = donor.streamerName
                if (streamerAvatar.isBlank() && donor.streamerAvatar.isNotBlank()) streamerAvatar = donor.streamerAvatar
                if (areaName.isBlank() && donor.areaName.isNotBlank()) areaName = donor.areaName
                if (introduction.isBlank() && donor.introduction.isNotBlank()) introduction = donor.introduction

                val donorShortId = donor.extraData["short_id"]
                if (firstDonorShortId == null && isMeaningfulRoomAlias(donorShortId)) {
                    firstDonorShortId = donorShortId!!.trim()
                }
                collectAlias(donorShortId)
                collectAlias(donor.roomId)
                collectAlias(donor.realRoomId)
                collectAlias(donor.extraData["requestedRoomId"])
                collectPersistedAliases(donor.extraData[ROOM_ALIASES_EXTRA_KEY])
            }
            collectAlias(realRoomId)

            val primaryKeys = HashSet<String>(4).apply {
                if (finalRoomIdTrimmed.isNotEmpty()) add(finalRoomIdTrimmed.lowercase(Locale.ROOT))
                if (isMeaningfulRoomAlias(realRoomId)) add(realRoomId.trim().lowercase(Locale.ROOT))
            }

            var firstSecondaryAlias: String? = null
            val secondaryBuilder = StringBuilder()
            for (alias in allAliases) {
                if (alias.lowercase(Locale.ROOT) in primaryKeys) continue
                if (firstSecondaryAlias == null) {
                    firstSecondaryAlias = alias
                } else {
                    secondaryBuilder.append(',')
                }
                secondaryBuilder.append(alias)
            }

            val needsShortId = !isMeaningfulRoomAlias(primary.extraData["short_id"])
            val shortCandidate = if (needsShortId) {
                firstDonorShortId ?: firstSecondaryAlias
            } else {
                null
            }
            val joinedSecondary = if (firstSecondaryAlias != null) secondaryBuilder.toString() else null

            val extraData = if (shortCandidate == null &&
                ((joinedSecondary != null && primary.extraData[ROOM_ALIASES_EXTRA_KEY] == joinedSecondary) ||
                    (joinedSecondary == null && ROOM_ALIASES_EXTRA_KEY !in primary.extraData))
            ) {
                primary.extraData
            } else {
                LinkedHashMap(primary.extraData).apply {
                    if (shortCandidate != null) {
                        put("short_id", shortCandidate)
                    }
                    if (joinedSecondary != null) {
                        put(ROOM_ALIASES_EXTRA_KEY, joinedSecondary)
                    } else {
                        remove(ROOM_ALIASES_EXTRA_KEY)
                    }
                }
            }

            return if (finalRoomId == primary.roomId &&
                realRoomId == primary.realRoomId &&
                title == primary.title &&
                coverUrl == primary.coverUrl &&
                streamerName == primary.streamerName &&
                streamerAvatar == primary.streamerAvatar &&
                areaName == primary.areaName &&
                introduction == primary.introduction &&
                mergedPinned == primary.isPinned &&
                extraData === primary.extraData
            ) {
                primary
            } else {
                primary.copy(
                    roomId = finalRoomId,
                    realRoomId = realRoomId,
                    title = title,
                    coverUrl = coverUrl,
                    streamerName = streamerName,
                    streamerAvatar = streamerAvatar,
                    areaName = areaName,
                    introduction = introduction,
                    isPinned = mergedPinned,
                    extraData = extraData
                )
            }
        }

        internal fun mergeRoomAliases(
            primary: LiveRoom,
            donor: LiveRoom,
            preservedRoomId: String = primary.roomId
        ): LiveRoom = mergeRoomComponent(
            primary = primary,
            donors = listOf(donor),
            preservedRoomId = preservedRoomId,
            keepPins = false
        )

        private data class DeduplicatedRoomsResult(
            val rooms: List<LiveRoom>,
            val remappedKeys: Map<String, String>
        )

        private fun deduplicateRoomsWithKeyMap(
            rooms: List<LiveRoom>,
            keepPins: Boolean = true
        ): DeduplicatedRoomsResult {
            if (rooms.size <= 1) {
                return DeduplicatedRoomsResult(rooms, emptyMap())
            }
            // Transitive connected-component merging via Union-Find (path compression + union by rank)
            // in O(N * alpha(N)): earliest occurrence in each component stays canonical root, and each
            // component with size > 1 merges aliases in a single O(|C|) pass.
            val parent = IntArray(rooms.size) { it }
            val rank = ByteArray(rooms.size)
            val minIndex = IntArray(rooms.size) { it }
            fun find(x: Int): Int {
                var r = x
                while (parent[r] != r) {
                    r = parent[r]
                }
                var cur = x
                while (cur != r) {
                    val next = parent[cur]
                    parent[cur] = r
                    cur = next
                }
                return r
            }
            fun union(a: Int, b: Int) {
                val ra = find(a)
                val rb = find(b)
                if (ra == rb) return
                val newRoot: Int
                if (rank[ra] < rank[rb]) {
                    parent[ra] = rb
                    newRoot = rb
                } else if (rank[ra] > rank[rb]) {
                    parent[rb] = ra
                    newRoot = ra
                } else {
                    parent[rb] = ra
                    rank[ra] = (rank[ra] + 1).toByte()
                    newRoot = ra
                }
                minIndex[newRoot] = minOf(minIndex[ra], minIndex[rb])
            }

            val keyOwner = HashMap<String, Int>(rooms.size * 2)
            for (i in rooms.indices) {
                val candidate = rooms[i]
                val keys = candidate.identityKeys()
                if (keys.isEmpty()) {
                    val fKey = candidate.followKey
                    val existingFollow = keyOwner.putIfAbsent(fKey, i)
                    if (existingFollow != null) {
                        union(existingFollow, i)
                    }
                } else {
                    for (key in keys) {
                        val existing = keyOwner.putIfAbsent(key, i)
                        if (existing != null) {
                            union(existing, i)
                        }
                    }
                    val fKey = candidate.followKey
                    if (fKey !in keys) {
                        val existingFollow = keyOwner.putIfAbsent(fKey, i)
                        if (existingFollow != null) {
                            union(existingFollow, i)
                        }
                    }
                }
            }

            val components = LinkedHashMap<Int, MutableList<Int>>(rooms.size)
            for (i in rooms.indices) {
                val canonicalRoot = minIndex[find(i)]
                components.getOrPut(canonicalRoot) { ArrayList(2) }.add(i)
            }

            val result = ArrayList<LiveRoom>(components.size)
            val remappedKeys = HashMap<String, String>()
            for (members in components.values) {
                val primary = rooms[members[0]]
                if (members.size == 1) {
                    result.add(primary)
                    continue
                }
                val survivingKey = primary.followKey
                val donors = ArrayList<LiveRoom>(members.size - 1)
                for (m in 1 until members.size) {
                    val donor = rooms[members[m]]
                    donors.add(donor)
                    if (donor.followKey != survivingKey) {
                        remappedKeys[donor.followKey] = survivingKey
                    }
                }
                result.add(
                    mergeRoomComponent(
                        primary = primary,
                        donors = donors,
                        preservedRoomId = primary.roomId,
                        keepPins = keepPins
                    )
                )
            }
            return DeduplicatedRoomsResult(result, remappedKeys)
        }

        internal fun deduplicateRooms(rooms: List<LiveRoom>, keepPins: Boolean = true): List<LiveRoom> =
            deduplicateRoomsWithKeyMap(rooms, keepPins).rooms

        private fun deduplicateCategories(categories: List<LiveCategory>): List<LiveCategory> {
            val seen = HashSet<String>(categories.size)
            return categories.filter { seen.add(it.uniqueKey) }
        }
    }
}
