package io.github.kasuganobot.stream.data

import android.content.Context
import android.net.Uri
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import io.github.kasuganobot.stream.core.model.LiveCategory
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.RecordedVideoItem
import java.io.File
import java.io.IOException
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

    private val _followedRooms = MutableStateFlow<List<LiveRoom>>(emptyList())
    val followedRooms: StateFlow<List<LiveRoom>> = _followedRooms.asStateFlow()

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
                    applyPreferencesSnapshot(prefs)
                    initialLoadComplete.complete(Unit)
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

    suspend fun toggleFollow(room: LiveRoom): Boolean {
        var nowFollowed = false
        var updatedList = _followedRooms.value
        dataStore.edit { prefs ->
            val current = decodeList(prefs, KEY_FOLLOWED_ROOMS, roomListSerializer)
            val existingIndex = current.indexOfFirst { matchesSameRoom(it, room) }
            val next = if (existingIndex >= 0) {
                nowFollowed = false
                current.filterIndexed { index, _ -> index != existingIndex }
            } else {
                nowFollowed = true
                sortFollowedRooms(current + room.copy(isFollowed = true))
            }
            prefs[KEY_FOLLOWED_ROOMS] = encodeList(next, roomListSerializer)
            updatedList = next
        }
        _followedRooms.value = updatedList
        return nowFollowed
    }

    suspend fun togglePin(platform: Platform, roomId: String): Boolean {
        var nowPinned = false
        var updatedList = _followedRooms.value
        dataStore.edit { prefs ->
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
                updatedList = sorted
            } else {
                updatedList = current
            }
        }
        _followedRooms.value = updatedList
        return nowPinned
    }

    /**
     * Updates followed rooms with fresh status metadata while strictly preserving `isPinned`
     * and sorting: pinned first -> LIVE -> REPLAY -> OFFLINE.
     */
    suspend fun updateRefreshedRooms(freshList: List<LiveRoom>) {
        var updatedList = _followedRooms.value
        dataStore.edit { prefs ->
            val current = decodeList(prefs, KEY_FOLLOWED_ROOMS, roomListSerializer)
            val merged = if (current.isEmpty()) {
                deduplicateRooms(
                    freshList.map { it.copy(isFollowed = true) }
                )
            } else {
                current.map { saved ->
                    val fresh = freshList.firstOrNull { candidate -> matchesSameRoom(saved, candidate) }
                    if (fresh != null) {
                        fresh.copy(
                            roomId = saved.roomId,
                            isFollowed = true,
                            isPinned = saved.isPinned
                        )
                    } else {
                        saved.copy(isFollowed = true)
                    }
                }
            }
            val sorted = sortFollowedRooms(merged)
            prefs[KEY_FOLLOWED_ROOMS] = encodeList(sorted, roomListSerializer)
            updatedList = sorted
        }
        _followedRooms.value = updatedList
    }

    fun isFavoriteCategory(category: LiveCategory): Boolean {
        return _favoriteCategories.value.any { it.uniqueKey == category.uniqueKey }
    }

    suspend fun toggleFavoriteCategory(category: LiveCategory): Boolean {
        var nowFavorite = false
        var updatedList = _favoriteCategories.value
        dataStore.edit { prefs ->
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
            updatedList = next
        }
        _favoriteCategories.value = updatedList
        return nowFavorite
    }

    suspend fun recordWatch(room: LiveRoom) {
        var updatedList = _watchHistory.value
        dataStore.edit { prefs ->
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
            updatedList = next
        }
        _watchHistory.value = updatedList
    }

    suspend fun clearHistory() {
        dataStore.edit { prefs ->
            prefs.remove(KEY_WATCH_HISTORY)
        }
        _watchHistory.value = emptyList()
    }

    suspend fun addSearchQuery(q: String) {
        val trimmed = q.trim()
        if (trimmed.isEmpty()) return
        var updatedList = _searchHistory.value
        dataStore.edit { prefs ->
            val current = decodeList(prefs, KEY_SEARCH_HISTORY, stringListSerializer)
            val next = (listOf(trimmed) + current.filterNot { it == trimmed })
                .take(MAX_SEARCH_HISTORY)
            prefs[KEY_SEARCH_HISTORY] = encodeList(next, stringListSerializer)
            updatedList = next
        }
        _searchHistory.value = updatedList
    }

    suspend fun removeSearchQuery(q: String) {
        val trimmed = q.trim()
        var updatedList = _searchHistory.value
        dataStore.edit { prefs ->
            val current = decodeList(prefs, KEY_SEARCH_HISTORY, stringListSerializer)
            val next = current.filterNot { it == q || it == trimmed }
            prefs[KEY_SEARCH_HISTORY] = encodeList(next, stringListSerializer)
            updatedList = next
        }
        _searchHistory.value = updatedList
    }

    suspend fun clearSearchHistory() {
        dataStore.edit { prefs ->
            prefs.remove(KEY_SEARCH_HISTORY)
        }
        _searchHistory.value = emptyList()
    }

    suspend fun addRecording(item: RecordedVideoItem) {
        var updatedList = _recordings.value
        dataStore.edit { prefs ->
            val current = decodeList(prefs, KEY_RECORDINGS, recordingListSerializer)
            val next = listOf(item) + current.filterNot { it.id == item.id }
            prefs[KEY_RECORDINGS] = encodeList(next, recordingListSerializer)
            updatedList = next
        }
        _recordings.value = updatedList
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
                    val uri = Uri.parse(item.uriString)
                    if (uri != null) {
                        when (uri.scheme?.lowercase()) {
                            "file" -> uri.path?.takeIf { it.isNotBlank() }?.let { File(it).delete() }
                            "content" -> context.contentResolver?.delete(uri, null, null)
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }

        var updatedList = _recordings.value
        dataStore.edit { prefs ->
            val current = decodeList(prefs, KEY_RECORDINGS, recordingListSerializer)
            val next = current.filterNot { existing ->
                existing.id == item.id ||
                    (item.uriString.isNotBlank() && existing.uriString == item.uriString)
            }
            prefs[KEY_RECORDINGS] = encodeList(next, recordingListSerializer)
            updatedList = next
        }
        _recordings.value = updatedList
    }

    internal suspend fun restoreLibrarySnapshot(
        followed: List<LiveRoom>,
        categories: List<LiveCategory>,
        history: List<LiveRoom>,
        searches: List<String>? = null,
        merge: Boolean = false
    ): Int {
        var nextFollowed = emptyList<LiveRoom>()
        var nextCategories = emptyList<LiveCategory>()
        var nextHistory = emptyList<LiveRoom>()
        var nextSearches: List<String>? = null

        dataStore.edit { prefs ->
            val baseFollowed = if (merge) decodeList(prefs, KEY_FOLLOWED_ROOMS, roomListSerializer) else emptyList()
            val baseCategories = if (merge) decodeList(prefs, KEY_FAVORITE_CATEGORIES, categoryListSerializer) else emptyList()
            val baseHistory = if (merge) decodeList(prefs, KEY_WATCH_HISTORY, roomListSerializer) else emptyList()

            nextFollowed = sortFollowedRooms(
                deduplicateRooms(
                    (followed.map { it.copy(isFollowed = true) } + baseFollowed.map { it.copy(isFollowed = true) })
                )
            )
            nextCategories = deduplicateCategories(categories + baseCategories)
            nextHistory = deduplicateRooms(history + baseHistory).take(MAX_WATCH_HISTORY)

            prefs[KEY_FOLLOWED_ROOMS] = encodeList(nextFollowed, roomListSerializer)
            prefs[KEY_FAVORITE_CATEGORIES] = encodeList(nextCategories, categoryListSerializer)
            prefs[KEY_WATCH_HISTORY] = encodeList(nextHistory, roomListSerializer)

            if (searches != null) {
                val baseSearches = if (merge) decodeList(prefs, KEY_SEARCH_HISTORY, stringListSerializer) else emptyList()
                val mergedSearches = (searches.map { it.trim() }.filter { it.isNotEmpty() } + baseSearches)
                    .distinct()
                    .take(MAX_SEARCH_HISTORY)
                prefs[KEY_SEARCH_HISTORY] = encodeList(mergedSearches, stringListSerializer)
                nextSearches = mergedSearches
            }
        }

        _followedRooms.value = nextFollowed
        _favoriteCategories.value = nextCategories
        _watchHistory.value = nextHistory
        if (nextSearches != null) {
            _searchHistory.value = nextSearches
        }

        return nextFollowed.size + nextCategories.size + nextHistory.size
    }

    private fun applyPreferencesSnapshot(prefs: Preferences) {
        _followedRooms.value = sortFollowedRooms(
            decodeList(prefs, KEY_FOLLOWED_ROOMS, roomListSerializer)
        )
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
        private val KEY_FAVORITE_CATEGORIES = stringPreferencesKey("favorite_categories_json")
        private val KEY_WATCH_HISTORY = stringPreferencesKey("watch_history_json")
        private val KEY_SEARCH_HISTORY = stringPreferencesKey("search_history_json")
        private val KEY_RECORDINGS = stringPreferencesKey("recorded_videos_json")

        private val roomListSerializer = ListSerializer(LiveRoom.serializer())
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

        private fun deduplicateRooms(rooms: List<LiveRoom>): List<LiveRoom> {
            val result = ArrayList<LiveRoom>(rooms.size)
            for (candidate in rooms) {
                if (result.none { matchesSameRoom(it, candidate) }) {
                    result.add(candidate)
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
