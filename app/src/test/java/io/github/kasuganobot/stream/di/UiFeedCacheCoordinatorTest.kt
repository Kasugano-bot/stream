package io.github.kasuganobot.stream.di

import io.github.kasuganobot.stream.core.model.LiveCategory
import io.github.kasuganobot.stream.core.model.LiveCategoryGroup
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.Platform
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class UiFeedCacheCoordinatorTest {

    private fun sampleRoom(platform: Platform, roomId: String): LiveRoom = LiveRoom(
        platform = platform,
        roomId = roomId,
        title = "${platform.shortName} #$roomId",
        streamerName = "Streamer $roomId"
    )

    @Test
    fun `explorePage1Cache deduplicates in-flight loads caches for 90s re-annotates follow state and invalidates on cookie or trim`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val coordinator = UiFeedCacheCoordinator(
            scope = backgroundScope,
            ioDispatcher = dispatcher,
            clockMs = { testScheduler.currentTime }
        )

        val douyinCalls = AtomicInteger(0)
        val aggregatedCalls = AtomicInteger(0)
        val followedIds = HashSet<String>()
        val annotator: (List<LiveRoom>) -> List<LiveRoom> = { list ->
            list.map { it.copy(isFollowed = it.roomId in followedIds) }
        }

        // 1. Concurrent page-1 loads coalesce onto a single network download
        val c1 = async {
            coordinator.loadExploreRooms(Platform.DOUYIN, page = 1, forceRefresh = false, annotator = annotator) {
                douyinCalls.incrementAndGet()
                delay(200L)
                Result.success(listOf(sampleRoom(Platform.DOUYIN, "1001")))
            }
        }
        val c2 = async {
            coordinator.loadExploreRooms(Platform.DOUYIN, page = 1, forceRefresh = false, annotator = annotator) {
                douyinCalls.incrementAndGet()
                delay(200L)
                Result.success(listOf(sampleRoom(Platform.DOUYIN, "1001")))
            }
        }
        advanceTimeBy(200L)
        runCurrent()
        assertFalse(c1.await().getOrThrow().single().isFollowed)
        assertFalse(c2.await().getOrThrow().single().isFollowed)
        assertEquals(1, douyinCalls.get())

        // 2. Navigating into a room, following the streamer, and pressing Back 5s later hits cache with 0 network calls
        //    AND reflects updated follow state immediately!
        followedIds.add("1001")
        advanceTimeBy(5_000L)
        val cachedHit = coordinator.loadExploreRooms(Platform.DOUYIN, page = 1, forceRefresh = false, annotator = annotator) {
            douyinCalls.incrementAndGet()
            Result.success(listOf(sampleRoom(Platform.DOUYIN, "1001")))
        }
        assertEquals(1, douyinCalls.get())
        assertTrue(cachedHit.getOrThrow().single().isFollowed)

        // 3. Explicit pull-to-refresh (forceRefresh = true) bypasses cache and refreshes TTL
        val forced = coordinator.loadExploreRooms(Platform.DOUYIN, page = 1, forceRefresh = true, annotator = annotator) {
            douyinCalls.incrementAndGet()
            Result.success(listOf(sampleRoom(Platform.DOUYIN, "1001"), sampleRoom(Platform.DOUYIN, "1002")))
        }
        assertEquals(2, douyinCalls.get())
        assertEquals(2, forced.getOrThrow().size)

        // 4. Populate aggregated (null) cache, then invalidatePlatform(DOUYIN) -> evicts DOUYIN and aggregated null,
        //    leaving BILIBILI untouched
        val biliCalls = AtomicInteger(0)
        coordinator.loadExploreRooms(null, page = 1, forceRefresh = false, annotator = annotator) {
            aggregatedCalls.incrementAndGet()
            Result.success(listOf(sampleRoom(Platform.DOUYIN, "1001")))
        }
        coordinator.loadExploreRooms(Platform.BILIBILI, page = 1, forceRefresh = false, annotator = annotator) {
            biliCalls.incrementAndGet()
            Result.success(listOf(sampleRoom(Platform.BILIBILI, "7734200")))
        }
        assertEquals(1, aggregatedCalls.get())
        assertEquals(1, biliCalls.get())

        coordinator.invalidatePlatform(Platform.DOUYIN)

        coordinator.loadExploreRooms(Platform.BILIBILI, page = 1, forceRefresh = false, annotator = annotator) {
            biliCalls.incrementAndGet()
            Result.success(listOf(sampleRoom(Platform.BILIBILI, "7734200")))
        }
        assertEquals(1, biliCalls.get()) // still cached!

        coordinator.loadExploreRooms(Platform.DOUYIN, page = 1, forceRefresh = false, annotator = annotator) {
            douyinCalls.incrementAndGet()
            Result.success(listOf(sampleRoom(Platform.DOUYIN, "1001")))
        }
        coordinator.loadExploreRooms(null, page = 1, forceRefresh = false, annotator = annotator) {
            aggregatedCalls.incrementAndGet()
            Result.success(listOf(sampleRoom(Platform.DOUYIN, "1001")))
        }
        assertEquals(3, douyinCalls.get())
        assertEquals(2, aggregatedCalls.get())

        // 5. clearAll() (onTrimMemory) evicts everything immediately
        coordinator.clearAll()
        coordinator.loadExploreRooms(Platform.BILIBILI, page = 1, forceRefresh = false, annotator = annotator) {
            biliCalls.incrementAndGet()
            Result.success(listOf(sampleRoom(Platform.BILIBILI, "7734200")))
        }
        assertEquals(2, biliCalls.get())
    }

    @Test
    fun `categoryRoomsPage1Cache enforces 16-entry LRU bound and categoriesCache respects 10m TTL`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val coordinator = UiFeedCacheCoordinator(
            scope = backgroundScope,
            ioDispatcher = dispatcher,
            clockMs = { testScheduler.currentTime }
        )

        var catGroupFetches = 0
        val group = LiveCategoryGroup(
            platform = Platform.HUYA,
            id = "g1",
            name = "网游竞技",
            children = emptyList()
        )
        coordinator.loadCategories(Platform.HUYA, forceRefresh = false) {
            catGroupFetches += 1
            Result.success(listOf(group))
        }
        advanceTimeBy(599_000L)
        coordinator.loadCategories(Platform.HUYA, forceRefresh = false) {
            catGroupFetches += 1
            Result.success(listOf(group))
        }
        assertEquals(1, catGroupFetches)

        advanceTimeBy(2_000L) // > 600,000 ms TTL
        coordinator.loadCategories(Platform.HUYA, forceRefresh = false) {
            catGroupFetches += 1
            Result.success(listOf(group))
        }
        assertEquals(2, catGroupFetches)

        // Populate 16 distinct categories (c0..c15), touch c0 so c1 becomes LRU, then insert c16 -> c1 evicted, c0 retained!
        val fetchesPerCat = HashMap<Int, Int>()
        fun cat(idx: Int) = LiveCategory(
            platform = Platform.HUYA,
            id = "c$idx",
            parentId = "g1",
            name = "Cat $idx"
        )
        for (i in 0 until 16) {
            coordinator.loadCategoryRooms(cat(i), page = 1, forceRefresh = false, annotator = { it }) {
                fetchesPerCat[i] = (fetchesPerCat[i] ?: 0) + 1
                Result.success(listOf(sampleRoom(Platform.HUYA, "r$i")))
            }
        }
        // Touch c0 to make it MRU
        coordinator.loadCategoryRooms(cat(0), page = 1, forceRefresh = false, annotator = { it }) {
            fetchesPerCat[0] = (fetchesPerCat[0] ?: 0) + 1
            Result.success(listOf(sampleRoom(Platform.HUYA, "r0")))
        }
        assertEquals(1, fetchesPerCat[0])

        // Insert 17th category (c16) -> evicts LRU c1
        coordinator.loadCategoryRooms(cat(16), page = 1, forceRefresh = false, annotator = { it }) {
            fetchesPerCat[16] = (fetchesPerCat[16] ?: 0) + 1
            Result.success(listOf(sampleRoom(Platform.HUYA, "r16")))
        }

        // c0 is still cached (fetches stays 1), while c1 was evicted (fetches becomes 2)
        coordinator.loadCategoryRooms(cat(0), page = 1, forceRefresh = false, annotator = { it }) {
            fetchesPerCat[0] = (fetchesPerCat[0] ?: 0) + 1
            Result.success(listOf(sampleRoom(Platform.HUYA, "r0")))
        }
        coordinator.loadCategoryRooms(cat(1), page = 1, forceRefresh = false, annotator = { it }) {
            fetchesPerCat[1] = (fetchesPerCat[1] ?: 0) + 1
            Result.success(listOf(sampleRoom(Platform.HUYA, "r1")))
        }
        assertEquals(1, fetchesPerCat[0])
        assertEquals(2, fetchesPerCat[1])
    }

    @Test
    fun `refreshFollowedRooms coalesces concurrent sweeps skips auto refresh within 25s and deduplicates silent update checks`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val coordinator = UiFeedCacheCoordinator(
            scope = backgroundScope,
            ioDispatcher = dispatcher,
            clockMs = { testScheduler.currentTime }
        )

        advanceTimeBy(1_000L)
        val followed = listOf(sampleRoom(Platform.DOUYU, "2561707").copy(isFollowed = true))
        val networkSweeps = AtomicInteger(0)

        // 1. Two concurrent callers coalesce onto 1 network sweep
        val r1 = async {
            coordinator.refreshFollowedRooms(force = false, currentFollowedProvider = { followed }) {
                networkSweeps.incrementAndGet()
                delay(300L)
                Result.success(followed)
            }
        }
        val r2 = async {
            coordinator.refreshFollowedRooms(force = true, currentFollowedProvider = { followed }) {
                networkSweeps.incrementAndGet()
                delay(300L)
                Result.success(followed)
            }
        }
        advanceTimeBy(300L)
        runCurrent()
        assertEquals(1, r1.await().getOrThrow().size)
        assertEquals(1, r2.await().getOrThrow().size)
        assertEquals(1, networkSweeps.get())

        // 2. Exiting a live room 5s later triggers automatic refresh (force = false) -> skipped (< 25,000 ms)!
        advanceTimeBy(5_000L)
        coordinator.refreshFollowedRooms(force = false, currentFollowedProvider = { followed }) {
            networkSweeps.incrementAndGet()
            Result.success(followed)
        }
        assertEquals(1, networkSweeps.get())

        // 3. Explicit user pull-to-refresh (force = true) runs immediately even within 25s
        coordinator.refreshFollowedRooms(force = true, currentFollowedProvider = { followed }) {
            networkSweeps.incrementAndGet()
            Result.success(followed)
        }
        assertEquals(2, networkSweeps.get())

        // 4. After >= 25,000 ms elapses, automatic refresh runs again
        advanceTimeBy(25_000L)
        coordinator.refreshFollowedRooms(force = false, currentFollowedProvider = { followed }) {
            networkSweeps.incrementAndGet()
            Result.success(followed)
        }
        assertEquals(3, networkSweeps.get())

        // 5. Silent startup update check deduplicates same (repo, token) within 60s
        assertTrue(coordinator.tryAcquireSilentUpdateCheckSlot("kasuganobot/PureStream#"))
        advanceTimeBy(10_000L)
        assertFalse(coordinator.tryAcquireSilentUpdateCheckSlot("kasuganobot/PureStream#"))
        assertTrue(coordinator.tryAcquireSilentUpdateCheckSlot("kasuganobot/PureStream#ghp_newtoken"))
        advanceTimeBy(60_000L)
        assertTrue(coordinator.tryAcquireSilentUpdateCheckSlot("kasuganobot/PureStream#ghp_newtoken"))
    }

    @Test
    fun `invalidatePlatform evicts in-flight aggregated null explore Deferred and blocks stale epoch overwrite`() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val coordinator = UiFeedCacheCoordinator(
            scope = backgroundScope,
            ioDispatcher = testDispatcher,
            clockMs = { testScheduler.currentTime + 1_000L }
        )

        val preLoginRoom = LiveRoom(platform = Platform.DOUYIN, roomId = "pre", title = "PreLogin", streamerName = "Pre")
        val postLoginRoom = LiveRoom(platform = Platform.DOUYIN, roomId = "post", title = "PostLogin", streamerName = "Post")
        val fetchCalls = java.util.concurrent.atomic.AtomicInteger(0)

        val inFlightPreLogin = async {
            coordinator.loadExploreRooms(
                platform = null,
                page = 1,
                forceRefresh = false,
                annotator = { it }
            ) {
                fetchCalls.incrementAndGet()
                delay(500L)
                Result.success(listOf(preLoginRoom))
            }
        }
        advanceTimeBy(100L)
        runCurrent()
        assertEquals(1, fetchCalls.get())

        // User logs into Douyin while aggregated (platform = null) explore fetch is still in flight
        coordinator.invalidatePlatform(Platform.DOUYIN)

        // Immediate post-login loadExploreRooms(platform = null) must NOT coalesce onto pre-login Deferred
        val postLoginFetch = async {
            coordinator.loadExploreRooms(
                platform = null,
                page = 1,
                forceRefresh = false,
                annotator = { it }
            ) {
                fetchCalls.incrementAndGet()
                delay(200L)
                Result.success(listOf(postLoginRoom))
            }
        }
        advanceTimeBy(200L)
        runCurrent()
        assertEquals("post", postLoginFetch.await().getOrThrow().single().roomId)
        assertEquals(2, fetchCalls.get())

        // Let the slower pre-login aggregated fetch finish — its stale epoch must NOT overwrite postLoginRoom!
        advanceTimeBy(300L)
        runCurrent()
        inFlightPreLogin.await()

        val cachedAfterBoth = coordinator.loadExploreRooms(
            platform = null,
            page = 1,
            forceRefresh = false,
            annotator = { it }
        ) {
            fetchCalls.incrementAndGet()
            Result.success(emptyList())
        }
        assertEquals("post", cachedAfterBoth.getOrThrow().single().roomId)
        assertEquals(2, fetchCalls.get())
    }

    @Test
    fun `cancelNonCriticalInFlightRefreshes aborts in-flight sockets without advancing followed refresh cooldown`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val coordinator = UiFeedCacheCoordinator(
            scope = backgroundScope,
            ioDispatcher = dispatcher,
            clockMs = { testScheduler.currentTime + 1_000L }
        )

        val saved = listOf(sampleRoom(Platform.HUYA, "60066").copy(isFollowed = true))
        val followedCancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val exploreCancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val followedAttempts = AtomicInteger(0)

        val followedJob = async {
            coordinator.refreshFollowedRooms(force = false, currentFollowedProvider = { saved }) {
                followedAttempts.incrementAndGet()
                try {
                    delay(10_000L)
                    Result.success(saved)
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    followedCancelled.set(true)
                    throw ce
                }
            }
        }
        val exploreJob = async {
            coordinator.loadExploreRooms(Platform.DOUYIN, page = 1, forceRefresh = false, annotator = { it }) {
                try {
                    delay(10_000L)
                    Result.success(listOf(sampleRoom(Platform.DOUYIN, "1")))
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    exploreCancelled.set(true)
                    throw ce
                }
            }
        }

        advanceTimeBy(500L)
        runCurrent()
        assertEquals(1, followedAttempts.get())

        // App enters background -> cancels both in-flight network sweeps immediately!
        coordinator.cancelNonCriticalInFlightRefreshes()
        runCurrent()

        assertTrue("In-flight followed refresh must be cancelled on background", followedCancelled.get())
        assertTrue("In-flight explore refresh must be cancelled on background", exploreCancelled.get())
        // Callers settle cleanly (UI refresh spinners don't hang)
        assertEquals(saved, followedJob.await().getOrThrow())
        assertTrue(exploreJob.await().isFailure)
        assertEquals(
            "Aborted followed refresh must NOT advance cooldown timestamp",
            0L,
            coordinator.lastFollowedRefreshCompletedAtMs
        )

        // Returning to foreground immediately runs a fresh auto-refresh (not skipped by 25s cooldown!)
        val afterReturn = coordinator.refreshFollowedRooms(force = false, currentFollowedProvider = { saved }) {
            followedAttempts.incrementAndGet()
            Result.success(saved)
        }
        assertTrue(afterReturn.isSuccess)
        assertEquals(2, followedAttempts.get())
        assertTrue(coordinator.lastFollowedRefreshCompletedAtMs > 0L)
    }
}
