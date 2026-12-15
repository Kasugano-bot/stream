package io.github.kasuganobot.stream.platform.kick

import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.StreamFormat
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Test

class KickLiveNetworkTest {

    @Test
    fun `live Kick popular categories search room detail AWS IVS Source m3u8 HTTP 200 and Pusher WebSocket Connected succeed`() =
        runBlocking {
            assumeFalse(
                "Skip live network probe when SKIP_LIVE_TESTS=true",
                System.getenv("SKIP_LIVE_TESTS") == "true" ||
                    (System.getenv("GITHUB_ACTIONS") == "true" && System.getenv("RUN_LIVE_TESTS") != "true")
            )

            // Gracefully skip via Assume if overseas Kick endpoints are unreachable or Cloudflare-blocked in current network
            val probeReachable = runCatching {
                val probeReq = Request.Builder()
                    .url("https://kick.com/api/v1/categories")
                    .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                    .header("Accept", "application/json")
                    .header("Origin", "https://kick.com")
                    .header("Referer", "https://kick.com/")
                    .get()
                    .build()
                NetworkClientFactory.apiClient.newCall(probeReq).execute().use { resp ->
                    resp.code == 200
                }
            }.getOrDefault(false)
            assumeTrue("Kick overseas network unreachable from current test host; skipping live probe", probeReachable)

            val extractor = KickExtractor()
            extractor.clearMemoryCaches()

            // 1. Popular Rooms Page 1 & Page 2 (Base64Url cursor pagination)
            val pop1Res = extractor.getPopularRooms(1)
            assertTrue("getPopularRooms(1) failed: ${pop1Res.exceptionOrNull()}", pop1Res.isSuccess)
            val pop1Rooms = pop1Res.getOrThrow()
            assertTrue("Expected non-empty Kick popular page 1 rooms", pop1Rooms.isNotEmpty())

            val pop2Res = extractor.getPopularRooms(2)
            assertTrue("getPopularRooms(2) failed: ${pop2Res.exceptionOrNull()}", pop2Res.isSuccess)
            val pop2Rooms = pop2Res.getOrThrow()
            assertTrue("Expected non-empty Kick popular page 2 rooms", pop2Rooms.isNotEmpty())
            val page1Ids = pop1Rooms.map { it.roomId }.toSet()
            assertTrue(
                "Expected popular page 2 to contain distinct channels from page 1",
                pop2Rooms.any { it.roomId !in page1Ids }
            )

            // 2. Two-Level Categories & Category Rooms
            val catRes = extractor.getCategories()
            assertTrue("getCategories() failed: ${catRes.exceptionOrNull()}", catRes.isSuccess)
            val categoryGroups = catRes.getOrThrow()
            assertTrue("Expected >= 5 Kick parent category groups", categoryGroups.size >= 5)
            assertTrue(categoryGroups.all { it.platform == Platform.KICK && it.children.first().id.startsWith("parent:") })

            val sampleSubcategory = categoryGroups
                .flatMap { it.children }
                .firstOrNull { !it.id.startsWith("parent:") }
                ?: categoryGroups.first().children.first()
            val catRoomsRes = extractor.getCategoryRooms(sampleSubcategory, 1)
            assertTrue(
                "getCategoryRooms(${sampleSubcategory.id}) failed: ${catRoomsRes.exceptionOrNull()}",
                catRoomsRes.isSuccess
            )
            assertTrue("Expected non-empty category rooms", catRoomsRes.getOrThrow().isNotEmpty())

            // 3. Pick an active top LIVE channel for Search, Room Detail, AWS IVS Source .m3u8 HTTP 200 & Pusher WS
            val liveCandidates = pop1Rooms
                .filter { it.status == LiveStatus.LIVE && it.roomId.isNotBlank() }
                .sortedByDescending { it.viewerCount }
            assertTrue("Expected at least one LIVE Kick channel", liveCandidates.isNotEmpty())

            val searchRes = extractor.searchRooms(liveCandidates.first().roomId, 1)
            assertTrue("searchRooms() failed: ${searchRes.exceptionOrNull()}", searchRes.isSuccess)
            assertTrue("Expected non-empty search results", searchRes.getOrThrow().isNotEmpty())
            assertTrue("searchRooms(page=2) must be empty", extractor.searchRooms(liveCandidates.first().roomId, 2).getOrThrow().isEmpty())

            var verifiedDetail = liveCandidates.first()
            var verifiedStream = extractor.resolvePlayableStream(verifiedDetail.roomId).getOrNull()
            for (cand in liveCandidates.take(5)) {
                val det = extractor.getRoomDetail(cand.roomId).getOrNull() ?: continue
                if (det.status != LiveStatus.LIVE) continue
                val stream = extractor.resolvePlayableStream(det.roomId).getOrNull() ?: continue
                verifiedDetail = det
                verifiedStream = stream
                break
            }

            val playable = verifiedStream
            assertNotNull("Failed to resolve AWS IVS playable stream on top live Kick channels", playable)
            playable!!

            // 4. Verify Room Detail chatroomId & channelId and PlayableStream Source quality
            assertEquals(LiveStatus.LIVE, verifiedDetail.status)
            assertTrue("Expected non-blank chatroomId in extraData", !verifiedDetail.extraData["chatroomId"].isNullOrBlank())
            assertTrue("Expected non-blank channelId in extraData", !verifiedDetail.extraData["channelId"].isNullOrBlank())

            assertEquals(Platform.KICK, playable.platform)
            assertEquals(StreamFormat.HLS, playable.format)
            assertNull(playable.expiresAtEpochSec)
            assertTrue("Expected multiple AWS IVS quality tiers", playable.qualities.isNotEmpty())
            assertTrue(
                "Expected top quality to be labeled 原画 (...), got ${playable.currentQuality.name}",
                playable.currentQuality.name.startsWith("原画")
            )
            assertTrue("Expected https:// sub-playlist URL, got ${playable.url}", playable.url.startsWith("https://"))

            // 5. Real HTTP GET probe against AWS IVS Source Media .m3u8 confirming HTTP 200 and #EXTM3U playlist
            val streamReqBuilder = Request.Builder()
                .url(playable.url)
                .get()
            for ((hk, hv) in playable.headers) {
                streamReqBuilder.header(hk, hv)
            }
            NetworkClientFactory.streamCallFactory.newCall(streamReqBuilder.build()).execute().use { resp ->
                assertEquals("AWS IVS Media .m3u8 GET returned HTTP ${resp.code}", 200, resp.code)
                val playlistPreview = resp.body.string()
                assertTrue(
                    "Expected #EXTM3U HLS Media playlist, got: ${playlistPreview.take(120)}",
                    playlistPreview.trimStart().startsWith("#EXTM3U")
                )
                assertTrue(
                    "Expected #EXTINF media segments in resolved child playlist",
                    playlistPreview.contains("#EXTINF:")
                )
            }

            // 6. Live Dynamic Pusher Key Negotiation & WebSocket Subscription -> DanmakuEvent.Connected
            val negotiated = extractor.negotiatePusherCredentials(forceRefresh = true)
            assertTrue("Expected non-blank negotiated Pusher app_key", negotiated.appKey.isNotBlank())
            assertTrue("Expected non-blank negotiated Pusher cluster", negotiated.cluster.isNotBlank())

            val danmakuClient = extractor.createDanmakuClient(verifiedDetail)
            var connected = false
            val job = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                danmakuClient.events.collect { ev ->
                    if (ev is DanmakuEvent.Connected) {
                        connected = true
                    }
                }
            }
            try {
                danmakuClient.connect()
                val awaited = withTimeoutOrNull(12_000L) {
                    while (!connected) {
                        kotlinx.coroutines.delay(50L)
                    }
                    true
                }
                assertTrue(
                    "Expected Pusher WebSocket subscription_succeeded -> DanmakuEvent.Connected within 12s for chatroom ${verifiedDetail.extraData["chatroomId"]}",
                    awaited == true && connected
                )
            } finally {
                danmakuClient.disconnect()
                job.cancel()
            }
        }
}
