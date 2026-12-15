package io.github.kasuganobot.stream.platform.douyu

import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import java.io.InputStream

class DouyuLiveNetworkTest {

    private val extractor = DouyuExtractor()

    @Test
    fun `live Douyu APIs stream FLV magic bytes and raw TCP danmaku end-to-end`() = runBlocking {
        assumeFalse(
            "Skip live domestic CDN probe on overseas GitHub Actions runner unless RUN_LIVE_TESTS=true",
            System.getenv("GITHUB_ACTIONS") == "true" && System.getenv("RUN_LIVE_TESTS") != "true"
        )
        // 1. Popular rooms: japi/weblist/apinc/allpage/6/1
        val popularRooms = extractor.getPopularRooms(page = 1).getOrThrow()
        assertTrue("Expected non-empty Douyu popular rooms", popularRooms.isNotEmpty())
        val topLiveRooms = popularRooms.filter { it.status == LiveStatus.LIVE }
        assertTrue("Expected active LIVE rooms in popular feed", topLiveRooms.isNotEmpty())

        val firstRoom = topLiveRooms.first()
        assertTrue("realRoomId must be numeric: ${firstRoom.realRoomId}", firstRoom.realRoomId.all(Char::isDigit))
        assertTrue("title must not be blank", firstRoom.title.isNotBlank())
        assertFalse("title must not retain raw &nbsp;", firstRoom.title.contains("&nbsp;"))
        assertTrue("coverUrl must be https", firstRoom.coverUrl.startsWith("https://"))

        // 2. Categories & Category Rooms: m.douyu.com/api/cate/list + gapi/rkc/directory/mixList/2_{id}/1
        val categoryGroups = extractor.getCategories().getOrThrow()
        assertTrue("Expected multiple Douyu category groups", categoryGroups.size >= 4)
        val firstCategory = categoryGroups.first().children.first()
        val categoryRooms = extractor.getCategoryRooms(firstCategory, page = 1).getOrThrow()
        assertTrue("Expected non-empty rooms for category ${firstCategory.name}", categoryRooms.isNotEmpty())
        val sampleCateRoom = categoryRooms.first()
        assertTrue("Category room avatar must be full https URL", sampleCateRoom.streamerAvatar.startsWith("https://"))

        // 3. Search rooms: japi/search/api/searchShow parsing "x.x万" viewer counts
        val searchResults = extractor.searchRooms("英雄联盟", page = 1).getOrThrow()
        assertTrue("Expected non-empty search results for 英雄联盟", searchResults.isNotEmpty())
        assertTrue(
            "Expected search results to parse viewer counts > 0",
            searchResults.any { it.viewerCount > 0L }
        )
        assertTrue(
            "Search result realRoomId must be numeric",
            searchResults.first().realRoomId.all(Char::isDigit)
        )

        // 4. Room detail: betard/$roomId + vanity ID resolution
        val detail = extractor.getRoomDetail(firstRoom.realRoomId).getOrThrow()
        assertEquals(firstRoom.realRoomId, detail.realRoomId)
        assertTrue(
            "Expected active popular room status LIVE or REPLAY (videoLoop), got ${detail.status}",
            detail.status == LiveStatus.LIVE || detail.status == LiveStatus.REPLAY
        )
        assertTrue(detail.streamerName.isNotBlank())

        // Verify vanity short ID resolution (e.g., vipId "123" -> real numeric room_id != "123")
        val vanityResult = extractor.getRoomDetail("123")
        if (vanityResult.isSuccess) {
            val vanityDetail = vanityResult.getOrThrow()
            assertTrue(
                "Expected vanity ID 123 to resolve to real numeric room_id, got ${vanityDetail.realRoomId}",
                vanityDetail.realRoomId.isNotBlank() && vanityDetail.realRoomId.all(Char::isDigit)
            )
        }

        // 5. Stream resolution + HTTP 200 FLV magic bytes (0x46 0x4C 0x56 = "FLV") via streamCallFactory!
        var verifiedStream: PlayableStream? = null
        var lastStreamErr: Throwable? = null
        for (candidateRoom in topLiveRooms.take(3)) {
            try {
                val stream = extractor.resolvePlayableStream(candidateRoom.realRoomId).getOrThrow()
                assertTrue("Qualities must not be empty", stream.qualities.isNotEmpty())
                assertTrue("Lines must not be empty", stream.lines.isNotEmpty())
                assertNotNull("expiresAtEpochSec must be set (~now+290s)", stream.expiresAtEpochSec)

                // Verify scdn* P2P lines are sorted strictly after non-scdn* lines
                var seenScdn = false
                for (line in stream.lines) {
                    val isScdn = line.id.startsWith("scdn", ignoreCase = true)
                    if (isScdn) {
                        seenScdn = true
                    } else {
                        assertFalse("Non-scdn line ${line.id} found after scdn line in ${stream.lines}", seenScdn)
                    }
                }

                assertFlvMagicBytes(stream.url, stream.headers)
                verifiedStream = stream

                // Best-effort check on scdn* (*.edgesrv.com) line if reachable over IPv4 on this host
                val scdnLine = stream.lines.firstOrNull { it.id.startsWith("scdn", ignoreCase = true) }
                if (scdnLine != null && scdnLine.id != stream.currentLine.id) {
                    val scdnStream = extractor.resolvePlayableStream(
                        roomId = candidateRoom.realRoomId,
                        preferredQualityId = stream.currentQuality.id,
                        preferredLineId = scdnLine.id
                    ).getOrNull()
                    if (scdnStream != null) {
                        try {
                            assertFlvMagicBytes(scdnStream.url, scdnStream.headers)
                        } catch (_: Throwable) {
                        }
                    }
                }
                break
            } catch (t: Throwable) {
                lastStreamErr = t
            }
        }
        assertNotNull(
            "Failed to verify HTTP 200 FLV magic bytes across top live Douyu rooms: ${lastStreamErr?.message}",
            verifiedStream
        )

        // 6. Live Raw-TCP Danmaku (danmuproxy.douyu.com:8601..8603): handshake & live incoming events
        var connectedVerified = false
        var receivedLiveDanmaku: DanmakuEvent.Message? = null

        for (candidateRoom in topLiveRooms.take(4)) {
            val connectedSignal = CompletableDeferred<Unit>()
            val firstMessageSignal = CompletableDeferred<DanmakuEvent.Message>()
            val dmClient = extractor.createDanmakuClient(candidateRoom)

            val job = launch {
                dmClient.events.collect { ev ->
                    when (ev) {
                        is DanmakuEvent.Connected -> connectedSignal.complete(Unit)
                        is DanmakuEvent.Message -> firstMessageSignal.complete(ev)
                        else -> Unit
                    }
                }
            }

            try {
                dmClient.connect()
                withTimeout(8_000L) {
                    connectedSignal.await()
                }
                connectedVerified = true

                val msg = withTimeoutOrNull(12_000L) {
                    firstMessageSignal.await()
                }
                if (msg != null) {
                    receivedLiveDanmaku = msg
                    break
                }
            } finally {
                dmClient.disconnect()
                job.cancel()
            }
        }

        assertTrue("Expected live DouyuDanmakuClient TCP handshake to emit Connected", connectedVerified)
        assertNotNull(
            "Expected at least one live chatmsg DanmakuEvent.Message across top active Douyu rooms",
            receivedLiveDanmaku
        )
        assertTrue(receivedLiveDanmaku!!.message.content.isNotBlank())
    }

    private fun assertFlvMagicBytes(streamUrl: String, headers: Map<String, String>) {
        val reqBuilder = Request.Builder().url(streamUrl).get()
        for ((k, v) in headers) {
            reqBuilder.header(k, v)
        }

        NetworkClientFactory.streamCallFactory.newCall(reqBuilder.build()).execute().use { response ->
            assertEquals("Expected HTTP 200 from Douyu CDN $streamUrl", 200, response.code)
            val bodyStream = response.body.byteStream()
            val magic = readExactBytes(bodyStream, 3)
            assertEquals("Expected FLV magic byte 0 ('F' = 0x46)", 0x46.toByte(), magic[0])
            assertEquals("Expected FLV magic byte 1 ('L' = 0x4C)", 0x4C.toByte(), magic[1])
            assertEquals("Expected FLV magic byte 2 ('V' = 0x56)", 0x56.toByte(), magic[2])
        }
    }

    private fun readExactBytes(input: InputStream, count: Int): ByteArray {
        val out = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val n = input.read(out, offset, count - offset)
            assertTrue("Unexpected EOF reading FLV magic header at byte $offset", n > 0)
            offset += n
        }
        return out
    }
}
