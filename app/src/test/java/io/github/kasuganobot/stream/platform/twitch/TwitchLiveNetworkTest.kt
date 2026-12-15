package io.github.kasuganobot.stream.platform.twitch

import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.model.StreamFormat
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Collections
import java.util.Locale

class TwitchLiveNetworkTest {

    companion object {
        private val extractor = TwitchExtractor()
    }

    @Test
    fun liveDiscovery_popularPaginationCategoriesCategoryStreamsAndBilingualSearch() = runBlocking {
        assumeTwitchReachable("gql.twitch.tv", 443)

        // 1) Popular rooms page 1 & page 2
        val popPage1 = unwrapOrAssumeReachable("getPopularRooms(1)") { extractor.getPopularRooms(page = 1) }
        val popPage2 = unwrapOrAssumeReachable("getPopularRooms(2)") { extractor.getPopularRooms(page = 2) }
        assertTrue("Expected >= 15 popular Twitch streams on page 1, got ${popPage1.size}", popPage1.size >= 15)
        assertTrue("Expected non-empty popular Twitch streams on page 2, got ${popPage2.size}", popPage2.isNotEmpty())

        for (room in popPage1) {
            assertEquals(Platform.TWITCH, room.platform)
            assertEquals("roomId must be normalized lowercase login", room.roomId.lowercase(Locale.ROOT), room.roomId)
            assertEquals(room.roomId, room.realRoomId)
            assertTrue("Expected valid Twitch login ${room.roomId}", room.roomId.matches(Regex("^[a-z0-9_]{2,25}$")))
            assertTrue("Expected non-blank channelId in extraData", !room.extraData["channelId"].isNullOrBlank())
            assertTrue("Expected HTTPS 640x360 coverUrl, got ${room.coverUrl}", room.coverUrl.startsWith("https://"))
        }

        val popOverlap = popPage1.map { it.roomId }.intersect(popPage2.map { it.roomId }.toSet())
        assertTrue("Expected zero duplicate rooms across popular page 1 & page 2, got $popOverlap", popOverlap.isEmpty())

        // 2) Top 60 categories & per-category paginated streams
        val categoryGroups = unwrapOrAssumeReachable("getCategories()") { extractor.getCategories() }
        assertEquals(1, categoryGroups.size)
        val topGroup = categoryGroups.first()
        assertEquals("twitch_top", topGroup.id)
        assertEquals("热门品类", topGroup.name)
        assertTrue("Expected >= 40 top categories (target 60), got ${topGroup.children.size}", topGroup.children.size >= 40)

        val targetCat = topGroup.children.firstOrNull { it.id == "just-chatting" || it.id == "league-of-legends" }
            ?: topGroup.children.first()
        val catPage1 = unwrapOrAssumeReachable("getCategoryRooms(${targetCat.id}, 1)") {
            extractor.getCategoryRooms(targetCat, page = 1)
        }
        val catPage2 = unwrapOrAssumeReachable("getCategoryRooms(${targetCat.id}, 2)") {
            extractor.getCategoryRooms(targetCat, page = 2)
        }
        assertTrue("Expected non-empty category page 1 for ${targetCat.id}", catPage1.isNotEmpty())
        assertTrue("Expected non-empty category page 2 for ${targetCat.id}", catPage2.isNotEmpty())
        val catOverlap = catPage1.map { it.roomId }.intersect(catPage2.map { it.roomId }.toSet())
        assertTrue("Expected zero overlap between category page 1 & page 2, got $catOverlap", catOverlap.isEmpty())

        // 3) Chinese & English search + stateless pagination
        val cnSearch = unwrapOrAssumeReachable("searchRooms(英雄联盟, 1)") {
            extractor.searchRooms("英雄联盟", page = 1)
        }
        assertTrue("Expected non-empty search results for Chinese keyword 英雄联盟", cnSearch.isNotEmpty())
        assertLiveSortedBeforeOfflineForNonExactMatches(cnSearch, "英雄联盟")

        val enSearchP1 = unwrapOrAssumeReachable("searchRooms(valorant, 1)") {
            extractor.searchRooms("valorant", page = 1)
        }
        val enSearchP2 = unwrapOrAssumeReachable("searchRooms(valorant, 2)") {
            extractor.searchRooms("valorant", page = 2)
        }
        assertTrue("Expected non-empty English search page 1", enSearchP1.isNotEmpty())
        assertTrue("Expected non-empty stateless English search page 2", enSearchP2.isNotEmpty())
    }

