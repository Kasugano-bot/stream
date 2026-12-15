package io.github.kasuganobot.stream.platform.douyin

import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.StreamFormat
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.platform.PlatformAuthStore
import io.github.kasuganobot.stream.core.platform.QrPollStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import java.util.Base64
import java.util.Collections

class DouyinLiveNetworkTest {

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
    fun `live Douyin ttwid categories popular rooms H5 reflow stream byte-probe and protobuf Danmaku succeed`() =
        runBlocking {
            assumeFalse(
                "Skip live domestic CDN probe on overseas GitHub Actions runner unless RUN_LIVE_TESTS=true",
                System.getenv("GITHUB_ACTIONS") == "true" && System.getenv("RUN_LIVE_TESTS") != "true"
            )

            DouyinCookieHelper.clearMemoryCaches()
            val authStore = InMemoryAuthStore()
            val extractor = DouyinExtractor(authStore = authStore)

            // 1. Verify live ttwid bootstrap against ttwid.bytedance.com
            val ttwid = DouyinCookieHelper.getOrFetchTtwid(
                httpClient = NetworkClientFactory.apiClient,
                forceRefresh = true
            )
            assertTrue("Expected non-empty ttwid from ByteDance union/register, got: '$ttwid'", ttwid.length > 20)

            // 2. Verify live getCategories(), getPopularRooms(1) & (2), and getCategoryRooms()
            val categoriesRes = extractor.getCategories()
            assertTrue("getCategories() failed: ${categoriesRes.exceptionOrNull()}", categoriesRes.isSuccess)
            val categoryGroups = categoriesRes.getOrThrow()
            assertTrue("Expected non-empty Douyin category groups", categoryGroups.isNotEmpty())
            assertTrue(categoryGroups.all { it.platform == Platform.DOUYIN && it.children.isNotEmpty() })

            val pop1Res = extractor.getPopularRooms(1)
            assertTrue("getPopularRooms(1) failed: ${pop1Res.exceptionOrNull()}", pop1Res.isSuccess)
            val pop1Rooms = pop1Res.getOrThrow()
            assertTrue("Expected non-empty popular page 1 rooms", pop1Rooms.isNotEmpty())

            val pop2Res = extractor.getPopularRooms(2)
            assertTrue("getPopularRooms(2) failed: ${pop2Res.exceptionOrNull()}", pop2Res.isSuccess)
            val pop2Rooms = pop2Res.getOrThrow()
            assertTrue("Expected non-empty popular page 2 rooms", pop2Rooms.isNotEmpty())
            val page1Ids = pop1Rooms.map { it.roomId }.toSet()
            assertTrue(
                "Expected popular page 2 to include distinct rooms from page 1",
                pop2Rooms.any { it.roomId !in page1Ids }
            )

            val sampleCategory = categoryGroups
                .flatMap { it.children }
                .firstOrNull { !it.name.startsWith("全部") && it.id.endsWith(",1") }
                ?: categoryGroups.first().children.first()
            val catRoomsRes = extractor.getCategoryRooms(sampleCategory, 1)
            assertTrue(
                "getCategoryRooms(${sampleCategory.name}) failed: ${catRoomsRes.exceptionOrNull()}",
                catRoomsRes.isSuccess
            )
            assertTrue("Expected non-empty category rooms", catRoomsRes.getOrThrow().isNotEmpty())

            // Pick a high-traffic active room for room detail, stream byte-probe, reflow, and Danmaku WS!
            val candidateRooms = pop1Rooms
                .filter { it.status == LiveStatus.LIVE && it.roomId.isNotBlank() }
                .sortedByDescending { it.viewerCount }
            assertTrue("Expected at least one LIVE popular room", candidateRooms.isNotEmpty())

            var verifiedDetail = candidateRooms.first()
            var verifiedStream = extractor.resolvePlayableStream(verifiedDetail.roomId).getOrNull()
            for (cand in candidateRooms.take(5)) {
                val det = extractor.getRoomDetail(cand.roomId).getOrNull() ?: continue
                if (det.status != LiveStatus.LIVE) continue
                val str = extractor.resolvePlayableStream(cand.roomId).getOrNull() ?: continue
                verifiedDetail = det
                verifiedStream = str
                break
            }

            val playable = verifiedStream
            assertNotNull("Failed to resolve playable stream on top live Douyin rooms", playable)
            playable!!

            assertEquals(LiveStatus.LIVE, verifiedDetail.status)
            assertTrue("Expected permanent web_rid", verifiedDetail.roomId.isNotBlank())
            assertTrue(
                "Expected 19-digit session realRoomId, got ${verifiedDetail.realRoomId}",
                verifiedDetail.realRoomId.length >= 17 && verifiedDetail.realRoomId.all(Char::isDigit)
            )
            assertTrue(playable.qualities.isNotEmpty())
            assertTrue(playable.lines.isNotEmpty())
            assertTrue(playable.candidateUrls.isNotEmpty())
            assertTrue("Expected https:// stream URL, got ${playable.url}", playable.url.startsWith("https://"))
            assertEquals("https://live.douyin.com/", playable.headers["Referer"])
            assertEquals(DouyinCrypto.DOUYIN_USER_AGENT, playable.headers["User-Agent"])

            // 3. Real HTTP GET byte-probe confirming HTTP 200 and FLV\x01 (or #EXTM3U if HLS)!
            val reqBuilder = Request.Builder()
                .url(playable.url)
                .get()
            for ((hk, hv) in playable.headers) {
                reqBuilder.header(hk, hv)
            }
            NetworkClientFactory.streamCallFactory.newCall(reqBuilder.build()).execute().use { resp ->
                assertTrue(
                    "Live stream GET failed with HTTP ${resp.code} on ${playable.url}",
                    resp.code in listOf(200, 206)
                )
                val firstBytes = ByteArray(64)
                val source = resp.body.source()
                var totalRead = 0
                while (totalRead < 16) {
                    val n = source.read(firstBytes, totalRead, firstBytes.size - totalRead)
                    if (n <= 0) break
                    totalRead += n
                }
                assertTrue("Expected >= 7 stream header bytes, got $totalRead", totalRead >= 7)
                if (playable.format == StreamFormat.FLV) {
                    // Verify FLV\x01 magic: 0x46 ('F'), 0x4C ('L'), 0x56 ('V'), 0x01
                    assertEquals(0x46.toByte(), firstBytes[0])
                    assertEquals(0x4C.toByte(), firstBytes[1])
                    assertEquals(0x56.toByte(), firstBytes[2])
                    assertEquals(0x01.toByte(), firstBytes[3])
                } else {
                    val prefix = String(firstBytes, 0, totalRead, Charsets.UTF_8).trimStart()
                    assertTrue("Expected #EXTM3U HLS playlist header, got: $prefix", prefix.startsWith("#EXTM3U"))
                }
            }

            // 4. Live zero-cookie H5 reflow/info verification using 19-digit realRoomId!
            val freshExtractor = DouyinExtractor()
            freshExtractor.clearMemoryCaches()
            val reflowDetailRes = freshExtractor.getRoomDetail(verifiedDetail.realRoomId)
            assertTrue(
                "H5 reflow getRoomDetail(${verifiedDetail.realRoomId}) failed: ${reflowDetailRes.exceptionOrNull()}",
                reflowDetailRes.isSuccess
            )
            val reflowDetail = reflowDetailRes.getOrThrow()
            assertEquals("H5 reflow must upgrade roomId to permanent web_rid", verifiedDetail.roomId, reflowDetail.roomId)
            assertEquals(verifiedDetail.realRoomId, reflowDetail.realRoomId)
            assertEquals(LiveStatus.LIVE, reflowDetail.status)

            val reflowStreamRes = freshExtractor.resolvePlayableStream(verifiedDetail.realRoomId)
            assertTrue(
                "H5 reflow resolvePlayableStream failed: ${reflowStreamRes.exceptionOrNull()}",
                reflowStreamRes.isSuccess
            )
            assertTrue(reflowStreamRes.getOrThrow().url.startsWith("https://"))

            // 5. Live DouyinDanmakuClient WebSocket connection (~8s) verifying Connected + Popularity/Message frames!
            val danmakuClient = extractor.createDanmakuClient(verifiedDetail) as DouyinDanmakuClient
            val receivedEvents = Collections.synchronizedList(ArrayList<DanmakuEvent>())
            val collectorJob = launch {
                danmakuClient.events.collect { ev ->
                    receivedEvents.add(ev)
                }
            }
            // Ensure collector is subscribed before connect()
            delay(50L)

            try {
                danmakuClient.connect()
                val gotLiveFrames = withTimeoutOrNull(8_500L) {
                    while (true) {
                        val snap = synchronized(receivedEvents) { receivedEvents.toList() }
                        val hasConnected = snap.any { it is DanmakuEvent.Connected }
                        val liveFrameCount = snap.count {
                            it is DanmakuEvent.Message || it is DanmakuEvent.Popularity
                        }
                        // Wait until Connected AND we receive at least one WS frame (or >1 popularity/chat event)
                        if (hasConnected && (snap.any { it is DanmakuEvent.Message } || liveFrameCount >= 2)) {
                            return@withTimeoutOrNull true
                        }
                        delay(200L)
                    }
                    @Suppress("UNREACHABLE_CODE")
                    false
                } ?: false

                val finalSnap = synchronized(receivedEvents) { receivedEvents.toList() }
                assertTrue(
                    "Expected DanmakuEvent.Connected in live Douyin WS events, got: $finalSnap",
                    finalSnap.any { it is DanmakuEvent.Connected }
                )
                assertTrue(
                    "Expected Popularity or Message frames from Douyin WS, got: $finalSnap",
                    gotLiveFrames || finalSnap.any { it is DanmakuEvent.Popularity || it is DanmakuEvent.Message }
                )
            } finally {
                danmakuClient.disconnect()
                collectorJob.cancel()
            }
            assertFalse("Danmaku scope must be cancelled after disconnect()", danmakuClient.isScopeActiveForTest)
        }

