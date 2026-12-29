package io.github.kasuganobot.stream.core.platform

import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.LiveCategory
import io.github.kasuganobot.stream.core.model.LiveCategoryGroup
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.platform.bilibili.BilibiliExtractor
import io.github.kasuganobot.stream.platform.douyin.DouyinExtractor
import io.github.kasuganobot.stream.platform.douyu.DouyuExtractor
import io.github.kasuganobot.stream.platform.huya.HuyaExtractor
import io.github.kasuganobot.stream.platform.kick.KickExtractor
import io.github.kasuganobot.stream.platform.kuaishou.KuaishouExtractor
import io.github.kasuganobot.stream.platform.twitch.TwitchExtractor
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LivePlatformRegistryTest {

    private class FakePlatformExtractor(
        override val platform: Platform,
        override val serializesRoomDetails: Boolean = false,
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
    fun popularPreviewsArriveBeforeTheSlowestPlatformAndKeepFinalPageOrder() = runTest {
        val slow = sampleRoom(Platform.BILIBILI, "slow")
        val fast = sampleRoom(Platform.HUYA, "fast")
        val second = sampleRoom(Platform.HUYA, "second")
        val registry = LivePlatformRegistry(listOf(
            FakePlatformExtractor(Platform.HUYA, onGetPopularRooms = {
                delay(50)
                Result.success(listOf(fast, fast, second))
            }),
            FakePlatformExtractor(Platform.BILIBILI, onGetPopularRooms = {
                delay(900)
                Result.success(listOf(slow))
            }),
            FakePlatformExtractor(Platform.TWITCH, onGetPopularRooms = {
                delay(9_000)
                Result.failure(IOException("late"))
            })
        ))
        val updates = mutableListOf<Pair<Long, List<LiveRoom>>>()
        val page = registry.getAggregatedPopularRoomPage(page = 2) { rooms ->
            updates.add(currentTime to rooms)
        }.getOrThrow()
        assertEquals(listOf(50L to listOf(fast, second), 900L to listOf(slow, fast, second)), updates)
        assertEquals(LivePlatformRegistry.CROSS_PLATFORM_QUERY_TIMEOUT_MS, currentTime)
        assertEquals(listOf(slow, fast, second), page.rooms)
        assertEquals(true, page.hasMore)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun serializedDetailsWaitOutsideTheTimeoutAndLeaveCapacityForOtherPlatforms() = runTest {
        val starts = mutableListOf<Long>()
        var otherAt = -1L
        val registry = LivePlatformRegistry(listOf(
            FakePlatformExtractor(Platform.KUAISHOU, serializesRoomDetails = true) { id ->
                starts.add(currentTime)
                delay(1_200)
                Result.success(sampleRoom(Platform.KUAISHOU, id, title = "fresh"))
            },
            FakePlatformExtractor(Platform.TWITCH) { id ->
                otherAt = currentTime
                Result.success(sampleRoom(Platform.TWITCH, id, title = "fresh"))
            }
        ))
        val rooms = (1..7).map { sampleRoom(Platform.KUAISHOU, it.toString()) } +
            sampleRoom(Platform.TWITCH, "other")
        val refreshed = registry.refreshRoomsStatus(rooms, concurrency = 2)
        assertEquals(rooms.map { it.roomId }, refreshed.map { it.roomId })
        assertTrue(refreshed.all { it.title == "fresh" })
        assertEquals((0..6).map { it * 1_200L }, starts)
        assertEquals(0L, otherAt)
    }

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

    private fun jsonHttpClient(
        bodyProvider: (okhttp3.Request) -> String
    ): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(Interceptor { chain ->
            val req = chain.request()
            val body = bodyProvider(req)
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
                .build()
        })
        .build()

    @Test
    fun `getAggregatedPopularRooms page 2 with real KuaishouExtractor does not mask all-platform failure`() =
        runBlocking {
            val kuaishouHttpHits = AtomicInteger(0)
            val realKuaishou = KuaishouExtractor(
                httpClient = jsonHttpClient {
                    kuaishouHttpHits.incrementAndGet()
                    """{"data":{"list":[]}}"""
                }
            )
            assertTrue(realKuaishou.supportsPopularPage(1))
            assertFalse(realKuaishou.supportsPopularPage(2))

            val registry = LivePlatformRegistry(
                listOf(
                    realKuaishou,
                    FakePlatformExtractor(
                        platform = Platform.BILIBILI,
                        onGetPopularRooms = { Result.failure(IOException("Bilibili network down")) }
                    ),
                    FakePlatformExtractor(
                        platform = Platform.HUYA,
                        onGetPopularRooms = { Result.failure(IOException("Huya network down")) }
                    )
                )
            )

            var caught: Throwable? = null
            try {
                registry.getAggregatedPopularRooms(page = 2)
            } catch (t: Throwable) {
                caught = t
            }
            assertTrue("Expected IOException when all participating page-2 platforms fail, got $caught", caught is IOException)
            assertEquals("Kuaishou must not be queried on unsupported page 2", 0, kuaishouHttpHits.get())
        }

    @Test
    fun `searchAllPlatforms page 2 with real KickExtractor does not mask all-platform failure and preserves map keys on partial success`() =
        runBlocking {
            val kickHttpHits = AtomicInteger(0)
            val realKick = KickExtractor(
                httpClient = jsonHttpClient {
                    kickHttpHits.incrementAndGet()
                    """{"data":{"channels":[]}}"""
                }
            )
            assertTrue(realKick.supportsSearchPage(1))
            assertFalse(realKick.supportsSearchPage(2))

            val allFailRegistry = LivePlatformRegistry(
                listOf(
                    realKick,
                    FakePlatformExtractor(
                        platform = Platform.BILIBILI,
                        onSearchRooms = { _, _ -> Result.failure(IOException("Bilibili search down")) }
                    )
                )
            )
            var caught: Throwable? = null
            try {
                allFailRegistry.searchAllPlatforms(keyword = "valorant", page = 2)
            } catch (t: Throwable) {
                caught = t
            }
            assertTrue("Expected IOException when all participating page-2 search platforms fail, got $caught", caught is IOException)
            assertEquals("Kick must not be queried on unsupported search page 2", 0, kickHttpHits.get())

            // When an active platform succeeds on page 2, Kick key is still preserved with emptyList()
            val bRoom = sampleRoom(Platform.BILIBILI, "6")
            val partialSuccessRegistry = LivePlatformRegistry(
                listOf(
                    realKick,
                    FakePlatformExtractor(
                        platform = Platform.BILIBILI,
                        onSearchRooms = { _, _ -> Result.success(listOf(bRoom)) }
                    )
                )
            )
            val resultMap = partialSuccessRegistry.searchAllPlatforms(keyword = "valorant", page = 2)
            assertEquals(setOf(Platform.BILIBILI, Platform.KICK), resultMap.keys)
            assertEquals(listOf("6"), resultMap.getValue(Platform.BILIBILI).map { it.roomId })
            assertTrue(resultMap.getValue(Platform.KICK).isEmpty())
            assertEquals(0, kickHttpHits.get())
        }

    @Test
    fun `getAggregatedPopularRooms with real HuyaExtractor fails on HTTP 200 business errors and succeeds on legitimate empty list`() =
        runBlocking {
            for (errorJson in listOf(
                """{"status": 500, "message": "busy"}""",
                """{"status": 403, "message": "blocked"}""",
                """{"status": 200, "data": {}}""",
                """{"error": "rate_limited"}"""
            )) {
                val realHuya = HuyaExtractor(httpClient = jsonHttpClient { errorJson })
                val registry = LivePlatformRegistry(
                    listOf(
                        realHuya,
                        FakePlatformExtractor(
                            platform = Platform.BILIBILI,
                            onGetPopularRooms = { Result.failure(IOException("Bilibili offline")) }
                        )
                    )
                )
                var caught: Throwable? = null
                try {
                    registry.getAggregatedPopularRooms(page = 1)
                } catch (t: Throwable) {
                    caught = t
                }
                assertTrue(
                    "Expected IOException for Huya HTTP 200 business error '$errorJson', got $caught",
                    caught is IOException
                )
            }

            // Control test: genuine Huya HTTP 200 success with empty datas array returns emptyList()
            val legitEmptyHuya = HuyaExtractor(
                httpClient = jsonHttpClient { """{"status": 200, "data": {"datas": []}}""" }
            )
            val controlRegistry = LivePlatformRegistry(
                listOf(
                    legitEmptyHuya,
                    FakePlatformExtractor(
                        platform = Platform.BILIBILI,
                        onGetPopularRooms = { Result.failure(IOException("Bilibili offline")) }
                    )
                )
            )
            val rooms = controlRegistry.getAggregatedPopularRooms(page = 1)
            assertTrue("Valid HTTP 200 status=200 empty datas must succeed with emptyList()", rooms.isEmpty())
        }

    @Test
    fun `real platform extractors surface HTTP 200 business error payloads as failures instead of empty success`() =
        runBlocking {
            val kuaishouErr = KuaishouExtractor(
                httpClient = jsonHttpClient { """{"data":{"result":2,"error_msg":"请求过快"}}""" }
            )
            assertTrue(kuaishouErr.getPopularRooms(1).exceptionOrNull() is IOException)

            val douyinErr = DouyinExtractor(
                httpClient = jsonHttpClient { req ->
                    if (req.url.host == "ttwid.bytedance.com") {
                        """{"status_code":0}"""
                    } else {
                        """{"status_code":10001,"status_msg":"risk control"}"""
                    }
                }
            )
            assertTrue(douyinErr.getPopularRooms(1).exceptionOrNull() is IOException)
            assertTrue(douyinErr.getPopularRooms(2).exceptionOrNull() is IOException)

            val douyuErr = DouyuExtractor(
                httpClient = jsonHttpClient { """{"status":403,"message":"blocked"}""" }
            )
            assertTrue(douyuErr.getPopularRooms(1).exceptionOrNull() is IOException)
            assertTrue(douyuErr.searchRooms("dota", 1).exceptionOrNull() is IOException)

            val kickErr = KickExtractor(
                httpClient = jsonHttpClient { """{"error":"rate_limited"}""" }
            )
            assertTrue(kickErr.getPopularRooms(1).exceptionOrNull() is IOException)
            assertTrue(kickErr.searchRooms("xqc", 1).exceptionOrNull() is IOException)

            val twitchErr = TwitchExtractor(
                httpClient = jsonHttpClient { """{"data":{}}""" }
            )
            assertTrue(twitchErr.getPopularRooms(1).exceptionOrNull() is IOException)
            assertTrue(twitchErr.searchRooms("shroud", 1).exceptionOrNull() is IOException)

            val huyaSearchErr = HuyaExtractor(
                httpClient = jsonHttpClient { """{"status":403,"message":"blocked"}""" }
            )
            assertTrue(huyaSearchErr.searchRooms("lpl", 1).exceptionOrNull() is IOException)

            // TwitchExtractor reaching end of page 1 (hasNextPage=false) must not mask page-2 outage
            val exhaustedTwitch = TwitchExtractor(
                httpClient = jsonHttpClient {
                    """{"data":{"streams":{"pageInfo":{"hasNextPage":false},"edges":[]}}}"""
                }
            )
            assertTrue(exhaustedTwitch.getPopularRooms(1).getOrThrow().isEmpty())
            assertFalse(exhaustedTwitch.supportsPopularPage(2))
            val twitchOutageRegistry = LivePlatformRegistry(
                listOf(
                    exhaustedTwitch,
                    FakePlatformExtractor(
                        platform = Platform.BILIBILI,
                        onGetPopularRooms = { Result.failure(IOException("Bilibili page 2 offline")) }
                    )
                )
            )
            var twitchPage2Err: Throwable? = null
            try {
                twitchOutageRegistry.getAggregatedPopularRooms(page = 2)
            } catch (t: Throwable) {
                twitchPage2Err = t
            }
            assertTrue("Expected IOException when only active page-2 platform fails, got $twitchPage2Err", twitchPage2Err is IOException)
        }

    @Test
    fun `getAggregatedPopularRooms fails on Kick HTTP 200 status 503 Twitch missing edges and Bilibili empty data object`() =
        runBlocking {
            // Repro 1: Real KickExtractor Page 2 receiving HTTP 200 {"status": 503, "data": {"livestreams": []}}
            val kick503 = KickExtractor(
                httpClient = jsonHttpClient { """{"status": 503, "data": {"livestreams": []}}""" }
            )
            val kickRegistry = LivePlatformRegistry(
                listOf(
                    kick503,
                    FakePlatformExtractor(
                        platform = Platform.BILIBILI,
                        onGetPopularRooms = { Result.failure(IOException("Bilibili offline")) }
                    )
                )
            )
            var kickErr: Throwable? = null
            try {
                kickRegistry.getAggregatedPopularRooms(page = 2)
            } catch (t: Throwable) {
                kickErr = t
            }
            assertTrue(
                "Expected IOException when Kick Page 2 returns HTTP 200 status=503, got $kickErr",
                kickErr is IOException
            )

            // Repro 2: Real TwitchExtractor receiving {"data": {"streams": {}}} (missing edges)
            // Must fail with IOException AND must NOT write END_SENTINEL (supportsPopularPage(2) stays true)
            val twitchHits = AtomicInteger(0)
            var twitchBroken = true
            val realTwitch = TwitchExtractor(
                httpClient = jsonHttpClient {
                    twitchHits.incrementAndGet()
                    if (twitchBroken) {
                        """{"data": {"streams": {}}}"""
                    } else {
                        """
                        {
                          "data": {
                            "streams": {
                              "pageInfo": { "hasNextPage": true },
                              "edges": [
                                {
                                  "cursor": "cur_recovered",
                                  "node": {
                                    "id": "1",
                                    "title": "Back Online",
                                    "type": "live",
                                    "viewersCount": 4200,
                                    "previewImageURL": "https://static-cdn.jtvnw.net/ok.jpg",
                                    "broadcaster": { "id": "42", "login": "backonline", "displayName": "BackOnline", "profileImageURL": "" },
                                    "game": { "id": "1", "slug": "just-chatting", "name": "Just Chatting", "displayName": "Just Chatting" }
                                  }
                                }
                              ]
                            }
                          }
                        }
                        """.trimIndent()
                    }
                }
            )
            val twitchRegistry = LivePlatformRegistry(
                listOf(
                    realTwitch,
                    FakePlatformExtractor(
                        platform = Platform.HUYA,
                        onGetPopularRooms = { Result.failure(IOException("Huya offline")) }
                    )
                )
            )
            var twitchErr: Throwable? = null
            try {
                twitchRegistry.getAggregatedPopularRooms(page = 1)
            } catch (t: Throwable) {
                twitchErr = t
            }
            assertTrue(
                "Expected IOException when Twitch returns data.streams={}, got $twitchErr",
                twitchErr is IOException
            )
            assertTrue(
                "Twitch missing edges must NOT poison cursor cache with END_SENTINEL",
                realTwitch.supportsPopularPage(2)
            )
            val hitsAfterFail = twitchHits.get()
            twitchBroken = false
            val recoveredRooms = realTwitch.getPopularRooms(1).getOrThrow()
            assertEquals(listOf("backonline"), recoveredRooms.map { it.roomId })
            assertTrue("Next Twitch call must still hit network", twitchHits.get() > hitsAfterFail)

            // Repro 3: Real BilibiliExtractor Page 2 receiving {"code": 0, "data": {}} (missing list array)
            val emptyAuthStore = object : PlatformAuthStore {
                override val cookiesFlow: StateFlow<Map<Platform, String>> = MutableStateFlow(emptyMap())
                override fun getCookie(platform: Platform): String = ""
                override suspend fun setCookie(platform: Platform, cookie: String) {}
                override suspend fun clearCookie(platform: Platform) {}
            }
            val biliBroken = BilibiliExtractor(
                authStore = emptyAuthStore,
                httpClient = jsonHttpClient { """{"code": 0, "data": {}}""" }
            )
            val biliFailResult = biliBroken.getPopularRooms(2)
            assertTrue(
                "Bilibili Page 2 missing data.list must fail with IOException, got ${biliFailResult.exceptionOrNull()}",
                biliFailResult.exceptionOrNull() is IOException
            )
            val biliRegistry = LivePlatformRegistry(
                listOf(
                    biliBroken,
                    FakePlatformExtractor(
                        platform = Platform.HUYA,
                        onGetPopularRooms = { Result.failure(IOException("Huya offline")) }
                    )
                )
            )
            var biliAggErr: Throwable? = null
            try {
                biliRegistry.getAggregatedPopularRooms(page = 2)
            } catch (t: Throwable) {
                biliAggErr = t
            }
            assertTrue(
                "Expected IOException when Bilibili Page 2 returns code=0 data={}, got $biliAggErr",
                biliAggErr is IOException
            )

            // Control: Real BilibiliExtractor Page 2 receiving valid {"code": 0, "data": {"list": []}} succeeds as empty
            val biliValidEmpty = BilibiliExtractor(
                authStore = emptyAuthStore,
                httpClient = jsonHttpClient { """{"code": 0, "data": {"list": []}}""" }
            )
            assertTrue(biliValidEmpty.getPopularRooms(2).getOrThrow().isEmpty())
        }

    @Test
    fun `getAggregatedPopularRooms fails on Kick inner data status 503 and Twitch GraphQL errors on streams edges while keeping valid leaf-error control`() =
        runBlocking {
            // Exact Codex Repro A: Kick top-level status=200 with inner data.status=503 & empty livestreams
            val kickInner503 = KickExtractor(
                httpClient = jsonHttpClient { """{"status": 200, "data": {"status": 503, "livestreams": []}}""" }
            )
            val kickRegistry = LivePlatformRegistry(
                listOf(
                    kickInner503,
                    FakePlatformExtractor(
                        platform = Platform.BILIBILI,
                        onGetPopularRooms = { Result.failure(IOException("Bilibili offline")) }
                    )
                )
            )
            for (page in listOf(1, 2)) {
                var kickErr: Throwable? = null
                try {
                    kickRegistry.getAggregatedPopularRooms(page = page)
                } catch (t: Throwable) {
                    kickErr = t
                }
                assertTrue(
                    "Expected IOException on Kick inner data.status=503 (page $page), got $kickErr",
                    kickErr is IOException
                )
            }

            // Exact Codex Repro B: Twitch HTTP 200 with empty edges, hasNextPage=false, and errors.path=["streams","edges"]
            val twitchEdgesError = TwitchExtractor(
                httpClient = jsonHttpClient {
                    """{"data": {"streams": {"edges": [], "pageInfo": {"hasNextPage": false}}}, "errors": [{"message": "backend error", "path": ["streams", "edges"]}]}"""
                }
            )
            val twitchRegistry = LivePlatformRegistry(
                listOf(
                    twitchEdgesError,
                    FakePlatformExtractor(
                        platform = Platform.HUYA,
                        onGetPopularRooms = { Result.failure(IOException("Huya offline")) }
                    )
                )
            )
            var twitchErr: Throwable? = null
            try {
                twitchRegistry.getAggregatedPopularRooms(page = 1)
            } catch (t: Throwable) {
                twitchErr = t
            }
            assertTrue(
                "Expected IOException when Twitch returns GraphQL error on ['streams','edges'], got $twitchErr",
                twitchErr is IOException
            )
            assertTrue(
                "Twitch GraphQL error must NOT poison pagination cache with END_SENTINEL",
                twitchEdgesError.supportsPopularPage(2)
            )

            // Control test: Twitch response with valid edges and an unrelated leaf-field error still succeeds normally
            val twitchLeafError = TwitchExtractor(
                httpClient = jsonHttpClient {
                    """
                    {
                      "data": {
                        "streams": {
                          "pageInfo": { "hasNextPage": true },
                          "edges": [
                            {
                              "cursor": "cur_ok",
                              "node": {
                                "id": "1",
                                "title": "Healthy Stream",
                                "type": "live",
                                "viewersCount": 9100,
                                "previewImageURL": "",
                                "broadcaster": { "id": "77", "login": "healthy_channel", "displayName": "HealthyChannel", "profileImageURL": "" },
                                "game": { "id": "1", "slug": "just-chatting", "name": "Just Chatting", "displayName": "Just Chatting" }
                              }
                            }
                          ]
                        }
                      },
                      "errors": [
                        {
                          "message": "preview unavailable",
                          "path": ["streams", "edges", 0, "node", "previewImageURL"]
                        }
                      ]
                    }
                    """.trimIndent()
                }
            )
            val controlRegistry = LivePlatformRegistry(
                listOf(
                    twitchLeafError,
                    FakePlatformExtractor(
                        platform = Platform.HUYA,
                        onGetPopularRooms = { Result.failure(IOException("Huya offline")) }
                    )
                )
            )
            val rooms = controlRegistry.getAggregatedPopularRooms(page = 1)
            assertEquals(listOf("healthy_channel"), rooms.map { it.roomId })
        }

    @Test
    fun `searchAllPlatforms page 2 with direct-ID query skips Kuaishou and Douyin shortcuts so other platforms failures are not masked`() =
        runBlocking {
            val kuaishouHits = AtomicInteger(0)
            val douyinHits = AtomicInteger(0)
            val realKuaishou = KuaishouExtractor(
                httpClient = jsonHttpClient {
                    kuaishouHits.incrementAndGet()
                    """{"data":{"result":1,"list":[]}}"""
                }
            )
            val realDouyin = DouyinExtractor(
                httpClient = jsonHttpClient {
                    douyinHits.incrementAndGet()
                    """{"status_code":0,"data":[]}"""
                }
            )

            // Direct-ID / direct-URL queries must NOT claim page 2 support
            val kuaishouDirectUrl = "https://live.kuaishou.com/u/3x12345"
            val douyinDirectRoomId = "954422906607"

            assertTrue(realKuaishou.supportsSearchPage(kuaishouDirectUrl, 1))
            assertFalse(realKuaishou.supportsSearchPage(kuaishouDirectUrl, 2))
            assertTrue(realKuaishou.supportsSearchPage("王者荣耀", 2))

            assertTrue(realDouyin.supportsSearchPage(douyinDirectRoomId, 1))
            assertFalse(realDouyin.supportsSearchPage(douyinDirectRoomId, 2))
            assertTrue(realDouyin.supportsSearchPage("王者荣耀", 2))

            // 1) Kuaishou direct-URL query on page 2 with failing peer -> must throw IOException!
            val ksRegistry = LivePlatformRegistry(
                listOf(
                    realKuaishou,
                    FakePlatformExtractor(
                        platform = Platform.BILIBILI,
                        onSearchRooms = { _, _ -> Result.failure(IOException("Bilibili search down")) }
                    )
                )
            )
            var ksErr: Throwable? = null
            try {
                ksRegistry.searchAllPlatforms(keyword = kuaishouDirectUrl, page = 2)
            } catch (t: Throwable) {
                ksErr = t
            }
            assertTrue("Expected IOException when Kuaishou direct-ID query skips page 2 and Bilibili fails, got $ksErr", ksErr is IOException)
            assertEquals("Kuaishou direct-ID page 2 must make 0 HTTP requests", 0, kuaishouHits.get())

            // 2) Douyin direct-ID query on page 2 with failing peer -> must throw IOException!
            val dyRegistry = LivePlatformRegistry(
                listOf(
                    realDouyin,
                    FakePlatformExtractor(
                        platform = Platform.BILIBILI,
                        onSearchRooms = { _, _ -> Result.failure(IOException("Bilibili search down")) }
                    )
                )
            )
            var dyErr: Throwable? = null
            try {
                dyRegistry.searchAllPlatforms(keyword = douyinDirectRoomId, page = 2)
            } catch (t: Throwable) {
                dyErr = t
            }
            assertTrue("Expected IOException when Douyin direct-ID query skips page 2 and Bilibili fails, got $dyErr", dyErr is IOException)
            assertEquals("Douyin direct-ID page 2 must make 0 HTTP requests", 0, douyinHits.get())
        }

    @Test
    fun `getAggregatedPopularRooms preserves valid empty primary page when Kick Bilibili or Douyin optional fallback hangs past 6s budget`() =
        runBlocking {
            fun hangUntilCanceledOr10s(chain: Interceptor.Chain, canceledFlag: AtomicBoolean): Response {
                val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (!chain.call().isCanceled() && System.nanoTime() < deadlineNs) {
                    Thread.sleep(20L)
                }
                if (chain.call().isCanceled()) {
                    canceledFlag.set(true)
                    throw IOException("Canceled")
                }
                return Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("{}".toResponseBody("application/json; charset=utf-8".toMediaType()))
                    .build()
            }

            fun okJson(chain: Interceptor.Chain, body: String): Response =
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
                    .build()

            val kickFallbackCanceled = AtomicBoolean(false)
            val biliFallbackCanceled = AtomicBoolean(false)
            val douyinFallbackCanceled = AtomicBoolean(false)

            // 1) Real KickExtractor: primary returns valid empty [], optional fallback hangs 10s
            val realKick = KickExtractor(
                httpClient = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        when {
                            req.url.host == "web.kick.com" && req.url.encodedPath == "/api/v1/livestreams" ->
                                okJson(chain, """{"data":{"livestreams":[]}}""")
                            req.url.encodedPath == "/stream/livestreams/all" ->
                                hangUntilCanceledOr10s(chain, kickFallbackCanceled)
                            else -> error("Unexpected Kick URL: ${req.url}")
                        }
                    })
                    .build()
            )

            // 2) Real BilibiliExtractor: primary getListByArea returns valid empty list=[], optional getRoomList hangs 10s
            val emptyAuthStore = object : PlatformAuthStore {
                override val cookiesFlow: StateFlow<Map<Platform, String>> = MutableStateFlow(emptyMap())
                override fun getCookie(platform: Platform): String = ""
                override suspend fun setCookie(platform: Platform, cookie: String) {}
                override suspend fun clearCookie(platform: Platform) {}
            }
            val realBilibili = BilibiliExtractor(
                authStore = emptyAuthStore,
                httpClient = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val url = chain.request().url.toString()
                        when {
                            url.contains("/x/web-interface/nav") -> okJson(
                                chain,
                                """{"code":0,"data":{"wbi_img":{"img_url":"https://i0.hdslb.com/bfs/wbi/7cd084941338484aae1ad9425b84077c.png","sub_url":"https://i0.hdslb.com/bfs/wbi/4932caff0ff746eab6f01bf08b70ac45.png"}}}"""
                            )
                            url.contains("/x/frontend/finger/spi") -> okJson(
                                chain,
                                """{"code":0,"data":{"b_3":"test_b3","b_4":"test_b4"}}"""
                            )
                            url.contains("getListByArea") -> okJson(
                                chain,
                                """{"code":0,"data":{"list":[]}}"""
                            )
                            url.contains("getRoomList") -> hangUntilCanceledOr10s(chain, biliFallbackCanceled)
                            else -> error("Unexpected Bilibili URL: $url")
                        }
                    })
                    .build()
            )

            // 3) Real DouyinExtractor: primary partition rooms returns valid empty data.data=[], optional /webcast/feed/ hangs 10s
            val realDouyin = DouyinExtractor(
                httpClient = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val url = chain.request().url.toString()
                        when {
                            chain.request().url.host == "ttwid.bytedance.com" ->
                                Response.Builder()
                                    .request(chain.request())
                                    .protocol(Protocol.HTTP_1_1)
                                    .code(200)
                                    .message("OK")
                                    .header("Set-Cookie", "ttwid=test_ttwid_12345; Path=/")
                                    .body("""{"status_code":0}""".toResponseBody("application/json; charset=utf-8".toMediaType()))
                                    .build()
                            url.contains("/webcast/web/partition/detail/room/v2/") -> okJson(
                                chain,
                                """{"status_code":0,"data":{"status_code":0,"data":[]}}"""
                            )
                            url.contains("/webcast/feed/") -> hangUntilCanceledOr10s(chain, douyinFallbackCanceled)
                            else -> error("Unexpected Douyin URL: $url")
                        }
                    })
                    .build()
            )

            // Run all 3 registries in parallel with their real default 1_500ms optional fallback timeout
            // (wall-clock ~1.5s total, well below the 6_000ms CROSS_PLATFORM_QUERY_TIMEOUT_MS budget!)
            val failingPeer = FakePlatformExtractor(
                platform = Platform.HUYA,
                onGetPopularRooms = { Result.failure(IOException("Peer platform offline")) }
            )

            val startNs = System.nanoTime()
            val results = coroutineScope {
                listOf(
                    async(Dispatchers.IO) { LivePlatformRegistry(listOf(realKick, failingPeer)).getAggregatedPopularRooms(1) },
                    async(Dispatchers.IO) { LivePlatformRegistry(listOf(realBilibili, failingPeer)).getAggregatedPopularRooms(1) },
                    async(Dispatchers.IO) { LivePlatformRegistry(listOf(realDouyin, failingPeer)).getAggregatedPopularRooms(1) }
                ).awaitAll()
            }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)

            assertTrue(
                "All 3 valid-empty primary extractors with hanging optional fallbacks must finish well under 6s (took ${elapsedMs}ms)",
                elapsedMs < 4_500L
            )
            assertTrue("Kick valid empty primary must succeed as emptyList()", results[0].isEmpty())
            assertTrue("Bilibili valid empty primary must succeed as emptyList()", results[1].isEmpty())
            assertTrue("Douyin valid empty primary must succeed as emptyList()", results[2].isEmpty())

            // Allow brief moment for interceptor threads to observe cancellation
            val waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
            while ((!kickFallbackCanceled.get() || !biliFallbackCanceled.get() || !douyinFallbackCanceled.get()) &&
                System.nanoTime() < waitDeadline
            ) {
                delay(20L)
            }
            assertTrue("Kick optional fallback call should be canceled on short timeout", kickFallbackCanceled.get())
            assertTrue("Bilibili optional fallback call should be canceled on short timeout", biliFallbackCanceled.get())
            assertTrue("Douyin optional fallback call should be canceled on short timeout", douyinFallbackCanceled.get())
        }

    @Test
    fun `getAggregatedPopularRooms enforces remaining parent deadline on Kick Bilibili and Douyin optional fallbacks after slow valid empty primary`() =
        runBlocking {
            fun okJson(chain: Interceptor.Chain, body: String): Response =
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
                    .build()

            fun sleepOrCancel(chain: Interceptor.Chain, durationMs: Long): Boolean {
                val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(durationMs)
                while (!chain.call().isCanceled() && System.nanoTime() < deadlineNs) {
                    Thread.sleep(20L)
                }
                return chain.call().isCanceled()
            }

            fun hangUntilCanceled(
                chain: Interceptor.Chain,
                hits: AtomicInteger,
                canceledFlag: AtomicBoolean
            ): Response {
                hits.incrementAndGet()
                if (sleepOrCancel(chain, 10_000L)) {
                    canceledFlag.set(true)
                    throw IOException("Canceled")
                }
                return okJson(chain, "{}")
            }

            val emptyAuthStore = object : PlatformAuthStore {
                override val cookiesFlow: StateFlow<Map<Platform, String>> = MutableStateFlow(emptyMap())
                override fun getCookie(platform: Platform): String = ""
                override suspend fun setCookie(platform: Platform, cookie: String) {}
                override suspend fun clearCookie(platform: Platform) {}
            }

            fun buildSlowPrimaryExtractors(
                primaryDelayMs: Long,
                kickFallbackHits: AtomicInteger,
                biliFallbackHits: AtomicInteger,
                douyinFallbackHits: AtomicInteger,
                kickCanceled: AtomicBoolean,
                biliCanceled: AtomicBoolean,
                douyinCanceled: AtomicBoolean
            ): Triple<KickExtractor, BilibiliExtractor, DouyinExtractor> {
                val kick = KickExtractor(
                    httpClient = OkHttpClient.Builder()
                        .addInterceptor(Interceptor { chain ->
                            val req = chain.request()
                            when {
                                req.url.host == "web.kick.com" && req.url.encodedPath == "/api/v1/livestreams" -> {
                                    if (sleepOrCancel(chain, primaryDelayMs)) throw IOException("Canceled")
                                    okJson(chain, """{"data":{"livestreams":[]}}""")
                                }
                                req.url.encodedPath == "/stream/livestreams/all" ->
                                    hangUntilCanceled(chain, kickFallbackHits, kickCanceled)
                                else -> error("Unexpected Kick URL: ${req.url}")
                            }
                        })
                        .build()
                )
                val bilibili = BilibiliExtractor(
                    authStore = emptyAuthStore,
                    httpClient = OkHttpClient.Builder()
                        .addInterceptor(Interceptor { chain ->
                            val url = chain.request().url.toString()
                            when {
                                url.contains("/x/web-interface/nav") -> okJson(
                                    chain,
                                    """{"code":0,"data":{"wbi_img":{"img_url":"https://i0.hdslb.com/bfs/wbi/7cd084941338484aae1ad9425b84077c.png","sub_url":"https://i0.hdslb.com/bfs/wbi/4932caff0ff746eab6f01bf08b70ac45.png"}}}"""
                                )
                                url.contains("/x/frontend/finger/spi") -> okJson(
                                    chain,
                                    """{"code":0,"data":{"b_3":"test_b3","b_4":"test_b4"}}"""
                                )
                                url.contains("getListByArea") -> {
                                    if (sleepOrCancel(chain, primaryDelayMs)) throw IOException("Canceled")
                                    okJson(chain, """{"code":0,"data":{"list":[]}}""")
                                }
                                url.contains("getRoomList") ->
                                    hangUntilCanceled(chain, biliFallbackHits, biliCanceled)
                                else -> error("Unexpected Bilibili URL: $url")
                            }
                        })
                        .build()
                )
                val douyin = DouyinExtractor(
                    httpClient = OkHttpClient.Builder()
                        .addInterceptor(Interceptor { chain ->
                            val url = chain.request().url.toString()
                            when {
                                chain.request().url.host == "ttwid.bytedance.com" ->
                                    Response.Builder()
                                        .request(chain.request())
                                        .protocol(Protocol.HTTP_1_1)
                                        .code(200)
                                        .message("OK")
                                        .header("Set-Cookie", "ttwid=test_ttwid_12345; Path=/")
                                        .body("""{"status_code":0}""".toResponseBody("application/json; charset=utf-8".toMediaType()))
                                        .build()
                                url.contains("/webcast/web/partition/detail/room/v2/") -> {
                                    if (sleepOrCancel(chain, primaryDelayMs)) throw IOException("Canceled")
                                    okJson(chain, """{"status_code":0,"data":{"status_code":0,"data":[]}}""")
                                }
                                url.contains("/webcast/feed/") ->
                                    hangUntilCanceled(chain, douyinFallbackHits, douyinCanceled)
                                else -> error("Unexpected Douyin URL: $url")
                            }
                        })
                        .build()
                )
                return Triple(kick, bilibili, douyin)
            }

            val failingPeer = FakePlatformExtractor(
                platform = Platform.HUYA,
                onGetPopularRooms = { Result.failure(IOException("Peer platform offline")) }
            )

            // Case 1 (Exact Codex Round 6 Repro — scaled cleanly & tested with exact default 1.5s optional timeout):
            // Parent timeout = 2_000ms, primary takes 1_200ms (800ms remaining -> 800 - 350 = 450ms < 1_500ms!).
            // Without deadline propagation, 1_200 + 1_500 = 2_700ms > 2_000ms would fire parent timeout and throw IOException!
            // With deadline propagation, optional fallback is capped at ~450ms and completes cleanly BEFORE 2_000ms!
            val boundedKickHits = AtomicInteger(0)
            val boundedBiliHits = AtomicInteger(0)
            val boundedDouyinHits = AtomicInteger(0)
            val boundedKickCanceled = AtomicBoolean(false)
            val boundedBiliCanceled = AtomicBoolean(false)
            val boundedDouyinCanceled = AtomicBoolean(false)
            val (boundedKick, boundedBili, boundedDouyin) = buildSlowPrimaryExtractors(
                primaryDelayMs = 1_200L,
                kickFallbackHits = boundedKickHits,
                biliFallbackHits = boundedBiliHits,
                douyinFallbackHits = boundedDouyinHits,
                kickCanceled = boundedKickCanceled,
                biliCanceled = boundedBiliCanceled,
                douyinCanceled = boundedDouyinCanceled
            )

            val boundedStartNs = System.nanoTime()
            val boundedResults = coroutineScope {
                listOf(
                    async(Dispatchers.IO) {
                        LivePlatformRegistry(listOf(boundedKick, failingPeer)).apply {
                            crossPlatformQueryTimeoutMs = 2_000L
                        }.getAggregatedPopularRooms(1)
                    },
                    async(Dispatchers.IO) {
                        LivePlatformRegistry(listOf(boundedBili, failingPeer)).apply {
                            crossPlatformQueryTimeoutMs = 2_000L
                        }.getAggregatedPopularRooms(1)
                    },
                    async(Dispatchers.IO) {
                        LivePlatformRegistry(listOf(boundedDouyin, failingPeer)).apply {
                            crossPlatformQueryTimeoutMs = 2_000L
                        }.getAggregatedPopularRooms(1)
                    }
                ).awaitAll()
            }
            val boundedElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - boundedStartNs)

            assertTrue(
                "Deadline-bounded optional fallbacks must finish before 2_000ms parent timeout (took ${boundedElapsedMs}ms)",
                boundedElapsedMs < 1_950L
            )
            assertTrue("Kick slow valid-empty primary must return emptyList()", boundedResults[0].isEmpty())
            assertTrue("Bilibili slow valid-empty primary must return emptyList()", boundedResults[1].isEmpty())
            assertTrue("Douyin slow valid-empty primary must return emptyList()", boundedResults[2].isEmpty())

            val cancelWaitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
            while ((!boundedKickCanceled.get() || !boundedBiliCanceled.get() || !boundedDouyinCanceled.get()) &&
                System.nanoTime() < cancelWaitDeadline
            ) {
                delay(20L)
            }
            assertTrue("Kick optional fallback should be attempted and canceled within remaining budget", boundedKickHits.get() == 1 && boundedKickCanceled.get())
            assertTrue("Bilibili optional fallback should be attempted and canceled within remaining budget", boundedBiliHits.get() == 1 && boundedBiliCanceled.get())
            assertTrue("Douyin optional fallback should be attempted and canceled within remaining budget", boundedDouyinHits.get() == 1 && boundedDouyinCanceled.get())

            // Case 2 (Remaining budget exhausted below safety margin -> optional fallback SKIPPED with 0 HTTP hits!):
            // Parent timeout = 1_200ms, primary takes 900ms (~300ms remaining <= 350ms safety margin -> budget = 0ms!).
            val skippedKickHits = AtomicInteger(0)
            val skippedBiliHits = AtomicInteger(0)
            val skippedDouyinHits = AtomicInteger(0)
            val (skippedKick, skippedBili, skippedDouyin) = buildSlowPrimaryExtractors(
                primaryDelayMs = 900L,
                kickFallbackHits = skippedKickHits,
                biliFallbackHits = skippedBiliHits,
                douyinFallbackHits = skippedDouyinHits,
                kickCanceled = AtomicBoolean(false),
                biliCanceled = AtomicBoolean(false),
                douyinCanceled = AtomicBoolean(false)
            )

            val skippedResults = coroutineScope {
                listOf(
                    async(Dispatchers.IO) {
                        LivePlatformRegistry(listOf(skippedKick, failingPeer)).apply {
                            crossPlatformQueryTimeoutMs = 1_200L
                        }.getAggregatedPopularRooms(1)
                    },
                    async(Dispatchers.IO) {
                        LivePlatformRegistry(listOf(skippedBili, failingPeer)).apply {
                            crossPlatformQueryTimeoutMs = 1_200L
                        }.getAggregatedPopularRooms(1)
                    },
                    async(Dispatchers.IO) {
                        LivePlatformRegistry(listOf(skippedDouyin, failingPeer)).apply {
                            crossPlatformQueryTimeoutMs = 1_200L
                        }.getAggregatedPopularRooms(1)
                    }
                ).awaitAll()
            }
            assertTrue(skippedResults[0].isEmpty())
            assertTrue(skippedResults[1].isEmpty())
            assertTrue(skippedResults[2].isEmpty())
            assertEquals("Kick must skip optional fallback when remaining budget is below safety margin", 0, skippedKickHits.get())
            assertEquals("Bilibili must skip optional fallback when remaining budget is below safety margin", 0, skippedBiliHits.get())
            assertEquals("Douyin must skip optional fallback when remaining budget is below safety margin", 0, skippedDouyinHits.get())
        }

    @Test
    fun `getAggregatedPopularRoomPage and getCategoryRoomPage propagate atomic hasMore across dedup-empty pages and explicit ends`() =
        runBlocking {
            fun twitchEdge(login: String, cursor: String): String = """
                {
                  "cursor": "$cursor",
                  "node": {
                    "id": "id_$login",
                    "title": "Live $login",
                    "type": "live",
                    "viewersCount": 5000,
                    "previewImageURL": "https://static-cdn.jtvnw.net/$login.jpg",
                    "broadcaster": { "id": "b_$login", "login": "$login", "displayName": "$login", "profileImageURL": "" },
                    "game": { "id": "1", "slug": "valorant", "name": "VALORANT", "displayName": "VALORANT" }
                  }
                }
            """.trimIndent()

            fun twitchClient(isCategory: Boolean): OkHttpClient = jsonHttpClient { req ->
                val buf = okio.Buffer()
                req.body?.writeTo(buf)
                val body = buf.readUtf8()
                val streams = when {
                    body.contains("\"after\":\"A\"") ->
                        """{"pageInfo":{"hasNextPage":true},"edges":[${twitchEdge("repeated", "B")}]}"""
                    body.contains("\"after\":\"B\"") ->
                        """{"pageInfo":{"hasNextPage":false},"edges":[${twitchEdge("unique_p3", "C")}]}"""
                    else ->
                        """{"pageInfo":{"hasNextPage":true},"edges":[${twitchEdge("repeated", "A")}]}"""
                }
                if (isCategory) {
                    """{"data":{"game":{"id":"1","slug":"valorant","displayName":"VALORANT","streams":$streams}}}"""
                } else {
                    """{"data":{"streams":$streams}}"""
                }
            }

            // 1) Single-platform Twitch popular & category pages preserve exact RoomPageResult(rooms, hasMore)
            val singleTwitch = TwitchExtractor(httpClient = twitchClient(isCategory = false))
            val singleRegistry = LivePlatformRegistry(listOf(singleTwitch))

            val sp1 = singleRegistry.getAggregatedPopularRoomPage(Platform.TWITCH, 1).getOrThrow()
            assertEquals(listOf("repeated"), sp1.rooms.map { it.roomId })
            assertEquals(true, sp1.hasMore)

            val sp2 = singleRegistry.getAggregatedPopularRoomPage(Platform.TWITCH, 2).getOrThrow()
            assertTrue(sp2.rooms.isEmpty())
            assertEquals(true, sp2.hasMore)

            val sp3 = singleRegistry.getAggregatedPopularRoomPage(Platform.TWITCH, 3).getOrThrow()
            assertEquals(listOf("unique_p3"), sp3.rooms.map { it.roomId })
            assertEquals(false, sp3.hasMore)

            val catTwitch = TwitchExtractor(httpClient = twitchClient(isCategory = true))
            val catRegistry = LivePlatformRegistry(listOf(catTwitch))
            val valorant = LiveCategory(Platform.TWITCH, id = "valorant", parentId = "twitch_top", name = "VALORANT")

            val cp1 = catRegistry.getCategoryRoomPage(valorant, 1).getOrThrow()
            assertEquals(listOf("repeated"), cp1.rooms.map { it.roomId })
            assertEquals(true, cp1.hasMore)
            val cp2 = catRegistry.getCategoryRoomPage(valorant, 2).getOrThrow()
            assertTrue(cp2.rooms.isEmpty())
            assertEquals(true, cp2.hasMore)
            val cp3 = catRegistry.getCategoryRoomPage(valorant, 3).getOrThrow()
            assertEquals(listOf("unique_p3"), cp3.rooms.map { it.roomId })
            assertEquals(false, cp3.hasMore)

            // 2) Aggregated "All" (platform == null): Twitch dedup-empty Page 2 + empty Bilibili + failing Huya
            //    MUST still report hasMore = true so Page 3 reaches [unique_p3]!
            val aggTwitch = TwitchExtractor(httpClient = twitchClient(isCategory = false))
            val aggRegistry = LivePlatformRegistry(
                listOf(
                    aggTwitch,
                    FakePlatformExtractor(
                        platform = Platform.BILIBILI,
                        onGetPopularRooms = { page ->
                            if (page == 1) Result.success(listOf(sampleRoom(Platform.BILIBILI, "b1")))
                            else Result.success(emptyList())
                        }
                    ),
                    FakePlatformExtractor(
                        platform = Platform.HUYA,
                        onGetPopularRooms = { Result.failure(IOException("Huya down")) }
                    )
                )
            )

            val allP1 = aggRegistry.getAggregatedPopularRoomPage(platform = null, page = 1).getOrThrow()
            assertEquals(listOf("bilibili:b1", "twitch:repeated"), allP1.rooms.map { it.uniqueKey })
            assertEquals(true, allP1.hasMore)

            val allP2 = aggRegistry.getAggregatedPopularRoomPage(platform = null, page = 2).getOrThrow()
            assertTrue("Aggregated Page 2 should have empty rooms when Bilibili is empty and Twitch deduped", allP2.rooms.isEmpty())
            assertEquals("Aggregated Page 2 MUST report hasMore = true because Twitch confirmed cursor B", true, allP2.hasMore)

            val allP3 = aggRegistry.getAggregatedPopularRoomPage(platform = null, page = 3).getOrThrow()
            assertEquals(listOf("twitch:unique_p3"), allP3.rooms.map { it.uniqueKey })

            // 3) Aggregated "All": Twitch reaches explicit end (hasMore=false), Bilibili returns rooms -> overall hasMore=true!
            val endedTwitch = TwitchExtractor(
                httpClient = jsonHttpClient {
                    """{"data":{"streams":{"pageInfo":{"hasNextPage":false},"edges":[]}}}"""
                }
            )
            val mixedRegistry = LivePlatformRegistry(
                listOf(
                    endedTwitch,
                    FakePlatformExtractor(
                        platform = Platform.BILIBILI,
                        onGetPopularRooms = { Result.success(listOf(sampleRoom(Platform.BILIBILI, "b_active"))) }
                    )
                )
            )
            val mixedP1 = mixedRegistry.getAggregatedPopularRoomPage(platform = null, page = 1).getOrThrow()
            assertEquals(listOf("bilibili:b_active"), mixedP1.rooms.map { it.uniqueKey })
            assertEquals(true, mixedP1.hasMore)

            // 4) Aggregated "All": All platforms reach explicit end (no extractor supports page 2) -> hasMore = false!
            val endedOnlyRegistry = LivePlatformRegistry(
                listOf(
                    TwitchExtractor(
                        httpClient = jsonHttpClient {
                            """{"data":{"streams":{"pageInfo":{"hasNextPage":false},"edges":[${twitchEdge("last_twitch", "Z")}]}}}"""
                        }
                    ),
                    KuaishouExtractor(
                        httpClient = jsonHttpClient { """{"data":{"result":1,"list":[]}}""" }
                    )
                )
            )
            val endedP1 = endedOnlyRegistry.getAggregatedPopularRoomPage(platform = null, page = 1).getOrThrow()
            assertEquals(listOf("twitch:last_twitch"), endedP1.rooms.map { it.uniqueKey })
            assertEquals("When every platform ends at page 1 (none supports page 2), hasMore must be false", false, endedP1.hasMore)

            // 5) All active platforms fail -> Result.failure(IOException)
            val failRegistry = LivePlatformRegistry(
                listOf(
                    FakePlatformExtractor(
                        platform = Platform.BILIBILI,
                        onGetPopularRooms = { Result.failure(IOException("Bilibili offline")) }
                    )
                )
            )
            assertTrue(
                failRegistry.getAggregatedPopularRoomPage(platform = null, page = 1).exceptionOrNull() is IOException
            )
        }
}