    @Test
    fun liveRoomDetail_andUsherV2MasterPlusChildHlsPlaylistVerification() = runBlocking {
        assumeTwitchReachable("gql.twitch.tv", 443)
        assumeTwitchReachable("usher.ttvnw.net", 443)

        val popular = unwrapOrAssumeReachable("getPopularRooms(1)") { extractor.getPopularRooms(1) }
        assertTrue(popular.isNotEmpty())

        var verifiedRoom: LiveRoom? = null
        var verifiedStream: PlayableStream? = null
        var lastError: Throwable? = null

        for (candidate in popular.take(4)) {
            try {
                val detail = extractor.getRoomDetail("https://www.twitch.tv/${candidate.roomId}").getOrThrow()
                if (detail.status == LiveStatus.LIVE) {
                    val stream = extractor.resolvePlayableStream(detail.roomId).getOrThrow()
                    verifiedRoom = detail
                    verifiedStream = stream
                    break
                }
            } catch (t: Throwable) {
                lastError = t
            }
        }

        if (verifiedRoom == null && lastError is IOException) {
            Assume.assumeNoException("Skip live Twitch Usher stream probe due to transient network error", lastError)
        }

        val detail = verifiedRoom
            ?: throw AssertionError("Failed to resolve an active live Twitch stream from top 4 popular channels", lastError)
        val stream = verifiedStream!!

        assertEquals(LiveStatus.LIVE, detail.status)
        assertEquals(StreamFormat.HLS, stream.format)
        assertNull("expiresAtEpochSec must be null", stream.expiresAtEpochSec)
        assertTrue("Expected multiple sorted HLS qualities, got ${stream.qualities}", stream.qualities.isNotEmpty())
        assertNotEquals("Default quality must NEVER be audio_only", "audio_only", stream.currentQuality.id)
        assertEquals("https://player.twitch.tv/", stream.headers["Referer"])
        assertEquals("https://player.twitch.tv", stream.headers["Origin"])
        assertTrue("Expected child playlist HTTPS URL, got ${stream.url}", stream.url.startsWith("https://"))

        // If audio_only is present, it must sit strictly at the very end of the quality list
        val audioIdx = stream.qualities.indexOfFirst { it.id == "audio_only" }
        if (audioIdx >= 0) {
            assertEquals("audio_only must be placed last in qualities", stream.qualities.lastIndex, audioIdx)
        }

        // Probe actual child Media .m3u8 playlist over HTTPS -> must return HTTP 200 & #EXTM3U
        assertChildHlsExtM3uHttp200(stream.url, stream.headers)
    }

    @Test
    fun liveAnonymousIrcDanmaku_connectsHandshakeAndEmitsConnectedPlusPopularity() = runBlocking {
        assumeTwitchReachable("gql.twitch.tv", 443)
        assumeTwitchReachable("irc-ws.chat.twitch.tv", 443)

        val popular = unwrapOrAssumeReachable("getPopularRooms(1)") { extractor.getPopularRooms(1) }
            .sortedByDescending { it.viewerCount }
        assertTrue(popular.isNotEmpty())

        val targetRooms = popular.take(2)
        val connectedSignal = CompletableDeferred<Boolean>()
        val popularitySignal = CompletableDeferred<Long>()
        val messageSignal = CompletableDeferred<DanmakuEvent.Message>()
        val errors = Collections.synchronizedList(ArrayList<String>())

        val clients = targetRooms.map { extractor.createDanmakuClient(it) }
        val jobs = clients.map { client ->
            launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                client.events.collect { event ->
                    when (event) {
                        is DanmakuEvent.Connected -> connectedSignal.complete(true)
                        is DanmakuEvent.Popularity -> if (event.count > 0L) popularitySignal.complete(event.count)
                        is DanmakuEvent.Message -> messageSignal.complete(event)
                        is DanmakuEvent.Error -> errors.add(event.reason)
                        else -> Unit
                    }
                }
            }
        }

