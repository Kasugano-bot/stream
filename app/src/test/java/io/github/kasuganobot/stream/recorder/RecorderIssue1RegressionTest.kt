package io.github.kasuganobot.stream.recorder

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import com.sun.net.httpserver.HttpServer
import io.github.kasuganobot.stream.core.media.HlsPlaylistParser
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.model.RecordingState
import io.github.kasuganobot.stream.core.model.StreamFormat
import io.github.kasuganobot.stream.core.model.StreamLine
import io.github.kasuganobot.stream.core.model.StreamQuality
import io.github.kasuganobot.stream.core.platform.FlvStreamTapListener
import io.github.kasuganobot.stream.core.platform.FlvTapAttachment
import io.github.kasuganobot.stream.core.platform.HlsStreamTapListener
import io.github.kasuganobot.stream.core.platform.HlsTapAttachment
import io.github.kasuganobot.stream.core.platform.HlsTappedSegment
import io.github.kasuganobot.stream.core.platform.LiveStreamTapProvider
import io.github.kasuganobot.stream.core.platform.LiveStreamTapSubscription
import io.github.kasuganobot.stream.player.HlsStreamTapHub
import io.github.kasuganobot.stream.player.ResolvedUrlProvider
import io.github.kasuganobot.stream.player.TeeingHlsDataSource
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import sun.misc.Unsafe
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class RecorderIssue1RegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // =========================================================================
    // P1-1: Write / publish failures & init-only recordings must NEVER report Saved
    // =========================================================================

    @Test
    fun p1_1_firstHlsSegmentHttp503AfterInitMapSucceedsEmitsFailedAndDiscardsSink() {
        val playlist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:2.0,
            seg100.m4s
            #EXT-X-ENDLIST
        """.trimIndent()

        val callFactory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/live/index.m3u8" -> textResponse(req, playlist)
                "/live/init.mp4" -> binaryResponse(req, "INIT_HEADER_ONLY".toByteArray())
                "/live/seg100.m4s" -> errorResponse(req, 503)
                else -> errorResponse(req, 404)
            }
        }

        val finalizeCalled = AtomicBoolean(false)
        val discardCalled = AtomicBoolean(false)
        val writtenBuffer = ByteArrayOutputStream()
        val recorder = LiveStreamRecorder(
            callFactory = callFactory,
            sinkFactory = RecordingOutputSinkFactory { fileName, _ ->
                object : RecordingOutputSink {
                    override val fileName: String = fileName
                    override val uriString: String = "file:///tmp/$fileName"
                    override val filePath: String = "/tmp/$fileName"
                    override val outputStream: OutputStream = writtenBuffer
                    override fun finalizeSink(sizeBytes: Long, durationSec: Long) {
                        finalizeCalled.set(true)
                    }
                    override fun discardSink() {
                        discardCalled.set(true)
                    }
                }
            }
        )

        val (room, stream) = sampleHlsRoomAndStream("https://cdn.example.com/live/index.m3u8")
        recorder.startRecording(room, stream)
        awaitFinished(recorder)

        assertTrue(
            "HTTP 503 on first media segment must emit Failed, got ${recorder.state.value}",
            recorder.state.value is RecordingState.Failed
        )
        assertFalse("finalizeSink must NOT be called when zero media segments committed", finalizeCalled.get())
        assertTrue("discardSink MUST be called when zero media segments committed", discardCalled.get())
        assertEquals(
            "Init map must NOT be written to sink before first media segment succeeds",
            0,
            writtenBuffer.size()
        )
        assertNull(recorder.stopRecording())
    }

    @Test
    fun p1_1_finalizeSinkIOExceptionEmitsFailedAndDiscardsSinkWithStreamStillOpenBeforeFinalize() {
        val playlist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:1
            #EXTINF:1.0,
            seg1.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        val callFactory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/live/index.m3u8" -> textResponse(req, playlist)
                "/live/seg1.ts" -> binaryResponse(req, "VALID_TS_PAYLOAD".toByteArray())
                else -> errorResponse(req, 404)
            }
        }

        val streamFlushedBeforeFinalize = AtomicBoolean(false)
        val streamWasOpenDuringFinalize = AtomicBoolean(false)
        val discardCalled = AtomicBoolean(false)

        val recorder = LiveStreamRecorder(
            callFactory = callFactory,
            sinkFactory = RecordingOutputSinkFactory { fileName, _ ->
                val rawBuf = ByteArrayOutputStream()
                val closed = AtomicBoolean(false)
                val flushed = AtomicBoolean(false)
                val trackedStream = object : FilterOutputStream(rawBuf) {
                    override fun flush() {
                        super.flush()
                        flushed.set(true)
                    }
                    override fun close() {
                        closed.set(true)
                        super.close()
                    }
                }
                object : RecordingOutputSink {
                    override val fileName: String = fileName
                    override val uriString: String = "file:///tmp/$fileName"
                    override val filePath: String = "/tmp/$fileName"
                    override val outputStream: OutputStream = trackedStream
                    override fun finalizeSink(sizeBytes: Long, durationSec: Long) {
                        streamFlushedBeforeFinalize.set(flushed.get())
                        streamWasOpenDuringFinalize.set(!closed.get())
                        throw IOException("Simulated MediaStore / fsync publish failure")
                    }
                    override fun discardSink() {
                        discardCalled.set(true)
                        trackedStream.close()
                    }
                }
            }
        )

        val (room, stream) = sampleHlsRoomAndStream("https://cdn.example.com/live/index.m3u8")
        recorder.startRecording(room, stream)
        awaitFinished(recorder)

        assertTrue("countingStream must flush BEFORE sink.finalizeSink()", streamFlushedBeforeFinalize.get())
        assertTrue("sink.outputStream MUST remain open when sink.finalizeSink() begins", streamWasOpenDuringFinalize.get())
        assertTrue("finalizeSink IOException must emit Failed", recorder.state.value is RecordingState.Failed)
        assertTrue("discardSink must be invoked after finalizeSink throws", discardCalled.get())
        assertNull(recorder.stopRecording())
    }

    @Test
    fun p1_1_outputStreamWriteAndFlushIOExceptionsEmitFailedAndDiscardSink() {
        val playlist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:1
            #EXTINF:1.0,
            seg1.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        val callFactory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/live/index.m3u8" -> textResponse(req, playlist)
                "/live/seg1.ts" -> binaryResponse(req, "MEDIA_BYTES_123456".toByteArray())
                else -> errorResponse(req, 404)
            }
        }

        // Case A: write() throws IOException
        val writeDiscardCalled = AtomicBoolean(false)
        val writeFinalizeCalled = AtomicBoolean(false)
        val writeFailRecorder = LiveStreamRecorder(
            callFactory = callFactory,
            sinkFactory = RecordingOutputSinkFactory { fileName, _ ->
                val brokenWriteStream = object : OutputStream() {
                    override fun write(b: Int) = throw IOException("ENOSPC on write")
                    override fun write(b: ByteArray, off: Int, len: Int) = throw IOException("ENOSPC on write")
                }
                object : RecordingOutputSink {
                    override val fileName: String = fileName
                    override val uriString: String = "file:///tmp/$fileName"
                    override val filePath: String = "/tmp/$fileName"
                    override val outputStream: OutputStream = brokenWriteStream
                    override fun finalizeSink(sizeBytes: Long, durationSec: Long) {
                        writeFinalizeCalled.set(true)
                    }
                    override fun discardSink() {
                        writeDiscardCalled.set(true)
                    }
                }
            }
        )
        val (room, stream) = sampleHlsRoomAndStream("https://cdn.example.com/live/index.m3u8")
        writeFailRecorder.startRecording(room, stream)
        awaitFinished(writeFailRecorder)
        assertTrue(writeFailRecorder.state.value is RecordingState.Failed)
        assertFalse(writeFinalizeCalled.get())
        assertTrue(writeDiscardCalled.get())

        // Case B: flush() throws IOException
        val flushDiscardCalled = AtomicBoolean(false)
        val flushFinalizeCalled = AtomicBoolean(false)
        val flushFailRecorder = LiveStreamRecorder(
            callFactory = callFactory,
            sinkFactory = RecordingOutputSinkFactory { fileName, _ ->
                val brokenFlushStream = object : FilterOutputStream(ByteArrayOutputStream()) {
                    override fun flush() = throw IOException("Disk I/O error on flush")
                }
                object : RecordingOutputSink {
                    override val fileName: String = fileName
                    override val uriString: String = "file:///tmp/$fileName"
                    override val filePath: String = "/tmp/$fileName"
                    override val outputStream: OutputStream = brokenFlushStream
                    override fun finalizeSink(sizeBytes: Long, durationSec: Long) {
                        flushFinalizeCalled.set(true)
                    }
                    override fun discardSink() {
                        flushDiscardCalled.set(true)
                    }
                }
            }
        )
        flushFailRecorder.startRecording(room, stream)
        awaitFinished(flushFailRecorder)
        assertTrue(flushFailRecorder.state.value is RecordingState.Failed)
        assertFalse(flushFinalizeCalled.get())
        assertTrue(flushDiscardCalled.get())
    }

    @Test
    fun p1_1_partialRecordingAfterCommittedMediaFollowedByUpstreamErrorSavesWithIsPartialAndWarning() {
        val playlist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:10
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:1.0,
            seg10.m4s
            #EXTINF:1.0,
            seg11.m4s
            #EXT-X-ENDLIST
        """.trimIndent()

        val callFactory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/live/index.m3u8" -> textResponse(req, playlist)
                "/live/init.mp4" -> binaryResponse(req, "INIT|".toByteArray())
                "/live/seg10.m4s" -> binaryResponse(req, "SEG10".toByteArray())
                "/live/seg11.m4s" -> errorResponse(req, 503)
                else -> errorResponse(req, 404)
            }
        }

        var writtenFile: File? = null
        val recorder = LiveStreamRecorder(
            callFactory = callFactory,
            sinkFactory = createTempSinkFactory { writtenFile = it }
        )

        val (room, stream) = sampleHlsRoomAndStream("https://cdn.example.com/live/index.m3u8")
        recorder.startRecording(room, stream)
        awaitFinished(recorder)

        val state = recorder.state.value
        assertTrue("Expected Saved(isPartial=true), got $state", state is RecordingState.Saved)
        val saved = state as RecordingState.Saved
        assertTrue("Partial recording must mark RecordingState.Saved.isPartial == true", saved.isPartial)
        assertTrue("Partial recording must mark RecordedVideoItem.isPartial == true", saved.item.isPartial)
        assertFalse("Partial recording must carry a non-blank warning", saved.warning.isNullOrBlank())
        assertEquals(saved.warning, saved.item.warning)
        assertEquals("INIT|SEG10", writtenFile!!.readText())
    }

    @Test
    fun p1_1_mediaStorePublishHelperThrowsWhenUpdateReturnsZeroRowsOrCloseFails() {
        val flushed = AtomicBoolean(false)
        val closed = AtomicBoolean(false)
        val stream = object : FilterOutputStream(ByteArrayOutputStream()) {
            override fun flush() {
                super.flush()
                flushed.set(true)
            }
            override fun close() {
                super.close()
                closed.set(true)
            }
        }
        try {
            LiveStreamRecorder.publishMediaStoreOutput(stream) { 0 }
            fail("Expected IOException when MediaStore resolver.update returns 0 rows")
        } catch (expected: IOException) {
            assertTrue(expected.message.orEmpty().contains("updatedRows=0"))
        }
        assertTrue(flushed.get())
        assertTrue(closed.get())

        // Positive case: updatedRows == 1 succeeds
        LiveStreamRecorder.publishMediaStoreOutput(ByteArrayOutputStream()) { 1 }

        // Close failure must throw and never publish IS_PENDING=0
        val updateCalled = AtomicBoolean(false)
        val failCloseStream = object : OutputStream() {
            override fun write(b: Int) = Unit
            override fun close() = throw IOException("close ENOSPC")
        }
        try {
            LiveStreamRecorder.publishMediaStoreOutput(failCloseStream) {
                updateCalled.set(true)
                1
            }
            fail("Expected IOException when close() fails")
        } catch (expected: IOException) {
            assertTrue(expected.message.orEmpty().contains("ENOSPC"))
        }
        assertFalse("Must not publish MediaStore entry when closing stream failed", updateCalled.get())
    }

    @Test
    fun p1_1_flvHeaderOnlyWithoutMediaTagsNeverReportsSavedAndDiscardsSink() {
        val headerOnly = ByteArrayOutputStream().apply {
            write(byteArrayOf('F'.code.toByte(), 'L'.code.toByte(), 'V'.code.toByte(), 0x01, 0x05, 0, 0, 0, 9, 0, 0, 0, 0))
            // Only an AVC sequence header tag (no actual video/audio media tags)
            val data = byteArrayOf(0x17, 0x00, 0x01, 0x64)
            val tag = ByteArray(11 + data.size + 4)
            tag[0] = 9 // TAG_VIDEO
            tag[3] = data.size.toByte()
            System.arraycopy(data, 0, tag, 11, data.size)
            tag[11 + data.size + 3] = (11 + data.size).toByte()
            write(tag)
        }.toByteArray()

        val callFactory = fakeCallFactory { req ->
            binaryResponse(req, headerOnly)
        }
        val finalizeCalled = AtomicBoolean(false)
        val discardCalled = AtomicBoolean(false)
        val recorder = LiveStreamRecorder(
            callFactory = callFactory,
            sinkFactory = RecordingOutputSinkFactory { fileName, _ ->
                object : RecordingOutputSink {
                    override val fileName: String = fileName
                    override val uriString: String = "file:///tmp/$fileName"
                    override val filePath: String = "/tmp/$fileName"
                    override val outputStream: OutputStream = ByteArrayOutputStream()
                    override fun finalizeSink(sizeBytes: Long, durationSec: Long) {
                        finalizeCalled.set(true)
                    }
                    override fun discardSink() {
                        discardCalled.set(true)
                    }
                }
            }
        )
        val room = LiveRoom(
            platform = Platform.DOUYU,
            roomId = "hdr_only",
            title = "FLV Header Only",
            streamerName = "Tester",
            status = LiveStatus.LIVE
        )
        val q = StreamQuality("0", "原画")
        val l = StreamLine("ws", "主线路")
        val stream = PlayableStream(
            platform = Platform.DOUYU,
            roomId = "hdr_only",
            realRoomId = "hdr_only",
            qualities = listOf(q),
            lines = listOf(l),
            currentQuality = q,
            currentLine = l,
            url = "https://cdn.example.com/live/hdr_only.flv",
            format = StreamFormat.FLV
        )

        recorder.startRecording(room, stream)
        awaitFinished(recorder)

        assertFalse("FLV header-only recording must NEVER emit Saved", recorder.state.value is RecordingState.Saved)
        assertFalse(finalizeCalled.get())
        assertTrue(discardCalled.get())
        assertNull(recorder.stopRecording())
    }

    // =========================================================================
    // P1-2: LL-HLS part-to-full transition must never drop tail or duplicate head
    // =========================================================================

    @Test
    fun p1_2_llHlsTwoPollStandaloneFixturePart0ToFullSeq100AndSeq101WritesInitHeadTailNext() {
        val pollCounter = AtomicInteger(0)
        val poll1 = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init.mp4"
            #EXT-X-PART:DURATION=1.0,URI="seg100.p0.m4s",INDEPENDENT=YES
        """.trimIndent()
        val poll2 = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:2.0,
            seg100.m4s
            #EXTINF:2.0,
            seg101.m4s
            #EXT-X-ENDLIST
        """.trimIndent()

        val callFactory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/ll/index.m3u8" -> {
                    val body = if (pollCounter.incrementAndGet() == 1) poll1 else poll2
                    textResponse(req, body)
                }
                "/ll/init.mp4" -> binaryResponse(req, "INIT|".toByteArray())
                "/ll/seg100.p0.m4s" -> binaryResponse(req, "HEAD|".toByteArray())
                "/ll/seg100.m4s" -> binaryResponse(req, "HEAD|TAIL|".toByteArray())
                "/ll/seg101.m4s" -> binaryResponse(req, "NEXT".toByteArray())
                else -> errorResponse(req, 404)
            }
        }

        var writtenFile: File? = null
        val recorder = LiveStreamRecorder(
            callFactory = callFactory,
            sinkFactory = createTempSinkFactory { writtenFile = it }
        )

        val (room, stream) = sampleHlsRoomAndStream("https://cdn.example.com/ll/index.m3u8")
        recorder.startRecording(room, stream)
        awaitFinished(recorder)

        val saved = recorder.state.value as? RecordingState.Saved
        assertNotNull("Expected clean Saved state, got ${recorder.state.value}", saved)
        assertFalse(saved!!.isPartial)
        assertEquals("INIT|HEAD|TAIL|NEXT", writtenFile!!.readText())
    }

    @Test
    fun p1_2_llHlsStandalonePart0ThenPart0AndPart1ThenSeq101HasNoDuplicateHead() {
        // Case A: Parts complete seq 100 across Poll 1 -> Poll 2, then Poll 3 rolls out seq 100 + seq 101
        val pollCounterA = AtomicInteger(0)
        val part0DownloadsA = AtomicInteger(0)
        val poll1A = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init.mp4"
            #EXT-X-PART:DURATION=1.0,URI="seg100.p0.m4s",INDEPENDENT=YES
        """.trimIndent()
        val poll2A = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init.mp4"
            #EXT-X-PART:DURATION=1.0,URI="seg100.p0.m4s",INDEPENDENT=YES
            #EXT-X-PART:DURATION=1.0,URI="seg100.p1.m4s"
        """.trimIndent()
        val poll3A = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:2.0,
            seg100.m4s
            #EXTINF:2.0,
            seg101.m4s
            #EXT-X-ENDLIST
        """.trimIndent()

        val callFactoryA = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/ll_a/index.m3u8" -> {
                    val idx = pollCounterA.incrementAndGet()
                    val body = when (idx) {
                        1 -> poll1A
                        2 -> poll2A
                        else -> poll3A
                    }
                    textResponse(req, body)
                }
                "/ll_a/init.mp4" -> binaryResponse(req, "INIT|".toByteArray())
                "/ll_a/seg100.p0.m4s" -> {
                    part0DownloadsA.incrementAndGet()
                    binaryResponse(req, "HEAD|".toByteArray())
                }
                "/ll_a/seg100.p1.m4s" -> binaryResponse(req, "TAIL|".toByteArray())
                "/ll_a/seg100.m4s" -> binaryResponse(req, "HEAD|TAIL|".toByteArray())
                "/ll_a/seg101.m4s" -> binaryResponse(req, "NEXT".toByteArray())
                else -> errorResponse(req, 404)
            }
        }

        var fileA: File? = null
        val recA = LiveStreamRecorder(callFactoryA, createTempSinkFactory { fileA = it })
        val (roomA, streamA) = sampleHlsRoomAndStream("https://cdn.example.com/ll_a/index.m3u8")
        recA.startRecording(roomA, streamA)
        awaitFinished(recA)
        val savedA = recA.state.value as? RecordingState.Saved
        assertNotNull(savedA)
        assertFalse(savedA!!.isPartial)
        assertEquals(1, part0DownloadsA.get())
        assertEquals("INIT|HEAD|TAIL|NEXT", fileA!!.readText())

        // Case B: Poll 2 carries BOTH #EXT-X-PART (0 & 1) AND full #EXTINF seq 100 alongside seq 101
        val pollCounterB = AtomicInteger(0)
        val poll2B = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init.mp4"
            #EXT-X-PART:DURATION=1.0,URI="seg100.p0.m4s",INDEPENDENT=YES
            #EXT-X-PART:DURATION=1.0,URI="seg100.p1.m4s"
            #EXTINF:2.0,
            seg100.m4s
            #EXTINF:2.0,
            seg101.m4s
            #EXT-X-ENDLIST
        """.trimIndent()
        val callFactoryB = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/ll_b/index.m3u8" -> {
                    val body = if (pollCounterB.incrementAndGet() == 1) poll1A else poll2B
                    textResponse(req, body)
                }
                "/ll_b/init.mp4" -> binaryResponse(req, "INIT|".toByteArray())
                "/ll_b/seg100.p0.m4s" -> binaryResponse(req, "HEAD|".toByteArray())
                "/ll_b/seg100.p1.m4s" -> binaryResponse(req, "TAIL|".toByteArray())
                "/ll_b/seg100.m4s" -> binaryResponse(req, "HEAD|TAIL|".toByteArray())
                "/ll_b/seg101.m4s" -> binaryResponse(req, "NEXT".toByteArray())
                else -> errorResponse(req, 404)
            }
        }
        var fileB: File? = null
        val recB = LiveStreamRecorder(callFactoryB, createTempSinkFactory { fileB = it })
        val (roomB, streamB) = sampleHlsRoomAndStream("https://cdn.example.com/ll_b/index.m3u8")
        recB.startRecording(roomB, streamB)
        awaitFinished(recB)
        val savedB = recB.state.value as? RecordingState.Saved
        assertNotNull(savedB)
        assertFalse(savedB!!.isPartial)
        assertEquals("INIT|HEAD|TAIL|NEXT", fileB!!.readText())
    }

    @Test
    fun p1_2_llHlsUserStopsWithOnlyPart0StagedFlushesCleanlyAsInitHead() {
        val part0Served = CountDownLatch(1)
        val poll1 = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init.mp4"
            #EXT-X-PART:DURATION=1.0,URI="seg100.p0.m4s",INDEPENDENT=YES
        """.trimIndent()

        val callFactory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/ll_stop/index.m3u8" -> textResponse(req, poll1)
                "/ll_stop/init.mp4" -> binaryResponse(req, "INIT|".toByteArray())
                "/ll_stop/seg100.p0.m4s" -> {
                    part0Served.countDown()
                    binaryResponse(req, "HEAD".toByteArray())
                }
                else -> errorResponse(req, 404)
            }
        }

        var writtenFile: File? = null
        val recorder = LiveStreamRecorder(callFactory, createTempSinkFactory { writtenFile = it })
        val (room, stream) = sampleHlsRoomAndStream("https://cdn.example.com/ll_stop/index.m3u8")
        recorder.startRecording(room, stream)

        assertTrue(part0Served.await(3, TimeUnit.SECONDS))
        Thread.sleep(120L)
        recorder.prepareStop()
        val item = recorder.stopRecording()

        assertNotNull("Staged part 0 must be flushed cleanly on user stop", item)
        assertFalse(item!!.isPartial)
        assertEquals("INIT|HEAD", writtenFile!!.readText())
    }

    @Test
    fun p1_2_llHlsSharedTapPart0ThenFullSeq100ThenSeq101WritesInitHeadTailNext() {
        val hub = HlsStreamTapHub()
        val baseUrl = "https://cdn.example.com/lltap"
        val poll1 = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init.mp4"
            #EXT-X-PART:DURATION=1.0,URI="seg100.p0.m4s",INDEPENDENT=YES
        """.trimIndent()
        val poll2 = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:2.0,
            seg100.m4s
            #EXTINF:2.0,
            seg101.m4s
        """.trimIndent()

        val resources = Collections.synchronizedMap(HashMap<String, ByteArray>()).apply {
            put("$baseUrl/index.m3u8", poll1.toByteArray())
            put("$baseUrl/init.mp4", "INIT|".toByteArray())
            put("$baseUrl/seg100.p0.m4s", "HEAD|".toByteArray())
            put("$baseUrl/seg100.m4s", "HEAD|TAIL|".toByteArray())
            put("$baseUrl/seg101.m4s", "NEXT".toByteArray())
        }
        val teeFactory = TeeingHlsDataSource.Factory(
            delegateFactory = InMemoryHlsDataSourceFactory(resources),
            hub = hub,
            sourceGeneration = 1L
        )
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/index.m3u8")
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/init.mp4")

        val recorderHttpCalls = AtomicInteger(0)
        val provider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
            }
        }

        var writtenFile: File? = null
        val recorder = LiveStreamRecorder(
            callFactory = fakeCallFactory { req ->
                recorderHttpCalls.incrementAndGet()
                errorResponse(req, 500)
            },
            sinkFactory = createTempSinkFactory { writtenFile = it },
            tapProvider = provider
        )
        val (room, stream) = sampleHlsRoomAndStream("$baseUrl/index.m3u8")
        recorder.startRecording(room, stream)

        // Player receives part 0 of seq 100 (staged), then updated playlist with full seq 100 & seq 101
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg100.p0.m4s")
        resources["$baseUrl/index.m3u8"] = poll2.toByteArray()
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/index.m3u8")
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg100.m4s")
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg101.m4s")

        val expected = "INIT|HEAD|TAIL|NEXT"
        awaitCondition(timeoutMs = 2_500L) { recorder.activeBytesWritten >= expected.length.toLong() }
        recorder.prepareStop()
        val saved = recorder.stopRecording()

        assertNotNull(saved)
        assertFalse(saved!!.isPartial)
        assertEquals(0, recorderHttpCalls.get())
        assertEquals(expected, writtenFile!!.readText())
    }

    // =========================================================================
    // P2-1: Redirected playlist base URL & HTTP 200 / 206 Byte-Range handling
    // =========================================================================

    @Test
    fun p2_1_standaloneHlsResolvesRelativeSegmentAgainstPostRedirectUrl() {
        val requestedPaths = Collections.synchronizedList(ArrayList<String>())
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            val port = server.address.port
            server.createContext("/old/master.m3u8") { ex ->
                requestedPaths.add(ex.requestURI.path)
                ex.responseHeaders.add("Location", "http://127.0.0.1:$port/cdn/playlist.m3u8")
                ex.sendResponseHeaders(302, -1)
                ex.close()
            }
            server.createContext("/cdn/playlist.m3u8") { ex ->
                requestedPaths.add(ex.requestURI.path)
                val body = """
                    #EXTM3U
                    #EXT-X-TARGETDURATION:1
                    #EXT-X-MEDIA-SEQUENCE:1
                    #EXTINF:1.0,
                    seg0.ts
                    #EXT-X-ENDLIST
                """.trimIndent().toByteArray()
                ex.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            server.createContext("/cdn/seg0.ts") { ex ->
                requestedPaths.add(ex.requestURI.path)
                val body = "POST_REDIRECT_SEGMENT_OK".toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            server.createContext("/old/seg0.ts") { ex ->
                requestedPaths.add(ex.requestURI.path)
                ex.sendResponseHeaders(404, -1)
                ex.close()
            }
            server.start()

            var writtenFile: File? = null
            val recorder = LiveStreamRecorder(
                callFactory = OkHttpClient.Builder().followRedirects(true).build(),
                sinkFactory = createTempSinkFactory { writtenFile = it }
            )
            val (room, stream) = sampleHlsRoomAndStream("http://127.0.0.1:$port/old/master.m3u8")
            recorder.startRecording(room, stream)
            awaitFinished(recorder)

            val saved = recorder.state.value as? RecordingState.Saved
            assertNotNull("Expected redirected playlist to record cleanly, got ${recorder.state.value}", saved)
            assertFalse(saved!!.isPartial)
            assertEquals("POST_REDIRECT_SEGMENT_OK", writtenFile!!.readText())
            assertTrue("/cdn/seg0.ts" in requestedPaths)
            assertFalse("/old/seg0.ts" in requestedPaths)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun p2_1_standaloneHlsRangeRequestWithHttp200FullBodyWritesOnlyRequestedBytes() {
        val observedRangeHeader = Collections.synchronizedList(ArrayList<String>())
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            val port = server.address.port
            server.createContext("/range/playlist.m3u8") { ex ->
                val body = """
                    #EXTM3U
                    #EXT-X-TARGETDURATION:1
                    #EXT-X-MEDIA-SEQUENCE:1
                    #EXTINF:1.0,
                    #EXT-X-BYTERANGE:3@3
                    blob.ts
                    #EXT-X-ENDLIST
                """.trimIndent().toByteArray()
                ex.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            server.createContext("/range/blob.ts") { ex ->
                ex.requestHeaders.getFirst("Range")?.let { observedRangeHeader.add(it) }
                val fullResource = "AAABBBCCC".toByteArray()
                // Server ignores Range and sends HTTP 200 OK with full resource!
                ex.sendResponseHeaders(200, fullResource.size.toLong())
                ex.responseBody.use { it.write(fullResource) }
            }
            server.start()

            var writtenFile: File? = null
            val recorder = LiveStreamRecorder(
                callFactory = OkHttpClient.Builder().build(),
                sinkFactory = createTempSinkFactory { writtenFile = it }
            )
            val (room, stream) = sampleHlsRoomAndStream("http://127.0.0.1:$port/range/playlist.m3u8")
            recorder.startRecording(room, stream)
            awaitFinished(recorder)

            val saved = recorder.state.value as? RecordingState.Saved
            assertNotNull("Expected HTTP 200 Range slice to save cleanly, got ${recorder.state.value}", saved)
            assertEquals(listOf("bytes=3-5"), observedRangeHeader)
            assertEquals("BBB", writtenFile!!.readText())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun p2_1_standaloneHlsHttp206RejectsMismatchedContentRangeAndTruncatedBody() {
        val playlist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:1
            #EXTINF:1.0,
            #EXT-X-BYTERANGE:3@3
            blob.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        // Case A: HTTP 206 with mismatched Content-Range
        val mismatchFactory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/r206/playlist.m3u8" -> textResponse(req, playlist)
                "/r206/blob.ts" -> Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(206)
                    .message("Partial Content")
                    .header("Content-Range", "bytes 0-2/9")
                    .body("AAA".toByteArray().toResponseBody("application/octet-stream".toMediaType()))
                    .build()
                else -> errorResponse(req, 404)
            }
        }
        val recMismatch = LiveStreamRecorder(mismatchFactory, createTempSinkFactory {})
        val (room, stream) = sampleHlsRoomAndStream("https://cdn.example.com/r206/playlist.m3u8")
        recMismatch.startRecording(room, stream)
        awaitFinished(recMismatch)
        assertTrue("Mismatched Content-Range must fail recording", recMismatch.state.value is RecordingState.Failed)

        // Case B: HTTP 206 with truncated body (2 bytes instead of 3)
        val truncatedFactory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/r206/playlist.m3u8" -> textResponse(req, playlist)
                "/r206/blob.ts" -> Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(206)
                    .message("Partial Content")
                    .header("Content-Range", "bytes 3-5/9")
                    .body("BB".toByteArray().toResponseBody("application/octet-stream".toMediaType()))
                    .build()
                else -> errorResponse(req, 404)
            }
        }
        val recTruncated = LiveStreamRecorder(truncatedFactory, createTempSinkFactory {})
        recTruncated.startRecording(room, stream)
        awaitFinished(recTruncated)
        assertTrue("Truncated HTTP 206 body must fail recording", recTruncated.state.value is RecordingState.Failed)
    }

    // =========================================================================
    // P2-2: Shared HLS tap 8-16 MiB admission & explicit gap reporting on drop
    // =========================================================================

    @Test
    fun p2_2_hlsTapEventQueueAdmits10MiBSegmentIntact() {
        val queue = HlsTapEventQueue()
        val slabSize = 64 * 1024
        val totalBytes = 10 * 1024 * 1024 // 10 MiB (between old 8 MiB queue cap and 16 MiB hub cap)
        val slabCount = totalBytes / slabSize
        val chunks = List(slabCount) { idx ->
            ByteArray(slabSize).also { arr -> arr[0] = (idx and 0xFF).toByte() }
        }
        val chunkLengths = IntArray(slabCount) { slabSize }

        val bigSeg = HlsTappedSegment(
            sourceGeneration = 1L,
            url = "https://cdn.example.com/live/seg_10mb.ts",
            byteRange = null,
            sequenceNumber = 42L,
            partIndex = null,
            usesFmp4InitMap = false,
            initMapCacheKey = null,
            initMapUrl = null,
            initMapByteRange = null,
            chunks = chunks,
            chunkLengths = chunkLengths,
            totalBytes = totalBytes
        )

        queue.onMediaSegment(bigSeg)

        assertFalse("10 MiB segment must NOT trigger overflow drop", queue.consumeOverflowDropped())
        assertTrue("lastMediaArrivalAtMs must update on successful admission", queue.lastMediaArrivalAtMs.get() > 0L)
        val received = queue.channel.tryReceive().getOrNull()
        assertTrue("Expected HlsTapEvent.MediaSegment, got $received", received is HlsTapEvent.MediaSegment)
        val mediaEv = received as HlsTapEvent.MediaSegment
        assertEquals(totalBytes, mediaEv.segment.totalBytes)
        assertEquals(slabCount, mediaEv.segment.chunks.size)
        queue.onEventConsumed(mediaEv)
    }

    @Test
    fun p2_2_hlsTapEventQueueOverflowEmitsMediaSegmentDroppedAndLeavesLastArrivalUntouched() {
        val smallQueue = HlsTapEventQueue(maxMediaBytes = 1024L)
        val oversized = HlsTappedSegment(
            sourceGeneration = 1L,
            url = "https://cdn.example.com/live/too_big.ts",
            byteRange = null,
            sequenceNumber = 1L,
            partIndex = null,
            usesFmp4InitMap = false,
            initMapCacheKey = null,
            initMapUrl = null,
            initMapByteRange = null,
            chunks = listOf(ByteArray(2048)),
            chunkLengths = intArrayOf(2048),
            totalBytes = 2048
        )

        smallQueue.onMediaSegment(oversized)

        assertTrue(smallQueue.consumeOverflowDropped())
        assertEquals("Rejected segment must NOT advance lastMediaArrivalAtMs", 0L, smallQueue.lastMediaArrivalAtMs.get())
        val ev = smallQueue.channel.tryReceive().getOrNull()
        assertTrue("Overflow must enqueue MediaSegmentDropped notification, got $ev", ev is HlsTapEvent.MediaSegmentDropped)
    }

    @Test
    fun p2_2_oversizedTapSegmentDropFlagsSavedPartialOrFailedNeverSilentCleanSaved() {
        val hub = HlsStreamTapHub()
        val baseUrl = "https://cdn.example.com/big"
        val playlist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:4
            #EXT-X-MEDIA-SEQUENCE:100
            #EXTINF:4.0,
            seg100.ts
            #EXTINF:4.0,
            seg101_huge.ts
            #EXTINF:4.0,
            seg102.ts
        """.trimIndent()

        // 17 MiB exceeds HlsStreamTapHub.MAX_SINGLE_HLS_SEGMENT_BYTES (16 MiB)
        val oversizedBytes = ByteArray(17 * 1024 * 1024)
        val resources = HashMap<String, ByteArray>().apply {
            put("$baseUrl/index.m3u8", playlist.toByteArray())
            put("$baseUrl/seg100.ts", "OK100|".toByteArray())
            put("$baseUrl/seg101_huge.ts", oversizedBytes)
            put("$baseUrl/seg102.ts", "OK102".toByteArray())
        }
        val teeFactory = TeeingHlsDataSource.Factory(
            delegateFactory = InMemoryHlsDataSourceFactory(resources),
            hub = hub,
            sourceGeneration = 1L
        )
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/index.m3u8")

        val provider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
            }
        }

        // Case A: Other segments committed + 17 MiB dropped -> Saved(isPartial=true, warning!=null)
        var partialFile: File? = null
        val partialRecorder = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { partialFile = it },
            tapProvider = provider
        )
        val (room, stream) = sampleHlsRoomAndStream("$baseUrl/index.m3u8")
        partialRecorder.startRecording(room, stream)

        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg100.ts")
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg101_huge.ts")
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg102.ts")

        awaitCondition(timeoutMs = 2_500L) { partialRecorder.activeBytesWritten >= "OK100|OK102".length.toLong() }
        partialRecorder.prepareStop()
        val partialItem = partialRecorder.stopRecording()

        assertNotNull(partialItem)
        val partialState = partialRecorder.state.value as RecordingState.Saved
        assertTrue("Unrecoverable oversized drop must mark Saved.isPartial == true", partialState.isPartial)
        assertTrue("Unrecoverable oversized drop must mark item.isPartial == true", partialItem!!.isPartial)
        assertFalse("Must include non-blank warning explaining gap", partialState.warning.isNullOrBlank())
        assertEquals("OK100|OK102", partialFile!!.readText())

        // Case B: ONLY oversized 17 MiB segment arrives -> 0 media committed -> Failed (never Saved or Idle)
        val discardCalled = AtomicBoolean(false)
        val emptyFailRecorder = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = RecordingOutputSinkFactory { fileName, _ ->
                object : RecordingOutputSink {
                    override val fileName: String = fileName
                    override val uriString: String = "file:///tmp/$fileName"
                    override val filePath: String = "/tmp/$fileName"
                    override val outputStream: OutputStream = ByteArrayOutputStream()
                    override fun finalizeSink(sizeBytes: Long, durationSec: Long) = Unit
                    override fun discardSink() {
                        discardCalled.set(true)
                    }
                }
            },
            tapProvider = provider
        )
        emptyFailRecorder.startRecording(room, stream)
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg101_huge.ts")
        Thread.sleep(100L)
        emptyFailRecorder.prepareStop()
        assertNull(emptyFailRecorder.stopRecording())
        assertTrue(
            "Zero committed media with dropped segment must emit Failed, got ${emptyFailRecorder.state.value}",
            emptyFailRecorder.state.value is RecordingState.Failed
        )
        assertTrue(discardCalled.get())
    }

    // =========================================================================
    // P2-3: External demuxed audio detection & muxed variant selection
    // =========================================================================

    @Test
    fun p2_3_externalAudioOnlyMasterRefusesMuteRecordingInStandaloneAndTapFallback() {
        val demuxedOnlyMaster = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Main",DEFAULT=YES,URI="audio.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="aud"
            video_only_1080p.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2",AUDIO="aud"
            video_only_720p.m3u8
        """.trimIndent()

        val parsed = HlsPlaylistParser.parse(demuxedOnlyMaster, "https://cdn.example.com/demux/master.m3u8")
            as HlsPlaylistParser.HlsParsedPlaylist.Master
        assertTrue(parsed.hasExternalDemuxedAudio)
        assertNull("Master with only external-audio video variants must have bestMuxedVariant() == null", parsed.bestMuxedVariant())

        // 1. Standalone mode: refuses immediately without 5x retries and never fetches video_only_1080p.m3u8
        val masterRequests = AtomicInteger(0)
        val videoOnlyRequests = AtomicInteger(0)
        val callFactory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/demux/master.m3u8" -> {
                    masterRequests.incrementAndGet()
                    textResponse(req, demuxedOnlyMaster)
                }
                "/demux/video_only_1080p.m3u8" -> {
                    videoOnlyRequests.incrementAndGet()
                    textResponse(
                        req,
                        "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1.0,\nseg0.ts\n#EXT-X-ENDLIST"
                    )
                }
                else -> errorResponse(req, 404)
            }
        }

        val standaloneRec = LiveStreamRecorder(callFactory, createTempSinkFactory {})
        val (room, stream) = sampleHlsRoomAndStream("https://cdn.example.com/demux/master.m3u8")
        standaloneRec.startRecording(room, stream)
        awaitFinished(standaloneRec)

        val standaloneState = standaloneRec.state.value
        assertTrue("Expected Failed for demuxed-only HLS master, got $standaloneState", standaloneState is RecordingState.Failed)
        assertTrue((standaloneState as RecordingState.Failed).reason.contains("分离音轨"))
        assertEquals("Unsupported external audio must NOT retry 5 times", 1, masterRequests.get())
        assertEquals("Must NEVER fetch video-only variant", 0, videoOnlyRequests.get())

        // 2. Shared-tap fallback mode: hub detects external audio, recorder refuses silent fallback
        masterRequests.set(0)
        videoOnlyRequests.set(0)
        val hub = HlsStreamTapHub()
        val resources = mapOf("https://cdn.example.com/demux/master.m3u8" to demuxedOnlyMaster.toByteArray())
        val teeFactory = TeeingHlsDataSource.Factory(
            delegateFactory = InMemoryHlsDataSourceFactory(resources),
            hub = hub,
            sourceGeneration = 1L
        )
        simulatePlayerReadToEof(teeFactory.createDataSource(), "https://cdn.example.com/demux/master.m3u8")
        assertTrue(hub.hasIncompatibleExternalAudio)

        val tapProvider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
            }
        }
        val tapRec = LiveStreamRecorder(callFactory, createTempSinkFactory {}, tapProvider)
        tapRec.startRecording(room, stream)
        awaitFinished(tapRec)

        val tapState = tapRec.state.value
        assertTrue("Expected Failed on tap fallback for demuxed-only HLS, got $tapState", tapState is RecordingState.Failed)
        assertTrue((tapState as RecordingState.Failed).reason.contains("分离音轨"))
        assertEquals(0, videoOnlyRequests.get())
    }

    @Test
    fun p2_3_mixedMasterWithDemuxedAndMuxedVariantsSelectsMuxedVariantAndRecordsCleanly() {
        val mixedMaster = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Main",DEFAULT=YES,URI="audio.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=12000000,RESOLUTION=3840x2160,CODECS="hev1.1.6.L150.90,mp4a.40.2",AUDIO="aud"
            4k_demuxed.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2"
            1080p_muxed.m3u8
        """.trimIndent()

        val parsed = HlsPlaylistParser.parse(mixedMaster, "https://cdn.example.com/mix/master.m3u8")
            as HlsPlaylistParser.HlsParsedPlaylist.Master
        assertTrue(parsed.hasExternalDemuxedAudio)
        val muxed = parsed.bestMuxedVariant()
        assertNotNull(muxed)
        assertEquals("https://cdn.example.com/mix/1080p_muxed.m3u8", muxed!!.url)

        val demuxedRequested = AtomicBoolean(false)
        val callFactory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/mix/master.m3u8" -> textResponse(req, mixedMaster)
                "/mix/4k_demuxed.m3u8" -> {
                    demuxedRequested.set(true)
                    errorResponse(req, 500)
                }
                "/mix/1080p_muxed.m3u8" -> textResponse(
                    req,
                    """
                        #EXTM3U
                        #EXT-X-TARGETDURATION:1
                        #EXT-X-MEDIA-SEQUENCE:1
                        #EXTINF:1.0,
                        muxed_seg0.ts
                        #EXT-X-ENDLIST
                    """.trimIndent()
                )
                "/mix/muxed_seg0.ts" -> binaryResponse(req, "MUXED_AV_OK".toByteArray())
                else -> errorResponse(req, 404)
            }
        }

        var writtenFile: File? = null
        val recorder = LiveStreamRecorder(callFactory, createTempSinkFactory { writtenFile = it })
        val (room, stream) = sampleHlsRoomAndStream("https://cdn.example.com/mix/master.m3u8")
        recorder.startRecording(room, stream)
        awaitFinished(recorder)

        val saved = recorder.state.value as? RecordingState.Saved
        assertNotNull("Expected muxed variant to record cleanly, got ${recorder.state.value}", saved)
        assertFalse(saved!!.isPartial)
        assertFalse("Must NOT fetch demuxed video-only variant", demuxedRequested.get())
        assertEquals("MUXED_AV_OK", writtenFile!!.readText())
    }

    // =========================================================================
    // Round 2 Audit Regression Tests (Findings #1, #2, #5, #6, #7)
    // =========================================================================

    @Test
    fun round2_finding1_emptyHttp200MediaSegmentAndInitMapNeverEmitCleanSaved() {
        // Case A: Segment 1 succeeds, Segment 2 returns HTTP 200 with 0-byte body -> Saved(isPartial = true, warning != null)
        val twoSegPlaylist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:10
            #EXTINF:1.0,
            seg10.ts
            #EXTINF:1.0,
            seg11_empty.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        val callFactoryA = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/empty/index.m3u8" -> textResponse(req, twoSegPlaylist)
                "/empty/seg10.ts" -> binaryResponse(req, "SEG10_VALID".toByteArray())
                "/empty/seg11_empty.ts" -> binaryResponse(req, ByteArray(0))
                else -> errorResponse(req, 404)
            }
        }
        var writtenFileA: File? = null
        val recA = LiveStreamRecorder(callFactoryA, createTempSinkFactory { writtenFileA = it })
        val (roomA, streamA) = sampleHlsRoomAndStream("https://cdn.example.com/empty/index.m3u8")
        recA.startRecording(roomA, streamA)
        awaitFinished(recA)

        val stateA = recA.state.value
        assertTrue(
            "Empty HTTP 200 second segment must emit Saved(isPartial=true) or Failed, got $stateA",
            stateA is RecordingState.Saved && stateA.isPartial && !stateA.warning.isNullOrBlank()
        )
        assertEquals("SEG10_VALID", writtenFileA!!.readText())

        // Case B: First segment returns HTTP 200 with 0-byte body -> Failed
        val oneSegPlaylist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:1
            #EXTINF:1.0,
            seg1_empty.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        val callFactoryB = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/empty1/index.m3u8" -> textResponse(req, oneSegPlaylist)
                "/empty1/seg1_empty.ts" -> binaryResponse(req, ByteArray(0))
                else -> errorResponse(req, 404)
            }
        }
        val recB = LiveStreamRecorder(callFactoryB, createTempSinkFactory {})
        val (roomB, streamB) = sampleHlsRoomAndStream("https://cdn.example.com/empty1/index.m3u8")
        recB.startRecording(roomB, streamB)
        awaitFinished(recB)
        assertTrue("Empty HTTP 200 first segment must emit Failed, got ${recB.state.value}", recB.state.value is RecordingState.Failed)

        // Case C: Init map returns HTTP 200 with 0-byte body -> Failed
        val initEmptyPlaylist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:1
            #EXT-X-MAP:URI="init_empty.mp4"
            #EXTINF:1.0,
            seg1.m4s
            #EXT-X-ENDLIST
        """.trimIndent()
        val callFactoryC = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/emptyinit/index.m3u8" -> textResponse(req, initEmptyPlaylist)
                "/emptyinit/init_empty.mp4" -> binaryResponse(req, ByteArray(0))
                "/emptyinit/seg1.m4s" -> binaryResponse(req, "SEG1".toByteArray())
                else -> errorResponse(req, 404)
            }
        }
        val recC = LiveStreamRecorder(callFactoryC, createTempSinkFactory {})
        val (roomC, streamC) = sampleHlsRoomAndStream("https://cdn.example.com/emptyinit/index.m3u8")
        recC.startRecording(roomC, streamC)
        awaitFinished(recC)
        assertTrue("Empty HTTP 200 init map must emit Failed, got ${recC.state.value}", recC.state.value is RecordingState.Failed)
    }

    @Test
    fun round2_finding1_sharedTapZeroByteHttp200SegmentRecordsPartialGapNeverCleanSaved() {
        val hub = HlsStreamTapHub()
        val baseUrl = "https://cdn.example.com/tapempty"
        val playlist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXTINF:2.0,
            seg100.ts
            #EXTINF:2.0,
            seg101_zero.ts
            #EXTINF:2.0,
            seg102.ts
        """.trimIndent()
        val resources = mapOf(
            "$baseUrl/index.m3u8" to playlist.toByteArray(),
            "$baseUrl/seg100.ts" to "SEG100|".toByteArray(),
            "$baseUrl/seg101_zero.ts" to ByteArray(0),
            "$baseUrl/seg102.ts" to "SEG102".toByteArray()
        )
        val teeFactory = TeeingHlsDataSource.Factory(
            delegateFactory = InMemoryHlsDataSourceFactory(resources),
            hub = hub,
            sourceGeneration = 1L
        )
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/index.m3u8")

        val provider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
            }
        }

        var writtenFile: File? = null
        val recorder = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { writtenFile = it },
            tapProvider = provider
        )
        val (room, stream) = sampleHlsRoomAndStream("$baseUrl/index.m3u8")
        recorder.startRecording(room, stream)

        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg100.ts")
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg101_zero.ts")
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg102.ts")

        awaitCondition(timeoutMs = 2_500L) { recorder.activeBytesWritten >= "SEG100|SEG102".length.toLong() }
        recorder.prepareStop()
        val saved = recorder.stopRecording()

        assertNotNull(saved)
        val state = recorder.state.value as RecordingState.Saved
        assertTrue("Zero-byte shared-tap segment must flag Saved.isPartial == true", state.isPartial)
        assertFalse("Zero-byte shared-tap segment must include non-blank warning", state.warning.isNullOrBlank())
        assertEquals("SEG100|SEG102", writtenFile!!.readText())
    }

    @Test
    fun round2_finding2_llHlsTargetDuration2Two1sPartsThenFull2_4sSegmentPreservesTail() {
        val pollCounter = AtomicInteger(0)
        val poll1 = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init.mp4"
            #EXT-X-PART:DURATION=1.0,URI="seg100.p0.m4s",INDEPENDENT=YES
            #EXT-X-PART:DURATION=1.0,URI="seg100.p1.m4s"
        """.trimIndent()
        val poll2 = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:2.4,
            seg100.m4s
            #EXTINF:2.0,
            seg101.m4s
            #EXT-X-ENDLIST
        """.trimIndent()

        val callFactory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/ll_td/index.m3u8" -> textResponse(req, if (pollCounter.incrementAndGet() == 1) poll1 else poll2)
                "/ll_td/init.mp4" -> binaryResponse(req, "INIT|".toByteArray())
                "/ll_td/seg100.p0.m4s" -> binaryResponse(req, "P0|".toByteArray())
                "/ll_td/seg100.p1.m4s" -> binaryResponse(req, "P1|".toByteArray())
                "/ll_td/seg100.m4s" -> binaryResponse(req, "P0|P1|TAIL|".toByteArray())
                "/ll_td/seg101.m4s" -> binaryResponse(req, "NEXT".toByteArray())
                else -> errorResponse(req, 404)
            }
        }

        var writtenFile: File? = null
        val recorder = LiveStreamRecorder(callFactory, createTempSinkFactory { writtenFile = it })
        val (room, stream) = sampleHlsRoomAndStream("https://cdn.example.com/ll_td/index.m3u8")
        recorder.startRecording(room, stream)
        awaitFinished(recorder)

        val saved = recorder.state.value as? RecordingState.Saved
        assertNotNull("Expected clean Saved state, got ${recorder.state.value}", saved)
        assertFalse("Full 2.4s segment superseding staged 1.0+1.0 parts must save cleanly", saved!!.isPartial)
        assertEquals("INIT|P0|P1|TAIL|NEXT", writtenFile!!.readText())
    }

    @Test
    fun round2_finding2_llHlsRolloverWhenFullSeq100EvictedAfterTwo1sPartsFlagsPartial() {
        val pollCounter = AtomicInteger(0)
        val poll1 = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init.mp4"
            #EXT-X-PART:DURATION=1.0,URI="seg100.p0.m4s",INDEPENDENT=YES
            #EXT-X-PART:DURATION=1.0,URI="seg100.p1.m4s"
        """.trimIndent()
        val poll2 = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:101
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:2.0,
            seg101.m4s
            #EXT-X-ENDLIST
        """.trimIndent()

        val callFactory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/ll_evict/index.m3u8" -> textResponse(req, if (pollCounter.incrementAndGet() == 1) poll1 else poll2)
                "/ll_evict/init.mp4" -> binaryResponse(req, "INIT|".toByteArray())
                "/ll_evict/seg100.p0.m4s" -> binaryResponse(req, "P0|".toByteArray())
                "/ll_evict/seg100.p1.m4s" -> binaryResponse(req, "P1|".toByteArray())
                "/ll_evict/seg101.m4s" -> binaryResponse(req, "NEXT".toByteArray())
                else -> errorResponse(req, 404)
            }
        }

        var writtenFile: File? = null
        val recorder = LiveStreamRecorder(callFactory, createTempSinkFactory { writtenFile = it })
        val (room, stream) = sampleHlsRoomAndStream("https://cdn.example.com/ll_evict/index.m3u8")
        recorder.startRecording(room, stream)
        awaitFinished(recorder)

        val saved = recorder.state.value as? RecordingState.Saved
        assertNotNull("Expected partial Saved state, got ${recorder.state.value}", saved)
        assertTrue("Rollover without authoritative full #EXTINF must mark isPartial == true", saved!!.isPartial)
        assertFalse("Rollover without full #EXTINF must include a non-blank warning", saved.warning.isNullOrBlank())
        assertEquals("INIT|P0|P1|NEXT", writtenFile!!.readText())
    }

    @Test
    fun round2_finding2_llHlsSharedTapTargetDuration2Two1sPartsThenFull2_4sPreservesTail() {
        val hub = HlsStreamTapHub()
        val baseUrl = "https://cdn.example.com/lltap24"
        val poll1 = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init.mp4"
            #EXT-X-PART:DURATION=1.0,URI="seg100.p0.m4s",INDEPENDENT=YES
            #EXT-X-PART:DURATION=1.0,URI="seg100.p1.m4s"
        """.trimIndent()
        val poll2 = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:2.4,
            seg100.m4s
            #EXTINF:2.0,
            seg101.m4s
        """.trimIndent()

        val resources = Collections.synchronizedMap(HashMap<String, ByteArray>()).apply {
            put("$baseUrl/index.m3u8", poll1.toByteArray())
            put("$baseUrl/init.mp4", "INIT|".toByteArray())
            put("$baseUrl/seg100.p0.m4s", "P0|".toByteArray())
            put("$baseUrl/seg100.p1.m4s", "P1|".toByteArray())
            put("$baseUrl/seg100.m4s", "P0|P1|TAIL|".toByteArray())
            put("$baseUrl/seg101.m4s", "NEXT".toByteArray())
        }
        val teeFactory = TeeingHlsDataSource.Factory(
            delegateFactory = InMemoryHlsDataSourceFactory(resources),
            hub = hub,
            sourceGeneration = 1L
        )
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/index.m3u8")
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/init.mp4")

        val httpCalls = AtomicInteger(0)
        val provider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
            }
        }

        var writtenFile: File? = null
        val recorder = LiveStreamRecorder(
            callFactory = fakeCallFactory { req ->
                httpCalls.incrementAndGet()
                errorResponse(req, 500)
            },
            sinkFactory = createTempSinkFactory { writtenFile = it },
            tapProvider = provider
        )
        val (room, stream) = sampleHlsRoomAndStream("$baseUrl/index.m3u8")
        recorder.startRecording(room, stream)

        // Player reads P0 (1.0s), P1 (1.0s) under TARGETDURATION=2 -> MUST remain staged, NOT committed early!
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg100.p0.m4s")
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg100.p1.m4s")
        resources["$baseUrl/index.m3u8"] = poll2.toByteArray()
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/index.m3u8")
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg100.m4s")
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg101.m4s")

        val expected = "INIT|P0|P1|TAIL|NEXT"
        awaitCondition(timeoutMs = 2_500L) { recorder.activeBytesWritten >= expected.length.toLong() }
        recorder.prepareStop()
        val saved = recorder.stopRecording()

        assertNotNull(saved)
        assertFalse("Authoritative full 2.4s segment must save cleanly", saved!!.isPartial)
        assertEquals(0, httpCalls.get())
        assertEquals(expected, writtenFile!!.readText())
    }

    @Test
    fun round2_finding5_http206MissingContentRangeHeaderIsRejectedAndNotWritten() {
        val playlist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:1
            #EXTINF:1.0,
            #EXT-X-BYTERANGE:3@3
            blob.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        val observedRanges = Collections.synchronizedList(ArrayList<String>())
        val missingHeaderFactory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/r206miss/playlist.m3u8" -> textResponse(req, playlist)
                "/r206miss/blob.ts" -> {
                    req.header("Range")?.let { observedRanges.add(it) }
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(206)
                        .message("Partial Content")
                        // Intentionally omit Content-Range header and serve wrong bytes!
                        .body("XXX".toByteArray().toResponseBody("application/octet-stream".toMediaType()))
                        .build()
                }
                else -> errorResponse(req, 404)
            }
        }

        val writtenBuffer = ByteArrayOutputStream()
        val discardCalled = AtomicBoolean(false)
        val recorder = LiveStreamRecorder(
            callFactory = missingHeaderFactory,
            sinkFactory = RecordingOutputSinkFactory { fileName, _ ->
                object : RecordingOutputSink {
                    override val fileName: String = fileName
                    override val uriString: String = "file:///tmp/$fileName"
                    override val filePath: String = "/tmp/$fileName"
                    override val outputStream: OutputStream = writtenBuffer
                    override fun finalizeSink(sizeBytes: Long, durationSec: Long) = Unit
                    override fun discardSink() {
                        discardCalled.set(true)
                    }
                }
            }
        )
        val (room, stream) = sampleHlsRoomAndStream("https://cdn.example.com/r206miss/playlist.m3u8")
        recorder.startRecording(room, stream)
        awaitFinished(recorder)

        assertEquals(listOf("bytes=3-5"), observedRanges)
        assertTrue(
            "HTTP 206 missing Content-Range must fail recording, got ${recorder.state.value}",
            recorder.state.value is RecordingState.Failed
        )
        assertEquals("Unverified HTTP 206 bytes must never be written", 0, writtenBuffer.size())
        assertTrue("Sink must be discarded on rejected HTTP 206", discardCalled.get())

        // Positive control: HTTP 206 WITH valid Content-Range commits cleanly
        val valid206Factory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/r206ok/playlist.m3u8" -> textResponse(req, playlist)
                "/r206ok/blob.ts" -> Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(206)
                    .message("Partial Content")
                    .header("Content-Range", "bytes 3-5/9")
                    .body("BBB".toByteArray().toResponseBody("application/octet-stream".toMediaType()))
                    .build()
                else -> errorResponse(req, 404)
            }
        }
        var okFile: File? = null
        val okRecorder = LiveStreamRecorder(valid206Factory, createTempSinkFactory { okFile = it })
        val (okRoom, okStream) = sampleHlsRoomAndStream("https://cdn.example.com/r206ok/playlist.m3u8")
        okRecorder.startRecording(okRoom, okStream)
        awaitFinished(okRecorder)
        val okSaved = okRecorder.state.value as? RecordingState.Saved
        assertNotNull(okSaved)
        assertFalse(okSaved!!.isPartial)
        assertEquals("BBB", okFile!!.readText())
    }

    @Test
    fun round2_finding6_fastTapDetachAndImmediateReattachDrainsOldQueueSegmentsAndDropAlerts() {
        val attachCount = AtomicInteger(0)
        val listeners = Collections.synchronizedList(ArrayList<HlsStreamTapListener>())
        val reattachedLatch = CountDownLatch(1)

        val seg1Bytes = "OLD_QUEUE_SEG1|".toByteArray()
        val seg2Bytes = "NEW_QUEUE_SEG2".toByteArray()

        fun makeTappedSeg(gen: Long, seq: Long, payload: ByteArray) = HlsTappedSegment(
            sourceGeneration = gen,
            url = "https://cdn.example.com/fast/seg$seq.ts",
            byteRange = null,
            sequenceNumber = seq,
            partIndex = null,
            usesFmp4InitMap = false,
            initMapCacheKey = null,
            initMapUrl = null,
            initMapByteRange = null,
            chunks = listOf(payload),
            chunkLengths = intArrayOf(payload.size),
            totalBytes = payload.size
        )

        val provider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                listeners.add(listener)
                val gen = attachCount.incrementAndGet().toLong()
                val boot = io.github.kasuganobot.stream.core.platform.HlsTapBootstrap(
                    sourceGeneration = gen,
                    playlistKnown = true,
                    usesFmp4InitMap = false,
                    hasIncompatibleExternalAudio = false,
                    initMapCacheKey = null,
                    initMapUrl = null,
                    initMapByteRange = null,
                    initMapBytes = null
                )
                val sub = SimpleSubscription {}
                if (gen == 1L) {
                    // Synchronously enqueue valid segment + drop alert + fast detach onto queue 1
                    // BEFORE the worker loop even runs its first iteration -> forces immediate reattach!
                    listener.onMediaSegment(makeTappedSeg(gen = 1L, seq = 100L, payload = seg1Bytes))
                    listener.onMediaSegmentDropped(sourceGeneration = 1L, reason = "旧队列超限分片已丢弃")
                    listener.onTapDetached("fast_source_reset")
                } else {
                    reattachedLatch.countDown()
                    listener.onMediaSegment(makeTappedSeg(gen = gen, seq = 101L, payload = seg2Bytes))
                }
                return HlsTapAttachment(sub, boot)
            }
        }

        var writtenFile: File? = null
        val recorder = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { writtenFile = it },
            tapProvider = provider
        )
        val (room, stream) = sampleHlsRoomAndStream("https://cdn.example.com/fast/index.m3u8")
        recorder.startRecording(room, stream)

        assertTrue("Expected fast reattach to create queue 2", reattachedLatch.await(2, TimeUnit.SECONDS))
        val expected = "OLD_QUEUE_SEG1|NEW_QUEUE_SEG2"
        awaitCondition(timeoutMs = 2_500L) { recorder.activeBytesWritten >= expected.length.toLong() }
        recorder.prepareStop()
        val saved = recorder.stopRecording()

        assertNotNull(saved)
        val state = recorder.state.value as RecordingState.Saved
        assertEquals(
            "Both old queue segment and new queue segment must be committed",
            expected,
            writtenFile!!.readText()
        )
        assertTrue(
            "Old queue MediaSegmentDropped alert must be preserved as Saved(isPartial = true)",
            state.isPartial
        )
        assertTrue(
            "Warning must preserve old queue drop reason, got: ${state.warning}",
            state.warning.orEmpty().contains("旧队列超限分片已丢弃")
        )
    }

    @Test
    fun round2_finding7_rfc8216MixedAudioGroupWithMuxedAndExternalAltRecordsCleanly() {
        val mixedAudioGroupMaster = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Main",DEFAULT=YES,AUTOSELECT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Alt",URI="alt.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="aud"
            main_1080p.m3u8
        """.trimIndent()

        val parsed = HlsPlaylistParser.parse(mixedAudioGroupMaster, "https://cdn.example.com/mgrp/master.m3u8")
            as HlsPlaylistParser.HlsParsedPlaylist.Master
        assertEquals(1, parsed.variants.size)
        val mainVariant = parsed.variants.single()
        assertFalse(
            "RFC 8216 §4.3.4.2.1 URI-less EXT-X-MEDIA:TYPE=AUDIO declares muxed audio inside the variant",
            parsed.hasExternalDemuxedAudioFor(mainVariant)
        )
        assertFalse(parsed.hasExternalDemuxedAudio)
        assertNotNull(parsed.bestMuxedVariant())
        assertEquals("https://cdn.example.com/mgrp/main_1080p.m3u8", parsed.bestMuxedVariant()!!.url)
        assertTrue(
            "Alternate external audio URL must still be tracked for HlsStreamTapHub detection",
            parsed.externalAudioUrls.contains("https://cdn.example.com/mgrp/alt.m3u8")
        )

        // 1. Standalone recorder records the muxed variant cleanly
        val callFactory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/mgrp/master.m3u8" -> textResponse(req, mixedAudioGroupMaster)
                "/mgrp/main_1080p.m3u8" -> textResponse(
                    req,
                    """
                        #EXTM3U
                        #EXT-X-TARGETDURATION:1
                        #EXT-X-MEDIA-SEQUENCE:1
                        #EXTINF:1.0,
                        seg0.ts
                        #EXT-X-ENDLIST
                    """.trimIndent()
                )
                "/mgrp/seg0.ts" -> binaryResponse(req, "MIXED_GROUP_MUXED_OK".toByteArray())
                else -> errorResponse(req, 404)
            }
        }
        var writtenFile: File? = null
        val recorder = LiveStreamRecorder(callFactory, createTempSinkFactory { writtenFile = it })
        val (room, stream) = sampleHlsRoomAndStream("https://cdn.example.com/mgrp/master.m3u8")
        recorder.startRecording(room, stream)
        awaitFinished(recorder)

        val saved = recorder.state.value as? RecordingState.Saved
        assertNotNull("Mixed audio group with URI-less muxed entry must record cleanly, got ${recorder.state.value}", saved)
        assertFalse(saved!!.isPartial)
        assertEquals("MIXED_GROUP_MUXED_OK", writtenFile!!.readText())

        // 2. HlsStreamTapHub keeps hasIncompatibleExternalAudio == false while playing muxed main,
        //    and flips to true ONLY if ExoPlayer actually opens the external alt.m3u8 rendition!
        val hub = HlsStreamTapHub()
        val tapResources = mapOf(
            "https://cdn.example.com/mgrp/master.m3u8" to mixedAudioGroupMaster.toByteArray(),
            "https://cdn.example.com/mgrp/main_1080p.m3u8" to "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1.0,\nseg0.ts".toByteArray(),
            "https://cdn.example.com/mgrp/alt.m3u8" to "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1.0,\nalt0.aac".toByteArray()
        )
        val teeFactory = TeeingHlsDataSource.Factory(
            delegateFactory = InMemoryHlsDataSourceFactory(tapResources),
            hub = hub,
            sourceGeneration = 1L
        )
        simulatePlayerReadToEof(teeFactory.createDataSource(), "https://cdn.example.com/mgrp/master.m3u8")
        simulatePlayerReadToEof(teeFactory.createDataSource(), "https://cdn.example.com/mgrp/main_1080p.m3u8")
        assertFalse("Playing muxed main track must NOT flag external audio", hub.hasIncompatibleExternalAudio)

        simulatePlayerReadToEof(teeFactory.createDataSource(), "https://cdn.example.com/mgrp/alt.m3u8")
        assertTrue("Opening external alt.m3u8 rendition MUST flag hasIncompatibleExternalAudio", hub.hasIncompatibleExternalAudio)
    }

    @Test
    fun round2_finding7_tapExternalAudioFallbackToDirectMediaSubPlaylistRefusesMuteRecording() {
        val demuxedMaster = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Main",DEFAULT=YES,URI="audio.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="aud"
            video_only.m3u8
        """.trimIndent()
        val directVideoOnlySubPlaylist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:1
            #EXTINF:1.0,
            v0.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        val hub = HlsStreamTapHub()
        val tapResources = mapOf(
            "https://cdn.example.com/directsub/master.m3u8" to demuxedMaster.toByteArray()
        )
        val teeFactory = TeeingHlsDataSource.Factory(
            delegateFactory = InMemoryHlsDataSourceFactory(tapResources),
            hub = hub,
            sourceGeneration = 1L
        )
        simulatePlayerReadToEof(teeFactory.createDataSource(), "https://cdn.example.com/directsub/master.m3u8")
        assertTrue(hub.hasIncompatibleExternalAudio)

        val segmentRequests = AtomicInteger(0)
        val callFactory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                // Fallback URL returns a direct Media sub-playlist (NOT Master)!
                "/directsub/video_only.m3u8" -> textResponse(req, directVideoOnlySubPlaylist)
                "/directsub/v0.ts" -> {
                    segmentRequests.incrementAndGet()
                    binaryResponse(req, "MUTE_VIDEO_MUST_NOT_WRITE".toByteArray())
                }
                else -> errorResponse(req, 404)
            }
        }
        val tapProvider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
            }
        }

        val recorder = LiveStreamRecorder(callFactory, createTempSinkFactory {}, tapProvider)
        val (room, stream) = sampleHlsRoomAndStream("https://cdn.example.com/directsub/video_only.m3u8")
        recorder.startRecording(room, stream)
        awaitFinished(recorder)

        val state = recorder.state.value
        assertTrue(
            "Direct sub-playlist fallback while tap flagged external audio MUST emit Failed, got $state",
            state is RecordingState.Failed
        )
        assertTrue((state as RecordingState.Failed).reason.contains("分离音轨"))
        assertEquals("Must NEVER download mute video segments", 0, segmentRequests.get())
    }

    // =========================================================================
    // Test Helpers
    // =========================================================================

    private fun awaitFinished(recorder: LiveStreamRecorder, timeoutMs: Long = 5_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (recorder.isRecording && System.currentTimeMillis() < deadline) {
            Thread.sleep(20L)
        }
        assertFalse("Recorder did not finish within ${timeoutMs}ms", recorder.isRecording)
    }

    private fun awaitCondition(timeoutMs: Long = 2_500L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            Thread.sleep(20L)
        }
    }

    private fun sampleHlsRoomAndStream(url: String): Pair<LiveRoom, PlayableStream> {
        val room = LiveRoom(
            platform = Platform.TWITCH,
            roomId = "regression_room",
            title = "Issue1 Regression Room",
            streamerName = "RegressionStreamer",
            status = LiveStatus.LIVE
        )
        val q = StreamQuality("chunked", "原画")
        val l = StreamLine("primary", "主线路")
        val stream = PlayableStream(
            platform = Platform.TWITCH,
            roomId = "regression_room",
            realRoomId = "regression_room",
            qualities = listOf(q),
            lines = listOf(l),
            currentQuality = q,
            currentLine = l,
            url = url,
            format = StreamFormat.HLS
        )
        return room to stream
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
                    fos.flush()
                    fos.close()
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

    private class SimpleSubscription(private val onClose: () -> Unit) : LiveStreamTapSubscription {
        private val attached = AtomicBoolean(true)
        override val isAttached: Boolean
            get() = attached.get()

        override fun close() {
            if (attached.compareAndSet(true, false)) {
                onClose()
            }
        }
    }

    private class InMemoryHlsDataSourceFactory(
        private val resources: Map<String, ByteArray>
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = object : DataSource, ResolvedUrlProvider {
            private var currentUrl: String? = null
            private var data: ByteArray = ByteArray(0)
            private var pos: Int = 0

            override val resolvedUrl: String?
                get() = currentUrl

            override fun addTransferListener(transferListener: TransferListener) = Unit

            override fun open(dataSpec: DataSpec): Long {
                val url = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                currentUrl = url
                val full = resources[url] ?: throw IOException("404: $url")
                val start = dataSpec.position.toInt().coerceIn(0, full.size)
                val end = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
                    (start + dataSpec.length.toInt()).coerceIn(start, full.size)
                } else {
                    full.size
                }
                data = full.copyOfRange(start, end)
                pos = 0
                return data.size.toLong()
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (length == 0) return 0
                val rem = data.size - pos
                if (rem <= 0) return C.RESULT_END_OF_INPUT
                val toRead = minOf(length, rem, 64 * 1024)
                System.arraycopy(data, pos, buffer, offset, toRead)
                pos += toRead
                return toRead
            }

            override fun getUri(): Uri? = null

            override fun close() {
                data = ByteArray(0)
                pos = 0
            }
        }
    }

    private fun simulatePlayerReadToEof(dataSource: DataSource, url: String) {
        val spec = buildPureJvmDataSpec(url)
        dataSource.open(spec)
        val scratch = ByteArray(64 * 1024)
        try {
            while (true) {
                val n = dataSource.read(scratch, 0, scratch.size)
                if (n == C.RESULT_END_OF_INPUT) break
            }
        } finally {
            dataSource.close()
        }
    }

    @Suppress("DEPRECATION")
    private fun buildPureJvmDataSpec(
        url: String,
        position: Long = 0L,
        length: Long = C.LENGTH_UNSET.toLong(),
        headers: Map<String, String> = emptyMap()
    ): DataSpec {
        val unsafeField = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = unsafeField.get(null) as Unsafe
        val spec = unsafe.allocateInstance(DataSpec::class.java) as DataSpec

        fun setObj(fieldName: String, value: Any?) {
            val f = DataSpec::class.java.getDeclaredField(fieldName)
            unsafe.putObject(spec, unsafe.objectFieldOffset(f), value)
        }

        fun setLong(fieldName: String, value: Long) {
            val f = DataSpec::class.java.getDeclaredField(fieldName)
            unsafe.putLong(spec, unsafe.objectFieldOffset(f), value)
        }

        setObj("httpRequestHeaders", headers)
        setObj("key", url)
        setObj("customData", url)
        setLong("position", position)
        setLong("length", length)
        return spec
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
}
