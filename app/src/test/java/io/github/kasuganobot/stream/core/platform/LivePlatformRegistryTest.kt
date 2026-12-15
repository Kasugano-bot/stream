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
        private val onGetRoomDetail: suspend (String) -> Result<LiveRoom>
    ) : LivePlatformExtractor {
        override suspend fun getPopularRooms(page: Int): Result<List<LiveRoom>> = Result.success(emptyList())
        override suspend fun getCategories(): Result<List<LiveCategoryGroup>> = Result.success(emptyList())
        override suspend fun getCategoryRooms(category: LiveCategory, page: Int): Result<List<LiveRoom>> =
            Result.success(emptyList())
        override suspend fun searchRooms(keyword: String, page: Int): Result<List<LiveRoom>> =
            Result.success(emptyList())
        override suspend fun getRoomDetail(roomId: String): Result<LiveRoom> = onGetRoomDetail(roomId)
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
}
