package io.github.kasuganobot.stream.platform.huya

import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import io.github.kasuganobot.stream.core.model.DanmakuEvent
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.Collections
import javax.imageio.ImageIO

class HuyaLiveVerificationTest {

    private val extractor = HuyaExtractor()

    @Test
    fun liveDiscovery_popularCategoriesCategoryRoomsAndSearch() = runBlocking {
        Assume.assumeFalse(
            "Skip live domestic CDN probe on overseas GitHub Actions runner unless RUN_LIVE_TESTS=true",
            System.getenv("GITHUB_ACTIONS") == "true" && System.getenv("RUN_LIVE_TESTS") != "true"
        )
        val popular = extractor.getPopularRooms(page = 1).getOrThrow()
        assertTrue("Expected popular Huya rooms on page 1", popular.size >= 10)
        val topRoom = popular.first()
        assertTrue(topRoom.roomId.isNotBlank())
        assertTrue(topRoom.title.isNotBlank())
        assertTrue(topRoom.streamerName.isNotBlank())
        assertTrue(topRoom.coverUrl.startsWith("https://"))
        assertEquals(LiveStatus.LIVE, topRoom.status)

        val categories = extractor.getCategories().getOrThrow()
        assertEquals(4, categories.size)
        val lolCategory = categories.flatMap { it.children }
            .firstOrNull { it.id == "1" || it.name.contains("英雄联盟") }
            ?: categories.first().children.first()
        assertTrue(lolCategory.iconUrl.startsWith("https://"))

        val categoryRooms = extractor.getCategoryRooms(lolCategory, page = 1).getOrThrow()
        assertTrue("Expected live rooms in category ${lolCategory.name}", categoryRooms.isNotEmpty())

        val searchPage1 = extractor.searchRooms("英雄联盟", page = 1).getOrThrow()
        val searchPage2 = extractor.searchRooms("英雄联盟", page = 2).getOrThrow()
        assertTrue("Expected search results on page 1", searchPage1.isNotEmpty())
        assertTrue("Expected search results on page 2", searchPage2.isNotEmpty())
        assertFalse(
            "Expected page 1 and page 2 search results to differ",
            searchPage1.map { it.roomId } == searchPage2.map { it.roomId }
        )
    }

