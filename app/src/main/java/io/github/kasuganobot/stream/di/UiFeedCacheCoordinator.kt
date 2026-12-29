package io.github.kasuganobot.stream.di

import io.github.kasuganobot.stream.core.model.LiveCategory
import io.github.kasuganobot.stream.core.model.LiveCategoryGroup
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.platform.RoomPageResult
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

private class FeedHidden : CancellationException("Feed is no longer visible")
private class FeedInterrupted(cause: FeedHidden) : IOException("列表暂不可见", cause)

private fun interruptedLoad(message: String, cause: CancellationException): IOException =
    if (cause is FeedHidden) FeedInterrupted(cause) else IOException(message, cause)

/** Only a still-mounted screen gets to retry. Real network failures go straight to its retry UI. */
internal suspend fun <T> loadVisibleFeed(
    visible: Flow<Boolean>,
    load: suspend () -> Result<T>
): Result<T> {
    while (true) {
        visible.first { it }
        val result = load()
        if (result.exceptionOrNull() !is FeedInterrupted) return result
        // Room entry invalidates the feed before publishing the room on the main dispatcher.
        yield()
    }
}

/**
 * Bounded, thread-safe in-memory feed & category TTL caches with single-flight [Deferred] coalescing,
 * `onTrimMemory` / cookie-change invalidation, and automatic followed-rooms refresh throttling.
 */
