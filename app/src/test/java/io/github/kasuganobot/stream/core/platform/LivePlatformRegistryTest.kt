package io.github.kasuganobot.stream.core.platform

import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.LiveCategory
import io.github.kasuganobot.stream.core.model.LiveCategoryGroup
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlayableStream
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LivePlatformRegistryTest {

    private class FakePlatformExtractor(
        override val platform: Platform,
        private val onGetPopularRooms: suspend (Int) -> Result<List<LiveRoom>> = { Result.success(emptyList()) },
        private val onSearchRooms: suspend (String, Int) -> Result<List<LiveRoom>> = { _, _ -> Result.success(emptyList()) },
        private val onRefreshBatch: (suspend (List<LiveRoom>) -> Map<String, LiveRoom>?)? = null,
        private val onGetRoomDetail: suspend (String) -> Result<LiveRoom> = { Result.failure(UnsupportedOperationException()) }
    ) : LivePlatformExtractor {
        override suspend fun getPopularRooms(page: Int): Result<List<LiveRoom>> = onGetPopularRooms(page)
        override suspend fun getCategories(): Result<List<LiveCategoryGroup>> = Result.success(emptyList())
        override suspend fun getCategoryRooms(category: LiveCategory, page: Int): Result<List<LiveRoom>> =
            Result.success(emptyList())
        override suspend fun searchRooms(keyword: String, page: Int): Result<List<LiveRoom>> =
            onSearchRooms(keyword, page)
        override suspend fun getRoomDetail(roomId: String): Result<LiveRoom> = onGetRoomDetail(roomId)
        override suspend fun refreshRoomsStatusBatch(rooms: List<LiveRoom>): Map<String, LiveRoom>? =
            onRefreshBatch?.invoke(rooms)
        override suspend fun resolvePlayableStream(
            roomId: String,
            preferredQualityId: String?,
            preferredLineId: String?
        ): Result<PlayableStream> = Result.failure(UnsupportedOperationException())

        override fun createDanmakuClient(room: LiveRoom): DanmakuClient = object : DanmakuClient {
            override val events: Flow<DanmakuEvent> = emptyFlow()
            override fun connect() {}
            override fun disconnect() {}
        }
    }

    private fun sampleRoom(
        platform: Platform,
        roomId: String,
        title: String = "Initial Title",
        coverUrl: String = "https://cdn.example.com/cover.jpg",
        status: LiveStatus = LiveStatus.LIVE,
        isFollowed: Boolean = true,
        isPinned: Boolean = false
    ) = LiveRoom(
        platform = platform,
        roomId = roomId,
        title = title,
        coverUrl = coverUrl,
        streamerName = "Streamer_$roomId",
        status = status,
        isFollowed = isFollowed,
        isPinned = isPinned
    )

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `refreshRoomsStatus enforces 6s per-room timeout and preserves saved status on timeout or transient failure`() = runTest {
        val twitchSaved = sampleRoom(
            platform = Platform.TWITCH,
            roomId = "shroud",
            title = "VALORANT Ranked",
            coverUrl = "https://static-cdn.jtvnw.net/cover_live.jpg",
            status = LiveStatus.LIVE,
            isFollowed = true,
            isPinned = true
        )
        val douyuSaved = sampleRoom(
            platform = Platform.DOUYU,
            roomId = "9999",
            title = "DOTA2 24h",
            status = LiveStatus.LIVE,
            isFollowed = true,
            isPinned = false
        )
        val bilibiliSaved = sampleRoom(
            platform = Platform.BILIBILI,
            roomId = "6",
            title = "Old Live Title",
            status = LiveStatus.LIVE,
            isFollowed = true,
            isPinned = true
        )
        val huyaSaved = sampleRoom(
            platform = Platform.HUYA,
            roomId = "888",
            title = "Morning Stream",
            status = LiveStatus.OFFLINE,
            isFollowed = true,
            isPinned = false
        )

        val registry = LivePlatformRegistry(
            listOf(
                // 1. Twitch hangs for 20s (simulating blackholed gql.twitch.tv) -> must time out at 6s and keep LIVE!
                FakePlatformExtractor(Platform.TWITCH) {
                    delay(20_000L)
                    Result.failure(IOException("Should have timed out at 6s"))
                },
                // 2. Douyu returns transient network error -> must preserve saved LIVE room instead of false OFFLINE!
                FakePlatformExtractor(Platform.DOUYU) {
                    Result.failure(IOException("Transient DNS failure"))
                },
                // 3. Bilibili genuinely went offline -> getRoomDetail succeeds with OFFLINE, must update status!
                FakePlatformExtractor(Platform.BILIBILI) { id ->
                    Result.success(
                        LiveRoom(
                            platform = Platform.BILIBILI,
                            roomId = "real_666",
                            realRoomId = "real_666",
                            title = "主播已下播",
                            streamerName = "BiliStreamer",
                            status = LiveStatus.OFFLINE
                        )
                    )
                },
                // 4. Huya came online -> updates to LIVE while preserving saved roomId/isFollowed/isPinned
                FakePlatformExtractor(Platform.HUYA) { id ->
                    Result.success(
                        sampleRoom(
                            platform = Platform.HUYA,
                            roomId = id,
                            title = "Evening Peak Stream",
                            status = LiveStatus.LIVE,
                            isFollowed = false,
                            isPinned = false
                        )
                    )
                }
            )
        )

        val startTime = currentTime
        val refreshed = registry.refreshRoomsStatus(
            listOf(twitchSaved, douyuSaved, bilibiliSaved, huyaSaved),
            concurrency = 6
        )
        val elapsedVirtualMs = currentTime - startTime

        assertEquals(LivePlatformRegistry.CROSS_PLATFORM_QUERY_TIMEOUT_MS, elapsedVirtualMs)
        assertEquals(4, refreshed.size)

        // Timed-out Twitch room preserved completely unchanged (NOT falsely overwritten to OFFLINE)
        assertEquals(twitchSaved, refreshed[0])
        assertEquals(LiveStatus.LIVE, refreshed[0].status)

        // Transiently failed Douyu room preserved completely unchanged
        assertEquals(douyuSaved, refreshed[1])
        assertEquals(LiveStatus.LIVE, refreshed[1].status)

        // Genuinely offline Bilibili room updated to OFFLINE while keeping saved roomId/isFollowed/isPinned
        assertEquals(LiveStatus.OFFLINE, refreshed[2].status)
        assertEquals("6", refreshed[2].roomId)
        assertEquals("主播已下播", refreshed[2].title)
        assertTrue(refreshed[2].isFollowed)
        assertTrue(refreshed[2].isPinned)

        // Huya updated to LIVE while keeping saved isFollowed
        assertEquals(LiveStatus.LIVE, refreshed[3].status)
        assertEquals("Evening Peak Stream", refreshed[3].title)
        assertTrue(refreshed[3].isFollowed)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `refreshRoomsStatus propagates parent coroutine cancellation promptly`() = runTest {
        var wasCancelled = false
        val registry = LivePlatformRegistry(
            listOf(
                FakePlatformExtractor(Platform.TWITCH) {
                    try {
                        delay(10_000L)
                        Result.failure(IOException("Unreachable"))
                    } catch (ce: CancellationException) {
                        wasCancelled = true
                        throw ce
                    }
                }
            )
        )

        val job = launch {
            registry.refreshRoomsStatus(listOf(sampleRoom(Platform.TWITCH, "shroud")))
        }
        advanceTimeBy(500L)
        job.cancel()
        advanceTimeBy(100L)

        assertTrue(job.isCancelled)
        assertTrue(wasCancelled)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `refreshRoomsStatus uses batch hook falls back only for omitted rooms and avoids double timeout`() = runTest {
        var biliBatchCalls = 0
        val biliSingleIds = ArrayList<String>()
        var twitchBatchCalls = 0
        var twitchSingleCalls = 0

        val b1 = sampleRoom(Platform.BILIBILI, "6", status = LiveStatus.OFFLINE, isPinned = true)
            .copy(extraData = mapOf("uid" to "1001"))
        val b2 = sampleRoom(Platform.BILIBILI, "777", status = LiveStatus.OFFLINE) // omitted from batch -> fallback!
        val t1 = sampleRoom(Platform.TWITCH, "shroud", status = LiveStatus.LIVE)
        val t2 = sampleRoom(Platform.TWITCH, "caedrel", status = LiveStatus.LIVE)

        val registry = LivePlatformRegistry(
            listOf(
                FakePlatformExtractor(
                    platform = Platform.BILIBILI,
                    onRefreshBatch = { batchRooms ->
                        biliBatchCalls += 1
                        mapOf(
                            "6" to sampleRoom(
                                platform = Platform.BILIBILI,
                                roomId = "6",
                                title = "LPL Live",
                                status = LiveStatus.LIVE,
                                isFollowed = false,
                                isPinned = false
                            ).copy(realRoomId = "7734200", extraData = mapOf("uid" to "1001"))
                        )
                    },
                    onGetRoomDetail = { id ->
                        biliSingleIds.add(id)
                        Result.success(
                            sampleRoom(
                                platform = Platform.BILIBILI,
                                roomId = id,
                                title = "Fallback Live",
                                status = LiveStatus.LIVE
                            )
                        )
                    }
                ),
                FakePlatformExtractor(
                    platform = Platform.TWITCH,
                    onRefreshBatch = {
                        twitchBatchCalls += 1
                        delay(20_000L) // Times out at 6s -> must NOT retry each room for another 6s!
                        null
                    },
                    onGetRoomDetail = {
                        twitchSingleCalls += 1
                        delay(20_000L)
                        Result.failure(IOException("Should not run after batch timeout"))
                    }
                )
            )
        )

        val startTime = currentTime
        val refreshed = registry.refreshRoomsStatus(listOf(b1, b2, t1, t2))
        val elapsedMs = currentTime - startTime

        assertEquals(LivePlatformRegistry.CROSS_PLATFORM_QUERY_TIMEOUT_MS, elapsedMs)
        assertEquals(1, biliBatchCalls)
        assertEquals(listOf("777"), biliSingleIds)
        assertEquals(1, twitchBatchCalls)
        assertEquals(0, twitchSingleCalls)

        assertEquals(LiveStatus.LIVE, refreshed[0].status)
        assertEquals("7734200", refreshed[0].realRoomId)
        assertTrue(refreshed[0].isPinned)
        assertEquals("1001", refreshed[0].extraData["uid"])

        assertEquals(LiveStatus.LIVE, refreshed[1].status)
        assertEquals("Fallback Live", refreshed[1].title)

        // Timed-out Twitch rooms preserved intact
        assertEquals(t1, refreshed[2])
        assertEquals(t2, refreshed[3])
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `getAggregatedPopularRooms and searchAllPlatforms throw IOException when all platforms fail or time out`() = runTest {
        val registry = LivePlatformRegistry(
            listOf(
                FakePlatformExtractor(
                    platform = Platform.BILIBILI,
                    onGetPopularRooms = { Result.failure(IOException("DNS resolution failed")) },
                    onSearchRooms = { _, _ -> Result.failure(IOException("Search DNS failed")) }
                ),
                FakePlatformExtractor(
                    platform = Platform.HUYA,
                    onGetPopularRooms = { throw IllegalStateException("TLS handshake failed") },
                    onSearchRooms = { _, _ -> throw IllegalStateException("Search TLS failed") }
                ),
                FakePlatformExtractor(
                    platform = Platform.TWITCH,
                    onGetPopularRooms = {
                        delay(20_000L)
                        Result.success(listOf(sampleRoom(Platform.TWITCH, "shroud")))
                    },
                    onSearchRooms = { _, _ ->
                        delay(20_000L)
                        Result.success(listOf(sampleRoom(Platform.TWITCH, "shroud")))
                    }
                )
            )
        )

        val popularStart = currentTime
        var popularError: Throwable? = null
        try {
            registry.getAggregatedPopularRooms(page = 1)
        } catch (t: Throwable) {
            popularError = t
        }
        assertEquals(LivePlatformRegistry.CROSS_PLATFORM_QUERY_TIMEOUT_MS, currentTime - popularStart)
        assertTrue("Expected IOException when all platforms fail, got $popularError", popularError is IOException)
        assertTrue(popularError!!.message.orEmpty().contains("DNS resolution failed"))

        val searchStart = currentTime
        var searchError: Throwable? = null
        try {
            registry.searchAllPlatforms(keyword = "esports", page = 1)
        } catch (t: Throwable) {
            searchError = t
        }
        assertEquals(LivePlatformRegistry.CROSS_PLATFORM_QUERY_TIMEOUT_MS, currentTime - searchStart)
        assertTrue("Expected IOException when all search platforms fail, got $searchError", searchError is IOException)
        assertTrue(searchError!!.message.orEmpty().contains("Search DNS failed"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `getAggregatedPopularRooms and searchAllPlatforms succeed on partial failure and legitimate empty pages`() = runTest {
        val bRoom = sampleRoom(Platform.BILIBILI, "6")
        val kRoom = sampleRoom(Platform.KICK, "xqc")

        val partialRegistry = LivePlatformRegistry(
            listOf(
                FakePlatformExtractor(
                    platform = Platform.BILIBILI,
                    onGetPopularRooms = { Result.success(listOf(bRoom)) },
                    onSearchRooms = { _, _ -> Result.success(listOf(bRoom)) }
                ),
                FakePlatformExtractor(
                    platform = Platform.HUYA,
                    onGetPopularRooms = { Result.failure(IOException("Huya down")) },
                    onSearchRooms = { _, _ -> Result.failure(IOException("Huya down")) }
                ),
                FakePlatformExtractor(
                    platform = Platform.KICK,
                    onGetPopularRooms = { Result.success(listOf(kRoom)) },
                    onSearchRooms = { _, _ -> Result.success(listOf(kRoom)) }
                ),
                FakePlatformExtractor(
                    platform = Platform.TWITCH,
                    onGetPopularRooms = {
                        delay(20_000L)
                        Result.success(emptyList())
                    },
                    onSearchRooms = { _, _ ->
                        delay(20_000L)
                        Result.success(emptyList())
                    }
                )
            )
        )

        val popular = partialRegistry.getAggregatedPopularRooms(page = 1)
        assertEquals(listOf("bilibili:6", "kick:xqc"), popular.map { it.uniqueKey })

        val searched = partialRegistry.searchAllPlatforms(keyword = "live", page = 1)
        assertEquals(listOf("6"), searched.getValue(Platform.BILIBILI).map { it.roomId })
        assertEquals(listOf("xqc"), searched.getValue(Platform.KICK).map { it.roomId })
        assertTrue(searched.getValue(Platform.HUYA).isEmpty())
        assertTrue(searched.getValue(Platform.TWITCH).isEmpty())

        // Legitimate empty pages (Result.success(emptyList())) must NOT throw IOException
        val emptySuccessRegistry = LivePlatformRegistry(
            listOf(
                FakePlatformExtractor(
                    platform = Platform.BILIBILI,
                    onGetPopularRooms = { Result.success(emptyList()) },
                    onSearchRooms = { _, _ -> Result.success(emptyList()) }
                ),
                FakePlatformExtractor(
                    platform = Platform.DOUYU,
                    onGetPopularRooms = { Result.success(emptyList()) },
                    onSearchRooms = { _, _ -> Result.success(emptyList()) }
                )
            )
        )

        assertTrue(emptySuccessRegistry.getAggregatedPopularRooms(page = 99).isEmpty())
        val emptySearch = emptySuccessRegistry.searchAllPlatforms(keyword = "no_matches_xyz", page = 1)
        assertEquals(setOf(Platform.BILIBILI, Platform.DOUYU), emptySearch.keys)
        assertTrue(emptySearch.values.all { it.isEmpty() })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `getAggregatedPopularRooms propagates caller coroutine cancellation promptly`() = runTest {
        var wasCancelled = false
        val registry = LivePlatformRegistry(
            listOf(
                FakePlatformExtractor(
                    platform = Platform.TWITCH,
                    onGetPopularRooms = {
                        try {
                            delay(10_000L)
                            Result.failure(IOException("Unreachable"))
                        } catch (ce: CancellationException) {
                            wasCancelled = true
                            throw ce
                        }
                    }
                )
            )
        )

        val job = launch {
            registry.getAggregatedPopularRooms(page = 1)
        }
        advanceTimeBy(500L)
        job.cancel()
        advanceTimeBy(100L)

        assertTrue(job.isCancelled)
        assertTrue(wasCancelled)
    }
}
