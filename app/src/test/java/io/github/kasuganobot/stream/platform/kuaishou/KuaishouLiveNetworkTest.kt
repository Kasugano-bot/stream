package io.github.kasuganobot.stream.platform.kuaishou

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.awt.Color
import java.awt.image.BufferedImage
import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.model.StreamFormat
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.platform.QrPollStatus
import io.github.kasuganobot.stream.ui.screens.QrCodeGenerator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import okio.BufferedSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.Collections
import javax.imageio.ImageIO

class KuaishouLiveNetworkTest {

    companion object {
        private val extractor = KuaishouExtractor()
    }

    @Test
    fun liveDiscovery_popularCategoriesGameboardNonGameboardCursorAndSearch() = runBlocking {
        skipOnOverseasCiIfDisabled()

        // 1) Popular feed (/live_api/home/list)
        val popular = extractor.getPopularRooms(page = 1).getOrThrow()
        assertTrue("Expected >= 10 popular Kuaishou live rooms, got ${popular.size}", popular.size >= 10)
        assertTrue("Expected page 2 of curated home/list to be empty", extractor.getPopularRooms(2).getOrThrow().isEmpty())

        for (room in popular) {
            assertEquals(LiveStatus.LIVE, room.status)
            assertTrue("Expected non-blank principalId", room.roomId.isNotBlank())
            assertTrue("Expected non-blank streamerName", room.streamerName.isNotBlank())
            assertTrue("Expected non-blank title", room.title.isNotBlank())
            assertTrue("Expected HTTPS coverUrl, got ${room.coverUrl}", room.coverUrl.startsWith("https://"))
            val coverPath = room.coverUrl.substringBefore('?').lowercase()
            if (!room.coverUrl.contains('?')) {
                assertTrue(
                    "Expected valid image extension on normalized cover URL: ${room.coverUrl}",
                    coverPath.endsWith(".jpg") ||
                        coverPath.endsWith(".jpeg") ||
                        coverPath.endsWith(".webp") ||
                        coverPath.endsWith(".png") ||
                        coverPath.endsWith(".gif") ||
                        coverPath.endsWith(".avif")
                )
            }
        }

        // 2) Categories (8 top-level groups, non-empty children)
        val categoryGroups = extractor.getCategories().getOrThrow()
        assertEquals("Expected 8 fixed Kuaishou category groups", 8, categoryGroups.size)
        for (group in categoryGroups) {
            assertTrue(
                "Expected non-empty sub-categories in group ${group.id}(${group.name})",
                group.children.isNotEmpty()
            )
        }

        // 3a) < 7-char gameboard category pagination (e.g. 王者荣耀 1001 or first <7-char game)
        val gameboardCat = categoryGroups
            .flatMap { it.children }
            .firstOrNull { it.id == "1001" }
            ?: categoryGroups.flatMap { it.children }.first { it.id.trim().length < 7 }

        val gbPage1 = extractor.getCategoryRooms(gameboardCat, page = 1).getOrThrow()
        val gbPage2 = extractor.getCategoryRooms(gameboardCat, page = 2).getOrThrow()
        assertTrue("Expected non-empty gameboard page 1 for ${gameboardCat.name}", gbPage1.isNotEmpty())
        assertTrue("Expected non-empty gameboard page 2 for ${gameboardCat.name}", gbPage2.isNotEmpty())
        val gbOverlap = gbPage1.map { it.roomId.lowercase() }.intersect(gbPage2.map { it.roomId.lowercase() }.toSet())
        assertTrue("Expected zero overlap between gameboard page 1 and page 2, got $gbOverlap", gbOverlap.isEmpty())

        // 3b) >= 7-char non-gameboard category cursor pagination (e.g. 娱乐 / 才艺 1000004)
        val nonGameboardCat = categoryGroups
            .flatMap { it.children }
            .firstOrNull { it.id == "1000004" }
            ?: categoryGroups.flatMap { it.children }.first { it.id.trim().length >= 7 }

        val ngPage1 = extractor.getCategoryRooms(nonGameboardCat, page = 1).getOrThrow()
        val ngPage2 = extractor.getCategoryRooms(nonGameboardCat, page = 2).getOrThrow()
        assertTrue("Expected non-empty non-gameboard page 1 for ${nonGameboardCat.name}", ngPage1.isNotEmpty())
        assertTrue("Expected non-empty non-gameboard page 2 with cursor for ${nonGameboardCat.name}", ngPage2.isNotEmpty())
        val ngOverlap = ngPage1.map { it.roomId.lowercase() }.intersect(ngPage2.map { it.roomId.lowercase() }.toSet())
        assertTrue(
            "Expected non-gameboard cursor pagination to yield non-overlapping rooms, got $ngOverlap",
            ngOverlap.isEmpty()
        )

        // 4) Search via /live_api/search/author
        val searchRooms = extractor.searchRooms("王者荣耀", page = 1).getOrThrow()
        assertTrue("Expected non-empty search results for 王者荣耀", searchRooms.isNotEmpty())
        var seenOffline = false
        for (r in searchRooms) {
            if (r.status == LiveStatus.OFFLINE) {
                seenOffline = true
            } else if (r.status == LiveStatus.LIVE) {
                assertFalse("LIVE rooms must be sorted ahead of OFFLINE rooms", seenOffline)
            }
        }
    }