    @Test
    fun liveRoomDetail_numericAndVanitySlugLpl_andSignedFlvMagicBytes() = runBlocking {
        Assume.assumeFalse(
            "Skip live domestic CDN probe on overseas GitHub Actions runner unless RUN_LIVE_TESTS=true",
            System.getenv("GITHUB_ACTIONS") == "true" && System.getenv("RUN_LIVE_TESTS") != "true"
        )
        // 1) Verify vanity slug "lpl" resolves numeric realRoomId and 64-bit lChannelId
        val lplDetail = extractor.getRoomDetail("lpl").getOrThrow()
        assertEquals("lpl", lplDetail.roomId)
        assertTrue(
            "Expected vanity slug lpl to resolve numeric realRoomId, got ${lplDetail.realRoomId}",
            lplDetail.realRoomId.all { it.isDigit() } && lplDetail.realRoomId != "0"
        )
        assertTrue(lplDetail.streamerName.isNotBlank())

        // 2) Pick an active LIVE room from popular feed (plus test lpl stream if currently LIVE)
        val popular = extractor.getPopularRooms(1).getOrThrow()
        val targetLiveRoom = if (lplDetail.status == LiveStatus.LIVE) {
            lplDetail
        } else {
            val activeNumeric = popular.first()
            extractor.getRoomDetail(activeNumeric.roomId).getOrThrow()
        }

        assertEquals(LiveStatus.LIVE, targetLiveRoom.status)
        val channelId = targetLiveRoom.extraData["lChannelId"]?.toLongOrNull() ?: 0L
        assertTrue("Expected 64-bit lChannelId > 0, got $channelId", channelId > 0L)

        // 3) Resolve Origin stream (bitrate == 0) and assert HTTPS, no &ratio=, headers, and FLV 0x46 0x4C 0x56 magic bytes
        val originStream = extractor.resolvePlayableStream(
            roomId = targetLiveRoom.roomId,
            preferredQualityId = "0"
        ).getOrThrow()

        assertEquals(0, originStream.currentQuality.bitrate)
        assertTrue("Expected HTTPS CDN URL, got ${originStream.url}", originStream.url.startsWith("https://"))
        assertFalse("Origin stream must omit &ratio= parameter: ${originStream.url}", originStream.url.contains("ratio="))
        val ua = originStream.headers["User-Agent"]
        assertNotNull("PlayableStream.headers must include User-Agent", ua)
        assertTrue(ua!!.isNotBlank())
        assertTrue(originStream.candidateUrls.isNotEmpty())
        assertEquals(ua, originStream.candidateUrls.first().headers["User-Agent"])

        // Verify blacklisted P2P CDNs (HY/HUYA/HYZJ) are excluded when backbone CDNs exist, and 24h TTL is set
        val lineTags = originStream.lines.map { it.cdnTag.uppercase() }
        if (lineTags.any { it !in HuyaExtractor.BLACKLISTED_P2P_CDNS }) {
            assertTrue(
                "Blacklisted P2P CDNs must be filtered out: $lineTags",
                lineTags.none { it in HuyaExtractor.BLACKLISTED_P2P_CDNS }
            )
        }
        val nowSec = System.currentTimeMillis() / 1000L
        assertNotNull("expiresAtEpochSec must be populated with +24h TTL", originStream.expiresAtEpochSec)
        assertTrue(
            "Expected ~24h expiresAtEpochSec, got ${originStream.expiresAtEpochSec} vs now=$nowSec",
            originStream.expiresAtEpochSec!! >= nowSec + 80_000L
        )

        assertFlvMagicBytesFromLiveCdn(originStream)

        // 4) Also verify non-default positive transcode bitrate appends &ratio=<bitrate> and serves valid FLV magic bytes
        val nonZeroQuality = originStream.qualities.lastOrNull { it.bitrate > 0 }
        if (nonZeroQuality != null) {
            val transcodedStream = extractor.resolvePlayableStream(
                roomId = targetLiveRoom.roomId,
                preferredQualityId = nonZeroQuality.id,
                preferredLineId = originStream.currentLine.id
            ).getOrThrow()
            assertTrue(
                "Lower transcode quality must include &ratio=${nonZeroQuality.bitrate}",
                transcodedStream.url.contains("&ratio=${nonZeroQuality.bitrate}")
            )
            assertFlvMagicBytesFromLiveCdn(transcodedStream)
        }
    }

    @Test
    fun liveDanmakuWebSocket_connectsAndReceivesLiveMessages() = runBlocking {
        Assume.assumeFalse(
            "Skip live domestic CDN probe on overseas GitHub Actions runner unless RUN_LIVE_TESTS=true",
            System.getenv("GITHUB_ACTIONS") == "true" && System.getenv("RUN_LIVE_TESTS") != "true"
        )
        val popular = extractor.getPopularRooms(1).getOrThrow()
        val topRooms = popular.take(3).map { room ->
            extractor.getRoomDetail(room.roomId).getOrThrow()
        }

        val connectedSignal = CompletableDeferred<Boolean>()
        val firstChatMessage = CompletableDeferred<DanmakuEvent.Message>()
        val observedPopularity = Collections.synchronizedList(ArrayList<Long>())

        val clients = topRooms.map { room -> extractor.createDanmakuClient(room) }
        val collectorJobs = clients.map { client ->
            launch(Dispatchers.IO) {
                client.events.collect { event ->
                    when (event) {
                        is DanmakuEvent.Connected -> connectedSignal.complete(true)
                        is DanmakuEvent.Popularity -> observedPopularity.add(event.count)
                        is DanmakuEvent.Message -> firstChatMessage.complete(event)
                        else -> Unit
                    }
                }
            }
        }

        try {
            clients.forEach { it.connect() }

            val didConnect = withTimeoutOrNull(12_000L) { connectedSignal.await() } ?: false
            assertTrue("Expected HuyaDanmakuClient to connect to wss://cdnws.api.huya.com", didConnect)

            val liveMsg = withTimeoutOrNull(25_000L) { firstChatMessage.await() }
            assertNotNull(
                "Expected at least one live chat message (uri=1400) from active top-3 Huya rooms within 25s",
                liveMsg
            )
            assertTrue(liveMsg!!.message.userName.isNotBlank())
            assertTrue(liveMsg.message.content.isNotBlank())
            assertTrue("Expected initial or pushed popularity > 0", observedPopularity.any { it > 0L })
        } finally {
            clients.forEach { it.disconnect() }
            collectorJobs.forEach { it.cancel() }
        }
    }

