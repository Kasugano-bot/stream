package io.github.kasuganobot.stream.recorder

import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.model.RecordingState
import io.github.kasuganobot.stream.core.model.StreamFormat
import io.github.kasuganobot.stream.core.model.StreamLine
import io.github.kasuganobot.stream.core.model.StreamQuality
import io.github.kasuganobot.stream.player.FlvConstants
import io.github.kasuganobot.stream.player.FlvDemuxer
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

class HlsPlaylistParserAndRecorderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun parsesMasterPlaylistAndSelectsHighestBandwidthVariantWithResolvedUrl() {
        val masterText = """
            #EXTM3U
            #EXT-X-VERSION:6
            #EXT-X-STREAM-INF:BANDWIDTH=1800000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            720p/chunklist.m3u8?token=abc
            #EXT-X-STREAM-INF:BANDWIDTH=6500000,RESOLUTION=1920x1080,CODECS="hev1.1.6.L120.90,mp4a.40.2"
            ../1080p60/index.m3u8?token=xyz&wsTime=999
        """.trimIndent()

        val parsed = HlsPlaylistParser.parse(
            playlistText = masterText,
            baseUrl = "https://d1--cn-gotcha04.bilivideo.com/live-bvc/12345/live_999/master.m3u8?trid=1"
        )
        assertTrue(parsed is HlsPlaylistParser.HlsParsedPlaylist.Master)
        val master = parsed as HlsPlaylistParser.HlsParsedPlaylist.Master
        assertEquals(2, master.variants.size)
        val best = master.bestVariant()
        assertNotNull(best)
        assertEquals(6_500_000L, best!!.bandwidth)
        assertEquals("hev1.1.6.L120.90,mp4a.40.2", best.codecs)
        assertEquals(
            "https://d1--cn-gotcha04.bilivideo.com/live-bvc/12345/1080p60/index.m3u8?token=xyz&wsTime=999",
            best.url
        )
    }

    @Test
    fun parsesFmp4MediaPlaylistWithExtXMapByteRangesAndSequenceNumbers() {
        val mediaText = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:5020
            #EXT-X-MAP:URI="init_h264.mp4",BYTERANGE="720@0"
            #EXTINF:2.000,
            #EXT-X-BYTERANGE:102400@720
            seg_5020.m4s?sign=1
            #EXTINF:1.984,
            #EXT-X-BYTERANGE:98304
            /abs/seg_5021.m4s?sign=2
        """.trimIndent()

        val parsed = HlsPlaylistParser.parse(
            playlistText = mediaText,
            baseUrl = "https://cdn.example.com/live/room88/playlist.m3u8?auth=ok"
        )
        assertTrue(parsed is HlsPlaylistParser.HlsParsedPlaylist.Media)
        val media = parsed as HlsPlaylistParser.HlsParsedPlaylist.Media
        assertTrue(media.hasInitMap)
        assertFalse(media.isEndList)
        assertEquals(5020L, media.mediaSequence)
        assertEquals(2, media.segments.size)

        val first = media.segments[0]
        assertEquals(5020L, first.sequenceNumber)
        assertEquals("https://cdn.example.com/live/room88/seg_5020.m4s?sign=1", first.url)
        assertEquals("https://cdn.example.com/live/room88/init_h264.mp4", first.initMap?.url)
        assertEquals("bytes=0-719", first.initMap?.byteRange?.httpRangeHeader)
        assertEquals("bytes=720-103119", first.byteRange?.httpRangeHeader)

        val second = media.segments[1]
        assertEquals(5021L, second.sequenceNumber)
        assertEquals("https://cdn.example.com/abs/seg_5021.m4s?sign=2", second.url)
        // Auto-advancing byte range offset: 720 + 102400 = 103120
        assertEquals(103120L, second.byteRange?.offset)
        assertEquals(98304L, second.byteRange?.length)
    }

    @Test
    fun recorderSplicesRenewedDouyuFlvSegmentsIntoSingleValidFlvFile() {
        val seg0Bytes = buildSampleFlvSegment(videoKeyframeTs = 1000L, audioTs = 1020L, videoInterTs = 1040L)
        val seg1Bytes = buildSampleFlvSegment(videoKeyframeTs = 1000L, audioTs = 1020L, videoInterTs = 1040L) +
            makeVideoKeyframeTag(timestampMs = 2000L, marker = 0x7A) +
            makeAudioTag(timestampMs = 2020L, marker = 0x7B)

        val callFactory = fakeCallFactory { request ->
            when (request.url.encodedPath) {
                "/douyu/seg0.flv" -> binaryResponse(request, seg0Bytes)
                "/douyu/seg1.flv" -> binaryResponse(request, seg1Bytes)
                else -> errorResponse(request, 404)
            }
        }

        var writtenFile: File? = null
        val recorder = LiveStreamRecorder(
            callFactory = callFactory,
            sinkFactory = createTempSinkFactory { writtenFile = it }
        )

        val room = LiveRoom(
            platform = Platform.DOUYU,
            roomId = "9999",
            title = "斗鱼续流录制测试",
            streamerName = "TestStreamer"
        )
        val q = StreamQuality("0", "原画")
        val line = StreamLine("ws", "主线路")
        val stream0 = PlayableStream(
            platform = Platform.DOUYU,
            roomId = "9999",
            realRoomId = "9999",
            qualities = listOf(q),
            lines = listOf(line),
            currentQuality = q,
            currentLine = line,
            url = "https://edge.example.com/douyu/seg0.flv",
            format = StreamFormat.FLV,
            expiresAtEpochSec = System.currentTimeMillis() / 1000L + 290L
        )
        val stream1 = stream0.copy(url = "https://edge.example.com/douyu/seg1.flv")
        val renewCalls = AtomicInteger(0)

        recorder.startRecording(
            room = room,
            stream = stream0,
            streamRenewer = {
                if (renewCalls.incrementAndGet() == 1) stream1 else null
            }
        )

        // Wait until worker finishes reading seg0 -> renewing -> reading seg1 -> EOF
        val deadline = System.currentTimeMillis() + 3_000L
        while (recorder.isRecording && System.currentTimeMillis() < deadline) {
            Thread.sleep(25L)
        }
        val item = recorder.stopRecording()
        assertNotNull(item)
        assertTrue(recorder.state.value is RecordingState.Saved)
        assertTrue(item!!.fileName.endsWith(".flv"))
        assertTrue(renewCalls.get() >= 1)

        val recordedBytes = writtenFile!!.readBytes()
        assertEquals(recordedBytes.size.toLong(), item.sizeBytes)

        // Parse entire recorded file with FlvDemuxer: must have 1 valid header and deduplicated tags!
        val demux = FlvDemuxer()
        demux.push(recordedBytes)
        assertTrue(demux.skipHeader())
        val tags = ArrayList<Long>()
        while (true) {
            val tag = demux.nextTag() ?: break
            tags.add(tag.timestampMs)
        }
        // seg0: [0(seqV), 0(seqA), 1000(keyV), 1020(A), 1040(interV)] + seg1 spliced: [2000(keyV), 2020(A)]
        assertEquals(listOf(0L, 0L, 1000L, 1020L, 1040L, 2000L, 2020L), tags)
    }

    @Test
    fun recorderPollsFmp4HlsPlaylistWritesInitMapOnceAndDeduplicatesSegments() {
        val pollCounter = AtomicInteger(0)
        val playlistPoll1 = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:1.0,
            seg100.m4s
            #EXTINF:1.0,
            seg101.m4s
        """.trimIndent()

        val playlistPoll2 = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:101
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:1.0,
            seg101.m4s
            #EXTINF:1.0,
            seg102.m4s
            #EXT-X-ENDLIST
        """.trimIndent()

        val callFactory = fakeCallFactory { request ->
            when (request.url.encodedPath) {
                "/bili/live.m3u8" -> {
                    val body = if (pollCounter.incrementAndGet() == 1) playlistPoll1 else playlistPoll2
                    textResponse(request, body)
                }
                "/bili/init.mp4" -> binaryResponse(request, "INIT|".toByteArray())
                "/bili/seg100.m4s" -> binaryResponse(request, "S100|".toByteArray())
                "/bili/seg101.m4s" -> binaryResponse(request, "S101|".toByteArray())
                "/bili/seg102.m4s" -> binaryResponse(request, "S102".toByteArray())
                else -> errorResponse(request, 404)
            }
        }

        var writtenFile: File? = null
        val recorder = LiveStreamRecorder(
            callFactory = callFactory,
            sinkFactory = createTempSinkFactory { writtenFile = it }
        )

        val room = LiveRoom(
            platform = Platform.BILIBILI,
            roomId = "6",
            title = "B站 fMP4 录制测试",
            streamerName = "BiliOfficial",
            status = LiveStatus.LIVE
        )
        val q = StreamQuality("10000", "原画")
        val line = StreamLine("gotcha04", "主干 HLS")
        val stream = PlayableStream(
            platform = Platform.BILIBILI,
            roomId = "6",
            realRoomId = "6",
            qualities = listOf(q),
            lines = listOf(line),
            currentQuality = q,
            currentLine = line,
            url = "https://cn-gotcha04.bilivideo.com/bili/live.m3u8",
            format = StreamFormat.HLS
        )

        recorder.startRecording(room = room, stream = stream)

        val deadline = System.currentTimeMillis() + 4_000L
        while (recorder.isRecording && System.currentTimeMillis() < deadline) {
            Thread.sleep(30L)
        }
        val saved = recorder.stopRecording()
        assertNotNull(saved)
        assertTrue("fMP4 HLS with #EXT-X-MAP must save as .mp4", saved!!.fileName.endsWith(".mp4"))
        assertArrayEquals("INIT|S100|S101|S102".toByteArray(), writtenFile!!.readBytes())
    }

    private fun createTempSinkFactory(onCreated: (File) -> Unit): RecordingOutputSinkFactory {
        return RecordingOutputSinkFactory { fileName, _ ->
            val file = File(tempFolder.root, fileName)
            onCreated(file)
            val fos = FileOutputStream(file)
            object : RecordingOutputSink {
                override val fileName: String = fileName
                override val uriString: String = file.toURI().toString()
                override val filePath: String = file.absolutePath
                override val outputStream: OutputStream = fos
                override fun finalizeSink(sizeBytes: Long, durationSec: Long) {
                    try {
                        fos.close()
                    } catch (_: Throwable) {
                    }
                }
                override fun discardSink() {
                    try {
                        fos.close()
                    } catch (_: Throwable) {
                    }
                    file.delete()
                }
            }
        }
    }

    private fun fakeCallFactory(handler: (Request) -> Response): Call.Factory =
        OkHttpClient.Builder()
            .addInterceptor { chain -> handler(chain.request()) }
            .build()

    private fun binaryResponse(request: Request, bytes: ByteArray): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(bytes.toResponseBody("application/octet-stream".toMediaType()))
            .build()

    private fun textResponse(request: Request, text: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(text.toResponseBody("application/vnd.apple.mpegurl".toMediaType()))
            .build()

    private fun errorResponse(request: Request, code: Int): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("Error")
            .body(ByteArray(0).toResponseBody(null))
            .build()

    private fun buildSampleFlvSegment(videoKeyframeTs: Long, audioTs: Long, videoInterTs: Long): ByteArray {
        val header = ByteBuffer.allocate(13).apply {
            put('F'.code.toByte())
            put('L'.code.toByte())
            put('V'.code.toByte())
            put(1)
            put(5)
            putInt(9)
            putInt(0)
        }.array()
        return ByteArrayOutputStream().apply {
            write(header)
            write(makeRawFlvTag(FlvConstants.TAG_VIDEO, 0L, byteArrayOf(0x17, 0x00, 0x01, 0x64)))
            write(makeRawFlvTag(FlvConstants.TAG_AUDIO, 0L, byteArrayOf(0xAF.toByte(), 0x00, 0x12, 0x10)))
            write(makeVideoKeyframeTag(videoKeyframeTs, 0x11))
            write(makeAudioTag(audioTs, 0x22))
            write(makeRawFlvTag(FlvConstants.TAG_VIDEO, videoInterTs, byteArrayOf(0x27, 0x01, 0, 0, 0, 0x33)))
        }.toByteArray()
    }

    private fun makeVideoKeyframeTag(timestampMs: Long, marker: Byte): ByteArray =
        makeRawFlvTag(FlvConstants.TAG_VIDEO, timestampMs, byteArrayOf(0x17, 0x01, 0, 0, 0, marker))

    private fun makeAudioTag(timestampMs: Long, marker: Byte): ByteArray =
        makeRawFlvTag(FlvConstants.TAG_AUDIO, timestampMs, byteArrayOf(0xAF.toByte(), 0x01, marker))

    private fun makeRawFlvTag(type: Int, ts: Long, data: ByteArray): ByteArray {
        val out = ByteArray(11 + data.size + 4)
        out[0] = type.toByte()
        out[1] = ((data.size ushr 16) and 0xFF).toByte()
        out[2] = ((data.size ushr 8) and 0xFF).toByte()
        out[3] = (data.size and 0xFF).toByte()
        out[4] = ((ts ushr 16) and 0xFF).toByte()
        out[5] = ((ts ushr 8) and 0xFF).toByte()
        out[6] = (ts and 0xFF).toByte()
        out[7] = ((ts ushr 24) and 0xFF).toByte()
        System.arraycopy(data, 0, out, 11, data.size)
        val prev = 11 + data.size
        out[11 + data.size] = ((prev ushr 24) and 0xFF).toByte()
        out[11 + data.size + 1] = ((prev ushr 16) and 0xFF).toByte()
        out[11 + data.size + 2] = ((prev ushr 8) and 0xFF).toByte()
        out[11 + data.size + 3] = (prev and 0xFF).toByte()
        return out
    }
}