internal class UiFeedCacheCoordinator(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long
) {
    private data class TimedEntry<T>(
        val value: T,
        val cachedAtMs: Long
    )

    private val cacheLock = Any()
    // Cache eviction, forced refresh and account changes can replace the per-key reference
    // while an older caller still needs its result. Keep cancellation handles until completion.
    private val pendingFeedJobs = HashSet<Deferred<*>>()

    private fun trackLocked(job: Deferred<*>) {
        pendingFeedJobs.add(job)
        job.invokeOnCompletion {
            synchronized(cacheLock) { pendingFeedJobs.remove(job) }
        }
    }

    private var globalEpoch: Long = 0L
    private var anyPlatformEpoch: Long = 0L
    private val platformEpochs = HashMap<Platform, Long>()
    private var fetchSeq: Long = 0L

    private class ExploreFetch(
        val result: Deferred<Result<RoomPageResult>>,
        val preview: MutableStateFlow<List<LiveRoom>>
    )

    private val explorePage1Cache = HashMap<Platform?, TimedEntry<RoomPageResult>>()
    private val inFlightExplorePage1 = HashMap<Platform?, ExploreFetch>()
    private val latestExploreSeq = HashMap<Platform?, Long>()

    private val categoriesCache = HashMap<Platform, TimedEntry<List<LiveCategoryGroup>>>()
    private val inFlightCategories = HashMap<Platform, Deferred<Result<List<LiveCategoryGroup>>>>()
    private val latestCategoriesSeq = HashMap<Platform, Long>()

    private val categoryRoomsPage1Cache = object : LinkedHashMap<Pair<Platform, String>, TimedEntry<RoomPageResult>>(
        16,
        0.75f,
        true
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<Pair<Platform, String>, TimedEntry<RoomPageResult>>?
        ): Boolean = size > RealStreamUiBridge.MAX_CATEGORY_ROOMS_CACHE_ENTRIES
    }
    private val inFlightCategoryRoomsPage1 =
        HashMap<Pair<Platform, String>, Deferred<Result<RoomPageResult>>>()
    private val latestCategoryRoomsSeq = HashMap<Pair<Platform, String>, Long>()

    private val followedRefreshLock = Any()
    private var inFlightFollowedRefresh: Deferred<Result<List<LiveRoom>>>? = null

    @Volatile
    var lastFollowedRefreshCompletedAtMs: Long = 0L
        private set

    private val silentUpdateLock = Any()
    private var lastSilentUpdateKey: String = ""
    private var lastSilentUpdateAtMs: Long = 0L

    private fun currentEpochFor(platform: Platform?): Pair<Long, Long> {
        val g = globalEpoch
        val p = if (platform != null) (platformEpochs[platform] ?: 0L) else anyPlatformEpoch
        return g to p
    }

    private fun isSameEpoch(platform: Platform?, snapshot: Pair<Long, Long>): Boolean {
        if (globalEpoch != snapshot.first) return false
        val currentPlatformEpoch =
            if (platform != null) (platformEpochs[platform] ?: 0L) else anyPlatformEpoch
        return currentPlatformEpoch == snapshot.second
    }

    // Leaving the feed must cancel jobs before losing their handles. Memory trims alone
    // still let callers finish loading what is visible on screen.
    fun clearAll(cancelInFlight: Boolean = false) {
        val toCancel = if (cancelInFlight) ArrayList<Deferred<*>>() else null
        synchronized(cacheLock) {
            toCancel?.addAll(pendingFeedJobs)
            globalEpoch += 1L
            anyPlatformEpoch += 1L
            explorePage1Cache.clear()
            inFlightExplorePage1.clear()
            latestExploreSeq.clear()
            categoriesCache.clear()
            inFlightCategories.clear()
            latestCategoriesSeq.clear()
            categoryRoomsPage1Cache.clear()
            inFlightCategoryRoomsPage1.clear()
            latestCategoryRoomsSeq.clear()
        }
        if (toCancel != null) {
            synchronized(followedRefreshLock) {
                inFlightFollowedRefresh?.let { toCancel.add(it) }
                inFlightFollowedRefresh = null
            }
            // Completion handlers may acquire these same locks.
            for (job in toCancel) job.cancel(FeedHidden())
        }
    }

    fun invalidatePlatform(platform: Platform) {
        synchronized(cacheLock) {
            platformEpochs[platform] = (platformEpochs[platform] ?: 0L) + 1L
            anyPlatformEpoch += 1L
            explorePage1Cache.remove(platform)
            explorePage1Cache.remove(null)
            inFlightExplorePage1.remove(platform)
            inFlightExplorePage1.remove(null)
            latestExploreSeq.remove(platform)
            latestExploreSeq.remove(null)
            categoriesCache.remove(platform)
            inFlightCategories.remove(platform)
            latestCategoriesSeq.remove(platform)
            val iter = categoryRoomsPage1Cache.entries.iterator()
            while (iter.hasNext()) {
                if (iter.next().key.first == platform) {
                    iter.remove()
                }
            }
            val inFlightIter = inFlightCategoryRoomsPage1.entries.iterator()
            while (inFlightIter.hasNext()) {
                if (inFlightIter.next().key.first == platform) {
                    inFlightIter.remove()
                }
            }
            val seqIter = latestCategoryRoomsSeq.entries.iterator()
            while (seqIter.hasNext()) {
                if (seqIter.next().key.first == platform) {
                    seqIter.remove()
                }
            }
        }
    }

    // An append belongs to its screen. Cancel it with the caller on navigation,
    // or restart it through loadVisibleFeed if the same screen becomes visible again.
    private suspend fun appendPage(
        annotator: (List<LiveRoom>) -> List<LiveRoom>,
        fetcher: suspend () -> Result<RoomPageResult>
    ): Result<RoomPageResult> = coroutineScope {
        val child = async(ioDispatcher, start = CoroutineStart.LAZY) {
            fetcher().map { page -> page.copy(rooms = annotator(page.rooms)) }
        }
        synchronized(cacheLock) { trackLocked(child) }
        try {
            child.await()
        } catch (ce: CancellationException) {
            currentCoroutineContext().ensureActive()
            Result.failure(interruptedLoad("已取消后续列表加载", ce))
        }
    }

    /**
     * Each caller subscribes in its own scope. The shared IO job retains neither the UI callback
     * nor a caller-specific follow state. Late subscribers get the latest preview immediately.
     */
    private suspend fun observeExplore(
        preview: MutableStateFlow<List<LiveRoom>>,
        annotator: (List<LiveRoom>) -> List<LiveRoom>,
        onPreview: ((List<LiveRoom>) -> Unit)?,
        load: suspend () -> Result<RoomPageResult>
    ): Result<RoomPageResult> = coroutineScope {
        val observer = onPreview?.let { show ->
            launch(start = CoroutineStart.UNDISPATCHED) {
                preview.collect { rooms ->
                    if (rooms.isNotEmpty()) show(annotator(rooms))
                }
            }
        }
        try {
            load()
        } finally {
            observer?.cancel()
        }
    }.also { result ->
        // A mounted screen can be shown again before the replacement request delivers any rows.
        if (result.exceptionOrNull() is FeedInterrupted && preview.value.isNotEmpty()) {
            onPreview?.invoke(emptyList())
        }
    }

    suspend fun loadExploreRoomPage(
        platform: Platform?,
        page: Int,
        forceRefresh: Boolean,
        annotator: (List<LiveRoom>) -> List<LiveRoom>,
        onPreview: ((List<LiveRoom>) -> Unit)? = null,
        fetcher: suspend ((List<LiveRoom>) -> Unit) -> Result<RoomPageResult>
    ): Result<RoomPageResult> {
        if (page != 1) {
            val preview = MutableStateFlow<List<LiveRoom>>(emptyList())
            return observeExplore(preview, annotator, onPreview) {
                appendPage(annotator) { fetcher { preview.value = it } }
            }
        }

        val fetch = synchronized(cacheLock) {
            val now = clockMs()
            if (!forceRefresh) {
                val cached = explorePage1Cache[platform]
                if (cached != null && (now - cached.cachedAtMs) in 0 until RealStreamUiBridge.EXPLORE_CACHE_TTL_MS) {
                    return Result.success(cached.value.copy(rooms = annotator(cached.value.rooms)))
                }
                val existing = inFlightExplorePage1[platform]
                if (existing != null && existing.result.isActive) {
                    existing
                } else {
                    startExplorePage1FetchLocked(platform, fetcher)
                }
            } else {
                startExplorePage1FetchLocked(platform, fetcher)
            }
        }

        return observeExplore(fetch.preview, annotator, onPreview) {
            try {
                fetch.result.await().map { pageResult ->
                    pageResult.copy(rooms = annotator(pageResult.rooms))
                }
            } catch (ce: CancellationException) {
                currentCoroutineContext().ensureActive()
                Result.failure(interruptedLoad("已取消列表加载", ce))
            }
        }
    }

    suspend fun loadExploreRooms(
        platform: Platform?,
        page: Int,
        forceRefresh: Boolean,
        annotator: (List<LiveRoom>) -> List<LiveRoom>,
        fetcher: suspend () -> Result<List<LiveRoom>>
    ): Result<List<LiveRoom>> = loadExploreRoomPage(
        platform = platform,
        page = page,
        forceRefresh = forceRefresh,
        annotator = annotator
    ) {
        fetcher().map { RoomPageResult(rooms = it, hasMore = null) }
    }.map { it.rooms }

    private fun startExplorePage1FetchLocked(
        platform: Platform?,
        fetcher: suspend ((List<LiveRoom>) -> Unit) -> Result<RoomPageResult>
    ): ExploreFetch {
        val epochSnapshot = currentEpochFor(platform)
        val seq = ++fetchSeq
        latestExploreSeq[platform] = seq
        val preview = MutableStateFlow<List<LiveRoom>>(emptyList())
        lateinit var created: ExploreFetch
        val job = scope.async(ioDispatcher, start = CoroutineStart.LAZY) {
            try {
                val res = try {
                    fetcher { preview.value = it }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    Result.failure(e)
                }
                if (res.isSuccess) {
                    val pageResult = res.getOrNull() ?: RoomPageResult(emptyList(), hasMore = null)
                    synchronized(cacheLock) {
                        if (isSameEpoch(platform, epochSnapshot) && latestExploreSeq[platform] == seq) {
                            explorePage1Cache[platform] = TimedEntry(pageResult, clockMs())
                        }
                    }
                }
                res
            } finally {
                synchronized(cacheLock) {
                    if (inFlightExplorePage1[platform] === created) {
                        inFlightExplorePage1.remove(platform)
                        latestExploreSeq.remove(platform)
                    }
                }
            }
        }
        created = ExploreFetch(job, preview)
        inFlightExplorePage1[platform] = created
        trackLocked(job)
        job.start()
        return created
    }

    suspend fun loadCategories(
        platform: Platform,
        forceRefresh: Boolean,
        fetcher: suspend () -> Result<List<LiveCategoryGroup>>
    ): Result<List<LiveCategoryGroup>> {
        val deferred: Deferred<Result<List<LiveCategoryGroup>>> = synchronized(cacheLock) {
            val now = clockMs()
            if (!forceRefresh) {
                val cached = categoriesCache[platform]
                if (cached != null && (now - cached.cachedAtMs) in 0 until RealStreamUiBridge.CATEGORIES_CACHE_TTL_MS) {
                    return Result.success(cached.value)
                }
                val existing = inFlightCategories[platform]
                if (existing != null && existing.isActive) {
                    existing
                } else {
                    startCategoriesFetchLocked(platform, fetcher)
                }
            } else {
                startCategoriesFetchLocked(platform, fetcher)
            }
        }
        return try {
            deferred.await()
        } catch (ce: CancellationException) {
            currentCoroutineContext().ensureActive()
            Result.failure(interruptedLoad("已取消分区加载", ce))
        }
    }

    private fun startCategoriesFetchLocked(
        platform: Platform,
        fetcher: suspend () -> Result<List<LiveCategoryGroup>>
    ): Deferred<Result<List<LiveCategoryGroup>>> {
        val epochSnapshot = currentEpochFor(platform)
        val seq = ++fetchSeq
        latestCategoriesSeq[platform] = seq
        lateinit var created: Deferred<Result<List<LiveCategoryGroup>>>
        created = scope.async(ioDispatcher, start = CoroutineStart.LAZY) {
            try {
                val res = try {
                    fetcher()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    Result.failure(e)
                }
                if (res.isSuccess) {
                    val groups = res.getOrNull().orEmpty()
                    synchronized(cacheLock) {
                        if (isSameEpoch(platform, epochSnapshot) && latestCategoriesSeq[platform] == seq) {
                            categoriesCache[platform] = TimedEntry(groups, clockMs())
                        }
                    }
                }
                res
            } finally {
                synchronized(cacheLock) {
                    if (inFlightCategories[platform] === created) {
                        inFlightCategories.remove(platform)
                        latestCategoriesSeq.remove(platform)
                    }
                }
            }
        }
        inFlightCategories[platform] = created
        trackLocked(created)
        created.start()
        return created
    }

    suspend fun loadCategoryRoomPage(
        category: LiveCategory,
        page: Int,
        forceRefresh: Boolean,
        annotator: (List<LiveRoom>) -> List<LiveRoom>,
        fetcher: suspend () -> Result<RoomPageResult>
    ): Result<RoomPageResult> {
        if (page != 1) return appendPage(annotator, fetcher)

        val key = category.platform to category.uniqueKey
        val deferred: Deferred<Result<RoomPageResult>> = synchronized(cacheLock) {
            val now = clockMs()
            if (!forceRefresh) {
                val cached = categoryRoomsPage1Cache[key]
                if (cached != null && (now - cached.cachedAtMs) in 0 until RealStreamUiBridge.EXPLORE_CACHE_TTL_MS) {
                    return Result.success(cached.value.copy(rooms = annotator(cached.value.rooms)))
                }
                val existing = inFlightCategoryRoomsPage1[key]
                if (existing != null && existing.isActive) {
                    existing
                } else {
                    startCategoryRoomsPage1FetchLocked(key, fetcher)
                }
            } else {
                startCategoryRoomsPage1FetchLocked(key, fetcher)
            }
        }
        return try {
            deferred.await().map { pageResult ->
                pageResult.copy(rooms = annotator(pageResult.rooms))
            }
        } catch (ce: CancellationException) {
            currentCoroutineContext().ensureActive()
            Result.failure(interruptedLoad("已取消分区房间加载", ce))
        }
    }

    suspend fun loadCategoryRooms(
        category: LiveCategory,
        page: Int,
        forceRefresh: Boolean,
        annotator: (List<LiveRoom>) -> List<LiveRoom>,
        fetcher: suspend () -> Result<List<LiveRoom>>
    ): Result<List<LiveRoom>> = loadCategoryRoomPage(
        category = category,
        page = page,
        forceRefresh = forceRefresh,
        annotator = annotator
    ) {
        fetcher().map { RoomPageResult(rooms = it, hasMore = null) }
    }.map { it.rooms }

    private fun startCategoryRoomsPage1FetchLocked(
        key: Pair<Platform, String>,
        fetcher: suspend () -> Result<RoomPageResult>
    ): Deferred<Result<RoomPageResult>> {
        val epochSnapshot = currentEpochFor(key.first)
        val seq = ++fetchSeq
        latestCategoryRoomsSeq[key] = seq
        var created: Deferred<Result<RoomPageResult>>? = null
        val job = scope.async(ioDispatcher) {
            try {
                val res = try {
                    fetcher()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    Result.failure(e)
                }
                if (res.isSuccess) {
                    val pageResult = res.getOrNull() ?: RoomPageResult(emptyList(), hasMore = null)
                    synchronized(cacheLock) {
                        if (isSameEpoch(key.first, epochSnapshot) && latestCategoryRoomsSeq[key] == seq) {
                            categoryRoomsPage1Cache[key] = TimedEntry(pageResult, clockMs())
                        }
                    }
                }
                res
            } finally {
                synchronized(cacheLock) {
                    val self = created
                    if (self != null && inFlightCategoryRoomsPage1[key] === self) {
                        inFlightCategoryRoomsPage1.remove(key)
                        latestCategoryRoomsSeq.remove(key)
                    }
                }
            }
        }
        created = job
        trackLocked(job)
        if (job.isActive) {
            inFlightCategoryRoomsPage1[key] = job
        } else if (latestCategoryRoomsSeq[key] == seq) {
            latestCategoryRoomsSeq.remove(key)
        }
        return job
    }

    fun markFollowedRefreshCompletedNow() {
        synchronized(followedRefreshLock) {
            lastFollowedRefreshCompletedAtMs = clockMs()
        }
    }

    suspend fun refreshFollowedRooms(
        force: Boolean,
        currentFollowedProvider: () -> List<LiveRoom>,
        fetcher: suspend () -> Result<List<LiveRoom>>
    ): Result<List<LiveRoom>> {
        val deferred: Deferred<Result<List<LiveRoom>>> = synchronized(followedRefreshLock) {
            val active = inFlightFollowedRefresh
            if (active != null && active.isActive) {
                active
            } else {
                val now = clockMs()
                val lastDone = lastFollowedRefreshCompletedAtMs
                if (!force &&
                    lastDone > 0L &&
                    (now - lastDone) in 0 until RealStreamUiBridge.MIN_AUTO_FOLLOWED_REFRESH_GAP_MS
                ) {
                    CompletableDeferred(Result.success(currentFollowedProvider()))
                } else {
                    lateinit var created: Deferred<Result<LiveRoomList>>
                    created = scope.async(ioDispatcher, start = CoroutineStart.LAZY) {
                        var completedNormally = false
                        try {
                            val res = try {
                                fetcher()
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (e: Exception) {
                                Result.failure(e)
                            }
                            completedNormally = true
                            res
                        } finally {
                            synchronized(followedRefreshLock) {
                                if (inFlightFollowedRefresh === created) {
                                    if (completedNormally) lastFollowedRefreshCompletedAtMs = clockMs()
                                    inFlightFollowedRefresh = null
                                }
                            }
                        }
                    }
                    inFlightFollowedRefresh = created
                    created.start()
                    created
                }
            }
        }
        return try {
            deferred.await()
        } catch (ce: CancellationException) {
            currentCoroutineContext().ensureActive()
            Result.success(currentFollowedProvider())
        }
    }

    fun tryAcquireSilentUpdateCheckSlot(repoAndTokenKey: String): Boolean =
        synchronized(silentUpdateLock) {
            val now = clockMs()
            if (repoAndTokenKey == lastSilentUpdateKey &&
                lastSilentUpdateAtMs > 0L &&
                (now - lastSilentUpdateAtMs) in 0 until RealStreamUiBridge.SILENT_UPDATE_CHECK_COOLDOWN_MS
            ) {
                false
            } else {
                lastSilentUpdateKey = repoAndTokenKey
                lastSilentUpdateAtMs = now
                true
            }
        }
}

private typealias LiveRoomList = List<LiveRoom>