    @Test
    fun liveQrLogin_udbGeneratesOfficialPngAndPollsWaitingScan() = runBlocking {
        Assume.assumeFalse(
            "Skip live domestic CDN probe on overseas GitHub Actions runner unless RUN_LIVE_TESTS=true",
            System.getenv("GITHUB_ACTIONS") == "true" && System.getenv("RUN_LIVE_TESTS") != "true"
        )
        val session = extractor.createQrLoginSession().getOrThrow()
        assertEquals(Platform.HUYA, session.platform)
        assertTrue("Expected non-blank pollKey", session.pollKey.isNotBlank())
        assertTrue(
            "Expected data:image/png;base64, prefix in qrContentUrl",
            session.qrContentUrl.startsWith(QrCodeGenerator.DATA_IMAGE_PNG_BASE64_PREFIX)
        )

        val pngBytes = QrCodeGenerator.decodeBase64PngDataUri(session.qrContentUrl)
        assertTrue("Expected official Huya QR PNG > 150 bytes, got ${pngBytes.size}", pngBytes.size > 150)
        // Verify full 8-byte PNG file signature + scannable QR code payload via ZXing QRCodeReader
        val expectedPngSig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        for (i in expectedPngSig.indices) {
            assertEquals("PNG signature byte $i mismatch", expectedPngSig[i], pngBytes[i])
        }

        val bufferedImg = ImageIO.read(ByteArrayInputStream(pngBytes))
        assertNotNull("Expected ImageIO to decode official Huya PNG bytes", bufferedImg)
        val w = bufferedImg.width
        val h = bufferedImg.height
        assertTrue("Expected official Huya QR PNG dimensions >= 64x64, got ${w}x${h}", w >= 64 && h >= 64)
        val argbPixels = bufferedImg.getRGB(0, 0, w, h, null, 0, w)
        val luminance = RGBLuminanceSource(w, h, argbPixels)
        val decodedQr = QRCodeReader().decode(BinaryBitmap(HybridBinarizer(luminance)))
        assertTrue("Decoded official Huya QR payload must be non-blank", decodedQr.text.isNotBlank())

        val pollStatus = extractor.pollQrLoginSession(session).getOrThrow()
        assertEquals(
            "Freshly created Huya UDB QR login session must report WaitingScan",
            QrPollStatus.WaitingScan,
            pollStatus
        )
    }

    private fun assertFlvMagicBytesFromLiveCdn(stream: PlayableStream) {
        var lastError: Throwable? = null
        for (candidate in stream.candidateUrls.filter { it.format == StreamFormat.FLV }) {
            try {
                val reqBuilder = Request.Builder().url(candidate.url).get()
                for ((k, v) in candidate.headers) {
                    reqBuilder.header(k, v)
                }
                NetworkClientFactory.streamCallFactory.newCall(reqBuilder.build()).execute().use { resp ->
                    if (resp.code != 200) {
                        throw AssertionError("HTTP ${resp.code} for ${candidate.line.cdnTag}: ${candidate.url}")
                    }
                    val source = resp.body.source()
                    source.request(9)
                    val header = source.buffer.readByteArray(9)
                    assertEquals("FLV magic byte 0 ('F')", 0x46.toByte(), header[0])
                    assertEquals("FLV magic byte 1 ('L')", 0x4C.toByte(), header[1])
                    assertEquals("FLV magic byte 2 ('V')", 0x56.toByte(), header[2])
                    assertEquals("FLV version 1", 0x01.toByte(), header[3])
                    return
                }
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw AssertionError("All Huya CDN candidates failed FLV magic byte verification", lastError)
    }
}