    @Test
    fun liveRoomDetail_playableStreamAvcCodec7ByteProbe_andHlsM3u8Verification() = runBlocking {
        skipOnOverseasCiIfDisabled()

        val popular = extractor.getPopularRooms(1).getOrThrow()
        assertTrue("Expected popular rooms to pick an active stream", popular.isNotEmpty())

        var verifiedRoom: LiveRoom? = null
        var verifiedStream: PlayableStream? = null
        var lastErr: Throwable? = null

        // Pick up to 3 active rooms in case the first streamer went offline mid-test;
        // stop hammering /u/<id> immediately if upstream IP hits temporary errorType=2 rate-limit.
        for (candidateRoom in popular.take(3)) {
            try {
                val detail = extractor.getRoomDetail(candidateRoom.roomId).getOrThrow()
                if (detail.status == LiveStatus.LIVE) {
                    val stream = extractor.resolvePlayableStream(detail.roomId).getOrThrow()
                    verifiedRoom = detail
                    verifiedStream = stream
                    break
                }
            } catch (t: Throwable) {
                lastErr = t
                if (t is KuaishouExtractor.KuaishouRiskControlException) {
                    break
                }
            }
        }

        if (verifiedRoom == null && lastErr is KuaishouExtractor.KuaishouRiskControlException) {
            Assume.assumeNoException(
                "Skip live /u/<id> SSR stream probe under temporary Kuaishou IP rate-limit (errorType=2)",
                lastErr
            )
        }

        val detail = verifiedRoom
            ?: throw AssertionError("Failed to find active live Kuaishou room from top 3 popular entries", lastErr)
        val stream = verifiedStream!!

        assertEquals(LiveStatus.LIVE, detail.status)
        assertTrue("Expected liveStreamId in extraData", !detail.extraData["liveStreamId"].isNullOrBlank())
        assertTrue("Expected HTTPS stream URL, got ${stream.url}", stream.url.startsWith("https://"))
        assertTrue("Expected non-empty qualities", stream.qualities.isNotEmpty())
        assertTrue("Expected non-empty lines", stream.lines.isNotEmpty())
        assertTrue("Expected User-Agent header on stream", !stream.headers["User-Agent"].isNullOrBlank())

        // Byte-probe FLV candidate(s): verify HTTP 200, FLV\x01 magic, and standard AVC codecId == 7 (NOT 12!)
        val flvCandidates = stream.candidateUrls.filter { it.format == StreamFormat.FLV }
        if (flvCandidates.isNotEmpty()) {
            assertFlvAvcCodec7FromLiveCdn(flvCandidates.first().url, flvCandidates.first().headers)
        }

        // Byte-probe HLS candidate if present: verify HTTP 200 and #EXTM3U playlist header
        val hlsCandidate = stream.candidateUrls.firstOrNull { it.format == StreamFormat.HLS }
        if (hlsCandidate != null) {
            assertHlsExtM3uFromLiveCdn(hlsCandidate.url, hlsCandidate.headers)
        }

        assertTrue(
            "Expected at least one verified FLV or HLS candidate",
            flvCandidates.isNotEmpty() || hlsCandidate != null
        )
    }