        try {
            clients.forEach { it.connect() }

            val didConnect = withTimeoutOrNull(12_000L) { connectedSignal.await() } ?: false
            assertTrue(
                "Expected TwitchDanmakuClient anonymous justinfan WS to emit Connected (errors=$errors)",
                didConnect
            )

            val pop = withTimeoutOrNull(10_000L) { popularitySignal.await() }
            assertNotNull("Expected live Popularity > 0 from Twitch GQL viewerCount poll", pop)
            assertTrue(pop!! > 0L)

            // Best-effort wait up to 6s for a real-time chat message in top-viewer room
            val msg = withTimeoutOrNull(6_000L) { messageSignal.await() }
            if (msg != null) {
                assertEquals(Platform.TWITCH, msg.message.platform)
                assertTrue(msg.message.userName.isNotBlank())
                assertTrue(msg.message.content.isNotBlank())
            }
        } finally {
            clients.forEach { it.disconnect() }
            jobs.forEach { it.cancel() }
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun assertLiveSortedBeforeOfflineForNonExactMatches(rooms: List<LiveRoom>, keyword: String) {
        val exactLower = keyword.trim().lowercase(Locale.ROOT)
        var seenOffline = false
        for (room in rooms) {
            if (room.roomId == exactLower) continue
            if (room.status == LiveStatus.OFFLINE) {
                seenOffline = true
            } else if (room.status == LiveStatus.LIVE) {
                assertFalse("Non-exact LIVE rooms must precede OFFLINE rooms", seenOffline)
            }
        }
    }

    private fun assertChildHlsExtM3uHttp200(url: String, headers: Map<String, String>) {
        val reqBuilder = Request.Builder().url(url).get()
        for ((k, v) in headers) {
            reqBuilder.header(k, v)
        }
        try {
            NetworkClientFactory.streamCallFactory.newCall(reqBuilder.build()).execute().use { resp ->
                assertEquals("Expected HTTP 200 on Twitch child Media .m3u8: $url", 200, resp.code)
                val body = resp.body.string().trimStart()
                assertTrue(
                    "Expected Twitch child HLS playlist to begin with #EXTM3U, got: ${body.take(120)}",
                    body.startsWith("#EXTM3U")
                )
                assertTrue(
                    "Expected #EXTINF media segments inside Twitch child HLS playlist",
                    body.contains("#EXTINF:")
                )
            }
        } catch (ioe: IOException) {
            Assume.assumeNoException("Skip child CDN playlist probe due to transient network timeout", ioe)
        }
    }

    private suspend fun <T> unwrapOrAssumeReachable(label: String, call: suspend () -> Result<T>): T {
        val res = call()
        res.exceptionOrNull()?.let { err ->
            if (err is IOException) {
                Assume.assumeNoException("Skip live Twitch test ($label) due to network unavailability", err)
            }
            throw err
        }
        return res.getOrThrow()
    }

    private fun assumeTwitchReachable(host: String, port: Int) {
        if (System.getenv("GITHUB_ACTIONS") == "true" && System.getenv("RUN_LIVE_TESTS") != "true") {
            Assume.assumeTrue("Skip live network test on CI unless RUN_LIVE_TESTS=true", false)
        }
        val reachable = try {
            Socket().use { sock ->
                sock.connect(InetSocketAddress(host, port), 4_000)
                true
            }
        } catch (_: Throwable) {
            false
        }
        Assume.assumeTrue("Skip live Twitch test because $host:$port is unreachable in current network", reachable)
    }
}
