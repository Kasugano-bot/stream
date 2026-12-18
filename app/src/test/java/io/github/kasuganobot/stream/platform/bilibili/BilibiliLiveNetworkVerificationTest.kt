package io.github.kasuganobot.stream.platform.bilibili

import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.StreamFormat
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.platform.PlatformAuthStore
import io.github.kasuganobot.stream.core.platform.QrPollStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import java.util.Collections

class BilibiliLiveNetworkVerificationTest {

    private class InMemoryAuthStore : PlatformAuthStore {
        private val state = MutableStateFlow<Map<Platform, String>>(emptyMap())
        override val cookiesFlow: StateFlow<Map<Platform, String>> = state.asStateFlow()

        override fun getCookie(platform: Platform): String = state.value[platform].orEmpty()

        override suspend fun setCookie(platform: Platform, cookie: String) {
            state.value = state.value.toMutableMap().apply { put(platform, cookie) }
        }

        override suspend fun clearCookie(platform: Platform) {
            state.value = state.value.toMutableMap().apply { remove(platform) }
        }
    }

    @Test
    fun `live Bilibili APIs stream reachability and Danmaku WebSocket handshake succeed end to end`() = runBlocking {
        assumeFalse(
            "Skip live domestic CDN probe on overseas GitHub Actions runner unless RUN_LIVE_TESTS=true",
            System.getenv("GITHUB_ACTIONS") == "true" && System.getenv("RUN_LIVE_TESTS") != "true"
        )
        val authStore = InMemoryAuthStore()
        val extractor = BilibiliExtractor(authStore = authStore)

        // 1. Verify buvid3/buvid4 bootstrap & getPopularRooms(1)
        val popularResult = extractor.getPopularRooms(1)
        assertTrue("getPopularRooms(1) failed: ${popularResult.exceptionOrNull()}", popularResult.isSuccess)
        val popularRooms = popularResult.getOrThrow()
        assertTrue("Expected non-empty popular rooms", popularRooms.isNotEmpty())
        val activeRoom = popularRooms.first { it.status == LiveStatus.LIVE }
        assertTrue(activeRoom.roomId.isNotBlank())
        assertTrue(activeRoom.title.isNotBlank())
        assertTrue(activeRoom.streamerName.isNotBlank())
        assertTrue(activeRoom.coverUrl.startsWith("https://"))

        val effectiveCookie = extractor.getEffectiveCookieHeader()
        assertTrue("Expected buvid3 in effective cookie: $effectiveCookie", effectiveCookie.contains("buvid3="))

        // 2. Verify getCategories() & getCategoryRooms() (w_webid + list/WBI signing)
        val categoriesResult = extractor.getCategories()
        assertTrue("getCategories() failed: ${categoriesResult.exceptionOrNull()}", categoriesResult.isSuccess)
        val groups = categoriesResult.getOrThrow()
        assertTrue("Expected category groups", groups.isNotEmpty())
        val sampleCategory = groups.flatMap { it.children }.firstOrNull { it.id == "86" }
            ?: groups.first().children.first()
        val categoryRoomsResult = extractor.getCategoryRooms(sampleCategory, page = 1)
        assertTrue(
            "getCategoryRooms(${sampleCategory.name}) failed: ${categoryRoomsResult.exceptionOrNull()}",
            categoryRoomsResult.isSuccess
        )
        assertTrue("Expected non-empty category rooms", categoryRoomsResult.getOrThrow().isNotEmpty())

        // 3. Verify searchRooms() strips <em> tags cleanly
        val searchResult = extractor.searchRooms("英雄联盟", page = 1)
        assertTrue("searchRooms failed: ${searchResult.exceptionOrNull()}", searchResult.isSuccess)
        val searchedRooms = searchResult.getOrThrow()
        assertTrue("Expected non-empty search results", searchedRooms.isNotEmpty())
        for (room in searchedRooms) {
            assertFalse("Title still contains <em> tag: ${room.title}", room.title.contains("<em", ignoreCase = true))
            assertFalse(
                "Streamer name still contains <em> tag: ${room.streamerName}",
                room.streamerName.contains("<em", ignoreCase = true)
            )
        }

        // 4. Verify getRoomDetail() on short room ID "6" AND active popular room (without room_init!)
        val shortDetailResult = extractor.getRoomDetail("6")
        assertTrue("getRoomDetail(6) failed: ${shortDetailResult.exceptionOrNull()}", shortDetailResult.isSuccess)
        val shortDetail = shortDetailResult.getOrThrow()
        assertEquals("6", shortDetail.roomId)
        assertNotEquals("Short ID '6' must resolve to canonical realRoomId", "6", shortDetail.realRoomId)
        assertTrue(shortDetail.realRoomId.length >= 5)

        val liveDetailResult = extractor.getRoomDetail(activeRoom.roomId)
        assertTrue("getRoomDetail(active) failed: ${liveDetailResult.exceptionOrNull()}", liveDetailResult.isSuccess)
        val liveDetail = liveDetailResult.getOrThrow()
        assertEquals(LiveStatus.LIVE, liveDetail.status)
        assertTrue(liveDetail.streamerName.isNotBlank())

        // 4b. Verify single-POST batch status refresh (Room/get_status_info_by_uids)
        val batchRefreshed = extractor.refreshRoomsStatusBatch(listOf(shortDetail, liveDetail))
        assertNotNull("Expected non-null batch refresh map for rooms with UID", batchRefreshed)
        assertTrue("Expected liveDetail in batch refresh map", batchRefreshed!!.containsKey(liveDetail.roomId))
        assertEquals(LiveStatus.LIVE, batchRefreshed.getValue(liveDetail.roomId).status)

        // 5. Verify resolvePlayableStream() & HTTP 200/206 partial GET reachability with returned headers
        val streamResult = extractor.resolvePlayableStream(activeRoom.roomId)
        assertTrue(
            "resolvePlayableStream(${activeRoom.roomId}) failed: ${streamResult.exceptionOrNull()}",
            streamResult.isSuccess
        )
        val playable = streamResult.getOrThrow()
        assertTrue(playable.qualities.isNotEmpty())
        assertTrue(playable.lines.isNotEmpty())
        assertTrue(playable.candidateUrls.isNotEmpty())
        assertEquals("https://live.bilibili.com/${playable.realRoomId}", playable.headers["Referer"])
        assertTrue(!playable.headers["User-Agent"].isNullOrBlank())

        // Verify non-mcdn nodes rank ahead of any mcdn P2P node
        val firstMcdnIdx = playable.candidateUrls.indexOfFirst { it.line.cdnTag.contains("mcdn") }
        if (firstMcdnIdx >= 0) {
            for (i in 0 until firstMcdnIdx) {
                assertFalse(playable.candidateUrls[i].line.cdnTag.contains("mcdn"))
            }
        }

        // Probe actual CDN stream reachability using returned headers and Range/partial GET
        var reachableCandidateUrl: String? = null
        var reachableStatusCode = 0
        var signaturePreview = ""
        for (candidate in playable.candidateUrls.take(4)) {
            val reqBuilder = Request.Builder()
                .url(candidate.url)
                .header("Range", "bytes=0-1023")
            for ((hk, hv) in playable.headers) {
                reqBuilder.header(hk, hv)
            }
            val probe = runCatching {
                NetworkClientFactory.apiClient.newCall(reqBuilder.build()).execute().use { resp ->
                    val code = resp.code
                    val headBytes = resp.body.byteStream().use { stream ->
                        val buf = ByteArray(32)
                        val n = stream.read(buf)
                        if (n > 0) buf.copyOf(n) else ByteArray(0)
                    }
                    Triple(code, headBytes, candidate.format)
                }
            }.getOrNull()

            if (probe != null && (probe.first == 200 || probe.first == 206) && probe.second.isNotEmpty()) {
                reachableCandidateUrl = candidate.url
                reachableStatusCode = probe.first
                val headStr = String(probe.second, Charsets.ISO_8859_1)
                if (probe.third == StreamFormat.FLV) {
                    assertTrue("Expected FLV magic header, got: $headStr", headStr.startsWith("FLV"))
                } else {
                    assertTrue("Expected HLS #EXTM3U playlist, got: $headStr", headStr.startsWith("#EXTM3U"))
                }
                signaturePreview = headStr.take(7).replace("\n", "\\n")
                break
            }
        }
        assertNotNull(
            "Expected HTTP 200/206 reachable live stream among top candidates for room ${playable.realRoomId}",
            reachableCandidateUrl
        )

        // 6. Verify QR Login session creation & polling (WaitingScan)
        val qrSessionResult = extractor.createQrLoginSession()
        assertTrue("createQrLoginSession failed: ${qrSessionResult.exceptionOrNull()}", qrSessionResult.isSuccess)
        val qrSession = qrSessionResult.getOrThrow()
        assertTrue(qrSession.qrContentUrl.startsWith("https://"))
        assertTrue(qrSession.pollKey.isNotBlank())
        val pollStatusResult = extractor.pollQrLoginSession(qrSession)
        assertTrue("pollQrLoginSession failed: ${pollStatusResult.exceptionOrNull()}", pollStatusResult.isSuccess)
        assertEquals(QrPollStatus.WaitingScan, pollStatusResult.getOrThrow())

        // 7. Verify live WebSocket BilibiliDanmakuClient handshake & events
        val danmakuClient = extractor.createDanmakuClient(liveDetail)
        val collectedEvents = Collections.synchronizedList(ArrayList<DanmakuEvent>())
        val collectJob = launch {
            danmakuClient.events.collect { event ->
                collectedEvents.add(event)
            }
        }

        try {
            danmakuClient.connect()
            val gotHandshakeAndPopularity = withTimeoutOrNull(12_000L) {
                while (true) {
                    val snapshot = synchronized(collectedEvents) { collectedEvents.toList() }
                    val hasConnected = snapshot.any { it is DanmakuEvent.Connected }
                    val hasPopularity = snapshot.any { it is DanmakuEvent.Popularity }
                    if (hasConnected && hasPopularity) {
                        // Linger briefly (up to 1.5s) to also capture live chat messages on busy rooms
                        kotlinx.coroutines.delay(1500L)
                        return@withTimeoutOrNull true
                    }
                    kotlinx.coroutines.delay(100L)
                }
                @Suppress("UNREACHABLE_CODE")
                false
            } ?: false

            val finalEvents = synchronized(collectedEvents) { collectedEvents.toList() }
            assertTrue(
                "Expected Connected + Popularity events from live Bilibili Danmaku WS, got: $finalEvents",
                gotHandshakeAndPopularity
            )
            val popularity = finalEvents.filterIsInstance<DanmakuEvent.Popularity>().first()
            assertTrue("Expected popularity >= 1, got ${popularity.count}", popularity.count >= 1L)

            println(
                "[BilibiliLiveVerification] OK! popular=${popularRooms.size}, categories=${groups.size}, " +
                    "search=${searchedRooms.size}, short6->${shortDetail.realRoomId}, " +
                    "streamHTTP=$reachableStatusCode ($signaturePreview) lines=${playable.lines.size} qualities=${playable.qualities.size}, " +
                    "danmakuEvents=${finalEvents.size} popularity=${popularity.count} " +
                    "liveMsgs=${finalEvents.count { it is DanmakuEvent.Message }}"
            )
        } finally {
            danmakuClient.disconnect()
            collectJob.cancel()
        }
    }
}