    @Test
    fun liveDanmakuGuestMobileFeed_connectsAndReceivesPopularityAndComments() = runBlocking {
        skipOnOverseasCiIfDisabled()

        // Pick top high-viewer active rooms so mobile feed immediately yields Connected + Popularity/Messages
        val popular = extractor.getPopularRooms(1).getOrThrow()
            .sortedByDescending { it.viewerCount }
        assertTrue("Expected active popular rooms for danmaku probe", popular.isNotEmpty())

        val targetRooms = popular.take(3)
        val connectedSignal = CompletableDeferred<Boolean>()
        val popularitySignal = CompletableDeferred<Long>()
        val messageSignal = CompletableDeferred<DanmakuEvent.Message>()
        val errors = Collections.synchronizedList(ArrayList<String>())

        val clients = targetRooms.map { extractor.createDanmakuClient(it) }
        val jobs = clients.map { client ->
            launch(Dispatchers.IO) {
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
                "Expected KuaishouDanmakuClient guest mobile feed to emit Connected (errors=$errors)",
                didConnect
            )

            val pop = withTimeoutOrNull(10_000L) { popularitySignal.await() }
            assertNotNull("Expected live Popularity > 0 from Kuaishou mobile feed", pop)
            assertTrue(pop!! > 0L)

            // Wait up to 12s for a live comment across the top-3 highest-traffic rooms
            val msg = withTimeoutOrNull(12_000L) { messageSignal.await() }
            if (msg != null) {
                assertTrue(msg.message.userName.isNotBlank())
                assertTrue(msg.message.content.isNotBlank())
            }
        } finally {
            clients.forEach { it.disconnect() }
            jobs.forEach { it.cancel() }
        }
    }

    @Test
    fun liveQrLogin_createsValidOfficialQrSessionAndLongPollsWaitingScan() = runBlocking {
        skipOnOverseasCiIfDisabled()

        val session = extractor.createQrLoginSession().getOrThrow()
        assertEquals(Platform.KUAISHOU, session.platform)
        assertTrue("Expected non-blank pollKey", session.pollKey.isNotBlank())
        assertTrue("Expected non-blank qrContentUrl", session.qrContentUrl.isNotBlank())

        if (QrCodeGenerator.isBase64PngDataUri(session.qrContentUrl)) {
            val pngBytes = QrCodeGenerator.decodeBase64PngDataUri(session.qrContentUrl)
            assertTrue("Expected official Kuaishou QR PNG > 150B, got ${pngBytes.size}", pngBytes.size > 150)
            val buffered = ImageIO.read(ByteArrayInputStream(pngBytes))
            assertNotNull("Expected ImageIO to decode official Kuaishou QR PNG", buffered)
            val pad = 16
            val canvas = BufferedImage(buffered.width + pad * 2, buffered.height + pad * 2, BufferedImage.TYPE_INT_RGB)
            val g = canvas.createGraphics()
            try {
                g.color = Color.WHITE
                g.fillRect(0, 0, canvas.width, canvas.height)
                g.drawImage(buffered, pad, pad, null)
            } finally {
                g.dispose()
            }
            val w = canvas.width
            val h = canvas.height
            val pixels = canvas.getRGB(0, 0, w, h, null, 0, w)
            val source = RGBLuminanceSource(w, h, pixels)
            val hints = mapOf(DecodeHintType.TRY_HARDER to true)
            val reader = QRCodeReader()
            val decoded = runCatching { reader.decode(BinaryBitmap(HybridBinarizer(source)), hints) }
                .getOrElse { reader.decode(BinaryBitmap(GlobalHistogramBinarizer(source)), hints) }
            assertTrue("Expected scannable QR URL in PNG, got ${decoded.text}", decoded.text.contains("kuaishou.com"))
        } else {
            assertTrue(session.qrContentUrl.contains("kuaishou.com"))
        }

        val t0 = System.currentTimeMillis()
        val pollStatus = extractor.pollQrLoginSession(session).getOrThrow()
        val elapsedMs = System.currentTimeMillis() - t0
        assertEquals(
            "Freshly created Kuaishou QR login session must map 4s long-poll timeout to WaitingScan",
            QrPollStatus.WaitingScan,
            pollStatus
        )
        assertTrue("Expected ~4s bounded long-poll (< 8s), took ${elapsedMs}ms", elapsedMs < 8_000L)
    }

