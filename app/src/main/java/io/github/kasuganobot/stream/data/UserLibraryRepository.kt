package io.github.kasuganobot.stream.data

import android.content.Context
import androidx.core.net.toUri
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import io.github.kasuganobot.stream.core.model.FollowGroup
import io.github.kasuganobot.stream.core.model.FollowGroupEdit
import io.github.kasuganobot.stream.core.model.FollowGroups
import io.github.kasuganobot.stream.core.model.followKey
import io.github.kasuganobot.stream.core.model.LiveCategory
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.RecordedVideoItem
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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

    fun isFollowed(platform: Platform, roomId: String): Boolean {
        return _followedRooms.value.any { matchesRoomId(it, platform, roomId) }
    }

    fun isPinned(platform: Platform, roomId: String): Boolean {
        return _followedRooms.value.firstOrNull { matchesRoomId(it, platform, roomId) }?.isPinned == true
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

    suspend fun toggleFollow(room: LiveRoom): Boolean {
        return writeMutex.withLock {
            var nowFollowed = false
            val snapshot = dataStore.edit { prefs ->
                val current = decodeList(prefs, KEY_FOLLOWED_ROOMS, roomListSerializer)
                val existingIndex = current.indexOfFirst { matchesSameRoom(it, room) }
                val next = if (existingIndex >= 0) {
                    nowFollowed = false
                    val removed = current[existingIndex].followKey
                    val groups = decodeList(prefs, KEY_FOLLOW_GROUPS, groupListSerializer)
                    if (groups.any { removed in it.roomKeys }) {
                        val cleaned = groups.map { it.copy(roomKeys = it.roomKeys - removed) }
                        prefs[KEY_FOLLOW_GROUPS] = encodeList(cleaned, groupListSerializer)
                    }
                    current.filterIndexed { index, _ -> index != existingIndex }
                } else {
                    nowFollowed = true
                    sortFollowedRooms(current + room.copy(isFollowed = true))
                }
                prefs[KEY_FOLLOWED_ROOMS] = encodeList(next, roomListSerializer)
            }
            _followedRooms.value = sortFollowedRooms(decodeList(snapshot, KEY_FOLLOWED_ROOMS, roomListSerializer))
            if (!nowFollowed) {
                _followGroups.value = decodeList(snapshot, KEY_FOLLOW_GROUPS, groupListSerializer)
            }
            nowFollowed
        }
    }

    suspend fun togglePin(platform: Platform, roomId: String): Boolean {
        return writeMutex.withLock {
            var nowPinned = false
            val snapshot = dataStore.edit { prefs ->
                nowPinned = false
                val current = decodeList(prefs, KEY_FOLLOWED_ROOMS, roomListSerializer)
                val targetIndex = current.indexOfFirst { matchesRoomId(it, platform, roomId) }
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
                    val fresh = freshList.firstOrNull { candidate -> matchesSameRoom(saved, candidate) }
                    (fresh ?: saved).copy(roomId = saved.roomId, isFollowed = true, isPinned = saved.isPinned)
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
                val filtered = current.filterNot { matchesSameRoom(it, room) }
                val isCurrentlyFollowed = decodeList(prefs, KEY_FOLLOWED_ROOMS, roomListSerializer)
                    .firstOrNull { matchesSameRoom(it, room) }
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

    suspend fun deleteRecording(context: Context, item: RecordedVideoItem) {
        withContext(Dispatchers.IO) {
            if (item.filePath.isNotBlank()) {
                try {
                    val file = File(item.filePath)
                    if (file.exists()) {
                        file.delete()
                    }
                } catch (_: Exception) {
                }
            }

            if (item.uriString.isNotBlank()) {
                try {
                    val uri = runCatching { item.uriString.toUri() }.getOrNull()
                    if (uri != null) {
                        when (uri.scheme?.lowercase(Locale.ROOT)) {
                            "file" -> uri.path?.takeIf { it.isNotBlank() }?.let { File(it).delete() }
                            "content" -> context.contentResolver?.delete(uri, null, null)
                        }
                    }
                } catch (_: Exception) {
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

    internal suspend fun restoreLibrarySnapshot(
        followed: List<LiveRoom>?,
        categories: List<LiveCategory>?,
        history: List<LiveRoom>?,
        searches: List<String>? = null,
        merge: Boolean = false,
        groups: List<FollowGroup>? = null
    ): Int {
        return writeMutex.withLock {
            var nextFollowed = emptyList<LiveRoom>()
            var nextCategories = emptyList<LiveCategory>()
            var nextHistory = emptyList<LiveRoom>()

            val snapshot = dataStore.edit { prefs ->
                val previousRooms = decodeList(prefs, KEY_FOLLOWED_ROOMS, roomListSerializer)
                val baseFollowed = if (merge || followed == null) previousRooms else emptyList()
                val baseCategories = if (merge || categories == null) {
                    decodeList(prefs, KEY_FAVORITE_CATEGORIES, categoryListSerializer)
                } else emptyList()
                val baseHistory = if (merge || history == null) {
                    decodeList(prefs, KEY_WATCH_HISTORY, roomListSerializer)
                } else emptyList()

                nextFollowed = sortFollowedRooms(
                    deduplicateRooms(
                        (followed.orEmpty() + baseFollowed).map { it.copy(isFollowed = true) },
                        keepPins = merge
                    )
                )
                // Old backups have no group field. Retain local assignments for surviving rooms.
                val baseGroups = if (merge || groups == null) {
                    decodeList(prefs, KEY_FOLLOW_GROUPS, groupListSerializer)
                } else emptyList()
                val nextGroups = FollowGroups.restore(groups.orEmpty(), nextFollowed, baseGroups, previousRooms)
                prefs[KEY_FOLLOW_GROUPS] = encodeList(nextGroups, groupListSerializer)
                nextCategories = deduplicateCategories(categories.orEmpty() + baseCategories)
                // Backups have no per-entry timestamps. Keep recent on-device items when a list is full.
                nextHistory = deduplicateRooms(baseHistory + history.orEmpty()).take(MAX_WATCH_HISTORY)

                prefs[KEY_FOLLOWED_ROOMS] = encodeList(nextFollowed, roomListSerializer)
                prefs[KEY_FAVORITE_CATEGORIES] = encodeList(nextCategories, categoryListSerializer)
                prefs[KEY_WATCH_HISTORY] = encodeList(nextHistory, roomListSerializer)

                if (searches != null) {
                    val baseSearches = if (merge) decodeList(prefs, KEY_SEARCH_HISTORY, stringListSerializer) else emptyList()
                    val mergedSearches = (baseSearches + searches.map { it.trim() }.filter { it.isNotEmpty() })
                        .distinct()
                        .take(MAX_SEARCH_HISTORY)
                    prefs[KEY_SEARCH_HISTORY] = encodeList(mergedSearches, stringListSerializer)
                }
            }

            applyPreferencesSnapshot(snapshot)

            // Do not count untouched local data as imported when reading a partial / older backup.
            (if (followed != null) nextFollowed.size else 0) +
                (if (categories != null) nextCategories.size else 0) +
                (if (history != null) nextHistory.size else 0)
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

        private fun isMeaningfulRealId(id: String): Boolean =
            id.isNotBlank() && id != "0"

        private fun matchesRoomId(room: LiveRoom, platform: Platform, roomId: String): Boolean {
            if (room.platform != platform) return false
            val target = roomId.trim()
            if (target.isEmpty()) return false
            return room.roomId.equals(target, ignoreCase = true) ||
                (isMeaningfulRealId(room.realRoomId) && room.realRoomId.equals(target, ignoreCase = true))
        }

        private fun matchesSameRoom(a: LiveRoom, b: LiveRoom): Boolean {
            if (a.platform != b.platform) return false
            if (a.roomId.equals(b.roomId, ignoreCase = true)) return true
            if (isMeaningfulRealId(a.realRoomId) &&
                isMeaningfulRealId(b.realRoomId) &&
                a.realRoomId.equals(b.realRoomId, ignoreCase = true)
            ) {
                return true
            }
            if (isMeaningfulRealId(a.realRoomId) && a.realRoomId.equals(b.roomId, ignoreCase = true)) return true
            if (isMeaningfulRealId(b.realRoomId) && b.realRoomId.equals(a.roomId, ignoreCase = true)) return true
            return false
        }

        private fun deduplicateRooms(rooms: List<LiveRoom>, keepPins: Boolean = false): List<LiveRoom> {
            // Backups may contain thousands of follows. Index both IDs instead of
            // rescanning the list for each alias during import.
            val index = HashMap<String, Int>(rooms.size)
            val result = ArrayList<LiveRoom>(rooms.size)
            for (candidate in rooms) {
                val key = candidate.followKey
                val real = candidate.realRoomId.takeIf(::isMeaningfulRealId)?.let {
                    "${candidate.platform.id}:$it".lowercase(Locale.ROOT)
                }
                val saved = index[key] ?: real?.let(index::get)
                if (saved == null) {
                    index[key] = result.size
                    if (real != null) index[real] = result.size
                    result.add(candidate)
                } else if (keepPins && candidate.isPinned && !result[saved].isPinned) {
                    result[saved] = result[saved].copy(isPinned = true)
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
