package io.github.kasuganobot.stream.recorder

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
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
import io.github.kasuganobot.stream.core.platform.HlsPublishedSegmentPartSpec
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
import java.util.concurrent.atomic.AtomicReference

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
    // Round 3 Audit Regression Tests (Codex Round 2 Findings #2, #5, #6, #7, #8)
    // =========================================================================

    @Test
    fun round3_finding2_crossSourceGenerationAndPlaylistProofNeverValidatesEarlierStagedParts() {
        // Case A: Source A (gen 1) stages seq 100 parts A0|A1, then switches generation to Source B (gen 2)
        // which publishes Source B's proof for seq 100 and next segment seq 101 BNEXT -> MUST mark isPartial = true!
        val hub = HlsStreamTapHub()
        val sourceABase = "https://cdn-a.example.com/live"
        val sourceBBase = "https://cdn-b.example.com/live"
        val playlistA = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init.mp4"
            #EXT-X-PART:DURATION=1.0,URI="seg100.p0.m4s",INDEPENDENT=YES
            #EXT-X-PART:DURATION=1.0,URI="seg100.p1.m4s"
        """.trimIndent()
        val playlistB = """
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
        """.trimIndent()

        val resources = Collections.synchronizedMap(HashMap<String, ByteArray>()).apply {
            put("$sourceABase/index.m3u8", playlistA.toByteArray())
            put("$sourceABase/init.mp4", "INIT_A|".toByteArray())
            put("$sourceABase/seg100.p0.m4s", "A0|".toByteArray())
            put("$sourceABase/seg100.p1.m4s", "A1|".toByteArray())
            put("$sourceBBase/index.m3u8", playlistB.toByteArray())
            put("$sourceBBase/init.mp4", "INIT_B|".toByteArray())
            put("$sourceBBase/seg101.m4s", "BNEXT".toByteArray())
        }

        val teeFactoryGen1 = TeeingHlsDataSource.Factory(
            delegateFactory = InMemoryHlsDataSourceFactory(resources),
            hub = hub,
            sourceGeneration = 1L
        )
        simulatePlayerReadToEof(teeFactoryGen1.createDataSource(), "$sourceABase/index.m3u8")
        simulatePlayerReadToEof(teeFactoryGen1.createDataSource(), "$sourceABase/init.mp4")

        val provider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
            }
        }

        var writtenFileA: File? = null
        val recorderA = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { writtenFileA = it },
            tapProvider = provider
        )
        val (room, stream) = sampleHlsRoomAndStream("$sourceABase/index.m3u8")
        recorderA.startRecording(room, stream)

        // Source A stages seq 100 A0|A1 (unproved by Source A)
        simulatePlayerReadToEof(teeFactoryGen1.createDataSource(), "$sourceABase/seg100.p0.m4s")
        simulatePlayerReadToEof(teeFactoryGen1.createDataSource(), "$sourceABase/seg100.p1.m4s")
        Thread.sleep(80L)

        // Source switches generation to Source B (gen 2), which publishes proof for seq 100 + seg101 BNEXT
        hub.advanceSourceGeneration(2L)
        val teeFactoryGen2 = TeeingHlsDataSource.Factory(
            delegateFactory = InMemoryHlsDataSourceFactory(resources),
            hub = hub,
            sourceGeneration = 2L
        )
        simulatePlayerReadToEof(teeFactoryGen2.createDataSource(), "$sourceBBase/index.m3u8")
        simulatePlayerReadToEof(teeFactoryGen2.createDataSource(), "$sourceBBase/init.mp4")
        simulatePlayerReadToEof(teeFactoryGen2.createDataSource(), "$sourceBBase/seg101.m4s")

        val expectedA = "INIT_A|A0|A1|INIT_B|BNEXT"
        awaitCondition(timeoutMs = 2_500L) { recorderA.activeBytesWritten >= expectedA.length.toLong() }
        val stopIdA = recorderA.prepareStop()
        val savedA = recorderA.stopRecording(stopIdA)

        assertNotNull(savedA)
        val stateA = recorderA.state.value as RecordingState.Saved
        assertEquals(expectedA, writtenFileA!!.readText())
        assertTrue(
            "Source B's proof for seq 100 MUST NOT validate Source A's staged parts across generation switch",
            stateA.isPartial && savedA!!.isPartial
        )
        assertFalse("Partial save after cross-source switch must have non-blank warning", stateA.warning.isNullOrBlank())

        // Case B: Same generation (gen 1), ABR media playlist switch (1080p.m3u8 -> 720p.m3u8)
        val hubAbr = HlsStreamTapHub()
        val abrBase = "https://cdn-abr.example.com/live"
        val playlist1080 = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-PART:DURATION=1.0,URI="1080p_100_p0.ts",INDEPENDENT=YES
            #EXT-X-PART:DURATION=1.0,URI="1080p_100_p1.ts"
        """.trimIndent()
        val playlist720 = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-PART:DURATION=1.0,URI="720p_100_p0.ts",INDEPENDENT=YES
            #EXT-X-PART:DURATION=1.0,URI="720p_100_p1.ts"
            #EXTINF:2.0,
            720p_100.ts
            #EXTINF:2.0,
            720p_101.ts
        """.trimIndent()
        val abrResources = mapOf(
            "$abrBase/1080p.m3u8" to playlist1080.toByteArray(),
            "$abrBase/1080p_100_p0.ts" to "H0|".toByteArray(),
            "$abrBase/1080p_100_p1.ts" to "H1|".toByteArray(),
            "$abrBase/720p.m3u8" to playlist720.toByteArray(),
            "$abrBase/720p_101.ts" to "LNEXT".toByteArray()
        )
        val abrTee = TeeingHlsDataSource.Factory(InMemoryHlsDataSourceFactory(abrResources), hubAbr, sourceGeneration = 1L)
        simulatePlayerReadToEof(abrTee.createDataSource(), "$abrBase/1080p.m3u8")

        val abrProvider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hubAbr.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hubAbr.detachListener(listener) }, boot)
            }
        }
        var writtenFileAbr: File? = null
        val recorderAbr = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { writtenFileAbr = it },
            tapProvider = abrProvider
        )
        val (abrRoom, abrStream) = sampleHlsRoomAndStream("$abrBase/1080p.m3u8")
        recorderAbr.startRecording(abrRoom, abrStream)

        simulatePlayerReadToEof(abrTee.createDataSource(), "$abrBase/1080p_100_p0.ts")
        simulatePlayerReadToEof(abrTee.createDataSource(), "$abrBase/1080p_100_p1.ts")
        Thread.sleep(80L)
        simulatePlayerReadToEof(abrTee.createDataSource(), "$abrBase/720p.m3u8")
        simulatePlayerReadToEof(abrTee.createDataSource(), "$abrBase/720p_101.ts")

        awaitCondition(timeoutMs = 2_500L) { recorderAbr.activeBytesWritten >= "H0|H1|LNEXT".length.toLong() }
        val stopAbr = recorderAbr.prepareStop()
        val savedAbr = recorderAbr.stopRecording(stopAbr)

        assertNotNull(savedAbr)
        assertEquals("H0|H1|LNEXT", writtenFileAbr!!.readText())
        assertTrue(
            "720p.m3u8 proof MUST NOT validate 1080p.m3u8 staged parts within the same generation",
            savedAbr!!.isPartial && !savedAbr.warning.isNullOrBlank()
        )

        // Case C (Control): Same sourceScopeKey (even with LL-HLS _HLS_msn/_HLS_part blocking reload query)
        // with matching concrete expectedPartKeys commits cleanly with isPartial == false!
        val hubCtrl = HlsStreamTapHub()
        val ctrlBase = "https://cdn-ctrl.example.com/live"
        val ctrlPoll1 = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init.mp4"
            #EXT-X-PART:DURATION=1.0,URI="seg100.p0.m4s",INDEPENDENT=YES
            #EXT-X-PART:DURATION=1.0,URI="seg100.p1.m4s"
        """.trimIndent()
        val ctrlPoll2 = """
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
        """.trimIndent()
        val ctrlResources = mapOf(
            "$ctrlBase/index.m3u8" to ctrlPoll1.toByteArray(),
            "$ctrlBase/index.m3u8?_HLS_msn=101&_HLS_part=0" to ctrlPoll2.toByteArray(),
            "$ctrlBase/init.mp4" to "INIT|".toByteArray(),
            "$ctrlBase/seg100.p0.m4s" to "P0|".toByteArray(),
            "$ctrlBase/seg100.p1.m4s" to "P1|".toByteArray(),
            "$ctrlBase/seg101.m4s" to "NEXT".toByteArray()
        )
        val ctrlTee = TeeingHlsDataSource.Factory(InMemoryHlsDataSourceFactory(ctrlResources), hubCtrl, sourceGeneration = 1L)
        simulatePlayerReadToEof(ctrlTee.createDataSource(), "$ctrlBase/index.m3u8")
        simulatePlayerReadToEof(ctrlTee.createDataSource(), "$ctrlBase/init.mp4")

        val ctrlProvider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hubCtrl.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hubCtrl.detachListener(listener) }, boot)
            }
        }
        var writtenCtrl: File? = null
        val recorderCtrl = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { writtenCtrl = it },
            tapProvider = ctrlProvider
        )
        val (ctrlRoom, ctrlStream) = sampleHlsRoomAndStream("$ctrlBase/index.m3u8")
        recorderCtrl.startRecording(ctrlRoom, ctrlStream)

        simulatePlayerReadToEof(ctrlTee.createDataSource(), "$ctrlBase/seg100.p0.m4s")
        simulatePlayerReadToEof(ctrlTee.createDataSource(), "$ctrlBase/seg100.p1.m4s")
        simulatePlayerReadToEof(ctrlTee.createDataSource(), "$ctrlBase/index.m3u8?_HLS_msn=101&_HLS_part=0")
        simulatePlayerReadToEof(ctrlTee.createDataSource(), "$ctrlBase/seg101.m4s")

        val expectedCtrl = "INIT|P0|P1|NEXT"
        awaitCondition(timeoutMs = 2_500L) { recorderCtrl.activeBytesWritten >= expectedCtrl.length.toLong() }
        val stopCtrl = recorderCtrl.prepareStop()
        val savedCtrl = recorderCtrl.stopRecording(stopCtrl)

        assertNotNull(savedCtrl)
        assertFalse("Same sourceScopeKey with matching expectedPartKeys must save cleanly", savedCtrl!!.isPartial)
        assertNull(savedCtrl.warning)
        assertEquals(expectedCtrl, writtenCtrl!!.readText())

        // Case D: Even within the same sourceScopeKey, mismatched concrete expectedPartKeys MUST be rejected!
        val tracker = HlsSegmentTracker()
        val sameScope = "tap:1:https://cdn-ctrl.example.com/live/index.m3u8"
        assertTrue(
            tracker.stagePartSegment(
                StagedHlsPart(
                    parentSequenceNumber = 200L,
                    partIndex = 0,
                    dedupKey = "/live/seg200_a0.m4s",
                    sourceScopeKey = sameScope,
                    durationSec = 1.0,
                    targetDurationSec = 2.0,
                    initMapCacheKey = null,
                    initMapUrl = null,
                    initMapByteRange = null,
                    chunks = listOf("A0".toByteArray()),
                    chunkLengths = intArrayOf(2),
                    totalBytes = 2
                )
            )
        )
        assertTrue(
            tracker.stagePartSegment(
                StagedHlsPart(
                    parentSequenceNumber = 200L,
                    partIndex = 1,
                    dedupKey = "/live/seg200_a1.m4s",
                    sourceScopeKey = sameScope,
                    durationSec = 1.0,
                    targetDurationSec = 2.0,
                    initMapCacheKey = null,
                    initMapUrl = null,
                    initMapByteRange = null,
                    chunks = listOf("A1".toByteArray()),
                    chunkLengths = intArrayOf(2),
                    totalBytes = 2
                )
            )
        )
        tracker.recordPublishedSegmentPartSpec(
            HlsPublishedSegmentPartSpec(
                sequenceNumber = 200L,
                durationSec = 2.0,
                expectedPartCount = 2,
                sourceScopeKey = sameScope,
                expectedPartKeys = listOf("/live/seg200_b0.m4s", "/live/seg200_b1.m4s")
            )
        )
        val flushMismatch = tracker.takeStagedSequenceForCommit(200L)
        assertNotNull(flushMismatch)
        assertFalse(
            "Published spec with mismatched expectedPartKeys must NOT prove staged parts complete",
            flushMismatch!!.isProvablyCompleteByManifest
        )
    }

    @Test
    fun round3_finding2_serverEndListWithUnprovedTrailingPartFlushesBytesAndMarksPartial() {
        // Exact Codex repro 2: server sends #EXT-X-ENDLIST with an unproved trailing #EXT-X-PART
        // (no #EXTINF covering seq 100, and user did NOT call stopRecording/prepareStop).
        val endListUnprovedPart = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:99
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:2.0,
            seg99.m4s
            #EXT-X-PART:DURATION=1.0,URI="seg100.p0.m4s",INDEPENDENT=YES
            #EXT-X-ENDLIST
        """.trimIndent()

        val callFactory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/eof_unproved/index.m3u8" -> textResponse(req, endListUnprovedPart)
                "/eof_unproved/init.mp4" -> binaryResponse(req, "INIT|".toByteArray())
                "/eof_unproved/seg99.m4s" -> binaryResponse(req, "SEG99|".toByteArray())
                "/eof_unproved/seg100.p0.m4s" -> binaryResponse(req, "TRAILING_P0".toByteArray())
                else -> errorResponse(req, 404)
            }
        }

        var writtenFile: File? = null
        val recorder = LiveStreamRecorder(callFactory, createTempSinkFactory { writtenFile = it })
        val (room, stream) = sampleHlsRoomAndStream("https://cdn.example.com/eof_unproved/index.m3u8")
        recorder.startRecording(room, stream)
        awaitFinished(recorder)

        val state = recorder.state.value as? RecordingState.Saved
        assertNotNull("Server EOF with unproved trailing part must still flush and save, got ${recorder.state.value}", state)
        assertEquals("INIT|SEG99|TRAILING_P0", writtenFile!!.readText())
        assertTrue("Server EOF with unproved trailing part MUST set Saved.isPartial == true", state!!.isPartial)
        assertTrue("Server EOF with unproved trailing part MUST set item.isPartial == true", state.item.isPartial)
        assertFalse("Server EOF partial warning must be non-blank", state.warning.isNullOrBlank())
    }

    @Test
    fun round3_finding5_strictRfc9110ContentRangeRejectsUnarySignsWhitespaceOverflowAndBadTapOffset() {
        // 1. Strict RFC 9110 §14.4 syntax & overflow unit checks
        assertFalse(HlsPlaylistParser.validateByteContentRange("bytes +3-5/+9", 3L, 3L))
        assertFalse(HlsPlaylistParser.validateByteContentRange("bytes +3-5/9", 3L, 3L))
        assertFalse(HlsPlaylistParser.validateByteContentRange("bytes 3-+5/9", 3L, 3L))
        assertFalse(HlsPlaylistParser.validateByteContentRange("bytes 3-5/+9", 3L, 3L))
        assertFalse(HlsPlaylistParser.validateByteContentRange("bytes -1-5/9", -1L, 7L))
        assertFalse(HlsPlaylistParser.validateByteContentRange("bytes 3--5/9", 3L, 3L))
        assertFalse(HlsPlaylistParser.validateByteContentRange("bytes  3-5/9", 3L, 3L))
        assertFalse(HlsPlaylistParser.validateByteContentRange("bytes 3 - 5 / 9", 3L, 3L))
        assertFalse(HlsPlaylistParser.validateByteContentRange("bytes 3-5/5", 3L, 3L))
        assertFalse(
            "Must reject Long overflow in expectedOffset + (expectedLength - 1)",
            HlsPlaylistParser.validateByteContentRange(
                header = "bytes ${Long.MAX_VALUE - 5}-${Long.MAX_VALUE}/*",
                expectedOffset = Long.MAX_VALUE - 5L,
                expectedLength = 10L
            )
        )
        assertFalse(
            "Must reject Long.MAX_VALUE + length 2 overflow",
            HlsPlaylistParser.validateByteContentRange(
                header = "bytes ${Long.MAX_VALUE}-${Long.MAX_VALUE}/*",
                expectedOffset = Long.MAX_VALUE,
                expectedLength = 2L
            )
        )
        assertTrue(HlsPlaylistParser.validateByteContentRange("bytes 3-5/9", 3L, 3L))
        assertTrue(HlsPlaylistParser.validateByteContentRange("BYTES 3-5/*", 3L, 3L))
        assertTrue(
            HlsPlaylistParser.validateByteContentRange(
                header = "bytes ${Long.MAX_VALUE}-${Long.MAX_VALUE}/*",
                expectedOffset = Long.MAX_VALUE,
                expectedLength = 1L
            )
        )
        assertFalse(LiveStreamRecorder.validateHttpContentRangeHeader("bytes +3-5/+9", 3L, 3L))

        // 2. Standalone recorder rejects unary '+' HTTP 206 Content-Range
        val playlist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:1
            #EXTINF:1.0,
            #EXT-X-BYTERANGE:3@3
            blob.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        val unaryPlusFactory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/r206plus/playlist.m3u8" -> textResponse(req, playlist)
                "/r206plus/blob.ts" -> Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(206)
                    .message("Partial Content")
                    .header("Content-Range", "bytes +3-5/+9")
                    .body("BBB".toByteArray().toResponseBody("application/octet-stream".toMediaType()))
                    .build()
                else -> errorResponse(req, 404)
            }
        }
        val unaryRec = LiveStreamRecorder(unaryPlusFactory, createTempSinkFactory {})
        val (uRoom, uStream) = sampleHlsRoomAndStream("https://cdn.example.com/r206plus/playlist.m3u8")
        unaryRec.startRecording(uRoom, uStream)
        awaitFinished(unaryRec)
        assertTrue(
            "Unary '+' Content-Range must be rejected with Failed, got ${unaryRec.state.value}",
            unaryRec.state.value is RecordingState.Failed
        )

        // 3. Shared tap TeeingHlsDataSource rejects HTTP 206 with wrong Content-Range offset (same length!)
        //    and notifies onMediaSegmentDropped so recorder flags Saved(isPartial = true)!
        val hub = HlsStreamTapHub()
        val tapBase = "https://cdn-range.example.com/live"
        val tapPlaylist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:10
            #EXTINF:1.0,
            #EXT-X-BYTERANGE:3@0
            blob.ts
            #EXTINF:1.0,
            #EXT-X-BYTERANGE:3@3
            blob.ts
            #EXTINF:1.0,
            #EXT-X-BYTERANGE:3@6
            blob.ts
        """.trimIndent()

        val fakeHttpFactory = DataSource.Factory {
            object : HttpDataSource, ResolvedUrlProvider {
                private var url: String = ""
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                private var code: Int = 200
                private var headers: Map<String, List<String>> = emptyMap()

                override val resolvedUrl: String
                    get() = url

                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun getResponseCode(): Int = code
                override fun getResponseHeaders(): Map<String, List<String>> = headers
                override fun setRequestProperty(name: String, value: String) = Unit
                override fun clearRequestProperty(name: String) = Unit
                override fun clearAllRequestProperties() = Unit

                override fun open(dataSpec: DataSpec): Long {
                    url = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    pos = 0
                    if (url.endsWith("index.m3u8")) {
                        code = 200
                        headers = mapOf("Content-Type" to listOf("application/vnd.apple.mpegurl"))
                        data = tapPlaylist.toByteArray()
                        return data.size.toLong()
                    }
                    code = 206
                    when (dataSpec.position) {
                        0L -> {
                            headers = mapOf("Content-Range" to listOf("bytes 0-2/9"))
                            data = "AAA".toByteArray()
                        }
                        3L -> {
                            // Exact length 3, WRONG offset (0-2 instead of 3-5)!
                            headers = mapOf("Content-Range" to listOf("bytes 0-2/9"))
                            data = "BAD".toByteArray()
                        }
                        else -> {
                            headers = mapOf("Content-Range" to listOf("bytes 6-8/9"))
                            data = "CCC".toByteArray()
                        }
                    }
                    return data.size.toLong()
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val toRead = minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, toRead)
                    pos += toRead
                    return toRead
                }

                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                }
            }
        }

        val teeFactory = TeeingHlsDataSource.Factory(fakeHttpFactory, hub, sourceGeneration = 1L)
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$tapBase/index.m3u8")

        val tapProvider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
            }
        }

        var tapFile: File? = null
        val tapRecorder = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { tapFile = it },
            tapProvider = tapProvider
        )
        val (tRoom, tStream) = sampleHlsRoomAndStream("$tapBase/index.m3u8")
        tapRecorder.startRecording(tRoom, tStream)

        // Read all 3 byte-ranged segments through TeeingHlsDataSource
        fun readRange(offset: Long, len: Long) {
            val ds = teeFactory.createDataSource()
            ds.open(buildPureJvmDataSpec("$tapBase/blob.ts", position = offset, length = len))
            val buf = ByteArray(64)
            try {
                while (ds.read(buf, 0, buf.size) != C.RESULT_END_OF_INPUT) {
                    // drain
                }
            } finally {
                ds.close()
            }
        }
        readRange(0L, 3L)
        readRange(3L, 3L) // wrong Content-Range offset 0-2/9 -> MUST be dropped, NEVER committed!
        readRange(6L, 3L)

        awaitCondition(timeoutMs = 2_500L) { tapRecorder.activeBytesWritten >= 6L }
        val stopTap = tapRecorder.prepareStop()
        val savedTap = tapRecorder.stopRecording(stopTap)

        assertNotNull(savedTap)
        assertEquals("Wrong-offset 206 segment 'BAD' must NOT be committed", "AAACCC", tapFile!!.readText())
        assertTrue("Wrong-offset 206 drop must flag Saved.isPartial == true", savedTap!!.isPartial)
        assertFalse("Wrong-offset 206 drop must carry non-blank warning", savedTap.warning.isNullOrBlank())
    }

    @Test
    fun round3_finding6_productionHlsTapHubCompletionBarrierPreventsSilentDropDuringReattach() {
        // Exact Codex repro #6:
        // Production HlsStreamTapHub dispatches segmentB outside lock; while paused right at callback
        // entry (before enqueuing into oldQueue), recorder detaches -> closes subscription -> drains
        // oldQueue -> reattaches newQueue -> commits segmentC.
        // Completion barrier MUST make subscription.close() wait until segmentB finishes enqueuing so
        // output is A|B|C intact (NEVER silent A|C with isPartial == false)!
        val hub = HlsStreamTapHub()
        val baseUrl = "https://cdn-barrier.example.com/live"
        val playlist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:100
            #EXTINF:1.0,
            seg100.ts
            #EXTINF:1.0,
            seg101.ts
            #EXTINF:1.0,
            seg102.ts
        """.trimIndent()
        val resources = mapOf(
            "$baseUrl/index.m3u8" to playlist.toByteArray(),
            "$baseUrl/seg100.ts" to "A|".toByteArray(),
            "$baseUrl/seg101.ts" to "B|".toByteArray(),
            "$baseUrl/seg102.ts" to "C".toByteArray()
        )
        val teeFactory = TeeingHlsDataSource.Factory(InMemoryHlsDataSourceFactory(resources), hub, sourceGeneration = 1L)
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/index.m3u8")

        val enteredSegmentB = CountDownLatch(1)
        val releaseSegmentB = CountDownLatch(1)
        val attachCount = AtomicInteger(0)
        val reattachedLatch = CountDownLatch(1)
        val firstListenerRef = AtomicReference<HlsStreamTapListener?>(null)
        val closeCompletedBeforeRelease = AtomicBoolean(false)

        val provider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val idx = attachCount.incrementAndGet()
                val wrappedListener = if (idx == 1) {
                    firstListenerRef.set(listener)
                    object : HlsStreamTapListener by listener {
                        override fun onMediaSegment(segment: HlsTappedSegment) {
                            if (segment.sequenceNumber == 101L) {
                                // Pause right at callback entry BEFORE enqueuing into oldQueue!
                                enteredSegmentB.countDown()
                                releaseSegmentB.await(3, TimeUnit.SECONDS)
                            }
                            listener.onMediaSegment(segment)
                        }
                    }
                } else {
                    reattachedLatch.countDown()
                    listener
                }
                val boot = hub.attachListener(wrappedListener, fallbackSourceGeneration = 1L)
                val sub = SimpleSubscription {
                    hub.detachListener(wrappedListener)
                    if (idx == 1 && releaseSegmentB.count > 0L) {
                        closeCompletedBeforeRelease.set(true)
                    }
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
        val (room, stream) = sampleHlsRoomAndStream("$baseUrl/index.m3u8")
        recorder.startRecording(room, stream)

        // 1. Deliver segmentA -> committed
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg100.ts")
        awaitCondition(timeoutMs = 2_000L) { recorder.activeBytesWritten >= 2L }

        // 2. Start producer thread delivering segmentB; it pauses at callback entry BEFORE oldQueue.onMediaSegment
        val producerB = Thread {
            simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg101.ts")
        }
        producerB.start()
        assertTrue("Expected producerB to reach callback entry", enteredSegmentB.await(2, TimeUnit.SECONDS))

        // 3. Signal detach on oldQueue so recorder enters close() -> drain -> reattach while segmentB is in-flight!
        firstListenerRef.get()!!.onTapDetached("simulated_fast_reattach")
        Thread.sleep(120L)
        assertFalse(
            "subscription.close() MUST block waiting for in-flight segmentB callback before reattaching",
            reattachedLatch.count == 0L
        )

        // 4. Release segmentB -> enqueues into oldQueue -> close() returns -> oldQueue drained -> newQueue attached!
        releaseSegmentB.countDown()
        producerB.join(3_000L)
        assertFalse("close() must never return before in-flight callback finished", closeCompletedBeforeRelease.get())
        assertTrue("Expected recorder to reattach newQueue after barrier", reattachedLatch.await(3, TimeUnit.SECONDS))

        // 5. Deliver segmentC on newQueue
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg102.ts")
        awaitCondition(timeoutMs = 2_500L) { recorder.activeBytesWritten >= "A|B|C".length.toLong() }

        val stopId = recorder.prepareStop()
        val saved = recorder.stopRecording(stopId)
        assertNotNull(saved)
        assertFalse("Intact barrier handover A|B|C should save cleanly", saved!!.isPartial)
        assertEquals("A|B|C", writtenFile!!.readText())

        // 6. Belt-and-suspenders check: HlsTapEventQueue.markClosed() flags any late media event immediately!
        val lateNotified = AtomicBoolean(false)
        val queue = HlsTapEventQueue(onLateEventAfterClose = { lateNotified.set(true) })
        queue.markClosed()
        queue.onMediaSegment(
            HlsTappedSegment(
                sourceGeneration = 1L,
                url = "$baseUrl/late.ts",
                byteRange = null,
                sequenceNumber = 999L,
                partIndex = null,
                usesFmp4InitMap = false,
                initMapCacheKey = null,
                initMapUrl = null,
                initMapByteRange = null,
                chunks = listOf("LATE".toByteArray()),
                chunkLengths = intArrayOf(4),
                totalBytes = 4
            )
        )
        assertTrue("Late segment arriving after markClosed() must trigger onLateEventAfterClose", lateNotified.get())
        assertNull("Closed queue must not enqueue late segments silently", queue.channel.tryReceive().getOrNull())
    }

    @Test
    fun round3_finding7_playableStreamHasExternalDemuxedAudioRefusesDirectSubPlaylistAndRenewal() {
        val videoOnlySubPlaylist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:1
            #EXTINF:1.0,
            v0.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        // Case A: Direct PlayableStream(hasExternalDemuxedAudio = true) refuses both tap attach and silent sub-playlist recording
        val segmentRequests = AtomicInteger(0)
        val tapAttachCalls = AtomicInteger(0)
        val callFactory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/twitch/variant_video_only.m3u8" -> textResponse(req, videoOnlySubPlaylist)
                "/twitch/v0.ts" -> {
                    segmentRequests.incrementAndGet()
                    binaryResponse(req, "SILENT_VIDEO_BYTES".toByteArray())
                }
                else -> errorResponse(req, 404)
            }
        }
        val tapProvider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment? {
                tapAttachCalls.incrementAndGet()
                return null
            }
        }

        val (room, baseStream) = sampleHlsRoomAndStream("https://cdn.example.com/twitch/variant_video_only.m3u8")
        val demuxedStream = baseStream.copy(hasExternalDemuxedAudio = true)

        val recorder = LiveStreamRecorder(callFactory, createTempSinkFactory {}, tapProvider)
        recorder.startRecording(room, demuxedStream)
        awaitFinished(recorder)

        val state = recorder.state.value
        assertTrue("Expected RecordingState.Failed for hasExternalDemuxedAudio=true sub-playlist, got $state", state is RecordingState.Failed)
        assertTrue((state as RecordingState.Failed).reason.contains("分离音轨"))
        assertEquals("Must NOT attach shared HLS tap when stream.hasExternalDemuxedAudio == true", 0, tapAttachCalls.get())
        assertEquals("Must NEVER download silent video-only segments", 0, segmentRequests.get())

        // Case B: Mid-recording streamRenewer refreshes into a demuxed sub-playlist -> stops without silent video
        val pollCount = AtomicInteger(0)
        val renewSegRequests = AtomicInteger(0)
        val renewCallFactory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/twitch/muxed_initial.m3u8" -> {
                    if (pollCount.incrementAndGet() == 1) {
                        textResponse(req, "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:1.0,\nseg1.ts")
                    } else {
                        errorResponse(req, 403)
                    }
                }
                "/twitch/seg1.ts" -> binaryResponse(req, "MUXED_SEG1".toByteArray())
                "/twitch/renewed_video_only.m3u8" -> textResponse(req, videoOnlySubPlaylist)
                "/twitch/v0.ts" -> {
                    renewSegRequests.incrementAndGet()
                    binaryResponse(req, "SILENT_AFTER_RENEW".toByteArray())
                }
                else -> errorResponse(req, 404)
            }
        }
        var renewFile: File? = null
        val renewRec = LiveStreamRecorder(renewCallFactory, createTempSinkFactory { renewFile = it })
        val (_, muxedInitial) = sampleHlsRoomAndStream("https://cdn.example.com/twitch/muxed_initial.m3u8")
        val renewedDemuxed = muxedInitial.copy(
            url = "https://cdn.example.com/twitch/renewed_video_only.m3u8",
            hasExternalDemuxedAudio = true
        )
        renewRec.startRecording(room, muxedInitial, streamRenewer = { renewedDemuxed })
        awaitFinished(renewRec)

        val renewState = renewRec.state.value as? RecordingState.Saved
        assertNotNull("Prior muxed bytes should be preserved as partial Saved, got ${renewRec.state.value}", renewState)
        assertTrue(renewState!!.isPartial)
        assertTrue(renewState.warning.orEmpty().contains("分离音轨"))
        assertEquals("MUXED_SEG1", renewFile!!.readText())
        assertEquals("Must NEVER download video-only segments after demuxed renewal", 0, renewSegRequests.get())
    }

    @Test
    fun round3_finding8_delayedSessionScopedStopAndResetForANeverStopsOrClobbersRecordingB() {
        // Exact Codex repro #8:
        // Start Recording A -> idA = prepareStop() -> A finishes -> Start Recording B ->
        // delayed async stopRecording(expectedSessionId = idA) and resetState(expectedSessionId = idA)
        // MUST return A's saved item and NEVER stop or reset active Recording B!
        val playlistA = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:1
            #EXTINF:1.0,
            segA.ts
        """.trimIndent()
        val playlistB = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:1
            #EXTINF:1.0,
            segB.ts
        """.trimIndent()

        val segAServed = CountDownLatch(1)
        val segBServed = CountDownLatch(1)
        val callFactory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/recA/index.m3u8" -> textResponse(req, playlistA)
                "/recA/segA.ts" -> {
                    segAServed.countDown()
                    binaryResponse(req, "BYTES_OF_RECORDING_A".toByteArray())
                }
                "/recB/index.m3u8" -> textResponse(req, playlistB)
                "/recB/segB.ts" -> {
                    segBServed.countDown()
                    binaryResponse(req, "BYTES_OF_RECORDING_B".toByteArray())
                }
                else -> errorResponse(req, 404)
            }
        }

        val createdFiles = Collections.synchronizedList(ArrayList<File>())
        val recorder = LiveStreamRecorder(callFactory, createTempSinkFactory { createdFiles.add(it) })

        // 1. Start Recording A and wait for A to write bytes
        val (baseRoomA, streamA) = sampleHlsRoomAndStream("https://cdn.example.com/recA/index.m3u8")
        val roomA = baseRoomA.copy(roomId = "roomA", streamerName = "StreamerA")
        recorder.startRecording(roomA, streamA)
        val activeIdA = recorder.activeSessionId
        assertNotNull(activeIdA)
        assertTrue(segAServed.await(3, TimeUnit.SECONDS))
        awaitCondition(timeoutMs = 2_000L) { recorder.activeBytesWritten >= "BYTES_OF_RECORDING_A".length.toLong() }

        // 2. prepareStop() returns A's sessionId, and A finishes before delayed coroutine calls stopRecording(idA)
        val stopHandleA = recorder.prepareStop()
        assertEquals(activeIdA, stopHandleA)
        awaitFinished(recorder)
        assertFalse(recorder.isRecording)

        // 3. User starts Recording B
        val (baseRoomB, streamB) = sampleHlsRoomAndStream("https://cdn.example.com/recB/index.m3u8")
        val roomB = baseRoomB.copy(roomId = "roomB", streamerName = "StreamerB")
        recorder.startRecording(roomB, streamB)
        val activeIdB = recorder.activeSessionId
        assertNotNull(activeIdB)
        assertTrue(activeIdA != activeIdB)
        assertTrue(segBServed.await(3, TimeUnit.SECONDS))
        awaitCondition(timeoutMs = 2_000L) { recorder.activeBytesWritten >= "BYTES_OF_RECORDING_B".length.toLong() }

        // 4. Delayed async coroutine for A runs stopRecording(stopHandleA) and resetState(stopHandleA)
        val delayedResultForA = recorder.stopRecording(expectedSessionId = stopHandleA)
        recorder.resetState(expectedSessionId = stopHandleA)

        // Assert A's item was returned AND Recording B is completely untouched and still actively Recording!
        assertNotNull("stopRecording(idA) must still return A's saved item", delayedResultForA)
        assertEquals(activeIdA, delayedResultForA!!.id)
        assertTrue("Recording B MUST still be actively recording", recorder.isRecording)
        assertEquals(activeIdB, recorder.activeSessionId)
        assertTrue(
            "Recording B's state MUST still be Recording, got ${recorder.state.value}",
            recorder.state.value is RecordingState.Recording
        )

        // Unknown sessionId must also return null without touching Recording B
        assertNull(recorder.stopRecording(expectedSessionId = "non-existent-session-id"))
        assertTrue(recorder.isRecording)
        assertEquals(activeIdB, recorder.activeSessionId)

        // 5. Properly stop Recording B and verify B saved intact; stale resetState(idA) must NOT clobber B's Saved!
        val stopHandleB = recorder.prepareStop()
        assertEquals(activeIdB, stopHandleB)
        val savedB = recorder.stopRecording(expectedSessionId = stopHandleB)
        assertNotNull(savedB)
        assertEquals(activeIdB, savedB!!.id)
        assertEquals("BYTES_OF_RECORDING_B", File(savedB.filePath).readText())
        assertEquals("BYTES_OF_RECORDING_A", File(delayedResultForA.filePath).readText())

        recorder.resetState(expectedSessionId = stopHandleA)
        assertTrue(
            "Stale resetState(idA) must NOT clobber B's terminal Saved state",
            recorder.state.value is RecordingState.Saved
        )
        recorder.resetState(expectedSessionId = stopHandleB)
        assertEquals(RecordingState.Idle, recorder.state.value)
    }

    // =========================================================================
    // Round 4 Audit Regression Tests (Codex Round 3 Findings #2, #5, #6, #7)
    // =========================================================================

    @Test
    fun round4_finding2A_sourceSwitchNeverSwallowsReusedSequenceNumber100() {
        // Exact Codex Repro A (P1):
        // Production HlsStreamTapHub + LiveStreamRecorder writes Source A's full seq100 (A100|),
        // switches to independent Source B (new generation + different playlist reusing seq100 & path)
        // delivering B's full seq100 (B100|) and seq101 (B101) -> MUST output A100|B100|B101 with isPartial == false!
        val hub = HlsStreamTapHub()
        val sourceABase = "https://cdn-a.example.com/live"
        val sourceBBase = "https://cdn-b.example.com/live"
        val playlistA = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:100
            #EXTINF:1.0,
            seg100.ts
        """.trimIndent()
        val playlistB = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:100
            #EXTINF:1.0,
            seg100.ts
            #EXTINF:1.0,
            seg101.ts
        """.trimIndent()
        val resources = mapOf(
            "$sourceABase/index.m3u8" to playlistA.toByteArray(),
            "$sourceABase/seg100.ts" to "A100|".toByteArray(),
            "$sourceBBase/index.m3u8" to playlistB.toByteArray(),
            "$sourceBBase/seg100.ts" to "B100|".toByteArray(),
            "$sourceBBase/seg101.ts" to "B101".toByteArray()
        )
        val teeGen1 = TeeingHlsDataSource.Factory(
            delegateFactory = InMemoryHlsDataSourceFactory(resources),
            hub = hub,
            sourceGeneration = 1L
        )
        simulatePlayerReadToEof(teeGen1.createDataSource(), "$sourceABase/index.m3u8")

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
        val (room, stream) = sampleHlsRoomAndStream("$sourceABase/index.m3u8")
        recorder.startRecording(room, stream)

        // Write Source A's full seq100
        simulatePlayerReadToEof(teeGen1.createDataSource(), "$sourceABase/seg100.ts")
        awaitCondition(timeoutMs = 2_000L) { recorder.activeBytesWritten >= "A100|".length.toLong() }

        // Switch to independent Source B (gen 2) delivering B's full seq100 and seq101
        hub.advanceSourceGeneration(2L)
        val teeGen2 = TeeingHlsDataSource.Factory(
            delegateFactory = InMemoryHlsDataSourceFactory(resources),
            hub = hub,
            sourceGeneration = 2L
        )
        simulatePlayerReadToEof(teeGen2.createDataSource(), "$sourceBBase/index.m3u8")
        simulatePlayerReadToEof(teeGen2.createDataSource(), "$sourceBBase/seg100.ts")
        simulatePlayerReadToEof(teeGen2.createDataSource(), "$sourceBBase/seg101.ts")

        val expected = "A100|B100|B101"
        awaitCondition(timeoutMs = 2_500L) { recorder.activeBytesWritten >= expected.length.toLong() }
        val stopId = recorder.prepareStop()
        val saved = recorder.stopRecording(stopId)

        assertNotNull(saved)
        val state = recorder.state.value as RecordingState.Saved
        assertEquals("Source B's seq100 MUST NOT be swallowed by Source A's seq100", expected, writtenFile!!.readText())
        assertFalse("Clean full-segment source switch must have isPartial == false", state.isPartial)
        assertFalse(saved!!.isPartial)
        assertNull(state.warning)

        // Subcase B: Same-generation ABR playlist switch (1080p.m3u8 -> 720p.m3u8) with fMP4 init map
        // reusing seq100 -> MUST write new init map and 720p seq100 + seq101 cleanly!
        val hubAbr = HlsStreamTapHub()
        val abrBase = "https://cdn-abr-full.example.com/live"
        val abr1080 = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init_1080.mp4"
            #EXTINF:1.0,
            1080_100.m4s
        """.trimIndent()
        val abr720 = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init_720.mp4"
            #EXTINF:1.0,
            720_100.m4s
            #EXTINF:1.0,
            720_101.m4s
        """.trimIndent()
        val abrResources = mapOf(
            "$abrBase/1080p.m3u8" to abr1080.toByteArray(),
            "$abrBase/init_1080.mp4" to "INIT_A|".toByteArray(),
            "$abrBase/1080_100.m4s" to "A100|".toByteArray(),
            "$abrBase/720p.m3u8" to abr720.toByteArray(),
            "$abrBase/init_720.mp4" to "INIT_B|".toByteArray(),
            "$abrBase/720_100.m4s" to "B100|".toByteArray(),
            "$abrBase/720_101.m4s" to "B101".toByteArray()
        )
        val abrTee = TeeingHlsDataSource.Factory(
            delegateFactory = InMemoryHlsDataSourceFactory(abrResources),
            hub = hubAbr,
            sourceGeneration = 1L
        )
        simulatePlayerReadToEof(abrTee.createDataSource(), "$abrBase/1080p.m3u8")
        simulatePlayerReadToEof(abrTee.createDataSource(), "$abrBase/init_1080.mp4")

        val abrProvider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hubAbr.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hubAbr.detachListener(listener) }, boot)
            }
        }

        var writtenAbr: File? = null
        val recorderAbr = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { writtenAbr = it },
            tapProvider = abrProvider
        )
        val (abrRoom, abrStream) = sampleHlsRoomAndStream("$abrBase/1080p.m3u8")
        recorderAbr.startRecording(abrRoom, abrStream)

        simulatePlayerReadToEof(abrTee.createDataSource(), "$abrBase/1080_100.m4s")
        awaitCondition(timeoutMs = 2_000L) { recorderAbr.activeBytesWritten >= "INIT_A|A100|".length.toLong() }

        simulatePlayerReadToEof(abrTee.createDataSource(), "$abrBase/720p.m3u8")
        simulatePlayerReadToEof(abrTee.createDataSource(), "$abrBase/init_720.mp4")
        simulatePlayerReadToEof(abrTee.createDataSource(), "$abrBase/720_100.m4s")
        simulatePlayerReadToEof(abrTee.createDataSource(), "$abrBase/720_101.m4s")

        val expectedAbr = "INIT_A|A100|INIT_B|B100|B101"
        awaitCondition(timeoutMs = 2_500L) { recorderAbr.activeBytesWritten >= expectedAbr.length.toLong() }
        val stopAbr = recorderAbr.prepareStop()
        val savedAbr = recorderAbr.stopRecording(stopAbr)

        assertNotNull(savedAbr)
        assertEquals(expectedAbr, writtenAbr!!.readText())
        assertFalse(savedAbr!!.isPartial)
    }

    @Test
    fun round4_finding2B_samePlaylistTapToStandaloneFallbackPreservesStagedPartAndSupersedesWithFullSegment() {
        // Exact Codex Repro B (P2):
        // Tap stages seq 100 part 0 (PART) from /live/media.m3u8 (with init.mp4 INIT|).
        // Then player pauses / detaches tap, and standalone polling fetches the SAME /live/media.m3u8
        // which now publishes full #EXTINF seq 100 (PART|TAIL|) + seq 101 (NEXT) + #EXT-X-ENDLIST.
        // Standalone MUST adopt the same sourceScopeKey, keep part 0 staged (NOT commit it early!),
        // download full seq 100 (requestCount >= 1), supersede staged part 0, and save INIT|PART|TAIL|NEXT
        // with Saved(isPartial = false)!
        val hub = HlsStreamTapHub()
        val baseUrl = "https://cdn-fallback.example.com/live"
        val playlistUrl = "$baseUrl/media.m3u8"

        val tapPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init.mp4"
            #EXT-X-PART:DURATION=1.0,URI="seg100.p0.m4s",INDEPENDENT=YES
        """.trimIndent()

        val standalonePlaylist = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init.mp4"
            #EXT-X-PART:DURATION=1.0,URI="seg100.p0.m4s",INDEPENDENT=YES
            #EXTINF:2.0,
            seg100.m4s
            #EXTINF:2.0,
            seg101.m4s
            #EXT-X-ENDLIST
        """.trimIndent()

        val tapResources = mapOf(
            playlistUrl to tapPlaylist.toByteArray(),
            "$baseUrl/init.mp4" to "INIT|".toByteArray(),
            "$baseUrl/seg100.p0.m4s" to "PART|".toByteArray()
        )
        val teeFactory = TeeingHlsDataSource.Factory(
            delegateFactory = InMemoryHlsDataSourceFactory(tapResources),
            hub = hub,
            sourceGeneration = 1L
        )
        simulatePlayerReadToEof(teeFactory.createDataSource(), playlistUrl)
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/init.mp4")

        val fullSeg100Requests = AtomicInteger(0)
        val standaloneCallFactory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/live/media.m3u8" -> textResponse(req, standalonePlaylist)
                "/live/init.mp4" -> binaryResponse(req, "INIT|".toByteArray())
                "/live/seg100.m4s" -> {
                    fullSeg100Requests.incrementAndGet()
                    binaryResponse(req, "PART|TAIL|".toByteArray())
                }
                "/live/seg101.m4s" -> binaryResponse(req, "NEXT".toByteArray())
                else -> errorResponse(req, 404)
            }
        }

        val activelyStreaming = AtomicBoolean(true)
        val listenerRef = AtomicReference<HlsStreamTapListener?>(null)
        val tapProvider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean =
                activelyStreaming.get()

            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                listenerRef.set(listener)
                val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
            }
        }

        var writtenFile: File? = null
        val recorder = LiveStreamRecorder(
            callFactory = standaloneCallFactory,
            sinkFactory = createTempSinkFactory { writtenFile = it },
            tapProvider = tapProvider
        )
        val (room, stream) = sampleHlsRoomAndStream(playlistUrl)
        recorder.startRecording(room, stream)

        // 1. Tap stages seq 100 part 0 (PART|) without committing it to disk
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg100.p0.m4s")
        Thread.sleep(100L)
        assertEquals("Staged part 0 should not be prematurely flushed to disk yet", 0L, recorder.activeBytesWritten)

        // 2. Player pauses / detaches tap -> standalone polls the SAME /live/media.m3u8
        activelyStreaming.set(false)
        hub.detachListener(listenerRef.get())
        listenerRef.get()!!.onTapDetached("player_paused")

        awaitFinished(recorder, timeoutMs = 5_000L)

        val state = recorder.state.value as? RecordingState.Saved
        assertNotNull("Expected RecordingState.Saved, got ${recorder.state.value}", state)
        assertTrue(
            "Standalone fallback on the SAME media playlist MUST download full seq 100 (count=${fullSeg100Requests.get()})",
            fullSeg100Requests.get() >= 1
        )
        assertEquals(
            "Full seq 100 must supersede staged part 0 to produce INIT|PART|TAIL|NEXT",
            "INIT|PART|TAIL|NEXT",
            writtenFile!!.readText()
        )
        assertFalse("Same-playlist fallback superseding staged part MUST save with isPartial == false", state!!.isPartial)
        assertFalse(state.item.isPartial)
        assertNull(state.warning)
    }

    @Test
    fun round4_finding5_malformedExtXByteRangeNeverDegradesToRangelessDownload() {
        // Exact Codex Repro #5:
        // 1. Parser marks malformed #EXT-X-BYTERANGE, #EXT-X-MAP:BYTERANGE, #EXT-X-PART:BYTERANGE,
        //    overflow, negative, and unseeded implicit sub-ranges with hasInvalidByteRange = true.
        val malformedPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:1
            #EXT-X-MAP:URI="init.mp4",BYTERANGE="+4@0"
            #EXT-X-PART:DURATION=1.0,URI="p0.m4s",BYTERANGE="+3@3"
            #EXT-X-PART:DURATION=1.0,URI="p1.m4s",BYTERANGE="3"
            #EXTINF:1.0,
            #EXT-X-BYTERANGE:+3@3
            blob_plus.ts
            #EXTINF:1.0,
            #EXT-X-BYTERANGE:3
            blob_unseeded_after_invalid.ts
            #EXTINF:1.0,
            #EXT-X-BYTERANGE:bad@0
            blob_bad.ts
            #EXTINF:1.0,
            #EXT-X-BYTERANGE:-3@0
            blob_neg.ts
            #EXTINF:1.0,
            #EXT-X-BYTERANGE:10@9223372036854775800
            blob_overflow.ts
        """.trimIndent()
        val parsed = HlsPlaylistParser.parse(
            playlistText = malformedPlaylist,
            baseUrl = "https://cdn.example.com/badbr/index.m3u8"
        ) as HlsPlaylistParser.HlsParsedPlaylist.Media

        val initMap = parsed.latestInitMap
        assertNotNull(initMap)
        assertTrue("Malformed #EXT-X-MAP BYTERANGE must set hasInvalidByteRange = true", initMap!!.hasInvalidByteRange)
        assertNull(initMap.byteRange)

        assertEquals(2, parsed.partSegments.size)
        assertTrue("Malformed #EXT-X-PART BYTERANGE=+3@3 must set hasInvalidByteRange = true", parsed.partSegments[0].hasInvalidByteRange)
        assertNull(parsed.partSegments[0].byteRange)
        assertTrue("Implicit #EXT-X-PART BYTERANGE after invalid range must set hasInvalidByteRange = true", parsed.partSegments[1].hasInvalidByteRange)
        assertNull(parsed.partSegments[1].byteRange)

        assertEquals(5, parsed.segments.size)
        for ((idx, seg) in parsed.segments.withIndex()) {
            assertTrue("Segment #$idx (${seg.url}) must set hasInvalidByteRange = true", seg.hasInvalidByteRange)
            assertNull("Segment #$idx (${seg.url}) must NOT have a byteRange", seg.byteRange)
        }

        // First segment with implicit #EXT-X-BYTERANGE (no prior ranged segment) -> hasInvalidByteRange = true
        val unseededFirst = HlsPlaylistParser.parse(
            playlistText = """
                #EXTM3U
                #EXT-X-TARGETDURATION:1
                #EXT-X-MEDIA-SEQUENCE:1
                #EXTINF:1.0,
                #EXT-X-BYTERANGE:100
                first.ts
            """.trimIndent(),
            baseUrl = "https://cdn.example.com/unseeded/index.m3u8"
        ) as HlsPlaylistParser.HlsParsedPlaylist.Media
        assertTrue(unseededFirst.segments.single().hasInvalidByteRange)
        assertNull(unseededFirst.segments.single().byteRange)

        // 2. Standalone LiveStreamRecorder against #EXT-X-BYTERANGE:+3@3 (no prior valid media):
        //    MUST NEVER send a range-less GET for blob.ts and MUST emit RecordingState.Failed!
        val badSegPlaylist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:1
            #EXTINF:1.0,
            #EXT-X-BYTERANGE:+3@3
            blob.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        val blobRequests = AtomicInteger(0)
        val badFactory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/badbr1/index.m3u8" -> textResponse(req, badSegPlaylist)
                "/badbr1/blob.ts" -> {
                    blobRequests.incrementAndGet()
                    binaryResponse(req, "FULL_BODY_MUST_NEVER_BE_FETCHED".toByteArray())
                }
                else -> errorResponse(req, 404)
            }
        }
        val rec1 = LiveStreamRecorder(badFactory, createTempSinkFactory {})
        val (room1, stream1) = sampleHlsRoomAndStream("https://cdn.example.com/badbr1/index.m3u8")
        rec1.startRecording(room1, stream1)
        awaitFinished(rec1)
        assertEquals("Recorder must NEVER issue a range-less GET for malformed #EXT-X-BYTERANGE", 0, blobRequests.get())
        assertTrue("Expected RecordingState.Failed, got ${rec1.state.value}", rec1.state.value is RecordingState.Failed)

        // 3. Standalone LiveStreamRecorder with prior valid segment followed by #EXT-X-BYTERANGE:+3@3:
        //    MUST preserve prior valid segment, NEVER fetch blob.ts, and mark Saved(isPartial = true)!
        val partialBadPlaylist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:1
            #EXTINF:1.0,
            valid.ts
            #EXTINF:1.0,
            #EXT-X-BYTERANGE:+3@3
            blob.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        val blobRequests2 = AtomicInteger(0)
        val partialFactory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/badbr2/index.m3u8" -> textResponse(req, partialBadPlaylist)
                "/badbr2/valid.ts" -> binaryResponse(req, "VALID_SEG1|".toByteArray())
                "/badbr2/blob.ts" -> {
                    blobRequests2.incrementAndGet()
                    binaryResponse(req, "FULL_BODY_BAD".toByteArray())
                }
                else -> errorResponse(req, 404)
            }
        }
        var writtenPartial: File? = null
        val rec2 = LiveStreamRecorder(partialFactory, createTempSinkFactory { writtenPartial = it })
        val (room2, stream2) = sampleHlsRoomAndStream("https://cdn.example.com/badbr2/index.m3u8")
        rec2.startRecording(room2, stream2)
        awaitFinished(rec2)
        assertEquals("Recorder must NEVER issue a range-less GET for malformed segment", 0, blobRequests2.get())
        val saved2 = rec2.state.value as? RecordingState.Saved
        assertNotNull("Prior valid segment must be preserved as partial Saved, got ${rec2.state.value}", saved2)
        assertTrue(saved2!!.isPartial)
        assertEquals("VALID_SEG1|", writtenPartial!!.readText())

        // 4. Standalone LiveStreamRecorder with malformed #EXT-X-MAP:BYTERANGE="+4@0":
        //    MUST NEVER fetch init.mp4 or seg1.m4s and MUST emit Failed!
        val badMapPlaylist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:1
            #EXT-X-MAP:URI="init.mp4",BYTERANGE="+4@0"
            #EXTINF:1.0,
            seg1.m4s
            #EXT-X-ENDLIST
        """.trimIndent()
        val mapOrSegRequests = AtomicInteger(0)
        val badMapFactory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/badmap/index.m3u8" -> textResponse(req, badMapPlaylist)
                "/badmap/init.mp4", "/badmap/seg1.m4s" -> {
                    mapOrSegRequests.incrementAndGet()
                    binaryResponse(req, "BAD_MAP_OR_SEG".toByteArray())
                }
                else -> errorResponse(req, 404)
            }
        }
        val rec3 = LiveStreamRecorder(badMapFactory, createTempSinkFactory {})
        val (room3, stream3) = sampleHlsRoomAndStream("https://cdn.example.com/badmap/index.m3u8")
        rec3.startRecording(room3, stream3)
        awaitFinished(rec3)
        assertEquals("Recorder must NEVER fetch malformed #EXT-X-MAP or its segments", 0, mapOrSegRequests.get())
        assertTrue(rec3.state.value is RecordingState.Failed)

        // 5. Shared tap (HlsStreamTapHub + TeeingHlsDataSource) also rejects range-less read of
        //    malformed #EXT-X-BYTERANGE:+3@3 and marks Saved(isPartial = true)!
        val tapHub = HlsStreamTapHub()
        val tapBase = "https://cdn-tap-badbr.example.com/live"
        val tapResources = mapOf(
            "$tapBase/index.m3u8" to partialBadPlaylist.toByteArray(),
            "$tapBase/valid.ts" to "VALID_TAP|".toByteArray(),
            "$tapBase/blob.ts" to "FULL_BODY_MUST_NOT_WRITE".toByteArray()
        )
        val tapTee = TeeingHlsDataSource.Factory(InMemoryHlsDataSourceFactory(tapResources), tapHub, sourceGeneration = 1L)
        simulatePlayerReadToEof(tapTee.createDataSource(), "$tapBase/index.m3u8")

        val tapProvider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = tapHub.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { tapHub.detachListener(listener) }, boot)
            }
        }
        var tapFile: File? = null
        val tapRec = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { tapFile = it },
            tapProvider = tapProvider
        )
        val (tRoom, tStream) = sampleHlsRoomAndStream("$tapBase/index.m3u8")
        tapRec.startRecording(tRoom, tStream)

        simulatePlayerReadToEof(tapTee.createDataSource(), "$tapBase/valid.ts")
        awaitCondition(timeoutMs = 2_000L) { tapRec.activeBytesWritten >= "VALID_TAP|".length.toLong() }
        simulatePlayerReadToEof(tapTee.createDataSource(), "$tapBase/blob.ts")
        Thread.sleep(100L)

        val stopTap = tapRec.prepareStop()
        val savedTap = tapRec.stopRecording(stopTap)
        assertNotNull(savedTap)
        assertEquals("Malformed #EXT-X-BYTERANGE full body must NEVER be committed in tap mode", "VALID_TAP|", tapFile!!.readText())
        assertTrue("Dropped malformed byte-range segment must mark Saved(isPartial = true)", savedTap!!.isPartial)
    }

    @Test
    fun round4_finding6_concurrentSubscriptionCloseSharesCompletionBarrierAndPreservesSegmentB() {
        // Exact Codex Repro #6:
        // Pause callback B inside production HlsStreamTapHub;
        // Closer 1 (player detach) calls subscription.close() first -> marks detached = true and blocks on barrier;
        // Closer 2 (recorder closing the SAME subscription) concurrently calls subscription.close() ->
        // MUST ALSO block on the exact same completion barrier (NEVER return early!), so callback B
        // finishes enqueuing into oldQueue and final recording saves A|B intact (NEVER A| with isPartial == false)!
        val hub = HlsStreamTapHub()
        val baseUrl = "https://cdn-concurrent-close.example.com/live"
        val playlist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:100
            #EXTINF:1.0,
            seg100.ts
            #EXTINF:1.0,
            seg101.ts
        """.trimIndent()
        val resources = mapOf(
            "$baseUrl/index.m3u8" to playlist.toByteArray(),
            "$baseUrl/seg100.ts" to "A|".toByteArray(),
            "$baseUrl/seg101.ts" to "B".toByteArray()
        )
        val teeFactory = TeeingHlsDataSource.Factory(InMemoryHlsDataSourceFactory(resources), hub, sourceGeneration = 1L)
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/index.m3u8")

        val enteredSegmentB = CountDownLatch(1)
        val releaseSegmentB = CountDownLatch(1)
        val closer1EnteredBarrier = CountDownLatch(1)
        val closer2ReturnedEarly = AtomicBoolean(false)
        val subscriptionRef = AtomicReference<LiveStreamTapSubscription?>(null)
        val activelyStreaming = AtomicBoolean(true)

        val provider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean =
                activelyStreaming.get()

            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val wrappedListener = object : HlsStreamTapListener by listener {
                    override fun onMediaSegment(segment: HlsTappedSegment) {
                        if (segment.sequenceNumber == 101L) {
                            enteredSegmentB.countDown()
                            releaseSegmentB.await(3, TimeUnit.SECONDS)
                        }
                        listener.onMediaSegment(segment)
                    }
                }
                val attachResult = hub.attachListenerNoWait(wrappedListener, fallbackSourceGeneration = 1L)
                val registration = attachResult.registration
                // Production-equivalent shared-barrier subscription (no early return on attached == false!)
                val sub = object : LiveStreamTapSubscription {
                    private val attached = AtomicBoolean(true)
                    override val isAttached: Boolean
                        get() = attached.get()

                    override fun close() {
                        attached.set(false)
                        hub.beginDetachRegistration(registration)
                        closer1EnteredBarrier.countDown()
                        registration.awaitInFlightCallbacks()
                        if (releaseSegmentB.count > 0L) {
                            closer2ReturnedEarly.set(true)
                        }
                    }
                }
                subscriptionRef.set(sub)
                return HlsTapAttachment(sub, attachResult.bootstrap)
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

        // 1. Deliver A| and wait for commit
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg100.ts")
        awaitCondition(timeoutMs = 2_000L) { recorder.activeBytesWritten >= 2L }

        // 2. Start producer thread delivering B; pause right at callback entry BEFORE oldQueue.onMediaSegment
        val producerB = Thread {
            simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg101.ts")
        }
        producerB.start()
        assertTrue("Expected producerB to enter callback", enteredSegmentB.await(2, TimeUnit.SECONDS))

        // 3. Thread 1 (player closer) calls subscription.close() FIRST -> marks isAttached == false and blocks on barrier
        val sub = subscriptionRef.get()!!
        val closer1Done = CountDownLatch(1)
        val closer1 = Thread {
            sub.close()
            closer1Done.countDown()
        }
        closer1.start()
        assertTrue("Expected closer1 to mark detached and enter barrier", closer1EnteredBarrier.await(2, TimeUnit.SECONDS))
        assertFalse("subscription.isAttached must already be false after closer1 entered", sub.isAttached)
        assertFalse("closer1 must stay blocked while callback B is paused", closer1Done.await(80, TimeUnit.MILLISECONDS))

        // 4. Thread 2 (recorder stopping concurrently) calls prepareStop() + stopRecording() ->
        //    MUST also block on the exact same completion barrier until callback B finishes!
        val recorderStopDone = CountDownLatch(1)
        val savedRef = AtomicReference<io.github.kasuganobot.stream.core.model.RecordedVideoItem?>(null)
        val closer2 = Thread {
            activelyStreaming.set(false)
            val stopId = recorder.prepareStop()
            savedRef.set(recorder.stopRecording(stopId))
            recorderStopDone.countDown()
        }
        closer2.start()

        assertFalse(
            "Concurrent recorder close/stop MUST remain blocked while callback B is in flight",
            recorderStopDone.await(150, TimeUnit.MILLISECONDS)
        )

        // 5. Release callback B -> delivers B into oldQueue -> wakes BOTH closer1 and recorder!
        releaseSegmentB.countDown()
        producerB.join(3_000L)
        assertTrue("closer1 must finish promptly once callback B completes", closer1Done.await(3, TimeUnit.SECONDS))
        assertTrue("recorder stop must finish promptly once callback B completes", recorderStopDone.await(3, TimeUnit.SECONDS))
        closer1.join(3_000L)
        closer2.join(3_000L)

        assertFalse("No concurrent closer may ever return before callback B completes", closer2ReturnedEarly.get())
        val saved = savedRef.get()
        assertNotNull(saved)
        assertEquals("Final recording MUST preserve A|B intact (never truncated A|)", "A|B", writtenFile!!.readText())
        assertFalse("Intact barrier-synchronized A|B should save cleanly", saved!!.isPartial)
    }

    @Test
    fun round4_finding7_hlsGroupIdAndAudioAttributeValuesAreCaseSensitive() {
        // Exact Codex Repro #7 (Parser Side):
        // RFC 8216 §4.2 specifies GROUP-ID and AUDIO quoted-string values are case-sensitive!
        // GROUP-ID="Aud" (muxed, no URI) MUST NOT mask GROUP-ID="aud" (external URI="ext.m3u8")!
        val mixedCaseMaster = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="Aud",NAME="Main",DEFAULT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Ext",DEFAULT=YES,URI="ext.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="aud"
            video_ext.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.64001f,mp4a.40.2",AUDIO="Aud"
            video_muxed.m3u8
        """.trimIndent()

        val parsed = HlsPlaylistParser.parse(
            playlistText = mixedCaseMaster,
            baseUrl = "https://cdn.example.com/case/master.m3u8"
        ) as HlsPlaylistParser.HlsParsedPlaylist.Master

        val extVariant = parsed.variants.first { it.audioGroupId == "aud" }
        val muxedVariant = parsed.variants.first { it.audioGroupId == "Aud" }

        assertFalse(
            "Variant with AUDIO=\"Aud\" (muxed group, no URI) must have hasExternalDemuxedAudioFor == false",
            parsed.hasExternalDemuxedAudioFor(muxedVariant)
        )
        assertTrue(parsed.externalAudioUrlsFor(muxedVariant).isEmpty())

        assertTrue(
            "Variant with AUDIO=\"aud\" (external URI=\"ext.m3u8\") must have hasExternalDemuxedAudioFor == true despite muxed GROUP-ID=\"Aud\"",
            parsed.hasExternalDemuxedAudioFor(extVariant)
        )
        assertEquals(
            setOf("https://cdn.example.com/case/ext.m3u8"),
            parsed.externalAudioUrlsFor(extVariant)
        )
        assertEquals(
            "bestMuxedVariant() must skip AUDIO=\"aud\" and select AUDIO=\"Aud\"",
            "https://cdn.example.com/case/video_muxed.m3u8",
            parsed.bestMuxedVariant()?.url
        )

        // When ONLY AUDIO="aud" (external) variant exists alongside unrelated muxed GROUP-ID="Aud":
        // bestMuxedVariant() MUST be null and LiveStreamRecorder MUST refuse silent recording!
        val externalOnlyMaster = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="Aud",NAME="UnusedMuxed"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Ext",DEFAULT=YES,URI="ext.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="aud"
            video_ext_only.m3u8
        """.trimIndent()
        val parsedExtOnly = HlsPlaylistParser.parse(
            playlistText = externalOnlyMaster,
            baseUrl = "https://cdn.example.com/case2/master.m3u8"
        ) as HlsPlaylistParser.HlsParsedPlaylist.Master
        assertTrue(parsedExtOnly.hasExternalDemuxedAudio)
        assertNull(parsedExtOnly.bestMuxedVariant())

        val silentRequests = AtomicInteger(0)
        val extOnlyFactory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/case2/master.m3u8" -> textResponse(req, externalOnlyMaster)
                "/case2/video_ext_only.m3u8" -> {
                    silentRequests.incrementAndGet()
                    textResponse(req, "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1.0,\nseg0.ts\n#EXT-X-ENDLIST")
                }
                else -> errorResponse(req, 404)
            }
        }
        val rec = LiveStreamRecorder(extOnlyFactory, createTempSinkFactory {})
        val (room, stream) = sampleHlsRoomAndStream("https://cdn.example.com/case2/master.m3u8")
        rec.startRecording(room, stream)
        awaitFinished(rec)
        assertTrue("External-only AUDIO=\"aud\" must emit Failed, got ${rec.state.value}", rec.state.value is RecordingState.Failed)
        assertEquals("Must NEVER fetch silent video-only variant playlist", 0, silentRequests.get())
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