    // -------------------------------------------------------------------------
    // Live Media Stream Byte-Level Verification Helpers
    // -------------------------------------------------------------------------

    private fun assertFlvAvcCodec7FromLiveCdn(url: String, headers: Map<String, String>) {
        val reqBuilder = Request.Builder().url(url).get()
        for ((k, v) in headers) {
            reqBuilder.header(k, v)
        }

        NetworkClientFactory.streamCallFactory.newCall(reqBuilder.build()).execute().use { resp ->
            assertEquals("Expected HTTP 200 on FLV stream: $url", 200, resp.code)
            val source: BufferedSource = resp.body.source()
            assertTrue("Expected >= 13 bytes FLV header", source.request(13L))
            source.request(64L * 1024L)

            val buf = source.buffer
            assertEquals("FLV magic 'F'", 0x46.toByte(), buf[0L])
            assertEquals("FLV magic 'L'", 0x4C.toByte(), buf[1L])
            assertEquals("FLV magic 'V'", 0x56.toByte(), buf[2L])
            assertEquals("FLV version 1", 0x01.toByte(), buf[3L])

            val dataOffset = ((buf[5L].toInt() and 0xFF) shl 24) or
                ((buf[6L].toInt() and 0xFF) shl 16) or
                ((buf[7L].toInt() and 0xFF) shl 8) or
                (buf[8L].toInt() and 0xFF)
            assertTrue("Unexpected FLV dataOffset=$dataOffset", dataOffset in 9..1024)

            var offset = dataOffset.toLong() + 4L // skip PreviousTagSize0
            var observedVideoTags = 0
            while (offset < 256L * 1024L && observedVideoTags < 3) {
                if (!source.request(offset + 12L)) break
                val tagType = buf[offset].toInt() and 0x1F
                val dataSize = ((buf[offset + 1L].toInt() and 0xFF) shl 16) or
                    ((buf[offset + 2L].toInt() and 0xFF) shl 8) or
                    (buf[offset + 3L].toInt() and 0xFF)
                if (tagType == 9 && dataSize >= 1) {
                    val videoByte0 = buf[offset + 11L].toInt() and 0xFF
                    val isExHeader = (videoByte0 and 0x80) != 0
                    val codecId = videoByte0 and 0x0F
                    assertFalse("Expected standard non-ex FLV AVC tag, got byte0=0x${videoByte0.toString(16)}", isExHeader)
                    assertNotEquals(
                        "CRITICAL: Kuaishou legacy HEVC codecId=12 must NEVER be served to Media3 FlvExtractor!",
                        12,
                        codecId
                    )
                    assertEquals(
                        "Expected standard H.264/AVC codecId == 7 in FLV VideoTag",
                        7,
                        codecId
                    )
                    observedVideoTags++
                }
                offset += 11L + dataSize.toLong() + 4L
            }
            assertTrue("Expected at least one VideoTag (type=9) in first 256KB of FLV stream", observedVideoTags > 0)
        }
    }

    private fun assertHlsExtM3uFromLiveCdn(url: String, headers: Map<String, String>) {
        val reqBuilder = Request.Builder().url(url).get()
        for ((k, v) in headers) {
            reqBuilder.header(k, v)
        }

        NetworkClientFactory.streamCallFactory.newCall(reqBuilder.build()).execute().use { resp ->
            assertEquals("Expected HTTP 200 on HLS .m3u8 playlist: $url", 200, resp.code)
            val playlist = resp.body.string().trimStart()
            assertTrue(
                "Expected HLS playlist to begin with #EXTM3U, got: ${playlist.take(120)}",
                playlist.startsWith("#EXTM3U")
            )
        }
    }

    private fun skipOnOverseasCiIfDisabled() {
        Assume.assumeFalse(
            "Skip live domestic CDN probe on overseas GitHub Actions runner unless RUN_LIVE_TESTS=true",
            System.getenv("GITHUB_ACTIONS") == "true" && System.getenv("RUN_LIVE_TESTS") != "true"
        )
    }
}