    @Test
    fun `live Douyin Passport Pure-HTTP QR login createQrLoginSession and pollQrLoginSession succeed`() =
        runBlocking {
            assumeFalse(
                "Skip live domestic Passport probe on overseas GitHub Actions runner unless RUN_LIVE_TESTS=true",
                System.getenv("GITHUB_ACTIONS") == "true" && System.getenv("RUN_LIVE_TESTS") != "true"
            )

            val extractor = DouyinExtractor(authStore = InMemoryAuthStore())
            val sessionRes = extractor.createQrLoginSession()
            assertTrue(
                "Live createQrLoginSession() against login.douyin.com failed: ${sessionRes.exceptionOrNull()}",
                sessionRes.isSuccess
            )
            val session = sessionRes.getOrThrow()
            assertEquals(Platform.DOUYIN, session.platform)
            assertTrue("Expected non-blank pollKey", session.pollKey.isNotBlank())

            if (session.qrContentUrl.startsWith(DouyinQrLoginClient.DATA_URI_PNG_PREFIX)) {
                val rawB64 = session.qrContentUrl.removePrefix(DouyinQrLoginClient.DATA_URI_PNG_PREFIX)
                val pngBytes = Base64.getDecoder().decode(rawB64)
                assertTrue("Decoded QR PNG should be > 200 bytes", pngBytes.size > 200)
                assertTrue(DouyinQrLoginClient.hasPngSignature(pngBytes))
            } else {
                assertTrue(
                    "Expected data:image/png;base64,... or https:// QR URL, got: ${session.qrContentUrl}",
                    session.qrContentUrl.startsWith("https://")
                )
            }

            val pollRes = extractor.pollQrLoginSession(session)
            assertTrue(
                "Live pollQrLoginSession() against login.douyin.com failed: ${pollRes.exceptionOrNull()}",
                pollRes.isSuccess
            )
            assertEquals(
                "Unscanned fresh QR session must return WaitingScan",
                QrPollStatus.WaitingScan,
                pollRes.getOrThrow()
            )
        }
}
