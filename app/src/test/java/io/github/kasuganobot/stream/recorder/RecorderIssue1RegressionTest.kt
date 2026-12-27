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
import io.github.kasuganobot.stream.core.model.RecordedVideoItem
import io.github.kasuganobot.stream.core.model.RecordingState
import io.github.kasuganobot.stream.core.model.StreamCandidateUrl
import io.github.kasuganobot.stream.core.model.StreamFormat
import io.github.kasuganobot.stream.core.model.StreamLine
import io.github.kasuganobot.stream.core.model.StreamQuality
import io.github.kasuganobot.stream.core.platform.FlvStreamTapListener
import io.github.kasuganobot.stream.core.platform.FlvTapAttachment
import io.github.kasuganobot.stream.core.platform.FlvTapBootstrap
import io.github.kasuganobot.stream.core.platform.HlsPublishedSegmentPartSpec
import io.github.kasuganobot.stream.core.platform.HlsStreamTapListener
import io.github.kasuganobot.stream.core.platform.HlsTapAttachment
import io.github.kasuganobot.stream.core.platform.HlsTapBootstrap
import io.github.kasuganobot.stream.core.platform.HlsTapByteRange
import io.github.kasuganobot.stream.core.platform.HlsTappedSegment
import io.github.kasuganobot.stream.core.platform.LiveStreamTapProvider
import io.github.kasuganobot.stream.core.platform.LiveStreamTapSubscription
import io.github.kasuganobot.stream.player.FlvConstants
import io.github.kasuganobot.stream.player.HlsStreamTapHub
import io.github.kasuganobot.stream.player.ResolvedUrlProvider
import io.github.kasuganobot.stream.player.TeeingHlsDataSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.buffer
import okio.source
import java.io.InputStream
import java.nio.ByteBuffer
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

    @Test
    fun simultaneousFallbackRecordingsKeepBothFilesAndExtensions() {
        val dir = tempFolder.newFolder("movies")
        val name = "PureStream_same_second.flv"
        val first = LiveStreamRecorder.reserveRecordingFile(dir, name)
        first.writeText("first")
        val next = LiveStreamRecorder.reserveRecordingFile(dir, name)
        next.writeText("next")
        assertEquals(name, first.name)
        assertEquals("first", first.readText())
        assertEquals("flv", next.extension)
        assertEquals(dir, next.parentFile)
        assertEquals("next", next.readText())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun stopBeforeStandaloneWorkerDispatchReleasesSessionWithoutOpeningOutput() = runTest {
        var opened = false
        val recorder = LiveStreamRecorder(
            callFactory = fakeCallFactory { opened = true; error("Unexpected connection") },
            sinkFactory = RecordingOutputSinkFactory { _, _ -> opened = true; error("Unexpected output") },
            recorderDispatcher = StandardTestDispatcher(testScheduler)
        )
        val (room, stream) = sampleHlsRoomAndStream("https://cdn.example.com/live/index.m3u8")
        try {
            repeat(2) {
                recorder.startRecording(room, stream)
                assertTrue(recorder.isRecording)
                val id = checkNotNull(recorder.prepareStop())
                runCurrent()
                assertFalse(opened)
                assertFalse(recorder.isRecording)
                assertEquals(RecordingState.Idle, recorder.state.value)
                assertNull(recorder.stopRecording(id))
            }
        } finally {
            recorder.release()
        }
    }

    // =========================================================================
    // P1-1: Write / publish failures & init-only recordings must NEVER report Saved
    // =========================================================================

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun savedObserverCanRestartImmediatelyAndHistoryRetainsOnlyLastEightResults() = runTest {
        val (room, stream) = sampleHlsRoomAndStream("https://cdn.example.com/index.m3u8")
        val playlist = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXTINF:2,\na.ts\n#EXT-X-ENDLIST"
        val recorder = LiveStreamRecorder(
            callFactory = fakeCallFactory { req ->
                if (req.url.encodedPath == "/index.m3u8") textResponse(req, playlist)
                else binaryResponse(req, "A".toByteArray())
            },
            sinkFactory = createTempSinkFactory {}
        )
        val items = Collections.synchronizedList(mutableListOf<RecordedVideoItem>())
        val finished = CountDownLatch(1)
        val observer = backgroundScope.launch(Dispatchers.Unconfined) {
            recorder.state.filterIsInstance<RecordingState.Saved>().take(9).collect { saved ->
                items += saved.item
                if (items.size < 9) recorder.startRecording(room, stream) else finished.countDown()
            }
        }
        try {
            recorder.startRecording(room, stream)
            assertTrue("Each Saved callback must be able to start a new session", finished.await(8, TimeUnit.SECONDS))
            observer.join()
            assertFalse(recorder.isRecording)
            assertEquals(9, items.map { it.id }.distinct().size)
            recorder.resetState()
            assertNull(recorder.stopRecording(items.first().id))
            items.drop(1).forEach { assertEquals(it, recorder.stopRecording(it.id)) }
        } finally {
            observer.cancel()
            recorder.release()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun savedEventSurvivesImmediateResetAndNextSessionWithoutAStateCollector() = runTest {
        val (room, stream) = sampleHlsRoomAndStream("https://cdn.example.com/index.m3u8")
        val playlist = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXTINF:2,\na.ts\n#EXT-X-ENDLIST"
        val received = Collections.synchronizedList(mutableListOf<RecordedVideoItem>())
        val indexed = mutableListOf<String>()
        val writer = io.github.kasuganobot.stream.di.RecordingIndexWriter(
            persist = { indexed += it.id }, onError = { throw it }
        )
        val recorder = LiveStreamRecorder(
            callFactory = fakeCallFactory { req ->
                if (req.url.encodedPath == "/index.m3u8") textResponse(req, playlist)
                else binaryResponse(req, "A".toByteArray())
            },
            sinkFactory = createTempSinkFactory {},
            onSaved = { item ->
                received += item
                launch { writer.save(item) }
            }
        )
        try {
            // Leave the test dispatcher parked while the IO worker finishes twice.
            repeat(2) {
                recorder.startRecording(room, stream)
                awaitFinished(recorder)
                recorder.resetState()
                assertEquals(RecordingState.Idle, recorder.state.value)
            }
            assertTrue(indexed.isEmpty())
            assertEquals(2, received.map { it.id }.distinct().size)
            runCurrent()
            received.forEach { item -> writer.save(checkNotNull(recorder.stopRecording(item.id))) }
            assertEquals(received.map { it.id }, indexed)
        } finally {
            recorder.release()
        }
    }

    @Test
    fun hlsReusedUrlsAreDistinctBySequenceWhileResignedDuplicatesAreSkipped() {
        val (room, stream) = sampleHlsRoomAndStream("https://cdn.example.com/index.m3u8")
        val manifest = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXTINF:2,
            slot0.ts
            #EXTINF:2,
            slot1.ts
            #EXTINF:2,
            slot0.ts
        """.trimIndent()
        var polls = 0
        var zeroes = 0
        var file: File? = null
        val recorder = LiveStreamRecorder(fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/index.m3u8" -> textResponse(req, if (++polls == 1) manifest else {
                    manifest.replace(".ts", ".ts?sig=new") + "\n#EXT-X-ENDLIST"
                })
                "/slot0.ts" -> binaryResponse(req, (if (++zeroes == 1) "A" else "C").toByteArray())
                "/slot1.ts" -> binaryResponse(req, "B".toByteArray())
                else -> errorResponse(req, 404)
            }
        }, createTempSinkFactory { file = it })
        try {
            recorder.startRecording(room, stream)
            awaitFinished(recorder)
            val saved = recorder.state.value as RecordingState.Saved
            assertFalse(saved.isPartial)
            assertEquals("ABC", file!!.readText())
            assertEquals(2, zeroes)
            assertEquals(6L, saved.item.durationSec)
        } finally {
            recorder.release()
        }
    }

    @Test
    fun hlsPartUrlReuseKeepsSeparateParentsAndPartNumbersAcrossStaging() {
        val tracker = HlsSegmentTracker()
        val key = "https://cdn.example.com/slot.ts"
        fun part(seq: Long, index: Int) = StagedHlsPart(
            seq, index, key, "", 1.0, 2.0, null, null, null,
            listOf(byteArrayOf(1)), intArrayOf(1), 1
        )
        assertTrue(tracker.stagePartSegment(part(100, 0)))
        assertFalse(tracker.stagePartSegment(part(100, 0)))
        assertTrue(tracker.stagePartSegment(part(100, 1)))
        assertTrue(tracker.stagePartSegment(part(101, 0)))
        assertFalse(tracker.shouldWritePartSegment(null, 0, key))
        assertFalse(tracker.shouldWriteFullSegment(null, key))
        assertTrue(tracker.isFullSegmentAlreadyCovered(null, key))
        assertFalse(tracker.isFullSegmentAlreadyCovered(null, key, "different"))
        assertEquals(2, tracker.takeStagedSequenceForCommit(100)!!.partsToCommit.size)
        tracker.markPartSegmentWritten(100, 0, key)
        assertFalse(tracker.shouldWriteFullSegment(100, "other"))
        assertTrue(tracker.shouldWritePartSegment(101, 1, key))
        assertFalse(tracker.isPartSegmentAlreadyCovered(102, 0, key))
        assertFalse(tracker.isFullSegmentAlreadyCovered(102, key))
        assertTrue(tracker.shouldWriteFullSegment(102, key))
        assertEquals(100L, tracker.lastFullSequence)
        tracker.markFullSegmentWritten(102, key)
        assertFalse(tracker.shouldWriteFullSegment(null, key))
        tracker.handleMediaSequenceResetIfNeeded(1)
        assertFalse(tracker.shouldWriteFullSegment(1, key))
        assertTrue(tracker.shouldWriteFullSegment(3, key))
    }

    @Test
    fun expiredLiveSegmentReloadsOnceAndDistinguishesReplacementFromARealGap() {
        val (room, stream) = sampleHlsRoomAndStream("https://cdn.example.com/index.m3u8")
        val start = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:"
        val first = start + "100\n#EXTINF:2,\na.ts\n#EXTINF:2,\nexpired.ts"
        val next = "#EXTINF:2,\nc.ts\n#EXTINF:2,\nd.ts\n#EXT-X-ENDLIST"
        for (mode in listOf("gone", "replaced", "persistent", "vod", "retryAfter")) {
            val lists = when (mode) {
                "gone" -> listOf(first, start + "102\n" + next)
                "replaced" -> listOf(first, start + "101\n#EXTINF:2,\nb.ts\n" + next)
                "persistent" -> listOf(first, first)
                "vod" -> listOf(first + "\n#EXT-X-ENDLIST")
                else -> listOf(first)
            }
            var polls = 0
            var failures = 0
            var file: File? = null
            val recorder = LiveStreamRecorder(fakeCallFactory { req ->
                when (val name = req.url.pathSegments.last()) {
                    "index.m3u8" -> textResponse(req, lists[polls++])
                    "expired.ts" -> {
                        failures++
                        val response = errorResponse(req, if (mode == "gone") 410 else 404)
                        if (mode == "retryAfter") response.newBuilder().header("Retry-After", "30").build()
                        else response
                    }
                    else -> binaryResponse(req, name.take(1).uppercase().toByteArray())
                }
            }, createTempSinkFactory { file = it })
            try {
                recorder.startRecording(room, stream)
                awaitFinished(recorder)
                val saved = recorder.state.value as RecordingState.Saved
                val expected = when (mode) { "gone" -> "ACD"; "replaced" -> "ABCD"; else -> "A" }
                assertEquals(mode, expected, file!!.readText())
                assertEquals(mode, mode != "replaced", saved.isPartial)
                assertEquals(mode, expected.length * 2L, saved.item.durationSec)
                assertEquals(mode, lists.size, polls)
                assertEquals(mode, if (mode == "persistent") 2 else 1, failures)
            } finally {
                recorder.release()
            }
        }
    }

    @Test
    fun expiredSegmentRedirectKeepsOnlyProvenOverlapAndReportsUnrecoveredMedia() {
        val (room, stream) = sampleHlsRoomAndStream("https://origin.example/index.m3u8")
        val start = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:"
        val a = "#EXTINF:2,\nhttps://media.example/a.ts\n"
        val b = "#EXTINF:2,\nhttps://media.example/b.ts"
        val first = start + "100\n" + a + b + "?sig=old"
        val end = "#EXTINF:2,\nc.ts\n#EXTINF:2,\nd.ts\n#EXT-X-ENDLIST"
        for (overlap in listOf(true, false)) {
            val next = if (overlap) start + "100\n" + a + b + "?sig=new\n" + end
                else start + "102\n" + end
            val requested = mutableListOf<String>()
            var polls = 0
            var file: File? = null
            val recorder = LiveStreamRecorder(fakeCallFactory { req ->
                val name = req.url.pathSegments.last()
                if (name == "index.m3u8") {
                    if (++polls == 1) textResponse(req, first) else {
                        textResponse(req.newBuilder().url("https://other.example/index.m3u8").build(), next)
                    }
                } else {
                    requested += name
                    if (req.url.queryParameter("sig") == "old") errorResponse(req, 410)
                    else binaryResponse(req, name.take(1).uppercase().toByteArray())
                }
            }, createTempSinkFactory { file = it })
            try {
                recorder.startRecording(room, stream)
                awaitFinished(recorder)
                val saved = recorder.state.value as RecordingState.Saved
                assertEquals(!overlap, saved.isPartial)
                assertEquals(if (overlap) "ABCD" else "ACD", file!!.readText())
                assertEquals(1, requested.count { it == "a.ts" })
                assertEquals(2, polls)
            } finally {
                recorder.release()
            }
        }
    }

    @Test
    fun hlsGapTagsKeepSequenceAndPartPositionsWithoutDownloadingUnavailableMedia() {
        val (room, stream) = sampleHlsRoomAndStream("https://cdn.example.com/live/index.m3u8")
        val playlist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXTINF:2,
            a.ts
            #EXT-X-GAP
            #EXTINF:2,
            missing.ts
            #EXTINF:2,
            b.ts
            #EXT-X-PART:DURATION=1.0,URI="c0.ts",INDEPENDENT=YES
            #EXT-X-PART:DURATION=1.0,URI="missing-part.ts",GAP=YES
            #EXT-X-ENDLIST
        """.trimIndent()
        val parsed = HlsPlaylistParser.parse(playlist, stream.url) as HlsPlaylistParser.HlsParsedPlaylist.Media
        assertEquals(listOf(100L, 101L, 102L), parsed.segments.map { it.sequenceNumber })
        assertEquals(listOf(false, true, false), parsed.segments.map { it.isGap })
        assertEquals(listOf(0, 1), parsed.partSegments.map { it.partIndex })
        assertEquals(listOf(false, true), parsed.partSegments.map { it.isGap })
        assertEquals(103L, parsed.partSegments.last().parentSequenceNumber)
        val requested = Collections.synchronizedList(mutableListOf<String>())
        val factory = fakeCallFactory { req ->
            val name = req.url.pathSegments.last()
            requested.add(name)
            when (name) {
                "index.m3u8" -> textResponse(req, playlist)
                "a.ts", "b.ts", "c0.ts" -> binaryResponse(req, name.substringBefore('.').toByteArray())
                else -> errorResponse(req, 404)
            }
        }
        var file: File? = null
        val recorder = LiveStreamRecorder(factory, createTempSinkFactory { file = it })
        try {
            recorder.startRecording(room, stream)
            awaitFinished(recorder)
            val saved = recorder.state.value as RecordingState.Saved
            assertTrue(saved.isPartial)
            assertTrue(saved.warning.orEmpty().isNotEmpty())
            assertEquals("abc0", file!!.readText())
            assertEquals(5L, saved.item.durationSec)
            assertEquals(listOf("index.m3u8", "a.ts", "b.ts", "c0.ts"), requested)
        } finally {
            recorder.release()
        }
    }

    @Test
    fun rollingHlsManifestDistinguishesFilledGapsAndSkippedSequencesFromIntentionalLiveEdgeStart() {
        val (room, stream) = sampleHlsRoomAndStream("https://cdn.example.com/index.m3u8")
        for ((next, expectedPartial) in listOf(103 to false, 106 to true)) {
            val initial = """
                #EXTM3U
                #EXT-X-TARGETDURATION:1
                #EXT-X-MEDIA-SEQUENCE:100
                #EXTINF:1,
                old.ts
                #EXTINF:1,
                a.ts
                #EXTINF:1,
                b.ts
                #EXTINF:1,
                #EXT-X-GAP
                unavailable.ts
            """.trimIndent()
            val firstPoll = if (expectedPartial) {
                initial.replace("#EXT-X-GAP\nunavailable.ts", "last.ts")
            } else initial
            val final = """
                #EXTM3U
                #EXT-X-TARGETDURATION:1
                #EXT-X-MEDIA-SEQUENCE:$next
                #EXTINF:1,
                c.ts
                #EXT-X-ENDLIST
            """.trimIndent()
            val polls = AtomicInteger()
            val requested = Collections.synchronizedList(mutableListOf<String>())
            var file: File? = null
            val recorder = LiveStreamRecorder(fakeCallFactory { req ->
                val name = req.url.pathSegments.last()
                if (name == "index.m3u8") {
                    textResponse(req, if (polls.incrementAndGet() == 1) firstPoll else final)
                } else {
                    requested.add(name)
                    binaryResponse(req, name.substringBefore('.').toByteArray())
                }
            }, createTempSinkFactory { file = it })
            try {
                recorder.startRecording(room, stream)
                awaitFinished(recorder)
                val saved = recorder.state.value as RecordingState.Saved
                assertEquals(saved.warning, expectedPartial, saved.isPartial)
                val expected = if (expectedPartial) listOf("a.ts", "b.ts", "last.ts", "c.ts")
                    else listOf("a.ts", "b.ts", "c.ts")
                assertEquals(expected.joinToString("") { it.substringBefore('.') }, file!!.readText())
                assertEquals(expected, requested)
                if (expectedPartial) assertTrue(saved.warning.orEmpty().contains("跳过"))
            } finally {
                recorder.release()
            }
        }
    }

    @Test
    fun transientInitAndMidSegmentInterruptionsRetryOnlyUncommittedBytes() {
        val (room, stream) = sampleHlsRoomAndStream("https://cdn.example.com/live/index.m3u8")
        val playlist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:10
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:1.0,
            a.m4s
            #EXTINF:1.0,
            b.m4s
            #EXT-X-ENDLIST
        """.trimIndent()
        val init = AtomicInteger()
        val first = AtomicInteger()
        val second = AtomicInteger()
        val factory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/live/index.m3u8" -> textResponse(req, playlist)
                "/live/init.mp4" -> if (init.incrementAndGet() == 1) errorResponse(req, 503)
                    else binaryResponse(req, "INIT|".toByteArray())
                "/live/a.m4s" -> {
                    first.incrementAndGet()
                    binaryResponse(req, "A|".toByteArray())
                }
                "/live/b.m4s" -> when (second.incrementAndGet()) {
                    1 -> throw java.net.SocketTimeoutException("connect timed out")
                    2 -> binaryResponse(req, byteArrayOf()).newBuilder().body(
                        "TRUNCATED".byteInputStream().source().buffer().asResponseBody(null, 100)
                    ).build()
                    else -> binaryResponse(req, "B".toByteArray())
                }
                else -> errorResponse(req, 404)
            }
        }
        var file: File? = null
        val recorder = LiveStreamRecorder(factory, createTempSinkFactory { file = it })
        try {
            recorder.startRecording(room, stream)
            awaitFinished(recorder)
            assertFalse((recorder.state.value as RecordingState.Saved).isPartial)
            assertEquals("INIT|A|B", file!!.readText())
            assertEquals(2, init.get())
            assertEquals(1, first.get())
            assertEquals(3, second.get())
        } finally {
            recorder.release()
        }
    }

    @Test
    fun hlsRespectsPermanentErrorsAndRetryAfterAndBoundsPersistentFailures() {
        val (room, stream) = sampleHlsRoomAndStream("https://cdn.example.com/index.m3u8")
        val playlist = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1,\na.ts\n#EXT-X-ENDLIST"
        for ((code, expected) in listOf(404 to 1, 429 to 1, 502 to 3)) {
            val calls = AtomicInteger()
            val recorder = LiveStreamRecorder(fakeCallFactory { req ->
                if (req.url.encodedPath == "/index.m3u8") return@fakeCallFactory textResponse(req, playlist)
                calls.incrementAndGet()
                val error = errorResponse(req, code)
                if (code == 429) error.newBuilder().header("Retry-After", "60").build() else error
            }, createTempSinkFactory {})
            try {
                recorder.startRecording(room, stream)
                awaitFinished(recorder)
                assertTrue(recorder.state.value is RecordingState.Failed)
                assertEquals("HTTP $code", expected, calls.get())
            } finally {
                recorder.release()
            }
        }
    }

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
        assertEquals(4L, saved.item.durationSec)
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
    fun sharedHlsReportsMissingParentOnlyWithinTheSameMediaSequenceScope() {
        fun runCase(next: Long, generation: Long, revision: Long, expectedPartial: Boolean) {
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream) = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener) = null
                override fun attachHlsTap(
                    room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener
                ): HlsTapAttachment {
                    fun send(gen: Long, rev: Long, seq: Long, value: String) {
                        val bytes = value.toByteArray()
                        listener.onMediaSegment(
                            HlsTappedSegment(
                                sourceGeneration = gen, url = "https://example.com/$gen/$rev/$seq.ts",
                                sequenceNumber = seq, byteRange = null, partIndex = null,
                                usesFmp4InitMap = false, initMapCacheKey = null, initMapUrl = null, initMapByteRange = null,
                                chunks = listOf(bytes), chunkLengths = intArrayOf(bytes.size), totalBytes = bytes.size,
                                sourceScopeKey = "gen:$gen", sourceScopeRevision = rev
                            )
                        )
                    }
                    send(1, 1, 100, "first")
                    send(generation, revision, next, "next")
                    return HlsTapAttachment(SimpleSubscription {}, HlsTapBootstrap(1, true, false, false, null, null, null, null))
                }
            }
            var file: File? = null
            val recorder = LiveStreamRecorder(
                fakeCallFactory { error("no second pull") }, createTempSinkFactory { file = it }, provider
            )
            val (room, stream) = sampleHlsRoomAndStream("https://example.com/main.m3u8")
            recorder.startRecording(room, stream)
            awaitCondition(timeoutMs = 3_000L) { recorder.activeBytesWritten >= 9L }
            recorder.prepareStop()
            val saved = checkNotNull(recorder.stopRecording())
            assertEquals("firstnext", file!!.readText())
            assertEquals("seq=$next gen=$generation rev=$revision", expectedPartial, saved.isPartial)
        }
        runCase(102, 1, 1, true)
        runCase(101, 1, 1, false)
        runCase(205, 2, 2, false)
        runCase(205, 1, 2, false)
        runCase(1, 2, 2, false)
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
    // Round 5 Audit Regression Tests (Codex Round 4 Findings #1, #2, #5A, #6, #7)
    // =========================================================================

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun offlineFlvWaitsWithoutBurningRenewalsAndUserStopInterruptsTheWait() = runTest {
        val (room, base) = sampleHlsRoomAndStream("https://cdn.example.com/live.flv")
        val stream = base.copy(format = StreamFormat.FLV)
        var offline = true
        var opens = 0
        var renewals = 0
        val recorder = LiveStreamRecorder(
            callFactory = fakeCallFactory { request ->
                opens++
                offline = true // Drop the network at EOF on each connection.
                binaryResponse(request, buildMinimalFlvBytes(videoTs = 1_000L + (opens - 1) * 2_000L))
            },
            sinkFactory = createTempSinkFactory {},
            recorderDispatcher = StandardTestDispatcher(testScheduler),
            networkUnavailable = { offline }
        )
        try {
            recorder.startRecording(room, stream) {
                renewals++
                stream
            }
            advanceTimeBy(11_100L)
            runCurrent()
            assertTrue(recorder.isRecording)
            val before = recorder.activeBytesWritten
            assertTrue(before > 13)
            assertEquals(1, opens)
            assertEquals(0, renewals)
            offline = false
            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals(1, renewals)
            assertEquals(2, opens)
            assertTrue(recorder.activeBytesWritten > before)
            val id = checkNotNull(recorder.prepareStop())
            runCurrent()
            assertFalse(recorder.isRecording)
            val saved = checkNotNull(recorder.stopRecording(id))
            assertTrue(saved.isPartial)
            assertTrue(saved.warning.orEmpty().contains("网络"))
            assertEquals(2, opens)
        } finally {
            recorder.prepareStop()
            runCurrent()
            recorder.release()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun persistentOutageFinalizesExistingFlvOnceAndPreservesItsMedia() = runTest {
        val (room, base) = sampleHlsRoomAndStream("https://cdn.example.com/live.flv")
        var opens = 0
        val recorder = LiveStreamRecorder(
            callFactory = fakeCallFactory { request ->
                opens++
                binaryResponse(request, buildMinimalFlvBytes())
            },
            sinkFactory = createTempSinkFactory {},
            recorderDispatcher = StandardTestDispatcher(testScheduler),
            networkUnavailable = { true }
        )
        try {
            recorder.startRecording(room, base.copy(format = StreamFormat.FLV)) { error("offline renewal") }
            advanceTimeBy(LiveStreamRecorder.NETWORK_GRACE_SECONDS * 1000L - 1)
            assertTrue(recorder.isRecording)
            advanceTimeBy(2L)
            runCurrent()
            assertFalse(recorder.isRecording)
            val saved = recorder.state.value as RecordingState.Saved
            assertTrue(saved.item.sizeBytes > 13)
            assertTrue(saved.isPartial)
            assertTrue(saved.warning.orEmpty().contains("网络持续断开"))
            assertEquals(1, opens)
        } finally {
            recorder.prepareStop()
            runCurrent()
            recorder.release()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun hlsNetworkRecoveryRetriesOnlyTheUnwrittenSegmentWithoutReportingAFalseGap() = runTest {
        val (room, stream) = sampleHlsRoomAndStream("https://cdn.example.com/live/index.m3u8")
        val playlist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:100
            #EXTINF:1,
            a.ts
            #EXTINF:1,
            b.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        var offline = true
        var dnsReady = false
        val requested = mutableListOf<String>()
        var output: File? = null
        val recorder = LiveStreamRecorder(
            callFactory = fakeCallFactory { req ->
                val name = req.url.pathSegments.last()
                requested.add(name)
                when (name) {
                    "index.m3u8" -> textResponse(req, playlist)
                    "a.ts" -> binaryResponse(req, "A".toByteArray())
                    "b.ts" -> {
                        if (offline) throw java.net.UnknownHostException("offline")
                        if (!dnsReady) {
                            dnsReady = true
                            throw java.net.UnknownHostException("DNS still starting")
                        }
                        binaryResponse(req, "B".toByteArray())
                    }
                    else -> errorResponse(req, 404)
                }
            },
            sinkFactory = createTempSinkFactory { output = it },
            recorderDispatcher = StandardTestDispatcher(testScheduler),
            networkUnavailable = { offline }
        )
        try {
            recorder.startRecording(room, stream)
            advanceTimeBy(11_100L)
            assertTrue(recorder.isRecording)
            assertEquals(listOf("index.m3u8", "a.ts", "b.ts"), requested)
            offline = false
            advanceTimeBy(1_600L)
            runCurrent()
            val saved = recorder.state.value as RecordingState.Saved
            assertFalse(saved.isPartial)
            assertEquals("AB", output!!.readText())
            assertEquals(2L, saved.item.durationSec)
            assertEquals(listOf("index.m3u8", "a.ts", "b.ts", "b.ts", "b.ts"), requested)
        } finally {
            recorder.prepareStop()
            runCurrent()
            recorder.release()
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun incompatibleFmp4DuringPlaybackOrFinalDrainKeepsTheFirstSegmentExactlyOnce() = runTest {
        for (stopFirst in listOf(false, true)) {
            val (room, stream) = sampleHlsRoomAndStream("https://cdn.example/live.m3u8")
            val scope = HlsStreamTapHub.buildTapSourceScopeKey(1, stream.url)
            val initUrl = "https://cdn.example/init.mp4"
            val initKey = HlsStreamTapHub.buildScopedInitMapCacheKey(scope, 1, initUrl)
            lateinit var tap: HlsStreamTapListener
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream) = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener) = null
                override fun attachHlsTap(
                    room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener
                ): HlsTapAttachment {
                    tap = listener
                    return HlsTapAttachment(SimpleSubscription {}, HlsTapBootstrap(
                        1, true, true, false, initKey, initUrl, null, Fmp4Samples.init,
                        sourceScopeKey = scope, sourceScopeRevision = 1
                    ))
                }
            }
            fun send(seq: Long, bytes: ByteArray) = tap.onMediaSegment(HlsTappedSegment(
                sourceGeneration = 1, url = "https://cdn.example/seg$seq.m4s",
                sequenceNumber = seq, byteRange = null, partIndex = null, usesFmp4InitMap = true,
                initMapCacheKey = initKey, initMapUrl = initUrl, initMapByteRange = null, durationSec = 1.0,
                chunks = listOf(bytes), chunkLengths = intArrayOf(bytes.size), totalBytes = bytes.size,
                sourceScopeKey = scope, sourceScopeRevision = 1
            ))
            var file: File? = null
            var callbacks = 0
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { error("No independent connection needed") },
                sinkFactory = createTempSinkFactory { file = it },
                tapProvider = provider,
                recorderDispatcher = StandardTestDispatcher(testScheduler),
                onSaved = { callbacks++ }
            )
            try {
                recorder.startRecording(room, stream)
                send(10, Fmp4Samples.group(900_000, 480_000))
                runCurrent()
                val expected = Fmp4Samples.init + Fmp4Samples.group(0, 0)
                assertEquals(expected.size.toLong(), recorder.activeBytesWritten)
                if (stopFirst) {
                    // Wake the suspended receive with a non-media event. Both media
                    // segments then remain queued for the final drain after prepareStop.
                    tap.onPlaylistFormatResolved(1L, true, false, 1L)
                }
                send(11, Fmp4Samples.group(0, 0))
                send(12, Fmp4Samples.group(1_080_000, 576_000))
                if (stopFirst) recorder.prepareStop()
                runCurrent()
                val saved = recorder.state.value as RecordingState.Saved
                assertTrue(saved.item.isPartial && saved.isPartial)
                assertTrue(saved.warning.orEmpty().contains("时间格式"))
                assertEquals(1, callbacks)
                assertArrayEquals(expected, checkNotNull(file).readBytes())
            } finally {
                recorder.prepareStop()
                runCurrent()
                recorder.release()
            }
        }
    }

    @Test
    fun restartedHlsPlayerSkipsTwoReplayedStandaloneSegmentsAfterRenumberingAndCountsOnlyFreshMedia() {
        verifyHlsHandoff(1, "BCDD", "ABCDD")
    }

    @Test
    fun restartedHlsPlayerKeepsRepeatedSlateAtNewPositionAcrossGenerationsOfSamePlaylist() {
        verifyHlsHandoff(103, "BD", "ABCBD")
    }

    private fun verifyHlsHandoff(nextSequence: Long, resumed: String, expected: String) {
        val (room, stream) = sampleHlsRoomAndStream("https://example.com/live.m3u8")
        val playing = AtomicBoolean(true)
        lateinit var tap: HlsStreamTapListener
        val provider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream) = playing.get()
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener) = null
            override fun attachHlsTap(
                room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener
            ): HlsTapAttachment {
                tap = listener
                return HlsTapAttachment(SimpleSubscription {}, HlsTapBootstrap(1, true, false, false, null, null, null, null))
            }
        }
        fun send(generation: Long, seq: Long, payload: String) {
            val bytes = payload.toByteArray()
            tap.onMediaSegment(
                HlsTappedSegment(
                    sourceGeneration = generation, url = "https://cdn-$generation.example.com/$seq.ts",
                    sequenceNumber = seq, byteRange = null, partIndex = null, usesFmp4InitMap = false,
                    initMapCacheKey = null, initMapUrl = null, initMapByteRange = null, durationSec = 3.0,
                    chunks = listOf(bytes), chunkLengths = intArrayOf(bytes.size), totalBytes = bytes.size,
                    sourceScopeKey = "gen:$generation:${stream.url}", sourceScopeRevision = generation
                )
            )
        }
        val manifest = """
            #EXTM3U
            #EXT-X-TARGETDURATION:3
            #EXT-X-MEDIA-SEQUENCE:101
            #EXTINF:3,
            101.ts
            #EXTINF:3,
            102.ts
        """.trimIndent()
        var output: File? = null
        val recorder = LiveStreamRecorder(
            callFactory = fakeCallFactory { req ->
                when (req.url.encodedPath) {
                    "/live.m3u8" -> textResponse(req, manifest)
                    "/101.ts" -> binaryResponse(req, "B".toByteArray())
                    "/102.ts" -> binaryResponse(req, "C".toByteArray())
                    else -> errorResponse(req, 404)
                }
            },
            sinkFactory = createTempSinkFactory { output = it },
            tapProvider = provider
        )
        try {
            recorder.startRecording(room, stream)
            send(1, 100, "A")
            awaitCondition { recorder.activeBytesWritten >= 1 }
            assertEquals(1L, recorder.activeBytesWritten)
            playing.set(false)
            awaitCondition(timeoutMs = 6_000L) { recorder.activeBytesWritten >= 3 }
            assertEquals(3L, recorder.activeBytesWritten)
            awaitCondition { output?.length() == 3L }
            val recorded = checkNotNull(output)
            assertEquals("ABC", recorded.readText())
            playing.set(true)
            resumed.forEachIndexed { i, payload -> send(2, nextSequence + i, payload.toString()) }
            awaitCondition { recorder.activeBytesWritten >= expected.length }
            val saved = checkNotNull(recorder.stopRecording())
            assertEquals(expected, recorded.readText())
            assertEquals(expected.length * 3L, saved.durationSec)
            assertFalse(saved.isPartial)
        } finally {
            recorder.release()
        }
    }

    @Test
    fun resumedHlsTapTakesOverBeforeRetryingAnExpiredStandaloneSegment() {
        val (room, stream) = sampleHlsRoomAndStream("https://example.com/live.m3u8")
        val playing = AtomicBoolean(true)
        val offline = AtomicBoolean(true)
        val waiting = CountDownLatch(1)
        val staleRequests = AtomicInteger()
        lateinit var tap: HlsStreamTapListener
        val provider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream) = playing.get()
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener) = null
            override fun attachHlsTap(
                room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener
            ): HlsTapAttachment {
                tap = listener
                return HlsTapAttachment(SimpleSubscription {}, HlsTapBootstrap(1, true, false, false, null, null, null, null))
            }
        }
        fun send(seq: Long, payload: String) {
            val bytes = payload.toByteArray()
            tap.onMediaSegment(
                HlsTappedSegment(
                    sourceGeneration = 1, url = "https://example.com/$seq.ts", sequenceNumber = seq,
                    byteRange = null, partIndex = null, usesFmp4InitMap = false, initMapCacheKey = null,
                    initMapUrl = null, initMapByteRange = null, chunks = listOf(bytes),
                    chunkLengths = intArrayOf(bytes.size), totalBytes = bytes.size,
                    sourceScopeKey = "gen:1:${stream.url}", sourceScopeRevision = 1
                )
            )
        }
        val manifest = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:101
            #EXTINF:1,
            101.ts
        """.trimIndent()
        var output: File? = null
        val recorder = LiveStreamRecorder(
            callFactory = fakeCallFactory { req ->
                if (req.url.encodedPath == "/live.m3u8") textResponse(req, manifest)
                else {
                    staleRequests.incrementAndGet()
                    if (offline.get()) throw java.net.UnknownHostException("offline")
                    errorResponse(req, 404)
                }
            },
            sinkFactory = createTempSinkFactory { output = it },
            tapProvider = provider,
            networkUnavailable = { offline.get().also { if (it) waiting.countDown() } }
        )
        try {
            recorder.startRecording(room, stream)
            send(100L, "A")
            awaitCondition { recorder.activeBytesWritten >= 1L }
            assertEquals(1L, recorder.activeBytesWritten)
            playing.set(false)
            assertTrue(waiting.await(6, TimeUnit.SECONDS))
            playing.set(true)
            send(102L, "C")
            offline.set(false)
            awaitCondition { recorder.activeBytesWritten >= 2L }
            assertTrue(recorder.isRecording)
            send(103L, "D")
            awaitCondition { recorder.activeBytesWritten >= 3L }
            val saved = checkNotNull(recorder.stopRecording())
            assertEquals("ACD", output!!.readText())
            assertTrue(saved.isPartial)
            assertEquals(1, staleRequests.get())
        } finally {
            offline.set(false)
            recorder.release()
        }
    }

    @Test
    fun expiredFirstStandaloneFlvConnectionRenewsAndStopDiscardsLateRenewal() {
        val (room, base) = sampleHlsRoomAndStream("https://cdn.example.com/expired.flv")
        val stream = base.copy(format = StreamFormat.FLV)
        val requests = Collections.synchronizedList(mutableListOf<String>())
        val callFactory = fakeCallFactory { request ->
            requests.add(request.url.encodedPath)
            when (request.url.encodedPath) {
                "/expired.flv" -> errorResponse(request, 403)
                else -> binaryResponse(request, buildMinimalFlvBytes())
            }
        }
        val renewals = AtomicInteger()
        val reachedEof = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val recorder = LiveStreamRecorder(callFactory, createTempSinkFactory {})
        try {
            recorder.startRecording(room, stream, streamRenewer = {
                if (renewals.incrementAndGet() > 1) {
                    reachedEof.countDown()
                    resume.await(4, TimeUnit.SECONDS)
                }
                stream.copy(url = "https://cdn.example.com/fresh.flv")
            })
            assertTrue(reachedEof.await(3, TimeUnit.SECONDS))
            val id = checkNotNull(recorder.prepareStop())
            resume.countDown()
            val result = checkNotNull(recorder.stopRecording(id))
            assertTrue(result.sizeBytes > 13)
            assertEquals(listOf("/expired.flv", "/fresh.flv"), requests)
        } finally {
            resume.countDown()
            recorder.release()
        }
    }

    @Test
    fun round5_finding1_flvReadIoExceptionAndSharedFlvQueueOverflowMarkPartial() {
        val validFlvPrefix = buildMinimalFlvBytes()

        fun failingFlvCallFactory(): Call.Factory = fakeCallFactory { req ->
            val stream = object : InputStream() {
                private var pos = 0
                override fun read(): Int {
                    if (pos < validFlvPrefix.size) return validFlvPrefix[pos++].toInt() and 0xFF
                    throw IOException("Simulated mid-stream FLV socket reset")
                }

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (pos < validFlvPrefix.size) {
                        val n = minOf(len, validFlvPrefix.size - pos)
                        System.arraycopy(validFlvPrefix, pos, b, off, n)
                        pos += n
                        return n
                    }
                    throw IOException("Simulated mid-stream FLV socket reset")
                }
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(stream.source().buffer().asResponseBody("video/x-flv".toMediaType(), -1L))
                .build()
        }

        val flvRoom = LiveRoom(
            platform = Platform.DOUYU,
            roomId = "flv_partial_test",
            title = "FLV Partial Test",
            streamerName = "Tester",
            status = LiveStatus.LIVE
        )
        val q = StreamQuality("0", "原画")
        val l = StreamLine("ws", "主线路")
        val flvStream = PlayableStream(
            platform = Platform.DOUYU,
            roomId = "flv_partial_test",
            realRoomId = "flv_partial_test",
            qualities = listOf(q),
            lines = listOf(l),
            currentQuality = q,
            currentLine = l,
            url = "https://edge.example.com/live/flv_partial.flv",
            format = StreamFormat.FLV
        )

        // Subcase A: FLV read throws IOException with no renewer -> Saved(isPartial = true, warning != null)
        val recNoRenew = LiveStreamRecorder(failingFlvCallFactory(), createTempSinkFactory {})
        recNoRenew.startRecording(flvRoom, flvStream, streamRenewer = null)
        awaitFinished(recNoRenew)
        val stateA = recNoRenew.state.value as? RecordingState.Saved
        assertNotNull("Expected Saved(isPartial=true), got ${recNoRenew.state.value}", stateA)
        assertTrue("FLV read IOException without renewer MUST mark isPartial == true", stateA!!.isPartial)
        assertTrue("RecordedVideoItem must mark isPartial == true", stateA.item.isPartial)
        assertFalse("FLV partial warning must be non-blank", stateA.warning.isNullOrBlank())

        // Subcase B: FLV read throws IOException and renewer exhausts retry budget -> Saved(isPartial = true)
        val renewAttempts = AtomicInteger(0)
        val recExhausted = LiveStreamRecorder(failingFlvCallFactory(), createTempSinkFactory {})
        recExhausted.startRecording(flvRoom, flvStream, streamRenewer = {
            renewAttempts.incrementAndGet()
            null
        })
        awaitFinished(recExhausted, timeoutMs = 8_000L)
        assertTrue("Expected renewer to be invoked until budget exhausted", renewAttempts.get() >= 5)
        val stateB = recExhausted.state.value as? RecordingState.Saved
        assertNotNull("Expected Saved(isPartial=true) after exhausted FLV renew, got ${recExhausted.state.value}", stateB)
        assertTrue("Exhausted FLV renewal MUST mark isPartial == true", stateB!!.isPartial)
        assertFalse("Exhausted FLV renewal warning must be non-blank", stateB.warning.isNullOrBlank())

        // Subcase C: Shared FLV tap queue overflow -> Saved(isPartial = true, warning != null)
        val header13 = ByteBuffer.allocate(13).apply {
            put('F'.code.toByte())
            put('L'.code.toByte())
            put('V'.code.toByte())
            put(1)
            put(5)
            putInt(9)
            putInt(0)
        }.array()
        val videoSeqRaw = ByteArray(11 + 4 + 4).apply {
            this[0] = FlvConstants.TAG_VIDEO.toByte()
            this[3] = 4
            this[11] = 0x17
            this[12] = 0x00
            this[13] = 0x01
            this[14] = 0x64
            this[18] = 15
        }
        val audioSeqRaw = ByteArray(11 + 4 + 4).apply {
            this[0] = FlvConstants.TAG_AUDIO.toByte()
            this[3] = 4
            this[11] = 0xAF.toByte()
            this[12] = 0x00
            this[13] = 0x12
            this[14] = 0x10
            this[18] = 15
        }
        val bootstrap = FlvTapBootstrap(
            sourceGeneration = 1L,
            flvHeaderBytes = header13,
            scriptTagRaw = null,
            videoSeqHeaderTagRaw = videoSeqRaw,
            audioSeqHeaderTagRaw = audioSeqRaw,
            hasVideoTrack = true,
            hasAudioTrack = true
        )

        val flvListenerRef = AtomicReference<FlvStreamTapListener?>(null)
        val overflowProvider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(
                room: LiveRoom,
                stream: PlayableStream,
                listener: FlvStreamTapListener
            ): FlvTapAttachment {
                flvListenerRef.set(listener)
                // Synchronously flood > MAX_FLV_TAP_QUEUE_TAGS (512) media tags before worker drains
                val keyPayload = ByteArray(11 + 6 + 4).apply {
                    this[0] = FlvConstants.TAG_VIDEO.toByte()
                    this[3] = 6
                    this[11] = 0x17
                    this[12] = 0x01
                    this[20] = 17
                }
                for (i in 0 until 600) {
                    val ts = 1000L + i * 33L
                    val raw = keyPayload.copyOf()
                    raw[4] = ((ts ushr 16) and 0xFF).toByte()
                    raw[5] = ((ts ushr 8) and 0xFF).toByte()
                    raw[6] = (ts and 0xFF).toByte()
                    raw[7] = ((ts ushr 24) and 0xFF).toByte()
                    listener.onFlvTag(
                        sourceGeneration = 1L,
                        raw = raw,
                        type = FlvConstants.TAG_VIDEO,
                        timestampMs = ts,
                        ptsMs = ts,
                        isKeyframe = (i % 30 == 0),
                        isSequenceHeader = false
                    )
                }
                return FlvTapAttachment(SimpleSubscription {}, bootstrap)
            }

            override fun attachHlsTap(
                room: LiveRoom,
                stream: PlayableStream,
                listener: HlsStreamTapListener
            ): HlsTapAttachment? = null
        }

        val recOverflow = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory {},
            tapProvider = overflowProvider
        )
        recOverflow.startRecording(flvRoom, flvStream)
        awaitCondition(timeoutMs = 2_500L) { recOverflow.activeBytesWritten > 0L }
        val stopOverflow = recOverflow.prepareStop()
        val savedOverflow = recOverflow.stopRecording(stopOverflow)
        assertNotNull(savedOverflow)
        val stateC = recOverflow.state.value as? RecordingState.Saved
        assertNotNull("Expected Saved(isPartial=true) after shared FLV overflow, got ${recOverflow.state.value}", stateC)
        assertTrue("Shared FLV queue overflow MUST mark Saved.isPartial == true", stateC!!.isPartial)
        assertTrue("Shared FLV queue overflow MUST mark item.isPartial == true", stateC.item.isPartial)
        assertFalse("Shared FLV queue overflow warning must be non-blank", stateC.warning.isNullOrBlank())
    }

    @Test
    fun round5_finding2A_llHlsStaged100RemainsReplaceableWhen101PartArrivesBeforeFull100() {
        // Exact Codex Repro #2A:
        // Stage 100.0 -> then 101.0 arrives BEFORE full 100 arrives!
        // 100.0 MUST stay replaceable (NOT irreversibly committed), so when full 100 (HEAD|TAIL|)
        // and full 101 (NEXT) arrive, output is INIT|HEAD|TAIL|NEXT with isPartial == false!
        val hub = HlsStreamTapHub()
        val baseUrl = "https://cdn-r5-2a.example.com/live"
        val playlistUrl = "$baseUrl/media.m3u8"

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
            #EXT-X-PART:DURATION=1.0,URI="seg101.p0.m4s",INDEPENDENT=YES
        """.trimIndent()
        val poll3 = """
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

        val tapResources = Collections.synchronizedMap(HashMap<String, ByteArray>()).apply {
            put(playlistUrl, poll1.toByteArray())
            put("$baseUrl/init.mp4", "INIT|".toByteArray())
            put("$baseUrl/seg100.p0.m4s", "HEAD|".toByteArray())
            put("$baseUrl/seg101.p0.m4s", "NEXT_PART|".toByteArray())
            put("$baseUrl/seg100.m4s", "HEAD|TAIL|".toByteArray())
            put("$baseUrl/seg101.m4s", "NEXT".toByteArray())
        }
        val teeFactory = TeeingHlsDataSource.Factory(
            delegateFactory = InMemoryHlsDataSourceFactory(tapResources),
            hub = hub,
            sourceGeneration = 1L
        )
        simulatePlayerReadToEof(teeFactory.createDataSource(), playlistUrl)
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/init.mp4")

        val fullSeg100StandaloneDownloads = AtomicInteger(0)
        val standaloneCallFactory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/live/media.m3u8" -> textResponse(req, poll3)
                "/live/init.mp4" -> binaryResponse(req, "INIT|".toByteArray())
                "/live/seg100.m4s" -> {
                    fullSeg100StandaloneDownloads.incrementAndGet()
                    binaryResponse(req, "HEAD|TAIL|".toByteArray())
                }
                "/live/seg101.m4s" -> binaryResponse(req, "NEXT".toByteArray())
                else -> errorResponse(req, 404)
            }
        }

        val activelyStreaming = AtomicBoolean(true)
        val listenerRef = AtomicReference<HlsStreamTapListener?>(null)
        val provider = object : LiveStreamTapProvider {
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
            tapProvider = provider
        )
        val (room, stream) = sampleHlsRoomAndStream(playlistUrl)
        recorder.startRecording(room, stream)

        // 1. Tap delivers 100.0 -> staged
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg100.p0.m4s")
        // 2. Playlist publishes 101.0 -> tap delivers 101.0 BEFORE full 100!
        tapResources[playlistUrl] = poll2.toByteArray()
        simulatePlayerReadToEof(teeFactory.createDataSource(), playlistUrl)
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg101.p0.m4s")
        Thread.sleep(100L)
        assertEquals(
            "Arrival of 101.0 MUST NOT prematurely commit staged 100.0 to disk",
            0L,
            recorder.activeBytesWritten
        )

        // 3. Player pauses / detaches -> standalone polls poll3 (full 100 + full 101)
        activelyStreaming.set(false)
        hub.detachListener(listenerRef.get())
        listenerRef.get()!!.onTapDetached("player_paused")

        awaitFinished(recorder, timeoutMs = 5_000L)
        val state = recorder.state.value as? RecordingState.Saved
        assertNotNull("Expected clean Saved, got ${recorder.state.value}", state)
        assertTrue("Full 100 MUST be fetched and supersede staged 100.0", fullSeg100StandaloneDownloads.get() >= 1)
        assertEquals("INIT|HEAD|TAIL|NEXT", writtenFile!!.readText())
        assertFalse("Superseding staged 100.0 + 101.0 with full 100 + full 101 MUST save with isPartial == false", state!!.isPartial)
        assertNull(state.warning)
    }

    @Test
    fun round5_finding2B_crossHostRenewalNeverSwallowsSeg100AndDedupKeyPreservesHostAndNonAuthParams() {
        // 1. Unit assertions on normalizeSegmentDedupKey
        val keyA = HlsPlaylistParser.normalizeSegmentDedupKey("https://cdn-a.example/live/seg100.ts?token=abc")
        val keyB = HlsPlaylistParser.normalizeSegmentDedupKey("https://cdn-b.example/live/seg100.ts?token=xyz")
        assertTrue("Distinct hosts MUST produce distinct dedup keys ($keyA vs $keyB)", keyA != keyB)

        val paramA = HlsPlaylistParser.normalizeSegmentDedupKey("https://cdn-a.example/live/chunk.ts?chunkId=1&wsSecret=old&wsTime=111")
        val paramB = HlsPlaylistParser.normalizeSegmentDedupKey("https://cdn-a.example/live/chunk.ts?chunkId=2&wsSecret=new&wsTime=222")
        val paramASame = HlsPlaylistParser.normalizeSegmentDedupKey("https://CDN-A.EXAMPLE:443/live/chunk.ts?chunkId=1&wsSecret=new&wsTime=222")
        assertTrue("Non-auth structural query params MUST remain distinct", paramA != paramB)
        assertEquals("Same host/path/structural param differing only in auth params/host-case/default-port MUST match", paramA, paramASame)

        // 2. End-to-end renewal from cdn-a.example to cdn-b.example reusing /live/seg100.ts
        val hostAPolls = AtomicInteger(0)
        val playlistA = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:100
            #EXTINF:1.0,
            seg100.ts?token=old
        """.trimIndent()
        val playlistB = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:100
            #EXTINF:1.0,
            seg100.ts?token=new
            #EXTINF:1.0,
            seg101.ts?token=new
            #EXT-X-ENDLIST
        """.trimIndent()

        val callFactory = fakeCallFactory { req ->
            when (req.url.host) {
                "cdn-a.example" -> when (req.url.encodedPath) {
                    "/live/index.m3u8" -> if (hostAPolls.incrementAndGet() == 1) {
                        textResponse(req, playlistA)
                    } else {
                        errorResponse(req, 403)
                    }
                    "/live/seg100.ts" -> binaryResponse(req, "A100|".toByteArray())
                    else -> errorResponse(req, 404)
                }
                "cdn-b.example" -> when (req.url.encodedPath) {
                    "/live/index.m3u8" -> textResponse(req, playlistB)
                    "/live/seg100.ts" -> binaryResponse(req, "B100|".toByteArray())
                    "/live/seg101.ts" -> binaryResponse(req, "B101".toByteArray())
                    else -> errorResponse(req, 404)
                }
                else -> errorResponse(req, 404)
            }
        }

        var writtenFile: File? = null
        val recorder = LiveStreamRecorder(callFactory, createTempSinkFactory { writtenFile = it })
        val (room, streamA) = sampleHlsRoomAndStream("https://cdn-a.example/live/index.m3u8?token=old")
        val streamB = streamA.copy(url = "https://cdn-b.example/live/index.m3u8?token=new")
        val renewCount = AtomicInteger(0)

        recorder.startRecording(room, streamA, streamRenewer = {
            if (renewCount.incrementAndGet() == 1) streamB else null
        })
        awaitFinished(recorder, timeoutMs = 5_000L)

        val state = recorder.state.value as? RecordingState.Saved
        assertNotNull("Expected Saved after cross-host renewal, got ${recorder.state.value}", state)
        assertEquals(
            "Source B's seg100.ts MUST NOT be swallowed by Source A's /live/seg100.ts key",
            "A100|B100|B101",
            writtenFile!!.readText()
        )
        assertFalse(state!!.isPartial)
    }

    @Test
    fun round5_finding2C_outOfOrderLateGen1EventAfterGen2IsIgnoredWithoutRevertingScope() {
        val listenerRef = AtomicReference<HlsStreamTapListener?>(null)
        val gen2Scope = "gen:2:https://cdn-gen2.example/live/media.m3u8"
        val gen1Scope = "gen:1:https://cdn-gen1.example/live/media.m3u8"

        val provider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                listenerRef.set(listener)
                val boot = HlsTapBootstrap(
                    sourceGeneration = 2L,
                    playlistKnown = true,
                    usesFmp4InitMap = true,
                    hasIncompatibleExternalAudio = false,
                    initMapCacheKey = "https://cdn-gen2.example/live/init2.mp4",
                    initMapUrl = "https://cdn-gen2.example/live/init2.mp4",
                    initMapByteRange = null,
                    initMapBytes = "INIT2|".toByteArray(),
                    sourceScopeKey = gen2Scope
                )
                return HlsTapAttachment(SimpleSubscription {}, boot)
            }
        }

        var writtenFile: File? = null
        val recorder = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { writtenFile = it },
            tapProvider = provider
        )
        val (room, stream) = sampleHlsRoomAndStream("https://cdn-gen2.example/live/media.m3u8")
        recorder.startRecording(room, stream)

        val listener = listenerRef.get()!!
        // 1. Gen 2 stages part 200.0
        listener.onMediaSegment(
            HlsTappedSegment(
                sourceGeneration = 2L,
                url = "https://cdn-gen2.example/live/seg200.p0.m4s",
                byteRange = null,
                sequenceNumber = 200L,
                partIndex = 0,
                usesFmp4InitMap = true,
                initMapCacheKey = "https://cdn-gen2.example/live/init2.mp4",
                initMapUrl = "https://cdn-gen2.example/live/init2.mp4",
                initMapByteRange = null,
                chunks = listOf("G2_HEAD|".toByteArray()),
                chunkLengths = intArrayOf("G2_HEAD|".length),
                totalBytes = "G2_HEAD|".length,
                durationSec = 1.0,
                targetDurationSec = 2.0,
                sourceScopeKey = gen2Scope
            )
        )
        Thread.sleep(80L)
        assertEquals("Gen 2 part 200.0 should remain staged", 0L, recorder.activeBytesWritten)

        // 2. Out-of-order late events from gen 1 arrive AFTER gen 2!
        listener.onSourceScopeChanged(sourceGeneration = 1L, sourceScopeKey = gen1Scope)
        listener.onMediaSegment(
            HlsTappedSegment(
                sourceGeneration = 1L,
                url = "https://cdn-gen1.example/live/seg100.m4s",
                byteRange = null,
                sequenceNumber = 100L,
                partIndex = null,
                usesFmp4InitMap = true,
                initMapCacheKey = "https://cdn-gen1.example/live/init1.mp4",
                initMapUrl = "https://cdn-gen1.example/live/init1.mp4",
                initMapByteRange = null,
                chunks = listOf("STALE_GEN1_MUST_DROP|".toByteArray()),
                chunkLengths = intArrayOf("STALE_GEN1_MUST_DROP|".length),
                totalBytes = "STALE_GEN1_MUST_DROP|".length,
                sourceScopeKey = gen1Scope
            )
        )
        listener.onMediaSegmentDropped(sourceGeneration = 1L, reason = "stale gen 1 drop")
        Thread.sleep(80L)
        assertEquals(
            "Late gen 1 callback MUST NOT revert scope or flush gen 2 staged part 200.0",
            0L,
            recorder.activeBytesWritten
        )

        // 3. Gen 2 full 200 (superseding staged 200.0) and full 201 commit cleanly!
        listener.onMediaSegment(
            HlsTappedSegment(
                sourceGeneration = 2L,
                url = "https://cdn-gen2.example/live/seg200.m4s",
                byteRange = null,
                sequenceNumber = 200L,
                partIndex = null,
                usesFmp4InitMap = true,
                initMapCacheKey = "https://cdn-gen2.example/live/init2.mp4",
                initMapUrl = "https://cdn-gen2.example/live/init2.mp4",
                initMapByteRange = null,
                chunks = listOf("G2_HEAD|G2_TAIL|".toByteArray()),
                chunkLengths = intArrayOf("G2_HEAD|G2_TAIL|".length),
                totalBytes = "G2_HEAD|G2_TAIL|".length,
                sourceScopeKey = gen2Scope
            )
        )
        listener.onMediaSegment(
            HlsTappedSegment(
                sourceGeneration = 2L,
                url = "https://cdn-gen2.example/live/seg201.m4s",
                byteRange = null,
                sequenceNumber = 201L,
                partIndex = null,
                usesFmp4InitMap = true,
                initMapCacheKey = "https://cdn-gen2.example/live/init2.mp4",
                initMapUrl = "https://cdn-gen2.example/live/init2.mp4",
                initMapByteRange = null,
                chunks = listOf("G2_NEXT".toByteArray()),
                chunkLengths = intArrayOf("G2_NEXT".length),
                totalBytes = "G2_NEXT".length,
                sourceScopeKey = gen2Scope
            )
        )

        val expected = "INIT2|G2_HEAD|G2_TAIL|G2_NEXT"
        awaitCondition(timeoutMs = 2_500L) { recorder.activeBytesWritten >= expected.length.toLong() }
        val stopId = recorder.prepareStop()
        val saved = recorder.stopRecording(stopId)
        assertNotNull(saved)
        assertEquals(expected, writtenFile!!.readText())
        assertFalse("Late gen 1 events must not corrupt or mark gen 2 partial", saved!!.isPartial)
    }

    @Test
    fun round5_finding2D_prepareStopStreamUnavailableMarksUnprovedTrailingPartAsPartial() {
        val hub = HlsStreamTapHub()
        val baseUrl = "https://cdn-stopreason.example/live"
        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:99
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:2.0,
            seg99.m4s
            #EXT-X-PART:DURATION=1.0,URI="seg100.p0.m4s",INDEPENDENT=YES
        """.trimIndent()
        val resources = mapOf(
            "$baseUrl/index.m3u8" to playlist.toByteArray(),
            "$baseUrl/init.mp4" to "INIT|".toByteArray(),
            "$baseUrl/seg99.m4s" to "SEG99|".toByteArray(),
            "$baseUrl/seg100.p0.m4s" to "TRAILING_P0".toByteArray()
        )
        val teeFactory = TeeingHlsDataSource.Factory(InMemoryHlsDataSourceFactory(resources), hub, sourceGeneration = 1L)
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/index.m3u8")
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/init.mp4")

        val provider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
            }
        }

        // Case A: prepareStop(RecordingStopReason.STREAM_UNAVAILABLE) -> flushes bytes AND marks isPartial = true!
        var writtenOffline: File? = null
        val recOffline = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { writtenOffline = it },
            tapProvider = provider
        )
        val (room, stream) = sampleHlsRoomAndStream("$baseUrl/index.m3u8")
        recOffline.startRecording(room, stream)

        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg99.m4s")
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg100.p0.m4s")
        awaitCondition(timeoutMs = 2_000L) { recOffline.activeBytesWritten >= "INIT|SEG99|".length.toLong() }
        Thread.sleep(60L)

        val offlineStopId = recOffline.prepareStop(RecordingStopReason.STREAM_UNAVAILABLE)
        val savedOffline = recOffline.stopRecording(offlineStopId)
        assertNotNull(savedOffline)
        val offlineState = recOffline.state.value as RecordingState.Saved
        assertEquals("INIT|SEG99|TRAILING_P0", writtenOffline!!.readText())
        assertTrue("STREAM_UNAVAILABLE with unproved trailing LL-HLS part MUST mark isPartial == true", offlineState.isPartial)
        assertTrue(savedOffline!!.isPartial)
        assertFalse("STREAM_UNAVAILABLE partial warning must be non-blank", offlineState.warning.isNullOrBlank())

        // Case B (Control): prepareStop(RecordingStopReason.USER_STOP) -> flushes cleanly with isPartial = false
        var writtenUser: File? = null
        val recUser = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { writtenUser = it },
            tapProvider = provider
        )
        recUser.startRecording(room, stream)
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg99.m4s")
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg100.p0.m4s")
        awaitCondition(timeoutMs = 2_000L) { recUser.activeBytesWritten >= "INIT|SEG99|".length.toLong() }
        Thread.sleep(60L)

        val userStopId = recUser.prepareStop(RecordingStopReason.USER_STOP)
        val savedUser = recUser.stopRecording(userStopId)
        assertNotNull(savedUser)
        assertEquals("INIT|SEG99|TRAILING_P0", writtenUser!!.readText())
        assertFalse("Intentional USER_STOP must save cleanly with isPartial == false", savedUser!!.isPartial)
    }

    @Test
    fun round5_finding5A_implicitByteRangeRequiresExactSameUriForSegmentsAndParts() {
        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:1
            #EXT-X-PART:DURATION=1.0,URI="a.m4s",BYTERANGE="100@0"
            #EXT-X-PART:DURATION=1.0,URI="a.m4s",BYTERANGE="100"
            #EXT-X-PART:DURATION=1.0,URI="b.m4s",BYTERANGE="100"
            #EXTINF:1.0,
            #EXT-X-BYTERANGE:100@0
            a.ts
            #EXTINF:1.0,
            #EXT-X-BYTERANGE:100
            a.ts
            #EXTINF:1.0,
            #EXT-X-BYTERANGE:100
            b.ts
            #EXTINF:1.0,
            #EXT-X-BYTERANGE:50@0
            case.ts
            #EXTINF:1.0,
            #EXT-X-BYTERANGE:50
            Case.ts
        """.trimIndent()

        val parsed = HlsPlaylistParser.parse(
            playlistText = playlist,
            baseUrl = "https://cdn.example.com/br/index.m3u8"
        ) as HlsPlaylistParser.HlsParsedPlaylist.Media

        // Parts: p0 (a.m4s 100@0) valid, p1 (a.m4s 100 -> 100@100) valid, p2 (b.m4s 100) INVALID!
        assertEquals(3, parsed.partSegments.size)
        assertFalse(parsed.partSegments[0].hasInvalidByteRange)
        assertEquals(0L, parsed.partSegments[0].byteRange?.offset)
        assertFalse(parsed.partSegments[1].hasInvalidByteRange)
        assertEquals(100L, parsed.partSegments[1].byteRange?.offset)
        assertTrue("Implicit #EXT-X-PART BYTERANGE across different URIs MUST set hasInvalidByteRange = true", parsed.partSegments[2].hasInvalidByteRange)
        assertNull(parsed.partSegments[2].byteRange)

        // Segments: s0 (a.ts 100@0) valid, s1 (a.ts 100 -> 100@100) valid, s2 (b.ts 100) INVALID, s4 (Case.ts 50 after case.ts) INVALID!
        assertEquals(5, parsed.segments.size)
        assertFalse(parsed.segments[0].hasInvalidByteRange)
        assertEquals(0L, parsed.segments[0].byteRange?.offset)
        assertFalse(parsed.segments[1].hasInvalidByteRange)
        assertEquals(100L, parsed.segments[1].byteRange?.offset)
        assertTrue("Implicit #EXT-X-BYTERANGE on b.ts after a.ts MUST set hasInvalidByteRange = true", parsed.segments[2].hasInvalidByteRange)
        assertNull(parsed.segments[2].byteRange)
        assertFalse(parsed.segments[3].hasInvalidByteRange)
        assertTrue("Implicit #EXT-X-BYTERANGE URI comparison MUST be case-sensitive (Case.ts != case.ts)", parsed.segments[4].hasInvalidByteRange)
        assertNull(parsed.segments[4].byteRange)
    }

    @Test
    @kotlin.OptIn(ExperimentalCoroutinesApi::class)
    fun round5_finding6A_tapQueuesNeverLeakQueuedMediaBytesOnUndeliveredOrTimeoutRace() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val segBytes = ByteArray(1024) { 0x5A }

        fun makeSeg(seq: Long) = HlsTappedSegment(
            sourceGeneration = 1L,
            url = "https://cdn.example/live/seg$seq.ts",
            byteRange = null,
            sequenceNumber = seq,
            partIndex = null,
            usesFmp4InitMap = false,
            initMapCacheKey = null,
            initMapUrl = null,
            initMapByteRange = null,
            chunks = listOf(segBytes),
            chunkLengths = intArrayOf(segBytes.size),
            totalBytes = segBytes.size
        )

        // 1. Virtual-clock race on cancelled raw channel.receive(): onUndeliveredElement MUST release
        //    queuedMediaBytes back to 0 and record drop so the next full-budget segment never overflows!
        val undeliveredHlsEvents = ArrayList<HlsTapEvent>()
        val hlsQueue = HlsTapEventQueue(
            maxMediaBytes = 1024L,
            onEventUndelivered = { undeliveredHlsEvents.add(it) }
        )
        var receivedFromCancelled: HlsTapEvent? = null
        val receiverJob = launch(dispatcher) {
            receivedFromCancelled = withTimeoutOrNull(100L) {
                hlsQueue.channel.receive()
            }
        }
        runCurrent()
        // Advance right to timeout boundary and enqueue concurrently with timeout firing
        advanceTimeBy(100L)
        hlsQueue.onMediaSegment(makeSeg(1L))
        runCurrent()
        receiverJob.join()

        if (receivedFromCancelled != null) {
            hlsQueue.onEventConsumed(receivedFromCancelled!!)
        }
        while (true) {
            val rem = hlsQueue.channel.tryReceive().getOrNull() ?: break
            hlsQueue.onEventConsumed(rem)
        }
        assertEquals(
            "HlsTapEventQueue.currentQueuedMediaBytes MUST return to 0 with zero leak after race",
            0L,
            hlsQueue.currentQueuedMediaBytes
        )
        // Must have either delivered seg 1 OR fired onUndeliveredElement
        assertTrue(
            "Segment must either be delivered or reported as undelivered (never silently vanish)",
            receivedFromCancelled != null || undeliveredHlsEvents.isNotEmpty() || hlsQueue.consumeUndeliveredDropped()
        )
        // Next full-budget 1024-byte segment MUST NOT overflow!
        hlsQueue.onMediaSegment(makeSeg(2L))
        assertFalse("Next full-budget segment must not overflow after leak-free accounting", hlsQueue.consumeOverflowDropped())
        val seg2Ev = hlsQueue.receiveOrTimeout(50L) as? HlsTapEvent.MediaSegment
        assertNotNull(seg2Ev)
        hlsQueue.onEventConsumed(seg2Ev!!)
        assertEquals(0L, hlsQueue.currentQueuedMediaBytes)

        // 2. Repeated receiveOrTimeout() vs concurrent sends using select: zero silent drops and zero leak
        val hlsSelectQueue = HlsTapEventQueue(maxMediaBytes = 4096L)
        val receivedSeqs = ArrayList<Long>()
        for (i in 10L..19L) {
            val recv = launch(dispatcher) {
                val ev = hlsSelectQueue.receiveOrTimeout(50L)
                if (ev != null) {
                    hlsSelectQueue.onEventConsumed(ev)
                    if (ev is HlsTapEvent.MediaSegment) {
                        receivedSeqs.add(ev.segment.sequenceNumber!!)
                    }
                }
            }
            runCurrent()
            advanceTimeBy(50L)
            hlsSelectQueue.onMediaSegment(makeSeg(i))
            runCurrent()
            recv.join()
        }
        while (true) {
            val rem = hlsSelectQueue.channel.tryReceive().getOrNull() ?: break
            hlsSelectQueue.onEventConsumed(rem)
            if (rem is HlsTapEvent.MediaSegment) {
                receivedSeqs.add(rem.segment.sequenceNumber!!)
            }
        }
        assertEquals((10L..19L).toList(), receivedSeqs.sorted())
        assertEquals(0L, hlsSelectQueue.currentQueuedMediaBytes)
        assertFalse(hlsSelectQueue.consumeUndeliveredDropped())

        // 3. Same accounting verification for FlvTapEventQueue!
        val undeliveredFlvEvents = ArrayList<FlvTapEvent>()
        val flvQueue = FlvTapEventQueue(
            maxMediaBytes = 1024L,
            maxMediaTags = 2,
            onEventUndelivered = { undeliveredFlvEvents.add(it) }
        )
        val flvJob = launch(dispatcher) {
            val ev = withTimeoutOrNull(100L) { flvQueue.channel.receive() }
            if (ev != null) flvQueue.onEventConsumed(ev)
        }
        runCurrent()
        advanceTimeBy(100L)
        flvQueue.onFlvTag(1L, ByteArray(1024), FlvConstants.TAG_VIDEO, 1000L, 1000L, true, false)
        runCurrent()
        flvJob.join()
        while (true) {
            val rem = flvQueue.channel.tryReceive().getOrNull() ?: break
            flvQueue.onEventConsumed(rem)
        }
        assertEquals(0L, flvQueue.currentQueuedMediaBytes)
        assertEquals(0, flvQueue.currentQueuedMediaTags)
        // Next full-budget FLV tag must NOT overflow!
        flvQueue.onFlvTag(1L, ByteArray(1024), FlvConstants.TAG_VIDEO, 2000L, 2000L, true, false)
        assertFalse(flvQueue.consumeOverflowDropped())
        val flvEv = flvQueue.receiveOrTimeout(50L)
        assertNotNull(flvEv)
        flvQueue.onEventConsumed(flvEv!!)
        assertEquals(0L, flvQueue.currentQueuedMediaBytes)
        assertEquals(0, flvQueue.currentQueuedMediaTags)
    }

    @Test
    fun round5_finding6B_recoverableDropClearsOnRetryAndPersistsPartialWhenUnrecovered() {
        val baseUrl = "https://cdn-r5-6b.example/live"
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

        // Subcase A: seg101 fails once with read() IOException, then retries cleanly -> Saved(isPartial = false)!
        val hubA = HlsStreamTapHub()
        val seg101Attempts = AtomicInteger(0)
        val retryUpstreamFactory = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var url: String = ""
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                private var failMidRead: Boolean = false

                override val resolvedUrl: String get() = url
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    url = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    pos = 0
                    failMidRead = false
                    data = when (url) {
                        "$baseUrl/index.m3u8" -> playlist.toByteArray()
                        "$baseUrl/seg100.ts" -> "S100|".toByteArray()
                        "$baseUrl/seg101.ts" -> {
                            if (seg101Attempts.incrementAndGet() == 1) {
                                failMidRead = true
                            }
                            "S101|".toByteArray()
                        }
                        "$baseUrl/seg102.ts" -> "S102".toByteArray()
                        else -> throw IOException("404: $url")
                    }
                    return data.size.toLong()
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (failMidRead && pos > 0) {
                        throw IOException("Transient reset on seg101 attempt 1")
                    }
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val n = if (failMidRead) minOf(2, length, rem) else minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, n)
                    pos += n
                    return n
                }

                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                }
            }
        }
        val teeA = TeeingHlsDataSource.Factory(retryUpstreamFactory, hubA, sourceGeneration = 1L)
        simulatePlayerReadToEof(teeA.createDataSource(), "$baseUrl/index.m3u8")

        val providerA = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hubA.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hubA.detachListener(listener) }, boot)
            }
        }
        var fileA: File? = null
        val recA = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { fileA = it },
            tapProvider = providerA
        )
        val (room, stream) = sampleHlsRoomAndStream("$baseUrl/index.m3u8")
        recA.startRecording(room, stream)

        simulatePlayerReadToEof(teeA.createDataSource(), "$baseUrl/seg100.ts")
        // Attempt 1 on seg101 throws IOException
        try {
            simulatePlayerReadToEof(teeA.createDataSource(), "$baseUrl/seg101.ts")
            fail("Expected IOException on seg101 attempt 1")
        } catch (_: IOException) {
            // expected
        }
        // Attempt 2 retries seg101 cleanly + seg102!
        simulatePlayerReadToEof(teeA.createDataSource(), "$baseUrl/seg101.ts")
        simulatePlayerReadToEof(teeA.createDataSource(), "$baseUrl/seg102.ts")

        awaitCondition(timeoutMs = 2_500L) { recA.activeBytesWritten >= "S100|S101|S102".length.toLong() }
        val stopA = recA.prepareStop()
        val savedA = recA.stopRecording(stopA)
        assertNotNull(savedA)
        assertEquals("S100|S101|S102", fileA!!.readText())
        assertFalse("Recovered seg101 retry MUST clear pending drop gap and save with isPartial == false", savedA!!.isPartial)

        // Subcase B: seg101 fails with IOException and is NEVER retried (player skips to seg102) -> Saved(isPartial = true)!
        seg101Attempts.set(0)
        val hubB = HlsStreamTapHub()
        val teeB = TeeingHlsDataSource.Factory(retryUpstreamFactory, hubB, sourceGeneration = 1L)
        simulatePlayerReadToEof(teeB.createDataSource(), "$baseUrl/index.m3u8")
        val providerB = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hubB.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hubB.detachListener(listener) }, boot)
            }
        }
        var fileB: File? = null
        val recB = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { fileB = it },
            tapProvider = providerB
        )
        recB.startRecording(room, stream)

        simulatePlayerReadToEof(teeB.createDataSource(), "$baseUrl/seg100.ts")
        try {
            simulatePlayerReadToEof(teeB.createDataSource(), "$baseUrl/seg101.ts")
            fail("Expected IOException on seg101")
        } catch (_: IOException) {
            // expected
        }
        simulatePlayerReadToEof(teeB.createDataSource(), "$baseUrl/seg102.ts")

        awaitCondition(timeoutMs = 2_500L) { recB.activeBytesWritten >= "S100|S102".length.toLong() }
        val stopB = recB.prepareStop()
        val savedB = recB.stopRecording(stopB)
        assertNotNull(savedB)
        assertEquals("S100|S102", fileB!!.readText())
        assertTrue("Unrecovered seg101 IOException drop MUST mark Saved(isPartial = true)", savedB!!.isPartial)
        assertFalse("Unrecovered drop warning must be non-blank", savedB.warning.isNullOrBlank())
    }

    @Test
    fun round5_finding7_audioVsVideoUriComparisonIsCaseSensitivePerRfc3986() {
        // Exact Codex Repro #7:
        // Audio rendition URI="/Audio.m3u8" vs video variant "/audio.m3u8" -> MUST be treated as
        // distinct URIs so hasExternalDemuxedAudioFor(variant) == true!
        val caseDiffMaster = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Main",DEFAULT=YES,URI="/Audio.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="aud"
            /audio.m3u8
        """.trimIndent()
        val parsed = HlsPlaylistParser.parse(
            playlistText = caseDiffMaster,
            baseUrl = "https://cdn.example.com/live/master.m3u8"
        ) as HlsPlaylistParser.HlsParsedPlaylist.Master
        val variant = parsed.variants.single()
        assertTrue(
            "Audio rendition /Audio.m3u8 differs in path case from /audio.m3u8 and MUST report external demuxed audio",
            parsed.hasExternalDemuxedAudioFor(variant)
        )
        assertTrue(parsed.hasExternalDemuxedAudio)
        assertEquals(setOf("https://cdn.example.com/Audio.m3u8"), parsed.externalAudioUrlsFor(variant))
        assertNull(parsed.bestMuxedVariant())

        // Positive RFC 3986 normalization control: scheme/host case & default port ARE equal, path case is NOT!
        assertTrue(
            HlsPlaylistParser.urlsEqualRfc3986(
                "HTTPS://CDN.EXAMPLE.COM:443/audio.m3u8?k=V",
                "https://cdn.example.com/audio.m3u8?k=V"
            )
        )
        assertFalse(
            HlsPlaylistParser.urlsEqualRfc3986(
                "https://cdn.example.com/Audio.m3u8",
                "https://cdn.example.com/audio.m3u8"
            )
        )
        assertFalse(
            HlsPlaylistParser.urlsEqualRfc3986(
                "https://cdn.example.com/audio.m3u8?k=V",
                "https://cdn.example.com/audio.m3u8?k=v"
            )
        )
    }

    // =========================================================================
    // Round 6 Audit Regression Tests (Codex Round 5 Findings #1, #2, #6)
    // =========================================================================

    @Test
    fun round6_finding1A_flvHeaderOnlyReconnectDoesNotResetRetryBudgetAndEmitsPartialSaved() {
        val header13 = ByteBuffer.allocate(13).apply {
            put('F'.code.toByte())
            put('L'.code.toByte())
            put('V'.code.toByte())
            put(1)
            put(5)
            putInt(9)
            putInt(0)
        }.array()
        val videoSeqRaw = ByteArray(11 + 4 + 4).apply {
            this[0] = FlvConstants.TAG_VIDEO.toByte()
            this[3] = 4
            this[11] = 0x17
            this[12] = 0x00
            this[13] = 0x01
            this[14] = 0x64
            this[18] = 15
        }
        val audioSeqRaw = ByteArray(11 + 4 + 4).apply {
            this[0] = FlvConstants.TAG_AUDIO.toByte()
            this[3] = 4
            this[11] = 0xAF.toByte()
            this[12] = 0x00
            this[13] = 0x12
            this[14] = 0x10
            this[18] = 15
        }
        val keyVideoRaw = ByteArray(11 + 6 + 4).apply {
            this[0] = FlvConstants.TAG_VIDEO.toByte()
            this[3] = 6
            this[4] = 0
            this[5] = 0x03
            this[6] = 0xE8.toByte() // 1000ms
            this[11] = 0x17
            this[12] = 0x01
            this[13] = 0x00
            this[14] = 0x00
            this[15] = 0x00
            this[16] = 0x65
            this[20] = 17
        }
        val initialMediaBytes = ByteArrayOutputStream().apply {
            write(header13)
            write(videoSeqRaw)
            write(audioSeqRaw)
            write(keyVideoRaw)
        }.toByteArray()

        val httpCalls = AtomicInteger(0)
        val renewCalls = AtomicInteger(0)
        val callFactory = fakeCallFactory { req ->
            val callNum = httpCalls.incrementAndGet()
            if (callNum == 1) {
                // First attempt writes valid FLV media tags, then fails mid-stream with IOException
                var pos = 0
                val failingStream = object : InputStream() {
                    override fun read(): Int {
                        val b = ByteArray(1)
                        val n = read(b, 0, 1)
                        return if (n <= 0) -1 else (b[0].toInt() and 0xFF)
                    }

                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (pos >= initialMediaBytes.size) {
                            throw IOException("Simulated mid-stream FLV drop")
                        }
                        val n = minOf(len, initialMediaBytes.size - pos)
                        System.arraycopy(initialMediaBytes, pos, b, off, n)
                        pos += n
                        return n
                    }
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(failingStream.source().buffer().asResponseBody("video/x-flv".toMediaType(), -1L))
                    .build()
            } else {
                // Every subsequent renewed HTTP 200 returns ONLY a bare 13-byte FLV header + immediate EOF!
                binaryResponse(req, header13)
            }
        }

        val flvRoom = LiveRoom(
            platform = Platform.DOUYU,
            roomId = "flv_r6_1a",
            title = "FLV Header-Only Reconnect Budget",
            streamerName = "Tester",
            status = LiveStatus.LIVE
        )
        val q = StreamQuality("0", "原画")
        val l = StreamLine("ws", "主线路")
        val flvStream = PlayableStream(
            platform = Platform.DOUYU,
            roomId = "flv_r6_1a",
            realRoomId = "flv_r6_1a",
            qualities = listOf(q),
            lines = listOf(l),
            currentQuality = q,
            currentLine = l,
            url = "https://edge.example.com/live/flv_r6_1a.flv",
            format = StreamFormat.FLV
        )

        val recorder = LiveStreamRecorder(callFactory, createTempSinkFactory {})
        recorder.startRecording(
            room = flvRoom,
            stream = flvStream,
            streamRenewer = {
                val n = renewCalls.incrementAndGet()
                flvStream.copy(url = "https://edge.example.com/live/flv_r6_1a_renew$n.flv")
            }
        )

        awaitFinished(recorder, timeoutMs = 8_000L)
        assertEquals(
            "Header-only HTTP 200 reconnects MUST NOT reset retry budget (must stop after 5 attempts)",
            5,
            renewCalls.get()
        )
        assertEquals(6, httpCalls.get())
        val state = recorder.state.value as? RecordingState.Saved
        assertNotNull("Expected Saved(isPartial=true), got ${recorder.state.value}", state)
        assertTrue("Exhausted header-only reconnect MUST emit Saved(isPartial = true)", state!!.isPartial)
        assertTrue(state.item.isPartial)
        assertFalse("Partial warning must be non-blank", state.warning.isNullOrBlank())
    }

    @Test
    fun round6_finding1B_pausedFlvTapDeadStandaloneBridgeTerminatesCleanlyWithPartialSaved() {
        val header13 = ByteBuffer.allocate(13).apply {
            put('F'.code.toByte())
            put('L'.code.toByte())
            put('V'.code.toByte())
            put(1)
            put(5)
            putInt(9)
            putInt(0)
        }.array()
        val videoSeqRaw = ByteArray(11 + 4 + 4).apply {
            this[0] = FlvConstants.TAG_VIDEO.toByte()
            this[3] = 4
            this[11] = 0x17
            this[12] = 0x00
            this[13] = 0x01
            this[14] = 0x64
            this[18] = 15
        }
        val audioSeqRaw = ByteArray(11 + 4 + 4).apply {
            this[0] = FlvConstants.TAG_AUDIO.toByte()
            this[3] = 4
            this[11] = 0xAF.toByte()
            this[12] = 0x00
            this[13] = 0x12
            this[14] = 0x10
            this[18] = 15
        }
        val keyVideoRaw = ByteArray(11 + 6 + 4).apply {
            this[0] = FlvConstants.TAG_VIDEO.toByte()
            this[3] = 6
            this[5] = 0x03
            this[6] = 0xE8.toByte()
            this[11] = 0x17
            this[12] = 0x01
            this[16] = 0x65
            this[20] = 17
        }
        val bootstrap = FlvTapBootstrap(
            sourceGeneration = 1L,
            flvHeaderBytes = header13,
            scriptTagRaw = null,
            videoSeqHeaderTagRaw = videoSeqRaw,
            audioSeqHeaderTagRaw = audioSeqRaw,
            hasVideoTrack = true,
            hasAudioTrack = true
        )

        val activelyStreaming = AtomicBoolean(true)
        val listenerRef = AtomicReference<FlvStreamTapListener?>(null)
        val tapProvider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean =
                activelyStreaming.get()

            override fun attachFlvTap(
                room: LiveRoom,
                stream: PlayableStream,
                listener: FlvStreamTapListener
            ): FlvTapAttachment {
                listenerRef.set(listener)
                return FlvTapAttachment(SimpleSubscription { listenerRef.compareAndSet(listener, null) }, bootstrap)
            }

            override fun attachHlsTap(
                room: LiveRoom,
                stream: PlayableStream,
                listener: HlsStreamTapListener
            ): HlsTapAttachment? = null
        }

        // Standalone bridge always receives HTTP 200 header-only + immediate EOF (exhausting retries!)
        val bridgeHttpCalls = AtomicInteger(0)
        val renewCalls = AtomicInteger(0)
        val callFactory = fakeCallFactory { req ->
            bridgeHttpCalls.incrementAndGet()
            binaryResponse(req, header13)
        }

        val flvRoom = LiveRoom(
            platform = Platform.DOUYU,
            roomId = "flv_r6_1b",
            title = "Paused FLV Tap Dead Bridge",
            streamerName = "Tester",
            status = LiveStatus.LIVE
        )
        val q = StreamQuality("0", "原画")
        val l = StreamLine("ws", "主线路")
        val flvStream = PlayableStream(
            platform = Platform.DOUYU,
            roomId = "flv_r6_1b",
            realRoomId = "flv_r6_1b",
            qualities = listOf(q),
            lines = listOf(l),
            currentQuality = q,
            currentLine = l,
            url = "https://edge.example.com/live/flv_r6_1b.flv",
            format = StreamFormat.FLV
        )

        val recorder = LiveStreamRecorder(
            callFactory = callFactory,
            sinkFactory = createTempSinkFactory {},
            tapProvider = tapProvider
        )
        recorder.startRecording(
            room = flvRoom,
            stream = flvStream,
            streamRenewer = {
                val n = renewCalls.incrementAndGet()
                flvStream.copy(url = "https://edge.example.com/live/flv_r6_1b_r$n.flv")
            }
        )

        // 1. Tap emits initial valid FLV keyframe while playing
        val listener = listenerRef.get()!!
        listener.onFlvTag(1L, keyVideoRaw, FlvConstants.TAG_VIDEO, 1_000L, 1_000L, isKeyframe = true, isSequenceHeader = false)
        awaitCondition(timeoutMs = 2_000L) { recorder.activeBytesWritten > 30L }

        // 2. Player pauses while tap STAYS attached (isAttached == true, isActivelyStreamingForTap == false).
        //    After 1.2s idle, standalone bridge launches, exhausts bounded retries, and MUST terminate
        //    the recording cleanly instead of hanging in Recording forever!
        activelyStreaming.set(false)
        awaitFinished(recorder, timeoutMs = 10_000L)

        assertTrue("Expected standalone bridge to attempt retries", bridgeHttpCalls.get() >= 5)
        val state = recorder.state.value as? RecordingState.Saved
        assertNotNull("Dead standalone bridge while paused MUST finalize cleanly as Saved(isPartial=true), got ${recorder.state.value}", state)
        assertTrue("Dead standalone bridge MUST mark isPartial == true", state!!.isPartial)
        assertTrue(state.item.isPartial)
        assertFalse("Dead standalone bridge warning must be non-blank", state.warning.isNullOrBlank())
    }

    @Test
    fun hlsFallbackRenewalUsesTheActiveCdnAndNeverRequestsTheFlvPrimary() {
        val root = "https://cdn.example/live/"
        val (room, active) = sampleHlsRoomAndStream(root + "expired.m3u8")
        val backup = StreamLine("other", "备线")
        val flv = active.copy(
            url = root + "primary.flv", format = StreamFormat.FLV,
            headers = mapOf("X-Common" to "value", "X-Source" to "flv")
        )
        val wrong = StreamCandidateUrl(backup, root + "other.m3u8", StreamFormat.HLS)
        fun refresh(n: Int) = flv.copy(candidateUrls = listOf(
            StreamCandidateUrl(flv.currentLine, flv.url, StreamFormat.FLV),
            wrong,
            StreamCandidateUrl(active.currentLine, root + "index.m3u8?v=$n", StreamFormat.HLS,
                mapOf("X-Source" to "hls$n"))
        ))
        val polls = AtomicInteger()
        val failures = AtomicInteger()
        val renewed = AtomicInteger()
        val requests = fakeCallFactory { req ->
            val version = req.url.queryParameter("v")
            val path = req.url.encodedPath
            when {
                path == "/live/expired.m3u8" -> errorResponse(req, 403)
                path == "/live/index.m3u8" && req.header("X-Source") == "hls$version" &&
                    req.header("X-Common") == "value" -> {
                    val first = version == "1"
                    if (first && polls.incrementAndGet() > 1) errorResponse(req, 403) else {
                        val end = if (first) "" else "#EXT-X-ENDLIST"
                        textResponse(req, "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:$version\n" +
                            "#EXTINF:1.0,\nseg$version.ts\n$end\n")
                    }
                }
                path == "/live/seg1.ts" -> binaryResponse(req, "FIRST|".toByteArray())
                path == "/live/seg2.ts" -> binaryResponse(req, "NEXT".toByteArray())
                else -> {
                    failures.incrementAndGet()
                    errorResponse(req, 404)
                }
            }
        }
        var file: File? = null
        val recorder = LiveStreamRecorder(requests, createTempSinkFactory { file = it })
        recorder.startRecording(room, active, streamRenewer = { refresh(renewed.incrementAndGet()) })
        awaitFinished(recorder, timeoutMs = 6_000L)
        assertEquals(0, failures.get())
        assertEquals(2, renewed.get())
        assertEquals("FIRST|NEXT", file!!.readText())
        assertTrue(recorder.state.value is RecordingState.Saved)

        assertNull(LiveStreamRecorder.hlsRecordingRoute(active, flv))
        val external = wrong.copy(hasExternalDemuxedAudio = true)
        val fallback = LiveStreamRecorder.hlsRecordingRoute(active, flv.copy(candidateUrls = listOf(external)))!!
        assertEquals(backup, fallback.currentLine)
        assertEquals(StreamFormat.HLS, fallback.format)
        assertTrue(fallback.hasExternalDemuxedAudio)
    }

    @Test
    fun round6_finding2A_sameResourceProactiveAndErrorRecoveryRenewalsPreserveStagedPartWithoutDuplicatingHead() {
        val poll1Part0 = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init.mp4"
            #EXT-X-PART:DURATION=1.0,URI="seg100.p0.m4s",INDEPENDENT=YES
        """.trimIndent()
        val poll2Full = """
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

        // Subcase A: Proactive renewal on SAME playlist resource (token=old -> token=new)
        val proactiveRenewCount = AtomicInteger(0)
        val proactiveCallFactory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/live/index.m3u8" -> {
                    val tok = req.url.queryParameter("token")
                    if (tok == "old") textResponse(req, poll1Part0) else textResponse(req, poll2Full)
                }
                "/live/init.mp4" -> binaryResponse(req, "INIT|".toByteArray())
                "/live/seg100.p0.m4s" -> binaryResponse(req, "HEAD|".toByteArray())
                "/live/seg100.m4s" -> binaryResponse(req, "HEAD|TAIL|".toByteArray())
                "/live/seg101.m4s" -> binaryResponse(req, "NEXT".toByteArray())
                else -> errorResponse(req, 404)
            }
        }
        var proactiveFile: File? = null
        val proactiveRec = LiveStreamRecorder(proactiveCallFactory, createTempSinkFactory { proactiveFile = it }).apply {
            minProactiveHlsRenewIntervalMs = 0L
            proactiveHlsRenewLeadMs = 35_000L
        }
        val (room, baseStream) = sampleHlsRoomAndStream("https://cdn-same.example/live/index.m3u8?token=old")
        val nowSec = System.currentTimeMillis() / 1000L
        val proactiveInitial = baseStream.copy(expiresAtEpochSec = nowSec + 30L)
        val proactiveRenewed = baseStream.copy(
            url = "https://cdn-same.example/live/index.m3u8?token=new",
            expiresAtEpochSec = nowSec + 600L
        )

        proactiveRec.startRecording(room, proactiveInitial, streamRenewer = {
            if (proactiveRenewCount.incrementAndGet() == 1) proactiveRenewed else null
        })
        awaitFinished(proactiveRec, timeoutMs = 5_000L)

        assertEquals(1, proactiveRenewCount.get())
        val proactiveState = proactiveRec.state.value as? RecordingState.Saved
        assertNotNull("Expected Saved after proactive same-resource renewal, got ${proactiveRec.state.value}", proactiveState)
        assertEquals(
            "Proactive same-resource renewal MUST supersede staged 100.0 with full 100 without duplicating HEAD",
            "INIT|HEAD|TAIL|NEXT",
            proactiveFile!!.readText()
        )
        assertFalse("Same-resource proactive renewal MUST save cleanly with isPartial == false", proactiveState!!.isPartial)

        // Subcase B: Error-recovery renewal (HTTP 403 -> renewer returns SAME playlist resource with refreshed token)
        val errPollsOld = AtomicInteger(0)
        val errRenewCount = AtomicInteger(0)
        val errCallFactory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/live/index.m3u8" -> {
                    val tok = req.url.queryParameter("token")
                    if (tok == "old") {
                        if (errPollsOld.incrementAndGet() == 1) textResponse(req, poll1Part0) else errorResponse(req, 403)
                    } else {
                        textResponse(req, poll2Full)
                    }
                }
                "/live/init.mp4" -> binaryResponse(req, "INIT|".toByteArray())
                "/live/seg100.p0.m4s" -> binaryResponse(req, "HEAD|".toByteArray())
                "/live/seg100.m4s" -> binaryResponse(req, "HEAD|TAIL|".toByteArray())
                "/live/seg101.m4s" -> binaryResponse(req, "NEXT".toByteArray())
                else -> errorResponse(req, 404)
            }
        }
        var errFile: File? = null
        val errRec = LiveStreamRecorder(errCallFactory, createTempSinkFactory { errFile = it })
        errRec.startRecording(room, baseStream, streamRenewer = {
            if (errRenewCount.incrementAndGet() == 1) {
                baseStream.copy(url = "https://cdn-same.example/live/index.m3u8?token=new")
            } else {
                null
            }
        })
        awaitFinished(errRec, timeoutMs = 5_000L)

        assertEquals(1, errRenewCount.get())
        val errState = errRec.state.value as? RecordingState.Saved
        assertNotNull("Expected Saved after error-recovery same-resource renewal, got ${errRec.state.value}", errState)
        assertEquals(
            "Error-recovery same-resource renewal MUST supersede staged 100.0 with full 100 without duplicating HEAD",
            "INIT|HEAD|TAIL|NEXT",
            errFile!!.readText()
        )
        assertFalse("Same-resource error-recovery renewal MUST save cleanly with isPartial == false", errState!!.isPartial)
    }

    @Test
    fun round6_finding2B_intraGenerationLateRenditionASegmentNeverRevertsScopeOrFlushesRenditionBStagedPart() {
        // Exact Codex Repro 2B:
        // Within the SAME sourceGeneration = 1L:
        // 1. Playlist A (1080p.m3u8, revision 1) loads -> segment A opens (capturing rendition A's scope & revision 1).
        // 2. Hub loads Playlist B (720p.m3u8, same generation 1, revision 2) -> B's init map + part 200.0 stage under B.
        // 3. Segment A finishes late and hits clean EOF!
        // Assert: Segment A is dropped by revision guard, does NOT revert scope to A or flush B's staged part 200.0,
        // and B's full 200 + 201 commit cleanly as INIT_B|B_HEAD|B_TAIL|B_NEXT with isPartial == false!
        val hub = HlsStreamTapHub()
        val baseUrl = "https://cdn-r6-2b.example/live"
        val playlistA = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init_a.mp4"
            #EXTINF:2.0,
            seg_a_100.m4s
        """.trimIndent()
        val playlistBPart = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:200
            #EXT-X-MAP:URI="init_b.mp4"
            #EXT-X-PART:DURATION=1.0,URI="seg_b_200.p0.m4s",INDEPENDENT=YES
        """.trimIndent()
        val playlistBFull = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:200
            #EXT-X-MAP:URI="init_b.mp4"
            #EXTINF:2.0,
            seg_b_200.m4s
            #EXTINF:2.0,
            seg_b_201.m4s
        """.trimIndent()

        var activePlaylistB = playlistBPart
        val resources = mapOf(
            "$baseUrl/1080p.m3u8" to playlistA.toByteArray(),
            "$baseUrl/init_a.mp4" to "INIT_A|".toByteArray(),
            "$baseUrl/seg_a_100.m4s" to "STALE_A_100|".toByteArray(),
            "$baseUrl/init_b.mp4" to "INIT_B|".toByteArray(),
            "$baseUrl/seg_b_200.p0.m4s" to "B_HEAD|".toByteArray(),
            "$baseUrl/seg_b_200.m4s" to "B_HEAD|B_TAIL|".toByteArray(),
            "$baseUrl/seg_b_201.m4s" to "B_NEXT".toByteArray()
        )
        val dynamicFactory = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var url: String = ""
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String get() = url
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    url = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    pos = 0
                    data = if (url == "$baseUrl/720p.m3u8") {
                        activePlaylistB.toByteArray()
                    } else {
                        resources[url] ?: throw IOException("404: $url")
                    }
                    return data.size.toLong()
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val n = minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, n)
                    pos += n
                    return n
                }
                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                }
            }
        }

        val teeFactory = TeeingHlsDataSource.Factory(dynamicFactory, hub, sourceGeneration = 1L)
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/1080p.m3u8")
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/init_a.mp4")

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
        val (room, stream) = sampleHlsRoomAndStream("$baseUrl/1080p.m3u8")
        recorder.startRecording(room, stream)

        // 1. Open segment A under rendition A (revision 1), read first 4 bytes, leave open!
        val segADs = teeFactory.createDataSource()
        segADs.open(buildPureJvmDataSpec("$baseUrl/seg_a_100.m4s"))
        val scratch = ByteArray(64)
        assertTrue(segADs.read(scratch, 0, 4) > 0)

        // 2. Within SAME generation 1L, Hub loads rendition B (revision 2) + B's init map + stages B's part 200.0
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/720p.m3u8")
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/init_b.mp4")
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg_b_200.p0.m4s")
        Thread.sleep(80L)
        assertEquals("Rendition B part 200.0 should remain staged before full 200", 0L, recorder.activeBytesWritten)

        // 3. Now segment A finishes reading late and reaches clean EOF!
        while (segADs.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {
            // drain remainder of stale rendition A segment
        }
        segADs.close()
        Thread.sleep(80L)
        assertEquals(
            "Late rendition A segment MUST NOT revert scope back to A or flush B's staged part 200.0",
            0L,
            recorder.activeBytesWritten
        )

        // 4. Rendition B publishes full 200 + 201 -> cleanly supersedes staged 200.0!
        activePlaylistB = playlistBFull
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/720p.m3u8")
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg_b_200.m4s")
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg_b_201.m4s")

        val expected = "INIT_B|B_HEAD|B_TAIL|B_NEXT"
        awaitCondition(timeoutMs = 2_500L) { recorder.activeBytesWritten >= expected.length.toLong() }
        val stopId = recorder.prepareStop()
        val saved = recorder.stopRecording(stopId)
        assertNotNull(saved)
        assertEquals(expected, writtenFile!!.readText())
        assertFalse("Clean rendition B recording after dropped stale rendition A segment must have isPartial == false", saved!!.isPartial)
    }

    @Test
    fun round6_finding6_zeroByteEofOnMediaAndInitMapUsesKeyedRecoveryAndClearsOnRetry() {
        val baseUrl = "https://cdn-r6-f6.example/live"
        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:1.0,
            seg100.m4s
            #EXTINF:1.0,
            seg101.m4s
        """.trimIndent()

        // Subcase A: Init map (Content-Length: 5) and seg100 (Content-Length: 5) BOTH return 0-byte EOF first,
        // then retry cleanly with full bytes -> keyed pending gaps cleared -> Saved(isPartial = false)!
        val hubA = HlsStreamTapHub()
        val initAttempts = AtomicInteger(0)
        val seg100Attempts = AtomicInteger(0)
        val retryHttpFactory = DataSource.Factory {
            object : HttpDataSource, ResolvedUrlProvider {
                private var url: String = ""
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                private var headers: Map<String, List<String>> = emptyMap()
                override val resolvedUrl: String get() = url
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun getResponseCode(): Int = 200
                override fun getResponseHeaders(): Map<String, List<String>> = headers
                override fun setRequestProperty(name: String, value: String) = Unit
                override fun clearRequestProperty(name: String) = Unit
                override fun clearAllRequestProperties() = Unit

                override fun open(dataSpec: DataSpec): Long {
                    url = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    pos = 0
                    return when (url) {
                        "$baseUrl/index.m3u8" -> {
                            data = playlist.toByteArray()
                            headers = mapOf("Content-Type" to listOf("application/vnd.apple.mpegurl"))
                            data.size.toLong()
                        }
                        "$baseUrl/init.mp4" -> {
                            if (initAttempts.incrementAndGet() == 1) {
                                data = ByteArray(0)
                                headers = mapOf("Content-Length" to listOf("50"))
                                50L
                            } else {
                                data = "INIT|".toByteArray()
                                headers = mapOf("Content-Length" to listOf("${data.size}"))
                                data.size.toLong()
                            }
                        }
                        "$baseUrl/seg100.m4s" -> {
                            if (seg100Attempts.incrementAndGet() == 1) {
                                data = ByteArray(0)
                                headers = mapOf("Content-Length" to listOf("100"))
                                100L
                            } else {
                                data = "S100|".toByteArray()
                                headers = mapOf("Content-Length" to listOf("${data.size}"))
                                data.size.toLong()
                            }
                        }
                        "$baseUrl/seg101.m4s" -> {
                            data = "S101".toByteArray()
                            headers = mapOf("Content-Length" to listOf("${data.size}"))
                            data.size.toLong()
                        }
                        else -> throw IOException("404: $url")
                    }
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val n = minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, n)
                    pos += n
                    return n
                }

                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                }
            }
        }

        val teeA = TeeingHlsDataSource.Factory(retryHttpFactory, hubA, sourceGeneration = 1L)
        simulatePlayerReadToEof(teeA.createDataSource(), "$baseUrl/index.m3u8")

        val providerA = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hubA.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hubA.detachListener(listener) }, boot)
            }
        }

        var fileA: File? = null
        val recA = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { fileA = it },
            tapProvider = providerA
        )
        val (room, stream) = sampleHlsRoomAndStream("$baseUrl/index.m3u8")
        recA.startRecording(room, stream)

        // Attempt 1 on init.mp4 (0-byte EOF with Content-Length: 50) -> keyed drop!
        simulatePlayerReadToEof(teeA.createDataSource(), "$baseUrl/init.mp4")
        // Attempt 2 on init.mp4 succeeds -> clears init gap!
        simulatePlayerReadToEof(teeA.createDataSource(), "$baseUrl/init.mp4")
        // Attempt 1 on seg100.m4s (0-byte EOF with Content-Length: 100) -> keyed drop!
        simulatePlayerReadToEof(teeA.createDataSource(), "$baseUrl/seg100.m4s")
        // Attempt 2 on seg100.m4s succeeds -> clears seg100 gap!
        simulatePlayerReadToEof(teeA.createDataSource(), "$baseUrl/seg100.m4s")
        simulatePlayerReadToEof(teeA.createDataSource(), "$baseUrl/seg101.m4s")

        val expectedA = "INIT|S100|S101"
        awaitCondition(timeoutMs = 2_500L) { recA.activeBytesWritten >= expectedA.length.toLong() }
        val stopA = recA.prepareStop()
        val savedA = recA.stopRecording(stopA)
        assertNotNull(savedA)
        assertEquals(expectedA, fileA!!.readText())
        assertFalse(
            "Recovered 0-byte EOF on init map and media segment MUST clear pending gaps and save with isPartial == false",
            savedA!!.isPartial
        )

        // Subcase B: Init map returns 0-byte EOF (Content-Length: 50) and is NEVER recovered -> Failed (0 media)!
        initAttempts.set(0)
        val hubB = HlsStreamTapHub()
        val teeB = TeeingHlsDataSource.Factory(retryHttpFactory, hubB, sourceGeneration = 1L)
        simulatePlayerReadToEof(teeB.createDataSource(), "$baseUrl/index.m3u8")
        val providerB = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hubB.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hubB.detachListener(listener) }, boot)
            }
        }
        val recB = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory {},
            tapProvider = providerB
        )
        recB.startRecording(room, stream)
        simulatePlayerReadToEof(teeB.createDataSource(), "$baseUrl/init.mp4")
        Thread.sleep(100L)
        val stopB = recB.prepareStop()
        val savedB = recB.stopRecording(stopB)
        assertNull(savedB)
        assertTrue(
            "Unrecovered 0-byte EOF on init map with 0 media written MUST emit Failed, got ${recB.state.value}",
            recB.state.value is RecordingState.Failed
        )
    }

    // =========================================================================
    // Round 7 Audit Regression Tests (Codex Round 6 Findings #1, #2, #6A, #6B)
    // =========================================================================

    @Test
    fun round7_finding1_slowDiskWriteFromOldFlvAttemptDoesNotResetNewAttemptFailureBudget() {
        // Exact Codex Repro #1:
        // Standalone FLV bridge attempt A sends valid FLV media tags and hits EOF, while the disk sink
        // takes 450ms (> 250ms SyncBarrier wait) to commit attempt A's queued media. Attempt B opens
        // BEFORE attempt A's write finishes and returns ONLY a 13-byte FLV header (holding open long
        // enough for attempt A's delayed write to land on disk during attempt B!) + EOF.
        // Assert: Attempt A's delayed write increments attempt A's own counter, does NOT reset attempt B's
        // renewFailures, bridge exhausts budget in exactly 5 attempts (4 renews) and emits Saved(isPartial=true, warning!=null)!
        val header13 = ByteBuffer.allocate(13).apply {
            put('F'.code.toByte())
            put('L'.code.toByte())
            put('V'.code.toByte())
            put(1)
            put(5)
            putInt(9)
            putInt(0)
        }.array()
        val videoSeqRaw = ByteArray(11 + 4 + 4).apply {
            this[0] = FlvConstants.TAG_VIDEO.toByte()
            this[3] = 4
            this[11] = 0x17
            this[12] = 0x00
            this[13] = 0x01
            this[14] = 0x64
            this[18] = 15
        }
        val audioSeqRaw = ByteArray(11 + 4 + 4).apply {
            this[0] = FlvConstants.TAG_AUDIO.toByte()
            this[3] = 4
            this[11] = 0xAF.toByte()
            this[12] = 0x00
            this[13] = 0x12
            this[14] = 0x10
            this[18] = 15
        }
        val tapKeyRaw = ByteArray(11 + 6 + 4).apply {
            this[0] = FlvConstants.TAG_VIDEO.toByte()
            this[3] = 6
            this[5] = 0x03
            this[6] = 0xE8.toByte() // 1000ms
            this[11] = 0x17
            this[12] = 0x01
            this[16] = 0x65
            this[20] = 17
        }
        val bridgeKeyRaw = ByteArray(11 + 6 + 4).apply {
            this[0] = FlvConstants.TAG_VIDEO.toByte()
            this[3] = 6
            this[5] = 0x0B
            this[6] = 0xB8.toByte() // 3000ms
            this[11] = 0x17
            this[12] = 0x01
            this[16] = 0x65
            this[20] = 17
        }
        val attemptAMediaBytes = ByteArrayOutputStream().apply {
            write(header13)
            write(videoSeqRaw)
            write(audioSeqRaw)
            write(bridgeKeyRaw)
        }.toByteArray()

        val bootstrap = FlvTapBootstrap(
            sourceGeneration = 1L,
            flvHeaderBytes = header13,
            scriptTagRaw = null,
            videoSeqHeaderTagRaw = videoSeqRaw,
            audioSeqHeaderTagRaw = audioSeqRaw,
            hasVideoTrack = true,
            hasAudioTrack = true
        )

        val activelyStreaming = AtomicBoolean(true)
        val listenerRef = AtomicReference<FlvStreamTapListener?>(null)
        val tapProvider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean =
                activelyStreaming.get()

            override fun attachFlvTap(
                room: LiveRoom,
                stream: PlayableStream,
                listener: FlvStreamTapListener
            ): FlvTapAttachment {
                listenerRef.set(listener)
                return FlvTapAttachment(SimpleSubscription { listenerRef.compareAndSet(listener, null) }, bootstrap)
            }

            override fun attachHlsTap(
                room: LiveRoom,
                stream: PlayableStream,
                listener: HlsStreamTapListener
            ): HlsTapAttachment? = null
        }

        // Slow sink: delay the FIRST write after standalone bridge starts (attempt A's media tag) by 450ms > 250ms barrier!
        val delayNextSinkWrite = AtomicBoolean(false)
        val slowWriteFinished = CountDownLatch(1)
        val slowSinkFactory = RecordingOutputSinkFactory { fileName, _ ->
            val file = File(tempFolder.root, fileName)
            val fos = FileOutputStream(file)
            val delayedOut = object : OutputStream() {
                override fun write(b: Int) {
                    maybeDelay()
                    fos.write(b)
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    maybeDelay()
                    fos.write(b, off, len)
                }

                override fun flush() {
                    fos.flush()
                }

                override fun close() {
                    fos.close()
                }

                private fun maybeDelay() {
                    if (delayNextSinkWrite.compareAndSet(true, false)) {
                        try {
                            Thread.sleep(450L)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                        } finally {
                            slowWriteFinished.countDown()
                        }
                    }
                }
            }
            object : RecordingOutputSink {
                override val fileName: String = fileName
                override val uriString: String = file.toURI().toString()
                override val filePath: String = file.absolutePath
                override val outputStream: OutputStream = delayedOut
                override fun finalizeSink(sizeBytes: Long, durationSec: Long) {
                    delayedOut.flush()
                    delayedOut.close()
                }
                override fun discardSink() {
                    try {
                        delayedOut.close()
                    } catch (_: Throwable) {
                    }
                    file.delete()
                }
            }
        }

        val httpAttempts = AtomicInteger(0)
        val renewCalls = AtomicInteger(0)
        val callFactory = fakeCallFactory { req ->
            val attempt = httpAttempts.incrementAndGet()
            when (attempt) {
                1 -> {
                    // Attempt A: deliver valid FLV media + EOF; sink delays writing this tag by 450ms (> 250ms barrier)
                    delayNextSinkWrite.set(true)
                    binaryResponse(req, attemptAMediaBytes)
                }
                2 -> {
                    // Attempt B: returns ONLY a 13-byte FLV header, waits for Attempt A's slow disk write
                    // to finish DURING Attempt B, then sends EOF!
                    var pos = 0
                    val headerOnlyThenWaitStream = object : InputStream() {
                        override fun read(): Int {
                            val buf = ByteArray(1)
                            val n = read(buf, 0, 1)
                            return if (n <= 0) -1 else (buf[0].toInt() and 0xFF)
                        }

                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            if (pos < header13.size) {
                                val n = minOf(len, header13.size - pos)
                                System.arraycopy(header13, pos, b, off, n)
                                pos += n
                                return n
                            }
                            // Wait for Attempt A's delayed disk write to land while Attempt B is active!
                            slowWriteFinished.await(2, TimeUnit.SECONDS)
                            return -1
                        }
                    }
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(headerOnlyThenWaitStream.source().buffer().asResponseBody("video/x-flv".toMediaType(), -1L))
                        .build()
                }
                else -> {
                    // Remaining attempts: bare 13-byte FLV header + immediate EOF
                    binaryResponse(req, header13)
                }
            }
        }

        val flvRoom = LiveRoom(
            platform = Platform.DOUYU,
            roomId = "flv_r7_1",
            title = "FLV Slow Disk Per-Attempt Budget",
            streamerName = "Tester",
            status = LiveStatus.LIVE
        )
        val q = StreamQuality("0", "原画")
        val l = StreamLine("ws", "主线路")
        val flvStream = PlayableStream(
            platform = Platform.DOUYU,
            roomId = "flv_r7_1",
            realRoomId = "flv_r7_1",
            qualities = listOf(q),
            lines = listOf(l),
            currentQuality = q,
            currentLine = l,
            url = "https://edge.example.com/live/flv_r7_1.flv",
            format = StreamFormat.FLV
        )

        val recorder = LiveStreamRecorder(
            callFactory = callFactory,
            sinkFactory = slowSinkFactory,
            tapProvider = tapProvider
        )
        recorder.startRecording(
            room = flvRoom,
            stream = flvStream,
            streamRenewer = {
                val n = renewCalls.incrementAndGet()
                flvStream.copy(url = "https://edge.example.com/live/flv_r7_1_r$n.flv")
            }
        )

        val listener = listenerRef.get()!!
        listener.onFlvTag(1L, tapKeyRaw, FlvConstants.TAG_VIDEO, 1_000L, 1_000L, isKeyframe = true, isSequenceHeader = false)
        awaitCondition(timeoutMs = 2_000L) { recorder.activeBytesWritten > 30L }

        // Pause playback so standalone FLV bridge activates after FLV_PAUSE_FALLBACK_IDLE_MS
        activelyStreaming.set(false)
        awaitFinished(recorder, timeoutMs = 12_000L)

        assertTrue("Attempt A's delayed write must have completed during test", slowWriteFinished.count == 0L)
        assertEquals(
            "Attempt A's delayed disk write MUST NOT reset Attempt B's renewFailures (must exhaust in exactly 5 attempts, not 6+)",
            5,
            httpAttempts.get()
        )
        assertEquals(4, renewCalls.get())
        val state = recorder.state.value as? RecordingState.Saved
        assertNotNull("Expected Saved(isPartial=true), got ${recorder.state.value}", state)
        assertTrue("Exhausted FLV bridge MUST emit Saved(isPartial = true)", state!!.isPartial)
        assertTrue(state.item.isPartial)
        assertFalse("Partial warning must be non-blank", state.warning.isNullOrBlank())
    }

    @Test
    fun round7_finding2_staleLateRenditionAPlaylistRefreshDoesNotSupersedeRenditionBOrDropBMedia() {
        // Exact Codex Repro #2 (end-to-end recorder test):
        // Rendition A is active -> open A's playlist refresh -> Rendition B loads & completes ->
        // A's stale refresh completes -> Hub stays on B, does NOT switch back to A, and B's subsequent
        // media segments record cleanly with Saved(isPartial = false)!
        val hub = HlsStreamTapHub()
        val baseUrl = "https://cdn-r7-f2-rec.example/live"
        val playlistA = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init_a.mp4"
            #EXTINF:2.0,
            seg_a_100.m4s
        """.trimIndent()
        val playlistAStaleRefresh = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:101
            #EXT-X-MAP:URI="init_a.mp4"
            #EXTINF:2.0,
            seg_a_101.m4s
        """.trimIndent()
        val playlistB = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:200
            #EXT-X-MAP:URI="init_b.mp4"
            #EXTINF:2.0,
            seg_b_200.m4s
            #EXTINF:2.0,
            seg_b_201.m4s
            #EXTINF:2.0,
            seg_b_202.m4s
        """.trimIndent()

        var activeA = playlistA
        val resources = mapOf(
            "$baseUrl/init_a.mp4" to "INIT_A|".toByteArray(),
            "$baseUrl/seg_a_100.m4s" to "A100|".toByteArray(),
            "$baseUrl/720p.m3u8" to playlistB.toByteArray(),
            "$baseUrl/init_b.mp4" to "INIT_B|".toByteArray(),
            "$baseUrl/seg_b_200.m4s" to "B200|".toByteArray(),
            "$baseUrl/seg_b_201.m4s" to "B201|".toByteArray(),
            "$baseUrl/seg_b_202.m4s" to "B202".toByteArray()
        )
        val dynamicFactory = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var url: String = ""
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String get() = url
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    url = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    pos = 0
                    data = if (url == "$baseUrl/1080p.m3u8") {
                        activeA.toByteArray()
                    } else {
                        resources[url] ?: throw IOException("404: $url")
                    }
                    return data.size.toLong()
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val n = minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, n)
                    pos += n
                    return n
                }
                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                }
            }
        }

        val teeFactory = TeeingHlsDataSource.Factory(dynamicFactory, hub, sourceGeneration = 1L)
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/1080p.m3u8")
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/init_a.mp4")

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
        val (room, stream) = sampleHlsRoomAndStream("$baseUrl/1080p.m3u8")
        recorder.startRecording(room, stream)

        // 1. Open stale Rendition A playlist refresh (capturing revA), read first bytes, keep open
        activeA = playlistAStaleRefresh
        val staleRefreshDs = teeFactory.createDataSource()
        staleRefreshDs.open(buildPureJvmDataSpec("$baseUrl/1080p.m3u8"))
        val scratch = ByteArray(64)
        assertTrue(staleRefreshDs.read(scratch, 0, 8) > 0)

        // 2. Rendition B loads & becomes active (revB), init_b + seg_b_200 arrive
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/720p.m3u8")
        val revB = hub.currentSourceScopeRevision
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/init_b.mp4")
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg_b_200.m4s")

        // 3. Stale Rendition A refresh finishes reading to EOF!
        while (staleRefreshDs.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {
            // drain stale refresh
        }
        staleRefreshDs.close()

        assertTrue("Hub MUST remain on Rendition B", hub.currentSourceScopeKey.endsWith("720p.m3u8"))
        assertEquals("Hub MUST NOT bump revision on stale A refresh", revB, hub.currentSourceScopeRevision)

        // 4. Subsequent Rendition B segments MUST NOT be dropped and MUST commit cleanly!
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg_b_201.m4s")
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg_b_202.m4s")

        val expected = "INIT_B|B200|B201|B202"
        awaitCondition(timeoutMs = 2_500L) { recorder.activeBytesWritten >= expected.length.toLong() }
        val stopId = recorder.prepareStop()
        val saved = recorder.stopRecording(stopId)
        assertNotNull(saved)
        assertEquals(expected, writtenFile!!.readText())
        assertFalse("Rendition B recording after ignored stale Rendition A refresh MUST save with isPartial == false", saved!!.isPartial)
    }

    @Test
    fun round7_finding6A_staleRenditionADropCarriesScopeRevisionAndDoesNotMarkRenditionBPartial() {
        // Exact Codex Repro 6A:
        // Rendition B (rev 2) takes over, then a late drop event carrying rendition A's sourceScopeRevision (rev 1)
        // arrives on HlsTapEventQueue -> HlsTapEventQueue preserves sourceScopeRevision = 1 -> LiveStreamRecorder
        // ignores the stale rendition A drop and saves Rendition B with isPartial == false!
        val listenerRef = AtomicReference<HlsStreamTapListener?>(null)
        val boot = HlsTapBootstrap(
            sourceGeneration = 1L,
            playlistKnown = true,
            usesFmp4InitMap = false,
            hasIncompatibleExternalAudio = false,
            initMapCacheKey = null,
            initMapUrl = null,
            initMapByteRange = null,
            initMapBytes = null,
            sourceScopeKey = "gen:1:https://cdn.example/a.m3u8",
            sourceScopeRevision = 1L
        )
        val provider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                listenerRef.set(listener)
                return HlsTapAttachment(SimpleSubscription { listenerRef.compareAndSet(listener, null) }, boot)
            }
        }

        var writtenFile: File? = null
        val recorder = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { writtenFile = it },
            tapProvider = provider
        )
        val (room, stream) = sampleHlsRoomAndStream("https://cdn.example/a.m3u8")
        recorder.startRecording(room, stream)

        val listener = listenerRef.get()!!
        // Switch to Rendition B (rev 2) and emit B's segment
        listener.onSourceScopeChanged(1L, "gen:1:https://cdn.example/b.m3u8", sourceScopeRevision = 2L)
        val segBBytes = "SEG_B_200".toByteArray()
        listener.onMediaSegment(
            HlsTappedSegment(
                sourceGeneration = 1L,
                url = "https://cdn.example/b_200.ts",
                byteRange = null,
                sequenceNumber = 200L,
                partIndex = null,
                usesFmp4InitMap = false,
                initMapCacheKey = null,
                initMapUrl = null,
                initMapByteRange = null,
                chunks = listOf(segBBytes),
                chunkLengths = intArrayOf(segBBytes.size),
                totalBytes = segBBytes.size,
                sourceScopeKey = "gen:1:https://cdn.example/b.m3u8",
                sourceScopeRevision = 2L
            )
        )
        // Late drop from Rendition A (rev 1 < rev 2) arrives on listener!
        listener.onMediaSegmentDropped(
            sourceGeneration = 1L,
            reason = "stale rendition A drop",
            sourceScopeRevision = 1L
        )

        awaitCondition(timeoutMs = 2_500L) { recorder.activeBytesWritten >= segBBytes.size.toLong() }
        Thread.sleep(80L)
        val stopId = recorder.prepareStop()
        val saved = recorder.stopRecording(stopId)
        assertNotNull(saved)
        assertEquals("SEG_B_200", writtenFile!!.readText())
        assertFalse(
            "Stale Rendition A drop (rev 1) arriving on Rendition B (rev 2) MUST be ignored and save cleanly (isPartial == false)",
            saved!!.isPartial
        )
    }

    @Test
    fun round7_finding6B_delegateOpenIoExceptionOnRegisteredSegmentAndInitMapTracksKeyedGapAndClearsOnRetry() {
        // Exact Codex Repro 6B:
        // Registered media segment & registered init map fail inside delegate.open(dataSpec) with IOException (HTTP 503):
        // - Subcase A: Player skips seg101 after open() IOException -> Saved(isPartial = true, warning != null)!
        // - Subcase B: Player retries both init.mp4 and seg101 after open() IOException -> gaps clear -> Saved(isPartial = false)!
        val baseUrl = "https://cdn-r7-f6b.example/live"
        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:1.0,
            seg100.m4s
            #EXTINF:1.0,
            seg101.m4s
            #EXTINF:1.0,
            seg102.m4s
        """.trimIndent()

        val initAttempts = AtomicInteger(0)
        val seg101Attempts = AtomicInteger(0)
        val failInitOnFirstOpen = AtomicBoolean(false)

        val openFailFactory = DataSource.Factory {
            object : HttpDataSource, ResolvedUrlProvider {
                private var url: String = ""
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                private var headers: Map<String, List<String>> = emptyMap()
                override val resolvedUrl: String get() = url
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun getResponseCode(): Int = 200
                override fun getResponseHeaders(): Map<String, List<String>> = headers
                override fun setRequestProperty(name: String, value: String) = Unit
                override fun clearRequestProperty(name: String) = Unit
                override fun clearAllRequestProperties() = Unit

                override fun open(dataSpec: DataSpec): Long {
                    url = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    pos = 0
                    when (url) {
                        "$baseUrl/index.m3u8" -> {
                            data = playlist.toByteArray()
                            headers = mapOf("Content-Type" to listOf("application/vnd.apple.mpegurl"))
                        }
                        "$baseUrl/init.mp4" -> {
                            val n = initAttempts.incrementAndGet()
                            if (failInitOnFirstOpen.get() && n == 1) {
                                throw IOException("HTTP 503 on init.mp4 open")
                            }
                            data = "INIT|".toByteArray()
                            headers = mapOf("Content-Length" to listOf("${data.size}"))
                        }
                        "$baseUrl/seg100.m4s" -> {
                            data = "S100|".toByteArray()
                            headers = mapOf("Content-Length" to listOf("${data.size}"))
                        }
                        "$baseUrl/seg101.m4s" -> {
                            if (seg101Attempts.incrementAndGet() == 1) {
                                throw IOException("HTTP 503 on seg101.m4s open")
                            }
                            data = "S101|".toByteArray()
                            headers = mapOf("Content-Length" to listOf("${data.size}"))
                        }
                        "$baseUrl/seg102.m4s" -> {
                            data = "S102".toByteArray()
                            headers = mapOf("Content-Length" to listOf("${data.size}"))
                        }
                        else -> throw IOException("404: $url")
                    }
                    return data.size.toLong()
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val n = minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, n)
                    pos += n
                    return n
                }

                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                }
            }
        }

        val (room, stream) = sampleHlsRoomAndStream("$baseUrl/index.m3u8")

        // Subcase A: seg101 fails in delegate.open() with HTTP 503 and player skips directly to seg102 -> Saved(isPartial = true)!
        val hubA = HlsStreamTapHub()
        val teeA = TeeingHlsDataSource.Factory(openFailFactory, hubA, sourceGeneration = 1L)
        simulatePlayerReadToEof(teeA.createDataSource(), "$baseUrl/index.m3u8")
        val providerA = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hubA.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hubA.detachListener(listener) }, boot)
            }
        }
        var fileA: File? = null
        val recA = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { fileA = it },
            tapProvider = providerA
        )
        recA.startRecording(room, stream)

        simulatePlayerReadToEof(teeA.createDataSource(), "$baseUrl/init.mp4")
        simulatePlayerReadToEof(teeA.createDataSource(), "$baseUrl/seg100.m4s")
        try {
            simulatePlayerReadToEof(teeA.createDataSource(), "$baseUrl/seg101.m4s")
            fail("Expected IOException on seg101 open")
        } catch (_: IOException) {
            // expected
        }
        // Player skips seg101 and advances to seg102
        simulatePlayerReadToEof(teeA.createDataSource(), "$baseUrl/seg102.m4s")

        val expectedA = "INIT|S100|S102"
        awaitCondition(timeoutMs = 2_500L) { recA.activeBytesWritten >= expectedA.length.toLong() }
        val stopA = recA.prepareStop()
        val savedA = recA.stopRecording(stopA)
        assertNotNull(savedA)
        assertEquals(expectedA, fileA!!.readText())
        assertTrue("Skipped segment after delegate.open() IOException MUST emit Saved(isPartial = true)", savedA!!.isPartial)
        assertFalse("Partial warning must be non-blank", savedA.warning.isNullOrBlank())

        // Subcase B: Both init.mp4 and seg101 fail in delegate.open() first, then retry cleanly -> Saved(isPartial = false)!
        initAttempts.set(0)
        seg101Attempts.set(0)
        failInitOnFirstOpen.set(true)
        val hubB = HlsStreamTapHub()
        val teeB = TeeingHlsDataSource.Factory(openFailFactory, hubB, sourceGeneration = 1L)
        simulatePlayerReadToEof(teeB.createDataSource(), "$baseUrl/index.m3u8")
        val providerB = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hubB.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hubB.detachListener(listener) }, boot)
            }
        }
        var fileB: File? = null
        val recB = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { fileB = it },
            tapProvider = providerB
        )
        recB.startRecording(room, stream)

        // init.mp4 attempt 1 fails on open -> attempt 2 succeeds
        try {
            simulatePlayerReadToEof(teeB.createDataSource(), "$baseUrl/init.mp4")
            fail("Expected IOException on init.mp4 open attempt 1")
        } catch (_: IOException) {
            // expected
        }
        simulatePlayerReadToEof(teeB.createDataSource(), "$baseUrl/init.mp4")
        simulatePlayerReadToEof(teeB.createDataSource(), "$baseUrl/seg100.m4s")
        // seg101 attempt 1 fails on open -> attempt 2 succeeds
        try {
            simulatePlayerReadToEof(teeB.createDataSource(), "$baseUrl/seg101.m4s")
            fail("Expected IOException on seg101 open attempt 1")
        } catch (_: IOException) {
            // expected
        }
        simulatePlayerReadToEof(teeB.createDataSource(), "$baseUrl/seg101.m4s")
        simulatePlayerReadToEof(teeB.createDataSource(), "$baseUrl/seg102.m4s")

        val expectedB = "INIT|S100|S101|S102"
        awaitCondition(timeoutMs = 2_500L) { recB.activeBytesWritten >= expectedB.length.toLong() }
        val stopB = recB.prepareStop()
        val savedB = recB.stopRecording(stopB)
        assertNotNull(savedB)
        assertEquals(expectedB, fileB!!.readText())
        assertFalse(
            "Retried init.mp4 and seg101 after delegate.open() IOException MUST clear pending keyed gaps (isPartial == false)",
            savedB!!.isPartial
        )
    }

    @Test
    fun round8_finding2_reproA_and_reproB_sharedHlsRecorderRecordsMuxedAndLaterOpenedRenditionCleanly() {
        // Repro A: Master with demuxed A + muxed B -> A opens -> B opens & commits -> late A completes ->
        // recorder MUST stay on shared muxed B tap (zero HTTP fallback!) and save B's segments cleanly.
        val baseUrlA = "https://cdn-r8-rec-a.example.com/live"
        val masterA = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Main",DEFAULT=YES,URI="audio_a.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="aud"
            video_a_demuxed.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            video_b_muxed.m3u8
        """.trimIndent()
        val videoA = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:2.0,\nseg_a_1.ts"
        val audioA = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:2.0,\naud_a_1.aac"
        val videoB = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:10\n#EXTINF:2.0,\nseg_b_10.ts\n#EXTINF:2.0,\nseg_b_11.ts"

        val resourcesA = mapOf(
            "$baseUrlA/master.m3u8" to masterA.toByteArray(),
            "$baseUrlA/video_a_demuxed.m3u8" to videoA.toByteArray(),
            "$baseUrlA/audio_a.m3u8" to audioA.toByteArray(),
            "$baseUrlA/video_b_muxed.m3u8" to videoB.toByteArray(),
            "$baseUrlA/seg_b_10.ts" to "REC_B_10|".toByteArray(),
            "$baseUrlA/seg_b_11.ts" to "REC_B_11".toByteArray()
        )
        val hubA = HlsStreamTapHub()
        val teeFactoryA = TeeingHlsDataSource.Factory(
            delegateFactory = InMemoryHlsDataSourceFactory(resourcesA),
            hub = hubA,
            sourceGeneration = 1L
        )
        val fallbackRequestsA = AtomicInteger(0)
        val providerA = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hubA.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hubA.detachListener(listener) }, boot)
            }
        }
        var fileA: File? = null
        val recA = LiveStreamRecorder(
            callFactory = fakeCallFactory { req ->
                fallbackRequestsA.incrementAndGet()
                errorResponse(req, 500)
            },
            sinkFactory = createTempSinkFactory { fileA = it },
            tapProvider = providerA
        )
        val (roomA, streamA) = sampleHlsRoomAndStream("$baseUrlA/master.m3u8")
        simulatePlayerReadToEof(teeFactoryA.createDataSource(), "$baseUrlA/master.m3u8")
        recA.startRecording(roomA, streamA)

        // Open demuxed A + audio A before muxed B opens
        val lateDemuxA = teeFactoryA.createDataSource()
        lateDemuxA.open(buildPureJvmDataSpec("$baseUrlA/video_a_demuxed.m3u8"))
        val lateAudioA = teeFactoryA.createDataSource()
        lateAudioA.open(buildPureJvmDataSpec("$baseUrlA/audio_a.m3u8"))
        val scratch = ByteArray(64)
        assertTrue(lateDemuxA.read(scratch, 0, 8) > 0)
        assertTrue(lateAudioA.read(scratch, 0, 8) > 0)

        // Muxed B opens and commits
        simulatePlayerReadToEof(teeFactoryA.createDataSource(), "$baseUrlA/video_b_muxed.m3u8")
        // Late demuxed A and audio A finish
        while (lateDemuxA.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        lateDemuxA.close()
        while (lateAudioA.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        lateAudioA.close()

        assertFalse("Late demuxed A must NOT poison hasIncompatibleExternalAudio", hubA.hasIncompatibleExternalAudio)

        // Subsequent B media segments record cleanly through the shared tap!
        simulatePlayerReadToEof(teeFactoryA.createDataSource(), "$baseUrlA/seg_b_10.ts")
        simulatePlayerReadToEof(teeFactoryA.createDataSource(), "$baseUrlA/seg_b_11.ts")
        val expectedA = "REC_B_10|REC_B_11"
        awaitCondition(timeoutMs = 2_500L) { recA.activeBytesWritten >= expectedA.length.toLong() }
        val savedA = recA.stopRecording(recA.prepareStop())
        assertNotNull(savedA)
        assertFalse(savedA!!.isPartial)
        assertEquals(expectedA, fileA!!.readText())
        assertEquals("Recorder must stay on zero-duplicate shared tap with 0 fallback requests", 0, fallbackRequestsA.get())

        // Repro B: Rendition A and Rendition B BOTH open before first playlist commits ->
        // A finishes first, then B finishes second -> B is accepted and B's segments record cleanly!
        val baseUrlB = "https://cdn-r8-rec-b.example.com/live"
        val resA = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:2.0,\nseg_a_1.ts"
        val resB = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:20\n#EXTINF:2.0,\nseg_b_20.ts\n#EXTINF:2.0,\nseg_b_21.ts"
        val resourcesB = mapOf(
            "$baseUrlB/a.m3u8" to resA.toByteArray(),
            "$baseUrlB/b.m3u8" to resB.toByteArray(),
            "$baseUrlB/seg_b_20.ts" to "CONC_B_20|".toByteArray(),
            "$baseUrlB/seg_b_21.ts" to "CONC_B_21".toByteArray()
        )
        val hubB = HlsStreamTapHub()
        val teeFactoryB = TeeingHlsDataSource.Factory(
            delegateFactory = InMemoryHlsDataSourceFactory(resourcesB),
            hub = hubB,
            sourceGeneration = 1L
        )
        val providerB = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hubB.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hubB.detachListener(listener) }, boot)
            }
        }
        var fileB: File? = null
        val recB = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { fileB = it },
            tapProvider = providerB
        )
        val (roomB, streamB) = sampleHlsRoomAndStream("$baseUrlB/b.m3u8")
        recB.startRecording(roomB, streamB)

        val openA = teeFactoryB.createDataSource()
        openA.open(buildPureJvmDataSpec("$baseUrlB/a.m3u8"))
        val openB = teeFactoryB.createDataSource()
        openB.open(buildPureJvmDataSpec("$baseUrlB/b.m3u8"))

        // A completes first, then B completes second -> B MUST win!
        while (openA.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        openA.close()
        while (openB.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        openB.close()

        assertTrue(hubB.currentSourceScopeKey.endsWith("b.m3u8"))
        simulatePlayerReadToEof(teeFactoryB.createDataSource(), "$baseUrlB/seg_b_20.ts")
        simulatePlayerReadToEof(teeFactoryB.createDataSource(), "$baseUrlB/seg_b_21.ts")
        val expectedB = "CONC_B_20|CONC_B_21"
        awaitCondition(timeoutMs = 2_500L) { recB.activeBytesWritten >= expectedB.length.toLong() }
        val savedB = recB.stopRecording(recB.prepareStop())
        assertNotNull(savedB)
        assertFalse(savedB!!.isPartial)
        assertEquals(expectedB, fileB!!.readText())
    }

    @Test
    fun round9_finding2_blockedStaleSegmentInDelegateOpenNeverCorruptsOrDeduplicatesNewRendition() {
        // End-to-end Finding #2 regression:
        // Rendition A writes A99|, then opens piece.ts (seq=100, rev=2) and blocks inside delegate.open().
        // While blocked, Rendition B commits referencing the EXACT SAME piece.ts (seq=500, rev=3) + seg501.ts.
        // Stale A's piece.ts finishes -> MUST NOT corrupt file OR deduplicate real B seq=500!
        val baseUrl = "https://cdn-r9-rec-f2.example.com/live"
        val playlistA = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:99
            #EXTINF:1.0,
            seg99.ts
            #EXTINF:1.0,
            piece.ts
        """.trimIndent()
        val playlistB = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:500
            #EXTINF:1.0,
            piece.ts
            #EXTINF:1.0,
            seg501.ts
        """.trimIndent()

        val staleEnteredOpen = CountDownLatch(1)
        val releaseStaleOpen = CountDownLatch(1)
        val pieceAttempt = AtomicInteger(0)

        val factory = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var url: String = ""
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String get() = url
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    url = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    pos = 0
                    data = when (url) {
                        "$baseUrl/a.m3u8" -> playlistA.toByteArray()
                        "$baseUrl/b.m3u8" -> playlistB.toByteArray()
                        "$baseUrl/seg99.ts" -> "A99|".toByteArray()
                        "$baseUrl/piece.ts" -> {
                            if (pieceAttempt.incrementAndGet() == 1) {
                                staleEnteredOpen.countDown()
                                assertTrue(releaseStaleOpen.await(5, TimeUnit.SECONDS))
                                "STALE_A_100|".toByteArray()
                            } else {
                                "REAL_B_500|".toByteArray()
                            }
                        }
                        "$baseUrl/seg501.ts" -> "REAL_B_501".toByteArray()
                        else -> throw IOException("404: $url")
                    }
                    return data.size.toLong()
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val n = minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, n)
                    pos += n
                    return n
                }
                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                }
            }
        }

        val hub = HlsStreamTapHub()
        val teeFactory = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/a.m3u8")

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
        val (room, stream) = sampleHlsRoomAndStream("$baseUrl/a.m3u8")
        recorder.startRecording(room, stream)

        // 1. Write A99|
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg99.ts")
        awaitCondition(timeoutMs = 2_000L) { recorder.activeBytesWritten >= "A99|".length.toLong() }

        // 2. Start stale A piece.ts (seq=100) and block inside delegate.open()
        val staleThread = Thread {
            simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/piece.ts")
        }
        staleThread.start()
        assertTrue(staleEnteredOpen.await(3, TimeUnit.SECONDS))

        // 3. Rendition B commits referencing the exact same piece.ts (seq=500)
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/b.m3u8")

        // 4. Release stale A piece.ts and read to EOF -> MUST be ignored!
        releaseStaleOpen.countDown()
        staleThread.join(3_000L)

        // 5. Real Rendition B piece.ts (seq=500) and seg501.ts MUST record intact!
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/piece.ts")
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg501.ts")

        val expected = "A99|REAL_B_500|REAL_B_501"
        awaitCondition(timeoutMs = 2_500L) { recorder.activeBytesWritten >= expected.length.toLong() }
        val saved = recorder.stopRecording(recorder.prepareStop())
        assertNotNull(saved)
        assertEquals(expected, writtenFile!!.readText())
        assertFalse(saved!!.isPartial)
    }

    @Test
    fun round9_finding6_renditionSwitchReusingSameInitUrlWritesOldInitSegANewInitSegB() {
        // Subcase A: Shared Tap recording across Rendition A (OLD_INIT| + SEG_A|) -> switch to
        // Rendition B reusing the EXACT SAME init.mp4 URL + detach/reattach BEFORE B's init loads ->
        // B's init.mp4 (NEW_INIT|) + SEG_B -> output MUST be OLD_INIT|SEG_A|NEW_INIT|SEG_B!
        val baseUrl = "https://cdn-r9-rec-f6.example.com/live"
        val sharedInitUrl = "$baseUrl/init.mp4"
        val playlistA = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:10
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:1.0,
            seg_a.m4s
        """.trimIndent()
        val playlistB = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:20
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:1.0,
            seg_b.m4s
        """.trimIndent()

        var initPayload = "OLD_INIT|".toByteArray()
        val factory = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var url: String = ""
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String get() = url
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    url = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    pos = 0
                    data = when (url) {
                        "$baseUrl/a.m3u8" -> playlistA.toByteArray()
                        "$baseUrl/b.m3u8" -> playlistB.toByteArray()
                        sharedInitUrl -> initPayload
                        "$baseUrl/seg_a.m4s" -> "SEG_A|".toByteArray()
                        "$baseUrl/seg_b.m4s" -> "SEG_B".toByteArray()
                        else -> throw IOException("404: $url")
                    }
                    return data.size.toLong()
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val n = minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, n)
                    pos += n
                    return n
                }
                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                }
            }
        }

        val hub = HlsStreamTapHub()
        val teeFactory = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/a.m3u8")
        simulatePlayerReadToEof(teeFactory.createDataSource(), sharedInitUrl)

        val currentListener = AtomicReference<HlsStreamTapListener?>(null)
        val attachCount = AtomicInteger(0)
        val reattachedBootstrap = AtomicReference<HlsTapBootstrap?>(null)
        val provider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val n = attachCount.incrementAndGet()
                val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                if (n >= 2) {
                    reattachedBootstrap.set(boot)
                }
                currentListener.set(listener)
                return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
            }
        }

        var writtenTap: File? = null
        val recTap = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { writtenTap = it },
            tapProvider = provider
        )
        val (room, stream) = sampleHlsRoomAndStream("$baseUrl/a.m3u8")
        recTap.startRecording(room, stream)

        // 1. Write OLD_INIT| + SEG_A| on Rendition A
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg_a.m4s")
        awaitCondition(timeoutMs = 2_000L) { recTap.activeBytesWritten >= "OLD_INIT|SEG_A|".length.toLong() }

        // 2. Switch to Rendition B (same init.mp4 URL!) and trigger tap detach + reattach BEFORE B's init loads!
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/b.m3u8")
        val oldListener = currentListener.get()!!
        hub.detachListener(oldListener)
        oldListener.onTapDetached("simulate_reattach_before_init_b")
        awaitCondition(timeoutMs = 2_500L) { attachCount.get() >= 2 && reattachedBootstrap.get() != null }

        val rb = reattachedBootstrap.get()!!
        assertTrue(rb.sourceScopeKey.endsWith("b.m3u8"))
        assertNull("Reattached bootstrap for B before B's init loads MUST have initMapBytes == null", rb.initMapBytes)

        // 3. Now B's own init.mp4 (NEW_INIT|) and seg_b.m4s (SEG_B) load!
        initPayload = "NEW_INIT|".toByteArray()
        simulatePlayerReadToEof(teeFactory.createDataSource(), sharedInitUrl)
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg_b.m4s")

        val expectedTap = "OLD_INIT|SEG_A|NEW_INIT|SEG_B"
        awaitCondition(timeoutMs = 2_500L) { recTap.activeBytesWritten >= expectedTap.length.toLong() }
        val savedTap = recTap.stopRecording(recTap.prepareStop())
        assertNotNull(savedTap)
        assertEquals(expectedTap, writtenTap!!.readText())
        assertFalse(savedTap!!.isPartial)

        // Subcase B: Standalone pull switching to a renewed rendition playlist reusing the exact same init.mp4 URL
        val standaloneBase = "https://cdn-r9-standalone-f6.example.com/live"
        val playlistSA = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:1
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:1.0,
            seg_a.m4s
        """.trimIndent()
        val playlistSB = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:1
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:1.0,
            seg_b.m4s
            #EXT-X-ENDLIST
        """.trimIndent()
        val playlistAPolls = AtomicInteger(0)
        val initFetches = AtomicInteger(0)
        val standaloneFactory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/live/a.m3u8" -> {
                    if (playlistAPolls.incrementAndGet() == 1) {
                        textResponse(req, playlistSA)
                    } else {
                        errorResponse(req, 403)
                    }
                }
                "/live/b.m3u8" -> textResponse(req, playlistSB)
                "/live/init.mp4" -> {
                    val payload = if (initFetches.incrementAndGet() == 1) "OLD_INIT|" else "NEW_INIT|"
                    binaryResponse(req, payload.toByteArray())
                }
                "/live/seg_a.m4s" -> binaryResponse(req, "SEG_A|".toByteArray())
                "/live/seg_b.m4s" -> binaryResponse(req, "SEG_B".toByteArray())
                else -> errorResponse(req, 404)
            }
        }
        var writtenStandalone: File? = null
        val recStandalone = LiveStreamRecorder(
            callFactory = standaloneFactory,
            sinkFactory = createTempSinkFactory { writtenStandalone = it }
        )
        val (sRoom, sStreamA) = sampleHlsRoomAndStream("$standaloneBase/a.m3u8")
        val sStreamB = sStreamA.copy(url = "$standaloneBase/b.m3u8")
        recStandalone.startRecording(
            room = sRoom,
            stream = sStreamA,
            streamRenewer = { sStreamB }
        )
        awaitFinished(recStandalone, timeoutMs = 5_000L)
        val savedStandalone = (recStandalone.state.value as? RecordingState.Saved)?.item
        assertNotNull("Expected standalone Saved state, got ${recStandalone.state.value}", savedStandalone)
        assertEquals(2, initFetches.get())
        assertEquals("OLD_INIT|SEG_A|NEW_INIT|SEG_B", writtenStandalone!!.readText())
        assertFalse(savedStandalone!!.isPartial)
    }

    @Test
    fun round9_finding7_staleExternalAudioFinishingBeforeDelayedMuxedPlaylistDoesNotBlockRecording() {
        // End-to-end Finding #7 regression:
        // Master declares demuxed A (audio-a.m3u8) + pure-muxed B (muxed-b.m3u8).
        // Delayed muxed-b.m3u8 opens first, then audio-a.m3u8 opens & finishes EOF first,
        // then muxed-b.m3u8 finishes EOF -> Hub commits B with hasIncompatibleExternalAudio == false.
        // Recorder attaches, late audio-a.m3u8 + aud-a-1.aac arrive, then B's segments record cleanly
        // on the shared tap with 0 standalone fallback requests!
        val baseUrl = "https://cdn-r9-rec-f7.example.com/live"
        val master = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud_a",NAME="DemuxedA",DEFAULT=YES,URI="audio-a.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="aud_a"
            video-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            muxed-b.m3u8
        """.trimIndent()
        val audioA = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:1.0,\naud-a-1.aac"
        val muxedB = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:10
            #EXTINF:1.0,
            seg-b-10.ts
            #EXTINF:1.0,
            seg-b-11.ts
        """.trimIndent()

        val resources = mapOf(
            "$baseUrl/master.m3u8" to master.toByteArray(),
            "$baseUrl/audio-a.m3u8" to audioA.toByteArray(),
            "$baseUrl/aud-a-1.aac" to "AUD_A_1".toByteArray(),
            "$baseUrl/muxed-b.m3u8" to muxedB.toByteArray(),
            "$baseUrl/seg-b-10.ts" to "MUXED_B_10|".toByteArray(),
            "$baseUrl/seg-b-11.ts" to "MUXED_B_11".toByteArray()
        )
        val hub = HlsStreamTapHub()
        val teeFactory = TeeingHlsDataSource.Factory(
            delegateFactory = InMemoryHlsDataSourceFactory(resources),
            hub = hub,
            sourceGeneration = 1L
        )
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/master.m3u8")

        // Open muxed-b.m3u8 (delayed)
        val delayedB = teeFactory.createDataSource()
        delayedB.open(buildPureJvmDataSpec("$baseUrl/muxed-b.m3u8"))
        val scratch = ByteArray(64)
        assertTrue(delayedB.read(scratch, 0, 8) > 0)

        // Open and finish audio-a.m3u8 BEFORE muxed-b.m3u8 finishes
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/audio-a.m3u8")

        // Finish muxed-b.m3u8 -> commits B cleanly with hasIncompatibleExternalAudio == false!
        while (delayedB.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        delayedB.close()

        assertTrue(hub.currentSourceScopeKey.endsWith("muxed-b.m3u8"))
        assertFalse(hub.hasIncompatibleExternalAudio)

        val fallbackRequests = AtomicInteger(0)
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
                fallbackRequests.incrementAndGet()
                errorResponse(req, 500)
            },
            sinkFactory = createTempSinkFactory { writtenFile = it },
            tapProvider = provider
        )
        val (room, stream) = sampleHlsRoomAndStream("$baseUrl/master.m3u8")
        recorder.startRecording(room, stream)

        // Late audio-a.m3u8 and aud-a-1.aac arriving while recorder is attached to muxed B must NOT abort tap!
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/audio-a.m3u8")
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/aud-a-1.aac")

        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg-b-10.ts")
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg-b-11.ts")

        val expected = "MUXED_B_10|MUXED_B_11"
        awaitCondition(timeoutMs = 2_500L) { recorder.activeBytesWritten >= expected.length.toLong() }
        val saved = recorder.stopRecording(recorder.prepareStop())
        assertNotNull(saved)
        assertEquals(expected, writtenFile!!.readText())
        assertFalse(saved!!.isPartial)
        assertEquals("Recorder must stay on shared muxed tap with 0 HTTP fallback requests", 0, fallbackRequests.get())
    }

    // =========================================================================
    // Round 10 Audit Regression Tests (Codex Round 9 Findings #6/#1, #7A, #7B, #7C)
    // =========================================================================

    @Test
    fun round10_finding6_reattachBootstrapWithNullInitBytesPreservesPendingRecoverableInitGap() {
        // Exact Codex #6/#1 repro:
        // 1. Record INIT_OLD|OLD_SEG| on fMP4 playlist A.
        // 2. Same playlist refreshes with newly declared init_new.mp4 whose load fails -> recoverable init gap = 1.
        // 3. Recorder rapidly detaches & reattaches; bootstrap carries the SAME scoped initMapCacheKey
        //    with initMapBytes == null, and no re-download occurs.
        // 4. Stop recording -> MUST preserve pending recoverable init gap (isPartial = true, warning != null)!
        val baseUrl = "https://cdn-r10-rec-f6.example.com/live"
        val playlistOld = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:10
            #EXT-X-MAP:URI="init_old.mp4"
            #EXTINF:1.0,
            old_seg.m4s
        """.trimIndent()
        val playlistNew = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:11
            #EXT-X-MAP:URI="init_new.mp4"
            #EXTINF:1.0,
            new_seg.m4s
        """.trimIndent()

        var activePlaylist = playlistOld
        var failInitNew = true

        val factory = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var url: String = ""
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String get() = url
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    url = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    pos = 0
                    data = when (url) {
                        "$baseUrl/a.m3u8" -> activePlaylist.toByteArray()
                        "$baseUrl/init_old.mp4" -> "INIT_OLD|".toByteArray()
                        "$baseUrl/old_seg.m4s" -> "OLD_SEG|".toByteArray()
                        "$baseUrl/init_new.mp4" -> {
                            if (failInitNew) throw IOException("HTTP 503 fetching init_new.mp4")
                            "INIT_NEW|".toByteArray()
                        }
                        else -> throw IOException("404: $url")
                    }
                    return data.size.toLong()
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val n = minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, n)
                    pos += n
                    return n
                }
                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                }
            }
        }

        // --- Subcase 1: Reattach bootstrap has initMapBytes == null -> gap MUST remain unresolved! ---
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(factory, hub1, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/a.m3u8")
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/init_old.mp4")

        val listenerRef1 = AtomicReference<HlsStreamTapListener?>(null)
        val attachCount1 = AtomicInteger(0)
        val reattachBoot1 = AtomicReference<HlsTapBootstrap?>(null)
        val provider1 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val n = attachCount1.incrementAndGet()
                val boot = hub1.attachListener(listener, fallbackSourceGeneration = 1L)
                if (n >= 2) reattachBoot1.set(boot)
                listenerRef1.set(listener)
                return HlsTapAttachment(SimpleSubscription { hub1.detachListener(listener) }, boot)
            }
        }
        var file1: File? = null
        val rec1 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { file1 = it },
            tapProvider = provider1
        )
        val (room1, stream1) = sampleHlsRoomAndStream("$baseUrl/a.m3u8")
        rec1.startRecording(room1, stream1)

        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/old_seg.m4s")
        awaitCondition(timeoutMs = 2_000L) { rec1.activeBytesWritten >= "INIT_OLD|OLD_SEG|".length.toLong() }

        // Refresh same playlist declaring init_new.mp4 and fail its load -> records recoverable init gap!
        activePlaylist = playlistNew
        failInitNew = true
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/a.m3u8")
        try {
            tee1.createDataSource().open(buildPureJvmDataSpec("$baseUrl/init_new.mp4"))
            fail("Expected IOException when loading init_new.mp4")
        } catch (_: IOException) {
            // expected
        }
        // Trigger rapid detach & reattach while init_new.mp4 bytes remain null in Hub cache!
        val firstListener1 = listenerRef1.get()!!
        hub1.detachListener(firstListener1)
        firstListener1.onTapDetached("rapid_reattach_null_init")
        awaitCondition(timeoutMs = 2_500L) { attachCount1.get() >= 2 && reattachBoot1.get() != null }

        val rb1 = reattachBoot1.get()!!
        assertNotNull(rb1.initMapCacheKey)
        assertTrue(rb1.initMapCacheKey!!.contains("init_new.mp4"))
        assertNull("Bootstrap must carry null initMapBytes because init_new.mp4 never loaded", rb1.initMapBytes)

        // Stop recording without re-downloading init_new.mp4 -> MUST be partial with non-null warning!
        val saved1 = rec1.stopRecording(rec1.prepareStop())
        assertNotNull(saved1)
        assertEquals("INIT_OLD|OLD_SEG|", file1!!.readText())
        assertTrue("Reattach with null initMapBytes MUST NOT clear pending recoverable init gap", saved1!!.isPartial)
        assertNotNull("Partial recording MUST report non-null warning", saved1.warning)

        // --- Subcase 2 (Control A): init_new.mp4 succeeds into Hub cache BEFORE reattach -> clears gap cleanly! ---
        activePlaylist = playlistOld
        failInitNew = true
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(factory, hub2, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/a.m3u8")
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/init_old.mp4")

        val listenerRef2 = AtomicReference<HlsStreamTapListener?>(null)
        val attachCount2 = AtomicInteger(0)
        val reattachBoot2 = AtomicReference<HlsTapBootstrap?>(null)
        val provider2 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val n = attachCount2.incrementAndGet()
                val boot = hub2.attachListener(listener, fallbackSourceGeneration = 1L)
                if (n >= 2) reattachBoot2.set(boot)
                listenerRef2.set(listener)
                return HlsTapAttachment(SimpleSubscription { hub2.detachListener(listener) }, boot)
            }
        }
        var file2: File? = null
        val rec2 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { file2 = it },
            tapProvider = provider2
        )
        val (room2, stream2) = sampleHlsRoomAndStream("$baseUrl/a.m3u8")
        rec2.startRecording(room2, stream2)

        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/old_seg.m4s")
        awaitCondition(timeoutMs = 2_000L) { rec2.activeBytesWritten >= "INIT_OLD|OLD_SEG|".length.toLong() }

        activePlaylist = playlistNew
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/a.m3u8")
        try {
            tee2.createDataSource().open(buildPureJvmDataSpec("$baseUrl/init_new.mp4"))
        } catch (_: IOException) {
            // expected first failure
        }
        // Detach first, THEN load valid init_new.mp4 while unattached so it only reaches recorder via reattach bootstrap!
        val firstListener2 = listenerRef2.get()!!
        hub2.detachListener(firstListener2)
        failInitNew = false
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/init_new.mp4")
        firstListener2.onTapDetached("reattach_with_cached_init_bytes")
        awaitCondition(timeoutMs = 2_500L) { attachCount2.get() >= 2 && reattachBoot2.get() != null }

        val rb2 = reattachBoot2.get()!!
        assertEquals("INIT_NEW|", String(rb2.initMapBytes!!))
        val saved2 = rec2.stopRecording(rec2.prepareStop())
        assertNotNull(saved2)
        assertEquals("INIT_OLD|OLD_SEG|", file2!!.readText())
        assertFalse("Valid non-empty bootstrap initMapBytes MUST clear recoverable init gap", saved2!!.isPartial)
        assertNull(saved2.warning)

        // --- Subcase 3 (Control B): tracker ALREADY holds cached bytes for initKey, reattach has null bytes -> clears gap cleanly! ---
        activePlaylist = playlistOld
        val hub3 = HlsStreamTapHub()
        val tee3 = TeeingHlsDataSource.Factory(factory, hub3, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee3.createDataSource(), "$baseUrl/a.m3u8")
        simulatePlayerReadToEof(tee3.createDataSource(), "$baseUrl/init_old.mp4")
        val initOldBoot = hub3.snapshotBootstrap()
        val initOldKey = initOldBoot.initMapCacheKey!!

        val listenerRef3 = AtomicReference<HlsStreamTapListener?>(null)
        val attachCount3 = AtomicInteger(0)
        val provider3 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val n = attachCount3.incrementAndGet()
                val rawBoot = hub3.attachListener(listener, fallbackSourceGeneration = 1L)
                // On reattach, simulate Hub LRU eviction (initMapBytes = null) while tracker already cached initOldKey!
                val effectiveBoot = if (n >= 2) {
                    HlsTapBootstrap(
                        sourceGeneration = rawBoot.sourceGeneration,
                        playlistKnown = rawBoot.playlistKnown,
                        usesFmp4InitMap = rawBoot.usesFmp4InitMap,
                        hasIncompatibleExternalAudio = rawBoot.hasIncompatibleExternalAudio,
                        initMapCacheKey = initOldKey,
                        initMapUrl = rawBoot.initMapUrl,
                        initMapByteRange = rawBoot.initMapByteRange,
                        initMapBytes = null,
                        publishedSegmentPartSpecs = rawBoot.publishedSegmentPartSpecs,
                        sourceScopeKey = rawBoot.sourceScopeKey,
                        sourceScopeRevision = rawBoot.sourceScopeRevision
                    )
                } else {
                    rawBoot
                }
                listenerRef3.set(listener)
                return HlsTapAttachment(SimpleSubscription { hub3.detachListener(listener) }, effectiveBoot)
            }
        }
        var file3: File? = null
        val rec3 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { file3 = it },
            tapProvider = provider3
        )
        val (room3, stream3) = sampleHlsRoomAndStream("$baseUrl/a.m3u8")
        rec3.startRecording(room3, stream3)
        simulatePlayerReadToEof(tee3.createDataSource(), "$baseUrl/old_seg.m4s")
        awaitCondition(timeoutMs = 2_000L) { rec3.activeBytesWritten >= "INIT_OLD|OLD_SEG|".length.toLong() }

        // Emit a keyed init drop for initOldKey (already cached in tracker!) then trigger reattach with null bytes
        hub3.onMediaSegmentDropped(
            sourceGeneration = 1L,
            reason = HlsStreamTapHub.encodeDropReason("瞬时初始化分片重试失败", "init:$initOldKey"),
            sourceScopeRevision = initOldBoot.sourceScopeRevision
        )
        val firstListener3 = listenerRef3.get()!!
        hub3.detachListener(firstListener3)
        firstListener3.onTapDetached("reattach_tracker_already_cached")
        awaitCondition(timeoutMs = 2_500L) { attachCount3.get() >= 2 }

        val saved3 = rec3.stopRecording(rec3.prepareStop())
        assertNotNull(saved3)
        assertFalse(
            "When tracker already caches non-empty bytes for initKey, reattach MUST clear recoverable gap",
            saved3!!.isPartial
        )
        assertNull(saved3.warning)
    }

    @Test
    fun round10_finding7A_alreadyAttachedRecorderSurvivesExternalAudioBeforeDelayedMuxedCommitAndDetectsMixedOrStaleScope() {
        val baseUrl = "https://cdn-r10-rec-f7a.example.com/live"
        val master = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud_a",NAME="DemuxedA",DEFAULT=YES,URI="audio-a.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="mixed",NAME="English",DEFAULT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="mixed",NAME="Spanish",DEFAULT=NO,URI="audio-es.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="aud_a"
            video-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=4500000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2",AUDIO="mixed"
            video-v.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            muxed-b.m3u8
        """.trimIndent()
        val audioA = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:1.0,\naud-a-1.aac"
        val audioEs = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:1.0,\naud-es-1.aac"
        val videoV = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:50\n#EXTINF:1.0,\nseg-v-50.ts\n#EXT-X-ENDLIST"
        val muxedB = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:10
            #EXTINF:1.0,
            seg-b-10.ts
            #EXTINF:1.0,
            seg-b-11.ts
        """.trimIndent()
        val resources = mapOf(
            "$baseUrl/master.m3u8" to master.toByteArray(),
            "$baseUrl/audio-a.m3u8" to audioA.toByteArray(),
            "$baseUrl/aud-a-1.aac" to "AUD_A_1".toByteArray(),
            "$baseUrl/audio-es.m3u8" to audioEs.toByteArray(),
            "$baseUrl/video-v.m3u8" to videoV.toByteArray(),
            "$baseUrl/muxed-b.m3u8" to muxedB.toByteArray(),
            "$baseUrl/seg-b-10.ts" to "ATTACHED_B_10|".toByteArray(),
            "$baseUrl/seg-b-11.ts" to "ATTACHED_B_11".toByteArray()
        )

        // --- Subcase 1: Exact Codex #7A repro (recorder ALREADY attached BEFORE muxed B finishes!) ---
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(InMemoryHlsDataSourceFactory(resources), hub1, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/master.m3u8")

        val fallbackRequests1 = AtomicInteger(0)
        val listenerRef1 = AtomicReference<HlsStreamTapListener?>(null)
        val provider1 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                listenerRef1.set(listener)
                val boot = hub1.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub1.detachListener(listener) }, boot)
            }
        }
        var file1: File? = null
        val rec1 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req ->
                fallbackRequests1.incrementAndGet()
                // Return direct media playlist muxed-b.m3u8 (if recorder falsely detached with
                // requireMasterMuxedProof = true, fallback would throw UnsupportedExternalAudioException!)
                if (req.url.encodedPath.endsWith("/muxed-b.m3u8")) textResponse(req, muxedB) else errorResponse(req, 500)
            },
            sinkFactory = createTempSinkFactory { file1 = it },
            tapProvider = provider1
        )
        val (room1, stream1) = sampleHlsRoomAndStream("$baseUrl/muxed-b.m3u8")
        rec1.startRecording(room1, stream1)
        awaitCondition(timeoutMs = 2_000L) { listenerRef1.get() != null }

        // Open delayed muxed B (order = 1), then finish old A's audio-a.m3u8 (order = 2) FIRST!
        val delayedB = tee1.createDataSource()
        delayedB.open(buildPureJvmDataSpec("$baseUrl/muxed-b.m3u8"))
        val scratch = ByteArray(64)
        assertTrue(delayedB.read(scratch, 0, 8) > 0)

        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/audio-a.m3u8")
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/aud-a-1.aac")

        // Finish muxed B -> commits B cleanly without ever detaching recorder!
        while (delayedB.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        delayedB.close()

        // Also inject a stale-scope onPlaylistFormatResolved(hasIncompatibleExternalAudio = true, rev < revB)
        // to prove recorder scope-gates PlaylistFormatResolved via acceptTapScope!
        val revB = hub1.currentSourceScopeRevision
        assertTrue(revB > 1L)
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/seg-b-10.ts")
        awaitCondition(timeoutMs = 2_000L) { rec1.activeBytesWritten >= "ATTACHED_B_10|".length.toLong() }

        listenerRef1.get()!!.onPlaylistFormatResolved(
            sourceGeneration = 1L,
            usesFmp4InitMap = false,
            hasIncompatibleExternalAudio = true,
            sourceScopeRevision = revB - 1L
        )
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/seg-b-11.ts")

        val expected1 = "ATTACHED_B_10|ATTACHED_B_11"
        awaitCondition(timeoutMs = 2_500L) { rec1.activeBytesWritten >= expected1.length.toLong() }
        val saved1 = rec1.stopRecording(rec1.prepareStop())
        assertNotNull("Recorder must save cleanly without failing with UnsupportedExternalAudioException", saved1)
        assertEquals(expected1, file1!!.readText())
        assertFalse(saved1!!.isPartial)
        assertEquals("Must stay on shared tap with 0 fallback HTTP requests", 0, fallbackRequests1.get())

        // --- Subcase 2: Mixed-group variant V whose own audio-es.m3u8 finished before V commits -> detects external audio! ---
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(InMemoryHlsDataSourceFactory(resources), hub2, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/master.m3u8")

        val muteSegmentFetches = AtomicInteger(0)
        val listenerRef2 = AtomicReference<HlsStreamTapListener?>(null)
        val provider2 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                listenerRef2.set(listener)
                val boot = hub2.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub2.detachListener(listener) }, boot)
            }
        }
        val rec2 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req ->
                when {
                    req.url.encodedPath.endsWith("/video-v.m3u8") -> textResponse(req, videoV)
                    req.url.encodedPath.endsWith("/seg-v-50.ts") -> {
                        muteSegmentFetches.incrementAndGet()
                        binaryResponse(req, "MUTE_V_MUST_NOT_WRITE".toByteArray())
                    }
                    else -> errorResponse(req, 404)
                }
            },
            sinkFactory = createTempSinkFactory {},
            tapProvider = provider2
        )
        val (room2, stream2) = sampleHlsRoomAndStream("$baseUrl/video-v.m3u8")
        rec2.startRecording(room2, stream2)
        awaitCondition(timeoutMs = 2_000L) { listenerRef2.get() != null }

        // V's own external audio finishes BEFORE V commits, then V commits -> MUST detect external audio and fail cleanly!
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/audio-es.m3u8")
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/video-v.m3u8")
        awaitFinished(rec2, timeoutMs = 4_000L)

        val state2 = rec2.state.value
        assertTrue("Expected Failed for mixed-group external audio variant, got $state2", state2 is RecordingState.Failed)
        assertTrue((state2 as RecordingState.Failed).reason.contains("分离音轨"))
        assertEquals("Must never download mute video segments", 0, muteSegmentFetches.get())
    }

    @Test
    fun round10_finding7B_lateDemuxedOnlyMasterANeverPoisonsAttachedRecorderOnCommittedMuxedMasterBAndVideoB() {
        val baseUrl = "https://cdn-r10-rec-f7b.example.com/live"
        val demuxedOnlyMasterA = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud_a",NAME="AudioA",DEFAULT=YES,URI="audio-a.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="aud_a"
            video-a.m3u8
        """.trimIndent()
        val muxedMasterB = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-STREAM-INF:BANDWIDTH=4000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            video-b.m3u8
        """.trimIndent()
        val videoB1 = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:10\n#EXTINF:1.0,\nseg-b-10.ts"
        val videoB2 = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:11\n#EXTINF:1.0,\nseg-b-11.ts"

        var currentVideoB = videoB1
        val factory = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var url: String = ""
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String get() = url
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    url = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    data = when (url) {
                        "$baseUrl/master-a.m3u8" -> demuxedOnlyMasterA.toByteArray()
                        "$baseUrl/master-b.m3u8" -> muxedMasterB.toByteArray()
                        "$baseUrl/video-b.m3u8" -> currentVideoB.toByteArray()
                        "$baseUrl/seg-b-10.ts" -> "MASTER_B_10|".toByteArray()
                        "$baseUrl/seg-b-11.ts" -> "MASTER_B_11".toByteArray()
                        else -> throw IOException("404: $url")
                    }
                    pos = 0
                    return data.size.toLong()
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val n = minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, n)
                    pos += n
                    return n
                }
                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                }
            }
        }

        val hub = HlsStreamTapHub()
        val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
        val fallbackRequests = AtomicInteger(0)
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
                fallbackRequests.incrementAndGet()
                errorResponse(req, 500)
            },
            sinkFactory = createTempSinkFactory { writtenFile = it },
            tapProvider = provider
        )
        val (room, stream) = sampleHlsRoomAndStream("$baseUrl/video-b.m3u8")
        recorder.startRecording(room, stream)

        // 1. Demuxed-only Master A opens FIRST (order = 1) and stalls
        val staleMasterA = tee.createDataSource()
        staleMasterA.open(buildPureJvmDataSpec("$baseUrl/master-a.m3u8"))
        val scratch = ByteArray(64)
        assertTrue(staleMasterA.read(scratch, 0, 8) > 0)

        // 2. Muxed Master B (order = 2) and Video B (order = 3) commit cleanly
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/master-b.m3u8")
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/video-b.m3u8")
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/seg-b-10.ts")
        awaitCondition(timeoutMs = 2_000L) { recorder.activeBytesWritten >= "MASTER_B_10|".length.toLong() }

        // 3. Stale demuxed-only Master A finishes EOF -> MUST be rejected without detaching recorder!
        while (staleMasterA.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        staleMasterA.close()
        assertFalse(hub.hasIncompatibleExternalAudio)

        // 4. Refresh Video B and deliver seg-b-11.ts -> continues recording cleanly on shared tap!
        currentVideoB = videoB2
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/video-b.m3u8")
        assertFalse(hub.hasIncompatibleExternalAudio)
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/seg-b-11.ts")

        val expected = "MASTER_B_10|MASTER_B_11"
        awaitCondition(timeoutMs = 2_500L) { recorder.activeBytesWritten >= expected.length.toLong() }
        val saved = recorder.stopRecording(recorder.prepareStop())
        assertNotNull(saved)
        assertEquals(expected, writtenFile!!.readText())
        assertFalse(saved!!.isPartial)
        assertEquals(0, fallbackRequests.get())
    }

    @Test
    fun round10_finding7C_sharedUriDistinctByteRangesRecordsMuxedVideoRangeAndIgnoresOldExternalAudioRange() {
        val baseUrl = "https://cdn-r10-rec-f7c.example.com/live"
        val master = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud_a",NAME="DemuxedA",DEFAULT=YES,URI="audio-a.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="aud_a"
            video-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            muxed-b.m3u8
        """.trimIndent()
        val audioA = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:1
            #EXTINF:1.0,
            #EXT-X-BYTERANGE:64@0
            common.m4s
        """.trimIndent()
        val muxedB = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:2
            #EXTINF:1.0,
            #EXT-X-BYTERANGE:64@64
            common.m4s
        """.trimIndent()

        val audioRangeBytes = "A".repeat(64).toByteArray()
        val videoRangeBytes = "V".repeat(64).toByteArray()
        val resources = mapOf(
            "$baseUrl/master.m3u8" to master.toByteArray(),
            "$baseUrl/audio-a.m3u8" to audioA.toByteArray(),
            "$baseUrl/muxed-b.m3u8" to muxedB.toByteArray(),
            "$baseUrl/common.m4s" to (audioRangeBytes + videoRangeBytes)
        )

        val hub = HlsStreamTapHub()
        val tee = TeeingHlsDataSource.Factory(InMemoryHlsDataSourceFactory(resources), hub, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/master.m3u8")
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/audio-a.m3u8")
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/muxed-b.m3u8")

        val fallbackRequests = AtomicInteger(0)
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
                fallbackRequests.incrementAndGet()
                errorResponse(req, 500)
            },
            sinkFactory = createTempSinkFactory { writtenFile = it },
            tapProvider = provider
        )
        val (room, stream) = sampleHlsRoomAndStream("$baseUrl/muxed-b.m3u8")
        recorder.startRecording(room, stream)

        // Read old external audio range 64@0 -> pass-through (NOT written, MUST NOT break muxed B!)
        fun readRangeToEof(url: String, offset: Long, length: Long) {
            val ds = tee.createDataSource()
            ds.open(buildPureJvmDataSpec(url, position = offset, length = length))
            val buf = ByteArray(128)
            try {
                while (ds.read(buf, 0, buf.size) != C.RESULT_END_OF_INPUT) {}
            } finally {
                ds.close()
            }
        }

        readRangeToEof("$baseUrl/common.m4s", offset = 0L, length = 64L)
        readRangeToEof("$baseUrl/common.m4s", offset = 64L, length = 64L)

        awaitCondition(timeoutMs = 2_500L) { recorder.activeBytesWritten >= 64L }
        val saved = recorder.stopRecording(recorder.prepareStop())
        assertNotNull(saved)
        assertEquals("V".repeat(64), writtenFile!!.readText())
        assertFalse(saved!!.isPartial)
        assertEquals(0, fallbackRequests.get())
    }

    @Test
    fun round11_finding7C_2_crossHostRedirectToExternalAudioNeverStealsVideoSeqIdentityEndToEnd() {
        val masterUrl = "https://master.example/master.m3u8"
        val audioPlaylistUrl = "https://audio.example/audio-a.m3u8"
        val videoPlaylistUrl = "https://video.example/muxed-b.m3u8"
        val audioChunkUrl = "https://audio.example/chunk.m4s"
        val videoChunkUrl = "https://video.example/chunk.m4s"
        val redirStartUrl = "https://redir.example/start"
        val redirSamePathUrl = "https://redir.example/chunk.m4s"

        val master = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud_a",NAME="DemuxedA",DEFAULT=YES,URI="$audioPlaylistUrl"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="aud_a"
            https://video.example/video-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            $videoPlaylistUrl
        """.trimIndent()
        val audioA = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:10
            #EXTINF:1.0,
            #EXT-X-BYTERANGE:64@0
            chunk.m4s
        """.trimIndent()
        val muxedB = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:20
            #EXTINF:1.0,
            #EXT-X-BYTERANGE:64@0
            chunk.m4s
        """.trimIndent()

        val audioBytes = "A".repeat(64).toByteArray()
        val videoBytes = "V".repeat(64).toByteArray()
        val redirects = mapOf(
            redirStartUrl to audioChunkUrl,
            redirSamePathUrl to audioChunkUrl
        )
        val resources = mapOf(
            masterUrl to master.toByteArray(),
            audioPlaylistUrl to audioA.toByteArray(),
            videoPlaylistUrl to muxedB.toByteArray(),
            audioChunkUrl to audioBytes,
            videoChunkUrl to videoBytes
        )
        val factory = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var finalUrl: String = ""
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String get() = finalUrl
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    val reqUrl = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    finalUrl = redirects[reqUrl] ?: reqUrl
                    val full = resources[finalUrl] ?: throw IOException("404: $finalUrl")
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
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val n = minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, n)
                    pos += n
                    return n
                }
                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                }
            }
        }

        val hub = HlsStreamTapHub()
        val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee.createDataSource(), masterUrl)
        simulatePlayerReadToEof(tee.createDataSource(), audioPlaylistUrl)
        simulatePlayerReadToEof(tee.createDataSource(), videoPlaylistUrl)

        val fallbackRequests = AtomicInteger(0)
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
                fallbackRequests.incrementAndGet()
                errorResponse(req, 500)
            },
            sinkFactory = createTempSinkFactory { writtenFile = it },
            tapProvider = provider
        )
        val (room, stream) = sampleHlsRoomAndStream(videoPlaylistUrl)
        recorder.startRecording(room, stream)

        fun readRangeToEof(url: String, offset: Long, length: Long) {
            val ds = tee.createDataSource()
            ds.open(buildPureJvmDataSpec(url, position = offset, length = length))
            val buf = ByteArray(128)
            try {
                while (ds.read(buf, 0, buf.size) != C.RESULT_END_OF_INPUT) {}
            } finally {
                ds.close()
            }
        }

        // 1. Open unregistered redir.example/start AND redir.example/chunk.m4s (64@0) -> redirect to audio.example/chunk.m4s
        //    MUST be ignored as external audio pass-through (NEVER written AND NEVER steals seq=20!)
        readRangeToEof(redirStartUrl, offset = 0L, length = 64L)
        readRangeToEof(redirSamePathUrl, offset = 0L, length = 64L)
        // 2. Open real video.example/chunk.m4s (64@0, seq=20) -> MUST be written cleanly!
        readRangeToEof(videoChunkUrl, offset = 0L, length = 64L)

        awaitCondition(timeoutMs = 2_500L) { recorder.activeBytesWritten >= 64L }
        val saved = recorder.stopRecording(recorder.prepareStop())
        assertNotNull(saved)
        assertEquals(
            "Output MUST contain ONLY B's 64 video bytes (never A's audio bytes, never dedup-dropped)",
            "V".repeat(64),
            writtenFile!!.readText()
        )
        assertFalse(saved!!.isPartial)
        assertNull(saved.warning)
        assertEquals(0, fallbackRequests.get())
    }

    @Test
    fun round11_finding6_duplicateInitFailureWhileAttachedDoesNotMarkAlreadySatisfiedInitPartial() {
        val baseUrl = "https://cdn-r11-rec-f6.example.com/live"
        val playlistOld = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:10
            #EXT-X-MAP:URI="init_old.mp4"
            #EXTINF:1.0,
            old_seg_1.m4s
            #EXTINF:1.0,
            old_seg_2.m4s
        """.trimIndent()
        val playlistNew = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:12
            #EXT-X-MAP:URI="init_new.mp4"
            #EXTINF:1.0,
            new_seg.m4s
        """.trimIndent()

        var activePlaylist = playlistOld
        var failInitOld = false
        var failInitNew = true
        val factory = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var url: String = ""
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String get() = url
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    url = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    pos = 0
                    data = when (url) {
                        "$baseUrl/a.m3u8" -> activePlaylist.toByteArray()
                        "$baseUrl/init_old.mp4" -> {
                            if (failInitOld) throw IOException("Transient duplicate init_old.mp4 HTTP 503")
                            "INIT_OLD|".toByteArray()
                        }
                        "$baseUrl/old_seg_1.m4s" -> "OLD_SEG|".toByteArray()
                        "$baseUrl/old_seg_2.m4s" -> "OLD_SEG_2|".toByteArray()
                        "$baseUrl/init_new.mp4" -> {
                            if (failInitNew) throw IOException("HTTP 503 fetching init_new.mp4")
                            "INIT_NEW|".toByteArray()
                        }
                        else -> throw IOException("404: $url")
                    }
                    return data.size.toLong()
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val n = minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, n)
                    pos += n
                    return n
                }
                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                }
            }
        }

        // Unit check: HlsSegmentTracker.isInitMapSatisfied remains true after written even if LRU cache evicts bytes
        val unitTracker = HlsSegmentTracker()
        unitTracker.cacheInitMap("k0", "INIT0".toByteArray())
        unitTracker.markInitMapWritten("k0")
        for (i in 1..6) {
            unitTracker.cacheInitMap("k$i", "INIT$i".toByteArray())
        }
        assertFalse("k0 bytes should be LRU-evicted from cachedInitMaps", unitTracker.hasCachedInitMap("k0"))
        assertTrue("k0 MUST still be satisfied because it was written", unitTracker.isInitMapSatisfied("k0"))
        assertFalse("Unseen k_missing MUST NOT be satisfied", unitTracker.isInitMapSatisfied("k_missing"))

        // --- Subcase 1: Exact Codex #6 repro (tap stays attached, duplicate init_old failure ignored!) ---
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(factory, hub1, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/a.m3u8")
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/init_old.mp4")
        val boot1 = hub1.snapshotBootstrap()
        val initOldKey = boot1.initMapCacheKey!!

        val provider1 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub1.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub1.detachListener(listener) }, boot)
            }
        }
        var file1: File? = null
        val rec1 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { file1 = it },
            tapProvider = provider1
        )
        val (room1, stream1) = sampleHlsRoomAndStream("$baseUrl/a.m3u8")
        rec1.startRecording(room1, stream1)

        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/old_seg_1.m4s")
        awaitCondition(timeoutMs = 2_000L) { rec1.activeBytesWritten >= "INIT_OLD|OLD_SEG|".length.toLong() }

        // Keep shared tap attached! Trigger BOTH a duplicate open failure AND direct drop for initOldKey
        failInitOld = true
        try {
            tee1.createDataSource().open(buildPureJvmDataSpec("$baseUrl/init_old.mp4"))
            fail("Expected IOException on duplicate init_old.mp4 fetch")
        } catch (_: IOException) {
            // expected
        }
        hub1.onMediaSegmentDropped(
            sourceGeneration = 1L,
            reason = HlsStreamTapHub.encodeDropReason("重复初始化分片获取失败", "init:$initOldKey"),
            sourceScopeRevision = boot1.sourceScopeRevision
        )

        // Subsequent segment reuses already-written initOldKey (no new InitSegment callback!)
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/old_seg_2.m4s")
        val expected1 = "INIT_OLD|OLD_SEG|OLD_SEG_2|"
        awaitCondition(timeoutMs = 2_000L) { rec1.activeBytesWritten >= expected1.length.toLong() }

        val saved1 = rec1.stopRecording(rec1.prepareStop())
        assertNotNull(saved1)
        assertEquals(expected1, file1!!.readText())
        assertFalse(
            "Duplicate init failure for already-cached/written initKey MUST NOT mark recording partial",
            saved1!!.isPartial
        )
        assertNull(saved1.warning)

        // --- Subcase 2 (Control): failing a DIFFERENT newly declared scoped init key MUST still mark partial! ---
        activePlaylist = playlistOld
        failInitOld = false
        failInitNew = true
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(factory, hub2, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/a.m3u8")
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/init_old.mp4")

        val provider2 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub2.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub2.detachListener(listener) }, boot)
            }
        }
        var file2: File? = null
        val rec2 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { file2 = it },
            tapProvider = provider2
        )
        val (room2, stream2) = sampleHlsRoomAndStream("$baseUrl/a.m3u8")
        rec2.startRecording(room2, stream2)

        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/old_seg_1.m4s")
        awaitCondition(timeoutMs = 2_000L) { rec2.activeBytesWritten >= "INIT_OLD|OLD_SEG|".length.toLong() }

        activePlaylist = playlistNew
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/a.m3u8")
        try {
            tee2.createDataSource().open(buildPureJvmDataSpec("$baseUrl/init_new.mp4"))
            fail("Expected IOException on init_new.mp4 fetch")
        } catch (_: IOException) {
            // expected
        }
        val saved2 = rec2.stopRecording(rec2.prepareStop())
        assertNotNull(saved2)
        assertEquals("INIT_OLD|OLD_SEG|", file2!!.readText())
        assertTrue("Failing a newly declared init_new.mp4 MUST still produce isPartial = true", saved2!!.isPartial)
        assertNotNull(saved2.warning)
    }

    @Test
    fun round11_finding7A_mixedVariantBRecordsCleanlyAfterDemuxedASharingSameAudioUriAndFailsIfBSelectsExternalAudio() {
        val baseUrl = "https://cdn-r11-rec-f7a.example.com/live"
        val master = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="demux",NAME="DemuxAudio",DEFAULT=YES,URI="shared-audio.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="mixed",NAME="MuxedDefault",DEFAULT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="mixed",NAME="OptionalExt",DEFAULT=NO,URI="shared-audio.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="demux"
            video-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3500000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2",AUDIO="mixed"
            mixed-b.m3u8
        """.trimIndent()
        val videoA = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:1.0,\nseg-a-1.ts"
        val sharedAudio = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:1.0,\naud-1.aac"
        val mixedB = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:10
            #EXTINF:1.0,
            seg-b-10.ts
            #EXTINF:1.0,
            seg-b-11.ts
        """.trimIndent()
        val resources = mapOf(
            "$baseUrl/master.m3u8" to master.toByteArray(),
            "$baseUrl/video-a.m3u8" to videoA.toByteArray(),
            "$baseUrl/shared-audio.m3u8" to sharedAudio.toByteArray(),
            "$baseUrl/mixed-b.m3u8" to mixedB.toByteArray(),
            "$baseUrl/seg-b-10.ts" to "MIXED_REC_10|".toByteArray(),
            "$baseUrl/seg-b-11.ts" to "MIXED_REC_11".toByteArray()
        )

        // --- Subcase 1: Switch from demuxed A (+ shared-audio) to mixed B (muxed default) -> records cleanly! ---
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(InMemoryHlsDataSourceFactory(resources), hub1, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/master.m3u8")
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/video-a.m3u8")
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/shared-audio.m3u8")
        assertTrue(hub1.hasIncompatibleExternalAudio)

        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/mixed-b.m3u8")
        assertFalse(hub1.hasIncompatibleExternalAudio)

        val fallbackRequests1 = AtomicInteger(0)
        val provider1 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub1.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub1.detachListener(listener) }, boot)
            }
        }
        var file1: File? = null
        val rec1 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req ->
                fallbackRequests1.incrementAndGet()
                errorResponse(req, 500)
            },
            sinkFactory = createTempSinkFactory { file1 = it },
            tapProvider = provider1
        )
        val (room1, stream1) = sampleHlsRoomAndStream("$baseUrl/mixed-b.m3u8")
        rec1.startRecording(room1, stream1)

        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/seg-b-10.ts")
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/seg-b-11.ts")

        val expected1 = "MIXED_REC_10|MIXED_REC_11"
        awaitCondition(timeoutMs = 2_500L) { rec1.activeBytesWritten >= expected1.length.toLong() }
        val saved1 = rec1.stopRecording(rec1.prepareStop())
        assertNotNull(saved1)
        assertEquals(expected1, file1!!.readText())
        assertFalse(saved1!!.isPartial)
        assertNull(saved1.warning)
        assertEquals(0, fallbackRequests1.get())

        // --- Subcase 2 (Control): After switching to mixed B, player explicitly opens shared-audio.m3u8 -> fails cleanly! ---
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(InMemoryHlsDataSourceFactory(resources), hub2, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/master.m3u8")
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/video-a.m3u8")
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/shared-audio.m3u8")
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/mixed-b.m3u8")
        assertFalse(hub2.hasIncompatibleExternalAudio)

        val listenerRef2 = AtomicReference<HlsStreamTapListener?>(null)
        val provider2 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                listenerRef2.set(listener)
                val boot = hub2.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub2.detachListener(listener) }, boot)
            }
        }
        val rec2 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req ->
                if (req.url.encodedPath.endsWith("/mixed-b.m3u8")) textResponse(req, mixedB) else errorResponse(req, 404)
            },
            sinkFactory = createTempSinkFactory {},
            tapProvider = provider2
        )
        val (room2, stream2) = sampleHlsRoomAndStream("$baseUrl/mixed-b.m3u8")
        rec2.startRecording(room2, stream2)
        awaitCondition(timeoutMs = 2_000L) { listenerRef2.get() != null }

        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/shared-audio.m3u8")
        awaitFinished(rec2, timeoutMs = 4_000L)
        val state2 = rec2.state.value
        assertTrue("Expected Failed when mixed B explicitly opens external audio, got $state2", state2 is RecordingState.Failed)
        assertTrue((state2 as RecordingState.Failed).reason.contains("分离音轨"))
    }

    @Test
    fun round11_finding7B_masterBPromotingSharedM3u8FromExternalAudioToMuxedVideoDeliversSegmentsToRecorder() {
        val baseUrl = "https://cdn-r11-rec-f7b.example.com/live"
        val masterA = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud_a",NAME="ExtAudio",DEFAULT=YES,URI="shared.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="aud_a"
            video-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            muxed-a.m3u8
        """.trimIndent()
        val masterB = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2"
            shared.m3u8
        """.trimIndent()
        val sharedAsAudio = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:1.0,\naud-a-1.aac"
        val sharedAsVideo = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:40
            #EXTINF:1.0,
            seg-b-40.ts
            #EXTINF:1.0,
            seg-b-41.ts
        """.trimIndent()

        var sharedText = sharedAsAudio
        val factory = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var url: String = ""
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String get() = url
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    url = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    data = when (url) {
                        "$baseUrl/master-a.m3u8" -> masterA.toByteArray()
                        "$baseUrl/master-b.m3u8" -> masterB.toByteArray()
                        "$baseUrl/shared.m3u8" -> sharedText.toByteArray()
                        "$baseUrl/seg-b-40.ts" -> "PROMO_B_40|".toByteArray()
                        "$baseUrl/seg-b-41.ts" -> "PROMO_B_41".toByteArray()
                        else -> throw IOException("404: $url")
                    }
                    pos = 0
                    return data.size.toLong()
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val n = minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, n)
                    pos += n
                    return n
                }
                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                }
            }
        }

        val hub = HlsStreamTapHub()
        val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
        val fallbackRequests = AtomicInteger(0)
        val listenerRef = AtomicReference<HlsStreamTapListener?>(null)
        val provider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                listenerRef.set(listener)
                val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
            }
        }
        var writtenFile: File? = null
        val recorder = LiveStreamRecorder(
            callFactory = fakeCallFactory { req ->
                fallbackRequests.incrementAndGet()
                errorResponse(req, 500)
            },
            sinkFactory = createTempSinkFactory { writtenFile = it },
            tapProvider = provider
        )
        val (room, stream) = sampleHlsRoomAndStream("$baseUrl/shared.m3u8")
        recorder.startRecording(room, stream)
        awaitCondition(timeoutMs = 2_000L) { listenerRef.get() != null }

        // 1. Master A declares shared.m3u8 as external audio and loads it as audio
        sharedText = sharedAsAudio
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/master-a.m3u8")
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/shared.m3u8")

        // 2. Replacement Master B promotes shared.m3u8 to a muxed video variant!
        sharedText = sharedAsVideo
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/master-b.m3u8")
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/shared.m3u8")
        assertFalse(hub.hasIncompatibleExternalAudio)

        // 3. Read B's segments -> MUST record cleanly over shared tap with 0 fallback requests!
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/seg-b-40.ts")
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/seg-b-41.ts")

        val expected = "PROMO_B_40|PROMO_B_41"
        awaitCondition(timeoutMs = 2_500L) { recorder.activeBytesWritten >= expected.length.toLong() }
        val saved = recorder.stopRecording(recorder.prepareStop())
        assertNotNull(saved)
        assertEquals(expected, writtenFile!!.readText())
        assertFalse(saved!!.isPartial)
        assertNull(saved.warning)
        assertEquals(0, fallbackRequests.get())
    }

    @Test
    fun round12_finding2_7C_exactVideoRedirectingToExternalAudioRecoversOnRetryAndFlagsPartialWhenUnretried() {
        val masterUrl = "https://streams.test/master.m3u8"
        val audioPlaylistUrl = "https://audio.test/audio-old.m3u8"
        val audioSegUrl = "https://audio.test/aud-old-1.m4s"
        val videoPlaylistUrl = "https://streams.test/muxed-a.m3u8"
        val seg41Url = "https://streams.test/seg-a-41.m4s"
        val seg42Url = "https://streams.test/seg-a-42.m4s"

        val master = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="ext_old",NAME="OldAudio",DEFAULT=YES,URI="$audioPlaylistUrl"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="ext_old"
            https://streams.test/demux-old.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3500000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            $videoPlaylistUrl
        """.trimIndent()
        val audioOld = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:1
            #EXTINF:1.0,
            $audioSegUrl
        """.trimIndent()
        val muxedA = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:41
            #EXTINF:1.0,
            $seg41Url
            #EXTINF:1.0,
            $seg42Url
        """.trimIndent()

        val redirectSeg41ToAudio = AtomicBoolean(true)
        val resources = mapOf(
            masterUrl to master.toByteArray(),
            audioPlaylistUrl to audioOld.toByteArray(),
            audioSegUrl to "BAD_AUDIO_BYTES|".toByteArray(),
            videoPlaylistUrl to muxedA.toByteArray(),
            seg41Url to "REAL_VIDEO_41|".toByteArray(),
            seg42Url to "REAL_VIDEO_42".toByteArray()
        )
        val factory = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var finalUrl: String = ""
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String get() = finalUrl
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    val reqUrl = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    finalUrl = if (reqUrl == seg41Url && redirectSeg41ToAudio.get()) audioSegUrl else reqUrl
                    data = resources[finalUrl] ?: throw IOException("404: $finalUrl")
                    pos = 0
                    return data.size.toLong()
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val n = minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, n)
                    pos += n
                    return n
                }
                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                }
            }
        }

        // --- Subcase 1: Attempt 1 redirects seg-a-41.m4s -> external audio, Attempt 2 retries and gets real video -> clean Saved! ---
        redirectSeg41ToAudio.set(true)
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(factory, hub1, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee1.createDataSource(), masterUrl)
        simulatePlayerReadToEof(tee1.createDataSource(), audioPlaylistUrl)
        simulatePlayerReadToEof(tee1.createDataSource(), videoPlaylistUrl)

        val provider1 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub1.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub1.detachListener(listener) }, boot)
            }
        }
        var file1: File? = null
        val rec1 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { file1 = it },
            tapProvider = provider1
        )
        val (room1, stream1) = sampleHlsRoomAndStream(videoPlaylistUrl)
        rec1.startRecording(room1, stream1)

        // Attempt 1 redirects to old external audio -> skipped + recoverable drop emitted
        simulatePlayerReadToEof(tee1.createDataSource(), seg41Url)
        // Attempt 2 retries seg-a-41.m4s cleanly -> real video written & gap cleared!
        redirectSeg41ToAudio.set(false)
        simulatePlayerReadToEof(tee1.createDataSource(), seg41Url)
        simulatePlayerReadToEof(tee1.createDataSource(), seg42Url)

        val expected1 = "REAL_VIDEO_41|REAL_VIDEO_42"
        awaitCondition(timeoutMs = 2_500L) { rec1.activeBytesWritten >= expected1.length.toLong() }
        val saved1 = rec1.stopRecording(rec1.prepareStop())
        assertNotNull(saved1)
        assertEquals("Output MUST contain ONLY real video bytes (never dedup-dropped by audio)", expected1, file1!!.readText())
        assertFalse("Retry clearing redirect conflict drop MUST finish with isPartial == false", saved1!!.isPartial)
        assertNull(saved1.warning)

        // --- Subcase 2: Attempt 1 redirects seg-a-41.m4s -> external audio and is NEVER retried -> isPartial == true! ---
        redirectSeg41ToAudio.set(true)
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(factory, hub2, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee2.createDataSource(), masterUrl)
        simulatePlayerReadToEof(tee2.createDataSource(), audioPlaylistUrl)
        simulatePlayerReadToEof(tee2.createDataSource(), videoPlaylistUrl)

        val provider2 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub2.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub2.detachListener(listener) }, boot)
            }
        }
        var file2: File? = null
        val rec2 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { file2 = it },
            tapProvider = provider2
        )
        val (room2, stream2) = sampleHlsRoomAndStream(videoPlaylistUrl)
        rec2.startRecording(room2, stream2)

        simulatePlayerReadToEof(tee2.createDataSource(), seg41Url)
        simulatePlayerReadToEof(tee2.createDataSource(), seg42Url)

        awaitCondition(timeoutMs = 2_500L) { rec2.activeBytesWritten >= "REAL_VIDEO_42".length.toLong() }
        val saved2 = rec2.stopRecording(rec2.prepareStop())
        assertNotNull(saved2)
        assertEquals("Output MUST contain ONLY seg-a-42 (zero audio bytes)", "REAL_VIDEO_42", file2!!.readText())
        assertTrue("Unretried redirect conflict MUST mark Saved(isPartial = true)", saved2!!.isPartial)
        assertFalse("Warning must be non-blank", saved2.warning.isNullOrBlank())
    }

    @Test
    fun round12_finding6_1_evictedHistoricalInitMissingDuringFinalDrainMarksPartialAndControlStaysClean() {
        // Unit check: once writtenInitMapKey advances to init5 and init0 is evicted from cachedInitMaps,
        // isInitMapSatisfied(init0) MUST return false while isInitMapSatisfied(init5) remains true!
        val tracker = HlsSegmentTracker()
        for (i in 0..5) {
            tracker.cacheInitMap("init$i", "INIT_$i|".toByteArray())
            tracker.markInitMapWritten("init$i")
        }
        assertFalse("init0 MUST be evicted from bounded cachedInitMaps", tracker.hasCachedInitMap("init0"))
        assertEquals("init5", tracker.writtenInitMapKey)
        assertFalse(
            "Evicted historical init0 when writtenInitMapKey == init5 MUST NOT be treated as satisfied",
            tracker.isInitMapSatisfied("init0")
        )
        assertFalse(tracker.isInitMapCurrentlyAvailable("init0"))
        assertTrue("Active writtenInitMapKey init5 MUST be satisfied", tracker.isInitMapSatisfied("init5"))

        val baseUrl = "https://cdn-r12-rec-f6.example.com/live"
        val scopeKey = HlsStreamTapHub.buildTapSourceScopeKey(1L, "$baseUrl/a.m3u8")
        fun scopedKey(idx: Int): String = HlsStreamTapHub.buildScopedInitMapCacheKey(
            sourceScopeKey = scopeKey,
            sourceScopeRevision = 1L,
            rawCacheKey = "$baseUrl/init$idx.mp4"
        )

        fun makeSeg(seq: Long, initIdx: Int, payload: String) = HlsTappedSegment(
            sourceGeneration = 1L,
            url = "$baseUrl/seg$seq.m4s",
            byteRange = null,
            sequenceNumber = seq,
            partIndex = null,
            usesFmp4InitMap = true,
            initMapCacheKey = scopedKey(initIdx),
            initMapUrl = "$baseUrl/init$initIdx.mp4",
            initMapByteRange = null,
            chunks = listOf(payload.toByteArray()),
            chunkLengths = intArrayOf(payload.length),
            totalBytes = payload.length,
            sourceScopeKey = scopeKey,
            sourceScopeRevision = 1L
        )

        // --- Subcase 1: Exact Codex #6/#1 repro ---
        // Write init0..init5 + SEG0..SEG5 (init0 evicted, writtenInitMapKey == init5), then discontinuity
        // references init0 again: init0 drop arrives AND SEG6 arrives during stop/final drain -> isPartial == true!
        val listenerRef1 = AtomicReference<HlsStreamTapListener?>(null)
        val provider1 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                listenerRef1.set(listener)
                val boot = HlsTapBootstrap(
                    sourceGeneration = 1L,
                    playlistKnown = true,
                    usesFmp4InitMap = true,
                    hasIncompatibleExternalAudio = false,
                    initMapCacheKey = scopedKey(0),
                    initMapUrl = "$baseUrl/init0.mp4",
                    initMapByteRange = null,
                    initMapBytes = "INIT0|".toByteArray(),
                    sourceScopeKey = scopeKey,
                    sourceScopeRevision = 1L
                )
                return HlsTapAttachment(SimpleSubscription {}, boot)
            }
        }
        var file1: File? = null
        val rec1 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 503) },
            sinkFactory = createTempSinkFactory { file1 = it },
            tapProvider = provider1
        )
        val (room1, stream1) = sampleHlsRoomAndStream("$baseUrl/a.m3u8")
        rec1.startRecording(room1, stream1)
        val listener1 = listenerRef1.get()!!

        val expectedPrefix = StringBuilder()
        for (i in 0..5) {
            if (i > 0) {
                listener1.onInitSegment(1L, scopedKey(i), "$baseUrl/init$i.mp4", null, "INIT$i|".toByteArray())
            }
            listener1.onMediaSegment(makeSeg(seq = i.toLong(), initIdx = i, payload = "SEG$i|"))
            expectedPrefix.append("INIT$i|SEG$i|")
        }
        awaitCondition(timeoutMs = 2_500L) { rec1.activeBytesWritten >= expectedPrefix.length.toLong() }

        // Discontinuity references evicted init0 again: init0 drop fails AND SEG6 is queued right at stop/final drain!
        listener1.onMediaSegmentDropped(
            sourceGeneration = 1L,
            reason = HlsStreamTapHub.encodeDropReason("共享 HLS 初始化分片打开失败（HTTP 503）", "init:${scopedKey(0)}"),
            sourceScopeRevision = 1L
        )
        listener1.onMediaSegment(makeSeg(seq = 6L, initIdx = 0, payload = "SEG6|"))
        val saved1 = rec1.stopRecording(rec1.prepareStop())
        assertNotNull(saved1)
        assertEquals("SEG6 MUST NOT be written without init0", expectedPrefix.toString(), file1!!.readText())
        assertTrue("Missing evicted init0 + dropped SEG6 during stop MUST mark isPartial == true", saved1!!.isPartial)
        assertFalse("Partial warning MUST be non-blank", saved1.warning.isNullOrBlank())

        // --- Subcase 2: Even WITHOUT prior init0 drop event, SEG6 arriving during final drain with evicted init0 MUST mark isPartial == true! ---
        val listenerRef2 = AtomicReference<HlsStreamTapListener?>(null)
        val provider2 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                listenerRef2.set(listener)
                val boot = HlsTapBootstrap(
                    sourceGeneration = 1L,
                    playlistKnown = true,
                    usesFmp4InitMap = true,
                    hasIncompatibleExternalAudio = false,
                    initMapCacheKey = scopedKey(0),
                    initMapUrl = "$baseUrl/init0.mp4",
                    initMapByteRange = null,
                    initMapBytes = "INIT0|".toByteArray(),
                    sourceScopeKey = scopeKey,
                    sourceScopeRevision = 1L
                )
                return HlsTapAttachment(SimpleSubscription {}, boot)
            }
        }
        var file2: File? = null
        val rec2 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 503) },
            sinkFactory = createTempSinkFactory { file2 = it },
            tapProvider = provider2
        )
        rec2.startRecording(room1, stream1)
        val listener2 = listenerRef2.get()!!
        for (i in 0..5) {
            if (i > 0) {
                listener2.onInitSegment(1L, scopedKey(i), "$baseUrl/init$i.mp4", null, "INIT$i|".toByteArray())
            }
            listener2.onMediaSegment(makeSeg(seq = i.toLong(), initIdx = i, payload = "SEG$i|"))
        }
        awaitCondition(timeoutMs = 2_500L) { rec2.activeBytesWritten >= expectedPrefix.length.toLong() }

        // Enqueue SEG6 right before stop with NO prior init0 drop event
        listener2.onMediaSegment(makeSeg(seq = 6L, initIdx = 0, payload = "SEG6|"))
        val saved2 = rec2.stopRecording(rec2.prepareStop())
        assertNotNull(saved2)
        assertEquals("SEG6 MUST NOT be written without init0", expectedPrefix.toString(), file2!!.readText())
        assertTrue("Silent drop of SEG6 due to missing evicted init0 during final drain MUST mark isPartial == true", saved2!!.isPartial)
        assertFalse("Partial warning MUST be non-blank", saved2.warning.isNullOrBlank())

        // --- Subcase 3 (Control): Duplicate failure of currently-active init5 still returns isPartial == false! ---
        val listenerRef3 = AtomicReference<HlsStreamTapListener?>(null)
        val provider3 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                listenerRef3.set(listener)
                val boot = HlsTapBootstrap(
                    sourceGeneration = 1L,
                    playlistKnown = true,
                    usesFmp4InitMap = true,
                    hasIncompatibleExternalAudio = false,
                    initMapCacheKey = scopedKey(0),
                    initMapUrl = "$baseUrl/init0.mp4",
                    initMapByteRange = null,
                    initMapBytes = "INIT0|".toByteArray(),
                    sourceScopeKey = scopeKey,
                    sourceScopeRevision = 1L
                )
                return HlsTapAttachment(SimpleSubscription {}, boot)
            }
        }
        var file3: File? = null
        val rec3 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 503) },
            sinkFactory = createTempSinkFactory { file3 = it },
            tapProvider = provider3
        )
        rec3.startRecording(room1, stream1)
        val listener3 = listenerRef3.get()!!
        for (i in 0..5) {
            if (i > 0) {
                listener3.onInitSegment(1L, scopedKey(i), "$baseUrl/init$i.mp4", null, "INIT$i|".toByteArray())
            }
            listener3.onMediaSegment(makeSeg(seq = i.toLong(), initIdx = i, payload = "SEG$i|"))
        }
        awaitCondition(timeoutMs = 2_500L) { rec3.activeBytesWritten >= expectedPrefix.length.toLong() }

        listener3.onMediaSegmentDropped(
            sourceGeneration = 1L,
            reason = HlsStreamTapHub.encodeDropReason("重复 init5 失败", "init:${scopedKey(5)}"),
            sourceScopeRevision = 1L
        )
        listener3.onMediaSegment(makeSeg(seq = 6L, initIdx = 5, payload = "SEG6_CTRL|"))
        val expectedCtrl = expectedPrefix.toString() + "SEG6_CTRL|"
        awaitCondition(timeoutMs = 2_500L) { rec3.activeBytesWritten >= expectedCtrl.length.toLong() }
        val saved3 = rec3.stopRecording(rec3.prepareStop())
        assertNotNull(saved3)
        assertEquals(expectedCtrl, file3!!.readText())
        assertFalse("Duplicate failure of active init5 MUST remain isPartial == false", saved3!!.isPartial)
        assertNull(saved3.warning)
    }

    @Test
    fun round12_finding7B_inFlightMasterAAudioDoesNotPoisonMasterBRecorderEndToEnd() {
        val baseUrl = "https://cdn-r12-rec-f7b.example.com/live"
        val masterA = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_a",NAME="ExtShared",DEFAULT=YES,URI="shared-audio.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=4500000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2",AUDIO="grp_a"
            demux-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            muxed-a.m3u8
        """.trimIndent()
        val masterB = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_b",NAME="MuxedDefault",DEFAULT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_b",NAME="OptionalShared",DEFAULT=NO,URI="shared-audio.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="grp_b"
            mixed-b.m3u8
        """.trimIndent()
        val sharedAudio = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:1.0,\naud-1.aac"
        val mixedB = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:50
            #EXTINF:1.0,
            seg-b-50.ts
            #EXTINF:1.0,
            seg-b-51.ts
        """.trimIndent()
        val resources = mapOf(
            "$baseUrl/master-a.m3u8" to masterA.toByteArray(),
            "$baseUrl/master-b.m3u8" to masterB.toByteArray(),
            "$baseUrl/shared-audio.m3u8" to sharedAudio.toByteArray(),
            "$baseUrl/mixed-b.m3u8" to mixedB.toByteArray(),
            "$baseUrl/seg-b-50.ts" to "MASTER_B_50|".toByteArray(),
            "$baseUrl/seg-b-51.ts" to "MASTER_B_51".toByteArray()
        )

        val hub = HlsStreamTapHub()
        val tee = TeeingHlsDataSource.Factory(InMemoryHlsDataSourceFactory(resources), hub, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/master-a.m3u8")

        // Open shared-audio.m3u8 under Master A and pause mid-read
        val staleAudioDs = tee.createDataSource()
        staleAudioDs.open(buildPureJvmDataSpec("$baseUrl/shared-audio.m3u8"))
        val scratch = ByteArray(64)
        assertTrue(staleAudioDs.read(scratch, 0, 8) > 0)

        // Switch to Master B and commit mixed-b.m3u8 (muxed default audio)
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/master-b.m3u8")
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/mixed-b.m3u8")
        assertFalse(hub.hasIncompatibleExternalAudio)

        val fallbackRequests = AtomicInteger(0)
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
                fallbackRequests.incrementAndGet()
                errorResponse(req, 500)
            },
            sinkFactory = createTempSinkFactory { writtenFile = it },
            tapProvider = provider
        )
        val (room, stream) = sampleHlsRoomAndStream("$baseUrl/mixed-b.m3u8")
        recorder.startRecording(room, stream)

        // Release paused Master A shared-audio.m3u8 -> MUST NOT abort Master B recording!
        while (staleAudioDs.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        staleAudioDs.close()
        assertFalse(hub.hasIncompatibleExternalAudio)

        // Master B video segments record cleanly over shared tap with 0 fallback requests!
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/seg-b-50.ts")
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/seg-b-51.ts")
        val expected = "MASTER_B_50|MASTER_B_51"
        awaitCondition(timeoutMs = 2_500L) { recorder.activeBytesWritten >= expected.length.toLong() }
        val saved = recorder.stopRecording(recorder.prepareStop())
        assertNotNull(saved)
        assertEquals(expected, writtenFile!!.readText())
        assertFalse(saved!!.isPartial)
        assertNull(saved.warning)
        assertEquals(0, fallbackRequests.get())
    }

    @Test
    fun round12_finding2_7C_aliasInitRedirectingToExactMediaWritesInitAndMediaCleanlyEndToEnd() {
        val playlistUrl = "https://streams.test/live.m3u8"
        val initUrl = "https://streams.test/init.m4s"
        val seg44Url = "https://streams.test/seg-44.m4s"
        val aliasInitUrl = "https://alias.test/init.m4s"
        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:44
            #EXT-X-MAP:URI="$initUrl"
            #EXTINF:1.0,
            $seg44Url
        """.trimIndent()
        val resources = mapOf(
            playlistUrl to playlist.toByteArray(),
            initUrl to "REAL_INIT|".toByteArray(),
            seg44Url to "SEG_44_DATA".toByteArray()
        )
        val factory = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var finalUrl: String = ""
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String get() = finalUrl
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    val reqUrl = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    finalUrl = if (reqUrl == aliasInitUrl) seg44Url else reqUrl
                    data = resources[finalUrl] ?: throw IOException("404: $finalUrl")
                    pos = 0
                    return data.size.toLong()
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val n = minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, n)
                    pos += n
                    return n
                }
                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                }
            }
        }

        val hub = HlsStreamTapHub()
        val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee.createDataSource(), playlistUrl)
        simulatePlayerReadToEof(tee.createDataSource(), initUrl)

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
        val (room, stream) = sampleHlsRoomAndStream(playlistUrl)
        recorder.startRecording(room, stream)

        // Open alias.test/init.m4s redirecting to exact streams.test/seg-44.m4s -> writes REAL_INIT|SEG_44_DATA!
        simulatePlayerReadToEof(tee.createDataSource(), aliasInitUrl)
        val expected = "REAL_INIT|SEG_44_DATA"
        awaitCondition(timeoutMs = 2_500L) { recorder.activeBytesWritten >= expected.length.toLong() }
        val saved = recorder.stopRecording(recorder.prepareStop())
        assertNotNull(saved)
        assertEquals(expected, writtenFile!!.readText())
        assertFalse(saved!!.isPartial)
        assertNull(saved.warning)
    }

    @Test
    fun round12_finding7A_delayedMixedBExclusiveAudioFinishingBeforeBAbortsRecorderWithExternalAudioError() {
        val baseUrl = "https://cdn-r12-rec-f7a.example.com/live"
        val master = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_b",NAME="MuxedDefault",DEFAULT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_b",NAME="ExclusiveB",DEFAULT=NO,URI="audio-b.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            muxed-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="grp_b"
            mixed-b.m3u8
        """.trimIndent()
        val muxedA = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:1.0,\nseg-a-1.ts"
        val mixedB = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:10\n#EXTINF:1.0,\nseg-b-10.ts"
        val audioB = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:10\n#EXTINF:1.0,\naud-b-10.aac"
        val resources = mapOf(
            "$baseUrl/master.m3u8" to master.toByteArray(),
            "$baseUrl/muxed-a.m3u8" to muxedA.toByteArray(),
            "$baseUrl/mixed-b.m3u8" to mixedB.toByteArray(),
            "$baseUrl/seg-b-10.ts" to "SILENT_B_VIDEO".toByteArray(),
            "$baseUrl/audio-b.m3u8" to audioB.toByteArray(),
            "$baseUrl/aud-b-10.aac" to "AUD_B_10".toByteArray()
        )

        val hub = HlsStreamTapHub()
        val tee = TeeingHlsDataSource.Factory(InMemoryHlsDataSourceFactory(resources), hub, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/master.m3u8")
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/muxed-a.m3u8")

        val listenerRef = AtomicReference<HlsStreamTapListener?>(null)
        val provider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                listenerRef.set(listener)
                val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
            }
        }
        val recorder = LiveStreamRecorder(
            callFactory = fakeCallFactory { req ->
                if (req.url.encodedPath.endsWith("/mixed-b.m3u8")) textResponse(req, mixedB) else errorResponse(req, 404)
            },
            sinkFactory = createTempSinkFactory {},
            tapProvider = provider
        )
        val (room, stream) = sampleHlsRoomAndStream("$baseUrl/mixed-b.m3u8")
        recorder.startRecording(room, stream)
        awaitCondition(timeoutMs = 2_000L) { listenerRef.get() != null }

        // Open delayed mixed B, finish B's exclusive audio-b.m3u8 + aud-b-10.aac first, then finish mixed B!
        val delayedB = tee.createDataSource()
        delayedB.open(buildPureJvmDataSpec("$baseUrl/mixed-b.m3u8"))
        val scratch = ByteArray(64)
        assertTrue(delayedB.read(scratch, 0, 8) > 0)
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/audio-b.m3u8")
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/aud-b-10.aac")
        while (delayedB.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        delayedB.close()

        assertTrue(hub.hasIncompatibleExternalAudio)
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/seg-b-10.ts")
        awaitFinished(recorder, timeoutMs = 4_000L)
        val finalState = recorder.state.value
        assertTrue("Expected Failed with external audio error, got $finalState", finalState is RecordingState.Failed)
        assertTrue((finalState as RecordingState.Failed).reason.contains("分离音轨"))
    }

    @Test
    fun round13_finding2_7C_sameRoleRedirectSeg41ToSeg42AndInitAToInitBRecoversOnRetryAndFlagsPartialWithoutRetry() {
        val baseUrl = "https://cdn-r13-rec-f2a.example.com/live"
        val playlistUrl = "$baseUrl/live.m3u8"
        val initAUrl = "$baseUrl/init-a.m4s"
        val initBUrl = "$baseUrl/init-b.m4s"
        val seg41Url = "$baseUrl/seg-41.m4s"
        val seg42Url = "$baseUrl/seg-42.m4s"
        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-MAP:URI="$initAUrl"
            #EXTINF:1.0,
            $seg41Url
            #EXT-X-DISCONTINUITY
            #EXT-X-MAP:URI="$initBUrl"
            #EXTINF:1.0,
            $seg42Url
        """.trimIndent()

        val redirectInitA = AtomicBoolean(true)
        val redirectSeg41 = AtomicBoolean(true)
        val resources = mapOf(
            playlistUrl to playlist.toByteArray(),
            initAUrl to "INIT_A|".toByteArray(),
            initBUrl to "INIT_B|".toByteArray(),
            seg41Url to "REAL_SEG_41|".toByteArray(),
            seg42Url to "REAL_SEG_42".toByteArray()
        )
        val factory = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var finalUrl: String = ""
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String get() = finalUrl
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    val reqUrl = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    finalUrl = when {
                        reqUrl == initAUrl && redirectInitA.get() -> initBUrl
                        reqUrl == seg41Url && redirectSeg41.get() -> seg42Url
                        else -> reqUrl
                    }
                    data = resources[finalUrl] ?: throw IOException("404: $finalUrl")
                    pos = 0
                    return data.size.toLong()
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val n = minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, n)
                    pos += n
                    return n
                }
                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                }
            }
        }

        // Subcase 1: init-a -> init-b AND seg41 -> seg42 both redirect on attempt 1, then retry cleanly ->
        //            output contains real INIT_A + REAL_SEG_41 + INIT_B + REAL_SEG_42 with isPartial == false!
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(factory, hub1, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee1.createDataSource(), playlistUrl)
        val provider1 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub1.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub1.detachListener(listener) }, boot)
            }
        }
        var file1: File? = null
        val rec1 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { file1 = it },
            tapProvider = provider1
        )
        val (room, stream) = sampleHlsRoomAndStream(playlistUrl)
        rec1.startRecording(room, stream)

        // Redirected attempts MUST emit recoverable keyed drops and MUST NOT write wrong bytes or poison dedup!
        simulatePlayerReadToEof(tee1.createDataSource(), initAUrl)
        simulatePlayerReadToEof(tee1.createDataSource(), seg41Url)

        // Clean retries MUST clear recoverable gaps and write real bytes!
        redirectInitA.set(false)
        redirectSeg41.set(false)
        simulatePlayerReadToEof(tee1.createDataSource(), initAUrl)
        simulatePlayerReadToEof(tee1.createDataSource(), seg41Url)
        simulatePlayerReadToEof(tee1.createDataSource(), initBUrl)
        simulatePlayerReadToEof(tee1.createDataSource(), seg42Url)

        val expected1 = "INIT_A|REAL_SEG_41|INIT_B|REAL_SEG_42"
        awaitCondition(timeoutMs = 2_500L) { rec1.activeBytesWritten >= expected1.length.toLong() }
        val saved1 = rec1.stopRecording(rec1.prepareStop())
        assertNotNull(saved1)
        assertEquals(expected1, file1!!.readText())
        assertFalse("Clean retry after same-role redirects MUST finish with isPartial == false", saved1!!.isPartial)
        assertNull(saved1.warning)

        // Subcase 2: seg41 -> seg42 is NEVER retried -> output contains ONLY seg42 with isPartial == true!
        redirectInitA.set(false)
        redirectSeg41.set(true)
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(factory, hub2, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee2.createDataSource(), playlistUrl)
        val provider2 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub2.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub2.detachListener(listener) }, boot)
            }
        }
        var file2: File? = null
        val rec2 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { file2 = it },
            tapProvider = provider2
        )
        rec2.startRecording(room, stream)

        simulatePlayerReadToEof(tee2.createDataSource(), initAUrl)
        simulatePlayerReadToEof(tee2.createDataSource(), seg41Url)
        simulatePlayerReadToEof(tee2.createDataSource(), initBUrl)
        simulatePlayerReadToEof(tee2.createDataSource(), seg42Url)

        val expected2 = "INIT_B|REAL_SEG_42"
        awaitCondition(timeoutMs = 2_500L) { rec2.activeBytesWritten >= expected2.length.toLong() }
        val saved2 = rec2.stopRecording(rec2.prepareStop())
        assertNotNull(saved2)
        assertEquals(expected2, file2!!.readText())
        assertTrue("Unretried seg41->seg42 redirect MUST mark isPartial == true", saved2!!.isPartial)
        assertFalse(saved2.warning.isNullOrBlank())
    }

    @Test
    fun round13_finding6_1_stagedPartInitSwitchReEmitsInit1BeforeFull12InSharedTapAndStandalonePull() {
        val baseUrl = "https://cdn-r13-rec-f6a.example.com/live"
        val scopeKey = HlsStreamTapHub.buildTapSourceScopeKey(1L, "$baseUrl/live.m3u8")
        val init1Key = HlsStreamTapHub.buildScopedInitMapCacheKey(scopeKey, 1L, "$baseUrl/init1.mp4")
        val init2Key = HlsStreamTapHub.buildScopedInitMapCacheKey(scopeKey, 1L, "$baseUrl/init2.mp4")

        // --- Subcase 1 (Shared Tap): FULL10/init1 -> manifest-proved staged PART11/init2 -> FULL12/init1 ---
        val listenerRef = AtomicReference<HlsStreamTapListener?>(null)
        val provider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                listenerRef.set(listener)
                val boot = HlsTapBootstrap(
                    sourceGeneration = 1L,
                    playlistKnown = true,
                    usesFmp4InitMap = true,
                    hasIncompatibleExternalAudio = false,
                    initMapCacheKey = init1Key,
                    initMapUrl = "$baseUrl/init1.mp4",
                    initMapByteRange = null,
                    initMapBytes = "INIT1|".toByteArray(),
                    sourceScopeKey = scopeKey,
                    sourceScopeRevision = 1L
                )
                return HlsTapAttachment(SimpleSubscription {}, boot)
            }
        }
        var sharedFile: File? = null
        val sharedRec = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { sharedFile = it },
            tapProvider = provider
        )
        val (room, stream) = sampleHlsRoomAndStream("$baseUrl/live.m3u8")
        sharedRec.startRecording(room, stream)
        val listener = listenerRef.get()!!

        val full10Bytes = "FULL10|".toByteArray()
        listener.onMediaSegment(
            HlsTappedSegment(
                sourceGeneration = 1L,
                url = "$baseUrl/seg10.m4s",
                byteRange = null,
                sequenceNumber = 10L,
                partIndex = null,
                usesFmp4InitMap = true,
                initMapCacheKey = init1Key,
                initMapUrl = "$baseUrl/init1.mp4",
                initMapByteRange = null,
                chunks = listOf(full10Bytes),
                chunkLengths = intArrayOf(full10Bytes.size),
                totalBytes = full10Bytes.size,
                sourceScopeKey = scopeKey,
                sourceScopeRevision = 1L
            )
        )
        listener.onInitSegment(1L, init2Key, "$baseUrl/init2.mp4", null, "INIT2|".toByteArray())
        val part11Url = "$baseUrl/part11_0.m4s"
        val part11Bytes = "PART11|".toByteArray()
        listener.onMediaSegment(
            HlsTappedSegment(
                sourceGeneration = 1L,
                url = part11Url,
                byteRange = null,
                sequenceNumber = 11L,
                partIndex = 0,
                usesFmp4InitMap = true,
                initMapCacheKey = init2Key,
                initMapUrl = "$baseUrl/init2.mp4",
                initMapByteRange = null,
                chunks = listOf(part11Bytes),
                chunkLengths = intArrayOf(part11Bytes.size),
                totalBytes = part11Bytes.size,
                durationSec = 2.0,
                targetDurationSec = 2.0,
                sourceScopeKey = scopeKey,
                sourceScopeRevision = 1L
            )
        )
        listener.onPublishedSegmentPartSpecs(
            sourceGeneration = 1L,
            specs = listOf(
                HlsPublishedSegmentPartSpec(
                    sequenceNumber = 11L,
                    durationSec = 2.0,
                    expectedPartCount = 1,
                    sourceScopeKey = scopeKey,
                    expectedPartKeys = listOf(HlsPlaylistParser.normalizeSegmentDedupKey(part11Url)),
                    sourceScopeRevision = 1L
                )
            )
        )
        val full12Bytes = "FULL12|".toByteArray()
        listener.onMediaSegment(
            HlsTappedSegment(
                sourceGeneration = 1L,
                url = "$baseUrl/seg12.m4s",
                byteRange = null,
                sequenceNumber = 12L,
                partIndex = null,
                usesFmp4InitMap = true,
                initMapCacheKey = init1Key,
                initMapUrl = "$baseUrl/init1.mp4",
                initMapByteRange = null,
                chunks = listOf(full12Bytes),
                chunkLengths = intArrayOf(full12Bytes.size),
                totalBytes = full12Bytes.size,
                sourceScopeKey = scopeKey,
                sourceScopeRevision = 1L
            )
        )

        val expectedOutput = "INIT1|FULL10|INIT2|PART11|INIT1|FULL12|"
        awaitCondition(timeoutMs = 2_500L) { sharedRec.activeBytesWritten >= expectedOutput.length.toLong() }
        val savedShared = sharedRec.stopRecording(sharedRec.prepareStop())
        assertNotNull(savedShared)
        assertEquals(
            "Shared tap MUST re-emit INIT1| before FULL12| after flushing staged PART11/init2",
            expectedOutput,
            sharedFile!!.readText()
        )
        assertFalse("Manifest-proved PART11 + re-emitted INIT1 MUST finish with isPartial == false", savedShared!!.isPartial)
        assertNull(savedShared.warning)

        // --- Subcase 2 (Standalone Pull): FULL10/init1 -> staged PART11/init2 -> FULL12/init1 ---
        val pollCount = AtomicInteger(0)
        val poll1 = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:10
            #EXT-X-MAP:URI="$baseUrl/init1.mp4"
            #EXTINF:1.0,
            $baseUrl/seg10.m4s
            #EXT-X-MAP:URI="$baseUrl/init2.mp4"
            #EXT-X-PART:DURATION=1.0,URI="$baseUrl/part11_0.m4s"
        """.trimIndent()
        val poll2 = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:12
            #EXT-X-MAP:URI="$baseUrl/init1.mp4"
            #EXTINF:1.0,
            $baseUrl/seg12.m4s
            #EXT-X-ENDLIST
        """.trimIndent()
        var standaloneFile: File? = null
        val standaloneRec = LiveStreamRecorder(
            callFactory = fakeCallFactory { req ->
                when (req.url.toString()) {
                    "$baseUrl/live.m3u8" -> {
                        val n = pollCount.incrementAndGet()
                        textResponse(req, if (n == 1) poll1 else poll2)
                    }
                    "$baseUrl/init1.mp4" -> binaryResponse(req, "INIT1|".toByteArray())
                    "$baseUrl/init2.mp4" -> binaryResponse(req, "INIT2|".toByteArray())
                    "$baseUrl/seg10.m4s" -> binaryResponse(req, "FULL10|".toByteArray())
                    "$baseUrl/part11_0.m4s" -> binaryResponse(req, "PART11|".toByteArray())
                    "$baseUrl/seg12.m4s" -> binaryResponse(req, "FULL12|".toByteArray())
                    else -> errorResponse(req, 404)
                }
            },
            sinkFactory = createTempSinkFactory { standaloneFile = it },
            tapProvider = null
        )
        standaloneRec.startRecording(room, stream)
        awaitFinished(standaloneRec, timeoutMs = 5_000L)
        assertEquals(
            "Standalone pull MUST re-emit INIT1| before FULL12| after flushing staged PART11/init2",
            expectedOutput,
            standaloneFile!!.readText()
        )

        // --- Subcase 3 (Shared Tap -> Standalone Bridge with manifest proof): FULL10/init1 ->
        //     manifest-proved staged PART11/init2 -> detach -> standalone poll FULL12/init1 -> isPartial == false! ---
        val bridgeStreaming = AtomicBoolean(true)
        val bridgeListenerRef = AtomicReference<HlsStreamTapListener?>(null)
        val bridgeSubRef = AtomicReference<SimpleSubscription?>(null)
        val bridgeProvider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean =
                bridgeStreaming.get()
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                bridgeListenerRef.set(listener)
                val sub = SimpleSubscription {}
                bridgeSubRef.set(sub)
                val boot = HlsTapBootstrap(
                    sourceGeneration = 1L,
                    playlistKnown = true,
                    usesFmp4InitMap = true,
                    hasIncompatibleExternalAudio = false,
                    initMapCacheKey = init1Key,
                    initMapUrl = "$baseUrl/init1.mp4",
                    initMapByteRange = null,
                    initMapBytes = "INIT1|".toByteArray(),
                    sourceScopeKey = scopeKey,
                    sourceScopeRevision = 1L
                )
                return HlsTapAttachment(sub, boot)
            }
        }
        var bridgeFile: File? = null
        val bridgeRec = LiveStreamRecorder(
            callFactory = fakeCallFactory { req ->
                when (req.url.toString()) {
                    "$baseUrl/live.m3u8" -> textResponse(req, poll2)
                    "$baseUrl/init1.mp4" -> binaryResponse(req, "INIT1|".toByteArray())
                    "$baseUrl/init2.mp4" -> binaryResponse(req, "INIT2|".toByteArray())
                    "$baseUrl/seg12.m4s" -> binaryResponse(req, "FULL12|".toByteArray())
                    else -> errorResponse(req, 404)
                }
            },
            sinkFactory = createTempSinkFactory { bridgeFile = it },
            tapProvider = bridgeProvider
        )
        bridgeRec.startRecording(room, stream)
        val bridgeListener = bridgeListenerRef.get()!!
        bridgeListener.onMediaSegment(
            HlsTappedSegment(
                sourceGeneration = 1L,
                url = "$baseUrl/seg10.m4s",
                byteRange = null,
                sequenceNumber = 10L,
                partIndex = null,
                usesFmp4InitMap = true,
                initMapCacheKey = init1Key,
                initMapUrl = "$baseUrl/init1.mp4",
                initMapByteRange = null,
                chunks = listOf(full10Bytes),
                chunkLengths = intArrayOf(full10Bytes.size),
                totalBytes = full10Bytes.size,
                sourceScopeKey = scopeKey,
                sourceScopeRevision = 1L
            )
        )
        bridgeListener.onInitSegment(1L, init2Key, "$baseUrl/init2.mp4", null, "INIT2|".toByteArray())
        bridgeListener.onMediaSegment(
            HlsTappedSegment(
                sourceGeneration = 1L,
                url = part11Url,
                byteRange = null,
                sequenceNumber = 11L,
                partIndex = 0,
                usesFmp4InitMap = true,
                initMapCacheKey = init2Key,
                initMapUrl = "$baseUrl/init2.mp4",
                initMapByteRange = null,
                chunks = listOf(part11Bytes),
                chunkLengths = intArrayOf(part11Bytes.size),
                totalBytes = part11Bytes.size,
                durationSec = 2.0,
                targetDurationSec = 2.0,
                sourceScopeKey = scopeKey,
                sourceScopeRevision = 1L
            )
        )
        bridgeListener.onPublishedSegmentPartSpecs(
            sourceGeneration = 1L,
            specs = listOf(
                HlsPublishedSegmentPartSpec(
                    sequenceNumber = 11L,
                    durationSec = 2.0,
                    expectedPartCount = 1,
                    sourceScopeKey = scopeKey,
                    expectedPartKeys = listOf(HlsPlaylistParser.normalizeSegmentDedupKey(part11Url)),
                    sourceScopeRevision = 1L
                )
            )
        )
        awaitCondition(timeoutMs = 2_000L) { bridgeRec.activeBytesWritten >= "INIT1|FULL10|".length.toLong() }
        // Detach tap so standalone bridge polls poll2 (FULL12/init1) on the SAME scope!
        bridgeStreaming.set(false)
        bridgeSubRef.get()?.close()
        bridgeListener.onTapDetached("pause")

        awaitFinished(bridgeRec, timeoutMs = 5_000L)
        val bridgeState = bridgeRec.state.value
        assertTrue("Expected Saved, got $bridgeState", bridgeState is RecordingState.Saved)
        val bridgeSaved = (bridgeState as RecordingState.Saved).item
        assertEquals(expectedOutput, bridgeFile!!.readText())
        assertFalse("Standalone bridge flushing proved PART11 and re-emitting INIT1 MUST have isPartial == false", bridgeSaved.isPartial)
        assertNull(bridgeSaved.warning)
    }

    @Test
    fun round13_finding6_1_missingInitRecoveredInsideStopDrainClearsPartialWhileUnrecoveredStaysPartial() {
        val baseUrl = "https://cdn-r13-rec-f6b.example.com/live"
        val scopeKey = HlsStreamTapHub.buildTapSourceScopeKey(1L, "$baseUrl/live.m3u8")
        val init1Key = HlsStreamTapHub.buildScopedInitMapCacheKey(scopeKey, 1L, "$baseUrl/init1.mp4")
        val init2Key = HlsStreamTapHub.buildScopedInitMapCacheKey(scopeKey, 1L, "$baseUrl/init2.mp4")

        fun makeSeg(seq: Long, initKey: String, initUrl: String, payload: String) = HlsTappedSegment(
            sourceGeneration = 1L,
            url = "$baseUrl/seg$seq.m4s",
            byteRange = null,
            sequenceNumber = seq,
            partIndex = null,
            usesFmp4InitMap = true,
            initMapCacheKey = initKey,
            initMapUrl = initUrl,
            initMapByteRange = null,
            chunks = listOf(payload.toByteArray()),
            chunkLengths = intArrayOf(payload.length),
            totalBytes = payload.length,
            sourceScopeKey = scopeKey,
            sourceScopeRevision = 1L
        )

        val (room, stream) = sampleHlsRoomAndStream("$baseUrl/live.m3u8")

        // --- Subcase 1 (Exact Codex Repro 2): Inside stop/close-barrier drain (after stopRequested == true),
        //     deliver FULL11(missing INIT2) -> INIT2 -> exact retry FULL11 -> output has INIT2|FULL11 AND isPartial == false! ---
        val listenerRef1 = AtomicReference<HlsStreamTapListener?>(null)
        val provider1 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                listenerRef1.set(listener)
                val sub = SimpleSubscription {
                    // Runs synchronously inside session.requestStop() AFTER stopRequested.set(true)
                    // and BEFORE tapQueue.markClosed() + drainHlsTapQueue(isFinalDrain = true)!
                    listener.onMediaSegment(makeSeg(11L, init2Key, "$baseUrl/init2.mp4", "FULL11|"))
                    listener.onInitSegment(1L, init2Key, "$baseUrl/init2.mp4", null, "INIT2|".toByteArray())
                    listener.onMediaSegment(makeSeg(11L, init2Key, "$baseUrl/init2.mp4", "FULL11|"))
                }
                val boot = HlsTapBootstrap(
                    sourceGeneration = 1L,
                    playlistKnown = true,
                    usesFmp4InitMap = true,
                    hasIncompatibleExternalAudio = false,
                    initMapCacheKey = init1Key,
                    initMapUrl = "$baseUrl/init1.mp4",
                    initMapByteRange = null,
                    initMapBytes = "INIT1|".toByteArray(),
                    sourceScopeKey = scopeKey,
                    sourceScopeRevision = 1L
                )
                return HlsTapAttachment(sub, boot)
            }
        }
        var file1: File? = null
        val rec1 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 503) },
            sinkFactory = createTempSinkFactory { file1 = it },
            tapProvider = provider1
        )
        rec1.startRecording(room, stream)
        listenerRef1.get()!!.onMediaSegment(makeSeg(10L, init1Key, "$baseUrl/init1.mp4", "FULL10|"))
        awaitCondition(timeoutMs = 2_500L) { rec1.activeBytesWritten >= "INIT1|FULL10|".length.toLong() }

        val saved1 = rec1.stopRecording(rec1.prepareStop())
        assertNotNull(saved1)
        assertEquals("INIT1|FULL10|INIT2|FULL11|", file1!!.readText())
        assertFalse(
            "Recovering FULL11 -> INIT2 -> FULL11 inside stop drain MUST finish with isPartial == false",
            saved1!!.isPartial
        )
        assertNull("Warning MUST be null when gap is recovered inside stop drain", saved1.warning)

        // --- Subcase 2 (Control): Unrecovered FULL11(missing INIT2) inside stop drain STILL marks isPartial == true! ---
        val listenerRef2 = AtomicReference<HlsStreamTapListener?>(null)
        val provider2 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                listenerRef2.set(listener)
                val sub = SimpleSubscription {
                    listener.onMediaSegment(makeSeg(11L, init2Key, "$baseUrl/init2.mp4", "FULL11|"))
                }
                val boot = HlsTapBootstrap(
                    sourceGeneration = 1L,
                    playlistKnown = true,
                    usesFmp4InitMap = true,
                    hasIncompatibleExternalAudio = false,
                    initMapCacheKey = init1Key,
                    initMapUrl = "$baseUrl/init1.mp4",
                    initMapByteRange = null,
                    initMapBytes = "INIT1|".toByteArray(),
                    sourceScopeKey = scopeKey,
                    sourceScopeRevision = 1L
                )
                return HlsTapAttachment(sub, boot)
            }
        }
        var file2: File? = null
        val rec2 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 503) },
            sinkFactory = createTempSinkFactory { file2 = it },
            tapProvider = provider2
        )
        rec2.startRecording(room, stream)
        listenerRef2.get()!!.onMediaSegment(makeSeg(10L, init1Key, "$baseUrl/init1.mp4", "FULL10|"))
        awaitCondition(timeoutMs = 2_500L) { rec2.activeBytesWritten >= "INIT1|FULL10|".length.toLong() }

        val saved2 = rec2.stopRecording(rec2.prepareStop())
        assertNotNull(saved2)
        assertEquals("INIT1|FULL10|", file2!!.readText())
        assertTrue(
            "Unrecovered missing-init segment inside stop drain MUST STILL mark isPartial == true",
            saved2!!.isPartial
        )
        assertFalse(saved2.warning.isNullOrBlank())
    }

    @Test
    fun round13_finding7A_endToEndRecorderIncompatibleAfterARefreshAndCompatibleDuringASharedAudioRefresh() {
        val baseUrl = "https://cdn-r13-rec-f7a.example.com/live"
        val master = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_excl",NAME="MuxedDefault",DEFAULT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_excl",NAME="ExclusiveB",DEFAULT=NO,URI="audio-b.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_shared_a",NAME="SharedAudio",DEFAULT=YES,URI="shared-audio.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_shared_b",NAME="MuxedDefault",DEFAULT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_shared_b",NAME="OptionalShared",DEFAULT=NO,URI="shared-audio.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            muxed-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="grp_excl"
            mixed-b-excl.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="grp_shared_a"
            demux-a-shared.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=4500000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2",AUDIO="grp_shared_b"
            mixed-b-shared.m3u8
        """.trimIndent()
        val muxedA = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:1.0,\nseg-a-1.ts"
        val mixedBExcl = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:10\n#EXTINF:1.0,\nseg-b-excl-10.ts"
        val audioB = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:10\n#EXTINF:1.0,\naud-b-10.aac"
        val demuxAShared = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:20\n#EXTINF:1.0,\nseg-da-20.ts"
        val mixedBShared = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:30
            #EXTINF:1.0,
            seg-b-shared-30.ts
            #EXTINF:1.0,
            seg-b-shared-31.ts
        """.trimIndent()
        val sharedAudio = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:20\n#EXTINF:1.0,\naud-s-20.aac"
        val resources = mapOf(
            "$baseUrl/master.m3u8" to master.toByteArray(),
            "$baseUrl/muxed-a.m3u8" to muxedA.toByteArray(),
            "$baseUrl/mixed-b-excl.m3u8" to mixedBExcl.toByteArray(),
            "$baseUrl/seg-b-excl-10.ts" to "SILENT_B_EXCL".toByteArray(),
            "$baseUrl/audio-b.m3u8" to audioB.toByteArray(),
            "$baseUrl/demux-a-shared.m3u8" to demuxAShared.toByteArray(),
            "$baseUrl/mixed-b-shared.m3u8" to mixedBShared.toByteArray(),
            "$baseUrl/seg-b-shared-30.ts" to "CLEAN_B_30|".toByteArray(),
            "$baseUrl/seg-b-shared-31.ts" to "CLEAN_B_31".toByteArray(),
            "$baseUrl/shared-audio.m3u8" to sharedAudio.toByteArray(),
            "$baseUrl/aud-s-20.aac" to "AUD_S_20".toByteArray()
        )

        // Subcase 1: A muxed active -> B exclusive audio-b.m3u8 completes -> A refreshes itself ->
        //            B commits -> Recorder MUST abort with external audio error!
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(InMemoryHlsDataSourceFactory(resources), hub1, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/master.m3u8")
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/muxed-a.m3u8")

        val provider1 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub1.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub1.detachListener(listener) }, boot)
            }
        }
        val rec1 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req ->
                if (req.url.encodedPath.endsWith("/mixed-b-excl.m3u8")) textResponse(req, mixedBExcl) else errorResponse(req, 404)
            },
            sinkFactory = createTempSinkFactory {},
            tapProvider = provider1
        )
        val (room1, stream1) = sampleHlsRoomAndStream("$baseUrl/mixed-b-excl.m3u8")
        rec1.startRecording(room1, stream1)
        awaitCondition(timeoutMs = 2_000L) { hub1.activeListener != null }

        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/audio-b.m3u8")
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/muxed-a.m3u8")
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/mixed-b-excl.m3u8")
        assertTrue(hub1.hasIncompatibleExternalAudio)
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/seg-b-excl-10.ts")
        awaitFinished(rec1, timeoutMs = 4_000L)
        val state1 = rec1.state.value
        assertTrue("Expected Failed(external audio), got $state1", state1 is RecordingState.Failed)
        assertTrue((state1 as RecordingState.Failed).reason.contains("分离音轨"))

        // Subcase 2: A using shared-audio active -> delayed mixed B opens -> active A refreshes
        //            shared-audio -> B commits -> Recorder records B cleanly over shared tap!
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(InMemoryHlsDataSourceFactory(resources), hub2, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/master.m3u8")
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/demux-a-shared.m3u8")
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/shared-audio.m3u8")

        val delayedB = tee2.createDataSource()
        delayedB.open(buildPureJvmDataSpec("$baseUrl/mixed-b-shared.m3u8"))
        val scratch = ByteArray(64)
        assertTrue(delayedB.read(scratch, 0, 8) > 0)

        // Active A refreshes shared-audio.m3u8 + audio segment while B is open!
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/shared-audio.m3u8")
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/aud-s-20.aac")

        // Delayed B commits -> MUST be compatible!
        while (delayedB.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        delayedB.close()
        assertFalse(hub2.hasIncompatibleExternalAudio)

        val fallbackReqs = AtomicInteger(0)
        val provider2 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub2.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub2.detachListener(listener) }, boot)
            }
        }
        var file2: File? = null
        val rec2 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req ->
                fallbackReqs.incrementAndGet()
                errorResponse(req, 500)
            },
            sinkFactory = createTempSinkFactory { file2 = it },
            tapProvider = provider2
        )
        val (room2, stream2) = sampleHlsRoomAndStream("$baseUrl/mixed-b-shared.m3u8")
        rec2.startRecording(room2, stream2)

        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/seg-b-shared-30.ts")
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/seg-b-shared-31.ts")
        val expected2 = "CLEAN_B_30|CLEAN_B_31"
        awaitCondition(timeoutMs = 2_500L) { rec2.activeBytesWritten >= expected2.length.toLong() }
        val saved2 = rec2.stopRecording(rec2.prepareStop())
        assertNotNull(saved2)
        assertEquals(expected2, file2!!.readText())
        assertFalse(saved2!!.isPartial)
        assertNull(saved2.warning)
        assertEquals(0, fallbackReqs.get())
    }

    @Test
    fun round14_finding2_6_1_p2_2_eofDiscoveredRedirectConflictMarksPartialWhenUnretriedAndClearsOnRetry() {
        val baseUrl = "https://cdn-r14-rec-p22.example.com/live"
        val playlistUrl = "$baseUrl/live.m3u8"
        val initAUrl = "$baseUrl/init-a.m4s"
        val initBUrl = "$baseUrl/init-b.m4s"
        val seg40Url = "$baseUrl/seg-40.m4s"
        val seg41Url = "$baseUrl/seg-41.m4s"
        val seg42Url = "$baseUrl/seg-42.m4s"

        val playlistV1 = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-MAP:URI="$initAUrl"
            #EXTINF:2.0,
            $seg40Url
            #EXTINF:2.0,
            $seg41Url
        """.trimIndent()
        val playlistV2 = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-MAP:URI="$initAUrl"
            #EXTINF:2.0,
            $seg40Url
            #EXTINF:2.0,
            $seg41Url
            #EXT-X-DISCONTINUITY
            #EXT-X-MAP:URI="$initBUrl"
            #EXTINF:2.0,
            $seg42Url
        """.trimIndent()

        fun runScenario(retrySeg41: Boolean): Pair<RecordedVideoItem, String> {
            var currentPlaylist = playlistV1
            val redirectSeg41 = AtomicBoolean(true)
            val resources = mapOf(
                initAUrl to "INIT_A|".toByteArray(),
                initBUrl to "INIT_B|".toByteArray(),
                seg40Url to "SEG_40|".toByteArray(),
                seg41Url to "REAL_41|".toByteArray(),
                seg42Url to "SEG_42|".toByteArray()
            )
            val factory = DataSource.Factory {
                object : DataSource, ResolvedUrlProvider {
                    private var finalUrl: String = ""
                    private var data: ByteArray = ByteArray(0)
                    private var pos: Int = 0
                    override val resolvedUrl: String get() = finalUrl
                    override fun addTransferListener(transferListener: TransferListener) = Unit
                    override fun getUri(): Uri? = null
                    override fun open(dataSpec: DataSpec): Long {
                        val reqUrl = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                        if (reqUrl == playlistUrl) {
                            finalUrl = playlistUrl
                            data = currentPlaylist.toByteArray()
                            pos = 0
                            return data.size.toLong()
                        }
                        finalUrl = if (reqUrl == seg41Url && redirectSeg41.get()) seg42Url else reqUrl
                        data = resources[finalUrl] ?: throw IOException("404: $finalUrl")
                        pos = 0
                        return data.size.toLong()
                    }
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        val rem = data.size - pos
                        if (rem <= 0) return C.RESULT_END_OF_INPUT
                        val n = minOf(length, rem)
                        System.arraycopy(data, pos, buffer, offset, n)
                        pos += n
                        return n
                    }
                    override fun close() {
                        data = ByteArray(0)
                        pos = 0
                    }
                }
            }

            val hub = HlsStreamTapHub()
            val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
            simulatePlayerReadToEof(tee.createDataSource(), playlistUrl)
            simulatePlayerReadToEof(tee.createDataSource(), initAUrl)

            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                    return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
                }
            }
            var outFile: File? = null
            val rec = LiveStreamRecorder(
                callFactory = fakeCallFactory { req -> errorResponse(req, 503) },
                sinkFactory = createTempSinkFactory { outFile = it },
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream(playlistUrl)
            rec.startRecording(room, stream)
            awaitCondition(timeoutMs = 2_000L) { hub.activeListener != null }

            simulatePlayerReadToEof(tee.createDataSource(), seg40Url)
            awaitCondition(timeoutMs = 2_500L) { rec.activeBytesWritten >= "INIT_A|SEG_40|".length.toLong() }

            // Open seg41 redirecting to unregistered seg42 and pause mid-read
            val delayedSeg41 = tee.createDataSource()
            delayedSeg41.open(buildPureJvmDataSpec(seg41Url))
            val scratch = ByteArray(64)
            assertTrue(delayedSeg41.read(scratch, 0, 3) > 0)

            // Refresh playlist registering seg42 + init-b BEFORE seg41 reaches EOF
            currentPlaylist = playlistV2
            simulatePlayerReadToEof(tee.createDataSource(), playlistUrl)
            simulatePlayerReadToEof(tee.createDataSource(), initBUrl)

            // Finish redirected seg41 EOF -> Hub rejects wrong bytes and emits recoverable keyed drop for #41
            while (delayedSeg41.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
            delayedSeg41.close()

            if (retrySeg41) {
                redirectSeg41.set(false)
                simulatePlayerReadToEof(tee.createDataSource(), seg41Url)
            }
            simulatePlayerReadToEof(tee.createDataSource(), seg42Url)

            val expected = if (retrySeg41) {
                "INIT_A|SEG_40|REAL_41|INIT_B|SEG_42|"
            } else {
                "INIT_A|SEG_40|INIT_B|SEG_42|"
            }
            awaitCondition(timeoutMs = 2_500L) { rec.activeBytesWritten >= expected.length.toLong() }
            val saved = rec.stopRecording(rec.prepareStop())
            assertNotNull(saved)
            return saved!! to outFile!!.readText()
        }

        // Subcase 1: Unretried EOF-discovered conflict MUST end with isPartial == true and NO wrong #41 bytes!
        val (unretriedSaved, unretriedBytes) = runScenario(retrySeg41 = false)
        assertEquals("INIT_A|SEG_40|INIT_B|SEG_42|", unretriedBytes)
        assertTrue("Unretried EOF-discovered redirect conflict MUST mark isPartial == true", unretriedSaved.isPartial)
        assertFalse(unretriedSaved.warning.isNullOrBlank())

        // Subcase 2: Clean retry of real #41 clears the recoverable gap and finishes with isPartial == false!
        val (retriedSaved, retriedBytes) = runScenario(retrySeg41 = true)
        assertEquals("INIT_A|SEG_40|REAL_41|INIT_B|SEG_42|", retriedBytes)
        assertFalse("Clean retry of real #41 MUST clear gap and finish with isPartial == false", retriedSaved.isPartial)
        assertNull(retriedSaved.warning)

        // Subcase 3: EOF-discovered init-a -> init-b conflict marks partial when unretried and clears on real init-a retry!
        fun runInitScenario(retryInitA: Boolean, includeMiddle: Boolean = true): Pair<RecordedVideoItem, String> {
            var currentPlaylist = playlistV1
            val redirectInitA = AtomicBoolean(true)
            val resources = mapOf(
                initAUrl to "INIT_A|".toByteArray(),
                initBUrl to "INIT_B|".toByteArray(),
                seg40Url to "SEG_40|".toByteArray(),
                seg41Url to "SEG_41|".toByteArray(),
                seg42Url to "SEG_42|".toByteArray()
            )
            val factory = DataSource.Factory {
                object : DataSource, ResolvedUrlProvider {
                    private var finalUrl: String = ""
                    private var data: ByteArray = ByteArray(0)
                    private var pos: Int = 0
                    override val resolvedUrl: String get() = finalUrl
                    override fun addTransferListener(transferListener: TransferListener) = Unit
                    override fun getUri(): Uri? = null
                    override fun open(dataSpec: DataSpec): Long {
                        val reqUrl = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                        if (reqUrl == playlistUrl) {
                            finalUrl = playlistUrl
                            data = currentPlaylist.toByteArray()
                            pos = 0
                            return data.size.toLong()
                        }
                        finalUrl = if (reqUrl == initAUrl && redirectInitA.get()) initBUrl else reqUrl
                        data = resources[finalUrl] ?: throw IOException("404: $finalUrl")
                        pos = 0
                        return data.size.toLong()
                    }
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        val rem = data.size - pos
                        if (rem <= 0) return C.RESULT_END_OF_INPUT
                        val n = minOf(length, rem)
                        System.arraycopy(data, pos, buffer, offset, n)
                        pos += n
                        return n
                    }
                    override fun close() {
                        data = ByteArray(0)
                        pos = 0
                    }
                }
            }

            val hub = HlsStreamTapHub()
            val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
            simulatePlayerReadToEof(tee.createDataSource(), playlistUrl)

            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                    return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
                }
            }
            var outFile: File? = null
            val rec = LiveStreamRecorder(
                callFactory = fakeCallFactory { req -> errorResponse(req, 503) },
                sinkFactory = createTempSinkFactory { outFile = it },
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream(playlistUrl)
            rec.startRecording(room, stream)
            awaitCondition(timeoutMs = 2_000L) { hub.activeListener != null }

            // Open init-a redirecting to unregistered init-b and pause mid-read
            val delayedInitA = tee.createDataSource()
            delayedInitA.open(buildPureJvmDataSpec(initAUrl))
            val scratch = ByteArray(64)
            assertTrue(delayedInitA.read(scratch, 0, 3) > 0)

            // Refresh playlist registering init-b + seg42 BEFORE init-a reaches EOF
            currentPlaylist = playlistV2
            simulatePlayerReadToEof(tee.createDataSource(), playlistUrl)

            // Finish redirected init-a EOF -> Hub rejects wrong bytes and emits recoverable keyed drop for init-a
            while (delayedInitA.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
            delayedInitA.close()

            if (retryInitA) {
                redirectInitA.set(false)
                simulatePlayerReadToEof(tee.createDataSource(), initAUrl)
                simulatePlayerReadToEof(tee.createDataSource(), seg40Url)
                if (includeMiddle) simulatePlayerReadToEof(tee.createDataSource(), seg41Url)
            }
            simulatePlayerReadToEof(tee.createDataSource(), initBUrl)
            simulatePlayerReadToEof(tee.createDataSource(), seg42Url)

            val expected = when {
                !retryInitA -> "INIT_B|SEG_42|"
                includeMiddle -> "INIT_A|SEG_40|SEG_41|INIT_B|SEG_42|"
                else -> "INIT_A|SEG_40|INIT_B|SEG_42|"
            }
            awaitCondition(timeoutMs = 2_500L) { rec.activeBytesWritten >= expected.length.toLong() }
            val saved = rec.stopRecording(rec.prepareStop())
            assertNotNull(saved)
            return saved!! to outFile!!.readText()
        }

        val (unretriedInitSaved, unretriedInitBytes) = runInitScenario(retryInitA = false)
        assertEquals("INIT_B|SEG_42|", unretriedInitBytes)
        assertTrue("Unretried EOF-discovered init-a conflict MUST mark isPartial == true", unretriedInitSaved.isPartial)
        assertFalse(unretriedInitSaved.warning.isNullOrBlank())

        val (retriedInitSaved, retriedInitBytes) = runInitScenario(retryInitA = true)
        assertEquals("INIT_A|SEG_40|SEG_41|INIT_B|SEG_42|", retriedInitBytes)
        assertFalse("Clean retry of real init-a MUST clear init gap and finish with isPartial == false", retriedInitSaved.isPartial)
        assertNull(retriedInitSaved.warning)

        // Retrying init A does not fill the separate hole at media sequence 41.
        val (missingMiddle, missingBytes) = runInitScenario(retryInitA = true, includeMiddle = false)
        assertEquals("INIT_A|SEG_40|INIT_B|SEG_42|", missingBytes)
        assertTrue(missingMiddle.isPartial)
        assertFalse(missingMiddle.warning.isNullOrBlank())
    }

    @Test
    fun round14_finding6_1_p2_3_stopDrainOutOfOrderLateRetryDoesNotAppendAfterNewerSequenceOrClearGap() {
        val baseUrl = "https://cdn-r14-rec-p23.example.com/live"
        val scopeKey = HlsStreamTapHub.buildTapSourceScopeKey(1L, "$baseUrl/live.m3u8")
        val init1Key = HlsStreamTapHub.buildScopedInitMapCacheKey(scopeKey, 1L, "$baseUrl/init1.mp4")
        val init2Key = HlsStreamTapHub.buildScopedInitMapCacheKey(scopeKey, 1L, "$baseUrl/init2.mp4")

        fun makeFull(seq: Long, initKey: String, initUrl: String, payload: String) = HlsTappedSegment(
            sourceGeneration = 1L,
            url = "$baseUrl/seg$seq.m4s",
            byteRange = null,
            sequenceNumber = seq,
            partIndex = null,
            usesFmp4InitMap = true,
            initMapCacheKey = initKey,
            initMapUrl = initUrl,
            initMapByteRange = null,
            chunks = listOf(payload.toByteArray()),
            chunkLengths = intArrayOf(payload.length),
            totalBytes = payload.length,
            sourceScopeKey = scopeKey,
            sourceScopeRevision = 1L
        )

        fun makePart(seq: Long, partIndex: Int, initKey: String, initUrl: String, payload: String) = HlsTappedSegment(
            sourceGeneration = 1L,
            url = "$baseUrl/seg${seq}_p$partIndex.m4s",
            byteRange = null,
            sequenceNumber = seq,
            partIndex = partIndex,
            usesFmp4InitMap = true,
            initMapCacheKey = initKey,
            initMapUrl = initUrl,
            initMapByteRange = null,
            chunks = listOf(payload.toByteArray()),
            chunkLengths = intArrayOf(payload.length),
            totalBytes = payload.length,
            durationSec = 1.0,
            targetDurationSec = 2.0,
            sourceScopeKey = scopeKey,
            sourceScopeRevision = 1L
        )

        val (room, stream) = sampleHlsRoomAndStream("$baseUrl/live.m3u8")

        // --- Subcase 1 (Exact Codex Round 13 P2-3 Repro): FULL10 -> stop drain delivers missing-init FULL11,
        //     FULL12(INIT1), INIT2, late retry FULL11 -> MUST stay monotonic INIT1|FULL10|FULL12| AND isPartial == true! ---
        val listenerRef1 = AtomicReference<HlsStreamTapListener?>(null)
        val provider1 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                listenerRef1.set(listener)
                val sub = SimpleSubscription {
                    listener.onMediaSegment(makeFull(11L, init2Key, "$baseUrl/init2.mp4", "FULL11|"))
                    listener.onMediaSegment(makeFull(12L, init1Key, "$baseUrl/init1.mp4", "FULL12|"))
                    listener.onInitSegment(1L, init2Key, "$baseUrl/init2.mp4", null, "INIT2|".toByteArray())
                    listener.onMediaSegment(makeFull(11L, init2Key, "$baseUrl/init2.mp4", "FULL11|"))
                }
                val boot = HlsTapBootstrap(
                    sourceGeneration = 1L,
                    playlistKnown = true,
                    usesFmp4InitMap = true,
                    hasIncompatibleExternalAudio = false,
                    initMapCacheKey = init1Key,
                    initMapUrl = "$baseUrl/init1.mp4",
                    initMapByteRange = null,
                    initMapBytes = "INIT1|".toByteArray(),
                    sourceScopeKey = scopeKey,
                    sourceScopeRevision = 1L
                )
                return HlsTapAttachment(sub, boot)
            }
        }
        var file1: File? = null
        val rec1 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 503) },
            sinkFactory = createTempSinkFactory { file1 = it },
            tapProvider = provider1
        )
        rec1.startRecording(room, stream)
        listenerRef1.get()!!.onMediaSegment(makeFull(10L, init1Key, "$baseUrl/init1.mp4", "FULL10|"))
        awaitCondition(timeoutMs = 2_500L) { rec1.activeBytesWritten >= "INIT1|FULL10|".length.toLong() }

        val saved1 = rec1.stopRecording(rec1.prepareStop())
        assertNotNull(saved1)
        assertEquals(
            "Late out-of-order retry FULL11 MUST NOT be appended after newer committed FULL12",
            "INIT1|FULL10|FULL12|",
            file1!!.readText()
        )
        assertTrue(
            "Skipped #11 gap MUST remain unresolved so result is Saved(isPartial = true)",
            saved1!!.isPartial
        )
        assertFalse("Warning MUST be non-blank when #11 was skipped", saved1.warning.isNullOrBlank())

        // --- Subcase 2 (LL-HLS Part Variant): FULL10 -> stop drain delivers missing-init PART11.0,
        //     FULL12(INIT1), INIT2, late retry PART11.0 -> MUST stay monotonic INIT1|FULL10|FULL12| AND isPartial == true! ---
        val listenerRef2 = AtomicReference<HlsStreamTapListener?>(null)
        val provider2 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                listenerRef2.set(listener)
                val sub = SimpleSubscription {
                    listener.onMediaSegment(makePart(11L, 0, init2Key, "$baseUrl/init2.mp4", "PART11_0|"))
                    listener.onMediaSegment(makeFull(12L, init1Key, "$baseUrl/init1.mp4", "FULL12|"))
                    listener.onInitSegment(1L, init2Key, "$baseUrl/init2.mp4", null, "INIT2|".toByteArray())
                    listener.onMediaSegment(makePart(11L, 0, init2Key, "$baseUrl/init2.mp4", "PART11_0|"))
                }
                val boot = HlsTapBootstrap(
                    sourceGeneration = 1L,
                    playlistKnown = true,
                    usesFmp4InitMap = true,
                    hasIncompatibleExternalAudio = false,
                    initMapCacheKey = init1Key,
                    initMapUrl = "$baseUrl/init1.mp4",
                    initMapByteRange = null,
                    initMapBytes = "INIT1|".toByteArray(),
                    sourceScopeKey = scopeKey,
                    sourceScopeRevision = 1L
                )
                return HlsTapAttachment(sub, boot)
            }
        }
        var file2: File? = null
        val rec2 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 503) },
            sinkFactory = createTempSinkFactory { file2 = it },
            tapProvider = provider2
        )
        rec2.startRecording(room, stream)
        listenerRef2.get()!!.onMediaSegment(makeFull(10L, init1Key, "$baseUrl/init1.mp4", "FULL10|"))
        awaitCondition(timeoutMs = 2_500L) { rec2.activeBytesWritten >= "INIT1|FULL10|".length.toLong() }

        val saved2 = rec2.stopRecording(rec2.prepareStop())
        assertNotNull(saved2)
        assertEquals(
            "Late out-of-order retry PART11.0 MUST NOT be staged/appended after newer committed FULL12",
            "INIT1|FULL10|FULL12|",
            file2!!.readText()
        )
        assertTrue(saved2!!.isPartial)
        assertFalse(saved2.warning.isNullOrBlank())
    }

    @Test
    fun round14_finding2_7_p1_3_and_p2_4_endToEndRecorderAbortsExternalAudioDespiteARefreshOrUnrelatedMasterEdit() {
        val baseUrl = "https://cdn-r14-rec-f7.example.com/live"

        // --- Subcase 1 (P1-3 Repro 2 end-to-end): Active muxed A -> delayed mixed B opens ->
        //     B exclusive audio finishes -> A self-refreshes -> B commits -> Recorder aborts with external audio error! ---
        val masterP13 = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_b",NAME="MuxedDefault",DEFAULT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_b",NAME="ExclusiveB",DEFAULT=NO,URI="audio-b.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            muxed-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="grp_b"
            mixed-b.m3u8
        """.trimIndent()
        val muxedA1 = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:1.0,\nseg-a-1.ts"
        val muxedA2 = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:2\n#EXTINF:1.0,\nseg-a-2.ts"
        val mixedB = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:20\n#EXTINF:1.0,\nseg-b-20.ts"
        val audioB = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:20\n#EXTINF:1.0,\naud-b-20.aac"

        var currentA = muxedA1
        val factory1 = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var url: String = ""
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String get() = url
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    url = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    data = when (url) {
                        "$baseUrl/master.m3u8" -> masterP13.toByteArray()
                        "$baseUrl/muxed-a.m3u8" -> currentA.toByteArray()
                        "$baseUrl/mixed-b.m3u8" -> mixedB.toByteArray()
                        "$baseUrl/audio-b.m3u8" -> audioB.toByteArray()
                        "$baseUrl/seg-b-20.ts" -> "VIDEO_ONLY_B20".toByteArray()
                        else -> throw IOException("404: $url")
                    }
                    pos = 0
                    return data.size.toLong()
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val n = minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, n)
                    pos += n
                    return n
                }
                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                }
            }
        }
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(factory1, hub1, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/master.m3u8")
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/muxed-a.m3u8")

        val provider1 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub1.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub1.detachListener(listener) }, boot)
            }
        }
        val rec1 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req ->
                if (req.url.encodedPath.endsWith("/mixed-b.m3u8")) textResponse(req, mixedB) else errorResponse(req, 404)
            },
            sinkFactory = createTempSinkFactory {},
            tapProvider = provider1
        )
        val (room1, stream1) = sampleHlsRoomAndStream("$baseUrl/mixed-b.m3u8")
        rec1.startRecording(room1, stream1)
        awaitCondition(timeoutMs = 2_000L) { hub1.activeListener != null }

        val delayedB = tee1.createDataSource()
        delayedB.open(buildPureJvmDataSpec("$baseUrl/mixed-b.m3u8"))
        val scratch = ByteArray(64)
        assertTrue(delayedB.read(scratch, 0, 12) > 0)

        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/audio-b.m3u8")
        currentA = muxedA2
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/muxed-a.m3u8")

        while (delayedB.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        delayedB.close()
        assertTrue(hub1.hasIncompatibleExternalAudio)

        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/seg-b-20.ts")
        awaitFinished(rec1, timeoutMs = 4_000L)
        val state1 = rec1.state.value
        assertTrue("Expected Failed(external audio), got $state1", state1 is RecordingState.Failed)
        assertTrue((state1 as RecordingState.Failed).reason.contains("分离音轨"))

        // --- Subcase 2 (P2-4 end-to-end): Active mixed A with external audio -> same-URL Master adds
        //     unrelated variant C -> A refreshes -> Recorder STILL rejects incompatible external audio! ---
        val masterP24V1 = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_a",NAME="MuxedDefault",DEFAULT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_a",NAME="AudioA",DEFAULT=NO,URI="audio-a.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=4500000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2",AUDIO="grp_a"
            mixed-a.m3u8
        """.trimIndent()
        val masterP24V2 = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_a",NAME="MuxedDefault",DEFAULT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_a",NAME="AudioA",DEFAULT=NO,URI="audio-a.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=4500000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2",AUDIO="grp_a"
            mixed-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2"
            unrelated-c.m3u8
        """.trimIndent()
        val mixedA1 = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:10\n#EXTINF:1.0,\nseg-a-10.ts"
        val mixedA2 = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:11\n#EXTINF:1.0,\nseg-a-11.ts"
        val audioA = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:10\n#EXTINF:1.0,\naud-a-10.aac"

        var currentMasterP24 = masterP24V1
        var currentMixedA = mixedA1
        val factory2 = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var url: String = ""
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String get() = url
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    url = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    data = when (url) {
                        "$baseUrl/master2.m3u8" -> currentMasterP24.toByteArray()
                        "$baseUrl/mixed-a.m3u8" -> currentMixedA.toByteArray()
                        "$baseUrl/audio-a.m3u8" -> audioA.toByteArray()
                        "$baseUrl/seg-a-11.ts" -> "VIDEO_ONLY_A11".toByteArray()
                        else -> throw IOException("404: $url")
                    }
                    pos = 0
                    return data.size.toLong()
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val n = minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, n)
                    pos += n
                    return n
                }
                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                }
            }
        }
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(factory2, hub2, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/master2.m3u8")
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/mixed-a.m3u8")
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/audio-a.m3u8")
        assertTrue(hub2.hasIncompatibleExternalAudio)

        currentMasterP24 = masterP24V2
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/master2.m3u8")
        currentMixedA = mixedA2
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/mixed-a.m3u8")
        assertTrue(hub2.hasIncompatibleExternalAudio)

        val provider2 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub2.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub2.detachListener(listener) }, boot)
            }
        }
        val rec2 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req ->
                if (req.url.encodedPath.endsWith("/mixed-a.m3u8")) textResponse(req, mixedA2) else errorResponse(req, 404)
            },
            sinkFactory = createTempSinkFactory {},
            tapProvider = provider2
        )
        val (room2, stream2) = sampleHlsRoomAndStream("$baseUrl/mixed-a.m3u8")
        rec2.startRecording(room2, stream2)
        awaitFinished(rec2, timeoutMs = 4_000L)
        val state2 = rec2.state.value
        assertTrue("Expected Failed(external audio), got $state2", state2 is RecordingState.Failed)
        assertTrue((state2 as RecordingState.Failed).reason.contains("分离音轨"))
    }

    @Test
    fun `Round15 Finding2_7 P1-2 end-to-end recorder does not revert scope to A when A refresh finishes after B commits`() {
        val baseUrl = "https://cdn-r15-e2e-p12.example.com/live"
        val master = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_b",NAME="MuxedDefault",DEFAULT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_b",NAME="ExtAudioB",DEFAULT=NO,URI="audio-b.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            muxed-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="grp_b"
            mixed-b.m3u8
        """.trimIndent()
        val muxedA1 = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:10\n#EXTINF:1.0,\nseg-a-10.ts"
        val muxedA2 = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:11\n#EXTINF:1.0,\nseg-a-11.ts"
        val mixedB = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:20\n#EXTINF:1.0,\nseg-b-20.ts"
        val audioB = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:20\n#EXTINF:1.0,\naud-b-20.aac"

        var currentA = muxedA1
        val factory = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var url: String = ""
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String get() = url
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    url = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    data = when (url) {
                        "$baseUrl/master.m3u8" -> master.toByteArray()
                        "$baseUrl/muxed-a.m3u8" -> currentA.toByteArray()
                        "$baseUrl/mixed-b.m3u8" -> mixedB.toByteArray()
                        "$baseUrl/audio-b.m3u8" -> audioB.toByteArray()
                        "$baseUrl/seg-a-10.ts" -> "SEG_A10|".toByteArray()
                        "$baseUrl/seg-a-11.ts" -> "SEG_A11|".toByteArray()
                        else -> throw IOException("404: $url")
                    }
                    pos = 0
                    return data.size.toLong()
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val n = minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, n)
                    pos += n
                    return n
                }
                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                }
            }
        }

        val hub = HlsStreamTapHub()
        val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/master.m3u8")
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/muxed-a.m3u8")

        val provider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
            }
        }
        var outFile: File? = null
        val recorder = LiveStreamRecorder(
            callFactory = fakeCallFactory { req ->
                if (req.url.encodedPath.endsWith("/mixed-b.m3u8")) textResponse(req, mixedB) else errorResponse(req, 404)
            },
            sinkFactory = createTempSinkFactory { outFile = it },
            tapProvider = provider
        )
        val (room, stream) = sampleHlsRoomAndStream("$baseUrl/mixed-b.m3u8")
        recorder.startRecording(room, stream)
        awaitCondition(timeoutMs = 2_000L) { hub.activeListener != null }

        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/seg-a-10.ts")
        awaitCondition(timeoutMs = 2_000L) { recorder.activeBytesWritten >= "SEG_A10|".length.toLong() }

        val scratch = ByteArray(64)
        val inFlightB = tee.createDataSource()
        inFlightB.open(buildPureJvmDataSpec("$baseUrl/mixed-b.m3u8"))
        assertTrue(inFlightB.read(scratch, 0, 10) > 0)

        currentA = muxedA2
        val inFlightRefreshA = tee.createDataSource()
        inFlightRefreshA.open(buildPureJvmDataSpec("$baseUrl/muxed-a.m3u8"))
        assertTrue(inFlightRefreshA.read(scratch, 0, 10) > 0)

        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/audio-b.m3u8")

        while (inFlightB.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        inFlightB.close()
        while (inFlightRefreshA.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        inFlightRefreshA.close()

        assertEquals("gen:1:$baseUrl/mixed-b.m3u8", hub.currentSourceScopeKey)
        assertTrue(hub.hasIncompatibleExternalAudio)

        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/seg-a-11.ts")
        awaitFinished(recorder, timeoutMs = 4_000L)
        val state = recorder.state.value
        assertTrue("Expected Saved(isPartial=true) or Failed on external audio, got $state", state is RecordingState.Saved || state is RecordingState.Failed)
        if (state is RecordingState.Saved) {
            assertEquals("SEG_A10|", outFile!!.readText())
            assertTrue(state.isPartial)
        }
    }

    @Test
    fun `Round15 Finding2_6_1 P2-5 end-to-end recorder writes EXT-X-DEFINE segments cleanly and marks partial on unresolved drop`() {
        val baseUrl = "https://cdn-r15-e2e-p25.example.com/live"
        val definePlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-DEFINE:NAME="clip",VALUE="segment40"
            #EXTINF:2.0,
            {${'$'}clip}.ts
        """.trimIndent()
        val unresolvedPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:39
            #EXTINF:2.0,
            seg39.ts
            #EXTINF:2.0,
            {${'$'}missing}.ts
        """.trimIndent()

        // Subcase 1: Valid EXT-X-DEFINE:NAME="clip",VALUE="segment40" + {$clip}.ts -> full clean recording!
        val hub1 = HlsStreamTapHub()
        val factory1 = InMemoryHlsDataSourceFactory(
            mapOf(
                "$baseUrl/define.m3u8" to definePlaylist.toByteArray(),
                "$baseUrl/segment40.ts" to "CLIP_SEGMENT_40|".toByteArray()
            )
        )
        val tee1 = TeeingHlsDataSource.Factory(factory1, hub1, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/define.m3u8")

        val provider1 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub1.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub1.detachListener(listener) }, boot)
            }
        }
        var outFile1: File? = null
        val rec1 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 404) },
            sinkFactory = createTempSinkFactory { outFile1 = it },
            tapProvider = provider1
        )
        val (room1, stream1) = sampleHlsRoomAndStream("$baseUrl/define.m3u8")
        rec1.startRecording(room1, stream1)
        awaitCondition(timeoutMs = 2_000L) { hub1.activeListener != null }

        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/segment40.ts")
        awaitCondition(timeoutMs = 2_000L) { rec1.activeBytesWritten >= "CLIP_SEGMENT_40|".length.toLong() }

        rec1.prepareStop()
        val saved1 = rec1.stopRecording()
        assertNotNull(saved1)
        assertEquals("CLIP_SEGMENT_40|", outFile1!!.readText())
        assertFalse("Valid EXT-X-DEFINE recording MUST finish with isPartial == false", saved1!!.isPartial)
        assertNull(saved1.warning)

        // Subcase 2: Unresolved {$missing}.ts emits gap -> recorder MUST finish Saved(isPartial = true)!
        val hub2 = HlsStreamTapHub()
        val factory2 = InMemoryHlsDataSourceFactory(
            mapOf(
                "$baseUrl/unresolved.m3u8" to unresolvedPlaylist.toByteArray(),
                "$baseUrl/seg39.ts" to "SEG_39|".toByteArray(),
                "$baseUrl/actual40.ts" to "ACTUAL_40|".toByteArray()
            )
        )
        val tee2 = TeeingHlsDataSource.Factory(factory2, hub2, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/unresolved.m3u8")

        val provider2 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub2.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub2.detachListener(listener) }, boot)
            }
        }
        var outFile2: File? = null
        val rec2 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 404) },
            sinkFactory = createTempSinkFactory { outFile2 = it },
            tapProvider = provider2
        )
        val (room2, stream2) = sampleHlsRoomAndStream("$baseUrl/unresolved.m3u8")
        rec2.startRecording(room2, stream2)
        awaitCondition(timeoutMs = 2_000L) { hub2.activeListener != null }

        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/seg39.ts")
        awaitCondition(timeoutMs = 2_000L) { rec2.activeBytesWritten >= "SEG_39|".length.toLong() }
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/actual40.ts")
        Thread.sleep(80L)

        rec2.prepareStop()
        val saved2 = rec2.stopRecording()
        assertNotNull(saved2)
        assertEquals("SEG_39|", outFile2!!.readText())
        assertTrue(
            "Unresolved EXT-X-DEFINE drop MUST mark recording isPartial == true",
            saved2!!.isPartial
        )
        assertNotNull(saved2.warning)
    }

    @Test
    fun `Round15 Finding6_1 P2-6 first-time late out-of-order segment rejected by monotonic check records unrecoverable gap while duplicates stay clean`() {
        val baseUrl = "https://cdn-r15-p26.example.com/live"
        val scopeKey = "gen:1:$baseUrl/live.m3u8"
        val init1Key = "$scopeKey#rev:1|$baseUrl/init1.mp4"
        val init2Key = "$scopeKey#rev:1|$baseUrl/init2.mp4"

        fun makeFull(seq: Long, initKey: String, initUrl: String, payload: String): HlsTappedSegment {
            val bytes = payload.toByteArray()
            return HlsTappedSegment(
                sourceGeneration = 1L,
                url = "$baseUrl/seg$seq.m4s",
                byteRange = null,
                sequenceNumber = seq,
                partIndex = null,
                usesFmp4InitMap = true,
                initMapCacheKey = initKey,
                initMapUrl = initUrl,
                initMapByteRange = null,
                chunks = listOf(bytes),
                chunkLengths = intArrayOf(bytes.size),
                totalBytes = bytes.size,
                durationSec = 1.0,
                targetDurationSec = 1.0,
                sourceScopeKey = scopeKey,
                sourceScopeRevision = 1L
            )
        }

        fun makePart(seq: Long, partIdx: Int, initKey: String, initUrl: String, payload: String): HlsTappedSegment {
            val bytes = payload.toByteArray()
            return HlsTappedSegment(
                sourceGeneration = 1L,
                url = "$baseUrl/part${seq}_$partIdx.m4s",
                byteRange = null,
                sequenceNumber = seq,
                partIndex = partIdx,
                usesFmp4InitMap = true,
                initMapCacheKey = initKey,
                initMapUrl = initUrl,
                initMapByteRange = null,
                chunks = listOf(bytes),
                chunkLengths = intArrayOf(bytes.size),
                totalBytes = bytes.size,
                durationSec = 0.5,
                targetDurationSec = 1.0,
                sourceScopeKey = scopeKey,
                sourceScopeRevision = 1L
            )
        }

        // Subcase 1 (Exact Codex P2-6 Repro): INIT1/FULL10 written, then stop drain delivers
        // FULL12 (INIT1), INIT2, then FIRST-TIME FULL11 (NO prior failure callback for #11!) ->
        // output MUST stay monotonic INIT1|FULL10|FULL12| AND Saved(isPartial = true, warning != null)!
        val listenerRef1 = AtomicReference<HlsStreamTapListener?>(null)
        val provider1 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                listenerRef1.set(listener)
                val boot = HlsTapBootstrap(
                    sourceGeneration = 1L,
                    playlistKnown = true,
                    usesFmp4InitMap = true,
                    hasIncompatibleExternalAudio = false,
                    initMapCacheKey = init1Key,
                    initMapUrl = "$baseUrl/init1.mp4",
                    initMapByteRange = null,
                    initMapBytes = "INIT1|".toByteArray(),
                    sourceScopeKey = scopeKey,
                    sourceScopeRevision = 1L
                )
                return HlsTapAttachment(
                    SimpleSubscription {
                        listener.onMediaSegment(makeFull(12L, init1Key, "$baseUrl/init1.mp4", "FULL12|"))
                        listener.onInitSegment(1L, init2Key, "$baseUrl/init2.mp4", null, "INIT2|".toByteArray())
                        listener.onMediaSegment(makeFull(11L, init2Key, "$baseUrl/init2.mp4", "FULL11|"))
                    },
                    boot
                )
            }
        }
        var file1: File? = null
        val rec1 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 404) },
            sinkFactory = createTempSinkFactory { file1 = it },
            tapProvider = provider1
        )
        val (room1, stream1) = sampleHlsRoomAndStream("$baseUrl/live.m3u8")
        rec1.startRecording(room1, stream1)
        awaitCondition(timeoutMs = 2_000L) { listenerRef1.get() != null }
        listenerRef1.get()!!.onMediaSegment(makeFull(10L, init1Key, "$baseUrl/init1.mp4", "FULL10|"))
        awaitCondition(timeoutMs = 2_500L) { rec1.activeBytesWritten >= "INIT1|FULL10|".length.toLong() }

        rec1.prepareStop()
        val saved1 = rec1.stopRecording()
        assertNotNull(saved1)
        assertEquals("INIT1|FULL10|FULL12|", file1!!.readText())
        assertTrue(
            "First-time late FULL11 rejected by monotonic guard MUST mark isPartial == true",
            saved1!!.isPartial
        )
        assertNotNull("First-time late FULL11 MUST report non-null warning", saved1.warning)

        // Subcase 2 (LL-HLS Part variant): INIT1/FULL10 written, then stop drain delivers
        // FULL12 (INIT1), INIT2, then FIRST-TIME PART11.0 (NO prior failure callback!) ->
        // output MUST stay monotonic INIT1|FULL10|FULL12| AND Saved(isPartial = true, warning != null)!
        val listenerRef2 = AtomicReference<HlsStreamTapListener?>(null)
        val provider2 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                listenerRef2.set(listener)
                val boot = HlsTapBootstrap(
                    sourceGeneration = 1L,
                    playlistKnown = true,
                    usesFmp4InitMap = true,
                    hasIncompatibleExternalAudio = false,
                    initMapCacheKey = init1Key,
                    initMapUrl = "$baseUrl/init1.mp4",
                    initMapByteRange = null,
                    initMapBytes = "INIT1|".toByteArray(),
                    sourceScopeKey = scopeKey,
                    sourceScopeRevision = 1L
                )
                return HlsTapAttachment(
                    SimpleSubscription {
                        listener.onMediaSegment(makeFull(12L, init1Key, "$baseUrl/init1.mp4", "FULL12|"))
                        listener.onInitSegment(1L, init2Key, "$baseUrl/init2.mp4", null, "INIT2|".toByteArray())
                        listener.onMediaSegment(makePart(11L, 0, init2Key, "$baseUrl/init2.mp4", "PART11_0|"))
                    },
                    boot
                )
            }
        }
        var file2: File? = null
        val rec2 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 404) },
            sinkFactory = createTempSinkFactory { file2 = it },
            tapProvider = provider2
        )
        val (room2, stream2) = sampleHlsRoomAndStream("$baseUrl/live.m3u8")
        rec2.startRecording(room2, stream2)
        awaitCondition(timeoutMs = 2_000L) { listenerRef2.get() != null }
        listenerRef2.get()!!.onMediaSegment(makeFull(10L, init1Key, "$baseUrl/init1.mp4", "FULL10|"))
        awaitCondition(timeoutMs = 2_500L) { rec2.activeBytesWritten >= "INIT1|FULL10|".length.toLong() }

        rec2.prepareStop()
        val saved2 = rec2.stopRecording()
        assertNotNull(saved2)
        assertEquals("INIT1|FULL10|FULL12|", file2!!.readText())
        assertTrue(
            "First-time late PART11.0 rejected by monotonic guard MUST mark isPartial == true",
            saved2!!.isPartial
        )
        assertNotNull(saved2.warning)

        // Duplicates are harmless, but a separate missing sequence 11 must still be reported.
        for (includeMiddle in listOf(true, false)) {
            val listenerRef3 = AtomicReference<HlsStreamTapListener?>(null)
            val provider3 = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    listenerRef3.set(listener)
                    val boot = HlsTapBootstrap(
                        sourceGeneration = 1L,
                        playlistKnown = true,
                        usesFmp4InitMap = true,
                        hasIncompatibleExternalAudio = false,
                        initMapCacheKey = init1Key,
                        initMapUrl = "$baseUrl/init1.mp4",
                        initMapByteRange = null,
                        initMapBytes = "INIT1|".toByteArray(),
                        sourceScopeKey = scopeKey,
                        sourceScopeRevision = 1L
                    )
                    return HlsTapAttachment(
                        SimpleSubscription {
                            if (includeMiddle) {
                                listener.onMediaSegment(makeFull(11L, init1Key, "$baseUrl/init1.mp4", "FULL11|"))
                            }
                            listener.onMediaSegment(makeFull(12L, init1Key, "$baseUrl/init1.mp4", "FULL12|"))
                            listener.onMediaSegment(makeFull(10L, init1Key, "$baseUrl/init1.mp4", "FULL10|"))
                            listener.onMediaSegment(makeFull(12L, init1Key, "$baseUrl/init1.mp4", "FULL12|"))
                        },
                        boot
                    )
                }
            }
            var file3: File? = null
            val rec3 = LiveStreamRecorder(
                callFactory = fakeCallFactory { req -> errorResponse(req, 404) },
                sinkFactory = createTempSinkFactory { file3 = it },
                tapProvider = provider3
            )
            val (room3, stream3) = sampleHlsRoomAndStream("$baseUrl/live.m3u8")
            rec3.startRecording(room3, stream3)
            awaitCondition(timeoutMs = 2_000L) { listenerRef3.get() != null }
            listenerRef3.get()!!.onMediaSegment(makeFull(10L, init1Key, "$baseUrl/init1.mp4", "FULL10|"))
            awaitCondition(timeoutMs = 2_500L) { rec3.activeBytesWritten >= "INIT1|FULL10|".length.toLong() }

            rec3.prepareStop()
            val saved3 = rec3.stopRecording()
            assertNotNull(saved3)
            val expected = if (includeMiddle) "INIT1|FULL10|FULL11|FULL12|" else "INIT1|FULL10|FULL12|"
            assertEquals(expected, file3!!.readText())
            assertEquals("Duplicate FULL10 / FULL12 must not affect gap status", !includeMiddle, saved3!!.isPartial)
            assertEquals(!includeMiddle, !saved3.warning.isNullOrBlank())
        }
    }

    @Test
    fun `Round16 Finding6_1 P2-4 session committed coverage ledger preserves proof past 64-entry dedup ring while still flagging missing gaps and isolating scopes`() {
        val baseUrl = "https://cdn-r16-p24.example.com/live"
        val scopeA = "gen:1:$baseUrl/a.m3u8"
        val scopeB = "gen:1:$baseUrl/b.m3u8"

        fun makeFull(scope: String, rev: Long, seq: Long, payload: String): HlsTappedSegment {
            val bytes = payload.toByteArray()
            val dir = if (scope == scopeA) "a" else "b"
            return HlsTappedSegment(
                sourceGeneration = 1L,
                url = "$baseUrl/$dir/seg$seq.ts",
                byteRange = null,
                sequenceNumber = seq,
                partIndex = null,
                usesFmp4InitMap = false,
                initMapCacheKey = null,
                initMapUrl = null,
                initMapByteRange = null,
                chunks = listOf(bytes),
                chunkLengths = intArrayOf(bytes.size),
                totalBytes = bytes.size,
                durationSec = 1.0,
                targetDurationSec = 1.0,
                sourceScopeKey = scope,
                sourceScopeRevision = rev
            )
        }

        fun makePart(scope: String, rev: Long, seq: Long, partIdx: Int, payload: String): HlsTappedSegment {
            val bytes = payload.toByteArray()
            return HlsTappedSegment(
                sourceGeneration = 1L,
                url = "$baseUrl/ll/part${seq}_$partIdx.ts",
                byteRange = null,
                sequenceNumber = seq,
                partIndex = partIdx,
                usesFmp4InitMap = false,
                initMapCacheKey = null,
                initMapUrl = null,
                initMapByteRange = null,
                chunks = listOf(bytes),
                chunkLengths = intArrayOf(bytes.size),
                totalBytes = bytes.size,
                durationSec = 1.0,
                targetDurationSec = 1.0,
                sourceScopeKey = scope,
                sourceScopeRevision = rev
            )
        }

        fun makeSinglePartSpec(scope: String, rev: Long, seq: Long): HlsPublishedSegmentPartSpec {
            val partKey = HlsPlaylistParser.normalizeSegmentDedupKey("$baseUrl/ll/part${seq}_0.ts")
            return HlsPublishedSegmentPartSpec(
                sequenceNumber = seq,
                durationSec = 1.0,
                expectedPartCount = 1,
                sourceScopeKey = scope,
                expectedPartKeys = listOf(partKey),
                sourceScopeRevision = rev
            )
        }

        // Subcase 1 (Exact Codex Round 15 P2-4 Repro):
        // Write FULL10..FULL75 (66 segments, exceeding 64-entry recent key ring) sequentially in Scope A,
        // then replay identical duplicate FULL10 during stop-drain -> exact 66 segments in order AND
        // Saved(isPartial = false, warning = null)!
        val listenerRef1 = AtomicReference<HlsStreamTapListener?>(null)
        val provider1 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                listenerRef1.set(listener)
                val boot = HlsTapBootstrap(
                    sourceGeneration = 1L,
                    playlistKnown = true,
                    usesFmp4InitMap = false,
                    hasIncompatibleExternalAudio = false,
                    initMapCacheKey = null,
                    initMapUrl = null,
                    initMapByteRange = null,
                    initMapBytes = null,
                    sourceScopeKey = scopeA,
                    sourceScopeRevision = 1L
                )
                return HlsTapAttachment(
                    SimpleSubscription {
                        listener.onMediaSegment(makeFull(scopeA, 1L, 10L, "F10|"))
                    },
                    boot
                )
            }
        }
        var file1: File? = null
        val rec1 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 404) },
            sinkFactory = createTempSinkFactory { file1 = it },
            tapProvider = provider1
        )
        val (room1, stream1) = sampleHlsRoomAndStream("$baseUrl/a.m3u8")
        rec1.startRecording(room1, stream1)
        awaitCondition(timeoutMs = 2_000L) { listenerRef1.get() != null }
        val expected1 = StringBuilder()
        for (seq in 10L..75L) {
            val payload = "F$seq|"
            expected1.append(payload)
            listenerRef1.get()!!.onMediaSegment(makeFull(scopeA, 1L, seq, payload))
        }
        awaitCondition(timeoutMs = 3_000L) { rec1.activeBytesWritten >= expected1.length.toLong() }

        rec1.prepareStop()
        val saved1 = rec1.stopRecording()
        assertNotNull(saved1)
        assertEquals(expected1.toString(), file1!!.readText())
        assertFalse(
            "Replayed duplicate FULL10 after 66 segments MUST NOT trigger false-positive partial warning",
            saved1!!.isPartial
        )
        assertNull(saved1.warning)

        // Subcase 2 (Control: missing FULL11 among FULL10, FULL12..FULL75 -> late first-time FULL11 MUST flag partial!):
        val listenerRef2 = AtomicReference<HlsStreamTapListener?>(null)
        val provider2 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                listenerRef2.set(listener)
                val boot = HlsTapBootstrap(
                    sourceGeneration = 1L,
                    playlistKnown = true,
                    usesFmp4InitMap = false,
                    hasIncompatibleExternalAudio = false,
                    initMapCacheKey = null,
                    initMapUrl = null,
                    initMapByteRange = null,
                    initMapBytes = null,
                    sourceScopeKey = scopeA,
                    sourceScopeRevision = 1L
                )
                return HlsTapAttachment(
                    SimpleSubscription {
                        listener.onMediaSegment(makeFull(scopeA, 1L, 11L, "F11|"))
                    },
                    boot
                )
            }
        }
        var file2: File? = null
        val rec2 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 404) },
            sinkFactory = createTempSinkFactory { file2 = it },
            tapProvider = provider2
        )
        val (room2, stream2) = sampleHlsRoomAndStream("$baseUrl/a.m3u8")
        rec2.startRecording(room2, stream2)
        awaitCondition(timeoutMs = 2_000L) { listenerRef2.get() != null }
        val expected2 = StringBuilder()
        for (seq in 10L..75L) {
            if (seq == 11L) continue
            val payload = "F$seq|"
            expected2.append(payload)
            listenerRef2.get()!!.onMediaSegment(makeFull(scopeA, 1L, seq, payload))
        }
        awaitCondition(timeoutMs = 3_000L) { rec2.activeBytesWritten >= expected2.length.toLong() }

        rec2.prepareStop()
        val saved2 = rec2.stopRecording()
        assertNotNull(saved2)
        assertEquals(expected2.toString(), file2!!.readText())
        assertTrue(
            "Late first-time arrival of truly missing FULL11 MUST still flag Saved(isPartial = true)",
            saved2!!.isPartial
        )
        assertNotNull(saved2.warning)

        // Subcase 3 (LL-HLS partial segments >64 eviction: replay PART(10, 0) stays clean, missing PART(11, 0) flags partial):
        val listenerRef3 = AtomicReference<HlsStreamTapListener?>(null)
        val provider3 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                listenerRef3.set(listener)
                val boot = HlsTapBootstrap(
                    sourceGeneration = 1L,
                    playlistKnown = true,
                    usesFmp4InitMap = false,
                    hasIncompatibleExternalAudio = false,
                    initMapCacheKey = null,
                    initMapUrl = null,
                    initMapByteRange = null,
                    initMapBytes = null,
                    sourceScopeKey = scopeA,
                    sourceScopeRevision = 1L
                )
                return HlsTapAttachment(
                    SimpleSubscription {
                        listener.onMediaSegment(makePart(scopeA, 1L, 10L, 0, "P10_0|"))
                    },
                    boot
                )
            }
        }
        var file3: File? = null
        val rec3 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 404) },
            sinkFactory = createTempSinkFactory { file3 = it },
            tapProvider = provider3
        )
        val (room3, stream3) = sampleHlsRoomAndStream("$baseUrl/a.m3u8")
        rec3.startRecording(room3, stream3)
        awaitCondition(timeoutMs = 2_000L) { listenerRef3.get() != null }
        val expected3 = StringBuilder()
        for (seq in 10L..75L) {
            val payload = "P${seq}_0|"
            expected3.append(payload)
            listenerRef3.get()!!.onPublishedSegmentPartSpecs(1L, listOf(makeSinglePartSpec(scopeA, 1L, seq)))
            listenerRef3.get()!!.onMediaSegment(makePart(scopeA, 1L, seq, 0, payload))
        }
        awaitCondition(timeoutMs = 3_000L) { rec3.activeBytesWritten >= (expected3.length - "P75_0|".length).toLong() }

        rec3.prepareStop()
        val saved3 = rec3.stopRecording()
        assertNotNull(saved3)
        assertEquals(expected3.toString(), file3!!.readText())
        assertFalse(
            "Replayed duplicate PART(10, 0) after 66 LL-HLS sequences MUST stay Saved(isPartial = false)",
            saved3!!.isPartial
        )
        assertNull(saved3.warning)

        val listenerRef3b = AtomicReference<HlsStreamTapListener?>(null)
        val provider3b = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                listenerRef3b.set(listener)
                val boot = HlsTapBootstrap(
                    sourceGeneration = 1L,
                    playlistKnown = true,
                    usesFmp4InitMap = false,
                    hasIncompatibleExternalAudio = false,
                    initMapCacheKey = null,
                    initMapUrl = null,
                    initMapByteRange = null,
                    initMapBytes = null,
                    sourceScopeKey = scopeA,
                    sourceScopeRevision = 1L
                )
                return HlsTapAttachment(
                    SimpleSubscription {
                        listener.onMediaSegment(makePart(scopeA, 1L, 11L, 0, "P11_0|"))
                    },
                    boot
                )
            }
        }
        var file3b: File? = null
        val rec3b = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 404) },
            sinkFactory = createTempSinkFactory { file3b = it },
            tapProvider = provider3b
        )
        val (room3b, stream3b) = sampleHlsRoomAndStream("$baseUrl/a.m3u8")
        rec3b.startRecording(room3b, stream3b)
        awaitCondition(timeoutMs = 2_000L) { listenerRef3b.get() != null }
        val expected3b = StringBuilder()
        for (seq in 10L..75L) {
            if (seq == 11L) continue
            val payload = "P${seq}_0|"
            expected3b.append(payload)
            listenerRef3b.get()!!.onPublishedSegmentPartSpecs(1L, listOf(makeSinglePartSpec(scopeA, 1L, seq)))
            listenerRef3b.get()!!.onMediaSegment(makePart(scopeA, 1L, seq, 0, payload))
        }
        awaitCondition(timeoutMs = 3_000L) { rec3b.activeBytesWritten >= (expected3b.length - "P75_0|".length).toLong() }

        rec3b.prepareStop()
        val saved3b = rec3b.stopRecording()
        assertNotNull(saved3b)
        assertEquals(expected3b.toString(), file3b!!.readText())
        assertTrue(
            "Late first-time arrival of truly missing PART(11, 0) MUST flag Saved(isPartial = true)",
            saved3b!!.isPartial
        )
        assertNotNull(saved3b.warning)

        // Subcase 4 (Scope Switch Control):
        // Scope A writes FULL10..FULL75 -> switch to Scope B -> Scope B writes FULL12 then receives
        // first-time Scope B FULL10 -> Scope A's coverage MUST NOT falsely claim Scope B's FULL10 was covered!
        val listenerRef4 = AtomicReference<HlsStreamTapListener?>(null)
        val provider4 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                listenerRef4.set(listener)
                val boot = HlsTapBootstrap(
                    sourceGeneration = 1L,
                    playlistKnown = true,
                    usesFmp4InitMap = false,
                    hasIncompatibleExternalAudio = false,
                    initMapCacheKey = null,
                    initMapUrl = null,
                    initMapByteRange = null,
                    initMapBytes = null,
                    sourceScopeKey = scopeA,
                    sourceScopeRevision = 1L
                )
                return HlsTapAttachment(
                    SimpleSubscription {
                        listener.onMediaSegment(makeFull(scopeB, 2L, 10L, "B10|"))
                    },
                    boot
                )
            }
        }
        var file4: File? = null
        val rec4 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 404) },
            sinkFactory = createTempSinkFactory { file4 = it },
            tapProvider = provider4
        )
        val (room4, stream4) = sampleHlsRoomAndStream("$baseUrl/a.m3u8")
        rec4.startRecording(room4, stream4)
        awaitCondition(timeoutMs = 2_000L) { listenerRef4.get() != null }
        val expected4 = StringBuilder()
        for (seq in 10L..75L) {
            val payload = "A$seq|"
            expected4.append(payload)
            listenerRef4.get()!!.onMediaSegment(makeFull(scopeA, 1L, seq, payload))
        }
        listenerRef4.get()!!.onSourceScopeChanged(1L, scopeB, 2L)
        expected4.append("B12|")
        listenerRef4.get()!!.onMediaSegment(makeFull(scopeB, 2L, 12L, "B12|"))
        awaitCondition(timeoutMs = 3_000L) { rec4.activeBytesWritten >= expected4.length.toLong() }

        rec4.prepareStop()
        val saved4 = rec4.stopRecording()
        assertNotNull(saved4)
        assertEquals(expected4.toString(), file4!!.readText())
        assertTrue(
            "Scope A's committed [10..75] MUST NOT falsely cover Scope B's missing first-time FULL10",
            saved4!!.isPartial
        )
        assertNotNull(saved4.warning)

        // Subcase 5 (Unit verification of SequenceIntervalSet O(1) coalescing & HlsSegmentTracker standalone dedup):
        val tracker = HlsSegmentTracker()
        tracker.setActiveScopeKeyIfUnset("scopeA")
        for (seq in 10L..200L) {
            assertTrue(tracker.shouldWriteFullSegment(seq, "https://cdn/a/seg$seq.ts", enforceMonotonicSequence = false, sourceScopeKey = "scopeA"))
            tracker.markFullSegmentWritten(seq, "https://cdn/a/seg$seq.ts", sourceScopeKey = "scopeA")
        }
        // Even with enforceMonotonicSequence = false and past 64-entry recent key ring, FULL10 MUST NOT re-write!
        assertFalse(tracker.shouldWriteFullSegment(10L, "https://cdn/a/seg10.ts", enforceMonotonicSequence = false, sourceScopeKey = "scopeA"))
        assertTrue(tracker.isFullSegmentAlreadyCovered(10L, "https://cdn/a/seg10.ts", sourceScopeKey = "scopeA"))

        tracker.resetForNewSourceScope(preserveRecentDedupKeys = false, newSourceScopeKey = "scopeB")
        assertTrue(
            "Archived Scope A ledger MUST still prove Scope A seq 10 was covered",
            tracker.isFullSegmentAlreadyCovered(10L, "https://cdn/a/seg10.ts", sourceScopeKey = "scopeA")
        )
        assertFalse(
            "Fresh Scope B ledger MUST NOT claim Scope B seq 10 was covered",
            tracker.isFullSegmentAlreadyCovered(10L, "https://cdn/b/seg10.ts", sourceScopeKey = "scopeB")
        )
        assertTrue(
            "Fresh Scope B MUST allow writing its own seq 10",
            tracker.shouldWriteFullSegment(10L, "https://cdn/b/seg10.ts", enforceMonotonicSequence = true, sourceScopeKey = "scopeB")
        )
    }

    @Test
    fun `Round17 Finding1_2_6 P2-6 revision-scoped gap keys prevent Variant B rev2 seq11 from clearing Variant A rev1 seq11 gap`() {
        val baseUrl = "https://cdn-r17-p26.example.com/live"
        val sharedRedirectScope = "gen:1:https://edge-r17-p26.example.com/shared-edge.m3u8"

        fun makeFull(url: String, rev: Long, seq: Long, payload: String): HlsTappedSegment {
            val bytes = payload.toByteArray()
            return HlsTappedSegment(
                sourceGeneration = 1L,
                url = url,
                byteRange = null,
                sequenceNumber = seq,
                partIndex = null,
                usesFmp4InitMap = false,
                initMapCacheKey = null,
                initMapUrl = null,
                initMapByteRange = null,
                chunks = listOf(bytes),
                chunkLengths = intArrayOf(bytes.size),
                totalBytes = bytes.size,
                durationSec = 1.0,
                targetDurationSec = 1.0,
                sourceScopeKey = sharedRedirectScope,
                sourceScopeRevision = rev
            )
        }

        // Subcase 1 (Exact Codex P2-6 Repro):
        // Variant A writes #10 (rev 1), receives keyed drop for A #11 (rev 1), switches to Variant B
        // (rev 2, SAME redirect scopeKey!), writes B #11 (different URL) -> MUST output F10|B11| with isPartial == true!
        val listenerRef1 = AtomicReference<HlsStreamTapListener?>(null)
        val provider1 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                listenerRef1.set(listener)
                val boot = HlsTapBootstrap(
                    sourceGeneration = 1L,
                    playlistKnown = true,
                    usesFmp4InitMap = false,
                    hasIncompatibleExternalAudio = false,
                    initMapCacheKey = null,
                    initMapUrl = null,
                    initMapByteRange = null,
                    initMapBytes = null,
                    sourceScopeKey = sharedRedirectScope,
                    sourceScopeRevision = 1L
                )
                return HlsTapAttachment(SimpleSubscription {}, boot)
            }
        }
        var file1: File? = null
        val rec1 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 404) },
            sinkFactory = createTempSinkFactory { file1 = it },
            tapProvider = provider1
        )
        val (room1, stream1) = sampleHlsRoomAndStream("$baseUrl/a.m3u8")
        rec1.startRecording(room1, stream1)
        awaitCondition(timeoutMs = 2_000L) { listenerRef1.get() != null }
        val l1 = listenerRef1.get()!!

        l1.onMediaSegment(makeFull("$baseUrl/a_seg10.ts", 1L, 10L, "F10|"))
        val dropKeyA11 = HlsStreamTapHub.buildSegmentRecoveryKey(
            dedupKey = HlsPlaylistParser.normalizeSegmentDedupKey("$baseUrl/a_seg11.ts"),
            sourceScopeKey = sharedRedirectScope,
            sourceScopeRevision = 1L,
            sequenceNumber = 11L,
            partIndex = null
        )!!
        l1.onMediaSegmentDropped(
            sourceGeneration = 1L,
            reason = HlsStreamTapHub.encodeDropReason("Variant A #11 下载失败", dropKeyA11),
            sourceScopeRevision = 1L
        )
        // Switch to Variant B (rev 2, SAME redirect scopeKey) and write B's #11
        l1.onSourceScopeChanged(1L, sharedRedirectScope, 2L)
        l1.onMediaSegment(makeFull("$baseUrl/b_seg11.ts", 2L, 11L, "B11|"))
        awaitCondition(timeoutMs = 2_500L) { rec1.activeBytesWritten >= "F10|B11|".length.toLong() }

        rec1.prepareStop()
        val saved1 = rec1.stopRecording()
        assertNotNull(saved1)
        assertEquals("F10|B11|", file1!!.readText())
        assertTrue(
            "Variant B rev2 #11 MUST NOT clear Variant A rev1 #11 gap on shared redirect scope",
            saved1!!.isPartial
        )
        assertNotNull(saved1.warning)

        // Subcase 2 (Same dedupKey across rev 1 -> rev 2): Even identical URL in rev 2 MUST NOT clear rev 1 gap!
        val listenerRef2 = AtomicReference<HlsStreamTapListener?>(null)
        val provider2 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                listenerRef2.set(listener)
                val boot = HlsTapBootstrap(
                    sourceGeneration = 1L,
                    playlistKnown = true,
                    usesFmp4InitMap = false,
                    hasIncompatibleExternalAudio = false,
                    initMapCacheKey = null,
                    initMapUrl = null,
                    initMapByteRange = null,
                    initMapBytes = null,
                    sourceScopeKey = sharedRedirectScope,
                    sourceScopeRevision = 1L
                )
                return HlsTapAttachment(SimpleSubscription {}, boot)
            }
        }
        var file2: File? = null
        val rec2 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 404) },
            sinkFactory = createTempSinkFactory { file2 = it },
            tapProvider = provider2
        )
        rec2.startRecording(room1, stream1)
        awaitCondition(timeoutMs = 2_000L) { listenerRef2.get() != null }
        val l2 = listenerRef2.get()!!

        l2.onMediaSegment(makeFull("$baseUrl/shared_seg10.ts", 1L, 10L, "F10|"))
        val dropKeySameUrl = HlsStreamTapHub.buildSegmentRecoveryKey(
            dedupKey = HlsPlaylistParser.normalizeSegmentDedupKey("$baseUrl/shared_seg11.ts"),
            sourceScopeKey = sharedRedirectScope,
            sourceScopeRevision = 1L,
            sequenceNumber = 11L,
            partIndex = null
        )!!
        l2.onMediaSegmentDropped(
            sourceGeneration = 1L,
            reason = HlsStreamTapHub.encodeDropReason("Variant A #11 失败", dropKeySameUrl),
            sourceScopeRevision = 1L
        )
        l2.onSourceScopeChanged(1L, sharedRedirectScope, 2L)
        l2.onMediaSegment(makeFull("$baseUrl/shared_seg11.ts", 2L, 11L, "B11|"))
        awaitCondition(timeoutMs = 2_500L) { rec2.activeBytesWritten >= "F10|B11|".length.toLong() }

        rec2.prepareStop()
        val saved2 = rec2.stopRecording()
        assertNotNull(saved2)
        assertEquals("F10|B11|", file2!!.readText())
        assertTrue(
            "Even identical URL in rev 2 MUST NOT clear rev 1's pending gap",
            saved2!!.isPartial
        )

        // Subcase 3 (Control): Retrying Variant A's #11 in the SAME revision (rev 1) DOES clear A's #11 gap!
        val listenerRef3 = AtomicReference<HlsStreamTapListener?>(null)
        val provider3 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                listenerRef3.set(listener)
                val boot = HlsTapBootstrap(
                    sourceGeneration = 1L,
                    playlistKnown = true,
                    usesFmp4InitMap = false,
                    hasIncompatibleExternalAudio = false,
                    initMapCacheKey = null,
                    initMapUrl = null,
                    initMapByteRange = null,
                    initMapBytes = null,
                    sourceScopeKey = sharedRedirectScope,
                    sourceScopeRevision = 1L
                )
                return HlsTapAttachment(SimpleSubscription {}, boot)
            }
        }
        var file3: File? = null
        val rec3 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 404) },
            sinkFactory = createTempSinkFactory { file3 = it },
            tapProvider = provider3
        )
        rec3.startRecording(room1, stream1)
        awaitCondition(timeoutMs = 2_000L) { listenerRef3.get() != null }
        val l3 = listenerRef3.get()!!

        l3.onMediaSegment(makeFull("$baseUrl/a_seg10.ts", 1L, 10L, "F10|"))
        l3.onMediaSegmentDropped(
            sourceGeneration = 1L,
            reason = HlsStreamTapHub.encodeDropReason("Variant A #11 瞬时失败", dropKeyA11),
            sourceScopeRevision = 1L
        )
        l3.onMediaSegment(makeFull("$baseUrl/a_seg11.ts", 1L, 11L, "A11|"))
        awaitCondition(timeoutMs = 2_500L) { rec3.activeBytesWritten >= "F10|A11|".length.toLong() }

        rec3.prepareStop()
        val saved3 = rec3.stopRecording()
        assertNotNull(saved3)
        assertEquals("F10|A11|", file3!!.readText())
        assertFalse("Same-revision retry of A #11 MUST clear gap -> isPartial == false", saved3!!.isPartial)
        assertNull(saved3.warning)

        // Subcase 4 (End-to-end production TeeingHlsDataSource + HlsStreamTapHub):
        // Verify production drop recovery key carries #rev:1 and rev 2 B #11 does NOT clear rev 1 A #11!
        val hubE2e = HlsStreamTapHub()
        val sharedEdgeUrl = "https://edge-r17-e2e.example.com/shared-edge.m3u8"
        val playlistA = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:10\n#EXTINF:1.0,\n$baseUrl/a_seg10.ts\n#EXTINF:1.0,\n$baseUrl/a_seg11.ts"
        val playlistB = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:11\n#EXTINF:1.0,\n$baseUrl/b_seg11.ts"
        val e2eFactory = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var finalUrl: String = ""
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String get() = finalUrl
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    val req = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    when (req) {
                        "$baseUrl/var-a.m3u8" -> {
                            finalUrl = sharedEdgeUrl
                            data = playlistA.toByteArray()
                        }
                        "$baseUrl/var-b.m3u8" -> {
                            finalUrl = sharedEdgeUrl
                            data = playlistB.toByteArray()
                        }
                        "$baseUrl/a_seg10.ts" -> {
                            finalUrl = req
                            data = "F10|".toByteArray()
                        }
                        "$baseUrl/a_seg11.ts" -> throw IOException("503 A11")
                        "$baseUrl/b_seg11.ts" -> {
                            finalUrl = req
                            data = "B11|".toByteArray()
                        }
                        else -> throw IOException("404: $req")
                    }
                    pos = 0
                    return data.size.toLong()
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val n = minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, n)
                    pos += n
                    return n
                }
                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                }
            }
        }
        val teeE2e = TeeingHlsDataSource.Factory(e2eFactory, hubE2e, sourceGeneration = 1L)
        simulatePlayerReadToEof(teeE2e.createDataSource(), "$baseUrl/var-a.m3u8")
        val e2eProvider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hubE2e.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hubE2e.detachListener(listener) }, boot)
            }
        }
        var fileE2e: File? = null
        val recE2e = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 404) },
            sinkFactory = createTempSinkFactory { fileE2e = it },
            tapProvider = e2eProvider
        )
        recE2e.startRecording(room1, stream1)
        awaitCondition(timeoutMs = 2_000L) { hubE2e.activeListener != null }
        simulatePlayerReadToEof(teeE2e.createDataSource(), "$baseUrl/a_seg10.ts")
        try {
            simulatePlayerReadToEof(teeE2e.createDataSource(), "$baseUrl/a_seg11.ts")
        } catch (_: IOException) {
            // Expected 503 triggering keyed rev1 A#11 drop
        }
        simulatePlayerReadToEof(teeE2e.createDataSource(), "$baseUrl/var-b.m3u8")
        simulatePlayerReadToEof(teeE2e.createDataSource(), "$baseUrl/b_seg11.ts")
        awaitCondition(timeoutMs = 2_500L) { recE2e.activeBytesWritten >= "F10|B11|".length.toLong() }

        recE2e.prepareStop()
        val savedE2e = recE2e.stopRecording()
        assertNotNull(savedE2e)
        assertEquals("F10|B11|", fileE2e!!.readText())
        assertTrue(
            "Production TeeingHlsDataSource rev1 A#11 drop MUST NOT be cleared by rev2 B#11 on shared edge",
            savedE2e!!.isPartial
        )
        assertNotNull(savedE2e.warning)
    }

    @Test
    fun `Round17 Finding1_6 P2-7 already-committed old segment failure and retry stay clean past 64-key ring while truly missing segment stays partial`() {
        val baseUrl = "https://cdn-r17-p27.example.com/live"
        val scope = "gen:1:$baseUrl/live.m3u8"

        fun makeFull(seq: Long, payload: String): HlsTappedSegment {
            val bytes = payload.toByteArray()
            return HlsTappedSegment(
                sourceGeneration = 1L,
                url = "$baseUrl/seg$seq.ts",
                byteRange = null,
                sequenceNumber = seq,
                partIndex = null,
                usesFmp4InitMap = false,
                initMapCacheKey = null,
                initMapUrl = null,
                initMapByteRange = null,
                chunks = listOf(bytes),
                chunkLengths = intArrayOf(bytes.size),
                totalBytes = bytes.size,
                durationSec = 1.0,
                targetDurationSec = 1.0,
                sourceScopeKey = scope,
                sourceScopeRevision = 1L
            )
        }

        fun makePart(seq: Long, partIndex: Int, payload: String): HlsTappedSegment {
            val bytes = payload.toByteArray()
            return HlsTappedSegment(
                sourceGeneration = 1L,
                url = "$baseUrl/seg${seq}_p${partIndex}.ts",
                byteRange = null,
                sequenceNumber = seq,
                partIndex = partIndex,
                usesFmp4InitMap = false,
                initMapCacheKey = null,
                initMapUrl = null,
                initMapByteRange = null,
                chunks = listOf(bytes),
                chunkLengths = intArrayOf(bytes.size),
                totalBytes = bytes.size,
                durationSec = 0.5,
                targetDurationSec = 1.0,
                sourceScopeKey = scope,
                sourceScopeRevision = 1L
            )
        }

        fun newRecorderWithBoot(
            listenerRef: AtomicReference<HlsStreamTapListener?>,
            fileOut: (File) -> Unit
        ): LiveStreamRecorder {
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    listenerRef.set(listener)
                    val boot = HlsTapBootstrap(
                        sourceGeneration = 1L,
                        playlistKnown = true,
                        usesFmp4InitMap = false,
                        hasIncompatibleExternalAudio = false,
                        initMapCacheKey = null,
                        initMapUrl = null,
                        initMapByteRange = null,
                        initMapBytes = null,
                        sourceScopeKey = scope,
                        sourceScopeRevision = 1L
                    )
                    return HlsTapAttachment(SimpleSubscription {}, boot)
                }
            }
            return LiveStreamRecorder(
                callFactory = fakeCallFactory { req -> errorResponse(req, 404) },
                sinkFactory = createTempSinkFactory(fileOut),
                tapProvider = provider
            )
        }

        val (room, stream) = sampleHlsRoomAndStream("$baseUrl/live.m3u8")
        val dropKeyFull10 = HlsStreamTapHub.buildSegmentRecoveryKey(
            dedupKey = HlsPlaylistParser.normalizeSegmentDedupKey("$baseUrl/seg10.ts"),
            sourceScopeKey = scope,
            sourceScopeRevision = 1L,
            sequenceNumber = 10L,
            partIndex = null
        )!!

        // Subcase 1 (Exact Codex P2-7 Repro):
        // Write FULL10..FULL75 (66 segments, evicting FULL10 from 64-entry recentSegmentKeys) ->
        // deliver keyed download failure for FULL10 -> deliver successful retry of FULL10 ->
        // MUST contain all 66 segments cleanly with Saved(isPartial = false, warning = null)!
        val ref1 = AtomicReference<HlsStreamTapListener?>(null)
        var file1: File? = null
        val rec1 = newRecorderWithBoot(ref1) { file1 = it }
        rec1.startRecording(room, stream)
        awaitCondition(timeoutMs = 2_000L) { ref1.get() != null }
        val l1 = ref1.get()!!

        val expected66 = StringBuilder()
        for (seq in 10L..75L) {
            val payload = "F$seq|"
            expected66.append(payload)
            l1.onMediaSegment(makeFull(seq, payload))
        }
        awaitCondition(timeoutMs = 3_000L) { rec1.activeBytesWritten >= expected66.length.toLong() }

        l1.onMediaSegmentDropped(
            sourceGeneration = 1L,
            reason = HlsStreamTapHub.encodeDropReason("旧分片 #10 下载失败", dropKeyFull10),
            sourceScopeRevision = 1L
        )
        l1.onMediaSegment(makeFull(10L, "F10|"))
        Thread.sleep(80L)

        rec1.prepareStop()
        val saved1 = rec1.stopRecording()
        assertNotNull(saved1)
        assertEquals(expected66.toString(), file1!!.readText())
        assertFalse(
            "Failure + retry of already-committed FULL10 past 64-key ring MUST finish with isPartial == false",
            saved1!!.isPartial
        )
        assertNull(saved1.warning)

        // Subcase 2 (Failure WITHOUT retry after 66 segments):
        // Already committed in rev 1 ledger -> STILL Saved(isPartial = false, warning = null)!
        val ref2 = AtomicReference<HlsStreamTapListener?>(null)
        var file2: File? = null
        val rec2 = newRecorderWithBoot(ref2) { file2 = it }
        rec2.startRecording(room, stream)
        awaitCondition(timeoutMs = 2_000L) { ref2.get() != null }
        val l2 = ref2.get()!!

        for (seq in 10L..75L) {
            l2.onMediaSegment(makeFull(seq, "F$seq|"))
        }
        awaitCondition(timeoutMs = 3_000L) { rec2.activeBytesWritten >= expected66.length.toLong() }
        l2.onMediaSegmentDropped(
            sourceGeneration = 1L,
            reason = HlsStreamTapHub.encodeDropReason("旧分片 #10 下载失败（无重试）", dropKeyFull10),
            sourceScopeRevision = 1L
        )
        Thread.sleep(80L)

        rec2.prepareStop()
        val saved2 = rec2.stopRecording()
        assertNotNull(saved2)
        assertEquals(expected66.toString(), file2!!.readText())
        assertFalse(
            "Failure without retry of already-committed FULL10 past 64-key ring MUST finish with isPartial == false",
            saved2!!.isPartial
        )
        assertNull(saved2.warning)

        // Subcase 3 (Control — genuinely skipped #11 + drop #11 + late out-of-order #11):
        // MUST record gap and finish Saved(isPartial = true, warning != null)!
        val ref3 = AtomicReference<HlsStreamTapListener?>(null)
        var file3: File? = null
        val rec3 = newRecorderWithBoot(ref3) { file3 = it }
        rec3.startRecording(room, stream)
        awaitCondition(timeoutMs = 2_000L) { ref3.get() != null }
        val l3 = ref3.get()!!

        val expectedSkipped11 = StringBuilder()
        expectedSkipped11.append("F10|")
        l3.onMediaSegment(makeFull(10L, "F10|"))
        for (seq in 12L..75L) {
            val payload = "F$seq|"
            expectedSkipped11.append(payload)
            l3.onMediaSegment(makeFull(seq, payload))
        }
        awaitCondition(timeoutMs = 3_000L) { rec3.activeBytesWritten >= expectedSkipped11.length.toLong() }

        val dropKeyFull11 = HlsStreamTapHub.buildSegmentRecoveryKey(
            dedupKey = HlsPlaylistParser.normalizeSegmentDedupKey("$baseUrl/seg11.ts"),
            sourceScopeKey = scope,
            sourceScopeRevision = 1L,
            sequenceNumber = 11L,
            partIndex = null
        )!!
        l3.onMediaSegmentDropped(
            sourceGeneration = 1L,
            reason = HlsStreamTapHub.encodeDropReason("真实缺失 #11 下载失败", dropKeyFull11),
            sourceScopeRevision = 1L
        )
        l3.onMediaSegment(makeFull(11L, "F11|"))
        Thread.sleep(80L)

        rec3.prepareStop()
        val saved3 = rec3.stopRecording()
        assertNotNull(saved3)
        assertEquals(expectedSkipped11.toString(), file3!!.readText())
        assertTrue(
            "Truly skipped #11 with drop + late arrival MUST finish Saved(isPartial = true)",
            saved3!!.isPartial
        )
        assertNotNull(saved3.warning)

        // Subcase 4 (LL-HLS Part granularity past 64-key ring):
        // Committed PART(10, 0) + PART(10, 1) (provably complete) then FULL11..FULL75 ->
        // drop + retry of PART(10, 0) MUST stay clean (isPartial == false)!
        val ref4 = AtomicReference<HlsStreamTapListener?>(null)
        var file4: File? = null
        val rec4 = newRecorderWithBoot(ref4) { file4 = it }
        rec4.startRecording(room, stream)
        awaitCondition(timeoutMs = 2_000L) { ref4.get() != null }
        val l4 = ref4.get()!!

        val p0Key = HlsPlaylistParser.normalizeSegmentDedupKey("$baseUrl/seg10_p0.ts")
        val p1Key = HlsPlaylistParser.normalizeSegmentDedupKey("$baseUrl/seg10_p1.ts")
        l4.onPublishedSegmentPartSpecs(
            sourceGeneration = 1L,
            specs = listOf(
                HlsPublishedSegmentPartSpec(
                    sequenceNumber = 10L,
                    durationSec = 1.0,
                    expectedPartCount = 2,
                    sourceScopeKey = scope,
                    expectedPartKeys = listOf(p0Key, p1Key),
                    sourceScopeRevision = 1L
                )
            )
        )
        val expectedPartRun = StringBuilder("P10_0|P10_1|")
        l4.onMediaSegment(makePart(10L, 0, "P10_0|"))
        l4.onMediaSegment(makePart(10L, 1, "P10_1|"))
        for (seq in 11L..75L) {
            val payload = "F$seq|"
            expectedPartRun.append(payload)
            l4.onMediaSegment(makeFull(seq, payload))
        }
        awaitCondition(timeoutMs = 3_000L) { rec4.activeBytesWritten >= expectedPartRun.length.toLong() }

        val dropKeyPart10P0 = HlsStreamTapHub.buildSegmentRecoveryKey(
            dedupKey = p0Key,
            sourceScopeKey = scope,
            sourceScopeRevision = 1L,
            sequenceNumber = 10L,
            partIndex = 0
        )!!
        l4.onMediaSegmentDropped(
            sourceGeneration = 1L,
            reason = HlsStreamTapHub.encodeDropReason("旧部分分片 #10.0 失败", dropKeyPart10P0),
            sourceScopeRevision = 1L
        )
        l4.onMediaSegment(makePart(10L, 0, "P10_0|"))
        Thread.sleep(80L)

        rec4.prepareStop()
        val saved4 = rec4.stopRecording()
        assertNotNull(saved4)
        assertEquals(expectedPartRun.toString(), file4!!.readText())
        assertFalse(
            "Failure + retry of already-committed PART(10, 0) past 64-key ring MUST finish with isPartial == false",
            saved4!!.isPartial
        )
        assertNull(saved4.warning)
    }

    @Test
    fun `Round18 Finding1_2_6 P1-2 shared HLS EXT-X-SKIP delta playlist writes seg40 and seg41 cleanly and blocks unverified skip`() {
        val baseUrl = "https://cdn-r18-p12.example.com/live"
        val playlist1 = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXTINF:2.0,
            seg40.ts
        """.trimIndent()
        val deltaPlaylist2 = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-SKIP:SKIPPED-SEGMENTS=1
            #EXTINF:2.0,
            seg41.ts
        """.trimIndent()

        // Subcase 1 (Exact Codex P1-2 Repro):
        // Write #40 -> receive delta playlist (MEDIA-SEQUENCE:40, SKIPPED-SEGMENTS=1, seg41.ts) ->
        // tee seg41.ts -> file contains BOTH #40 AND #41 with Saved(isPartial = false, warning = null)!
        val hub1 = HlsStreamTapHub()
        val resources1 = HashMap<String, ByteArray>().apply {
            put("$baseUrl/live.m3u8", playlist1.toByteArray())
            put("$baseUrl/live.m3u8?_HLS_skip=YES", deltaPlaylist2.toByteArray())
            put("$baseUrl/seg40.ts", "SEG40|".toByteArray())
            put("$baseUrl/seg41.ts", "SEG41|".toByteArray())
        }
        val tee1 = TeeingHlsDataSource.Factory(InMemoryHlsDataSourceFactory(resources1), hub1, sourceGeneration = 1L)
        val provider1 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub1.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub1.detachListener(listener) }, boot)
            }
        }
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/live.m3u8")
        var file1: File? = null
        val rec1 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { file1 = it },
            tapProvider = provider1
        )
        val (room, stream) = sampleHlsRoomAndStream("$baseUrl/live.m3u8")
        rec1.startRecording(room, stream)
        awaitCondition(timeoutMs = 2_000L) { hub1.activeListener != null }

        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/seg40.ts")
        awaitCondition(timeoutMs = 2_000L) { rec1.activeBytesWritten >= "SEG40|".length.toLong() }

        // Receive delta update skipping #40 -> #41 gets sequenceNumber=41
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/live.m3u8?_HLS_skip=YES")
        assertFalse(hub1.currentScopeHasUnverifiedDeltaSkip)
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/seg41.ts")
        awaitCondition(timeoutMs = 2_000L) { rec1.activeBytesWritten >= "SEG40|SEG41|".length.toLong() }

        val stop1 = rec1.prepareStop()
        val saved1 = rec1.stopRecording(stop1)
        assertNotNull("Expected clean Saved recording, got ${rec1.state.value}", saved1)
        assertEquals("SEG40|SEG41|", file1!!.readText())
        assertFalse("Verified #EXT-X-SKIP delta recording MUST finish with isPartial == false", saved1!!.isPartial)
        assertNull("Verified #EXT-X-SKIP delta recording MUST have warning == null", saved1.warning)

        // Subcase 2 (Control — delta playlist WITHOUT prior #40 history loaded BEFORE attach):
        // MUST NOT silently write unverified seg41 or return Saved(isPartial = false)!
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(InMemoryHlsDataSourceFactory(resources1), hub2, sourceGeneration = 1L)
        val provider2 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub2.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub2.detachListener(listener) }, boot)
            }
        }
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/live.m3u8?_HLS_skip=YES")
        assertTrue("Delta without prior history MUST set currentScopeHasUnverifiedDeltaSkip == true", hub2.currentScopeHasUnverifiedDeltaSkip)

        val rec2 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory {},
            tapProvider = provider2
        )
        rec2.startRecording(room, stream)
        awaitCondition(timeoutMs = 2_000L) { hub2.activeListener != null }
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/seg41.ts")
        Thread.sleep(100L)

        val stop2 = rec2.prepareStop()
        val saved2 = rec2.stopRecording(stop2)
        assertNull("Unverified delta with 0 valid prior segments MUST NOT return Saved", saved2)
        assertEquals(0L, rec2.activeBytesWritten)
        assertTrue("Expected Failed state for unverified delta playlist, got ${rec2.state.value}", rec2.state.value is RecordingState.Failed)
    }

    @Test
    fun `Round18 Finding1_2_6 P2-3 unresolved EXT-X-MAP loaded before attach never writes bare media or reports complete`() {
        val baseUrl = "https://cdn-r18-p23.example.com/live"
        val unresolvedMapPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-MAP:URI="{${'$'}missing}.mp4"
            #EXTINF:2.0,
            segment40.m4s
        """.trimIndent()
        val validFirstPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:39
            #EXT-X-MAP:URI="init39.mp4"
            #EXTINF:2.0,
            segment39.m4s
        """.trimIndent()

        // Subcase 1 (Exact Codex P2-3 Repro):
        // Load playlist with #EXT-X-MAP:URI="{$missing}.mp4" + segment40.m4s BEFORE attaching recorder,
        // THEN attach recorder, THEN player delivers segment40.m4s -> 0 bare bytes written, NEVER Saved(isPartial=false)!
        val hub1 = HlsStreamTapHub()
        val resources = mapOf(
            "$baseUrl/badmap.m3u8" to unresolvedMapPlaylist.toByteArray(),
            "$baseUrl/segment40.m4s" to "BARE_M4S_PAYLOAD_MUST_NOT_WRITE".toByteArray(),
            "$baseUrl/good.m3u8" to validFirstPlaylist.toByteArray(),
            "$baseUrl/init39.mp4" to "INIT39|".toByteArray(),
            "$baseUrl/segment39.m4s" to "SEG39|".toByteArray()
        )
        val tee1 = TeeingHlsDataSource.Factory(InMemoryHlsDataSourceFactory(resources), hub1, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/badmap.m3u8")
        assertTrue(hub1.currentScopeHasUnresolvedInitMap)
        assertTrue(hub1.usesFmp4InitMap)
        assertNull("segment40.m4s under unresolved #EXT-X-MAP MUST NOT be registered", hub1.findMediaSegment("$baseUrl/segment40.m4s", "$baseUrl/segment40.m4s", null))

        val provider1 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub1.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub1.detachListener(listener) }, boot)
            }
        }
        var file1: File? = null
        val rec1 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { file1 = it },
            tapProvider = provider1
        )
        val (room, stream) = sampleHlsRoomAndStream("$baseUrl/badmap.m3u8")
        rec1.startRecording(room, stream)
        awaitCondition(timeoutMs = 2_000L) { hub1.activeListener != null }

        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/segment40.m4s")
        Thread.sleep(100L)

        val stop1 = rec1.prepareStop()
        val saved1 = rec1.stopRecording(stop1)
        assertNull("Bare media under unresolved #EXT-X-MAP MUST NEVER produce Saved", saved1)
        assertTrue(
            "Bare media under unresolved #EXT-X-MAP MUST fail explicitly, got ${rec1.state.value}",
            rec1.state.value is RecordingState.Failed
        )
        val sinkFile1 = file1
        assertTrue("Empty discarded sink file must have 0 bytes or not exist", sinkFile1 == null || !sinkFile1.exists() || sinkFile1.length() == 0L)

        // Subcase 2 (Prior valid init39+seg39 written, THEN update to unresolved #EXT-X-MAP + seg40):
        // Must preserve ONLY INIT39|SEG39| (0 bare bytes from seg40) and report Saved(isPartial = true)!
        val hub2 = HlsStreamTapHub()
        var activePlaylistText = validFirstPlaylist
        val dynamicFactory = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var currentUrl: String? = null
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String? get() = currentUrl
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun open(dataSpec: DataSpec): Long {
                    val url = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    currentUrl = url
                    data = when (url) {
                        "$baseUrl/live.m3u8" -> activePlaylistText.toByteArray()
                        else -> resources[url] ?: throw IOException("404: $url")
                    }
                    pos = 0
                    return data.size.toLong()
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val n = minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, n)
                    pos += n
                    return n
                }
                override fun getUri(): Uri? = null
                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                }
            }
        }
        val tee2 = TeeingHlsDataSource.Factory(dynamicFactory, hub2, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/live.m3u8")
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/init39.mp4")

        val provider2 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub2.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub2.detachListener(listener) }, boot)
            }
        }
        var file2: File? = null
        val rec2 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { file2 = it },
            tapProvider = provider2
        )
        rec2.startRecording(room, stream.copy(url = "$baseUrl/live.m3u8"))
        awaitCondition(timeoutMs = 2_000L) { hub2.activeListener != null }

        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/segment39.m4s")
        awaitCondition(timeoutMs = 2_000L) { rec2.activeBytesWritten >= "INIT39|SEG39|".length.toLong() }

        activePlaylistText = unresolvedMapPlaylist
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/live.m3u8")
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/segment40.m4s")
        Thread.sleep(100L)

        val stop2 = rec2.prepareStop()
        val saved2 = rec2.stopRecording(stop2)
        assertNotNull(saved2)
        assertEquals("Only valid INIT39|SEG39| may be written (0 bare seg40 bytes)", "INIT39|SEG39|", file2!!.readText())
        assertTrue("Dropped bare seg40 under unresolved #EXT-X-MAP MUST mark isPartial == true", saved2!!.isPartial)
        assertNotNull(saved2.warning)
    }

    @Test
    fun `Round18 Finding2_6 P2-4 shared HLS recorder tees Media3 QUERYPARAM plus-as-space and chained EXT-X-DEFINE cleanly`() {
        val baseUrl = "https://cdn-r18-p24-rec.example.com/live"
        val queryPlusPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:42
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXTINF:2.0,
            {${'$'}clip}.ts
        """.trimIndent()
        val chainedPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:42
            #EXT-X-DEFINE:NAME="prefix",VALUE="file"
            #EXT-X-DEFINE:NAME="clip",VALUE="{${'$'}prefix}42"
            #EXTINF:2.0,
            {${'$'}clip}.ts
        """.trimIndent()
        val resources = mapOf(
            "$baseUrl/qplus.m3u8?clip=a+b" to queryPlusPlaylist.toByteArray(),
            "$baseUrl/a%20b.ts" to "MEDIA3_SPACE_42|".toByteArray(),
            "$baseUrl/chained.m3u8" to chainedPlaylist.toByteArray(),
            "$baseUrl/file42.ts" to "CHAINED_42|".toByteArray(),
            "$baseUrl/mismatch99.ts" to "MISMATCH_99|".toByteArray()
        )

        // Subcase 1: Media3 requests a%20b.ts for ?clip=a+b -> clean full recording!
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(InMemoryHlsDataSourceFactory(resources), hub1, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/qplus.m3u8?clip=a+b")
        val provider1 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub1.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub1.detachListener(listener) }, boot)
            }
        }
        var file1: File? = null
        val rec1 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { file1 = it },
            tapProvider = provider1
        )
        val (room1, stream1) = sampleHlsRoomAndStream("$baseUrl/qplus.m3u8?clip=a+b")
        rec1.startRecording(room1, stream1)
        awaitCondition(timeoutMs = 2_000L) { hub1.activeListener != null }
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/a%20b.ts")
        awaitCondition(timeoutMs = 2_000L) { rec1.activeBytesWritten >= "MEDIA3_SPACE_42|".length.toLong() }
        val saved1 = rec1.stopRecording(rec1.prepareStop())
        assertNotNull(saved1)
        assertEquals("MEDIA3_SPACE_42|", file1!!.readText())
        assertFalse(saved1!!.isPartial)
        assertNull(saved1.warning)

        // Subcase 2: Chained NAME/VALUE -> clean full recording, and unmatched DEFINE segment marks partial!
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(InMemoryHlsDataSourceFactory(resources), hub2, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/chained.m3u8")
        val provider2 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub2.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub2.detachListener(listener) }, boot)
            }
        }
        var file2: File? = null
        val rec2 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { file2 = it },
            tapProvider = provider2
        )
        val (room2, stream2) = sampleHlsRoomAndStream("$baseUrl/chained.m3u8")
        rec2.startRecording(room2, stream2)
        awaitCondition(timeoutMs = 2_000L) { hub2.activeListener != null }
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/file42.ts")
        awaitCondition(timeoutMs = 2_000L) { rec2.activeBytesWritten >= "CHAINED_42|".length.toLong() }
        val saved2 = rec2.stopRecording(rec2.prepareStop())
        assertNotNull(saved2)
        assertEquals("CHAINED_42|", file2!!.readText())
        assertFalse(saved2!!.isPartial)
        assertNull(saved2.warning)

        // Subcase 3 (Defense-in-depth): unmatched segment in DEFINE scope marks partial instead of silent drop
        var file3: File? = null
        val rec3 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { file3 = it },
            tapProvider = provider2
        )
        rec3.startRecording(room2, stream2)
        awaitCondition(timeoutMs = 2_000L) { hub2.activeListener != null }
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/file42.ts")
        awaitCondition(timeoutMs = 2_000L) { rec3.activeBytesWritten >= "CHAINED_42|".length.toLong() }
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/mismatch99.ts")
        Thread.sleep(100L)
        val saved3 = rec3.stopRecording(rec3.prepareStop())
        assertNotNull(saved3)
        assertEquals("CHAINED_42|", file3!!.readText())
        assertTrue("Unmatched DEFINE segment drop MUST mark recording isPartial == true", saved3!!.isPartial)
        assertNotNull(saved3.warning)
    }

    @Test
    fun `Round19 Finding1_2_6 P1-2 shared HLS recorder isolates Media3 QUERYPARAM alias from literal a+b for both media and init segments`() {
        val baseUrl = "https://cdn-r19-p12-rec.example.com/live"

        // Subcase 1 (Exact Codex Round 18 P1-2 Media Repro):
        // Playlist at ?clip=a+b has #EXT-X-DEFINE:QUERYPARAM="clip",
        // Seg #42 = {$clip}.ts (Media3 requests a%20b.ts), Seg #43 = literal a+b.ts (Media3 requests a+b.ts).
        // BOTH Seg #42 AND Seg #43 MUST be written with Saved(isPartial = false, warning = null)!
        val mediaPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:42
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXTINF:2.0,
            {${'$'}clip}.ts
            #EXTINF:2.0,
            a+b.ts
        """.trimIndent()
        val mediaResources = mapOf(
            "$baseUrl/media.m3u8?clip=a+b" to mediaPlaylist.toByteArray(),
            "$baseUrl/a%20b.ts" to "SEG42|".toByteArray(),
            "$baseUrl/a+b.ts" to "SEG43|".toByteArray()
        )
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(InMemoryHlsDataSourceFactory(mediaResources), hub1, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/media.m3u8?clip=a+b")
        val provider1 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub1.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub1.detachListener(listener) }, boot)
            }
        }
        var file1: File? = null
        val rec1 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { file1 = it },
            tapProvider = provider1
        )
        val (room1, stream1) = sampleHlsRoomAndStream("$baseUrl/media.m3u8?clip=a+b")
        rec1.startRecording(room1, stream1)
        awaitCondition(timeoutMs = 2_000L) { hub1.activeListener != null }

        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/a%20b.ts")
        awaitCondition(timeoutMs = 2_000L) { rec1.activeBytesWritten >= "SEG42|".length.toLong() }
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/a+b.ts")
        awaitCondition(timeoutMs = 2_000L) { rec1.activeBytesWritten >= "SEG42|SEG43|".length.toLong() }

        val saved1 = rec1.stopRecording(rec1.prepareStop())
        assertNotNull(saved1)
        assertEquals("BOTH Media3 a%20b.ts (#42) AND literal a+b.ts (#43) MUST be written", "SEG42|SEG43|", file1!!.readText())
        assertFalse("Must NOT mark partial", saved1!!.isPartial)
        assertNull("Must NOT report warning", saved1.warning)

        // Subcase 2 (Exact Codex Round 18 P1-2 Init Repro):
        // Init 1 = {$clip}.mp4 (Media3 requests a%20b.mp4 -> INIT1|) + Seg #42 (SEG42|),
        // then #EXT-X-DISCONTINUITY + Init 2 = literal a+b.mp4 (Media3 requests a+b.mp4 -> INIT2|) + Seg #43 (SEG43|).
        // BOTH INIT1| AND INIT2| MUST be written -> INIT1|SEG42|INIT2|SEG43| with Saved(isPartial = false, warning = null)!
        val initPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:42
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="{${'$'}clip}.mp4"
            #EXTINF:2.0,
            seg42.m4s
            #EXT-X-DISCONTINUITY
            #EXT-X-MAP:URI="a+b.mp4"
            #EXTINF:2.0,
            seg43.m4s
        """.trimIndent()
        val initResources = mapOf(
            "$baseUrl/fmp4.m3u8?clip=a+b" to initPlaylist.toByteArray(),
            "$baseUrl/a%20b.mp4" to "INIT1|".toByteArray(),
            "$baseUrl/seg42.m4s" to "SEG42|".toByteArray(),
            "$baseUrl/a+b.mp4" to "INIT2|".toByteArray(),
            "$baseUrl/seg43.m4s" to "SEG43|".toByteArray()
        )
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(InMemoryHlsDataSourceFactory(initResources), hub2, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/fmp4.m3u8?clip=a+b")
        val provider2 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub2.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub2.detachListener(listener) }, boot)
            }
        }
        var file2: File? = null
        val rec2 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { file2 = it },
            tapProvider = provider2
        )
        val (room2, stream2) = sampleHlsRoomAndStream("$baseUrl/fmp4.m3u8?clip=a+b")
        rec2.startRecording(room2, stream2)
        awaitCondition(timeoutMs = 2_000L) { hub2.activeListener != null }

        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/a%20b.mp4")
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/seg42.m4s")
        awaitCondition(timeoutMs = 2_000L) { rec2.activeBytesWritten >= "INIT1|SEG42|".length.toLong() }
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/a+b.mp4")
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/seg43.m4s")
        awaitCondition(timeoutMs = 2_000L) { rec2.activeBytesWritten >= "INIT1|SEG42|INIT2|SEG43|".length.toLong() }

        val saved2 = rec2.stopRecording(rec2.prepareStop())
        assertNotNull(saved2)
        assertEquals(
            "BOTH Init 1 (a%20b.mp4) AND Init 2 (a+b.mp4) MUST be written across discontinuity",
            "INIT1|SEG42|INIT2|SEG43|",
            file2!!.readText()
        )
        assertFalse(saved2!!.isPartial)
        assertNull(saved2.warning)

        // Subcase 3 (Pre-attach Init 1 cached in hub BEFORE attach, followed by seg42, Init 2, seg43):
        val hub3 = HlsStreamTapHub()
        val tee3 = TeeingHlsDataSource.Factory(InMemoryHlsDataSourceFactory(initResources), hub3, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee3.createDataSource(), "$baseUrl/fmp4.m3u8?clip=a+b")
        simulatePlayerReadToEof(tee3.createDataSource(), "$baseUrl/a%20b.mp4")
        val provider3 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub3.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub3.detachListener(listener) }, boot)
            }
        }
        var file3: File? = null
        val rec3 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { file3 = it },
            tapProvider = provider3
        )
        rec3.startRecording(room2, stream2)
        awaitCondition(timeoutMs = 2_000L) { hub3.activeListener != null }
        simulatePlayerReadToEof(tee3.createDataSource(), "$baseUrl/seg42.m4s")
        awaitCondition(timeoutMs = 2_000L) { rec3.activeBytesWritten >= "INIT1|SEG42|".length.toLong() }
        simulatePlayerReadToEof(tee3.createDataSource(), "$baseUrl/a+b.mp4")
        simulatePlayerReadToEof(tee3.createDataSource(), "$baseUrl/seg43.m4s")
        awaitCondition(timeoutMs = 2_000L) { rec3.activeBytesWritten >= "INIT1|SEG42|INIT2|SEG43|".length.toLong() }
        val saved3 = rec3.stopRecording(rec3.prepareStop())
        assertNotNull(saved3)
        assertEquals("INIT1|SEG42|INIT2|SEG43|", file3!!.readText())
        assertFalse(saved3!!.isPartial)
        assertNull(saved3.warning)

        // Subcase 4 (Collision control): Non-Media3 client hitting ambiguous RFC fallback collision
        // MUST record an unrecoverable drop (Saved(isPartial = true)) rather than silent data loss!
        val rfcCollisionPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-DEFINE:QUERYPARAM="p"
            #EXT-X-DEFINE:QUERYPARAM="q"
            #EXTINF:2.0,
            seg41.ts
            #EXTINF:2.0,
            {${'$'}p}+z.ts
            #EXTINF:2.0,
            x+{${'$'}q}.ts
        """.trimIndent()
        val collisionResources = mapOf(
            "$baseUrl/collide.m3u8?p=x+y&q=y+z" to rfcCollisionPlaylist.toByteArray(),
            "$baseUrl/seg41.ts" to "SEG41|".toByteArray(),
            "$baseUrl/x+y+z.ts" to "AMBIGUOUS|".toByteArray()
        )
        val hub4 = HlsStreamTapHub()
        val tee4 = TeeingHlsDataSource.Factory(InMemoryHlsDataSourceFactory(collisionResources), hub4, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee4.createDataSource(), "$baseUrl/collide.m3u8?p=x+y&q=y+z")
        val provider4 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub4.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub4.detachListener(listener) }, boot)
            }
        }
        var file4: File? = null
        val rec4 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { file4 = it },
            tapProvider = provider4
        )
        val (room4, stream4) = sampleHlsRoomAndStream("$baseUrl/collide.m3u8?p=x+y&q=y+z")
        rec4.startRecording(room4, stream4)
        awaitCondition(timeoutMs = 2_000L) { hub4.activeListener != null }
        simulatePlayerReadToEof(tee4.createDataSource(), "$baseUrl/seg41.ts")
        awaitCondition(timeoutMs = 2_000L) { rec4.activeBytesWritten >= "SEG41|".length.toLong() }
        simulatePlayerReadToEof(tee4.createDataSource(), "$baseUrl/x+y+z.ts")
        Thread.sleep(100L)
        val saved4 = rec4.stopRecording(rec4.prepareStop())
        assertNotNull(saved4)
        assertEquals("Ambiguous colliding RFC fallback segment MUST NOT be written", "SEG41|", file4!!.readText())
        assertTrue("Ambiguous RFC fallback collision MUST mark recording isPartial == true", saved4!!.isPartial)
        assertNotNull(saved4.warning)
    }

    @Test
    fun `Round19 Finding1_2_6 P2-2 same-scope refresh to unresolved EXT-X-MAP evicts stale registration and blocks at both open and EOF`() {
        val baseUrl = "https://cdn-r19-p22.example.com/live"
        val initialPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:39
            #EXT-X-MAP:URI="init39.mp4"
            #EXTINF:2.0,
            seg39.m4s
            #EXTINF:2.0,
            seg40.m4s
        """.trimIndent()
        val refreshedUnresolvedPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-MAP:URI="{${'$'}missing}.mp4"
            #EXTINF:2.0,
            seg40.m4s
        """.trimIndent()
        val staticResources = mapOf(
            "$baseUrl/init39.mp4" to "INIT39|".toByteArray(),
            "$baseUrl/seg39.m4s" to "SEG39|".toByteArray(),
            "$baseUrl/seg40.m4s" to "SEG40_MUST_NOT_WRITE|".toByteArray()
        )

        // Subcase 1 (Exact Codex Round 18 P2-2 Repro — open AFTER refresh):
        // Load live.m3u8 with init39 + seg39 + seg40 -> read init39 + seg39 ONLY ->
        // refresh same live.m3u8 with #EXT-X-MAP:URI="{$missing}.mp4" + seg40 ->
        // open & read seg40 -> output MUST be ONLY INIT39|SEG39| and Saved(isPartial = true, warning != null)!
        var activePlaylist1 = initialPlaylist
        val factory1 = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var currentUrl: String? = null
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String? get() = currentUrl
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    val url = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    currentUrl = url
                    data = when (url) {
                        "$baseUrl/live.m3u8" -> activePlaylist1.toByteArray()
                        else -> staticResources[url] ?: throw IOException("404: $url")
                    }
                    pos = 0
                    return data.size.toLong()
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val n = minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, n)
                    pos += n
                    return n
                }
                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                }
            }
        }
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(factory1, hub1, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/live.m3u8")
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/init39.mp4")
        assertNotNull(hub1.findMediaSegment("$baseUrl/seg40.m4s", "$baseUrl/seg40.m4s", null))

        val provider1 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub1.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub1.detachListener(listener) }, boot)
            }
        }
        var file1: File? = null
        val rec1 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { file1 = it },
            tapProvider = provider1
        )
        val (room, stream) = sampleHlsRoomAndStream("$baseUrl/live.m3u8")
        rec1.startRecording(room, stream)
        awaitCondition(timeoutMs = 2_000L) { hub1.activeListener != null }

        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/seg39.m4s")
        awaitCondition(timeoutMs = 2_000L) { rec1.activeBytesWritten >= "INIT39|SEG39|".length.toLong() }

        // Refresh SAME URL live.m3u8 with unresolved #EXT-X-MAP + seg40.m4s
        activePlaylist1 = refreshedUnresolvedPlaylist
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/live.m3u8")
        assertNull(
            "Same-scope refresh with unresolved #EXT-X-MAP MUST evict stale seg40.m4s registration",
            hub1.findMediaSegment("$baseUrl/seg40.m4s", "$baseUrl/seg40.m4s", null)
        )

        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/seg40.m4s")
        Thread.sleep(100L)

        val saved1 = rec1.stopRecording(rec1.prepareStop())
        assertNotNull(saved1)
        assertEquals("Stale seg40.m4s MUST NOT be written with obsolete init39.mp4", "INIT39|SEG39|", file1!!.readText())
        assertTrue("Blocking unresolved-init seg40.m4s MUST mark Saved(isPartial = true)", saved1!!.isPartial)
        assertNotNull(saved1.warning)

        // Subcase 2 (EOF-time invalidation — open BEFORE refresh, complete AFTER refresh):
        var activePlaylist2 = initialPlaylist
        val factory2 = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var currentUrl: String? = null
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String? get() = currentUrl
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    val url = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    currentUrl = url
                    data = when (url) {
                        "$baseUrl/live.m3u8" -> activePlaylist2.toByteArray()
                        else -> staticResources[url] ?: throw IOException("404: $url")
                    }
                    pos = 0
                    return data.size.toLong()
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val n = minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, n)
                    pos += n
                    return n
                }
                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                }
            }
        }
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(factory2, hub2, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/live.m3u8")
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/init39.mp4")
        val provider2 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub2.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub2.detachListener(listener) }, boot)
            }
        }
        var file2: File? = null
        val rec2 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { file2 = it },
            tapProvider = provider2
        )
        rec2.startRecording(room, stream)
        awaitCondition(timeoutMs = 2_000L) { hub2.activeListener != null }

        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/seg39.m4s")
        awaitCondition(timeoutMs = 2_000L) { rec2.activeBytesWritten >= "INIT39|SEG39|".length.toLong() }

        // Open seg40.m4s BEFORE playlist refreshes (so matchedAtOpen pins stale init39.mp4!)
        val seg40Ds = tee2.createDataSource()
        seg40Ds.open(buildPureJvmDataSpec("$baseUrl/seg40.m4s"))
        val scratch = ByteArray(8)
        assertTrue(seg40Ds.read(scratch, 0, 5) > 0)

        // Refresh SAME URL live.m3u8 to unresolved #EXT-X-MAP BEFORE seg40.m4s reaches EOF!
        activePlaylist2 = refreshedUnresolvedPlaylist
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/live.m3u8")

        // Now drive seg40.m4s to EOF -> MUST be blocked at EOF with unrecoverable gap!
        while (seg40Ds.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        seg40Ds.close()
        Thread.sleep(100L)

        val saved2 = rec2.stopRecording(rec2.prepareStop())
        assertNotNull(saved2)
        assertEquals(
            "In-flight seg40.m4s invalidated by unresolved-init refresh BEFORE EOF MUST NOT be written",
            "INIT39|SEG39|",
            file2!!.readText()
        )
        assertTrue("EOF-time unresolved-init block MUST mark Saved(isPartial = true)", saved2!!.isPartial)
        assertNotNull(saved2.warning)

        // Subcase 3 (Combined P2-2 + P2-3): same-scope refresh with unverified #EXT-X-SKIP
        // (previous snapshot only had #40 + #41, refresh declares MEDIA-SEQUENCE:39, SKIPPED-SEGMENTS=2, seg41)
        // MUST evict stale seg41 registration and block seg41 with Saved(isPartial = true)!
        val skipInitPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXTINF:2.0,
            seg40.ts
            #EXTINF:2.0,
            seg41.ts
        """.trimIndent()
        val unverifiedDeltaRefresh = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:39
            #EXT-X-SKIP:SKIPPED-SEGMENTS=2
            #EXTINF:2.0,
            seg41.ts
        """.trimIndent()
        var activePlaylist3 = skipInitPlaylist
        val factory3 = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var currentUrl: String? = null
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String? get() = currentUrl
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    val url = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    currentUrl = url
                    data = when (url) {
                        "$baseUrl/delta-live.m3u8", "$baseUrl/delta-live.m3u8?_HLS_skip=YES" ->
                            activePlaylist3.toByteArray()
                        "$baseUrl/seg40.ts" -> "SEG40|".toByteArray()
                        "$baseUrl/seg41.ts" -> "SEG41_UNVERIFIED_MUST_NOT_WRITE|".toByteArray()
                        else -> throw IOException("404: $url")
                    }
                    pos = 0
                    return data.size.toLong()
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val n = minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, n)
                    pos += n
                    return n
                }
                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                }
            }
        }
        val hub3 = HlsStreamTapHub()
        val tee3 = TeeingHlsDataSource.Factory(factory3, hub3, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee3.createDataSource(), "$baseUrl/delta-live.m3u8")
        val provider3 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub3.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub3.detachListener(listener) }, boot)
            }
        }
        var file3: File? = null
        val rec3 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { file3 = it },
            tapProvider = provider3
        )
        val (room3, stream3) = sampleHlsRoomAndStream("$baseUrl/delta-live.m3u8")
        rec3.startRecording(room3, stream3)
        awaitCondition(timeoutMs = 2_000L) { hub3.activeListener != null }

        simulatePlayerReadToEof(tee3.createDataSource(), "$baseUrl/seg40.ts")
        awaitCondition(timeoutMs = 2_000L) { rec3.activeBytesWritten >= "SEG40|".length.toLong() }

        activePlaylist3 = unverifiedDeltaRefresh
        simulatePlayerReadToEof(tee3.createDataSource(), "$baseUrl/delta-live.m3u8?_HLS_skip=YES")
        assertTrue(hub3.currentScopeHasUnverifiedDeltaSkip)
        assertNull(hub3.findMediaSegment("$baseUrl/seg41.ts", "$baseUrl/seg41.ts", null))

        simulatePlayerReadToEof(tee3.createDataSource(), "$baseUrl/seg41.ts")
        Thread.sleep(100L)

        val saved3 = rec3.stopRecording(rec3.prepareStop())
        assertNotNull(saved3)
        assertEquals("SEG40|", file3!!.readText())
        assertTrue("Unverified #EXT-X-SKIP refresh MUST block stale seg41 and mark isPartial == true", saved3!!.isPartial)
        assertNotNull(saved3.warning)
    }

    @Test
    fun `Round20 Finding1_7 P1-1 E2E recorder rejects Media3-demuxed Variant A before external audio arrives and records muxed Variant C`() {
        val baseUrl = "https://cdn-r20-p11-rec.example.com/live"
        val masterUrl = "$baseUrl/master.m3u8?grp=a+b"
        val masterText = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-DEFINE:QUERYPARAM="grp"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="{${'$'}grp}",NAME="External",URI="ext-audio.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a+b",NAME="Muxed"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="{${'$'}grp}"
            video-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2",AUDIO="a+b"
            video-c.m3u8
        """.trimIndent()
        val videoAText = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:10
            #EXTINF:2.0,
            seg-a10.ts
        """.trimIndent()
        val videoCText = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:20
            #EXTINF:2.0,
            seg-c20.ts
        """.trimIndent()

        val resources = mapOf(
            masterUrl to masterText.toByteArray(),
            "$baseUrl/video-a.m3u8" to videoAText.toByteArray(),
            "$baseUrl/seg-a10.ts" to "VIDEO_ONLY_A10|".toByteArray(),
            "$baseUrl/video-c.m3u8" to videoCText.toByteArray(),
            "$baseUrl/seg-c20.ts" to "MUXED_C20|".toByteArray()
        )
        val factory = InMemoryHlsDataSourceFactory(resources)

        // Subcase 1: Player opens Master + ONLY Variant A video playlist + video segment (BEFORE ext-audio.m3u8 arrives!)
        val hubA = HlsStreamTapHub()
        val teeA = TeeingHlsDataSource.Factory(factory, hubA, sourceGeneration = 1L)
        simulatePlayerReadToEof(teeA.createDataSource(), masterUrl)

        val providerA = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hubA.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hubA.detachListener(listener) }, boot)
            }
        }
        var fileA: File? = null
        val recA = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { fileA = it },
            tapProvider = providerA
        )
        val (roomA, streamA) = sampleHlsRoomAndStream(masterUrl)
        recA.startRecording(roomA, streamA)
        awaitCondition(timeoutMs = 2_000L) { hubA.activeListener != null }

        simulatePlayerReadToEof(teeA.createDataSource(), "$baseUrl/video-a.m3u8")
        assertTrue(
            "Variant A (AUDIO={\$grp} -> Media3 group 'a b') MUST immediately flag hasIncompatibleExternalAudio == true on commit",
            hubA.hasIncompatibleExternalAudio
        )
        simulatePlayerReadToEof(teeA.createDataSource(), "$baseUrl/seg-a10.ts")
        Thread.sleep(100L)

        val savedA = recA.stopRecording(recA.prepareStop())
        assertEquals("ZERO video-only bytes of Variant A may be written", 0L, recA.activeBytesWritten)
        assertTrue(
            "Output file must not contain Variant A video-only bytes",
            fileA?.let { !it.exists() || !it.readText().contains("VIDEO_ONLY_A10") } ?: true
        )
        assertFalse(
            "Recorder MUST NEVER return Saved(isPartial = false, warning = null) for Media3-demuxed Variant A",
            savedA != null && !savedA.isPartial && savedA.warning == null
        )

        // Subcase 2 (Control): Variant C (AUDIO="a+b", muxed!) records cleanly with Saved(isPartial = false, warning = null)
        val hubC = HlsStreamTapHub()
        val teeC = TeeingHlsDataSource.Factory(factory, hubC, sourceGeneration = 1L)
        simulatePlayerReadToEof(teeC.createDataSource(), masterUrl)
        val providerC = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hubC.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hubC.detachListener(listener) }, boot)
            }
        }
        var fileC: File? = null
        val recC = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { fileC = it },
            tapProvider = providerC
        )
        val (roomC, streamC) = sampleHlsRoomAndStream(masterUrl)
        recC.startRecording(roomC, streamC)
        awaitCondition(timeoutMs = 2_000L) { hubC.activeListener != null }

        simulatePlayerReadToEof(teeC.createDataSource(), "$baseUrl/video-c.m3u8")
        assertFalse("Muxed Variant C MUST keep hasIncompatibleExternalAudio == false", hubC.hasIncompatibleExternalAudio)
        simulatePlayerReadToEof(teeC.createDataSource(), "$baseUrl/seg-c20.ts")
        awaitCondition(timeoutMs = 2_000L) { recC.activeBytesWritten >= "MUXED_C20|".length.toLong() }

        val savedC = recC.stopRecording(recC.prepareStop())
        assertNotNull(savedC)
        assertEquals("MUXED_C20|", fileC!!.readText())
        assertFalse("Muxed Variant C MUST return isPartial == false", savedC!!.isPartial)
        assertNull("Muxed Variant C MUST return warning == null", savedC.warning)
    }

    @Test
    fun `Round20 Finding2_6 P2-2 E2E recorder completes sole whole-segment EXT-X-PART takeover and still blocks 2-part collision`() {
        val baseUrl = "https://cdn-r20-p22-rec.example.com/live"
        val initPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXTINF:2.0,
            seg40.ts
        """.trimIndent()
        val solePartTakeoverDelta = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-SKIP:SKIPPED-SEGMENTS=1
            #EXT-X-PART:DURATION=2.0,URI="seg41.ts",INDEPENDENT=YES
            #EXTINF:2.0,
            seg41.ts
        """.trimIndent()
        val twoPartCollisionDelta = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-SKIP:SKIPPED-SEGMENTS=1
            #EXT-X-PART:DURATION=1.0,URI="seg41.ts",INDEPENDENT=YES
            #EXT-X-PART:DURATION=1.0,URI="seg41-p1.ts"
            #EXTINF:2.0,
            seg41.ts
        """.trimIndent()

        // Subcase 1: Exact Codex repro — sole whole-segment covering EXT-X-PART + full #EXTINF sharing seg41.ts
        var activePlaylist1 = initPlaylist
        val factory1 = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var currentUrl: String? = null
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String? get() = currentUrl
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    val url = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    currentUrl = url
                    data = when (url) {
                        "$baseUrl/live.m3u8", "$baseUrl/live.m3u8?_HLS_skip=YES" -> activePlaylist1.toByteArray()
                        "$baseUrl/seg40.ts" -> "SEG40|".toByteArray()
                        "$baseUrl/seg41.ts" -> "SEG41|".toByteArray()
                        else -> throw IOException("404: $url")
                    }
                    pos = 0
                    return data.size.toLong()
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val n = minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, n)
                    pos += n
                    return n
                }
                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                }
            }
        }
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(factory1, hub1, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/live.m3u8")
        val provider1 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub1.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub1.detachListener(listener) }, boot)
            }
        }
        var file1: File? = null
        val rec1 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { file1 = it },
            tapProvider = provider1
        )
        val (room1, stream1) = sampleHlsRoomAndStream("$baseUrl/live.m3u8")
        rec1.startRecording(room1, stream1)
        awaitCondition(timeoutMs = 2_000L) { hub1.activeListener != null }

        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/seg40.ts")
        awaitCondition(timeoutMs = 2_000L) { rec1.activeBytesWritten >= "SEG40|".length.toLong() }

        activePlaylist1 = solePartTakeoverDelta
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/live.m3u8?_HLS_skip=YES")
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/seg41.ts")
        awaitCondition(timeoutMs = 2_000L) { rec1.activeBytesWritten >= "SEG40|SEG41|".length.toLong() }

        val saved1 = rec1.stopRecording(rec1.prepareStop())
        assertNotNull(saved1)
        assertEquals("SEG40|SEG41|", file1!!.readText())
        assertFalse("Sole whole-segment part takeover MUST NOT mark recording partial", saved1!!.isPartial)
        assertNull("Sole whole-segment part takeover MUST return warning == null", saved1.warning)

        // Subcase 2 (Control): 2-part segment where part 0 shares seg41.ts with full #41 MUST STILL trigger collision protection!
        var activePlaylist2 = initPlaylist
        val factory2 = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var currentUrl: String? = null
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String? get() = currentUrl
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    val url = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    currentUrl = url
                    data = when (url) {
                        "$baseUrl/live2.m3u8", "$baseUrl/live2.m3u8?_HLS_skip=YES" -> activePlaylist2.toByteArray()
                        "$baseUrl/seg40.ts" -> "SEG40|".toByteArray()
                        "$baseUrl/seg41.ts" -> "SEG41_AMBIGUOUS|".toByteArray()
                        else -> throw IOException("404: $url")
                    }
                    pos = 0
                    return data.size.toLong()
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val n = minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, n)
                    pos += n
                    return n
                }
                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                }
            }
        }
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(factory2, hub2, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/live2.m3u8")
        val provider2 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub2.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub2.detachListener(listener) }, boot)
            }
        }
        var file2: File? = null
        val rec2 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { file2 = it },
            tapProvider = provider2
        )
        val (room2, stream2) = sampleHlsRoomAndStream("$baseUrl/live2.m3u8")
        rec2.startRecording(room2, stream2)
        awaitCondition(timeoutMs = 2_000L) { hub2.activeListener != null }

        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/seg40.ts")
        awaitCondition(timeoutMs = 2_000L) { rec2.activeBytesWritten >= "SEG40|".length.toLong() }

        activePlaylist2 = twoPartCollisionDelta
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/live2.m3u8?_HLS_skip=YES")
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/seg41.ts")
        Thread.sleep(100L)

        val saved2 = rec2.stopRecording(rec2.prepareStop())
        assertNotNull(saved2)
        assertEquals("SEG40|", file2!!.readText())
        assertTrue("2-part collision MUST mark recording partial", saved2!!.isPartial)
        assertNotNull(saved2.warning)
    }

    @Test
    fun `Round20 Finding2_6 P2-3 E2E recorder preserves trusted delta history across rejected unverified delta in tap and standalone modes`() {
        val baseUrl = "https://cdn-r20-p23-rec.example.com/live"
        val initPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXTINF:2.0,
            seg40.ts
        """.trimIndent()
        val unverifiedDelta = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:39
            #EXT-X-SKIP:SKIPPED-SEGMENTS=2
            #EXTINF:2.0,
            seg41.ts
        """.trimIndent()
        val validDelta = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-SKIP:SKIPPED-SEGMENTS=1
            #EXTINF:2.0,
            seg41.ts
        """.trimIndent()

        // Subcase 1 (Shared Tap): record #40, reject unverified delta, then verify valid delta & record #41
        var activeTapPlaylist = initPlaylist
        val tapFactory = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var currentUrl: String? = null
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String? get() = currentUrl
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    val url = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    currentUrl = url
                    data = when (url) {
                        "$baseUrl/tap.m3u8", "$baseUrl/tap.m3u8?_HLS_skip=YES" -> activeTapPlaylist.toByteArray()
                        "$baseUrl/seg40.ts" -> "SEG40|".toByteArray()
                        "$baseUrl/seg41.ts" -> "SEG41|".toByteArray()
                        else -> throw IOException("404: $url")
                    }
                    pos = 0
                    return data.size.toLong()
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val n = minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, n)
                    pos += n
                    return n
                }
                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                }
            }
        }
        val hub = HlsStreamTapHub()
        val tee = TeeingHlsDataSource.Factory(tapFactory, hub, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/tap.m3u8")
        val provider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
            }
        }
        var tapFile: File? = null
        val tapRec = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { tapFile = it },
            tapProvider = provider
        )
        val (tapRoom, tapStream) = sampleHlsRoomAndStream("$baseUrl/tap.m3u8")
        tapRec.startRecording(tapRoom, tapStream)
        awaitCondition(timeoutMs = 2_000L) { hub.activeListener != null }

        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/seg40.ts")
        awaitCondition(timeoutMs = 2_000L) { tapRec.activeBytesWritten >= "SEG40|".length.toLong() }

        activeTapPlaylist = unverifiedDelta
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/tap.m3u8?_HLS_skip=YES")
        assertTrue(hub.currentScopeHasUnverifiedDeltaSkip)

        activeTapPlaylist = validDelta
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/tap.m3u8?_HLS_skip=YES")
        assertFalse(hub.currentScopeHasUnverifiedDeltaSkip)

        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/seg41.ts")
        awaitCondition(timeoutMs = 2_000L) { tapRec.activeBytesWritten >= "SEG40|SEG41|".length.toLong() }

        val tapSaved = tapRec.stopRecording(tapRec.prepareStop())
        assertNotNull(tapSaved)
        assertEquals(
            "Valid delta after rejected unverified delta MUST merge against trusted #40 history and write #41",
            "SEG40|SEG41|",
            tapFile!!.readText()
        )

        // Subcase 2 (Standalone LiveStreamRecorder): poll #40 -> unverified delta -> valid delta -> writes #41!
        val pollCount = AtomicInteger(0)
        var standaloneFile: File? = null
        val standaloneRec = LiveStreamRecorder(
            callFactory = fakeCallFactory { req ->
                when (req.url.toString()) {
                    "$baseUrl/standalone.m3u8" -> {
                        val n = pollCount.incrementAndGet()
                        val body = when {
                            n == 1 -> initPlaylist
                            // Poll 2 + its immediate full-playlist retry both return unverifiedDelta
                            n <= 3 -> unverifiedDelta
                            else -> validDelta
                        }
                        textResponse(req, body)
                    }
                    "$baseUrl/seg40.ts" -> binaryResponse(req, "SEG40|".toByteArray())
                    "$baseUrl/seg41.ts" -> binaryResponse(req, "SEG41|".toByteArray())
                    else -> errorResponse(req, 404)
                }
            },
            sinkFactory = createTempSinkFactory { standaloneFile = it },
            tapProvider = null
        )
        val (standaloneRoom, standaloneStream) = sampleHlsRoomAndStream("$baseUrl/standalone.m3u8")
        standaloneRec.startRecording(standaloneRoom, standaloneStream)
        awaitCondition(timeoutMs = 6_000L) {
            standaloneRec.activeBytesWritten >= "SEG40|SEG41|".length.toLong()
        }
        val standaloneSaved = standaloneRec.stopRecording(standaloneRec.prepareStop())
        assertNotNull(standaloneSaved)
        assertEquals(
            "Standalone recorder MUST preserve trusted #40 history across rejected unverified delta and write #41",
            "SEG40|SEG41|",
            standaloneFile!!.readText()
        )
    }

    @Test
    fun `Round20 Finding2_6 P2-4 E2E recorder writes Primary Media3 segment despite Secondary RFC init collision and still drops Primary init collision`() {
        val baseUrl = "https://cdn-r20-p24-rec.example.com/live"
        val playlistUrl = "$baseUrl/media.m3u8?p=x+y&q=y+z"
        val rfcInitCollisionPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-DEFINE:QUERYPARAM="p"
            #EXT-X-DEFINE:QUERYPARAM="q"
            #EXT-X-MAP:URI="{${'$'}p}+z.mp4"
            #EXTINF:2.0,
            seg41.m4s
            #EXT-X-MAP:URI="x+{${'$'}q}.mp4"
            #EXTINF:2.0,
            seg42.m4s
            #EXTINF:2.0,
            x+y+z.mp4
        """.trimIndent()
        val primaryInitCollisionPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="init0.mp4"
            #EXTINF:2.0,
            seg41.m4s
            #EXT-X-MAP:URI="{${'$'}clip}.mp4"
            #EXTINF:2.0,
            seg42.m4s
            #EXT-X-MAP:URI="a%20b.mp4"
            #EXTINF:2.0,
            seg43.m4s
        """.trimIndent()

        val resources = mapOf(
            playlistUrl to rfcInitCollisionPlaylist.toByteArray(),
            "$baseUrl/x+y%20z.mp4" to "INIT2|".toByteArray(),
            "$baseUrl/x+y+z.mp4" to "SEG43|".toByteArray(),
            "$baseUrl/primary.m3u8?clip=a+b" to primaryInitCollisionPlaylist.toByteArray(),
            "$baseUrl/init0.mp4" to "INIT0|".toByteArray(),
            "$baseUrl/seg41.m4s" to "SEG41|".toByteArray(),
            "$baseUrl/a%20b.mp4" to "COLLIDING_INIT|".toByteArray(),
            "$baseUrl/seg42.m4s" to "SEG42|".toByteArray()
        )
        val factory = InMemoryHlsDataSourceFactory(resources)

        // Subcase 1: Exact Codex repro — literal Primary Media3 Seg #43 (x+y+z.mp4) MUST record cleanly with Saved(isPartial = false, warning = null)!
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(factory, hub1, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee1.createDataSource(), playlistUrl)
        val provider1 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub1.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub1.detachListener(listener) }, boot)
            }
        }
        var file1: File? = null
        val rec1 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { file1 = it },
            tapProvider = provider1
        )
        val (room1, stream1) = sampleHlsRoomAndStream(playlistUrl)
        rec1.startRecording(room1, stream1)
        awaitCondition(timeoutMs = 2_000L) { hub1.activeListener != null }

        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/x+y%20z.mp4")
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/x+y+z.mp4")
        awaitCondition(timeoutMs = 2_000L) { rec1.activeBytesWritten >= "INIT2|SEG43|".length.toLong() }

        val saved1 = rec1.stopRecording(rec1.prepareStop())
        assertNotNull(saved1)
        assertEquals("INIT2|SEG43|", file1!!.readText())
        assertFalse("Primary Media3 Seg #43 MUST NOT be marked partial by Secondary RFC init collision", saved1!!.isPartial)
        assertNull("Primary Media3 Seg #43 MUST have warning == null", saved1.warning)

        // Subcase 2 (Control): True Primary-vs-Primary init conflict STILL drops cleanly with isPartial == true!
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(factory, hub2, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/primary.m3u8?clip=a+b")
        val provider2 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub2.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub2.detachListener(listener) }, boot)
            }
        }
        var file2: File? = null
        val rec2 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { file2 = it },
            tapProvider = provider2
        )
        val (room2, stream2) = sampleHlsRoomAndStream("$baseUrl/primary.m3u8?clip=a+b")
        rec2.startRecording(room2, stream2)
        awaitCondition(timeoutMs = 2_000L) { hub2.activeListener != null }

        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/init0.mp4")
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/seg41.m4s")
        awaitCondition(timeoutMs = 2_000L) { rec2.activeBytesWritten >= "INIT0|SEG41|".length.toLong() }

        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/a%20b.mp4")
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/seg42.m4s")
        Thread.sleep(100L)

        val saved2 = rec2.stopRecording(rec2.prepareStop())
        assertNotNull(saved2)
        assertEquals("INIT0|SEG41|", file2!!.readText())
        assertTrue("True Primary-vs-Primary init conflict MUST drop cleanly and mark isPartial == true", saved2!!.isPartial)
        assertNotNull(saved2.warning)
    }

    @Test
    fun `Round21 Finding1_7 P1-1 E2E recorder never collapses trailing-space AUDIO groups for literal or queryparam masters`() {
        val baseUrl = "https://cdn-r21-p11-rec.example.com/live"
        val literalMaster = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="voice ",NAME="External",URI="ext.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="voice",NAME="Muxed"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="voice "
            video-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2",AUDIO="voice"
            video-c.m3u8
        """.trimIndent()
        val queryParamMaster = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-DEFINE:QUERYPARAM="grp"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="{${'$'}grp}",NAME="External",URI="ext.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="Muxed"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="{${'$'}grp}"
            video-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2",AUDIO="a"
            video-c.m3u8
        """.trimIndent()
        val videoPlaylistA = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:10
            #EXTINF:2.0,
            seg10-a.ts
        """.trimIndent()
        val videoPlaylistC = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:10
            #EXTINF:2.0,
            seg10-c.ts
        """.trimIndent()

        val dsFactory = InMemoryHlsDataSourceFactory(
            mapOf(
                "$baseUrl/master-literal.m3u8" to literalMaster.toByteArray(),
                "$baseUrl/master-qp.m3u8?grp=a+" to queryParamMaster.toByteArray(),
                "$baseUrl/video-a.m3u8" to videoPlaylistA.toByteArray(),
                "$baseUrl/video-c.m3u8" to videoPlaylistC.toByteArray(),
                "$baseUrl/seg10-a.ts" to "VIDEO_ONLY_A|".toByteArray(),
                "$baseUrl/seg10-c.ts" to "MUXED_C|".toByteArray()
            )
        )

        // Subcase 1 (Exact Codex Repro A): Variant A with AUDIO="voice ", video completes BEFORE external audio arrives -> MUST refuse video-only bytes!
        val hubA = HlsStreamTapHub()
        val teeA = TeeingHlsDataSource.Factory(dsFactory, hubA, sourceGeneration = 1L)
        simulatePlayerReadToEof(teeA.createDataSource(), "$baseUrl/master-literal.m3u8")
        simulatePlayerReadToEof(teeA.createDataSource(), "$baseUrl/video-a.m3u8")
        assertTrue(
            "Variant A (AUDIO=\"voice \") MUST flag hasIncompatibleExternalAudio == true immediately",
            hubA.hasIncompatibleExternalAudio
        )
        val providerA = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hubA.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hubA.detachListener(listener) }, boot)
            }
        }
        var fileA: File? = null
        // Standalone fallback returns Variant A media directly (no muxed master proof) -> must refuse!
        val recA = LiveStreamRecorder(
            callFactory = fakeCallFactory { req ->
                when (req.url.toString()) {
                    "$baseUrl/video-a.m3u8" -> textResponse(req, videoPlaylistA)
                    "$baseUrl/seg10-a.ts" -> binaryResponse(req, "VIDEO_ONLY_A|".toByteArray())
                    else -> errorResponse(req, 404)
                }
            },
            sinkFactory = createTempSinkFactory { fileA = it },
            tapProvider = providerA
        )
        val (roomA, streamA) = sampleHlsRoomAndStream("$baseUrl/video-a.m3u8")
        recA.startRecording(roomA, streamA)
        simulatePlayerReadToEof(teeA.createDataSource(), "$baseUrl/seg10-a.ts")
        awaitFinished(recA, timeoutMs = 4_000L)
        assertFalse(
            "Variant A (AUDIO=\"voice \") MUST NEVER return Saved(isPartial = false)",
            recA.state.value is RecordingState.Saved
        )
        assertTrue(
            "Variant A MUST fail with unsupported external audio, got ${recA.state.value}",
            recA.state.value is RecordingState.Failed
        )
        val persistedA = fileA
        assertTrue("ZERO video-only bytes may be persisted", persistedA == null || !persistedA.exists() || persistedA.length() == 0L)

        // Subcase 2 (Control for Repro A): Variant C with AUDIO="voice" records cleanly!
        val hubC = HlsStreamTapHub()
        val teeC = TeeingHlsDataSource.Factory(dsFactory, hubC, sourceGeneration = 1L)
        simulatePlayerReadToEof(teeC.createDataSource(), "$baseUrl/master-literal.m3u8")
        simulatePlayerReadToEof(teeC.createDataSource(), "$baseUrl/video-c.m3u8")
        assertFalse(hubC.hasIncompatibleExternalAudio)
        val providerC = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hubC.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hubC.detachListener(listener) }, boot)
            }
        }
        var fileC: File? = null
        val recC = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { fileC = it },
            tapProvider = providerC
        )
        val (roomC, streamC) = sampleHlsRoomAndStream("$baseUrl/master-literal.m3u8")
        recC.startRecording(roomC, streamC)
        awaitCondition(timeoutMs = 2_000L) { hubC.activeListener != null }
        simulatePlayerReadToEof(teeC.createDataSource(), "$baseUrl/seg10-c.ts")
        awaitCondition(timeoutMs = 2_000L) { recC.activeBytesWritten >= "MUXED_C|".length.toLong() }
        val savedC = recC.stopRecording(recC.prepareStop())
        assertNotNull(savedC)
        assertFalse(savedC!!.isPartial)
        assertNull(savedC.warning)
        assertEquals("MUXED_C|", fileC!!.readText())

        // Subcase 3 (Exact Codex Repro B): ?grp=a+ expanding AUDIO="{$grp}" -> "a " under Media3 vs AUDIO="a" (muxed)
        val hubQpA = HlsStreamTapHub()
        val teeQpA = TeeingHlsDataSource.Factory(dsFactory, hubQpA, sourceGeneration = 1L)
        simulatePlayerReadToEof(teeQpA.createDataSource(), "$baseUrl/master-qp.m3u8?grp=a+")
        simulatePlayerReadToEof(teeQpA.createDataSource(), "$baseUrl/video-a.m3u8")
        assertTrue(
            "Variant A (Media3 AUDIO=\"a \") MUST flag hasIncompatibleExternalAudio == true immediately",
            hubQpA.hasIncompatibleExternalAudio
        )
        val hubQpC = HlsStreamTapHub()
        val teeQpC = TeeingHlsDataSource.Factory(dsFactory, hubQpC, sourceGeneration = 1L)
        simulatePlayerReadToEof(teeQpC.createDataSource(), "$baseUrl/master-qp.m3u8?grp=a+")
        simulatePlayerReadToEof(teeQpC.createDataSource(), "$baseUrl/video-c.m3u8")
        assertFalse(
            "Variant C (AUDIO=\"a\") MUST stay muxed",
            hubQpC.hasIncompatibleExternalAudio
        )
    }

    @Test
    fun `Round21 Finding1_7 P1-2 standalone recorder refuses video-only RFC variant when external audio URI matches only media3CompatUrl`() {
        val baseUrl = "https://cdn-r21-p12-rec.example.com/live"
        val masterUrl = "$baseUrl/master.m3u8?clip=a+b"
        val masterText = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="External",URI="a%20b.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=4000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="aud"
            {${'$'}clip}.m3u8
        """.trimIndent()
        val videoOnlyMedia = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:1
            #EXTINF:2.0,
            seg1.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        val videoOnlyHits = AtomicInteger(0)
        var createdFile: File? = null
        val rec = LiveStreamRecorder(
            callFactory = fakeCallFactory { req ->
                when (req.url.toString()) {
                    masterUrl -> textResponse(req, masterText)
                    "$baseUrl/a+b.m3u8" -> {
                        videoOnlyHits.incrementAndGet()
                        textResponse(req, videoOnlyMedia)
                    }
                    "$baseUrl/seg1.ts" -> {
                        videoOnlyHits.incrementAndGet()
                        binaryResponse(req, "VIDEO_ONLY|".toByteArray())
                    }
                    else -> errorResponse(req, 404)
                }
            },
            sinkFactory = createTempSinkFactory { createdFile = it },
            tapProvider = null
        )
        val (room, stream) = sampleHlsRoomAndStream(masterUrl)
        rec.startRecording(room, stream)
        awaitFinished(rec, timeoutMs = 4_000L)

        assertEquals("Standalone recorder MUST NEVER fetch video-only a+b.m3u8", 0, videoOnlyHits.get())
        val failed = rec.state.value as? RecordingState.Failed
        assertNotNull("Standalone recorder MUST fail explicitly (never Saved), got ${rec.state.value}", failed)
        assertEquals(LiveStreamRecorder.UNSUPPORTED_EXTERNAL_AUDIO_MESSAGE, failed!!.reason)
        val persistedStandalone = createdFile
        assertTrue(persistedStandalone == null || !persistedStandalone.exists() || persistedStandalone.length() == 0L)
    }

    @Test
    fun `Round21 Finding1_2_6 P2-3 E2E recorder blocks primary media conflict even when same key is registered as init at open and EOF`() {
        val baseUrl = "https://cdn-r21-p23-rec.example.com/live"
        val initialPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="init0.mp4"
            #EXTINF:2.0,
            seg40.m4s
        """.trimIndent()
        val collidingPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="a%20b.mp4"
            #EXTINF:2.0,
            {${'$'}clip}.mp4
            #EXTINF:2.0,
            a%20b.mp4
        """.trimIndent()

        var activePlaylist = initialPlaylist
        val factory = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var currentUrl: String? = null
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String? get() = currentUrl
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    val url = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    currentUrl = url
                    data = when (url) {
                        "$baseUrl/media.m3u8?clip=a+b" -> activePlaylist.toByteArray()
                        "$baseUrl/init0.mp4" -> "INIT0|".toByteArray()
                        "$baseUrl/seg40.m4s" -> "SEG40|".toByteArray()
                        "$baseUrl/a%20b.mp4" -> "COLLIDING|".toByteArray()
                        else -> throw IOException("404: $url")
                    }
                    pos = 0
                    return data.size.toLong()
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val n = minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, n)
                    pos += n
                    return n
                }
                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                }
            }
        }

        // Subcase 1 (Exact Codex Repro): Record INIT0|SEG40|, refresh introduces Primary init + colliding #41/#42 on a%20b.mp4 -> open() rejects & marks partial!
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(factory, hub1, sourceGeneration = 1L)
        activePlaylist = initialPlaylist
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/media.m3u8?clip=a+b")
        val provider1 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub1.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub1.detachListener(listener) }, boot)
            }
        }
        var file1: File? = null
        val rec1 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { file1 = it },
            tapProvider = provider1
        )
        val (room1, stream1) = sampleHlsRoomAndStream("$baseUrl/media.m3u8?clip=a+b")
        rec1.startRecording(room1, stream1)
        awaitCondition(timeoutMs = 2_000L) { hub1.activeListener != null }

        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/init0.mp4")
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/seg40.m4s")
        awaitCondition(timeoutMs = 2_000L) { rec1.activeBytesWritten >= "INIT0|SEG40|".length.toLong() }

        activePlaylist = collidingPlaylist
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/media.m3u8?clip=a+b")
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/a%20b.mp4")
        Thread.sleep(100L)

        val saved1 = rec1.stopRecording(rec1.prepareStop())
        assertNotNull(saved1)
        assertEquals("INIT0|SEG40|", file1!!.readText())
        assertTrue(
            "Primary media conflict on same-key init a%20b.mp4 MUST mark recording isPartial == true",
            saved1!!.isPartial
        )
        assertNotNull(saved1.warning)

        // Subcase 2 (In-flight init EOF): open a%20b.mp4 as clean init BEFORE refresh creates Primary media conflict -> EOF rejects & marks partial!
        val cleanWithAbInit = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="a%20b.mp4"
            #EXTINF:2.0,
            seg40.m4s
        """.trimIndent()
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(factory, hub2, sourceGeneration = 1L)
        activePlaylist = initialPlaylist
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/media.m3u8?clip=a+b")
        val provider2 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub2.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub2.detachListener(listener) }, boot)
            }
        }
        var file2: File? = null
        val rec2 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { file2 = it },
            tapProvider = provider2
        )
        val (room2, stream2) = sampleHlsRoomAndStream("$baseUrl/media.m3u8?clip=a+b")
        rec2.startRecording(room2, stream2)
        awaitCondition(timeoutMs = 2_000L) { hub2.activeListener != null }

        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/init0.mp4")
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/seg40.m4s")
        awaitCondition(timeoutMs = 2_000L) { rec2.activeBytesWritten >= "INIT0|SEG40|".length.toLong() }

        activePlaylist = cleanWithAbInit
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/media.m3u8?clip=a+b")
        val inFlightInit = tee2.createDataSource()
        inFlightInit.open(buildPureJvmDataSpec("$baseUrl/a%20b.mp4"))

        // Playlist refreshes to Primary media conflict while init open is in-flight!
        activePlaylist = collidingPlaylist
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/media.m3u8?clip=a+b")
        val scratch = ByteArray(1024)
        while (inFlightInit.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {
            // drain to EOF
        }
        inFlightInit.close()
        Thread.sleep(100L)

        val saved2 = rec2.stopRecording(rec2.prepareStop())
        assertNotNull(saved2)
        assertEquals("INIT0|SEG40|", file2!!.readText())
        assertTrue(
            "In-flight init EOF encountering Primary media conflict MUST mark recording isPartial == true",
            saved2!!.isPartial
        )
        assertNotNull(saved2.warning)
    }

    @Test
    fun `Round21 Finding1_2_6 P2-4 E2E recorder creates mp4 after rejected unverified delta and delays sink creation when no trusted history exists`() {
        val baseUrl = "https://cdn-r21-p24-rec.example.com/live"
        val verifiedFmp4 = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:2.0,
            seg40.m4s
        """.trimIndent()
        val rejectedUnverifiedDelta = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:39
            #EXT-X-SKIP:SKIPPED-SEGMENTS=2
            #EXTINF:2.0,
            seg41.m4s
        """.trimIndent()
        val validDelta = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-SKIP:SKIPPED-SEGMENTS=1
            #EXTINF:2.0,
            seg41.m4s
        """.trimIndent()

        var activePlaylist = verifiedFmp4
        val factory = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var currentUrl: String? = null
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String? get() = currentUrl
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    val url = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    currentUrl = url
                    data = when (url) {
                        "$baseUrl/fmp4.m3u8", "$baseUrl/fmp4.m3u8?_HLS_skip=YES" -> activePlaylist.toByteArray()
                        "$baseUrl/init.mp4" -> "INIT|".toByteArray()
                        "$baseUrl/seg40.m4s" -> "SEG40|".toByteArray()
                        "$baseUrl/seg41.m4s" -> "SEG41|".toByteArray()
                        else -> throw IOException("404: $url")
                    }
                    pos = 0
                    return data.size.toLong()
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val n = minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, n)
                    pos += n
                    return n
                }
                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                }
            }
        }

        // Subcase 1 (Exact Codex Repro): verified fMP4 -> rejected unverified delta (no #EXT-X-MAP) -> attach recorder -> valid delta -> write INIT|SEG41| into .mp4!
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(factory, hub1, sourceGeneration = 1L)
        activePlaylist = verifiedFmp4
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/fmp4.m3u8")
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/init.mp4")

        activePlaylist = rejectedUnverifiedDelta
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/fmp4.m3u8?_HLS_skip=YES")
        assertTrue(hub1.currentScopeHasUnverifiedDeltaSkip)
        assertTrue("Verified fMP4 format MUST be preserved across rejected unverified delta", hub1.usesFmp4InitMap)

        val provider1 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub1.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub1.detachListener(listener) }, boot)
            }
        }
        var createdFile1: File? = null
        var createdMime1: String? = null
        val sinkFactory1 = RecordingOutputSinkFactory { fileName, mimeType ->
            val file = File(tempFolder.root, fileName)
            createdFile1 = file
            createdMime1 = mimeType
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
                    try { fos.close() } catch (_: Throwable) {}
                    file.delete()
                }
            }
        }
        val rec1 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = sinkFactory1,
            tapProvider = provider1
        )
        val (room1, stream1) = sampleHlsRoomAndStream("$baseUrl/fmp4.m3u8")
        rec1.startRecording(room1, stream1)
        awaitCondition(timeoutMs = 2_000L) { hub1.activeListener != null && createdFile1 != null }

        activePlaylist = validDelta
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/fmp4.m3u8?_HLS_skip=YES")
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/seg41.m4s")
        awaitCondition(timeoutMs = 2_000L) { rec1.activeBytesWritten >= "INIT|SEG41|".length.toLong() }

        val saved1 = rec1.stopRecording(rec1.prepareStop())
        assertNotNull(saved1)
        assertTrue(
            "Output file MUST be .mp4 (NOT .ts!), got ${saved1!!.fileName}",
            saved1.fileName.endsWith(".mp4")
        )
        assertEquals("video/mp4", createdMime1)
        assertEquals("INIT|SEG41|", createdFile1!!.readText())

        // Subcase 2 (Control): First playlist in scope is rejected unverified delta (NO prior trusted history!) -> attach delays sink until valid fMP4 arrives -> .mp4!
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(factory, hub2, sourceGeneration = 1L)
        activePlaylist = rejectedUnverifiedDelta
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/fmp4.m3u8?_HLS_skip=YES")
        assertFalse("boot.playlistKnown MUST be false when no trusted playlist has arrived yet", hub2.playlistKnown)

        val observedBoot2 = AtomicReference<HlsTapBootstrap?>(null)
        val provider2 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub2.attachListener(listener, fallbackSourceGeneration = 1L)
                observedBoot2.set(boot)
                return HlsTapAttachment(SimpleSubscription { hub2.detachListener(listener) }, boot)
            }
        }
        val createdFile2 = AtomicReference<File?>(null)
        val createdMime2 = AtomicReference<String?>(null)
        val sinkFactory2 = RecordingOutputSinkFactory { fileName, mimeType ->
            val file = File(tempFolder.root, fileName)
            createdFile2.set(file)
            createdMime2.set(mimeType)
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
                    try { fos.close() } catch (_: Throwable) {}
                    file.delete()
                }
            }
        }
        val rec2 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = sinkFactory2,
            tapProvider = provider2
        )
        val (room2, stream2) = sampleHlsRoomAndStream("$baseUrl/fmp4.m3u8")
        rec2.startRecording(room2, stream2)
        awaitCondition(timeoutMs = 2_000L) { hub2.activeListener != null }
        assertFalse("Observed bootstrap MUST have playlistKnown == false", observedBoot2.get()!!.playlistKnown)
        Thread.sleep(150L)
        assertNull("Output file creation MUST be delayed while format is unverified", createdFile2.get())

        // Now deliver valid fMP4 playlist -> recorder resolves .mp4 and writes INIT|SEG40| cleanly!
        activePlaylist = verifiedFmp4
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/fmp4.m3u8")
        awaitCondition(timeoutMs = 2_000L) { createdFile2.get() != null }
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/init.mp4")
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/seg40.m4s")
        awaitCondition(timeoutMs = 2_000L) { rec2.activeBytesWritten >= "INIT|SEG40|".length.toLong() }

        val saved2 = rec2.stopRecording(rec2.prepareStop())
        assertNotNull(saved2)
        assertTrue(
            "Delayed output file MUST be .mp4 once valid fMP4 playlist resolves, got ${saved2!!.fileName}",
            saved2.fileName.endsWith(".mp4")
        )
        assertEquals("video/mp4", createdMime2.get())
        assertEquals("INIT|SEG40|", createdFile2.get()!!.readText())
    }

    @Test
    fun `Round22 Finding1_2_6 P2-2 rejected unverified delta with EXT-X-MAP creates ts for new scope, trusted TS history, and standalone pre-probe`() {
        val baseUrl = "https://cdn-r22-p22-rec.example.com/live"
        val validTs1 = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:40
            #EXTINF:1.0,
            seg40.ts
        """.trimIndent()
        val rejectedDeltaWithInitMap = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:39
            #EXT-X-SKIP:SKIPPED-SEGMENTS=2
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:1.0,
            seg41.m4s
        """.trimIndent()
        val validTs2 = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:41
            #EXTINF:1.0,
            seg41.ts
        """.trimIndent()

        var activePlaylist = rejectedDeltaWithInitMap
        val factory = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var currentUrl: String? = null
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String? get() = currentUrl
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    val url = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    currentUrl = url
                    data = when (url) {
                        "$baseUrl/live.m3u8", "$baseUrl/live.m3u8?_HLS_skip=YES" -> activePlaylist.toByteArray()
                        "$baseUrl/seg40.ts" -> "SEG40|".toByteArray()
                        "$baseUrl/seg41.ts" -> "SEG41|".toByteArray()
                        else -> throw IOException("404: $url")
                    }
                    pos = 0
                    return data.size.toLong()
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val n = minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, n)
                    pos += n
                    return n
                }
                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                }
            }
        }

        fun makeCapturingSinkFactory(
            fileRef: AtomicReference<File?>,
            mimeRef: AtomicReference<String?>
        ): RecordingOutputSinkFactory = RecordingOutputSinkFactory { fileName, mimeType ->
            val file = File(tempFolder.root, fileName)
            fileRef.set(file)
            mimeRef.set(mimeType)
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
                    try { fos.close() } catch (_: Throwable) {}
                    file.delete()
                }
            }
        }

        // Case A (New scope with NO prior trusted history): rejected unverified delta WITH #EXT-X-MAP -> attach -> valid TS + SEG41 -> .ts!
        val hubA = HlsStreamTapHub()
        val teeA = TeeingHlsDataSource.Factory(factory, hubA, sourceGeneration = 1L)
        activePlaylist = rejectedDeltaWithInitMap
        simulatePlayerReadToEof(teeA.createDataSource(), "$baseUrl/live.m3u8?_HLS_skip=YES")
        assertFalse(hubA.playlistKnown)
        assertFalse(hubA.usesFmp4InitMap)

        val fileA = AtomicReference<File?>(null)
        val mimeA = AtomicReference<String?>(null)
        val providerA = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hubA.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hubA.detachListener(listener) }, boot)
            }
        }
        val recA = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = makeCapturingSinkFactory(fileA, mimeA),
            tapProvider = providerA
        )
        val (roomA, streamA) = sampleHlsRoomAndStream("$baseUrl/live.m3u8")
        recA.startRecording(roomA, streamA)
        awaitCondition(timeoutMs = 2_000L) { hubA.activeListener != null }
        Thread.sleep(150L)
        assertNull("Rejected unverified delta WITH #EXT-X-MAP MUST NOT trigger premature .mp4 file creation", fileA.get())

        activePlaylist = validTs2
        simulatePlayerReadToEof(teeA.createDataSource(), "$baseUrl/live.m3u8")
        awaitCondition(timeoutMs = 2_000L) { fileA.get() != null }
        simulatePlayerReadToEof(teeA.createDataSource(), "$baseUrl/seg41.ts")
        awaitCondition(timeoutMs = 2_000L) { recA.activeBytesWritten >= "SEG41|".length.toLong() }
        val savedA = recA.stopRecording(recA.prepareStop())
        assertNotNull(savedA)
        assertTrue("Case A output MUST be .ts, got ${savedA!!.fileName}", savedA.fileName.endsWith(".ts"))
        assertEquals("video/mp2t", mimeA.get())
        assertEquals("SEG41|", fileA.get()!!.readText())

        // Case B (Existing trusted MPEG-TS history): valid TS -> rejected unverified delta WITH #EXT-X-MAP -> attach -> valid TS + SEG41 -> .ts!
        val hubB = HlsStreamTapHub()
        val teeB = TeeingHlsDataSource.Factory(factory, hubB, sourceGeneration = 1L)
        activePlaylist = validTs1
        simulatePlayerReadToEof(teeB.createDataSource(), "$baseUrl/live.m3u8")
        activePlaylist = rejectedDeltaWithInitMap
        simulatePlayerReadToEof(teeB.createDataSource(), "$baseUrl/live.m3u8?_HLS_skip=YES")
        assertTrue(hubB.playlistKnown)
        assertFalse("Trusted TS history MUST keep usesFmp4InitMap == false across rejected delta with #EXT-X-MAP", hubB.usesFmp4InitMap)

        val fileB = AtomicReference<File?>(null)
        val mimeB = AtomicReference<String?>(null)
        val providerB = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hubB.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hubB.detachListener(listener) }, boot)
            }
        }
        val recB = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = makeCapturingSinkFactory(fileB, mimeB),
            tapProvider = providerB
        )
        val (roomB, streamB) = sampleHlsRoomAndStream("$baseUrl/live.m3u8")
        recB.startRecording(roomB, streamB)
        awaitCondition(timeoutMs = 2_000L) { hubB.activeListener != null && fileB.get() != null }
        activePlaylist = validTs2
        simulatePlayerReadToEof(teeB.createDataSource(), "$baseUrl/live.m3u8")
        simulatePlayerReadToEof(teeB.createDataSource(), "$baseUrl/seg41.ts")
        awaitCondition(timeoutMs = 2_000L) { recB.activeBytesWritten >= "SEG41|".length.toLong() }
        val savedB = recB.stopRecording(recB.prepareStop())
        assertNotNull(savedB)
        assertTrue("Case B output MUST be .ts, got ${savedB!!.fileName}", savedB.fileName.endsWith(".ts"))
        assertEquals("video/mp2t", mimeB.get())
        assertEquals("SEG41|", fileB.get()!!.readText())

        // Case C (Standalone pre-probe): standalone poll gets unverified delta WITH #EXT-X-MAP, then valid MPEG-TS + SEG41 -> .ts!
        val playlistPolls = AtomicInteger(0)
        val fileC = AtomicReference<File?>(null)
        val mimeC = AtomicReference<String?>(null)
        val validTsEndList = "$validTs2\n#EXT-X-ENDLIST"
        val recC = LiveStreamRecorder(
            callFactory = fakeCallFactory { req ->
                when (req.url.toString()) {
                    "$baseUrl/live.m3u8" -> {
                        // First 2 requests (initial + refetch-without-skip) return unverified delta WITH #EXT-X-MAP;
                        // 3rd request returns valid MPEG-TS playlist!
                        val n = playlistPolls.incrementAndGet()
                        if (n <= 2) {
                            textResponse(req, rejectedDeltaWithInitMap)
                        } else {
                            textResponse(req, validTsEndList)
                        }
                    }
                    "$baseUrl/seg41.ts" -> binaryResponse(req, "SEG41|".toByteArray())
                    else -> errorResponse(req, 404)
                }
            },
            sinkFactory = makeCapturingSinkFactory(fileC, mimeC),
            tapProvider = null
        )
        val (roomC, streamC) = sampleHlsRoomAndStream("$baseUrl/live.m3u8")
        recC.startRecording(roomC, streamC)
        awaitFinished(recC, timeoutMs = 4_000L)
        val savedC = recC.state.value as? RecordingState.Saved
        assertNotNull("Case C expected Saved, got ${recC.state.value}", savedC)
        assertTrue("Case C standalone output MUST be .ts (NOT .mp4!), got ${savedC!!.item.fileName}", savedC.item.fileName.endsWith(".ts"))
        assertEquals("video/mp2t", mimeC.get())
        assertEquals("SEG41|", fileC.get()!!.readText())
        assertTrue("Unverified delta gap before recovery must keep isPartial == true", savedC.isPartial)
    }

    @Test
    fun `Round22 Finding1_6 P2-3 standalone format pre-probe loop consumes still-attached shared tap recovery immediately`() {
        val baseUrl = "https://cdn-r22-p23-rec.example.com/live"
        val rejectedUnverifiedDelta = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:39
            #EXT-X-SKIP:SKIPPED-SEGMENTS=2
            #EXTINF:2.0,
            seg40.m4s
        """.trimIndent()
        val recoveredFmp4Playlist = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:2.0,
            seg41.m4s
        """.trimIndent()

        var activeTapPlaylist = rejectedUnverifiedDelta
        val tapFactory = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var currentUrl: String? = null
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String? get() = currentUrl
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    val url = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    currentUrl = url
                    data = when (url) {
                        "$baseUrl/fmp4.m3u8", "$baseUrl/fmp4.m3u8?_HLS_skip=YES" -> activeTapPlaylist.toByteArray()
                        "$baseUrl/init.mp4" -> "INIT|".toByteArray()
                        "$baseUrl/seg41.m4s" -> "SEG41|".toByteArray()
                        else -> throw IOException("404: $url")
                    }
                    pos = 0
                    return data.size.toLong()
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val n = minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, n)
                    pos += n
                    return n
                }
                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                }
            }
        }

        val hub = HlsStreamTapHub()
        val tee = TeeingHlsDataSource.Factory(tapFactory, hub, sourceGeneration = 1L)
        // First shared tap playlist is rejected unverified delta (no trusted history -> boot.playlistKnown == false)
        activeTapPlaylist = rejectedUnverifiedDelta
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/fmp4.m3u8?_HLS_skip=YES")
        assertFalse(hub.playlistKnown)

        val standalonePollCount = AtomicInteger(0)
        val firstStandalonePollDone = CountDownLatch(1)
        val createdFile = AtomicReference<File?>(null)
        val createdMime = AtomicReference<String?>(null)
        val sinkFactory = RecordingOutputSinkFactory { fileName, mimeType ->
            val file = File(tempFolder.root, fileName)
            createdFile.set(file)
            createdMime.set(mimeType)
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
                    try { fos.close() } catch (_: Throwable) {}
                    file.delete()
                }
            }
        }
        val provider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
            }
        }
        val recorder = LiveStreamRecorder(
            callFactory = fakeCallFactory { req ->
                val count = standalonePollCount.incrementAndGet()
                // Every standalone poll keeps returning the same rejected unverified delta!
                if (count >= 2) {
                    // Initial fetch + maybeRefetchFullPlaylistOnUnverifiedSkip completes iteration 1
                    firstStandalonePollDone.countDown()
                }
                textResponse(req, rejectedUnverifiedDelta)
            },
            sinkFactory = sinkFactory,
            tapProvider = provider
        )
        val (room, stream) = sampleHlsRoomAndStream("$baseUrl/fmp4.m3u8")
        recorder.startRecording(room, stream)

        // Wait until recorder times out the 2s initial tap wait and completes standalone pre-probe iteration 1
        assertTrue(
            "Recorder MUST enter standalone pre-probe loop after HLS_FORMAT_RESOLVE_WAIT_MS",
            firstStandalonePollDone.await(5, TimeUnit.SECONDS)
        )
        // Give it a tiny slice to enter Step B pollDelayMs wait (pollDelayMs = 1000ms for targetDuration=2)
        Thread.sleep(80L)
        assertNull("No output file should exist while still receiving unverified delta", createdFile.get())
        val pollsAtRecovery = standalonePollCount.get()

        // NOW the still-attached shared tap recovers with valid fMP4 playlist + INIT + SEG41!
        activeTapPlaylist = recoveredFmp4Playlist
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/fmp4.m3u8")
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/init.mp4")
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/seg41.m4s")

        val expectedBytes = "INIT|SEG41|"
        awaitCondition(timeoutMs = 2_000L) {
            createdFile.get() != null && recorder.activeBytesWritten >= expectedBytes.length.toLong()
        }
        assertEquals(
            "Recorder MUST immediately resolve from shared tap and stop issuing standalone polls",
            pollsAtRecovery,
            standalonePollCount.get()
        )
        val saved = recorder.stopRecording(recorder.prepareStop())
        assertNotNull("Expected valid Saved .mp4 recording after late shared tap recovery", saved)
        assertTrue("Recovered output file MUST be .mp4, got ${saved!!.fileName}", saved.fileName.endsWith(".mp4"))
        assertEquals("video/mp4", createdMime.get())
        assertEquals(expectedBytes, createdFile.get()!!.readText())
    }

    @Test
    fun `Round22 Finding1_2_6 P2-4 E2E recorder flags same-key Primary init and Primary media role ambiguity and allows distinct byte ranges`() {
        val baseUrl = "https://cdn-r22-p24-rec.example.com/live"
        val initialPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="init0.mp4"
            #EXTINF:2.0,
            seg40.m4s
        """.trimIndent()
        // Exact Codex Round 21 repro: literal rangeless #EXT-X-MAP a%20b.mp4 + unique rangeless media {$clip}.mp4 -> Media3 URL a%20b.mp4
        val roleAmbiguousRefresh = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="a%20b.mp4"
            #EXTINF:2.0,
            {${'$'}clip}.mp4
        """.trimIndent()
        val cleanWithAbInit = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="a%20b.mp4"
            #EXTINF:2.0,
            seg40.m4s
        """.trimIndent()
        val distinctByteRangePlaylist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:50
            #EXT-X-MAP:URI="stream.mp4",BYTERANGE="720@0"
            #EXTINF:2.0,
            #EXT-X-BYTERANGE:1000@720
            stream.mp4
        """.trimIndent()

        val init720 = ByteArray(720) { 'I'.code.toByte() }
        val media1000 = ByteArray(1000) { 'M'.code.toByte() }
        val combinedStreamBytes = init720 + media1000

        var activePlaylist = initialPlaylist
        val factory = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var currentUrl: String? = null
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String? get() = currentUrl
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    val url = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    currentUrl = url
                    val full = when (url) {
                        "$baseUrl/media.m3u8?clip=a+b" -> activePlaylist.toByteArray()
                        "$baseUrl/byterange.m3u8" -> distinctByteRangePlaylist.toByteArray()
                        "$baseUrl/init0.mp4" -> "INIT0|".toByteArray()
                        "$baseUrl/seg40.m4s" -> "SEG40|".toByteArray()
                        "$baseUrl/a%20b.mp4" -> "AMBIGUOUS|".toByteArray()
                        "$baseUrl/stream.mp4" -> combinedStreamBytes
                        else -> throw IOException("404: $url")
                    }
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
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val n = minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, n)
                    pos += n
                    return n
                }
                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                }
            }
        }

        // Subcase 1 (Exact Codex repro at open()): INIT0 + SEG40 -> refresh introduces rangeless init a%20b.mp4 + unique media {$clip}.mp4 -> Saved(isPartial = true, warning != null)!
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(factory, hub1, sourceGeneration = 1L)
        activePlaylist = initialPlaylist
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/media.m3u8?clip=a+b")
        val provider1 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub1.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub1.detachListener(listener) }, boot)
            }
        }
        var file1: File? = null
        val rec1 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { file1 = it },
            tapProvider = provider1
        )
        val (room1, stream1) = sampleHlsRoomAndStream("$baseUrl/media.m3u8?clip=a+b")
        rec1.startRecording(room1, stream1)
        awaitCondition(timeoutMs = 2_000L) { hub1.activeListener != null }

        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/init0.mp4")
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/seg40.m4s")
        awaitCondition(timeoutMs = 2_000L) { rec1.activeBytesWritten >= "INIT0|SEG40|".length.toLong() }

        activePlaylist = roleAmbiguousRefresh
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/media.m3u8?clip=a+b")
        simulatePlayerReadToEof(tee1.createDataSource(), "$baseUrl/a%20b.mp4")
        Thread.sleep(100L)

        val saved1 = rec1.stopRecording(rec1.prepareStop())
        assertNotNull(saved1)
        assertEquals("INIT0|SEG40|", file1!!.readText())
        assertTrue(
            "Same-key Primary init + Primary media role ambiguity MUST emit Saved(isPartial = true)",
            saved1!!.isPartial
        )
        assertNotNull("Partial warning MUST be populated for role ambiguity", saved1.warning)

        // Subcase 2 (In-flight EOF): open a%20b.mp4 as clean init before refresh adds media {$clip}.mp4 -> EOF rejects & emits Saved(isPartial = true, warning != null)!
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(factory, hub2, sourceGeneration = 1L)
        activePlaylist = initialPlaylist
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/media.m3u8?clip=a+b")
        val provider2 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub2.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub2.detachListener(listener) }, boot)
            }
        }
        var file2: File? = null
        val rec2 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { file2 = it },
            tapProvider = provider2
        )
        val (room2, stream2) = sampleHlsRoomAndStream("$baseUrl/media.m3u8?clip=a+b")
        rec2.startRecording(room2, stream2)
        awaitCondition(timeoutMs = 2_000L) { hub2.activeListener != null }

        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/init0.mp4")
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/seg40.m4s")
        awaitCondition(timeoutMs = 2_000L) { rec2.activeBytesWritten >= "INIT0|SEG40|".length.toLong() }

        activePlaylist = cleanWithAbInit
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/media.m3u8?clip=a+b")
        val inFlightDs = tee2.createDataSource()
        inFlightDs.open(buildPureJvmDataSpec("$baseUrl/a%20b.mp4"))
        activePlaylist = roleAmbiguousRefresh
        simulatePlayerReadToEof(tee2.createDataSource(), "$baseUrl/media.m3u8?clip=a+b")
        val scratch = ByteArray(1024)
        while (inFlightDs.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        inFlightDs.close()
        Thread.sleep(100L)

        val saved2 = rec2.stopRecording(rec2.prepareStop())
        assertNotNull(saved2)
        assertEquals("INIT0|SEG40|", file2!!.readText())
        assertTrue(
            "In-flight EOF hitting Primary role ambiguity MUST emit Saved(isPartial = true)",
            saved2!!.isPartial
        )
        assertNotNull(saved2.warning)

        // Subcase 3 (Control): same URI stream.mp4 with DISTINCT byte ranges (720@0 init vs 1000@720 media) records cleanly (isPartial = false, warning = null)!
        val hub3 = HlsStreamTapHub()
        val tee3 = TeeingHlsDataSource.Factory(factory, hub3, sourceGeneration = 1L)
        simulatePlayerReadToEof(tee3.createDataSource(), "$baseUrl/byterange.m3u8")
        val provider3 = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub3.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub3.detachListener(listener) }, boot)
            }
        }
        var file3: File? = null
        val rec3 = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { file3 = it },
            tapProvider = provider3
        )
        val (room3, stream3) = sampleHlsRoomAndStream("$baseUrl/byterange.m3u8")
        rec3.startRecording(room3, stream3)
        awaitCondition(timeoutMs = 2_000L) { hub3.activeListener != null }

        fun readByteRange(url: String, pos: Long, len: Long) {
            val ds = tee3.createDataSource()
            ds.open(buildPureJvmDataSpec(url, position = pos, length = len))
            val buf = ByteArray(4096)
            try {
                while (ds.read(buf, 0, buf.size) != C.RESULT_END_OF_INPUT) {}
            } finally {
                ds.close()
            }
        }
        readByteRange("$baseUrl/stream.mp4", 0L, 720L)
        readByteRange("$baseUrl/stream.mp4", 720L, 1000L)
        awaitCondition(timeoutMs = 2_000L) { rec3.activeBytesWritten >= combinedStreamBytes.size.toLong() }

        val saved3 = rec3.stopRecording(rec3.prepareStop())
        assertNotNull(saved3)
        assertFalse("Distinct byte ranges on same URI MUST record cleanly (isPartial = false)", saved3!!.isPartial)
        assertNull("Distinct byte ranges on same URI MUST have null warning", saved3.warning)
        assertArrayEquals(combinedStreamBytes, file3!!.readBytes())
    }

    @Test
    fun `Round23 Finding1_2_6 P2-1 drains queued newer scope and format events before sink creation in both fMP4-to-TS and TS-to-fMP4 directions`() {
        val baseUrl = "https://cdn-r23-p21.example.com/live"
        val variantAFmp4 = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:60
            #EXT-X-MAP:URI="initA.mp4"
            #EXTINF:2.0,
            segA60.m4s
        """.trimIndent()
        val variantBTs = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:70
            #EXTINF:2.0,
            segB70.ts
        """.trimIndent()
        val variantATs = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:60
            #EXTINF:2.0,
            segA60.ts
        """.trimIndent()
        val variantBFmp4 = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:70
            #EXT-X-MAP:URI="initB.mp4"
            #EXTINF:2.0,
            segB70.m4s
        """.trimIndent()

        // Subcase 1 (Exact Codex Round 22 repro):
        // Pause standalone format probe HTTP response -> queue Scope A FormatResolved(fMP4=true, NO media)
        // -> queue Scope B SourceScopeChanged + FormatResolved(TS, fMP4=false) + MediaSegment(TS70)
        // -> release standalone HTTP response -> MUST create .ts (video/mp2t) with TS70 and isPartial=false!
        run {
            val hub = HlsStreamTapHub()
            val factory = InMemoryHlsDataSourceFactory(
                mapOf(
                    "$baseUrl/variantA.m3u8" to variantAFmp4.toByteArray(),
                    "$baseUrl/variantB.m3u8" to variantBTs.toByteArray(),
                    "$baseUrl/segB70.ts" to "TS70|".toByteArray()
                )
            )
            val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                    return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
                }
            }

            val standaloneArrived = CountDownLatch(1)
            val releaseStandalone = CountDownLatch(1)
            val createdFile = AtomicReference<File?>()
            val createdMime = AtomicReference<String?>()
            val sinkFactory = RecordingOutputSinkFactory { fileName, mimeType ->
                val file = File(tempFolder.root, "p21_s1_$fileName")
                createdFile.set(file)
                createdMime.set(mimeType)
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
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req ->
                    standaloneArrived.countDown()
                    assertTrue("Standalone probe release timed out", releaseStandalone.await(5, TimeUnit.SECONDS))
                    textResponse(req, variantAFmp4)
                },
                sinkFactory = sinkFactory,
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/variantA.m3u8")
            recorder.startRecording(room, stream)

            assertTrue(
                "Recorder MUST enter standalone pre-probe while tap has no initial playlist",
                standaloneArrived.await(5, TimeUnit.SECONDS)
            )
            // While standalone HTTP response is paused:
            // Variant A commits fMP4 PlaylistFormatResolved (ZERO media segments for A!),
            // then Variant B commits SourceScopeChanged + PlaylistFormatResolved(TS) + MediaSegment(TS70).
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/variantA.m3u8")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/variantB.m3u8")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/segB70.ts")

            // Release standalone HTTP response
            releaseStandalone.countDown()

            awaitCondition(timeoutMs = 3_000L) {
                createdFile.get() != null && recorder.activeBytesWritten >= "TS70|".length.toLong()
            }
            val saved = recorder.stopRecording(recorder.prepareStop())
            assertNotNull("Expected valid Saved .ts recording", saved)
            assertTrue("Output file MUST be .ts (NOT .mp4), got ${saved!!.fileName}", saved.fileName.endsWith(".ts"))
            assertEquals("video/mp2t", createdMime.get())
            assertEquals("TS70|", createdFile.get()!!.readText())
            assertFalse("Clean TS recording MUST have isPartial = false", saved.isPartial)
            assertNull("Clean TS recording MUST have null warning", saved.warning)
        }

        // Subcase 2 (Reverse direction: Scope A TS -> Scope B fMP4 with INIT_B + SEG70 -> MUST create .mp4!):
        run {
            val hub = HlsStreamTapHub()
            val factory = InMemoryHlsDataSourceFactory(
                mapOf(
                    "$baseUrl/variantA_ts.m3u8" to variantATs.toByteArray(),
                    "$baseUrl/variantB_fmp4.m3u8" to variantBFmp4.toByteArray(),
                    "$baseUrl/initB.mp4" to "INIT_B|".toByteArray(),
                    "$baseUrl/segB70.m4s" to "SEG70|".toByteArray()
                )
            )
            val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                    return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
                }
            }

            val standaloneArrived = CountDownLatch(1)
            val releaseStandalone = CountDownLatch(1)
            val createdFile = AtomicReference<File?>()
            val createdMime = AtomicReference<String?>()
            val sinkFactory = RecordingOutputSinkFactory { fileName, mimeType ->
                val file = File(tempFolder.root, "p21_s2_$fileName")
                createdFile.set(file)
                createdMime.set(mimeType)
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
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req ->
                    standaloneArrived.countDown()
                    assertTrue("Standalone probe release timed out", releaseStandalone.await(5, TimeUnit.SECONDS))
                    textResponse(req, variantATs)
                },
                sinkFactory = sinkFactory,
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/variantA_ts.m3u8")
            recorder.startRecording(room, stream)

            assertTrue(standaloneArrived.await(5, TimeUnit.SECONDS))
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/variantA_ts.m3u8")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/variantB_fmp4.m3u8")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/initB.mp4")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/segB70.m4s")
            releaseStandalone.countDown()

            val expected = "INIT_B|SEG70|"
            awaitCondition(timeoutMs = 3_000L) {
                createdFile.get() != null && recorder.activeBytesWritten >= expected.length.toLong()
            }
            val saved = recorder.stopRecording(recorder.prepareStop())
            assertNotNull("Expected valid Saved .mp4 recording", saved)
            assertTrue("Output file MUST be .mp4 (NOT .ts), got ${saved!!.fileName}", saved.fileName.endsWith(".mp4"))
            assertEquals("video/mp4", createdMime.get())
            assertEquals(expected, createdFile.get()!!.readText())
            assertFalse("Clean fMP4 recording MUST have isPartial = false", saved.isPartial)
            assertNull("Clean fMP4 recording MUST have null warning", saved.warning)
        }

        // Subcase 3 (Bootstrap Scope A fMP4 -> Scope B TS already queued right after attachListener -> MUST create .ts!):
        run {
            val hub = HlsStreamTapHub()
            val factory = InMemoryHlsDataSourceFactory(
                mapOf(
                    "$baseUrl/variantA.m3u8" to variantAFmp4.toByteArray(),
                    "$baseUrl/variantB.m3u8" to variantBTs.toByteArray(),
                    "$baseUrl/segB70.ts" to "TS71|".toByteArray()
                )
            )
            val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
            // Pre-populate Scope A fMP4 into hub BEFORE attaching recorder
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/variantA.m3u8")
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                    // Immediately switch to Scope B TS and queue TS71 BEFORE recorder inspects boot!
                    simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/variantB.m3u8")
                    simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/segB70.ts")
                    return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
                }
            }
            val createdFile = AtomicReference<File?>()
            val createdMime = AtomicReference<String?>()
            val sinkFactory = RecordingOutputSinkFactory { fileName, mimeType ->
                val file = File(tempFolder.root, "p21_s3_$fileName")
                createdFile.set(file)
                createdMime.set(mimeType)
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
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
                sinkFactory = sinkFactory,
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/variantA.m3u8")
            recorder.startRecording(room, stream)

            awaitCondition(timeoutMs = 2_000L) {
                createdFile.get() != null && recorder.activeBytesWritten >= "TS71|".length.toLong()
            }
            val saved = recorder.stopRecording(recorder.prepareStop())
            assertNotNull(saved)
            assertTrue("Bootstrap Scope A MUST be superseded by queued Scope B (.ts), got ${saved!!.fileName}", saved.fileName.endsWith(".ts"))
            assertEquals("video/mp2t", createdMime.get())
            assertEquals("TS71|", createdFile.get()!!.readText())
            assertFalse(saved.isPartial)
            assertNull(saved.warning)
        }
    }

    @Test
    fun `Round23 Finding1_6 P2-2 scopes UnsupportedExternalAudioException to standalone candidate when shared tap recovered and still fails when tap did not recover`() {
        val baseUrl = "https://cdn-r23-p22.example.com/live"
        val demuxedOnlyMaster = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="English",DEFAULT=YES,AUTOSELECT=YES,URI="audio.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=4000000,AUDIO="aud"
            video.m3u8
        """.trimIndent()
        val muxedFmp4Playlist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:2.0,
            seg41.m4s
        """.trimIndent()

        // Subcase 1 (Exact Codex Round 22 repro):
        // Standalone HTTP pre-probe is in flight -> still-attached shared tap recovers with valid muxed
        // fMP4 playlist + INIT + SEG41 -> standalone HTTP returns demuxed-only Master (UnsupportedExternalAudioException)
        // -> recorder MUST NOT fail, MUST switch to recovered shared tap, create .mp4, write INIT|SEG41|, and save cleanly!
        run {
            val hub = HlsStreamTapHub()
            val factory = InMemoryHlsDataSourceFactory(
                mapOf(
                    "$baseUrl/muxed.m3u8" to muxedFmp4Playlist.toByteArray(),
                    "$baseUrl/init.mp4" to "INIT|".toByteArray(),
                    "$baseUrl/seg41.m4s" to "SEG41|".toByteArray()
                )
            )
            val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                    return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
                }
            }

            val standaloneArrived = CountDownLatch(1)
            val releaseStandalone = CountDownLatch(1)
            val createdFile = AtomicReference<File?>()
            val createdMime = AtomicReference<String?>()
            val sinkFactory = RecordingOutputSinkFactory { fileName, mimeType ->
                val file = File(tempFolder.root, "p22_s1_$fileName")
                createdFile.set(file)
                createdMime.set(mimeType)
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
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req ->
                    standaloneArrived.countDown()
                    assertTrue("Standalone probe release timed out", releaseStandalone.await(5, TimeUnit.SECONDS))
                    textResponse(req, demuxedOnlyMaster)
                },
                sinkFactory = sinkFactory,
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/master.m3u8")
            recorder.startRecording(room, stream)

            assertTrue(
                "Recorder MUST start standalone pre-probe while tap has no initial playlist",
                standaloneArrived.await(5, TimeUnit.SECONDS)
            )
            // While standalone HTTP request is in flight, shared tap recovers with valid muxed fMP4 + INIT + SEG41!
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/muxed.m3u8")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/init.mp4")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/seg41.m4s")

            // Release standalone HTTP returning demuxed-only Master
            releaseStandalone.countDown()

            val expected = "INIT|SEG41|"
            awaitCondition(timeoutMs = 3_000L) {
                createdFile.get() != null && recorder.activeBytesWritten >= expected.length.toLong()
            }
            assertFalse(
                "Recorder MUST NOT enter Failed state when shared tap recovered",
                recorder.state.value is RecordingState.Failed
            )
            val saved = recorder.stopRecording(recorder.prepareStop())
            assertNotNull("Expected valid Saved .mp4 after shared tap recovery", saved)
            assertTrue("Expected .mp4 output, got ${saved!!.fileName}", saved.fileName.endsWith(".mp4"))
            assertEquals("video/mp4", createdMime.get())
            assertEquals(expected, createdFile.get()!!.readText())
            assertFalse("Clean recovered recording MUST have isPartial = false", saved.isPartial)
            assertNull("Clean recovered recording MUST have null warning", saved.warning)
        }

        // Subcase 2 (Control: shared tap ALSO becomes incompatible -> MUST fail with Error and 0 output file):
        run {
            val hub = HlsStreamTapHub()
            val factory = InMemoryHlsDataSourceFactory(
                mapOf("$baseUrl/master.m3u8" to demuxedOnlyMaster.toByteArray())
            )
            val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                    return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
                }
            }
            val standaloneArrived = CountDownLatch(1)
            val releaseStandalone = CountDownLatch(1)
            val createdFile = AtomicReference<File?>()
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req ->
                    standaloneArrived.countDown()
                    assertTrue(releaseStandalone.await(5, TimeUnit.SECONDS))
                    textResponse(req, demuxedOnlyMaster)
                },
                sinkFactory = createTempSinkFactory { createdFile.set(it) },
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/master.m3u8")
            recorder.startRecording(room, stream)

            assertTrue(standaloneArrived.await(5, TimeUnit.SECONDS))
            // Shared tap also sees demuxed-only Master (incompatible external audio!)
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/master.m3u8")
            releaseStandalone.countDown()

            awaitFinished(recorder, timeoutMs = 4_000L)
            assertTrue(
                "When BOTH tap and standalone are demuxed-only, recorder MUST fail with RecordingState.Failed, got ${recorder.state.value}",
                recorder.state.value is RecordingState.Failed
            )
            assertNull("No output file should be created for genuinely demuxed-only stream", createdFile.get())
        }

        // Subcase 3 (Control: shared tap did NOT recover -> MUST fail with Error and 0 output file):
        run {
            val hub = HlsStreamTapHub()
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                    return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
                }
            }
            val createdFile = AtomicReference<File?>()
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req -> textResponse(req, demuxedOnlyMaster) },
                sinkFactory = createTempSinkFactory { createdFile.set(it) },
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/master.m3u8")
            recorder.startRecording(room, stream)

            awaitFinished(recorder, timeoutMs = 5_000L)
            assertTrue(
                "When tap did not recover and standalone is demuxed-only, recorder MUST fail with RecordingState.Failed, got ${recorder.state.value}",
                recorder.state.value is RecordingState.Failed
            )
            assertNull("No output file should be created when tap did not recover", createdFile.get())
        }
    }

    @Test
    fun `Round23 Finding1_2_6 P2-3 E2E recorder recovers cleanly when subsequent same-scope playlist resolves prior role ambiguity to single role`() {
        val baseUrl = "https://cdn-r23-p23-rec.example.com/live"
        val playlist0 = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="init0.mp4"
            #EXTINF:2.0,
            seg40.m4s
        """.trimIndent()
        // Playlist 1 (bad): init & #41 share rangeless Primary key a%20b.mp4
        val playlist1Bad = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="a%20b.mp4"
            #EXTINF:2.0,
            {${'$'}clip}.mp4
        """.trimIndent()
        // Playlist 2 (corrected): init moved to init_fixed.mp4, #41 remains at a%20b.mp4 (single media role!)
        val playlist2FixedMedia = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="init_fixed.mp4"
            #EXTINF:2.0,
            {${'$'}clip}.mp4
        """.trimIndent()
        // Playlist 2 (symmetric corrected): init stays at a%20b.mp4, #41 moved to seg41.m4s (single init role!)
        val playlist2FixedInit = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="a%20b.mp4"
            #EXTINF:2.0,
            seg41.m4s
        """.trimIndent()

        var activePlaylist = playlist0
        var abPayload = "SEG41|"
        val factory = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var currentUrl: String? = null
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String? get() = currentUrl
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    val url = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    currentUrl = url
                    data = when (url) {
                        "$baseUrl/media.m3u8?clip=a+b" -> activePlaylist.toByteArray()
                        "$baseUrl/init0.mp4" -> "INIT0|".toByteArray()
                        "$baseUrl/seg40.m4s" -> "SEG40|".toByteArray()
                        "$baseUrl/init_fixed.mp4" -> "INIT_FIXED|".toByteArray()
                        "$baseUrl/seg41.m4s" -> "SEG41|".toByteArray()
                        "$baseUrl/a%20b.mp4" -> abPayload.toByteArray()
                        else -> throw IOException("404: $url")
                    }
                    pos = 0
                    return data.size.toLong()
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val n = minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, n)
                    pos += n
                    return n
                }
                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                }
            }
        }

        // Subcase 1 (Exact Codex Round 22 repro):
        // INIT0 + SEG40 -> bad Playlist 1 (do NOT request #41) -> corrected Playlist 2 (init_fixed.mp4 + #41 at a%20b.mp4)
        // -> request init_fixed.mp4 + a%20b.mp4 -> MUST write INIT0|SEG40|INIT_FIXED|SEG41| with isPartial = false!
        run {
            val hub = HlsStreamTapHub()
            val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
            activePlaylist = playlist0
            abPayload = "SEG41|"
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/media.m3u8?clip=a+b")
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                    return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
                }
            }
            var outFile: File? = null
            val rec = LiveStreamRecorder(
                callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
                sinkFactory = createTempSinkFactory { outFile = it },
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/media.m3u8?clip=a+b")
            rec.startRecording(room, stream)
            awaitCondition(timeoutMs = 2_000L) { hub.activeListener != null }

            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/init0.mp4")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/seg40.m4s")
            awaitCondition(timeoutMs = 2_000L) { rec.activeBytesWritten >= "INIT0|SEG40|".length.toLong() }

            // Bad playlist 1 (same scope) — player does NOT request a%20b.mp4 yet
            activePlaylist = playlist1Bad
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/media.m3u8?clip=a+b")

            // Corrected playlist 2 (same scope) — init changed to init_fixed.mp4, #41 stays at a%20b.mp4
            activePlaylist = playlist2FixedMedia
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/media.m3u8?clip=a+b")

            // Player now fetches init_fixed.mp4 and #41 (a%20b.mp4)
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/init_fixed.mp4")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/a%20b.mp4")

            val expected = "INIT0|SEG40|INIT_FIXED|SEG41|"
            awaitCondition(timeoutMs = 2_000L) { rec.activeBytesWritten >= expected.length.toLong() }

            val saved = rec.stopRecording(rec.prepareStop())
            assertNotNull(saved)
            assertEquals(expected, outFile!!.readText())
            assertFalse("Recovered single-role media MUST save with isPartial = false", saved!!.isPartial)
            assertNull("Recovered single-role media MUST have null warning", saved.warning)
        }

        // Subcase 2 (Symmetric): bad Playlist 1 -> corrected Playlist 2 making a%20b.mp4 init-only + seg41.m4s -> clean save!
        run {
            val hub = HlsStreamTapHub()
            val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
            activePlaylist = playlist0
            abPayload = "INIT_AB|"
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/media.m3u8?clip=a+b")
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                    return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
                }
            }
            var outFile: File? = null
            val rec = LiveStreamRecorder(
                callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
                sinkFactory = createTempSinkFactory { outFile = it },
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/media.m3u8?clip=a+b")
            rec.startRecording(room, stream)
            awaitCondition(timeoutMs = 2_000L) { hub.activeListener != null }

            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/init0.mp4")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/seg40.m4s")
            awaitCondition(timeoutMs = 2_000L) { rec.activeBytesWritten >= "INIT0|SEG40|".length.toLong() }

            activePlaylist = playlist1Bad
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/media.m3u8?clip=a+b")

            activePlaylist = playlist2FixedInit
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/media.m3u8?clip=a+b")

            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/a%20b.mp4")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/seg41.m4s")

            val expected = "INIT0|SEG40|INIT_AB|SEG41|"
            awaitCondition(timeoutMs = 2_000L) { rec.activeBytesWritten >= expected.length.toLong() }

            val saved = rec.stopRecording(rec.prepareStop())
            assertNotNull(saved)
            assertEquals(expected, outFile!!.readText())
            assertFalse("Recovered single-role init MUST save with isPartial = false", saved!!.isPartial)
            assertNull("Recovered single-role init MUST have null warning", saved.warning)
        }

        // Subcase 3 (Control): request opened DURING bad Playlist 1 is still blocked even if Playlist 2 arrives before read finishes!
        run {
            val hub = HlsStreamTapHub()
            val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
            activePlaylist = playlist0
            abPayload = "BAD_INFLIGHT|"
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/media.m3u8?clip=a+b")
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                    return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
                }
            }
            var outFile: File? = null
            val rec = LiveStreamRecorder(
                callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
                sinkFactory = createTempSinkFactory { outFile = it },
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/media.m3u8?clip=a+b")
            rec.startRecording(room, stream)
            awaitCondition(timeoutMs = 2_000L) { hub.activeListener != null }

            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/init0.mp4")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/seg40.m4s")
            awaitCondition(timeoutMs = 2_000L) { rec.activeBytesWritten >= "INIT0|SEG40|".length.toLong() }

            activePlaylist = playlist1Bad
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/media.m3u8?clip=a+b")
            val badDs = tee.createDataSource()
            badDs.open(buildPureJvmDataSpec("$baseUrl/a%20b.mp4"))

            // Corrected Playlist 2 arrives before badDs finishes reading
            activePlaylist = playlist2FixedMedia
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/media.m3u8?clip=a+b")

            val scratch = ByteArray(1024)
            while (badDs.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
            badDs.close()
            Thread.sleep(100L)

            val saved = rec.stopRecording(rec.prepareStop())
            assertNotNull(saved)
            assertEquals("INIT0|SEG40|", outFile!!.readText())
            assertTrue("Request opened during bad Playlist 1 MUST remain blocked (isPartial = true)", saved!!.isPartial)
            assertNotNull(saved.warning)
        }
    }

    @Test
    fun `Round24 Finding1_2_6 P1-1 prevents mixing fMP4 and TS across shared tap scope switches in both directions while keeping same-container switches seamless`() {
        val baseUrl = "https://cdn-r24-p11-tap.example.com/live"
        val variantAFmp4 = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:60
            #EXT-X-MAP:URI="initA.mp4"
            #EXTINF:2.0,
            segA60.m4s
        """.trimIndent()
        val variantBTs = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:70
            #EXTINF:2.0,
            segB70.ts
        """.trimIndent()
        val variantATs = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:60
            #EXTINF:2.0,
            segA60.ts
        """.trimIndent()
        val variantBFmp4 = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:70
            #EXT-X-MAP:URI="initB.mp4"
            #EXTINF:2.0,
            segB70.m4s
        """.trimIndent()

        fun createTrackedSinkFactory(
            prefix: String,
            createdFile: AtomicReference<File?>,
            createdMime: AtomicReference<String?>
        ): RecordingOutputSinkFactory = RecordingOutputSinkFactory { fileName, mimeType ->
            val file = File(tempFolder.root, "${prefix}_$fileName")
            createdFile.set(file)
            createdMime.set(mimeType)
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

        // Subcase 1 (Exact Codex P1-1 repro):
        // Standalone pre-probe HTTP is in-flight -> shared tap delivers Scope A fMP4
        // (PlaylistFormatResolved(isFmp4=true) + FMP4_INIT_A + FMP4_A60) AND Scope B TS
        // (PlaylistFormatResolved(isFmp4=false) + TS70) -> standalone pre-probe releases
        // -> .mp4 MUST contain ONLY FMP4_INIT_A|FMP4_A60| (zero TS70 bytes) and Saved(isPartial=true, warning!=null)!
        run {
            val hub = HlsStreamTapHub()
            val factory = InMemoryHlsDataSourceFactory(
                mapOf(
                    "$baseUrl/variantA.m3u8" to variantAFmp4.toByteArray(),
                    "$baseUrl/initA.mp4" to "FMP4_INIT_A|".toByteArray(),
                    "$baseUrl/segA60.m4s" to "FMP4_A60|".toByteArray(),
                    "$baseUrl/variantB.m3u8" to variantBTs.toByteArray(),
                    "$baseUrl/segB70.ts" to "TS70|".toByteArray()
                )
            )
            val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                    return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
                }
            }

            val standaloneArrived = CountDownLatch(1)
            val releaseStandalone = CountDownLatch(1)
            val createdFile = AtomicReference<File?>()
            val createdMime = AtomicReference<String?>()
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req ->
                    standaloneArrived.countDown()
                    assertTrue("Standalone probe release timed out", releaseStandalone.await(5, TimeUnit.SECONDS))
                    textResponse(req, variantAFmp4)
                },
                sinkFactory = createTrackedSinkFactory("p11_s1", createdFile, createdMime),
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/variantA.m3u8")
            recorder.startRecording(room, stream)

            assertTrue("Recorder MUST enter standalone pre-probe", standaloneArrived.await(5, TimeUnit.SECONDS))
            // Scope A fMP4 delivers init + first media segment
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/variantA.m3u8")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/initA.mp4")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/segA60.m4s")
            // Scope B TS delivers TS playlist + TS segment while standalone is still paused
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/variantB.m3u8")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/segB70.ts")

            releaseStandalone.countDown()

            val expected = "FMP4_INIT_A|FMP4_A60|"
            awaitCondition(timeoutMs = 3_000L) {
                createdFile.get() != null && recorder.activeBytesWritten >= expected.length.toLong()
            }
            // Allow main loop to drain Scope B TS events
            Thread.sleep(150L)

            val saved = recorder.stopRecording(recorder.prepareStop())
            assertNotNull("Expected Saved .mp4 recording", saved)
            assertTrue("Output file MUST be .mp4, got ${saved!!.fileName}", saved.fileName.endsWith(".mp4"))
            assertEquals("video/mp4", createdMime.get())
            val content = createdFile.get()!!.readText()
            assertEquals("TS70 bytes MUST NOT be mixed into .mp4", expected, content)
            assertFalse("Output MUST NOT contain TS70 payload", content.contains("TS70"))
            assertTrue("Container switch MUST report isPartial = true", saved.isPartial)
            assertNotNull("Container switch MUST report non-null warning", saved.warning)
        }

        // Subcase 2 (Opposite direction: Scope A TS -> Scope B fMP4):
        // .ts MUST contain ONLY TS60| (zero FMP4_INIT_B / FMP4_B70 bytes) and Saved(isPartial=true, warning!=null)!
        run {
            val hub = HlsStreamTapHub()
            val factory = InMemoryHlsDataSourceFactory(
                mapOf(
                    "$baseUrl/variantA_ts.m3u8" to variantATs.toByteArray(),
                    "$baseUrl/segA60.ts" to "TS60|".toByteArray(),
                    "$baseUrl/variantB_fmp4.m3u8" to variantBFmp4.toByteArray(),
                    "$baseUrl/initB.mp4" to "FMP4_INIT_B|".toByteArray(),
                    "$baseUrl/segB70.m4s" to "FMP4_B70|".toByteArray()
                )
            )
            val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                    return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
                }
            }

            val standaloneArrived = CountDownLatch(1)
            val releaseStandalone = CountDownLatch(1)
            val createdFile = AtomicReference<File?>()
            val createdMime = AtomicReference<String?>()
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req ->
                    standaloneArrived.countDown()
                    assertTrue(releaseStandalone.await(5, TimeUnit.SECONDS))
                    textResponse(req, variantATs)
                },
                sinkFactory = createTrackedSinkFactory("p11_s2", createdFile, createdMime),
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/variantA_ts.m3u8")
            recorder.startRecording(room, stream)

            assertTrue(standaloneArrived.await(5, TimeUnit.SECONDS))
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/variantA_ts.m3u8")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/segA60.ts")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/variantB_fmp4.m3u8")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/initB.mp4")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/segB70.m4s")

            releaseStandalone.countDown()

            val expected = "TS60|"
            awaitCondition(timeoutMs = 3_000L) {
                createdFile.get() != null && recorder.activeBytesWritten >= expected.length.toLong()
            }
            Thread.sleep(150L)

            val saved = recorder.stopRecording(recorder.prepareStop())
            assertNotNull("Expected Saved .ts recording", saved)
            assertTrue("Output file MUST be .ts, got ${saved!!.fileName}", saved.fileName.endsWith(".ts"))
            assertEquals("video/mp2t", createdMime.get())
            val content = createdFile.get()!!.readText()
            assertEquals("fMP4 init/media bytes MUST NOT be mixed into .ts", expected, content)
            assertFalse(content.contains("FMP4_INIT_B"))
            assertFalse(content.contains("FMP4_B70"))
            assertTrue("Container switch MUST report isPartial = true", saved.isPartial)
            assertNotNull("Container switch MUST report non-null warning", saved.warning)
        }

        // Subcase 3 (Staged LL-HLS part flush before rejecting direct incompatible segment + compatible Scope C recovery):
        // Scope A fMP4 writes FMP4_A60 and stages part 61.0 -> Scope B TS arrives directly without SourceScopeChanged
        // (flushes 61.0 cleanly, rejects TS70, marks partial) -> Scope C fMP4 resumes cleanly -> isPartial remains true!
        run {
            val listenerRef = AtomicReference<HlsStreamTapListener?>()
            val scopeA = "gen:1:$baseUrl/variantA.m3u8"
            val scopeB = "gen:1:$baseUrl/variantB.m3u8"
            val scopeC = "gen:1:$baseUrl/variantC.m3u8"
            val initAKey = HlsStreamTapHub.buildScopedInitMapCacheKey(scopeA, 1L, "$baseUrl/initA.mp4")
            val initCKey = HlsStreamTapHub.buildScopedInitMapCacheKey(scopeC, 3L, "$baseUrl/initC.mp4")
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    listenerRef.set(listener)
                    val boot = HlsTapBootstrap(
                        sourceGeneration = 1L,
                        playlistKnown = true,
                        usesFmp4InitMap = true,
                        hasIncompatibleExternalAudio = false,
                        initMapCacheKey = initAKey,
                        initMapUrl = "$baseUrl/initA.mp4",
                        initMapByteRange = null,
                        initMapBytes = "FMP4_INIT_A|".toByteArray(),
                        sourceScopeKey = scopeA,
                        sourceScopeRevision = 1L
                    )
                    return HlsTapAttachment(SimpleSubscription { listenerRef.set(null) }, boot)
                }
            }
            val createdFile = AtomicReference<File?>()
            val createdMime = AtomicReference<String?>()
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
                sinkFactory = createTrackedSinkFactory("p11_s3", createdFile, createdMime),
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/variantA.m3u8")
            recorder.startRecording(room, stream)
            awaitCondition(timeoutMs = 2_000L) { listenerRef.get() != null }
            val listener = listenerRef.get()!!

            // Scope A full seg 60 + staged LL-HLS part 61.0
            listener.onMediaSegment(
                HlsTappedSegment(
                    sourceGeneration = 1L,
                    url = "$baseUrl/segA60.m4s",
                    byteRange = null,
                    sequenceNumber = 60L,
                    partIndex = null,
                    usesFmp4InitMap = true,
                    initMapCacheKey = initAKey,
                    initMapUrl = "$baseUrl/initA.mp4",
                    initMapByteRange = null,
                    chunks = listOf("FMP4_A60|".toByteArray()),
                    chunkLengths = intArrayOf("FMP4_A60|".length),
                    totalBytes = "FMP4_A60|".length,
                    sourceScopeKey = scopeA,
                    sourceScopeRevision = 1L
                )
            )
            listener.onMediaSegment(
                HlsTappedSegment(
                    sourceGeneration = 1L,
                    url = "$baseUrl/segA61.p0.m4s",
                    byteRange = null,
                    sequenceNumber = 61L,
                    partIndex = 0,
                    usesFmp4InitMap = true,
                    initMapCacheKey = initAKey,
                    initMapUrl = "$baseUrl/initA.mp4",
                    initMapByteRange = null,
                    chunks = listOf("FMP4_A61_P0|".toByteArray()),
                    chunkLengths = intArrayOf("FMP4_A61_P0|".length),
                    totalBytes = "FMP4_A61_P0|".length,
                    durationSec = 0.5,
                    targetDurationSec = 2.0,
                    sourceScopeKey = scopeA,
                    sourceScopeRevision = 1L
                )
            )
            awaitCondition(timeoutMs = 2_000L) {
                recorder.activeBytesWritten >= "FMP4_INIT_A|FMP4_A60|".length.toLong()
            }

            // Scope B TS segment arrives directly (NO preceding SourceScopeChanged):
            // MUST flush Scope A's staged 61.0 cleanly BEFORE rejecting TS70!
            listener.onMediaSegment(
                HlsTappedSegment(
                    sourceGeneration = 1L,
                    url = "$baseUrl/segB70.ts",
                    byteRange = null,
                    sequenceNumber = 70L,
                    partIndex = null,
                    usesFmp4InitMap = false,
                    initMapCacheKey = null,
                    initMapUrl = null,
                    initMapByteRange = null,
                    chunks = listOf("TS70|".toByteArray()),
                    chunkLengths = intArrayOf("TS70|".length),
                    totalBytes = "TS70|".length,
                    sourceScopeKey = scopeB,
                    sourceScopeRevision = 2L
                )
            )

            // Later Scope C returns to compatible fMP4
            listener.onSourceScopeChanged(1L, scopeC, 3L)
            listener.onPlaylistFormatResolved(1L, usesFmp4InitMap = true, hasIncompatibleExternalAudio = false, sourceScopeRevision = 3L)
            listener.onInitSegment(1L, initCKey, "$baseUrl/initC.mp4", null, "FMP4_INIT_C|".toByteArray())
            listener.onMediaSegment(
                HlsTappedSegment(
                    sourceGeneration = 1L,
                    url = "$baseUrl/segC80.m4s",
                    byteRange = null,
                    sequenceNumber = 80L,
                    partIndex = null,
                    usesFmp4InitMap = true,
                    initMapCacheKey = initCKey,
                    initMapUrl = "$baseUrl/initC.mp4",
                    initMapByteRange = null,
                    chunks = listOf("FMP4_C80|".toByteArray()),
                    chunkLengths = intArrayOf("FMP4_C80|".length),
                    totalBytes = "FMP4_C80|".length,
                    sourceScopeKey = scopeC,
                    sourceScopeRevision = 3L
                )
            )

            val expected = "FMP4_INIT_A|FMP4_A60|FMP4_A61_P0|FMP4_INIT_C|FMP4_C80|"
            awaitCondition(timeoutMs = 3_000L) {
                recorder.activeBytesWritten >= expected.length.toLong()
            }
            val saved = recorder.stopRecording(recorder.prepareStop())
            assertNotNull(saved)
            assertEquals(expected, createdFile.get()!!.readText())
            assertFalse(createdFile.get()!!.readText().contains("TS70"))
            assertTrue("Prior container mismatch MUST remain recorded as isPartial = true after compatible recovery", saved!!.isPartial)
            assertNotNull(saved.warning)
        }

        // Subcase 4a (Same-container control: Scope A fMP4 -> Scope B fMP4 -> seamless, isPartial = false, warning = null):
        run {
            val hub = HlsStreamTapHub()
            val factory = InMemoryHlsDataSourceFactory(
                mapOf(
                    "$baseUrl/variantA.m3u8" to variantAFmp4.toByteArray(),
                    "$baseUrl/initA.mp4" to "FMP4_INIT_A|".toByteArray(),
                    "$baseUrl/segA60.m4s" to "FMP4_A60|".toByteArray(),
                    "$baseUrl/variantB_fmp4.m3u8" to variantBFmp4.toByteArray(),
                    "$baseUrl/initB.mp4" to "FMP4_INIT_B|".toByteArray(),
                    "$baseUrl/segB70.m4s" to "FMP4_B70|".toByteArray()
                )
            )
            val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                    return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
                }
            }
            val createdFile = AtomicReference<File?>()
            val createdMime = AtomicReference<String?>()
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
                sinkFactory = createTrackedSinkFactory("p11_s4a", createdFile, createdMime),
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/variantA.m3u8")
            recorder.startRecording(room, stream)
            awaitCondition(timeoutMs = 2_000L) { hub.activeListener != null }

            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/variantA.m3u8")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/initA.mp4")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/segA60.m4s")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/variantB_fmp4.m3u8")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/initB.mp4")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/segB70.m4s")

            val expected = "FMP4_INIT_A|FMP4_A60|FMP4_INIT_B|FMP4_B70|"
            awaitCondition(timeoutMs = 3_000L) {
                createdFile.get() != null && recorder.activeBytesWritten >= expected.length.toLong()
            }
            val saved = recorder.stopRecording(recorder.prepareStop())
            assertNotNull(saved)
            assertTrue(saved!!.fileName.endsWith(".mp4"))
            assertEquals("video/mp4", createdMime.get())
            assertEquals(expected, createdFile.get()!!.readText())
            assertFalse("Same-container fMP4->fMP4 switch MUST have isPartial = false", saved.isPartial)
            assertNull("Same-container fMP4->fMP4 switch MUST have null warning", saved.warning)
        }

        // Subcase 4b (Same-container control: Scope A TS -> Scope B TS -> seamless, isPartial = false, warning = null):
        run {
            val hub = HlsStreamTapHub()
            val factory = InMemoryHlsDataSourceFactory(
                mapOf(
                    "$baseUrl/variantA_ts.m3u8" to variantATs.toByteArray(),
                    "$baseUrl/segA60.ts" to "TS60|".toByteArray(),
                    "$baseUrl/variantB.m3u8" to variantBTs.toByteArray(),
                    "$baseUrl/segB70.ts" to "TS70|".toByteArray()
                )
            )
            val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                    return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
                }
            }
            val createdFile = AtomicReference<File?>()
            val createdMime = AtomicReference<String?>()
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
                sinkFactory = createTrackedSinkFactory("p11_s4b", createdFile, createdMime),
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/variantA_ts.m3u8")
            recorder.startRecording(room, stream)
            awaitCondition(timeoutMs = 2_000L) { hub.activeListener != null }

            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/variantA_ts.m3u8")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/segA60.ts")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/variantB.m3u8")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/segB70.ts")

            val expected = "TS60|TS70|"
            awaitCondition(timeoutMs = 3_000L) {
                createdFile.get() != null && recorder.activeBytesWritten >= expected.length.toLong()
            }
            val saved = recorder.stopRecording(recorder.prepareStop())
            assertNotNull(saved)
            assertTrue(saved!!.fileName.endsWith(".ts"))
            assertEquals("video/mp2t", createdMime.get())
            assertEquals(expected, createdFile.get()!!.readText())
            assertFalse("Same-container TS->TS switch MUST have isPartial = false", saved.isPartial)
            assertNull("Same-container TS->TS switch MUST have null warning", saved.warning)
        }
    }

    @Test
    fun `Round24 Finding1_2_6 P1-1 prevents mixing fMP4 and TS during standalone HLS bridge mid-recording container flips`() {
        val baseUrl = "https://cdn-r24-p11-standalone.example.com/live"

        // Subcase 1: Standalone .mp4 open -> second poll serves TS playlist -> MUST NOT download/write TS, Saved(isPartial=true, warning!=null)
        run {
            val pollCount = AtomicInteger(0)
            val tsDownloadCount = AtomicInteger(0)
            val playlist1Fmp4 = """
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-TARGETDURATION:1
                #EXT-X-MEDIA-SEQUENCE:60
                #EXT-X-MAP:URI="initA.mp4"
                #EXTINF:1.0,
                segA60.m4s
            """.trimIndent()
            val playlist2Ts = """
                #EXTM3U
                #EXT-X-VERSION:3
                #EXT-X-TARGETDURATION:1
                #EXT-X-MEDIA-SEQUENCE:70
                #EXTINF:1.0,
                segB70.ts
                #EXT-X-ENDLIST
            """.trimIndent()

            var outFile: File? = null
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req ->
                    when (req.url.toString()) {
                        "$baseUrl/media.m3u8" -> {
                            val n = pollCount.incrementAndGet()
                            textResponse(req, if (n == 1) playlist1Fmp4 else playlist2Ts)
                        }
                        "$baseUrl/initA.mp4" -> binaryResponse(req, "FMP4_INIT_A|".toByteArray())
                        "$baseUrl/segA60.m4s" -> binaryResponse(req, "FMP4_A60|".toByteArray())
                        "$baseUrl/segB70.ts" -> {
                            tsDownloadCount.incrementAndGet()
                            binaryResponse(req, "TS70|".toByteArray())
                        }
                        else -> errorResponse(req, 404)
                    }
                },
                sinkFactory = createTempSinkFactory { outFile = it },
                tapProvider = null
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/media.m3u8")
            recorder.startRecording(room, stream)
            awaitFinished(recorder, timeoutMs = 5_000L)

            val savedState = recorder.state.value as? RecordingState.Saved
            assertNotNull("Expected RecordingState.Saved, got ${recorder.state.value}", savedState)
            assertTrue("Expected .mp4 file", savedState!!.item.fileName.endsWith(".mp4"))
            assertEquals("TS segment MUST NEVER be downloaded for open .mp4 sink", 0, tsDownloadCount.get())
            assertEquals("FMP4_INIT_A|FMP4_A60|", outFile!!.readText())
            assertTrue("Standalone fMP4->TS flip MUST set isPartial = true", savedState.isPartial)
            assertNotNull("Standalone fMP4->TS flip MUST set non-null warning", savedState.warning)
        }

        // Subcase 2: Standalone .ts open -> second poll serves fMP4 playlist -> MUST NOT download/write fMP4 init or media, Saved(isPartial=true, warning!=null)
        run {
            val pollCount = AtomicInteger(0)
            val fmp4DownloadCount = AtomicInteger(0)
            val playlist1Ts = """
                #EXTM3U
                #EXT-X-VERSION:3
                #EXT-X-TARGETDURATION:1
                #EXT-X-MEDIA-SEQUENCE:60
                #EXTINF:1.0,
                segA60.ts
            """.trimIndent()
            val playlist2Fmp4 = """
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-TARGETDURATION:1
                #EXT-X-MEDIA-SEQUENCE:70
                #EXT-X-MAP:URI="initB.mp4"
                #EXTINF:1.0,
                segB70.m4s
                #EXT-X-ENDLIST
            """.trimIndent()

            var outFile: File? = null
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req ->
                    when (req.url.toString()) {
                        "$baseUrl/media_ts.m3u8" -> {
                            val n = pollCount.incrementAndGet()
                            textResponse(req, if (n == 1) playlist1Ts else playlist2Fmp4)
                        }
                        "$baseUrl/segA60.ts" -> binaryResponse(req, "TS60|".toByteArray())
                        "$baseUrl/initB.mp4", "$baseUrl/segB70.m4s" -> {
                            fmp4DownloadCount.incrementAndGet()
                            binaryResponse(req, "FMP4_BAD|".toByteArray())
                        }
                        else -> errorResponse(req, 404)
                    }
                },
                sinkFactory = createTempSinkFactory { outFile = it },
                tapProvider = null
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/media_ts.m3u8")
            recorder.startRecording(room, stream)
            awaitFinished(recorder, timeoutMs = 5_000L)

            val savedState = recorder.state.value as? RecordingState.Saved
            assertNotNull("Expected RecordingState.Saved, got ${recorder.state.value}", savedState)
            assertTrue("Expected .ts file", savedState!!.item.fileName.endsWith(".ts"))
            assertEquals("fMP4 init/segment MUST NEVER be downloaded for open .ts sink", 0, fmp4DownloadCount.get())
            assertEquals("TS60|", outFile!!.readText())
            assertTrue("Standalone TS->fMP4 flip MUST set isPartial = true", savedState.isPartial)
            assertNotNull("Standalone TS->fMP4 flip MUST set non-null warning", savedState.warning)
        }

        // Subcase 3: Standalone .mp4 receives a hybrid playlist (TS segment before #EXT-X-MAP + fMP4 segment after #EXT-X-MAP)
        // -> MUST skip TS segment without downloading it, still write compatible fMP4 segment, and mark isPartial = true!
        run {
            val pollCount = AtomicInteger(0)
            val tsDownloadCount = AtomicInteger(0)
            val playlist1Fmp4 = """
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-TARGETDURATION:1
                #EXT-X-MEDIA-SEQUENCE:60
                #EXT-X-MAP:URI="initA.mp4"
                #EXTINF:1.0,
                segA60.m4s
            """.trimIndent()
            val playlist2Hybrid = """
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-TARGETDURATION:1
                #EXT-X-MEDIA-SEQUENCE:61
                #EXTINF:1.0,
                seg61_orphan.ts
                #EXT-X-MAP:URI="initB.mp4"
                #EXTINF:1.0,
                segB62.m4s
                #EXT-X-ENDLIST
            """.trimIndent()

            var outFile: File? = null
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req ->
                    when (req.url.toString()) {
                        "$baseUrl/media_hybrid.m3u8" -> {
                            val n = pollCount.incrementAndGet()
                            textResponse(req, if (n == 1) playlist1Fmp4 else playlist2Hybrid)
                        }
                        "$baseUrl/initA.mp4" -> binaryResponse(req, "FMP4_INIT_A|".toByteArray())
                        "$baseUrl/segA60.m4s" -> binaryResponse(req, "FMP4_A60|".toByteArray())
                        "$baseUrl/seg61_orphan.ts" -> {
                            tsDownloadCount.incrementAndGet()
                            binaryResponse(req, "ORPHAN_TS|".toByteArray())
                        }
                        "$baseUrl/initB.mp4" -> binaryResponse(req, "FMP4_INIT_B|".toByteArray())
                        "$baseUrl/segB62.m4s" -> binaryResponse(req, "FMP4_B62|".toByteArray())
                        else -> errorResponse(req, 404)
                    }
                },
                sinkFactory = createTempSinkFactory { outFile = it },
                tapProvider = null
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/media_hybrid.m3u8")
            recorder.startRecording(room, stream)
            awaitFinished(recorder, timeoutMs = 5_000L)

            val savedState = recorder.state.value as? RecordingState.Saved
            assertNotNull("Expected RecordingState.Saved, got ${recorder.state.value}", savedState)
            assertEquals("Orphan TS segment in hybrid playlist MUST NOT be downloaded", 0, tsDownloadCount.get())
            assertEquals("FMP4_INIT_A|FMP4_A60|FMP4_INIT_B|FMP4_B62|", outFile!!.readText())
            assertTrue("Hybrid playlist with skipped TS segment MUST set isPartial = true", savedState!!.isPartial)
            assertNotNull(savedState.warning)
        }
    }

    @Test
    fun `Round24 Finding1_6 P2-3 preserves already-queued shared tap media when stopping during standalone format pre-probe`() {
        val baseUrl = "https://cdn-r24-p23.example.com/live"
        val variantTs = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:10
            #EXTINF:2.0,
            seg10.ts
            #EXTINF:2.0,
            seg11.ts
        """.trimIndent()
        val variantFmp4 = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:20
            #EXT-X-MAP:URI="init20.mp4"
            #EXTINF:2.0,
            seg20.m4s
            #EXTINF:2.0,
            seg21.m4s
        """.trimIndent()

        fun createTrackedSinkFactory(
            prefix: String,
            createdFile: AtomicReference<File?>,
            createdMime: AtomicReference<String?>
        ): RecordingOutputSinkFactory = RecordingOutputSinkFactory { fileName, mimeType ->
            val file = File(tempFolder.root, "${prefix}_$fileName")
            createdFile.set(file)
            createdMime.set(mimeType)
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

        // Subcase 1 (Exact Codex P2-3 repro — TS with multiple queued segments):
        // Standalone pre-probe blocked in HTTP -> shared tap delivers valid TS playlist + TS10 + TS11
        // -> user calls prepareStop() cancelling HTTP -> NO second HTTP request is made, .ts IS created
        // with TS10|TS11|, and stopRecording() returns Saved(isPartial = false, warning = null)!
        run {
            val hub = HlsStreamTapHub()
            val factory = InMemoryHlsDataSourceFactory(
                mapOf(
                    "$baseUrl/variant_ts.m3u8" to variantTs.toByteArray(),
                    "$baseUrl/seg10.ts" to "TS10|".toByteArray(),
                    "$baseUrl/seg11.ts" to "TS11|".toByteArray()
                )
            )
            val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                    return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
                }
            }

            val httpRequests = AtomicInteger(0)
            val standaloneArrived = CountDownLatch(1)
            val createdFile = AtomicReference<File?>()
            val createdMime = AtomicReference<String?>()
            val recorder = LiveStreamRecorder(
                callFactory = cancellableBlockingCallFactory { req, cancelledLatch ->
                    httpRequests.incrementAndGet()
                    standaloneArrived.countDown()
                    assertTrue("Expected prepareStop() to cancel HTTP probe", cancelledLatch.await(5, TimeUnit.SECONDS))
                    throw IOException("Canceled")
                },
                sinkFactory = createTrackedSinkFactory("p23_s1", createdFile, createdMime),
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/variant_ts.m3u8")
            recorder.startRecording(room, stream)

            assertTrue("Recorder MUST enter standalone pre-probe", standaloneArrived.await(5, TimeUnit.SECONDS))
            // Deliver valid TS playlist + TWO media segments into initialTapQueue while HTTP is blocked
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/variant_ts.m3u8")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/seg10.ts")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/seg11.ts")

            val sessionId = recorder.prepareStop()
            val saved = recorder.stopRecording(sessionId)

            assertEquals("Recorder MUST NOT issue any second HTTP request after stop", 1, httpRequests.get())
            assertNotNull("stopRecording() MUST return non-null Saved item for already-queued TS media", saved)
            assertTrue("Output file MUST be .ts, got ${saved!!.fileName}", saved.fileName.endsWith(".ts"))
            assertEquals("video/mp2t", createdMime.get())
            assertNotNull("Output file MUST exist", createdFile.get())
            assertEquals("All queued TS segments MUST be written intact", "TS10|TS11|", createdFile.get()!!.readText())
            assertFalse("Clean stop-drained TS recording MUST have isPartial = false", saved.isPartial)
            assertNull("Clean stop-drained TS recording MUST have null warning", saved.warning)
        }

        // Subcase 2 (P2-3 fMP4 variant):
        // Standalone pre-probe blocked in HTTP -> shared tap delivers fMP4 playlist + init20 + seg20 + seg21
        // -> prepareStop() cancels HTTP -> .mp4 IS created with FMP4_INIT|FMP4_20|FMP4_21|, isPartial = false, warning = null!
        run {
            val hub = HlsStreamTapHub()
            val factory = InMemoryHlsDataSourceFactory(
                mapOf(
                    "$baseUrl/variant_fmp4.m3u8" to variantFmp4.toByteArray(),
                    "$baseUrl/init20.mp4" to "FMP4_INIT|".toByteArray(),
                    "$baseUrl/seg20.m4s" to "FMP4_20|".toByteArray(),
                    "$baseUrl/seg21.m4s" to "FMP4_21|".toByteArray()
                )
            )
            val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                    return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
                }
            }

            val httpRequests = AtomicInteger(0)
            val standaloneArrived = CountDownLatch(1)
            val createdFile = AtomicReference<File?>()
            val createdMime = AtomicReference<String?>()
            val recorder = LiveStreamRecorder(
                callFactory = cancellableBlockingCallFactory { req, cancelledLatch ->
                    httpRequests.incrementAndGet()
                    standaloneArrived.countDown()
                    assertTrue(cancelledLatch.await(5, TimeUnit.SECONDS))
                    throw IOException("Canceled")
                },
                sinkFactory = createTrackedSinkFactory("p23_s2", createdFile, createdMime),
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/variant_fmp4.m3u8")
            recorder.startRecording(room, stream)

            assertTrue(standaloneArrived.await(5, TimeUnit.SECONDS))
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/variant_fmp4.m3u8")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/init20.mp4")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/seg20.m4s")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/seg21.m4s")

            val saved = recorder.stopRecording(recorder.prepareStop())

            assertEquals(1, httpRequests.get())
            assertNotNull("stopRecording() MUST return non-null Saved .mp4 item", saved)
            assertTrue("Output file MUST be .mp4, got ${saved!!.fileName}", saved.fileName.endsWith(".mp4"))
            assertEquals("video/mp4", createdMime.get())
            assertEquals("FMP4_INIT|FMP4_20|FMP4_21|", createdFile.get()!!.readText())
            assertFalse(saved.isPartial)
            assertNull(saved.warning)
        }

        // Subcase 3 (Combined P2-3 + P1-1):
        // Standalone pre-probe blocked in HTTP -> shared tap delivers Scope A fMP4 (init20 + seg20)
        // AND Scope B TS (seg10) -> prepareStop() cancels HTTP -> .mp4 MUST save ONLY Scope A fMP4,
        // reject Scope B TS, and return Saved(isPartial = true, warning != null)!
        run {
            val hub = HlsStreamTapHub()
            val factory = InMemoryHlsDataSourceFactory(
                mapOf(
                    "$baseUrl/variant_fmp4.m3u8" to variantFmp4.toByteArray(),
                    "$baseUrl/init20.mp4" to "FMP4_INIT|".toByteArray(),
                    "$baseUrl/seg20.m4s" to "FMP4_20|".toByteArray(),
                    "$baseUrl/variant_ts.m3u8" to variantTs.toByteArray(),
                    "$baseUrl/seg10.ts" to "TS10|".toByteArray()
                )
            )
            val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                    return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
                }
            }

            val httpRequests = AtomicInteger(0)
            val standaloneArrived = CountDownLatch(1)
            val createdFile = AtomicReference<File?>()
            val createdMime = AtomicReference<String?>()
            val recorder = LiveStreamRecorder(
                callFactory = cancellableBlockingCallFactory { req, cancelledLatch ->
                    httpRequests.incrementAndGet()
                    standaloneArrived.countDown()
                    assertTrue(cancelledLatch.await(5, TimeUnit.SECONDS))
                    throw IOException("Canceled")
                },
                sinkFactory = createTrackedSinkFactory("p23_s3", createdFile, createdMime),
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/variant_fmp4.m3u8")
            recorder.startRecording(room, stream)

            assertTrue(standaloneArrived.await(5, TimeUnit.SECONDS))
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/variant_fmp4.m3u8")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/init20.mp4")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/seg20.m4s")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/variant_ts.m3u8")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/seg10.ts")

            val saved = recorder.stopRecording(recorder.prepareStop())

            assertEquals(1, httpRequests.get())
            assertNotNull(saved)
            assertTrue(saved!!.fileName.endsWith(".mp4"))
            assertEquals("FMP4_INIT|FMP4_20|", createdFile.get()!!.readText())
            assertFalse(createdFile.get()!!.readText().contains("TS10"))
            assertTrue("Incompatible Scope B TS during stop-drain MUST set isPartial = true", saved.isPartial)
            assertNotNull(saved.warning)
        }

        // Subcase 4a (Empty control — nothing queued before prepareStop() during pre-probe):
        // NO empty file created, stopRecording() returns null, state == Idle!
        run {
            val hub = HlsStreamTapHub()
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                    return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
                }
            }

            val httpRequests = AtomicInteger(0)
            val standaloneArrived = CountDownLatch(1)
            val createdFile = AtomicReference<File?>()
            val createdMime = AtomicReference<String?>()
            val recorder = LiveStreamRecorder(
                callFactory = cancellableBlockingCallFactory { req, cancelledLatch ->
                    httpRequests.incrementAndGet()
                    standaloneArrived.countDown()
                    assertTrue(cancelledLatch.await(5, TimeUnit.SECONDS))
                    throw IOException("Canceled")
                },
                sinkFactory = createTrackedSinkFactory("p23_s4a", createdFile, createdMime),
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/variant_ts.m3u8")
            recorder.startRecording(room, stream)

            assertTrue(standaloneArrived.await(5, TimeUnit.SECONDS))
            val saved = recorder.stopRecording(recorder.prepareStop())

            assertEquals(1, httpRequests.get())
            assertNull("NO output sink/file should be created when nothing was queued before stop", createdFile.get())
            assertNull("stopRecording() MUST return null when no media was queued", saved)
            assertEquals(RecordingState.Idle, recorder.state.value)
        }

        // Subcase 4b (Format-only control — ONLY PlaylistFormatResolved queued, zero media segments):
        // NO empty file created, stopRecording() returns null, state == Idle!
        run {
            val hub = HlsStreamTapHub()
            val factory = InMemoryHlsDataSourceFactory(
                mapOf("$baseUrl/variant_ts.m3u8" to variantTs.toByteArray())
            )
            val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                    return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
                }
            }

            val httpRequests = AtomicInteger(0)
            val standaloneArrived = CountDownLatch(1)
            val createdFile = AtomicReference<File?>()
            val createdMime = AtomicReference<String?>()
            val recorder = LiveStreamRecorder(
                callFactory = cancellableBlockingCallFactory { req, cancelledLatch ->
                    httpRequests.incrementAndGet()
                    standaloneArrived.countDown()
                    assertTrue(cancelledLatch.await(5, TimeUnit.SECONDS))
                    throw IOException("Canceled")
                },
                sinkFactory = createTrackedSinkFactory("p23_s4b", createdFile, createdMime),
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/variant_ts.m3u8")
            recorder.startRecording(room, stream)

            assertTrue(standaloneArrived.await(5, TimeUnit.SECONDS))
            // Deliver ONLY playlist format hint, ZERO media segments
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/variant_ts.m3u8")

            val saved = recorder.stopRecording(recorder.prepareStop())

            assertEquals(1, httpRequests.get())
            assertNull("NO output sink/file should be created for format-only event without media", createdFile.get())
            assertNull("stopRecording() MUST return null for format-only stop", saved)
            assertEquals(RecordingState.Idle, recorder.state.value)
        }
    }

    @Test
    fun `Round25 Finding1_2_6 P1-1 out-of-order onInitSegment callbacks never overwrite fresh init in recorder cache`() {
        val baseUrl = "https://cdn-r25-rec-p11.example.com/live"
        val playlistUrl = "$baseUrl/index.m3u8"
        val initUrl = "$baseUrl/init.mp4"
        val seg41Url = "$baseUrl/seg41.m4s"
        val playlist1 = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:2.0,
            seg40.m4s
        """.trimIndent()
        val playlist2 = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:2.0,
            seg41.m4s
        """.trimIndent()

        // Subcase 1 (Exact Codex P1-1 Hub pre-dispatch latch repro end-to-end with LiveStreamRecorder):
        run {
            val hub = HlsStreamTapHub()
            var activePlaylist = playlist1
            var initPayload = "OLD_INIT|"
            val oldPausedBeforeDispatch = CountDownLatch(1)
            val releaseOldDispatch = CountDownLatch(1)
            hub.beforeInitCallbackDispatchForTest = { _, commitVersion ->
                if (commitVersion == 1L) {
                    oldPausedBeforeDispatch.countDown()
                    assertTrue(releaseOldDispatch.await(5, TimeUnit.SECONDS))
                }
            }
            val factory = DataSource.Factory {
                object : DataSource, ResolvedUrlProvider {
                    private var resUrl: String = ""
                    private var data: ByteArray = ByteArray(0)
                    private var pos: Int = 0
                    override val resolvedUrl: String get() = resUrl
                    override fun addTransferListener(transferListener: TransferListener) = Unit
                    override fun getUri(): Uri? = null
                    override fun open(dataSpec: DataSpec): Long {
                        val reqUrl = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                        resUrl = reqUrl
                        pos = 0
                        data = when (reqUrl) {
                            playlistUrl -> activePlaylist.toByteArray()
                            initUrl -> initPayload.toByteArray()
                            seg41Url -> "SEG41".toByteArray()
                            else -> throw IOException("404: $reqUrl")
                        }
                        return data.size.toLong()
                    }
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        val rem = data.size - pos
                        if (rem <= 0) return C.RESULT_END_OF_INPUT
                        val n = minOf(length, rem)
                        System.arraycopy(data, pos, buffer, offset, n)
                        pos += n
                        return n
                    }
                    override fun close() {
                        data = ByteArray(0)
                        pos = 0
                    }
                }
            }
            val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                    return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
                }
            }
            var outFile: File? = null
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
                sinkFactory = createTempSinkFactory { outFile = it },
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream(playlistUrl)
            recorder.startRecording(room, stream)
            awaitCondition(timeoutMs = 2_000L) { hub.activeListener != null }

            simulatePlayerReadToEof(tee.createDataSource(), playlistUrl)
            val oldThread = Thread {
                simulatePlayerReadToEof(tee.createDataSource(), initUrl)
            }
            oldThread.start()
            assertTrue(oldPausedBeforeDispatch.await(3, TimeUnit.SECONDS))

            activePlaylist = playlist2
            initPayload = "FRESH_INIT|"
            simulatePlayerReadToEof(tee.createDataSource(), playlistUrl)
            simulatePlayerReadToEof(tee.createDataSource(), initUrl)

            releaseOldDispatch.countDown()
            oldThread.join(3_000L)
            assertFalse(oldThread.isAlive)

            simulatePlayerReadToEof(tee.createDataSource(), seg41Url)
            val expected = "FRESH_INIT|SEG41"
            awaitCondition(timeoutMs = 3_000L) {
                outFile != null && recorder.activeBytesWritten >= expected.length.toLong()
            }
            val saved = recorder.stopRecording(recorder.prepareStop())
            assertNotNull(saved)
            assertTrue(saved!!.fileName.endsWith(".mp4"))
            assertEquals("Final .mp4 MUST use FRESH_INIT, never stale OLD_INIT", expected, outFile!!.readText())
            assertFalse(saved.isPartial)
            assertNull(saved.warning)
        }

        // Subcase 2 (Post-Hub wrapper-listener latch pausing OLD_INIT right before HlsTapEventQueue):
        // Verifies HlsTapEventQueue + HlsSegmentTracker reject stale OLD_INIT even after Hub already invoked listener!
        run {
            val hub = HlsStreamTapHub()
            var activePlaylist = playlist1
            var initPayload = "OLD_INIT|"
            val oldEnteredWrapper = CountDownLatch(1)
            val releaseOldWrapper = CountDownLatch(1)
            val freshEnqueued = CountDownLatch(1)
            val factory = DataSource.Factory {
                object : DataSource, ResolvedUrlProvider {
                    private var resUrl: String = ""
                    private var data: ByteArray = ByteArray(0)
                    private var pos: Int = 0
                    override val resolvedUrl: String get() = resUrl
                    override fun addTransferListener(transferListener: TransferListener) = Unit
                    override fun getUri(): Uri? = null
                    override fun open(dataSpec: DataSpec): Long {
                        val reqUrl = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                        resUrl = reqUrl
                        pos = 0
                        data = when (reqUrl) {
                            playlistUrl -> activePlaylist.toByteArray()
                            initUrl -> initPayload.toByteArray()
                            seg41Url -> "SEG41".toByteArray()
                            else -> throw IOException("404: $reqUrl")
                        }
                        return data.size.toLong()
                    }
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        val rem = data.size - pos
                        if (rem <= 0) return C.RESULT_END_OF_INPUT
                        val n = minOf(length, rem)
                        System.arraycopy(data, pos, buffer, offset, n)
                        pos += n
                        return n
                    }
                    override fun close() {
                        data = ByteArray(0)
                        pos = 0
                    }
                }
            }
            val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    val wrapped = object : HlsStreamTapListener by listener {
                        override fun onInitSegment(
                            sourceGeneration: Long,
                            cacheKey: String,
                            url: String,
                            byteRange: HlsTapByteRange?,
                            bytes: ByteArray,
                            sourceScopeRevision: Long,
                            initCommitVersion: Long
                        ) {
                            if (String(bytes) == "OLD_INIT|") {
                                oldEnteredWrapper.countDown()
                                assertTrue(releaseOldWrapper.await(5, TimeUnit.SECONDS))
                                listener.onInitSegment(
                                    sourceGeneration,
                                    cacheKey,
                                    url,
                                    byteRange,
                                    bytes,
                                    sourceScopeRevision,
                                    initCommitVersion
                                )
                            } else {
                                listener.onInitSegment(
                                    sourceGeneration,
                                    cacheKey,
                                    url,
                                    byteRange,
                                    bytes,
                                    sourceScopeRevision,
                                    initCommitVersion
                                )
                                freshEnqueued.countDown()
                            }
                        }
                    }
                    val boot = hub.attachListener(wrapped, fallbackSourceGeneration = 1L)
                    return HlsTapAttachment(SimpleSubscription { hub.detachListener(wrapped) }, boot)
                }
            }
            var outFile: File? = null
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
                sinkFactory = createTempSinkFactory { outFile = it },
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream(playlistUrl)
            recorder.startRecording(room, stream)
            awaitCondition(timeoutMs = 2_000L) { hub.activeListener != null }

            simulatePlayerReadToEof(tee.createDataSource(), playlistUrl)
            val oldThread = Thread {
                simulatePlayerReadToEof(tee.createDataSource(), initUrl)
            }
            oldThread.start()
            assertTrue(oldEnteredWrapper.await(3, TimeUnit.SECONDS))

            activePlaylist = playlist2
            initPayload = "FRESH_INIT|"
            simulatePlayerReadToEof(tee.createDataSource(), playlistUrl)
            simulatePlayerReadToEof(tee.createDataSource(), initUrl)
            assertTrue(freshEnqueued.await(3, TimeUnit.SECONDS))

            releaseOldWrapper.countDown()
            oldThread.join(3_000L)
            assertFalse(oldThread.isAlive)

            simulatePlayerReadToEof(tee.createDataSource(), seg41Url)
            val expected = "FRESH_INIT|SEG41"
            awaitCondition(timeoutMs = 3_000L) {
                outFile != null && recorder.activeBytesWritten >= expected.length.toLong()
            }
            val saved = recorder.stopRecording(recorder.prepareStop())
            assertNotNull(saved)
            assertTrue(saved!!.fileName.endsWith(".mp4"))
            assertEquals("HlsTapEventQueue + Tracker MUST keep FRESH_INIT when OLD_INIT arrives out-of-order", expected, outFile!!.readText())
            assertFalse(saved.isPartial)
            assertNull(saved.warning)
        }
    }

    @Test
    fun `Round25 Finding1_2_6 P2-4 standalone TS recording writes compatible TS prefix in hybrid TS-to-fMP4 playlist and skips incompatible fMP4 suffix`() {
        val baseUrl = "https://cdn-r25-p24.example.com/live"
        val playlist1Ts = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:60
            #EXTINF:1.0,
            seg60.ts
        """.trimIndent()
        val playlist2Hybrid = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:61
            #EXTINF:1.0,
            seg61.ts
            #EXT-X-DISCONTINUITY
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:1.0,
            seg62.m4s
            #EXT-X-ENDLIST
        """.trimIndent()

        // Subcase 1 (Exact Codex P2-4 repro):
        run {
            val pollCount = AtomicInteger(0)
            val ts61Downloads = AtomicInteger(0)
            val fmp4Downloads = AtomicInteger(0)
            var outFile: File? = null
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req ->
                    when (req.url.toString()) {
                        "$baseUrl/media.m3u8" -> {
                            val n = pollCount.incrementAndGet()
                            textResponse(req, if (n == 1) playlist1Ts else playlist2Hybrid)
                        }
                        "$baseUrl/seg60.ts" -> binaryResponse(req, "TS60|".toByteArray())
                        "$baseUrl/seg61.ts" -> {
                            ts61Downloads.incrementAndGet()
                            binaryResponse(req, "TS61|".toByteArray())
                        }
                        "$baseUrl/init.mp4", "$baseUrl/seg62.m4s" -> {
                            fmp4Downloads.incrementAndGet()
                            binaryResponse(req, "BAD_FMP4|".toByteArray())
                        }
                        else -> errorResponse(req, 404)
                    }
                },
                sinkFactory = createTempSinkFactory { outFile = it },
                tapProvider = null
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/media.m3u8")
            recorder.startRecording(room, stream)
            awaitFinished(recorder, timeoutMs = 5_000L)

            val savedState = recorder.state.value as? RecordingState.Saved
            assertNotNull("Expected RecordingState.Saved, got ${recorder.state.value}", savedState)
            assertTrue("Expected .ts output file", savedState!!.item.fileName.endsWith(".ts"))
            assertEquals("Compatible TS61 prefix MUST be downloaded exactly once", 1, ts61Downloads.get())
            assertEquals("Incompatible init.mp4 and seg62.m4s MUST have 0 downloads", 0, fmp4Downloads.get())
            assertEquals("TS60|TS61|", outFile!!.readText())
            assertTrue("Skipped fMP4 suffix MUST report isPartial = true", savedState.isPartial)
            assertNotNull("Skipped fMP4 suffix MUST report non-null warning", savedState.warning)
        }

        // Subcase 2 (Multi-poll live hybrid followed by pure incompatible poll -> no busy spin, clean end):
        run {
            val pollCount = AtomicInteger(0)
            val fmp4Downloads = AtomicInteger(0)
            val playlist2HybridLive = playlist2Hybrid.replace("#EXT-X-ENDLIST", "").trim()
            val playlist3PureFmp4 = """
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-TARGETDURATION:1
                #EXT-X-MEDIA-SEQUENCE:62
                #EXT-X-MAP:URI="init.mp4"
                #EXTINF:1.0,
                seg62.m4s
                #EXTINF:1.0,
                seg63.m4s
                #EXT-X-ENDLIST
            """.trimIndent()
            var outFile: File? = null
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req ->
                    when (req.url.toString()) {
                        "$baseUrl/media_live.m3u8" -> {
                            when (pollCount.incrementAndGet()) {
                                1 -> textResponse(req, playlist1Ts)
                                2 -> textResponse(req, playlist2HybridLive)
                                else -> textResponse(req, playlist3PureFmp4)
                            }
                        }
                        "$baseUrl/seg60.ts" -> binaryResponse(req, "TS60|".toByteArray())
                        "$baseUrl/seg61.ts" -> binaryResponse(req, "TS61|".toByteArray())
                        "$baseUrl/init.mp4", "$baseUrl/seg62.m4s", "$baseUrl/seg63.m4s" -> {
                            fmp4Downloads.incrementAndGet()
                            binaryResponse(req, "BAD_FMP4|".toByteArray())
                        }
                        else -> errorResponse(req, 404)
                    }
                },
                sinkFactory = createTempSinkFactory { outFile = it },
                tapProvider = null
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/media_live.m3u8")
            recorder.startRecording(room, stream)
            awaitFinished(recorder, timeoutMs = 5_000L)

            val savedState = recorder.state.value as? RecordingState.Saved
            assertNotNull(savedState)
            assertEquals(0, fmp4Downloads.get())
            assertEquals("TS60|TS61|", outFile!!.readText())
            assertTrue(savedState!!.isPartial)
            assertNotNull(savedState.warning)
        }
    }

    @Test
    fun `Round25 Finding1_2_6 P2-5 MPEG-TS with EXT-X-MAP PAT-PMT init section records cleanly into TS while rejecting real fMP4`() {
        val baseUrl = "https://cdn-r25-p25.example.com/live"

        fun makeTsPacket188(tag: Byte): ByteArray = ByteArray(188) { idx ->
            if (idx == 0) 0x47.toByte() else tag
        }

        fun makeIsoBmffFtypInit(): ByteArray {
            // 24-byte 'ftyp' box: [00 00 00 18]['ftyp']['isom'][00 00 02 00]['isom']['iso6']
            return byteArrayOf(
                0x00, 0x00, 0x00, 0x18,
                'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
                'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
                0x00, 0x00, 0x02, 0x00,
                'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
                'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), '6'.code.toByte()
            )
        }

        // Subcase 1 (Exact Codex P2-5 repro with .ts EXT-X-MAP URL):
        run {
            val pollCount = AtomicInteger(0)
            val patPmtDownloads = AtomicInteger(0)
            val playlist1Ts = """
                #EXTM3U
                #EXT-X-VERSION:3
                #EXT-X-TARGETDURATION:1
                #EXT-X-MEDIA-SEQUENCE:60
                #EXTINF:1.0,
                seg60.ts
            """.trimIndent()
            val playlist2TsWithMap = """
                #EXTM3U
                #EXT-X-VERSION:5
                #EXT-X-TARGETDURATION:1
                #EXT-X-MEDIA-SEQUENCE:61
                #EXT-X-MAP:URI="pat_pmt.ts"
                #EXTINF:1.0,
                seg61.ts
                #EXTINF:1.0,
                seg62.ts
                #EXT-X-ENDLIST
            """.trimIndent()

            var outFile: File? = null
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req ->
                    when (req.url.toString()) {
                        "$baseUrl/ts_map.m3u8" -> {
                            val n = pollCount.incrementAndGet()
                            textResponse(req, if (n == 1) playlist1Ts else playlist2TsWithMap)
                        }
                        "$baseUrl/seg60.ts" -> binaryResponse(req, "TS60|".toByteArray())
                        "$baseUrl/pat_pmt.ts" -> {
                            patPmtDownloads.incrementAndGet()
                            binaryResponse(req, "PAT_PMT|".toByteArray())
                        }
                        "$baseUrl/seg61.ts" -> binaryResponse(req, "TS61|".toByteArray())
                        "$baseUrl/seg62.ts" -> binaryResponse(req, "TS62|".toByteArray())
                        else -> errorResponse(req, 404)
                    }
                },
                sinkFactory = createTempSinkFactory { outFile = it },
                tapProvider = null
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/ts_map.m3u8")
            recorder.startRecording(room, stream)
            awaitFinished(recorder, timeoutMs = 5_000L)

            val savedState = recorder.state.value as? RecordingState.Saved
            assertNotNull("Expected RecordingState.Saved, got ${recorder.state.value}", savedState)
            assertTrue("Expected .ts output file", savedState!!.item.fileName.endsWith(".ts"))
            assertEquals("TS PAT/PMT init MUST be fetched once", 1, patPmtDownloads.get())
            assertEquals("TS60|PAT_PMT|TS61|TS62|", outFile!!.readText())
            assertFalse("TS with #EXT-X-MAP MUST finish cleanly with isPartial = false", savedState.isPartial)
            assertNull("TS with #EXT-X-MAP MUST have null warning", savedState.warning)
        }

        // Subcase 2 (Opaque URLs with real 188-byte 0x47 MPEG-TS PAT/PMT packet):
        run {
            val pollCount = AtomicInteger(0)
            val ts60Bytes = makeTsPacket188(0x10)
            val patPmt188 = makeTsPacket188(0x20)
            val ts61Bytes = makeTsPacket188(0x30) + makeTsPacket188(0x31)
            val ts62Bytes = makeTsPacket188(0x40)
            val playlist1Ts = """
                #EXTM3U
                #EXT-X-VERSION:3
                #EXT-X-TARGETDURATION:1
                #EXT-X-MEDIA-SEQUENCE:60
                #EXTINF:1.0,
                chunk60
            """.trimIndent()
            val playlist2OpaqueTsMap = """
                #EXTM3U
                #EXT-X-VERSION:5
                #EXT-X-TARGETDURATION:1
                #EXT-X-MEDIA-SEQUENCE:61
                #EXT-X-MAP:URI="init_opaque"
                #EXTINF:1.0,
                chunk61
                #EXTINF:1.0,
                chunk62
                #EXT-X-ENDLIST
            """.trimIndent()

            var outFile: File? = null
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req ->
                    when (req.url.toString()) {
                        "$baseUrl/ts_opaque_map.m3u8" -> {
                            val n = pollCount.incrementAndGet()
                            textResponse(req, if (n == 1) playlist1Ts else playlist2OpaqueTsMap)
                        }
                        "$baseUrl/chunk60" -> binaryResponse(req, ts60Bytes)
                        "$baseUrl/init_opaque" -> binaryResponse(req, patPmt188)
                        "$baseUrl/chunk61" -> binaryResponse(req, ts61Bytes)
                        "$baseUrl/chunk62" -> binaryResponse(req, ts62Bytes)
                        else -> errorResponse(req, 404)
                    }
                },
                sinkFactory = createTempSinkFactory { outFile = it },
                tapProvider = null
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/ts_opaque_map.m3u8")
            recorder.startRecording(room, stream)
            awaitFinished(recorder, timeoutMs = 5_000L)

            val savedState = recorder.state.value as? RecordingState.Saved
            assertNotNull(savedState)
            assertTrue(savedState!!.item.fileName.endsWith(".ts"))
            assertArrayEquals(
                "Opaque 188B 0x47 TS PAT/PMT init and segments MUST be written intact into .ts",
                ts60Bytes + patPmt188 + ts61Bytes + ts62Bytes,
                outFile!!.readBytes()
            )
            assertFalse(savedState.isPartial)
            assertNull(savedState.warning)
        }

        // Subcase 3 (Negative control: opaque EXT-X-MAP returning real ISO BMFF ftyp bytes into .ts MUST be rejected):
        run {
            val pollCount = AtomicInteger(0)
            val initProbes = AtomicInteger(0)
            val mediaDownloads = AtomicInteger(0)
            val ts60Bytes = makeTsPacket188(0x10)
            val ftypInitBytes = makeIsoBmffFtypInit()
            val playlist1Ts = """
                #EXTM3U
                #EXT-X-VERSION:3
                #EXT-X-TARGETDURATION:1
                #EXT-X-MEDIA-SEQUENCE:60
                #EXTINF:1.0,
                chunk60
            """.trimIndent()
            val playlist2OpaqueFmp4 = """
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-TARGETDURATION:1
                #EXT-X-MEDIA-SEQUENCE:61
                #EXT-X-MAP:URI="init_fmp4_opaque"
                #EXTINF:1.0,
                chunk61_fmp4
                #EXTINF:1.0,
                chunk62_fmp4
                #EXT-X-ENDLIST
            """.trimIndent()

            var outFile: File? = null
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req ->
                    when (req.url.toString()) {
                        "$baseUrl/ts_to_opaque_fmp4.m3u8" -> {
                            val n = pollCount.incrementAndGet()
                            textResponse(req, if (n == 1) playlist1Ts else playlist2OpaqueFmp4)
                        }
                        "$baseUrl/chunk60" -> binaryResponse(req, ts60Bytes)
                        "$baseUrl/init_fmp4_opaque" -> {
                            initProbes.incrementAndGet()
                            binaryResponse(req, ftypInitBytes)
                        }
                        "$baseUrl/chunk61_fmp4", "$baseUrl/chunk62_fmp4" -> {
                            mediaDownloads.incrementAndGet()
                            binaryResponse(req, "BAD_MOOF".toByteArray())
                        }
                        else -> errorResponse(req, 404)
                    }
                },
                sinkFactory = createTempSinkFactory { outFile = it },
                tapProvider = null
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/ts_to_opaque_fmp4.m3u8")
            recorder.startRecording(room, stream)
            awaitFinished(recorder, timeoutMs = 5_000L)

            val savedState = recorder.state.value as? RecordingState.Saved
            assertNotNull(savedState)
            assertTrue(savedState!!.item.fileName.endsWith(".ts"))
            assertEquals("Opaque fMP4 init MUST be probed at most once across segments", 1, initProbes.get())
            assertEquals("Media segments for rejected opaque fMP4 init MUST NEVER be downloaded", 0, mediaDownloads.get())
            assertArrayEquals("Real fMP4 ftyp bytes MUST NEVER be written into .ts", ts60Bytes, outFile!!.readBytes())
            assertTrue("Rejected opaque fMP4 into .ts MUST set isPartial = true", savedState.isPartial)
            assertNotNull("Rejected opaque fMP4 into .ts MUST report warning", savedState.warning)
        }

        // Subcase 4 (Shared tap path: .ts recording receives TS PAT/PMT #EXT-X-MAP + seg61.ts):
        run {
            val hub = HlsStreamTapHub()
            val playlist1Ts = """
                #EXTM3U
                #EXT-X-VERSION:3
                #EXT-X-TARGETDURATION:1
                #EXT-X-MEDIA-SEQUENCE:60
                #EXTINF:1.0,
                seg60.ts
            """.trimIndent()
            val playlist2TsWithMap = """
                #EXTM3U
                #EXT-X-VERSION:5
                #EXT-X-TARGETDURATION:1
                #EXT-X-MEDIA-SEQUENCE:61
                #EXT-X-MAP:URI="pat_pmt.ts"
                #EXTINF:1.0,
                seg61.ts
            """.trimIndent()
            var activePlaylist = playlist1Ts
            val factory = DataSource.Factory {
                object : DataSource, ResolvedUrlProvider {
                    private var resUrl: String = ""
                    private var data: ByteArray = ByteArray(0)
                    private var pos: Int = 0
                    override val resolvedUrl: String get() = resUrl
                    override fun addTransferListener(transferListener: TransferListener) = Unit
                    override fun getUri(): Uri? = null
                    override fun open(dataSpec: DataSpec): Long {
                        val reqUrl = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                        resUrl = reqUrl
                        pos = 0
                        data = when (reqUrl) {
                            "$baseUrl/tap_ts_map.m3u8" -> activePlaylist.toByteArray()
                            "$baseUrl/seg60.ts" -> "TS60|".toByteArray()
                            "$baseUrl/pat_pmt.ts" -> "PAT_PMT|".toByteArray()
                            "$baseUrl/seg61.ts" -> "TS61|".toByteArray()
                            else -> throw IOException("404: $reqUrl")
                        }
                        return data.size.toLong()
                    }
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        val rem = data.size - pos
                        if (rem <= 0) return C.RESULT_END_OF_INPUT
                        val n = minOf(length, rem)
                        System.arraycopy(data, pos, buffer, offset, n)
                        pos += n
                        return n
                    }
                    override fun close() {
                        data = ByteArray(0)
                        pos = 0
                    }
                }
            }
            val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                    return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
                }
            }
            var outFile: File? = null
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
                sinkFactory = createTempSinkFactory { outFile = it },
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/tap_ts_map.m3u8")
            recorder.startRecording(room, stream)
            awaitCondition(timeoutMs = 2_000L) { hub.activeListener != null }

            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/tap_ts_map.m3u8")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/seg60.ts")
            activePlaylist = playlist2TsWithMap
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/tap_ts_map.m3u8")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/pat_pmt.ts")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/seg61.ts")

            val expected = "TS60|PAT_PMT|TS61|"
            awaitCondition(timeoutMs = 3_000L) {
                outFile != null && recorder.activeBytesWritten >= expected.length.toLong()
            }
            val saved = recorder.stopRecording(recorder.prepareStop())
            assertNotNull(saved)
            assertTrue(saved!!.fileName.endsWith(".ts"))
            assertEquals(expected, outFile!!.readText())
            assertFalse(saved.isPartial)
            assertNull(saved.warning)
        }
    }

    @Test
    fun `Round25 Finding1_2_6 P2-6 stop drain rescues media queued before its init within same scope while enforcing scope isolation and zero post-stop fetch`() {
        val baseUrl = "https://cdn-r25-p26.example.com/live"

        fun createTrackedSinkFactory(
            prefix: String,
            createdFile: AtomicReference<File?>,
            createdMime: AtomicReference<String?>
        ): RecordingOutputSinkFactory = RecordingOutputSinkFactory { fileName, mimeType ->
            val file = File(tempFolder.root, "${prefix}_$fileName")
            createdFile.set(file)
            createdMime.set(mimeType)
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

        // Subcase 1 (Exact Codex P2-6 repro — pre-probe blocked, queue receives [SEG20, INIT, SEG21] -> prepareStop()):
        run {
            val listenerRef = AtomicReference<HlsStreamTapListener?>()
            val scope1 = "gen:1:$baseUrl/v1.m3u8"
            val initKey = HlsStreamTapHub.buildScopedInitMapCacheKey(scope1, 1L, "$baseUrl/init20.mp4")
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    listenerRef.set(listener)
                    val boot = HlsTapBootstrap(
                        sourceGeneration = 1L,
                        playlistKnown = false,
                        usesFmp4InitMap = false,
                        hasIncompatibleExternalAudio = false,
                        initMapCacheKey = null,
                        initMapUrl = null,
                        initMapByteRange = null,
                        initMapBytes = null
                    )
                    return HlsTapAttachment(SimpleSubscription { listenerRef.set(null) }, boot)
                }
            }

            val httpRequests = AtomicInteger(0)
            val standaloneArrived = CountDownLatch(1)
            val createdFile = AtomicReference<File?>()
            val createdMime = AtomicReference<String?>()
            val recorder = LiveStreamRecorder(
                callFactory = cancellableBlockingCallFactory { req, cancelledLatch ->
                    httpRequests.incrementAndGet()
                    standaloneArrived.countDown()
                    assertTrue(cancelledLatch.await(5, TimeUnit.SECONDS))
                    throw IOException("Canceled")
                },
                sinkFactory = createTrackedSinkFactory("r25_p26_s1", createdFile, createdMime),
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/v1.m3u8")
            recorder.startRecording(room, stream)

            assertTrue("Recorder MUST enter standalone pre-probe", standaloneArrived.await(5, TimeUnit.SECONDS))
            val listener = listenerRef.get()!!
            // Enqueue [SEG20 (needs INIT), INIT, SEG21] in that exact order!
            listener.onMediaSegment(
                HlsTappedSegment(
                    sourceGeneration = 1L,
                    url = "$baseUrl/seg20.m4s",
                    byteRange = null,
                    sequenceNumber = 20L,
                    partIndex = null,
                    usesFmp4InitMap = true,
                    initMapCacheKey = initKey,
                    initMapUrl = "$baseUrl/init20.mp4",
                    initMapByteRange = null,
                    chunks = listOf("SEG20|".toByteArray()),
                    chunkLengths = intArrayOf("SEG20|".length),
                    totalBytes = "SEG20|".length,
                    sourceScopeKey = scope1,
                    sourceScopeRevision = 1L
                )
            )
            listener.onInitSegment(
                sourceGeneration = 1L,
                cacheKey = initKey,
                url = "$baseUrl/init20.mp4",
                byteRange = null,
                bytes = "INIT|".toByteArray(),
                sourceScopeRevision = 1L,
                initCommitVersion = 1L
            )
            listener.onMediaSegment(
                HlsTappedSegment(
                    sourceGeneration = 1L,
                    url = "$baseUrl/seg21.m4s",
                    byteRange = null,
                    sequenceNumber = 21L,
                    partIndex = null,
                    usesFmp4InitMap = true,
                    initMapCacheKey = initKey,
                    initMapUrl = "$baseUrl/init20.mp4",
                    initMapByteRange = null,
                    chunks = listOf("SEG21|".toByteArray()),
                    chunkLengths = intArrayOf("SEG21|".length),
                    totalBytes = "SEG21|".length,
                    sourceScopeKey = scope1,
                    sourceScopeRevision = 1L
                )
            )

            val saved = recorder.stopRecording(recorder.prepareStop())
            assertEquals("MUST perform zero extra HTTP requests after stop", 1, httpRequests.get())
            assertNotNull("stopRecording() MUST return Saved item", saved)
            assertTrue(saved!!.fileName.endsWith(".mp4"))
            assertEquals("video/mp4", createdMime.get())
            assertEquals(
                "SEG20 queued before its same-scope INIT MUST be rescued intact during stop drain",
                "INIT|SEG20|SEG21|",
                createdFile.get()!!.readText()
            )
            assertFalse("Cleanly rescued [SEG20, INIT, SEG21] MUST have isPartial = false", saved.isPartial)
            assertNull("Cleanly rescued [SEG20, INIT, SEG21] MUST have null warning", saved.warning)
        }

        // Subcase 2 (Scope-isolation control during pre-probe stop):
        // [SEG20(scope 1, sharedKey), SourceScopeChanged(scope 2), INIT(scope 2, sharedKey), SEG21(scope 2, sharedKey)]
        // -> Scope 2's INIT MUST NEVER be applied to Scope 1's SEG20!
        run {
            val listenerRef = AtomicReference<HlsStreamTapListener?>()
            val scope1 = "gen:1:$baseUrl/v1.m3u8"
            val scope2 = "gen:1:$baseUrl/v2.m3u8"
            val sharedInitKey = "$baseUrl/init_shared.mp4"
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    listenerRef.set(listener)
                    val boot = HlsTapBootstrap(
                        sourceGeneration = 1L,
                        playlistKnown = false,
                        usesFmp4InitMap = false,
                        hasIncompatibleExternalAudio = false,
                        initMapCacheKey = null,
                        initMapUrl = null,
                        initMapByteRange = null,
                        initMapBytes = null
                    )
                    return HlsTapAttachment(SimpleSubscription { listenerRef.set(null) }, boot)
                }
            }

            val httpRequests = AtomicInteger(0)
            val standaloneArrived = CountDownLatch(1)
            val createdFile = AtomicReference<File?>()
            val createdMime = AtomicReference<String?>()
            val recorder = LiveStreamRecorder(
                callFactory = cancellableBlockingCallFactory { req, cancelledLatch ->
                    httpRequests.incrementAndGet()
                    standaloneArrived.countDown()
                    assertTrue(cancelledLatch.await(5, TimeUnit.SECONDS))
                    throw IOException("Canceled")
                },
                sinkFactory = createTrackedSinkFactory("r25_p26_s2", createdFile, createdMime),
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/v1.m3u8")
            recorder.startRecording(room, stream)

            assertTrue(standaloneArrived.await(5, TimeUnit.SECONDS))
            val listener = listenerRef.get()!!
            listener.onMediaSegment(
                HlsTappedSegment(
                    sourceGeneration = 1L,
                    url = "$baseUrl/seg20_s1.m4s",
                    byteRange = null,
                    sequenceNumber = 20L,
                    partIndex = null,
                    usesFmp4InitMap = true,
                    initMapCacheKey = sharedInitKey,
                    initMapUrl = "$baseUrl/init_shared.mp4",
                    initMapByteRange = null,
                    chunks = listOf("SEG20_S1|".toByteArray()),
                    chunkLengths = intArrayOf("SEG20_S1|".length),
                    totalBytes = "SEG20_S1|".length,
                    sourceScopeKey = scope1,
                    sourceScopeRevision = 1L
                )
            )
            listener.onSourceScopeChanged(1L, scope2, 2L)
            listener.onInitSegment(
                sourceGeneration = 1L,
                cacheKey = sharedInitKey,
                url = "$baseUrl/init_shared.mp4",
                byteRange = null,
                bytes = "INIT_S2|".toByteArray(),
                sourceScopeRevision = 2L,
                initCommitVersion = 2L
            )
            listener.onMediaSegment(
                HlsTappedSegment(
                    sourceGeneration = 1L,
                    url = "$baseUrl/seg21_s2.m4s",
                    byteRange = null,
                    sequenceNumber = 21L,
                    partIndex = null,
                    usesFmp4InitMap = true,
                    initMapCacheKey = sharedInitKey,
                    initMapUrl = "$baseUrl/init_shared.mp4",
                    initMapByteRange = null,
                    chunks = listOf("SEG21_S2|".toByteArray()),
                    chunkLengths = intArrayOf("SEG21_S2|".length),
                    totalBytes = "SEG21_S2|".length,
                    sourceScopeKey = scope2,
                    sourceScopeRevision = 2L
                )
            )

            val saved = recorder.stopRecording(recorder.prepareStop())
            assertEquals(1, httpRequests.get())
            assertNotNull(saved)
            assertEquals(
                "Scope 2 INIT MUST NEVER be applied to Scope 1 SEG20",
                "INIT_S2|SEG21_S2|",
                createdFile.get()!!.readText()
            )
            assertFalse(createdFile.get()!!.readText().contains("SEG20_S1"))
            assertTrue("Missing Scope 1 init MUST set isPartial = true", saved!!.isPartial)
            assertNotNull(saved.warning)
        }

        // Subcase 3 (Genuinely missing init control during pre-probe stop):
        // [SEG20, SEG21] with NO init -> 0 extra network fetches, missing-init gap recorded, sink discarded!
        run {
            val listenerRef = AtomicReference<HlsStreamTapListener?>()
            val scope1 = "gen:1:$baseUrl/v1.m3u8"
            val initKey = HlsStreamTapHub.buildScopedInitMapCacheKey(scope1, 1L, "$baseUrl/init_missing.mp4")
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    listenerRef.set(listener)
                    val boot = HlsTapBootstrap(
                        sourceGeneration = 1L,
                        playlistKnown = false,
                        usesFmp4InitMap = false,
                        hasIncompatibleExternalAudio = false,
                        initMapCacheKey = null,
                        initMapUrl = null,
                        initMapByteRange = null,
                        initMapBytes = null
                    )
                    return HlsTapAttachment(SimpleSubscription { listenerRef.set(null) }, boot)
                }
            }

            val httpRequests = AtomicInteger(0)
            val standaloneArrived = CountDownLatch(1)
            val createdFile = AtomicReference<File?>()
            val createdMime = AtomicReference<String?>()
            val recorder = LiveStreamRecorder(
                callFactory = cancellableBlockingCallFactory { req, cancelledLatch ->
                    httpRequests.incrementAndGet()
                    standaloneArrived.countDown()
                    assertTrue(cancelledLatch.await(5, TimeUnit.SECONDS))
                    throw IOException("Canceled")
                },
                sinkFactory = createTrackedSinkFactory("r25_p26_s3", createdFile, createdMime),
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/v1.m3u8")
            recorder.startRecording(room, stream)

            assertTrue(standaloneArrived.await(5, TimeUnit.SECONDS))
            val listener = listenerRef.get()!!
            listener.onMediaSegment(
                HlsTappedSegment(
                    sourceGeneration = 1L,
                    url = "$baseUrl/seg20.m4s",
                    byteRange = null,
                    sequenceNumber = 20L,
                    partIndex = null,
                    usesFmp4InitMap = true,
                    initMapCacheKey = initKey,
                    initMapUrl = "$baseUrl/init_missing.mp4",
                    initMapByteRange = null,
                    chunks = listOf("SEG20|".toByteArray()),
                    chunkLengths = intArrayOf("SEG20|".length),
                    totalBytes = "SEG20|".length,
                    sourceScopeKey = scope1,
                    sourceScopeRevision = 1L
                )
            )
            listener.onMediaSegment(
                HlsTappedSegment(
                    sourceGeneration = 1L,
                    url = "$baseUrl/seg21.m4s",
                    byteRange = null,
                    sequenceNumber = 21L,
                    partIndex = null,
                    usesFmp4InitMap = true,
                    initMapCacheKey = initKey,
                    initMapUrl = "$baseUrl/init_missing.mp4",
                    initMapByteRange = null,
                    chunks = listOf("SEG21|".toByteArray()),
                    chunkLengths = intArrayOf("SEG21|".length),
                    totalBytes = "SEG21|".length,
                    sourceScopeKey = scope1,
                    sourceScopeRevision = 1L
                )
            )

            val saved = recorder.stopRecording(recorder.prepareStop())
            assertEquals("Zero extra HTTP fetches allowed after stop when init is missing", 1, httpRequests.get())
            assertNull("No Saved item when all segments lack init", saved)
            assertTrue(
                "Missing init MUST report RecordingState.Failed, got ${recorder.state.value}",
                recorder.state.value is RecordingState.Failed
            )
            assertFalse("Discarded sink file MUST NOT remain on disk", createdFile.get()?.exists() == true)
        }

        // Subcase 4 (Mid-recording final stop drain with [SEG21, INIT2, SEG22] queued right before stop):
        run {
            val listenerRef = AtomicReference<HlsStreamTapListener?>()
            val scope1 = "gen:1:$baseUrl/v1.m3u8"
            val scope2 = "gen:1:$baseUrl/v2.m3u8"
            val init1Key = HlsStreamTapHub.buildScopedInitMapCacheKey(scope1, 1L, "$baseUrl/init1.mp4")
            val init2Key = HlsStreamTapHub.buildScopedInitMapCacheKey(scope2, 2L, "$baseUrl/init2.mp4")
            val httpRequests = AtomicInteger(0)
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    listenerRef.set(listener)
                    val boot = HlsTapBootstrap(
                        sourceGeneration = 1L,
                        playlistKnown = true,
                        usesFmp4InitMap = true,
                        hasIncompatibleExternalAudio = false,
                        initMapCacheKey = init1Key,
                        initMapUrl = "$baseUrl/init1.mp4",
                        initMapByteRange = null,
                        initMapBytes = "INIT1|".toByteArray(),
                        sourceScopeKey = scope1,
                        sourceScopeRevision = 1L,
                        initMapCommitVersion = 1L
                    )
                    // During close() (called on stop right before markClosed()), enqueue Scope 2's
                    // [SourceScopeChanged, SEG21, INIT2, SEG22] deterministically before queue seals!
                    val sub = SimpleSubscription {
                        val active = listenerRef.getAndSet(null) ?: return@SimpleSubscription
                        active.onSourceScopeChanged(1L, scope2, 2L)
                        active.onMediaSegment(
                            HlsTappedSegment(
                                sourceGeneration = 1L,
                                url = "$baseUrl/seg21.m4s",
                                byteRange = null,
                                sequenceNumber = 21L,
                                partIndex = null,
                                usesFmp4InitMap = true,
                                initMapCacheKey = init2Key,
                                initMapUrl = "$baseUrl/init2.mp4",
                                initMapByteRange = null,
                                chunks = listOf("SEG21|".toByteArray()),
                                chunkLengths = intArrayOf("SEG21|".length),
                                totalBytes = "SEG21|".length,
                                sourceScopeKey = scope2,
                                sourceScopeRevision = 2L
                            )
                        )
                        active.onInitSegment(
                            sourceGeneration = 1L,
                            cacheKey = init2Key,
                            url = "$baseUrl/init2.mp4",
                            byteRange = null,
                            bytes = "INIT2|".toByteArray(),
                            sourceScopeRevision = 2L,
                            initCommitVersion = 2L
                        )
                        active.onMediaSegment(
                            HlsTappedSegment(
                                sourceGeneration = 1L,
                                url = "$baseUrl/seg22.m4s",
                                byteRange = null,
                                sequenceNumber = 22L,
                                partIndex = null,
                                usesFmp4InitMap = true,
                                initMapCacheKey = init2Key,
                                initMapUrl = "$baseUrl/init2.mp4",
                                initMapByteRange = null,
                                chunks = listOf("SEG22|".toByteArray()),
                                chunkLengths = intArrayOf("SEG22|".length),
                                totalBytes = "SEG22|".length,
                                sourceScopeKey = scope2,
                                sourceScopeRevision = 2L
                            )
                        )
                    }
                    return HlsTapAttachment(sub, boot)
                }
            }
            var outFile: File? = null
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req ->
                    httpRequests.incrementAndGet()
                    errorResponse(req, 500)
                },
                sinkFactory = createTempSinkFactory { outFile = it },
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/v1.m3u8")
            recorder.startRecording(room, stream)
            awaitCondition(timeoutMs = 2_000L) { listenerRef.get() != null }
            val listener = listenerRef.get()!!
            listener.onMediaSegment(
                HlsTappedSegment(
                    sourceGeneration = 1L,
                    url = "$baseUrl/seg20.m4s",
                    byteRange = null,
                    sequenceNumber = 20L,
                    partIndex = null,
                    usesFmp4InitMap = true,
                    initMapCacheKey = init1Key,
                    initMapUrl = "$baseUrl/init1.mp4",
                    initMapByteRange = null,
                    chunks = listOf("SEG20|".toByteArray()),
                    chunkLengths = intArrayOf("SEG20|".length),
                    totalBytes = "SEG20|".length,
                    sourceScopeKey = scope1,
                    sourceScopeRevision = 1L
                )
            )
            awaitCondition(timeoutMs = 2_000L) {
                recorder.activeBytesWritten >= "INIT1|SEG20|".length.toLong()
            }

            val saved = recorder.stopRecording(recorder.prepareStop())
            assertEquals("Mid-recording final stop drain MUST make 0 network fetches", 0, httpRequests.get())
            assertNotNull(saved)
            assertEquals(
                "Mid-recording final stop drain MUST rescue SEG21 queued before INIT2",
                "INIT1|SEG20|INIT2|SEG21|SEG22|",
                outFile!!.readText()
            )
            assertFalse(saved!!.isPartial)
            assertNull(saved.warning)
        }
    }

    @Test
    fun `Round26 Finding1_2_6 P1-1 version map eviction across 70 distinct init keys never lets delayed OLD_INIT overwrite or poison recorder`() {
        val baseUrl = "https://cdn-r26-rec-p11.example.com/live"
        val playlistUrl = "$baseUrl/index.m3u8"
        val initKUrl = "$baseUrl/init_k.mp4"
        val seg40Url = "$baseUrl/seg40.m4s"
        val seg41Url = "$baseUrl/seg41.m4s"
        val seg42Url = "$baseUrl/seg42.m4s"

        fun playlistFor(initName: String, segName: String, seq: Int): String = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:$seq
            #EXT-X-MAP:URI="$initName"
            #EXTINF:2.0,
            $segName
        """.trimIndent()

        // Exact Codex P1-1 repro end-to-end with LiveStreamRecorder:
        // 1. OLD_INIT(K, v=1) passes Hub pre-dispatch check and pauses in listener wrapper.
        // 2. FRESH_INIT(K, v=2) commits & enqueues first.
        // 3. 70 distinct init keys (v=3..72) on the same scope evict K from BOTH HlsTapEventQueue (64)
        //    AND HlsSegmentTracker (32)!
        // 4. Delayed OLD_INIT(K, v=1) resumes and SEG41 arrives -> OLD_INIT MUST NEVER be written!
        // 5. Genuinely newer NEW_INIT(K, v=73) + SEG42 arrives -> MUST be accepted and written cleanly!
        run {
            val hub = HlsStreamTapHub()
            var activePlaylist = playlistFor("init_k.mp4", "seg40.m4s", 40)
            var initKPayload = "OLD_INIT|"
            val oldEnteredWrapper = CountDownLatch(1)
            val releaseOldWrapper = CountDownLatch(1)
            val otherInitsEnqueued = AtomicInteger(0)
            val factory = DataSource.Factory {
                object : DataSource, ResolvedUrlProvider {
                    private var resUrl: String = ""
                    private var data: ByteArray = ByteArray(0)
                    private var pos: Int = 0
                    override val resolvedUrl: String get() = resUrl
                    override fun addTransferListener(transferListener: TransferListener) = Unit
                    override fun getUri(): Uri? = null
                    override fun open(dataSpec: DataSpec): Long {
                        val reqUrl = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                        resUrl = reqUrl
                        pos = 0
                        data = when {
                            reqUrl == playlistUrl -> activePlaylist.toByteArray()
                            reqUrl == initKUrl -> initKPayload.toByteArray()
                            reqUrl.startsWith("$baseUrl/init_evict_") -> "EVICT_INIT|".toByteArray()
                            reqUrl == seg40Url -> "SEG40|".toByteArray()
                            reqUrl == seg41Url -> "SEG41|".toByteArray()
                            reqUrl == seg42Url -> "SEG42|".toByteArray()
                            else -> throw IOException("404: $reqUrl")
                        }
                        return data.size.toLong()
                    }
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        val rem = data.size - pos
                        if (rem <= 0) return C.RESULT_END_OF_INPUT
                        val n = minOf(length, rem)
                        System.arraycopy(data, pos, buffer, offset, n)
                        pos += n
                        return n
                    }
                    override fun close() {
                        data = ByteArray(0)
                        pos = 0
                    }
                }
            }
            val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    val wrapped = object : HlsStreamTapListener by listener {
                        override fun onInitSegment(
                            sourceGeneration: Long,
                            cacheKey: String,
                            url: String,
                            byteRange: HlsTapByteRange?,
                            bytes: ByteArray,
                            sourceScopeRevision: Long,
                            initCommitVersion: Long
                        ) {
                            if (String(bytes) == "OLD_INIT|") {
                                oldEnteredWrapper.countDown()
                                assertTrue(releaseOldWrapper.await(5, TimeUnit.SECONDS))
                                listener.onInitSegment(
                                    sourceGeneration,
                                    cacheKey,
                                    url,
                                    byteRange,
                                    bytes,
                                    sourceScopeRevision,
                                    initCommitVersion
                                )
                            } else {
                                listener.onInitSegment(
                                    sourceGeneration,
                                    cacheKey,
                                    url,
                                    byteRange,
                                    bytes,
                                    sourceScopeRevision,
                                    initCommitVersion
                                )
                                if (url.contains("init_evict_")) {
                                    otherInitsEnqueued.incrementAndGet()
                                }
                            }
                        }
                    }
                    val boot = hub.attachListener(wrapped, fallbackSourceGeneration = 1L)
                    return HlsTapAttachment(SimpleSubscription { hub.detachListener(wrapped) }, boot)
                }
            }
            var outFile: File? = null
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
                sinkFactory = createTempSinkFactory { outFile = it },
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream(playlistUrl)
            recorder.startRecording(room, stream)
            awaitCondition(timeoutMs = 2_000L) { hub.activeListener != null }

            // 1. Pause OLD_INIT(K, v=1) after Hub's pre-dispatch check
            simulatePlayerReadToEof(tee.createDataSource(), playlistUrl)
            val oldThread = Thread { simulatePlayerReadToEof(tee.createDataSource(), initKUrl) }
            oldThread.start()
            assertTrue(oldEnteredWrapper.await(3, TimeUnit.SECONDS))

            // 2. Enqueue FRESH_INIT(K, v=2) on same scope
            activePlaylist = playlistFor("init_k.mp4", "seg41.m4s", 41)
            initKPayload = "FRESH_INIT|"
            simulatePlayerReadToEof(tee.createDataSource(), playlistUrl)
            simulatePlayerReadToEof(tee.createDataSource(), initKUrl)

            // 3. Send 70 distinct init keys on the SAME scope evicting K from Queue (64) & Tracker (32)
            for (i in 1..70) {
                val evictInit = "init_evict_$i.mp4"
                activePlaylist = playlistFor(evictInit, "seg_evict_$i.m4s", 100 + i)
                simulatePlayerReadToEof(tee.createDataSource(), playlistUrl)
                simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/$evictInit")
            }
            assertEquals(70, otherInitsEnqueued.get())

            // Restore playlist referencing K + seg41 (without re-downloading K) and release delayed OLD_INIT(v=1)
            activePlaylist = playlistFor("init_k.mp4", "seg41.m4s", 200)
            simulatePlayerReadToEof(tee.createDataSource(), playlistUrl)
            releaseOldWrapper.countDown()
            oldThread.join(3_000L)
            assertFalse(oldThread.isAlive)

            // Deliver SEG41 needing K -> OLD_INIT MUST NOT be cached or written!
            simulatePlayerReadToEof(tee.createDataSource(), seg41Url)

            // Now deliver genuinely newer NEW_INIT(K, v=73 > maxEvicted) + SEG42 -> MUST succeed!
            activePlaylist = playlistFor("init_k.mp4", "seg42.m4s", 201)
            initKPayload = "NEW_INIT|"
            simulatePlayerReadToEof(tee.createDataSource(), playlistUrl)
            simulatePlayerReadToEof(tee.createDataSource(), initKUrl)
            simulatePlayerReadToEof(tee.createDataSource(), seg42Url)

            val expected = "NEW_INIT|SEG42|"
            awaitCondition(timeoutMs = 3_000L) {
                outFile != null && recorder.activeBytesWritten >= expected.length.toLong()
            }
            val saved = recorder.stopRecording(recorder.prepareStop())
            assertNotNull(saved)
            assertTrue(saved!!.fileName.endsWith(".mp4"))
            val text = outFile!!.readText()
            assertFalse("Delayed OLD_INIT MUST NEVER be written after 70-key eviction, got=$text", text.contains("OLD_INIT"))
            assertEquals("Only genuinely newer NEW_INIT|SEG42| should be written", expected, text)
            assertTrue("Missing init for SEG41 MUST be reported as isPartial = true", saved.isPartial)
            assertNotNull("Missing init for SEG41 MUST carry warning", saved.warning)
        }
    }

    @Test
    fun `Round26 Finding1_2_6 P1-2 conflict revocation blocks paused pre-dispatch, post-Hub wrapper, and already-cached OLD_INIT when clean playlist restores key without redownload`() {
        val baseUrl = "https://cdn-r26-rec-p12.example.com/live"
        val playlistUrl = "$baseUrl/index.m3u8"
        val initKUrl = "$baseUrl/init_k.mp4"
        val seg40Url = "$baseUrl/seg40.m4s"
        val seg41Url = "$baseUrl/seg41.m4s"
        val seg42Url = "$baseUrl/seg42.m4s"

        val playlist1InitK = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-MAP:URI="init_k.mp4"
            #EXTINF:2.0,
            seg40.m4s
        """.trimIndent()
        val playlist2ConflictK = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-MAP:URI="init_k.mp4"
            #EXTINF:2.0,
            init_k.mp4
        """.trimIndent()
        val playlist3RestoreK = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-MAP:URI="init_k.mp4"
            #EXTINF:2.0,
            seg41.m4s
        """.trimIndent()
        val playlist4NextSeg = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:42
            #EXT-X-MAP:URI="init_k.mp4"
            #EXTINF:2.0,
            seg42.m4s
        """.trimIndent()

        // Subcase 1 (Exact Codex P1-2 repro: Hub commits OLD_INIT(K, v=1) and pauses before dispatch):
        run {
            val hub = HlsStreamTapHub()
            var activePlaylist = playlist1InitK
            var initPayload = "OLD_INIT|"
            val oldPaused = CountDownLatch(1)
            val releaseOld = CountDownLatch(1)
            hub.beforeInitCallbackDispatchForTest = { _, commitVersion ->
                if (commitVersion == 1L) {
                    oldPaused.countDown()
                    assertTrue(releaseOld.await(5, TimeUnit.SECONDS))
                }
            }
            val factory = DataSource.Factory {
                object : DataSource, ResolvedUrlProvider {
                    private var resUrl: String = ""
                    private var data: ByteArray = ByteArray(0)
                    private var pos: Int = 0
                    override val resolvedUrl: String get() = resUrl
                    override fun addTransferListener(transferListener: TransferListener) = Unit
                    override fun getUri(): Uri? = null
                    override fun open(dataSpec: DataSpec): Long {
                        val reqUrl = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                        resUrl = reqUrl
                        pos = 0
                        data = when (reqUrl) {
                            playlistUrl -> activePlaylist.toByteArray()
                            initKUrl -> initPayload.toByteArray()
                            seg41Url -> "SEG41|".toByteArray()
                            seg42Url -> "SEG42|".toByteArray()
                            else -> throw IOException("404: $reqUrl")
                        }
                        return data.size.toLong()
                    }
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        val rem = data.size - pos
                        if (rem <= 0) return C.RESULT_END_OF_INPUT
                        val n = minOf(length, rem)
                        System.arraycopy(data, pos, buffer, offset, n)
                        pos += n
                        return n
                    }
                    override fun close() {
                        data = ByteArray(0)
                        pos = 0
                    }
                }
            }
            val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                    return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
                }
            }
            var outFile: File? = null
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
                sinkFactory = createTempSinkFactory { outFile = it },
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream(playlistUrl)
            recorder.startRecording(room, stream)
            awaitCondition(timeoutMs = 2_000L) { hub.activeListener != null }

            // 1. OLD_INIT(K, v=1) commits and pauses before dispatch
            simulatePlayerReadToEof(tee.createDataSource(), playlistUrl)
            val oldThread = Thread { simulatePlayerReadToEof(tee.createDataSource(), initKUrl) }
            oldThread.start()
            assertTrue(oldPaused.await(3, TimeUnit.SECONDS))

            // 2. Conflict playlist revokes K; 3. Clean playlist restores K without re-downloading K
            activePlaylist = playlist2ConflictK
            simulatePlayerReadToEof(tee.createDataSource(), playlistUrl)
            activePlaylist = playlist3RestoreK
            simulatePlayerReadToEof(tee.createDataSource(), playlistUrl)

            // 4. Release paused OLD_INIT(K, v=1) and deliver SEG41 -> OLD_INIT MUST NOT be written!
            releaseOld.countDown()
            oldThread.join(3_000L)
            assertFalse(oldThread.isAlive)
            simulatePlayerReadToEof(tee.createDataSource(), seg41Url)

            // 5. Later fresh download of K + SEG42 -> MUST write FRESH_INIT|SEG42| with isPartial = true!
            activePlaylist = playlist4NextSeg
            initPayload = "FRESH_INIT|"
            simulatePlayerReadToEof(tee.createDataSource(), playlistUrl)
            simulatePlayerReadToEof(tee.createDataSource(), initKUrl)
            simulatePlayerReadToEof(tee.createDataSource(), seg42Url)

            val expected = "FRESH_INIT|SEG42|"
            awaitCondition(timeoutMs = 3_000L) {
                outFile != null && recorder.activeBytesWritten >= expected.length.toLong()
            }
            val saved = recorder.stopRecording(recorder.prepareStop())
            assertNotNull(saved)
            assertEquals("Revoked OLD_INIT MUST NEVER be written; only FRESH_INIT|SEG42|", expected, outFile!!.readText())
            assertTrue("Missing init for SEG41 MUST set isPartial = true", saved!!.isPartial)
            assertNotNull(saved.warning)
        }

        // Subcase 2 (Paused INSIDE listener wrapper AFTER Hub pre-dispatch check):
        run {
            val hub = HlsStreamTapHub()
            var activePlaylist = playlist1InitK
            var initPayload = "OLD_INIT|"
            val oldInWrapper = CountDownLatch(1)
            val releaseOldWrapper = CountDownLatch(1)
            val factory = DataSource.Factory {
                object : DataSource, ResolvedUrlProvider {
                    private var resUrl: String = ""
                    private var data: ByteArray = ByteArray(0)
                    private var pos: Int = 0
                    override val resolvedUrl: String get() = resUrl
                    override fun addTransferListener(transferListener: TransferListener) = Unit
                    override fun getUri(): Uri? = null
                    override fun open(dataSpec: DataSpec): Long {
                        val reqUrl = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                        resUrl = reqUrl
                        pos = 0
                        data = when (reqUrl) {
                            playlistUrl -> activePlaylist.toByteArray()
                            initKUrl -> initPayload.toByteArray()
                            seg41Url -> "SEG41|".toByteArray()
                            seg42Url -> "SEG42|".toByteArray()
                            else -> throw IOException("404: $reqUrl")
                        }
                        return data.size.toLong()
                    }
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        val rem = data.size - pos
                        if (rem <= 0) return C.RESULT_END_OF_INPUT
                        val n = minOf(length, rem)
                        System.arraycopy(data, pos, buffer, offset, n)
                        pos += n
                        return n
                    }
                    override fun close() {
                        data = ByteArray(0)
                        pos = 0
                    }
                }
            }
            val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    val wrapped = object : HlsStreamTapListener by listener {
                        override fun onInitSegment(
                            sourceGeneration: Long,
                            cacheKey: String,
                            url: String,
                            byteRange: HlsTapByteRange?,
                            bytes: ByteArray,
                            sourceScopeRevision: Long,
                            initCommitVersion: Long
                        ) {
                            if (String(bytes) == "OLD_INIT|") {
                                oldInWrapper.countDown()
                                assertTrue(releaseOldWrapper.await(5, TimeUnit.SECONDS))
                            }
                            listener.onInitSegment(
                                sourceGeneration,
                                cacheKey,
                                url,
                                byteRange,
                                bytes,
                                sourceScopeRevision,
                                initCommitVersion
                            )
                        }
                    }
                    val boot = hub.attachListener(wrapped, fallbackSourceGeneration = 1L)
                    return HlsTapAttachment(SimpleSubscription { hub.detachListener(wrapped) }, boot)
                }
            }
            var outFile: File? = null
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
                sinkFactory = createTempSinkFactory { outFile = it },
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream(playlistUrl)
            recorder.startRecording(room, stream)
            awaitCondition(timeoutMs = 2_000L) { hub.activeListener != null }

            simulatePlayerReadToEof(tee.createDataSource(), playlistUrl)
            val oldThread = Thread { simulatePlayerReadToEof(tee.createDataSource(), initKUrl) }
            oldThread.start()
            assertTrue(oldInWrapper.await(3, TimeUnit.SECONDS))

            // Conflict revokes K (sending onInitSegmentRevoked into queue!), then clean restores K
            activePlaylist = playlist2ConflictK
            simulatePlayerReadToEof(tee.createDataSource(), playlistUrl)
            activePlaylist = playlist3RestoreK
            simulatePlayerReadToEof(tee.createDataSource(), playlistUrl)

            // Release OLD_INIT(v=1) from wrapper -> Queue & Tracker MUST drop it!
            releaseOldWrapper.countDown()
            oldThread.join(3_000L)
            assertFalse(oldThread.isAlive)
            simulatePlayerReadToEof(tee.createDataSource(), seg41Url)

            // Fresh download succeeds cleanly
            activePlaylist = playlist4NextSeg
            initPayload = "FRESH_INIT|"
            simulatePlayerReadToEof(tee.createDataSource(), playlistUrl)
            simulatePlayerReadToEof(tee.createDataSource(), initKUrl)
            simulatePlayerReadToEof(tee.createDataSource(), seg42Url)

            val expected = "FRESH_INIT|SEG42|"
            awaitCondition(timeoutMs = 3_000L) {
                outFile != null && recorder.activeBytesWritten >= expected.length.toLong()
            }
            val saved = recorder.stopRecording(recorder.prepareStop())
            assertNotNull(saved)
            assertEquals(expected, outFile!!.readText())
            assertTrue(saved!!.isPartial)
            assertNotNull(saved.warning)
        }

        // Subcase 3 (OLD_INIT(K, v=1) ALREADY cached in recorder BEFORE conflict playlist):
        run {
            val hub = HlsStreamTapHub()
            var activePlaylist = playlist1InitK
            var initPayload = "OLD_INIT|"
            val factory = DataSource.Factory {
                object : DataSource, ResolvedUrlProvider {
                    private var resUrl: String = ""
                    private var data: ByteArray = ByteArray(0)
                    private var pos: Int = 0
                    override val resolvedUrl: String get() = resUrl
                    override fun addTransferListener(transferListener: TransferListener) = Unit
                    override fun getUri(): Uri? = null
                    override fun open(dataSpec: DataSpec): Long {
                        val reqUrl = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                        resUrl = reqUrl
                        pos = 0
                        data = when (reqUrl) {
                            playlistUrl -> activePlaylist.toByteArray()
                            initKUrl -> initPayload.toByteArray()
                            seg40Url -> "SEG40|".toByteArray()
                            seg41Url -> "SEG41|".toByteArray()
                            seg42Url -> "SEG42|".toByteArray()
                            else -> throw IOException("404: $reqUrl")
                        }
                        return data.size.toLong()
                    }
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        val rem = data.size - pos
                        if (rem <= 0) return C.RESULT_END_OF_INPUT
                        val n = minOf(length, rem)
                        System.arraycopy(data, pos, buffer, offset, n)
                        pos += n
                        return n
                    }
                    override fun close() {
                        data = ByteArray(0)
                        pos = 0
                    }
                }
            }
            val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                    return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
                }
            }
            var outFile: File? = null
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
                sinkFactory = createTempSinkFactory { outFile = it },
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream(playlistUrl)
            recorder.startRecording(room, stream)
            awaitCondition(timeoutMs = 2_000L) { hub.activeListener != null }

            // 1. OLD_INIT(K, v=1) is fully delivered & cached in recorder BEFORE conflict!
            simulatePlayerReadToEof(tee.createDataSource(), playlistUrl)
            simulatePlayerReadToEof(tee.createDataSource(), initKUrl)
            Thread.sleep(100L)

            // 2. Conflict revokes K -> Tracker MUST evict OLD_INIT(K, v=1)!
            activePlaylist = playlist2ConflictK
            simulatePlayerReadToEof(tee.createDataSource(), playlistUrl)
            activePlaylist = playlist3RestoreK
            simulatePlayerReadToEof(tee.createDataSource(), playlistUrl)

            // 3. SEG41 arrives -> MUST NOT write evicted OLD_INIT|SEG41|!
            simulatePlayerReadToEof(tee.createDataSource(), seg41Url)

            // 4. Fresh download succeeds cleanly
            activePlaylist = playlist4NextSeg
            initPayload = "FRESH_INIT|"
            simulatePlayerReadToEof(tee.createDataSource(), playlistUrl)
            simulatePlayerReadToEof(tee.createDataSource(), initKUrl)
            simulatePlayerReadToEof(tee.createDataSource(), seg42Url)

            val expected = "FRESH_INIT|SEG42|"
            awaitCondition(timeoutMs = 3_000L) {
                outFile != null && recorder.activeBytesWritten >= expected.length.toLong()
            }
            val saved = recorder.stopRecording(recorder.prepareStop())
            assertNotNull(saved)
            assertEquals("Already-cached OLD_INIT MUST be evicted on conflict revocation", expected, outFile!!.readText())
            assertTrue(saved!!.isPartial)
            assertNotNull(saved.warning)
        }
    }

    @Test
    fun `Round26 Finding1_2_6 P1-3 TS init never masks fMP4 moof media across standalone, shared tap, LL-HLS part, and reverse fMP4-init-TS-media paths`() {
        val baseUrl = "https://cdn-r26-p13.example.com/live"

        fun makeTsPacket188(tag: Byte): ByteArray = ByteArray(188) { idx ->
            if (idx == 0) 0x47.toByte() else tag
        }

        fun makeIsoBmffFtyp24(): ByteArray = byteArrayOf(
            0x00, 0x00, 0x00, 0x18,
            'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            0x00, 0x00, 0x02, 0x00,
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), '6'.code.toByte()
        )

        fun makeIsoBmffMoof24(seqTag: Byte = 0x01): ByteArray = byteArrayOf(
            0x00, 0x00, 0x00, 0x18,
            'm'.code.toByte(), 'o'.code.toByte(), 'o'.code.toByte(), 'f'.code.toByte(),
            0x00, 0x00, 0x00, 0x10,
            'm'.code.toByte(), 'f'.code.toByte(), 'h'.code.toByte(), 'd'.code.toByte(),
            0x00, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, seqTag
        )

        // Subcase 1 (Exact Codex P1-3 repro: standalone TS full segment with TS init + 24-byte moof media):
        run {
            val pollCount = AtomicInteger(0)
            val ts60 = makeTsPacket188(0x10)
            val tsInit = makeTsPacket188(0x20)
            val moof24 = makeIsoBmffMoof24(0x61)
            val playlist1Ts = """
                #EXTM3U
                #EXT-X-VERSION:3
                #EXT-X-TARGETDURATION:1
                #EXT-X-MEDIA-SEQUENCE:60
                #EXTINF:1.0,
                chunk60
            """.trimIndent()
            val playlist2Conflict = """
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-TARGETDURATION:1
                #EXT-X-MEDIA-SEQUENCE:61
                #EXT-X-MAP:URI="init_ts_mask"
                #EXTINF:1.0,
                seg_moof_24
                #EXT-X-ENDLIST
            """.trimIndent()
            var outFile: File? = null
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req ->
                    when (req.url.toString()) {
                        "$baseUrl/s1.m3u8" -> textResponse(req, if (pollCount.incrementAndGet() == 1) playlist1Ts else playlist2Conflict)
                        "$baseUrl/chunk60" -> binaryResponse(req, ts60)
                        "$baseUrl/init_ts_mask" -> binaryResponse(req, tsInit)
                        "$baseUrl/seg_moof_24" -> binaryResponse(req, moof24)
                        else -> errorResponse(req, 404)
                    }
                },
                sinkFactory = createTempSinkFactory { outFile = it },
                tapProvider = null
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/s1.m3u8")
            recorder.startRecording(room, stream)
            awaitFinished(recorder, timeoutMs = 5_000L)

            val savedState = recorder.state.value as? RecordingState.Saved
            assertNotNull("Expected RecordingState.Saved, got ${recorder.state.value}", savedState)
            assertTrue(savedState!!.item.fileName.endsWith(".ts"))
            assertArrayEquals(
                "NEITHER tsInit NOR 24-byte moof box may be written into .ts on init/media conflict",
                ts60,
                outFile!!.readBytes()
            )
            assertTrue("Init/media conflict MUST report isPartial = true", savedState.isPartial)
            assertNotNull("Init/media conflict MUST report non-null warning", savedState.warning)
        }

        // Subcase 2 (Standalone LL-HLS #EXT-X-PART with TS init + 24-byte moof part):
        run {
            val pollCount = AtomicInteger(0)
            val ts60 = makeTsPacket188(0x11)
            val tsInit = makeTsPacket188(0x21)
            val moof24 = makeIsoBmffMoof24(0x62)
            val playlist1Ts = """
                #EXTM3U
                #EXT-X-VERSION:3
                #EXT-X-TARGETDURATION:1
                #EXT-X-MEDIA-SEQUENCE:60
                #EXTINF:1.0,
                chunk60
            """.trimIndent()
            val playlist2PartConflict = """
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-TARGETDURATION:1
                #EXT-X-PART-INF:PART-TARGET=0.5
                #EXT-X-MEDIA-SEQUENCE:61
                #EXT-X-MAP:URI="init_ts_part"
                #EXT-X-PART:DURATION=0.5,URI="part_moof_24",INDEPENDENT=YES
                #EXT-X-ENDLIST
            """.trimIndent()
            var outFile: File? = null
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req ->
                    when (req.url.toString()) {
                        "$baseUrl/s2.m3u8" -> textResponse(req, if (pollCount.incrementAndGet() == 1) playlist1Ts else playlist2PartConflict)
                        "$baseUrl/chunk60" -> binaryResponse(req, ts60)
                        "$baseUrl/init_ts_part" -> binaryResponse(req, tsInit)
                        "$baseUrl/part_moof_24" -> binaryResponse(req, moof24)
                        else -> errorResponse(req, 404)
                    }
                },
                sinkFactory = createTempSinkFactory { outFile = it },
                tapProvider = null
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/s2.m3u8")
            recorder.startRecording(room, stream)
            awaitFinished(recorder, timeoutMs = 5_000L)

            val savedState = recorder.state.value as? RecordingState.Saved
            assertNotNull(savedState)
            assertTrue(savedState!!.item.fileName.endsWith(".ts"))
            assertArrayEquals(
                "Standalone LL-HLS part with TS init + moof media MUST write neither init nor part",
                ts60,
                outFile!!.readBytes()
            )
            assertTrue(savedState.isPartial)
            assertNotNull(savedState.warning)
        }

        // Subcase 3 (Shared tap full segment AND shared tap LL-HLS part with TS init + 24-byte moof media):
        run {
            val listenerRef = AtomicReference<HlsStreamTapListener?>()
            val scope1 = "gen:1:$baseUrl/tap_ts.m3u8"
            val tsInitKey = HlsStreamTapHub.buildScopedInitMapCacheKey(scope1, 1L, "$baseUrl/init_ts_tap")
            val ts60 = makeTsPacket188(0x12)
            val tsInit = makeTsPacket188(0x22)
            val moof24Full = makeIsoBmffMoof24(0x63)
            val moof24Part = makeIsoBmffMoof24(0x64)
            val ts63 = makeTsPacket188(0x13)
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    listenerRef.set(listener)
                    val boot = HlsTapBootstrap(
                        sourceGeneration = 1L,
                        playlistKnown = true,
                        usesFmp4InitMap = false,
                        hasIncompatibleExternalAudio = false,
                        initMapCacheKey = null,
                        initMapUrl = null,
                        initMapByteRange = null,
                        initMapBytes = null,
                        sourceScopeKey = scope1,
                        sourceScopeRevision = 1L
                    )
                    return HlsTapAttachment(SimpleSubscription { listenerRef.set(null) }, boot)
                }
            }
            var outFile: File? = null
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
                sinkFactory = createTempSinkFactory { outFile = it },
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/tap_ts.m3u8")
            recorder.startRecording(room, stream)
            awaitCondition(timeoutMs = 2_000L) { listenerRef.get() != null }
            val listener = listenerRef.get()!!

            listener.onMediaSegment(
                HlsTappedSegment(
                    sourceGeneration = 1L,
                    url = "$baseUrl/chunk60",
                    byteRange = null,
                    sequenceNumber = 60L,
                    partIndex = null,
                    usesFmp4InitMap = false,
                    initMapCacheKey = null,
                    initMapUrl = null,
                    initMapByteRange = null,
                    chunks = listOf(ts60),
                    chunkLengths = intArrayOf(ts60.size),
                    totalBytes = ts60.size,
                    sourceScopeKey = scope1,
                    sourceScopeRevision = 1L
                )
            )
            awaitCondition(timeoutMs = 2_000L) { recorder.activeBytesWritten >= ts60.size.toLong() }

            // Deliver TS-sniffable init + conflicting 24B moof full segment + conflicting 24B moof LL-HLS part
            listener.onInitSegment(1L, tsInitKey, "$baseUrl/init_ts_tap", null, tsInit, 1L, 1L)
            listener.onMediaSegment(
                HlsTappedSegment(
                    sourceGeneration = 1L,
                    url = "$baseUrl/seg61_moof",
                    byteRange = null,
                    sequenceNumber = 61L,
                    partIndex = null,
                    usesFmp4InitMap = false,
                    initMapCacheKey = tsInitKey,
                    initMapUrl = "$baseUrl/init_ts_tap",
                    initMapByteRange = null,
                    chunks = listOf(moof24Full),
                    chunkLengths = intArrayOf(moof24Full.size),
                    totalBytes = moof24Full.size,
                    sourceScopeKey = scope1,
                    sourceScopeRevision = 1L
                )
            )
            listener.onMediaSegment(
                HlsTappedSegment(
                    sourceGeneration = 1L,
                    url = "$baseUrl/seg62_p0_moof",
                    byteRange = null,
                    sequenceNumber = 62L,
                    partIndex = 0,
                    usesFmp4InitMap = false,
                    initMapCacheKey = tsInitKey,
                    initMapUrl = "$baseUrl/init_ts_tap",
                    initMapByteRange = null,
                    chunks = listOf(moof24Part),
                    chunkLengths = intArrayOf(moof24Part.size),
                    totalBytes = moof24Part.size,
                    durationSec = 0.5,
                    targetDurationSec = 1.0,
                    sourceScopeKey = scope1,
                    sourceScopeRevision = 1L
                )
            )
            // Followed by a valid TS segment without init -> verifies recorder stays healthy!
            listener.onMediaSegment(
                HlsTappedSegment(
                    sourceGeneration = 1L,
                    url = "$baseUrl/chunk63",
                    byteRange = null,
                    sequenceNumber = 63L,
                    partIndex = null,
                    usesFmp4InitMap = false,
                    initMapCacheKey = null,
                    initMapUrl = null,
                    initMapByteRange = null,
                    chunks = listOf(ts63),
                    chunkLengths = intArrayOf(ts63.size),
                    totalBytes = ts63.size,
                    sourceScopeKey = scope1,
                    sourceScopeRevision = 1L
                )
            )
            val expectedBytes = ts60 + ts63
            awaitCondition(timeoutMs = 2_500L) {
                outFile != null && recorder.activeBytesWritten >= expectedBytes.size.toLong()
            }
            val saved = recorder.stopRecording(recorder.prepareStop())
            assertNotNull(saved)
            assertTrue(saved!!.fileName.endsWith(".ts"))
            assertArrayEquals(
                "Shared tap MUST skip conflicting moof full & part segments while keeping valid TS segments",
                expectedBytes,
                outFile!!.readBytes()
            )
            assertTrue(saved.isPartial)
            assertNotNull(saved.warning)
        }

        // Subcase 4 (Reverse control: fMP4 .mp4 recording receives 24-byte ftyp init + 188B TS media):
        run {
            val pollCount = AtomicInteger(0)
            val ftyp1 = makeIsoBmffFtyp24()
            val moof1 = makeIsoBmffMoof24(0x70)
            val ftyp2 = makeIsoBmffFtyp24()
            val badTsMedia = makeTsPacket188(0x71)
            val playlist1Fmp4 = """
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-TARGETDURATION:1
                #EXT-X-MEDIA-SEQUENCE:70
                #EXT-X-MAP:URI="init1.mp4"
                #EXTINF:1.0,
                seg70.m4s
            """.trimIndent()
            val playlist2ReverseConflict = """
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-TARGETDURATION:1
                #EXT-X-MEDIA-SEQUENCE:71
                #EXT-X-MAP:URI="init2_ftyp_opaque"
                #EXTINF:1.0,
                seg71_ts_opaque
                #EXT-X-ENDLIST
            """.trimIndent()
            var outFile: File? = null
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req ->
                    when (req.url.toString()) {
                        "$baseUrl/s4.m3u8" -> textResponse(req, if (pollCount.incrementAndGet() == 1) playlist1Fmp4 else playlist2ReverseConflict)
                        "$baseUrl/init1.mp4" -> binaryResponse(req, ftyp1)
                        "$baseUrl/seg70.m4s" -> binaryResponse(req, moof1)
                        "$baseUrl/init2_ftyp_opaque" -> binaryResponse(req, ftyp2)
                        "$baseUrl/seg71_ts_opaque" -> binaryResponse(req, badTsMedia)
                        else -> errorResponse(req, 404)
                    }
                },
                sinkFactory = createTempSinkFactory { outFile = it },
                tapProvider = null
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/s4.m3u8")
            recorder.startRecording(room, stream)
            awaitFinished(recorder, timeoutMs = 5_000L)

            val savedState = recorder.state.value as? RecordingState.Saved
            assertNotNull(savedState)
            assertTrue(savedState!!.item.fileName.endsWith(".mp4"))
            assertArrayEquals(
                "Reverse conflict (ftyp init + TS media) MUST write neither init2 nor TS media into .mp4",
                ftyp1 + moof1,
                outFile!!.readBytes()
            )
            assertTrue(savedState.isPartial)
            assertNotNull(savedState.warning)
        }
    }

    @Test
    fun `Round26 Finding1_2_6 P2-1 cold-start extension-less EXT-X-MAP probes bytes once and locks TS or fMP4 accurately while rejecting init-media conflicts`() {
        val baseUrl = "https://cdn-r26-p21.example.com/live"

        fun makeTsPacket188(tag: Byte): ByteArray = ByteArray(188) { idx ->
            if (idx == 0) 0x47.toByte() else tag
        }

        fun makeIsoBmffFtyp24(): ByteArray = byteArrayOf(
            0x00, 0x00, 0x00, 0x18,
            'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            0x00, 0x00, 0x02, 0x00,
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), '6'.code.toByte()
        )

        fun makeIsoBmffMoof24(seqTag: Byte = 0x01): ByteArray = byteArrayOf(
            0x00, 0x00, 0x00, 0x18,
            'm'.code.toByte(), 'o'.code.toByte(), 'o'.code.toByte(), 'f'.code.toByte(),
            0x00, 0x00, 0x00, 0x10,
            'm'.code.toByte(), 'f'.code.toByte(), 'h'.code.toByte(), 'd'.code.toByte(),
            0x00, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, seqTag
        )

        // Subcase 1 (Exact Codex P2-1 repro: cold-start standalone extension-less TS + #EXT-X-MAP):
        run {
            val playlistFetches = AtomicInteger(0)
            val initFetches = AtomicInteger(0)
            val seg1Fetches = AtomicInteger(0)
            val seg2Fetches = AtomicInteger(0)
            val patPmt = makeTsPacket188(0x01)
            val seg1Ts = makeTsPacket188(0x02) + makeTsPacket188(0x03)
            val seg2Ts = makeTsPacket188(0x04)
            val coldTsMapPlaylist = """
                #EXTM3U
                #EXT-X-VERSION:5
                #EXT-X-TARGETDURATION:1
                #EXT-X-MEDIA-SEQUENCE:1
                #EXT-X-MAP:URI="/live/init"
                #EXTINF:1.0,
                /live/seg1
                #EXTINF:1.0,
                /live/seg2
                #EXT-X-ENDLIST
            """.trimIndent()
            var outFile: File? = null
            val createdMime = AtomicReference<String?>()
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req ->
                    when (req.url.toString()) {
                        "$baseUrl/cold_ts.m3u8" -> {
                            playlistFetches.incrementAndGet()
                            textResponse(req, coldTsMapPlaylist)
                        }
                        "$baseUrl/init" -> {
                            initFetches.incrementAndGet()
                            binaryResponse(req, patPmt)
                        }
                        "$baseUrl/seg1" -> {
                            seg1Fetches.incrementAndGet()
                            binaryResponse(req, seg1Ts)
                        }
                        "$baseUrl/seg2" -> {
                            seg2Fetches.incrementAndGet()
                            binaryResponse(req, seg2Ts)
                        }
                        else -> errorResponse(req, 404)
                    }
                },
                sinkFactory = RecordingOutputSinkFactory { fileName, mimeType ->
                    createdMime.set(mimeType)
                    val file = File(tempFolder.root, "r26_p21_s1_$fileName")
                    outFile = file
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
                },
                tapProvider = null
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/cold_ts.m3u8")
            recorder.startRecording(room, stream)
            awaitFinished(recorder, timeoutMs = 5_000L)

            val savedState = recorder.state.value as? RecordingState.Saved
            assertNotNull("Cold-start extension-less TS + EXT-X-MAP MUST save, got ${recorder.state.value}", savedState)
            assertTrue("Expected .ts output file, got ${savedState!!.item.fileName}", savedState.item.fileName.endsWith(".ts"))
            assertEquals("video/mp2t", createdMime.get())
            assertArrayEquals(patPmt + seg1Ts + seg2Ts, outFile!!.readBytes())
            assertFalse("Cold-start extension-less TS + EXT-X-MAP MUST have isPartial = false", savedState.isPartial)
            assertNull("Cold-start extension-less TS + EXT-X-MAP MUST have null warning", savedState.warning)
            assertEquals("Playlist MUST be fetched exactly once", 1, playlistFetches.get())
            assertEquals("Probed /init MUST be reused with exactly 1 download", 1, initFetches.get())
            assertEquals("Probed /seg1 MUST be reused with exactly 1 download", 1, seg1Fetches.get())
            assertEquals("/seg2 MUST be downloaded exactly once", 1, seg2Fetches.get())
        }

        // Subcase 2 (Cold-start standalone extension-less fMP4 control with 1x downloads):
        run {
            val initFetches = AtomicInteger(0)
            val seg1Fetches = AtomicInteger(0)
            val ftyp = makeIsoBmffFtyp24()
            val moof = makeIsoBmffMoof24(0x11)
            val coldFmp4Playlist = """
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-TARGETDURATION:1
                #EXT-X-MEDIA-SEQUENCE:1
                #EXT-X-MAP:URI="/live/init_f"
                #EXTINF:1.0,
                /live/seg_f1
                #EXT-X-ENDLIST
            """.trimIndent()
            var outFile: File? = null
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req ->
                    when (req.url.toString()) {
                        "$baseUrl/cold_fmp4.m3u8" -> textResponse(req, coldFmp4Playlist)
                        "$baseUrl/init_f" -> {
                            initFetches.incrementAndGet()
                            binaryResponse(req, ftyp)
                        }
                        "$baseUrl/seg_f1" -> {
                            seg1Fetches.incrementAndGet()
                            binaryResponse(req, moof)
                        }
                        else -> errorResponse(req, 404)
                    }
                },
                sinkFactory = createTempSinkFactory { outFile = it },
                tapProvider = null
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/cold_fmp4.m3u8")
            recorder.startRecording(room, stream)
            awaitFinished(recorder, timeoutMs = 5_000L)

            val savedState = recorder.state.value as? RecordingState.Saved
            assertNotNull(savedState)
            assertTrue(savedState!!.item.fileName.endsWith(".mp4"))
            assertArrayEquals(ftyp + moof, outFile!!.readBytes())
            assertFalse(savedState.isPartial)
            assertNull(savedState.warning)
            assertEquals("Probed fMP4 init MUST be downloaded once", 1, initFetches.get())
            assertEquals("Probed fMP4 seg1 MUST be downloaded once", 1, seg1Fetches.get())
        }

        // Subcase 3a (Cold-start standalone extension-less TS init + 24-byte moof conflict ONLY -> Failed, 0 files):
        run {
            val patPmt = makeTsPacket188(0x21)
            val moof = makeIsoBmffMoof24(0x22)
            val conflictOnlyPlaylist = """
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-TARGETDURATION:1
                #EXT-X-MEDIA-SEQUENCE:1
                #EXT-X-MAP:URI="/live/init_c"
                #EXTINF:1.0,
                /live/seg_c1
                #EXT-X-ENDLIST
            """.trimIndent()
            val sinkCreated = AtomicBoolean(false)
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req ->
                    when (req.url.toString()) {
                        "$baseUrl/cold_conflict.m3u8" -> textResponse(req, conflictOnlyPlaylist)
                        "$baseUrl/init_c" -> binaryResponse(req, patPmt)
                        "$baseUrl/seg_c1" -> binaryResponse(req, moof)
                        else -> errorResponse(req, 404)
                    }
                },
                sinkFactory = createTempSinkFactory { sinkCreated.set(true) },
                tapProvider = null
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/cold_conflict.m3u8")
            recorder.startRecording(room, stream)
            awaitFinished(recorder, timeoutMs = 5_000L)

            assertTrue(
                "Cold-start conflict-only playlist MUST fail cleanly, got ${recorder.state.value}",
                recorder.state.value is RecordingState.Failed
            )
            assertFalse("No output sink may be created when every cold-start segment conflicts", sinkCreated.get())
        }

        // Subcase 3b (Cold-start standalone: seg1 conflicts TS init + moof, seg2 is valid TS -> skips seg1, writes .ts with isPartial=true!):
        run {
            val initFetches = AtomicInteger(0)
            val seg1Fetches = AtomicInteger(0)
            val seg2Fetches = AtomicInteger(0)
            val patPmt = makeTsPacket188(0x31)
            val badMoof = makeIsoBmffMoof24(0x32)
            val goodTs2 = makeTsPacket188(0x33)
            val conflictThenValidPlaylist = """
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-TARGETDURATION:1
                #EXT-X-MEDIA-SEQUENCE:1
                #EXT-X-MAP:URI="/live/init_cv"
                #EXTINF:1.0,
                /live/seg_cv1
                #EXTINF:1.0,
                /live/seg_cv2
                #EXT-X-ENDLIST
            """.trimIndent()
            var outFile: File? = null
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req ->
                    when (req.url.toString()) {
                        "$baseUrl/cold_cv.m3u8" -> textResponse(req, conflictThenValidPlaylist)
                        "$baseUrl/init_cv" -> {
                            initFetches.incrementAndGet()
                            binaryResponse(req, patPmt)
                        }
                        "$baseUrl/seg_cv1" -> {
                            seg1Fetches.incrementAndGet()
                            binaryResponse(req, badMoof)
                        }
                        "$baseUrl/seg_cv2" -> {
                            seg2Fetches.incrementAndGet()
                            binaryResponse(req, goodTs2)
                        }
                        else -> errorResponse(req, 404)
                    }
                },
                sinkFactory = createTempSinkFactory { outFile = it },
                tapProvider = null
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/cold_cv.m3u8")
            recorder.startRecording(room, stream)
            awaitFinished(recorder, timeoutMs = 5_000L)

            val savedState = recorder.state.value as? RecordingState.Saved
            assertNotNull(savedState)
            assertTrue(savedState!!.item.fileName.endsWith(".ts"))
            assertArrayEquals(
                "Conflicted seg1 MUST be skipped while valid TS init + seg2 are written cleanly",
                patPmt + goodTs2,
                outFile!!.readBytes()
            )
            assertTrue(savedState.isPartial)
            assertNotNull(savedState.warning)
            assertEquals(1, initFetches.get())
            assertEquals(1, seg1Fetches.get())
            assertEquals(1, seg2Fetches.get())
        }

        // Subcase 4 (Cold-start shared tap on extension-less TS + #EXT-X-MAP):
        run {
            val hub = HlsStreamTapHub()
            val patPmt = makeTsPacket188(0x41)
            val seg1Ts = makeTsPacket188(0x42)
            val tapAmbiguousPlaylist = """
                #EXTM3U
                #EXT-X-VERSION:5
                #EXT-X-TARGETDURATION:1
                #EXT-X-MEDIA-SEQUENCE:1
                #EXT-X-MAP:URI="/live/tap_init"
                #EXTINF:1.0,
                /live/tap_seg1
            """.trimIndent()
            val factory = DataSource.Factory {
                object : DataSource, ResolvedUrlProvider {
                    private var resUrl: String = ""
                    private var data: ByteArray = ByteArray(0)
                    private var pos: Int = 0
                    override val resolvedUrl: String get() = resUrl
                    override fun addTransferListener(transferListener: TransferListener) = Unit
                    override fun getUri(): Uri? = null
                    override fun open(dataSpec: DataSpec): Long {
                        val reqUrl = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                        resUrl = reqUrl
                        pos = 0
                        data = when (reqUrl) {
                            "$baseUrl/tap_cold.m3u8" -> tapAmbiguousPlaylist.toByteArray()
                            "$baseUrl/tap_init" -> patPmt
                            "$baseUrl/tap_seg1" -> seg1Ts
                            else -> throw IOException("404: $reqUrl")
                        }
                        return data.size.toLong()
                    }
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        val rem = data.size - pos
                        if (rem <= 0) return C.RESULT_END_OF_INPUT
                        val n = minOf(length, rem)
                        System.arraycopy(data, pos, buffer, offset, n)
                        pos += n
                        return n
                    }
                    override fun close() {
                        data = ByteArray(0)
                        pos = 0
                    }
                }
            }
            val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                    return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
                }
            }
            var outFile: File? = null
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
                sinkFactory = createTempSinkFactory { outFile = it },
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/tap_cold.m3u8")
            recorder.startRecording(room, stream)
            awaitCondition(timeoutMs = 2_000L) { hub.activeListener != null }

            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/tap_cold.m3u8")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/tap_init")
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/tap_seg1")

            val expected = patPmt + seg1Ts
            awaitCondition(timeoutMs = 3_000L) {
                outFile != null && recorder.activeBytesWritten >= expected.size.toLong()
            }
            val saved = recorder.stopRecording(recorder.prepareStop())
            assertNotNull(saved)
            assertTrue("Cold-start shared tap TS + EXT-X-MAP MUST save as .ts", saved!!.fileName.endsWith(".ts"))
            assertArrayEquals(expected, outFile!!.readBytes())
            assertFalse(saved.isPartial)
            assertNull(saved.warning)
        }
    }

    @Test
    fun `Round27 Finding1_2_6 P1-1 restored media callback overtaking paused onInitSegmentRevoked never writes revoked OLD_INIT`() {
        val baseUrl = "https://cdn-r27-p11.example.com/live"
        val playlistUrl = "$baseUrl/index.m3u8"
        val keyKUrl = "$baseUrl/k.mp4"

        fun makeIsoBmffFtyp24(brandTail: Byte): ByteArray = byteArrayOf(
            0x00, 0x00, 0x00, 0x18,
            'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            0x00, 0x00, 0x02, 0x00,
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), brandTail
        )

        fun makeIsoBmffMoof24(seqTag: Byte): ByteArray = byteArrayOf(
            0x00, 0x00, 0x00, 0x18,
            'm'.code.toByte(), 'o'.code.toByte(), 'o'.code.toByte(), 'f'.code.toByte(),
            0x00, 0x00, 0x00, 0x10,
            'm'.code.toByte(), 'f'.code.toByte(), 'h'.code.toByte(), 'd'.code.toByte(),
            0x00, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, seqTag
        )

        val oldInitBytes = makeIsoBmffFtyp24('1'.code.toByte())
        val freshInitBytes = makeIsoBmffFtyp24('2'.code.toByte())
        val seg40Bytes = makeIsoBmffMoof24(40)
        val seg41Bytes = makeIsoBmffMoof24(41)
        val seg42Bytes = makeIsoBmffMoof24(42)
        val seg43Bytes = makeIsoBmffMoof24(43)

        val playlist1InitK = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-MAP:URI="k.mp4"
            #EXTINF:2.0,
            seg40.m4s
        """.trimIndent()
        val playlist2ConflictK = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-MAP:URI="k.mp4"
            #EXTINF:2.0,
            k.mp4
        """.trimIndent()
        val playlist3RestoreInitK = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-MAP:URI="k.mp4"
            #EXTINF:2.0,
            seg41.m4s
            #EXTINF:2.0,
            seg42.m4s
            #EXTINF:2.0,
            seg43.m4s
        """.trimIndent()

        // Subcase 1 (Exact Codex P1-1 repro: OLD_INIT cached in Hub & recorder -> conflict pauses revocation ->
        // clean playlist restores K -> SEG41 overtakes paused revocation -> OLD_INIT|SEG41| MUST NEVER be written!):
        run {
            val hub = HlsStreamTapHub()
            var activePlaylist = playlist1InitK
            var activeInitBytes = oldInitBytes
            val revokePaused = CountDownLatch(1)
            val releaseRevoke = CountDownLatch(1)
            hub.beforeInitRevokedCallbackDispatchForTest = { _, _ ->
                revokePaused.countDown()
                assertTrue(releaseRevoke.await(5, TimeUnit.SECONDS))
            }

            val factory = DataSource.Factory {
                object : DataSource, ResolvedUrlProvider {
                    private var resUrl: String = ""
                    private var data: ByteArray = ByteArray(0)
                    private var pos: Int = 0
                    override val resolvedUrl: String get() = resUrl
                    override fun addTransferListener(transferListener: TransferListener) = Unit
                    override fun getUri(): Uri? = null
                    override fun open(dataSpec: DataSpec): Long {
                        val reqUrl = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                        resUrl = reqUrl
                        pos = 0
                        data = when (reqUrl) {
                            playlistUrl -> activePlaylist.toByteArray()
                            keyKUrl -> activeInitBytes
                            "$baseUrl/seg40.m4s" -> seg40Bytes
                            "$baseUrl/seg41.m4s" -> seg41Bytes
                            "$baseUrl/seg42.m4s" -> seg42Bytes
                            "$baseUrl/seg43.m4s" -> seg43Bytes
                            else -> throw IOException("404: $reqUrl")
                        }
                        return data.size.toLong()
                    }
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        val rem = data.size - pos
                        if (rem <= 0) return C.RESULT_END_OF_INPUT
                        val n = minOf(length, rem)
                        System.arraycopy(data, pos, buffer, offset, n)
                        pos += n
                        return n
                    }
                    override fun close() {
                        data = ByteArray(0)
                        pos = 0
                    }
                }
            }
            val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                    return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
                }
            }
            var outFile: File? = null
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
                sinkFactory = createTempSinkFactory { outFile = it },
                tapProvider = provider
            )

            // 1. Pre-cache OLD_INIT(K, v=1) in Hub, then start recording (bootstrap caches OLD_INIT in recorder)
            simulatePlayerReadToEof(tee.createDataSource(), playlistUrl)
            simulatePlayerReadToEof(tee.createDataSource(), keyKUrl)

            val (room, stream) = sampleHlsRoomAndStream(playlistUrl)
            recorder.startRecording(room, stream)
            awaitCondition(timeoutMs = 2_000L) { hub.activeListener != null && outFile != null }

            // 2. Conflict playlist revokes K in hub.lock and PAUSES onInitSegmentRevoked dispatch
            activePlaylist = playlist2ConflictK
            val conflictThread = Thread {
                simulatePlayerReadToEof(tee.createDataSource(), playlistUrl)
            }
            conflictThread.start()
            assertTrue(revokePaused.await(3, TimeUnit.SECONDS))

            // 3. Clean playlist restores K as init-only WITHOUT re-downloading K, then SEG41 arrives BEFORE revocation!
            activePlaylist = playlist3RestoreInitK
            simulatePlayerReadToEof(tee.createDataSource(), playlistUrl)
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/seg41.m4s")

            // Give recorder loop time to consume SEG41; bytesWritten MUST remain 0 (OLD_INIT|SEG41| NEVER written!)
            Thread.sleep(250L)
            assertEquals("Revoked OLD_INIT + SEG41 MUST NEVER be written to disk", 0L, recorder.activeBytesWritten)

            // 4. Release paused revocation, then deliver FRESH_INIT + SEG42
            releaseRevoke.countDown()
            conflictThread.join(3_000L)
            assertFalse(conflictThread.isAlive)

            activeInitBytes = freshInitBytes
            simulatePlayerReadToEof(tee.createDataSource(), keyKUrl)
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/seg42.m4s")

            val expected = freshInitBytes + seg42Bytes
            awaitCondition(timeoutMs = 3_000L) { recorder.activeBytesWritten >= expected.size.toLong() }
            val saved = recorder.stopRecording(recorder.prepareStop())
            assertNotNull(saved)
            assertTrue(saved!!.fileName.endsWith(".mp4"))
            assertArrayEquals(
                "Output MUST contain ONLY FRESH_INIT + SEG42 (ZERO OLD_INIT, ZERO SEG41)",
                expected,
                outFile!!.readBytes()
            )
            assertTrue("Missing-init gap for SEG41 MUST mark recording isPartial = true", saved.isPartial)
            assertNotNull("Missing-init gap for SEG41 MUST preserve warning", saved.warning)
        }

        // Subcase 2 (Already-written OLD_INIT|SEG40| -> conflict pauses revocation -> SEG41 overtakes revocation ->
        // FRESH_INIT + SEG42 commit BEFORE delayed revocation releases -> delayed revocation MUST NOT clobber FRESH_INIT!):
        run {
            val hub = HlsStreamTapHub()
            var activePlaylist = playlist1InitK
            var activeInitBytes = oldInitBytes
            val revokePaused = CountDownLatch(1)
            val releaseRevoke = CountDownLatch(1)
            hub.beforeInitRevokedCallbackDispatchForTest = { _, _ ->
                revokePaused.countDown()
                assertTrue(releaseRevoke.await(5, TimeUnit.SECONDS))
            }

            val factory = DataSource.Factory {
                object : DataSource, ResolvedUrlProvider {
                    private var resUrl: String = ""
                    private var data: ByteArray = ByteArray(0)
                    private var pos: Int = 0
                    override val resolvedUrl: String get() = resUrl
                    override fun addTransferListener(transferListener: TransferListener) = Unit
                    override fun getUri(): Uri? = null
                    override fun open(dataSpec: DataSpec): Long {
                        val reqUrl = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                        resUrl = reqUrl
                        pos = 0
                        data = when (reqUrl) {
                            playlistUrl -> activePlaylist.toByteArray()
                            keyKUrl -> activeInitBytes
                            "$baseUrl/seg40.m4s" -> seg40Bytes
                            "$baseUrl/seg41.m4s" -> seg41Bytes
                            "$baseUrl/seg42.m4s" -> seg42Bytes
                            "$baseUrl/seg43.m4s" -> seg43Bytes
                            else -> throw IOException("404: $reqUrl")
                        }
                        return data.size.toLong()
                    }
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        val rem = data.size - pos
                        if (rem <= 0) return C.RESULT_END_OF_INPUT
                        val n = minOf(length, rem)
                        System.arraycopy(data, pos, buffer, offset, n)
                        pos += n
                        return n
                    }
                    override fun close() {
                        data = ByteArray(0)
                        pos = 0
                    }
                }
            }
            val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                    return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
                }
            }
            var outFile: File? = null
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
                sinkFactory = createTempSinkFactory { outFile = it },
                tapProvider = provider
            )

            simulatePlayerReadToEof(tee.createDataSource(), playlistUrl)
            simulatePlayerReadToEof(tee.createDataSource(), keyKUrl)
            val (room, stream) = sampleHlsRoomAndStream(playlistUrl)
            recorder.startRecording(room, stream)
            awaitCondition(timeoutMs = 2_000L) { hub.activeListener != null && outFile != null }

            // Write OLD_INIT|SEG40| so tracker.writtenInitMapKey == K (v=1)
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/seg40.m4s")
            val afterSeg40 = (oldInitBytes + seg40Bytes).size.toLong()
            awaitCondition(timeoutMs = 2_000L) { recorder.activeBytesWritten >= afterSeg40 }

            // Conflict revokes K & pauses onInitSegmentRevoked
            activePlaylist = playlist2ConflictK
            val conflictThread = Thread {
                simulatePlayerReadToEof(tee.createDataSource(), playlistUrl)
            }
            conflictThread.start()
            assertTrue(revokePaused.await(3, TimeUnit.SECONDS))

            // Clean playlist restores K -> SEG41 arrives BEFORE revocation -> MUST clear writtenInitMapKey and skip SEG41!
            activePlaylist = playlist3RestoreInitK
            simulatePlayerReadToEof(tee.createDataSource(), playlistUrl)
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/seg41.m4s")
            Thread.sleep(250L)
            assertEquals(
                "SEG41 MUST NOT piggyback on revoked writtenInitMapKey(v=1)",
                afterSeg40,
                recorder.activeBytesWritten
            )

            // Deliver FRESH_INIT(v=3) + SEG42 while revocation(v=2) is STILL paused, THEN release revocation(v=2), THEN deliver SEG43!
            activeInitBytes = freshInitBytes
            simulatePlayerReadToEof(tee.createDataSource(), keyKUrl)
            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/seg42.m4s")
            val afterSeg42 = (oldInitBytes + seg40Bytes + freshInitBytes + seg42Bytes).size.toLong()
            awaitCondition(timeoutMs = 2_000L) { recorder.activeBytesWritten >= afterSeg42 }

            releaseRevoke.countDown()
            conflictThread.join(3_000L)
            assertFalse(conflictThread.isAlive)

            simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/seg43.m4s")
            val expected = oldInitBytes + seg40Bytes + freshInitBytes + seg42Bytes + seg43Bytes
            awaitCondition(timeoutMs = 2_500L) { recorder.activeBytesWritten >= expected.size.toLong() }

            val saved = recorder.stopRecording(recorder.prepareStop())
            assertNotNull(saved)
            assertArrayEquals(
                "Expected OLD_INIT|SEG40|FRESH_INIT|SEG42|SEG43| (SEG41 skipped, FRESH_INIT preserved across late revocation)",
                expected,
                outFile!!.readBytes()
            )
            assertTrue(saved!!.isPartial)
            assertNotNull(saved.warning)
        }

        // Subcase 3 (Stop-drain rescue path: OLD_INIT(v=1) + SEG41(minRequired=3) drained on immediate user stop
        // WITHOUT onInitSegmentRevoked arriving -> replayStopDrainedBatch MUST reject OLD_INIT and NOT save corrupt bytes!):
        run {
            val listenerRef = AtomicReference<HlsStreamTapListener?>()
            val scope1 = "gen:1:$playlistUrl"
            val keyK = HlsStreamTapHub.buildScopedInitMapCacheKey(scope1, 1L, keyKUrl)
            val provider = object : LiveStreamTapProvider {
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
                override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                    listenerRef.set(listener)
                    val boot = HlsTapBootstrap(
                        sourceGeneration = 1L,
                        playlistKnown = true,
                        usesFmp4InitMap = true,
                        hasIncompatibleExternalAudio = false,
                        initMapCacheKey = keyK,
                        initMapUrl = keyKUrl,
                        initMapByteRange = null,
                        initMapBytes = oldInitBytes,
                        sourceScopeKey = scope1,
                        sourceScopeRevision = 1L,
                        initMapCommitVersion = 1L
                    )
                    return HlsTapAttachment(SimpleSubscription { listenerRef.set(null) }, boot)
                }
            }
            var outFile: File? = null
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
                sinkFactory = createTempSinkFactory { outFile = it },
                tapProvider = provider
            )
            val (room, stream) = sampleHlsRoomAndStream(playlistUrl)
            recorder.startRecording(room, stream)
            awaitCondition(timeoutMs = 2_000L) { listenerRef.get() != null && outFile != null }
            val listener = listenerRef.get()!!

            // Enqueue SEG41 with minRequiredInitCommitVersion=3 (no onInitSegmentRevoked!) and immediately stop
            listener.onMediaSegment(
                HlsTappedSegment(
                    sourceGeneration = 1L,
                    url = "$baseUrl/seg41.m4s",
                    byteRange = null,
                    sequenceNumber = 41L,
                    partIndex = null,
                    usesFmp4InitMap = true,
                    initMapCacheKey = keyK,
                    initMapUrl = keyKUrl,
                    initMapByteRange = null,
                    chunks = listOf(seg41Bytes),
                    chunkLengths = intArrayOf(seg41Bytes.size),
                    totalBytes = seg41Bytes.size,
                    sourceScopeKey = scope1,
                    sourceScopeRevision = 1L,
                    minRequiredInitCommitVersion = 3L
                )
            )
            val saved = recorder.stopRecording(recorder.prepareStop())
            assertNull("Stop-drain MUST NOT write OLD_INIT|SEG41| or save a poisoned file", saved)
            assertEquals("Zero bytes may be committed when OLD_INIT is rejected on stop-drain", 0L, recorder.activeBytesWritten)
        }
    }

    @Test
    fun `Round27 Finding1_2_6 P1-2 delayed old init EOF after 2-entry cache eviction never poisons end-to-end recorder`() {
        val baseUrl = "https://cdn-r27-p12.example.com/live"
        val playlistUrl = "$baseUrl/index.m3u8"
        val initKUrl = "$baseUrl/k.mp4"

        fun makeIsoBmffFtyp24(brandTail: Byte): ByteArray = byteArrayOf(
            0x00, 0x00, 0x00, 0x18,
            'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            0x00, 0x00, 0x02, 0x00,
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), brandTail
        )

        fun makeIsoBmffMoof24(seqTag: Byte): ByteArray = byteArrayOf(
            0x00, 0x00, 0x00, 0x18,
            'm'.code.toByte(), 'o'.code.toByte(), 'o'.code.toByte(), 'f'.code.toByte(),
            0x00, 0x00, 0x00, 0x10,
            'm'.code.toByte(), 'f'.code.toByte(), 'h'.code.toByte(), 'd'.code.toByte(),
            0x00, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, seqTag
        )

        val oldK = makeIsoBmffFtyp24('O'.code.toByte())
        val freshK = makeIsoBmffFtyp24('F'.code.toByte())
        val initL = makeIsoBmffFtyp24('L'.code.toByte())
        val initM = makeIsoBmffFtyp24('M'.code.toByte())
        val segK = makeIsoBmffMoof24(10)

        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:10
            #EXT-X-MAP:URI="k.mp4"
            #EXTINF:2.0,
            seg_k.m4s
            #EXT-X-MAP:URI="l.mp4"
            #EXTINF:2.0,
            seg_l.m4s
            #EXT-X-MAP:URI="m.mp4"
            #EXTINF:2.0,
            seg_m.m4s
        """.trimIndent()

        val hub = HlsStreamTapHub()
        val kOpens = AtomicInteger(0)
        val oldPaused = CountDownLatch(1)
        val releaseOld = CountDownLatch(1)

        val factory = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var resUrl: String = ""
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                private var shouldPause: Boolean = false
                override val resolvedUrl: String get() = resUrl
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    val reqUrl = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    resUrl = reqUrl
                    pos = 0
                    shouldPause = false
                    data = when (reqUrl) {
                        playlistUrl -> playlist.toByteArray()
                        initKUrl -> {
                            if (kOpens.incrementAndGet() == 1) {
                                shouldPause = true
                                oldK
                            } else {
                                freshK
                            }
                        }
                        "$baseUrl/l.mp4" -> initL
                        "$baseUrl/m.mp4" -> initM
                        "$baseUrl/seg_k.m4s" -> segK
                        else -> throw IOException("404: $reqUrl")
                    }
                    return data.size.toLong()
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val rem = data.size - pos
                    if (rem <= 0) {
                        if (shouldPause) {
                            shouldPause = false
                            oldPaused.countDown()
                            assertTrue(releaseOld.await(5, TimeUnit.SECONDS))
                        }
                        return C.RESULT_END_OF_INPUT
                    }
                    val n = minOf(length, rem)
                    System.arraycopy(data, pos, buffer, offset, n)
                    pos += n
                    return n
                }
                override fun close() {
                    data = ByteArray(0)
                    pos = 0
                    shouldPause = false
                }
            }
        }
        val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
        val provider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener): FlvTapAttachment? = null
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener): HlsTapAttachment {
                val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
            }
        }
        var outFile: File? = null
        val recorder = LiveStreamRecorder(
            callFactory = fakeCallFactory { req -> errorResponse(req, 500) },
            sinkFactory = createTempSinkFactory { outFile = it },
            tapProvider = provider
        )

        val (room, stream) = sampleHlsRoomAndStream(playlistUrl)
        recorder.startRecording(room, stream)
        awaitCondition(timeoutMs = 2_000L) { hub.activeListener != null }

        simulatePlayerReadToEof(tee.createDataSource(), playlistUrl)

        // 1. R_old opens k.mp4 and pauses before EOF
        val oldThread = Thread {
            simulatePlayerReadToEof(tee.createDataSource(), initKUrl)
        }
        oldThread.start()
        assertTrue(oldPaused.await(3, TimeUnit.SECONDS))

        // 2. R_fresh opens k.mp4 and completes -> commits FRESH_K
        simulatePlayerReadToEof(tee.createDataSource(), initKUrl)
        // 3. L and M commit -> evict K from 2-entry Hub byte cache!
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/l.mp4")
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/m.mp4")

        // 4. Release delayed R_old -> MUST be dropped and NEVER overwrite FRESH_K in recorder!
        releaseOld.countDown()
        oldThread.join(3_000L)
        assertFalse(oldThread.isAlive)

        // 5. Deliver seg_k referencing K -> recorder MUST write FRESH_K + seg_k cleanly!
        simulatePlayerReadToEof(tee.createDataSource(), "$baseUrl/seg_k.m4s")
        val expected = freshK + segK
        awaitCondition(timeoutMs = 3_000L) {
            outFile != null && recorder.activeBytesWritten >= expected.size.toLong()
        }
        val saved = recorder.stopRecording(recorder.prepareStop())
        assertNotNull(saved)
        assertArrayEquals(
            "Delayed old init EOF after 2-entry cache eviction MUST NOT poison recorder with OLD_K",
            expected,
            outFile!!.readBytes()
        )
        assertFalse(saved!!.isPartial)
        assertNull(saved.warning)
    }

    @Test
    fun `Round27 Finding1_2_6 P2-1 cold-start transient HTTP 503 during extension-less TS MAP probe retries without locking mp4 and fails cleanly on persistent 503`() {
        val baseUrl = "https://cdn-r27-p21.example.com/live"

        fun makeTsPacket188(tag: Byte): ByteArray = ByteArray(188) { idx ->
            if (idx == 0) 0x47.toByte() else tag
        }

        val patPmt = makeTsPacket188(0x51)
        val seg1Ts = makeTsPacket188(0x52) + makeTsPacket188(0x53)
        val seg2Ts = makeTsPacket188(0x54)
        val coldEndListPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:5
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:1
            #EXT-X-MAP:URI="/live/init"
            #EXTINF:1.0,
            /live/seg1
            #EXTINF:1.0,
            /live/seg2
            #EXT-X-ENDLIST
        """.trimIndent()

        // Subcase 1 (Exact Codex P2-1 repro: HTTP 503 twice on /live/init, recovers with 188B TS init on 3rd try):
        run {
            val playlistFetches = AtomicInteger(0)
            val initAttempts = AtomicInteger(0)
            val seg1Fetches = AtomicInteger(0)
            val seg2Fetches = AtomicInteger(0)
            val createdFiles = Collections.synchronizedList(ArrayList<Pair<String, String>>())
            var outFile: File? = null
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req ->
                    when (req.url.toString()) {
                        "$baseUrl/transient_503.m3u8" -> {
                            playlistFetches.incrementAndGet()
                            textResponse(req, coldEndListPlaylist)
                        }
                        "$baseUrl/init" -> {
                            val attempt = initAttempts.incrementAndGet()
                            if (attempt <= 2) {
                                errorResponse(req, 503)
                            } else {
                                binaryResponse(req, patPmt)
                            }
                        }
                        "$baseUrl/seg1" -> {
                            seg1Fetches.incrementAndGet()
                            binaryResponse(req, seg1Ts)
                        }
                        "$baseUrl/seg2" -> {
                            seg2Fetches.incrementAndGet()
                            binaryResponse(req, seg2Ts)
                        }
                        else -> errorResponse(req, 404)
                    }
                },
                sinkFactory = RecordingOutputSinkFactory { fileName, mimeType ->
                    createdFiles.add(fileName to mimeType)
                    val file = File(tempFolder.root, "r27_p21_s1_$fileName")
                    outFile = file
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
                },
                tapProvider = null
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/transient_503.m3u8")
            recorder.startRecording(room, stream)
            awaitFinished(recorder, timeoutMs = 5_000L)

            val savedState = recorder.state.value as? RecordingState.Saved
            assertNotNull("Transient 503 TS+MAP cold-start MUST recover and save, got ${recorder.state.value}", savedState)
            assertEquals("Exactly 1 sink (.ts) MUST be created", 1, createdFiles.size)
            assertTrue("Expected .ts output, got ${savedState!!.item.fileName}", savedState.item.fileName.endsWith(".ts"))
            assertEquals("video/mp2t", createdFiles[0].second)
            assertArrayEquals(patPmt + seg1Ts + seg2Ts, outFile!!.readBytes())
            assertFalse("Recovered TS+MAP recording MUST have isPartial = false", savedState.isPartial)
            assertNull("Recovered TS+MAP recording MUST have null warning", savedState.warning)
            assertEquals("Static ENDLIST playlist MUST only be fetched once", 1, playlistFetches.get())
            assertEquals("Init MUST have 2 failed 503 attempts + 1 successful reused download = 3", 3, initAttempts.get())
            assertEquals("Probed seg1 MUST be reused with exactly 1 download", 1, seg1Fetches.get())
            assertEquals("seg2 MUST be downloaded exactly once", 1, seg2Fetches.get())
        }

        // Subcase 2 (Persistent HTTP 503 control: exhausts bounded retries, fails cleanly, zero bogus .mp4 created):
        run {
            val initAttempts = AtomicInteger(0)
            val mediaFetches = AtomicInteger(0)
            val sinkCreated = AtomicBoolean(false)
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req ->
                    when (req.url.toString()) {
                        "$baseUrl/persistent_503.m3u8" -> textResponse(req, coldEndListPlaylist)
                        "$baseUrl/init" -> {
                            initAttempts.incrementAndGet()
                            errorResponse(req, 503)
                        }
                        "$baseUrl/seg1", "$baseUrl/seg2" -> {
                            mediaFetches.incrementAndGet()
                            binaryResponse(req, seg1Ts)
                        }
                        else -> errorResponse(req, 404)
                    }
                },
                sinkFactory = createTempSinkFactory { sinkCreated.set(true) },
                tapProvider = null
            )
            val (room, stream) = sampleHlsRoomAndStream("$baseUrl/persistent_503.m3u8")
            recorder.startRecording(room, stream)
            awaitFinished(recorder, timeoutMs = 5_000L)

            assertTrue(
                "Persistent 503 cold-start MUST fail cleanly after bounded retries, got ${recorder.state.value}",
                recorder.state.value is RecordingState.Failed
            )
            assertFalse("Persistent 503 MUST NEVER create a bogus .mp4/.ts output sink", sinkCreated.get())
            assertEquals(
                "Persistent 503 MUST attempt exactly MAX_AMBIGUOUS_COLD_START_PROBE_ROUNDS rounds",
                LiveStreamRecorder.MAX_AMBIGUOUS_COLD_START_PROBE_ROUNDS,
                initAttempts.get()
            )
            assertEquals("No media segment may be downloaded when init persistently returns 503", 0, mediaFetches.get())
        }
    }

    @Test
    fun `Round27 Finding1_6 P2-2 live playlist rotating extension-less conflicting EXT-X-MAP exits after bounded probe rounds without unbounded retention`() {
        val baseUrl = "https://cdn-r27-p22.example.com/live"

        val tsInitPayload = ByteArray(188 * 2) { idx ->
            if (idx % 188 == 0) 0x47.toByte() else 0x66.toByte()
        }
        val conflictingMoof24 = byteArrayOf(
            0x00, 0x00, 0x00, 0x18,
            'm'.code.toByte(), 'o'.code.toByte(), 'o'.code.toByte(), 'f'.code.toByte(),
            0x00, 0x00, 0x00, 0x10,
            'm'.code.toByte(), 'f'.code.toByte(), 'h'.code.toByte(), 'd'.code.toByte(),
            0x00, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x01
        )

        val playlistPolls = AtomicInteger(0)
        val initDownloads = AtomicInteger(0)
        val mediaDownloads = AtomicInteger(0)
        val sinkCreated = AtomicBoolean(false)

        val recorder = LiveStreamRecorder(
            callFactory = fakeCallFactory { req ->
                val url = req.url.toString()
                when {
                    url == "$baseUrl/rotating_conflict.m3u8" -> {
                        val round = playlistPolls.incrementAndGet()
                        val livePlaylist = """
                            #EXTM3U
                            #EXT-X-VERSION:7
                            #EXT-X-TARGETDURATION:1
                            #EXT-X-MEDIA-SEQUENCE:${round * 10}
                            #EXT-X-MAP:URI="/live/init_r${round}_a"
                            #EXTINF:1.0,
                            /live/seg_r${round}_a
                            #EXT-X-MAP:URI="/live/init_r${round}_b"
                            #EXTINF:1.0,
                            /live/seg_r${round}_b
                        """.trimIndent()
                        textResponse(req, livePlaylist)
                    }
                    url.startsWith("$baseUrl/init_r") -> {
                        initDownloads.incrementAndGet()
                        binaryResponse(req, tsInitPayload)
                    }
                    url.startsWith("$baseUrl/seg_r") -> {
                        mediaDownloads.incrementAndGet()
                        binaryResponse(req, conflictingMoof24)
                    }
                    else -> errorResponse(req, 404)
                }
            },
            sinkFactory = createTempSinkFactory { sinkCreated.set(true) },
            tapProvider = null
        )

        val (room, stream) = sampleHlsRoomAndStream("$baseUrl/rotating_conflict.m3u8")
        recorder.startRecording(room, stream)
        awaitFinished(recorder, timeoutMs = 5_000L)

        assertTrue(
            "Continuous rotating conflicting live playlists MUST exit cleanly with Failed, got ${recorder.state.value}",
            recorder.state.value is RecordingState.Failed
        )
        assertFalse("Zero output sinks may be created when every cold-start round conflicts", sinkCreated.get())
        assertEquals(
            "Probe loop MUST stop cleanly at MAX_AMBIGUOUS_COLD_START_PROBE_ROUNDS",
            LiveStreamRecorder.MAX_AMBIGUOUS_COLD_START_PROBE_ROUNDS,
            playlistPolls.get()
        )
        assertEquals(
            LiveStreamRecorder.MAX_AMBIGUOUS_COLD_START_PROBE_ROUNDS * 2,
            initDownloads.get()
        )
        assertEquals(
            LiveStreamRecorder.MAX_AMBIGUOUS_COLD_START_PROBE_ROUNDS * 2,
            mediaDownloads.get()
        )
    }

    // =========================================================================
    // Test Helpers
    // =========================================================================

    private fun cancellableBlockingCallFactory(
        onRequest: (Request, CountDownLatch) -> Response
    ): Call.Factory {
        val backing = OkHttpClient()
        return Call.Factory { req ->
            val delegate = backing.newCall(req)
            val cancelledLatch = CountDownLatch(1)
            val cancelled = AtomicBoolean(false)
            object : Call by delegate {
                override fun execute(): Response {
                    if (cancelled.get()) throw IOException("Canceled")
                    return onRequest(req, cancelledLatch)
                }

                override fun cancel() {
                    cancelled.set(true)
                    cancelledLatch.countDown()
                    delegate.cancel()
                }

                override fun isCanceled(): Boolean = cancelled.get() || delegate.isCanceled()
            }
        }
    }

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

    private fun buildMinimalFlvBytes(videoTs: Long = 1_000L): ByteArray {
        fun makeTag(type: Int, ts: Long, data: ByteArray): ByteArray {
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
            write(makeTag(FlvConstants.TAG_VIDEO, 0L, byteArrayOf(0x17, 0x00, 0x01, 0x64)))
            write(makeTag(FlvConstants.TAG_AUDIO, 0L, byteArrayOf(0xAF.toByte(), 0x00, 0x12, 0x10)))
            write(makeTag(FlvConstants.TAG_VIDEO, videoTs, byteArrayOf(0x17, 0x01, 0, 0, 0, 0x11)))
            write(makeTag(FlvConstants.TAG_AUDIO, videoTs + 20L, byteArrayOf(0xAF.toByte(), 0x01, 0x22)))
        }.toByteArray()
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

        @Synchronized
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
