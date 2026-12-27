package io.github.kasuganobot.stream.player

import android.content.ContextWrapper
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import io.github.kasuganobot.stream.core.media.HlsPlaylistParser
import io.github.kasuganobot.stream.core.model.DecodeMode
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.model.StreamFormat
import io.github.kasuganobot.stream.core.model.StreamLine
import io.github.kasuganobot.stream.core.model.StreamCandidateUrl
import io.github.kasuganobot.stream.core.network.PlaybackEndpoint
import io.github.kasuganobot.stream.player.diagnostics.PlaybackRoutes
import io.github.kasuganobot.stream.core.model.StreamQuality
import io.github.kasuganobot.stream.core.platform.FlvStreamTapListener
import io.github.kasuganobot.stream.core.platform.FlvTapBootstrap
import io.github.kasuganobot.stream.core.platform.HlsStreamTapListener
import io.github.kasuganobot.stream.core.platform.HlsTapByteRange
import io.github.kasuganobot.stream.core.platform.HlsTappedSegment
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import sun.misc.Unsafe

@OptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalCoroutinesApi::class)
class PlayerStreamTapTest {

    // -------------------------------------------------------------------------
    // FLV Binary Helpers
    // -------------------------------------------------------------------------

    private fun flvHeader(flags: Int = 0x05): ByteArray = ByteBuffer.allocate(13).apply {
        put('F'.code.toByte())
        put('L'.code.toByte())
        put('V'.code.toByte())
        put(1)
        put(flags.toByte())
        putInt(9)
        putInt(0)
    }.array()

    private fun makeFlvTag(type: Int, timestampMs: Long, data: ByteArray): ByteArray {
        val size = data.size
        val out = ByteArray(11 + size + 4)
        out[0] = (type and 0x1F).toByte()
        out[1] = ((size ushr 16) and 0xFF).toByte()
        out[2] = ((size ushr 8) and 0xFF).toByte()
        out[3] = (size and 0xFF).toByte()
        out[4] = ((timestampMs ushr 16) and 0xFF).toByte()
        out[5] = ((timestampMs ushr 8) and 0xFF).toByte()
        out[6] = (timestampMs and 0xFF).toByte()
        out[7] = ((timestampMs ushr 24) and 0xFF).toByte()
        System.arraycopy(data, 0, out, 11, size)
        val prevSize = 11 + size
        out[11 + size] = ((prevSize ushr 24) and 0xFF).toByte()
        out[11 + size + 1] = ((prevSize ushr 16) and 0xFF).toByte()
        out[11 + size + 2] = ((prevSize ushr 8) and 0xFF).toByte()
        out[11 + size + 3] = (prevSize and 0xFF).toByte()
        return out
    }

    private fun makeScriptTag(timestampMs: Long = 0L, marker: Byte = 0x11): ByteArray =
        makeFlvTag(FlvConstants.TAG_SCRIPT, timestampMs, byteArrayOf(0x02, 0x00, 0x0A, marker))

    private fun makeAvcSeqHeaderTag(timestampMs: Long, spsByte: Byte, ppsByte: Byte): ByteArray {
        val sps = byteArrayOf(0x67, 0x64, 0x00, 0x28, spsByte)
        val pps = byteArrayOf(0x68, 0xEE.toByte(), ppsByte)
        val payload = ByteArrayOutputStream().apply {
            write(0x17) // keyframe + AVC(7)
            write(0x00) // AVC sequence header
            write(byteArrayOf(0x00, 0x00, 0x00)) // CTS = 0
            // AVCDecoderConfigurationRecord
            write(0x01) // configurationVersion = 1
            write(0x64) // AVCProfileIndication
            write(0x00) // profile_compatibility
            write(0x28) // AVCLevelIndication
            write(0xFF) // lengthSizeMinusOne = 3 (4-byte NALU length)
            write(0xE1) // numOfSequenceParameterSets = 1
            write(0x00)
            write(sps.size)
            write(sps)
            write(0x01) // numOfPictureParameterSets = 1
            write(0x00)
            write(pps.size)
            write(pps)
        }.toByteArray()
        return makeFlvTag(FlvConstants.TAG_VIDEO, timestampMs, payload)
    }

    private fun makeAvcFrameTag(
        timestampMs: Long,
        keyframe: Boolean,
        ctsMs: Int = 0,
        naluPayload: ByteArray = byteArrayOf(0x65, 0x01, 0x02)
    ): ByteArray {
        val frameByte = if (keyframe) 0x17 else 0x27
        val naluLen = naluPayload.size
        val payload = ByteArray(5 + 4 + naluLen)
        payload[0] = frameByte.toByte()
        payload[1] = 0x01 // AVC NALU
        payload[2] = ((ctsMs ushr 16) and 0xFF).toByte()
        payload[3] = ((ctsMs ushr 8) and 0xFF).toByte()
        payload[4] = (ctsMs and 0xFF).toByte()
        payload[5] = ((naluLen ushr 24) and 0xFF).toByte()
        payload[6] = ((naluLen ushr 16) and 0xFF).toByte()
        payload[7] = ((naluLen ushr 8) and 0xFF).toByte()
        payload[8] = (naluLen and 0xFF).toByte()
        System.arraycopy(naluPayload, 0, payload, 9, naluLen)
        return makeFlvTag(FlvConstants.TAG_VIDEO, timestampMs, payload)
    }

    private fun makeAacTag(timestampMs: Long, seqHeader: Boolean, payloadByte: Byte = 0x55): ByteArray {
        val packetType: Byte = if (seqHeader) 0x00 else 0x01
        return makeFlvTag(
            FlvConstants.TAG_AUDIO,
            timestampMs,
            byteArrayOf(0xAF.toByte(), packetType, 0x12, payloadByte)
        )
    }

    private fun readTagTimestamp(rawTag: ByteArray): Long {
        return (((rawTag[7].toLong() and 0xFF) shl 24) or
            ((rawTag[4].toLong() and 0xFF) shl 16) or
            ((rawTag[5].toLong() and 0xFF) shl 8) or
            (rawTag[6].toLong() and 0xFF)) and 0xFFFFFFFFL
    }

    // -------------------------------------------------------------------------
    // DataSpec & Fake Upstream Helpers (Pure JVM Unit Test Safe)
    // -------------------------------------------------------------------------

    @Suppress("DEPRECATION")
    private fun buildTestDataSpec(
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

    @Test
    fun hlsDiagnosticsMatchParallelRangesAndRetriesWithoutLettingAudioReplaceTheVideoPlaylist() {
        val base = "https://example.org/"
        val url = base + "live.mp4"
        val master = base + "master.m3u8"
        val video = base + "video.m3u8"
        val audio = base + "audio.m3u8"
        val routes = PlaybackRoutes(1, master, true, StreamLine("line", "主线路"))
        val hub = HlsStreamTapHub()
        hub.ensureInitialSourceGeneration(1)
        hub.onPlaylistLoaded(1, master, master, """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="main",DEFAULT=YES,URI="audio.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=123456,AUDIO="aud"
            video.m3u8
        """.trimIndent())
        routes.activateHls(video, true, buildTestDataSpec(video), false, hub)
        val first = buildTestDataSpec(url, position = 0, length = 64)
        val second = buildTestDataSpec(url, position = 64, length = 64)
        val retry = buildTestDataSpec(url, position = 80, length = 48)
        val a = PlaybackEndpoint(url, port = 101)
        val b = PlaybackEndpoint(url, port = 102)
        routes.remember(a, first)
        routes.remember(b, second)
        routes.activateHls(url, false, first, false, hub)
        assertEquals(101, routes.active.media?.port)
        routes.activateHls(audio, true, buildTestDataSpec(audio), false, hub)
        assertEquals(video, routes.active.playback.url)
        routes.activateHls(url, false, second, false, hub)
        assertEquals(102, routes.active.media?.port)
        // Two byte-identical requests complete out of order. A cancelled one cannot
        // supply the apparent peer of a subsequent transfer.
        val duplicate = buildTestDataSpec(url, 0, 64)
        routes.remember(a, first)
        routes.remember(b, duplicate)
        routes.activateHls(url, false, duplicate, false, hub)
        assertEquals(102, routes.active.media?.port)
        routes.discard(first)
        routes.activateHls(url, false, first, false, hub)
        assertNull(routes.active.media?.address)
        assertNull(routes.active.media?.port)
        routes.remember(a, second)
        routes.discard(second)
        routes.remember(b, retry)
        routes.activateHls(url, false, second, false, hub)
        assertEquals(102, routes.active.media?.port)
        routes.activateHls(audio, true, buildTestDataSpec(audio), true, hub)
        assertEquals(audio, routes.active.playback.url)
    }

    private class FakeHlsResource(
        val body: ByteArray,
        val contentType: String? = null,
        val redirectedUrl: String? = null,
        val failAfterBytes: Int = -1,
        val truncateAtBytes: Int = -1
    )

    private class FakeHlsUpstreamDataSource(
        private val resources: Map<String, FakeHlsResource>
    ) : DataSource, ResolvedUrlProvider {
        private val listeners = ArrayList<TransferListener>()
        private var currentSpec: DataSpec? = null
        private var currentBytes: ByteArray = ByteArray(0)
        private var readPos: Int = 0
        private var failAfterBytes: Int = -1
        private var currentHeaders: Map<String, List<String>> = emptyMap()
        override var resolvedUrl: String? = null
            private set

        override fun addTransferListener(transferListener: TransferListener) {
            listeners.add(transferListener)
        }

        override fun getUri(): Uri? = null

        override fun getResponseHeaders(): Map<String, List<String>> = currentHeaders

        override fun open(dataSpec: DataSpec): Long {
            val reqUrl = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
            val resource = resources[reqUrl]
                ?: throw IOException("404 Not Found: $reqUrl")
            currentSpec = dataSpec
            resolvedUrl = resource.redirectedUrl ?: reqUrl
            currentHeaders = if (resource.contentType != null) {
                mapOf("Content-Type" to listOf(resource.contentType))
            } else {
                emptyMap()
            }
            val start = dataSpec.position.toInt().coerceIn(0, resource.body.size)
            val requestedEnd = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
                (start.toLong() + dataSpec.length).coerceAtMost(resource.body.size.toLong()).toInt()
            } else {
                resource.body.size
            }
            var slice = resource.body.copyOfRange(start, requestedEnd)
            if (resource.truncateAtBytes in 0 until slice.size) {
                slice = slice.copyOf(resource.truncateAtBytes)
            }
            currentBytes = slice
            readPos = 0
            failAfterBytes = resource.failAfterBytes
            listeners.forEach { it.onTransferInitializing(this, dataSpec, true) }
            listeners.forEach { it.onTransferStart(this, dataSpec, true) }
            return if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else slice.size.toLong()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (failAfterBytes >= 0 && readPos >= failAfterBytes) {
                throw IOException("Simulated mid-segment socket reset at byte $readPos")
            }
            val remaining = currentBytes.size - readPos
            if (remaining <= 0) return C.RESULT_END_OF_INPUT
            val maxAllowed = if (failAfterBytes >= 0) {
                minOf(length, remaining, (failAfterBytes - readPos).coerceAtLeast(1))
            } else {
                minOf(length, remaining)
            }
            System.arraycopy(currentBytes, readPos, buffer, offset, maxAllowed)
            readPos += maxAllowed
            val spec = currentSpec
            if (spec != null) {
                listeners.forEach { it.onBytesTransferred(this, spec, true, maxAllowed) }
            }
            return maxAllowed
        }

        override fun close() {
            val spec = currentSpec
            currentSpec = null
            currentBytes = ByteArray(0)
            readPos = 0
            if (spec != null) {
                listeners.forEach { it.onTransferEnd(this, spec, true) }
            }
        }
    }

    private fun readFully(dataSource: DataSource, spec: DataSpec, readChunkSize: Int = 4096): ByteArray {
        val out = ByteArrayOutputStream()
        dataSource.open(spec)
        try {
            val scratch = ByteArray(readChunkSize)
            while (true) {
                val n = dataSource.read(scratch, 0, scratch.size)
                if (n == C.RESULT_END_OF_INPUT) break
                if (n > 0) out.write(scratch, 0, n)
            }
        } finally {
            dataSource.close()
        }
        return out.toByteArray()
    }

    private fun flattenTappedSegment(segment: HlsTappedSegment): ByteArray {
        assertEquals(segment.chunks.size, segment.chunkLengths.size)
        assertEquals(segment.totalBytes, segment.chunkLengths.sum())
        val out = ByteArray(segment.totalBytes)
        var pos = 0
        for (i in segment.chunks.indices) {
            val len = segment.chunkLengths[i]
            System.arraycopy(segment.chunks[i], 0, out, pos, len)
            pos += len
        }
        return out
    }

    // -------------------------------------------------------------------------
    // 1. FlvTagSplicer Bootstrap & Tap Tests
    // -------------------------------------------------------------------------

    @Test
    fun `FlvTagSplicer patches 0x01 header to 0x05, caches bootstrap, and emits immutable tags across continuation`() {
        val emittedHeaders = ArrayList<ByteArray>()
        val emittedTags = ArrayList<Pair<FlvTag, ByteArray>>()
        val splicer = FlvTagSplicer(
            enableAvSync = false,
            onHeaderEmitted = { hdr -> emittedHeaders.add(hdr.copyOf()) },
            onTagEmitted = { tag -> emittedTags.add(tag to tag.raw.copyOf()) }
        )

        val script0 = makeScriptTag(timestampMs = 0L, marker = 0x11)
        val videoSeq0 = makeAvcSeqHeaderTag(timestampMs = 0L, spsByte = 0x1A, ppsByte = 0x2B)
        val audioSeq0 = makeAacTag(timestampMs = 0L, seqHeader = true, payloadByte = 0x10)
        val videoKey0 = makeAvcFrameTag(timestampMs = 40L, keyframe = true)
        val audioFrame0 = makeAacTag(timestampMs = 45L, seqHeader = false, payloadByte = 0x33)

        // Segment 0 misdeclares header flags as 0x01 (video-only), like Huya TX/HS CDNs
        val seg0 = flvHeader(flags = 0x01) + script0 + videoSeq0 + audioSeq0 + videoKey0 + audioFrame0
        val out0 = ByteArrayOutputStream()
        splicer.processChunk(seg0, out = out0)

        assertEquals(1, emittedHeaders.size)
        assertEquals(0x05, emittedHeaders.single()[4].toInt() and 0xFF)
        assertEquals(5, emittedTags.size)

        val boot0 = splicer.snapshotBootstrap(sourceGeneration = 7L)
        assertEquals(7L, boot0.sourceGeneration)
        assertNotNull(boot0.flvHeaderBytes)
        assertEquals(0x05, boot0.flvHeaderBytes!![4].toInt() and 0xFF)
        assertArrayEquals(script0, boot0.scriptTagRaw)
        assertArrayEquals(videoSeq0, boot0.videoSeqHeaderTagRaw)
        assertArrayEquals(audioSeq0, boot0.audioSeqHeaderTagRaw)
        assertTrue(boot0.hasVideoTrack)
        assertTrue(boot0.hasAudioTrack)

        // Continuation segment with updated script tag, CHANGED AVC SPS/PPS + AAC config, and timestamp reset to 0
        splicer.beginContinuationSegment()
        val script1 = makeScriptTag(timestampMs = 0L, marker = 0x22)
        val videoSeq1 = makeAvcSeqHeaderTag(timestampMs = 0L, spsByte = 0x7F, ppsByte = 0x6E)
        val audioSeq1 = makeAacTag(timestampMs = 0L, seqHeader = true, payloadByte = 0x20)
        val videoKey1 = makeAvcFrameTag(timestampMs = 0L, keyframe = true, naluPayload = byteArrayOf(0x65, 0x44))
        val audioFrame1 = makeAacTag(timestampMs = 10L, seqHeader = false, payloadByte = 0x44)

        val seg1 = flvHeader(flags = 0x05) + script1 + videoSeq1 + audioSeq1 + videoKey1 + audioFrame1
        val out1 = ByteArrayOutputStream()
        splicer.processChunk(seg1, out = out1)

        // No duplicate FLV file header emitted on continuation
        assertEquals(1, emittedHeaders.size)
        // Continuation emits: updated videoSeq1, in-band-prepended videoKey1, updated audioSeq1, audioFrame1
        assertEquals(9, emittedTags.size)

        // Verify previously emitted Segment-0 tag byte arrays were never mutated in place
        assertArrayEquals(videoKey0, emittedTags[3].first.raw)
        assertArrayEquals(emittedTags[3].second, emittedTags[3].first.raw)
        for ((tagObj, snapshotAtCallback) in emittedTags) {
            assertArrayEquals(snapshotAtCallback, tagObj.raw)
            assertEquals(tagObj.timestampMs, readTagTimestamp(tagObj.raw))
        }

        // Bootstrap snapshot reflects updated script1 and updated rebased sequence headers
        val boot1 = splicer.snapshotBootstrap(sourceGeneration = 7L)
        assertArrayEquals(script1, boot1.scriptTagRaw)
        assertNotNull(boot1.videoSeqHeaderTagRaw)
        assertNotNull(boot1.audioSeqHeaderTagRaw)
        assertTrue(readTagTimestamp(boot1.videoSeqHeaderTagRaw!!) > 40L)
        assertArrayEquals(emittedTags[5].first.raw, boot1.videoSeqHeaderTagRaw)
        assertArrayEquals(emittedTags[7].first.raw, boot1.audioSeqHeaderTagRaw)

        // Verify internal companion helpers are accessible and functional
        assertTrue(FlvTagSplicer.isStandardAvcNaluPacket(emittedTags[6].first))
        val expectedInBand = FlvTagSplicer.parseAvcInBandSpsPps(
            videoSeq1.copyOfRange(11, videoSeq1.size - 4)
        )
        assertNotNull(expectedInBand)
        assertTrue(emittedTags[6].first.raw.size > videoKey1.size)
    }

    @Test
    fun `FlvTagSplicer with enableAvSync emits final shifted audio timestamps to onTagEmitted`() {
        val tappedTags = ArrayList<Pair<Long, ByteArray>>()
        val splicer = FlvTagSplicer(
            enableAvSync = true,
            onTagEmitted = { tag -> tappedTags.add(tag.timestampMs to tag.raw.copyOf()) }
        )

        // Video PTS = 200ms while Audio TS = 0ms -> delta = +200ms within 40..500ms normalizer window
        val chunk = flvHeader(flags = 0x05) +
            makeAacTag(timestampMs = 0L, seqHeader = false) +
            makeAvcFrameTag(timestampMs = 100L, keyframe = true, ctsMs = 100) +
            makeAacTag(timestampMs = 20L, seqHeader = false)

        splicer.processChunk(chunk, out = ByteArrayOutputStream())

        assertEquals(3, tappedTags.size)
        // First audio tag shifted 0 -> 200ms; second audio tag shifted 20 -> 220ms
        assertEquals(200L, tappedTags[0].first)
        assertEquals(200L, readTagTimestamp(tappedTags[0].second))
        assertEquals(220L, tappedTags[2].first)
        assertEquals(220L, readTagTimestamp(tappedTags[2].second))
    }

    @Test
    fun `FlvTagSplicer caches initial continuation sequence headers when Segment-0 had none`() {
        val splicer = FlvTagSplicer()
        // Segment 0 emits header + keyframe without any sequence headers
        val seg0 = flvHeader(flags = 0x05) + makeAvcFrameTag(timestampMs = 10L, keyframe = true)
        splicer.processChunk(seg0, out = ByteArrayOutputStream())
        assertNull(splicer.snapshotBootstrap(1L).videoSeqHeaderTagRaw)
        assertNull(splicer.snapshotBootstrap(1L).audioSeqHeaderTagRaw)

        // Continuation segment provides initial video & audio sequence headers before first ungating keyframe
        splicer.beginContinuationSegment()
        val videoSeq = makeAvcSeqHeaderTag(timestampMs = 50L, spsByte = 0x3A, ppsByte = 0x4B)
        val audioSeq = makeAacTag(timestampMs = 50L, seqHeader = true, payloadByte = 0x77)
        splicer.processChunk(flvHeader(flags = 0x05) + videoSeq + audioSeq, out = ByteArrayOutputStream())

        // Even while still waitingKeyframe == true, snapshotBootstrap already sees initial seq headers!
        assertTrue(splicer.waitingKeyframe)
        val bootMidWait = splicer.snapshotBootstrap(1L)
        assertArrayEquals(videoSeq, bootMidWait.videoSeqHeaderTagRaw)
        assertArrayEquals(audioSeq, bootMidWait.audioSeqHeaderTagRaw)
    }

    // -------------------------------------------------------------------------
    // 2. HlsStreamTapHub & TeeingHlsDataSource Tests
    // -------------------------------------------------------------------------

    @Test
    fun `HlsStreamTapHub caches EXT-X-MAP while unattached and tees multi-slab clean-EOF segments when attached`() {
        val playlistUrl = "https://cdn.example.com/live/1080p.m3u8"
        val initUrl = "https://cdn.example.com/live/init_v1.mp4"
        val seg10Url = "https://cdn.example.com/live/seg_10.m4s"
        val seg11Url = "https://cdn.example.com/live/seg_11.m4s"
        val seg12AbortUrl = "https://cdn.example.com/live/seg_12_abort.m4s"
        val seg13ErrUrl = "https://cdn.example.com/live/seg_13_err.m4s"

        val initBytes = ByteArray(1024) { idx -> (idx and 0xFF).toByte() }
        val seg10Bytes = ByteArray(12_000) { idx -> ((idx * 3) and 0xFF).toByte() }
        // 150 KiB -> spans 3 x 64 KiB slabs (65536 + 65536 + 22528)
        val seg11Bytes = ByteArray(150 * 1024) { idx -> ((idx * 7 + 1) and 0xFF).toByte() }
        val seg12Bytes = ByteArray(40_000) { 0x5A }

        val playlistText = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:10
            #EXT-X-MAP:URI="init_v1.mp4"
            #EXTINF:2.000,
            seg_10.m4s
            #EXTINF:2.000,
            seg_11.m4s
            #EXTINF:2.000,
            seg_12_abort.m4s
            #EXTINF:2.000,
            seg_13_err.m4s
        """.trimIndent()

        val resources = mapOf(
            playlistUrl to FakeHlsResource(playlistText.toByteArray(Charsets.UTF_8), "application/vnd.apple.mpegurl"),
            initUrl to FakeHlsResource(initBytes, "video/mp4"),
            seg10Url to FakeHlsResource(seg10Bytes, "video/iso.segment"),
            seg11Url to FakeHlsResource(seg11Bytes, "video/iso.segment"),
            seg12AbortUrl to FakeHlsResource(seg12Bytes, "video/iso.segment"),
            seg13ErrUrl to FakeHlsResource(seg12Bytes, "video/iso.segment", failAfterBytes = 8192)
        )

        val hub = HlsStreamTapHub()
        val teeFactory = TeeingHlsDataSource.Factory(
            delegateFactory = DataSource.Factory { FakeHlsUpstreamDataSource(resources) },
            hub = hub,
            sourceGeneration = 1L
        )

        // Phase 1 (Unattached): ExoPlayer loads playlist, #EXT-X-MAP init.mp4, and seg_10.m4s
        assertArrayEquals(
            playlistText.toByteArray(Charsets.UTF_8),
            readFully(teeFactory.createDataSource(), buildTestDataSpec(playlistUrl))
        )
        assertArrayEquals(
            initBytes,
            readFully(teeFactory.createDataSource(), buildTestDataSpec(initUrl))
        )
        assertArrayEquals(
            seg10Bytes,
            readFully(teeFactory.createDataSource(), buildTestDataSpec(seg10Url))
        )

        // Phase 2 (User clicks Record 20 minutes into stream): immediate initMapBytes with 0 extra HTTP requests!
        val receivedSegments = ArrayList<HlsTappedSegment>()
        val listener = object : HlsStreamTapListener {
            override fun onPlaylistFormatResolved(
                sourceGeneration: Long,
                usesFmp4InitMap: Boolean,
                hasIncompatibleExternalAudio: Boolean,
                sourceScopeRevision: Long
            ) = Unit

            override fun onInitSegment(
                sourceGeneration: Long,
                cacheKey: String,
                url: String,
                byteRange: HlsTapByteRange?,
                bytes: ByteArray,
                sourceScopeRevision: Long,
                initCommitVersion: Long
            ) = Unit

            override fun onMediaSegment(segment: HlsTappedSegment) {
                receivedSegments.add(segment)
            }

            override fun onTapDetached(reason: String) = Unit
        }

        val bootstrap = hub.attachListener(listener, fallbackSourceGeneration = 1L)
        assertEquals(1L, bootstrap.sourceGeneration)
        assertTrue(bootstrap.playlistKnown)
        assertTrue(bootstrap.usesFmp4InitMap)
        assertFalse(bootstrap.hasIncompatibleExternalAudio)
        assertEquals(initUrl, bootstrap.initMapUrl)
        assertEquals(
            HlsStreamTapHub.buildScopedInitMapCacheKey(
                bootstrap.sourceScopeKey,
                bootstrap.sourceScopeRevision,
                initUrl
            ),
            bootstrap.initMapCacheKey
        )
        assertNull(bootstrap.initMapByteRange)
        assertNotNull(bootstrap.initMapBytes)
        assertArrayEquals(initBytes, bootstrap.initMapBytes)

        // Phase 3 (Attached): full clean-EOF multi-slab segment seg_11.m4s is delivered intact
        val readSeg11 = readFully(teeFactory.createDataSource(), buildTestDataSpec(seg11Url), readChunkSize = 7000)
        assertArrayEquals(seg11Bytes, readSeg11)
        assertEquals(1, receivedSegments.size)
        val tapped11 = receivedSegments.single()
        assertEquals(1L, tapped11.sourceGeneration)
        assertEquals(seg11Url, tapped11.url)
        assertEquals(11L, tapped11.sequenceNumber)
        assertNull(tapped11.partIndex)
        assertTrue(tapped11.usesFmp4InitMap)
        assertEquals(bootstrap.initMapCacheKey, tapped11.initMapCacheKey)
        assertEquals(3, tapped11.chunks.size)
        assertEquals(64 * 1024, tapped11.chunkLengths[0])
        assertEquals(64 * 1024, tapped11.chunkLengths[1])
        assertEquals(150 * 1024 - 128 * 1024, tapped11.chunkLengths[2])
        assertArrayEquals(seg11Bytes, flattenTappedSegment(tapped11))

        // Phase 4: Aborted close() before RESULT_END_OF_INPUT must NEVER emit a partial segment
        val abortedDs = teeFactory.createDataSource()
        abortedDs.open(buildTestDataSpec(seg12AbortUrl))
        val buf = ByteArray(4096)
        assertTrue(abortedDs.read(buf, 0, buf.size) > 0)
        abortedDs.close()
        assertEquals(1, receivedSegments.size)

        // Phase 5: Mid-segment IOException must discard partial slabs and NEVER emit
        val errDs = teeFactory.createDataSource()
        errDs.open(buildTestDataSpec(seg13ErrUrl))
        try {
            while (errDs.read(buf, 0, buf.size) != C.RESULT_END_OF_INPUT) {
                // keep reading until simulated failure
            }
            fail("Expected simulated IOException")
        } catch (_: IOException) {
            // expected
        } finally {
            errDs.close()
        }
        assertEquals(1, receivedSegments.size)
    }

    @Test
    fun `HlsStreamTapHub matches EXT-X-BYTERANGE, LL-HLS EXT-X-PART, and EXT-X-PRELOAD-HINT and rejects truncated ranges`() {
        val playlistUrl = "https://llhls.example.com/live/chunked"
        val combinedMp4Url = "https://llhls.example.com/live/stream.mp4"
        val part0Url = "https://llhls.example.com/live/part_201_0.m4s"
        val preloadHintUrl = "https://llhls.example.com/live/part_201_1.m4s"
        val truncSegUrl = "https://llhls.example.com/live/trunc.mp4"
        val vttUrl = "https://llhls.example.com/live/subs_201.vtt"

        // Extensionless playlist URL with UTF-8 BOM + #EXTM3U and plain Content-Type
        val bom = "\uFEFF"
        val playlistText = bom + """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:4
            #EXT-X-PART-INF:PART-TARGET=0.500
            #EXT-X-MEDIA-SEQUENCE:200
            #EXT-X-MAP:URI="stream.mp4",BYTERANGE="256@0"
            #EXTINF:4.000,
            #EXT-X-BYTERANGE:1024@256
            stream.mp4
            #EXTINF:4.000,
            #EXT-X-BYTERANGE:500@0
            trunc.mp4
            #EXT-X-PART:DURATION=0.500,URI="part_201_0.m4s",INDEPENDENT=YES
            #EXT-X-PRELOAD-HINT:TYPE=PART,URI="part_201_1.m4s"
        """.trimIndent()

        val combinedMp4Bytes = ByteArray(2048) { idx -> ((idx * 13) and 0xFF).toByte() }
        val part0Bytes = ByteArray(600) { 0x31 }
        val hintPart1Bytes = ByteArray(700) { 0x32 }

        val resources = mapOf(
            playlistUrl to FakeHlsResource(playlistText.toByteArray(Charsets.UTF_8), "text/plain"),
            combinedMp4Url to FakeHlsResource(combinedMp4Bytes, "video/mp4"),
            part0Url to FakeHlsResource(part0Bytes, "video/iso.segment"),
            preloadHintUrl to FakeHlsResource(hintPart1Bytes, "video/iso.segment"),
            // Truncated at 300 bytes despite DataSpec requesting 500 bytes!
            truncSegUrl to FakeHlsResource(ByteArray(500) { 0x77 }, "video/mp4", truncateAtBytes = 300),
            vttUrl to FakeHlsResource("WEBVTT\n\n00:00.000 --> 00:02.000\nhi".toByteArray(), "text/vtt")
        )

        val hub = HlsStreamTapHub()
        val initCallbacks = ArrayList<Triple<String, HlsTapByteRange?, ByteArray>>()
        val tappedSegments = ArrayList<HlsTappedSegment>()
        var formatResolvedCount = 0

        hub.attachListener(
            listener = object : HlsStreamTapListener {
                override fun onPlaylistFormatResolved(
                    sourceGeneration: Long,
                    usesFmp4InitMap: Boolean,
                    hasIncompatibleExternalAudio: Boolean,
                    sourceScopeRevision: Long
                ) {
                    formatResolvedCount += 1
                    assertTrue(usesFmp4InitMap)
                    assertFalse(hasIncompatibleExternalAudio)
                }

                override fun onInitSegment(
                    sourceGeneration: Long,
                    cacheKey: String,
                    url: String,
                    byteRange: HlsTapByteRange?,
                    bytes: ByteArray,
                    sourceScopeRevision: Long,
                    initCommitVersion: Long
                ) {
                    initCallbacks.add(Triple(cacheKey, byteRange, bytes))
                }

                override fun onMediaSegment(segment: HlsTappedSegment) {
                    tappedSegments.add(segment)
                }

                override fun onTapDetached(reason: String) = Unit
            },
            fallbackSourceGeneration = 3L
        )

        val teeFactory = TeeingHlsDataSource.Factory(
            delegateFactory = DataSource.Factory { FakeHlsUpstreamDataSource(resources) },
            hub = hub,
            sourceGeneration = 3L
        )

        // 1. Extensionless #EXTM3U playlist is detected by first bytes and never emitted as media segment
        readFully(teeFactory.createDataSource(), buildTestDataSpec(playlistUrl), readChunkSize = 3)
        assertEquals(1, formatResolvedCount)
        assertEquals(0, tappedSegments.size)

        // 2. Byte-range #EXT-X-MAP (0..256 of stream.mp4)
        readFully(teeFactory.createDataSource(), buildTestDataSpec(combinedMp4Url, position = 0L, length = 256L))
        assertEquals(1, initCallbacks.size)
        val byteRangeBoot = hub.snapshotBootstrap()
        assertEquals(combinedMp4Url, byteRangeBoot.initMapUrl)
        assertEquals(
            HlsStreamTapHub.buildScopedInitMapCacheKey(
                byteRangeBoot.sourceScopeKey,
                byteRangeBoot.sourceScopeRevision,
                "$combinedMp4Url#0:256"
            ),
            initCallbacks.single().first
        )
        assertEquals(HlsTapByteRange(offset = 0L, length = 256L), initCallbacks.single().second)
        assertArrayEquals(combinedMp4Bytes.copyOfRange(0, 256), initCallbacks.single().third)

        // 3. Byte-range media segment (256..1280 of stream.mp4) -> sequence 200
        readFully(teeFactory.createDataSource(), buildTestDataSpec(combinedMp4Url, position = 256L, length = 1024L))

        // 4. Truncated byte-range segment (300 < 500 expected bytes) -> must be rejected!
        readFully(teeFactory.createDataSource(), buildTestDataSpec(truncSegUrl, position = 0L, length = 500L))

        // 5. Subtitle .vtt -> must be ignored!
        readFully(teeFactory.createDataSource(), buildTestDataSpec(vttUrl))

        // 6. LL-HLS #EXT-X-PART (seq=201, partIndex=0) and #EXT-X-PRELOAD-HINT (seq=201, partIndex=1)
        readFully(teeFactory.createDataSource(), buildTestDataSpec(part0Url))
        readFully(teeFactory.createDataSource(), buildTestDataSpec(preloadHintUrl))

        assertEquals(3, tappedSegments.size)

        assertEquals(200L, tappedSegments[0].sequenceNumber)
        assertNull(tappedSegments[0].partIndex)
        assertEquals(HlsTapByteRange(offset = 256L, length = 1024L), tappedSegments[0].byteRange)
        assertArrayEquals(combinedMp4Bytes.copyOfRange(256, 1280), flattenTappedSegment(tappedSegments[0]))

        assertEquals(202L, tappedSegments[1].sequenceNumber)
        assertEquals(0, tappedSegments[1].partIndex)
        assertArrayEquals(part0Bytes, flattenTappedSegment(tappedSegments[1]))

        assertEquals(202L, tappedSegments[2].sequenceNumber)
        assertEquals(1, tappedSegments[2].partIndex)
        assertArrayEquals(hintPart1Bytes, flattenTappedSegment(tappedSegments[2]))
    }

    @Test
    fun `HlsStreamTapHub flags incompatible external demuxed EXT-X-MEDIA AUDIO and ignores audio-only playlists`() {
        val masterUrl = "https://cdn.example.com/master.m3u8"
        val videoPlaylistUrl = "https://cdn.example.com/video/index.m3u8"
        val audioPlaylistUrl = "https://cdn.example.com/audio/index.m3u8"
        val videoSegUrl = "https://cdn.example.com/video/v0.ts"
        val audioSegUrl = "https://cdn.example.com/audio/a0.aac"

        val masterText = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud_high",NAME="English",DEFAULT=YES,URI="audio/index.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="aud_high"
            video/index.m3u8
        """.trimIndent()

        val videoPlaylist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:1
            #EXTINF:2.0,
            v0.ts
        """.trimIndent()

        val audioPlaylist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:1
            #EXT-X-MAP:URI="audio_init.mp4"
            #EXTINF:2.0,
            a0.aac
        """.trimIndent()

        val resources = mapOf(
            masterUrl to FakeHlsResource(masterText.toByteArray(), "application/vnd.apple.mpegurl"),
            videoPlaylistUrl to FakeHlsResource(videoPlaylist.toByteArray(), "application/vnd.apple.mpegurl"),
            audioPlaylistUrl to FakeHlsResource(audioPlaylist.toByteArray(), "application/vnd.apple.mpegurl"),
            videoSegUrl to FakeHlsResource(ByteArray(188) { 0x47 }, "video/mp2t"),
            audioSegUrl to FakeHlsResource(ByteArray(128) { 0x11 }, "audio/aac")
        )

        val hub = HlsStreamTapHub()
        val formatEvents = ArrayList<Pair<Boolean, Boolean>>()
        val tappedSegments = ArrayList<HlsTappedSegment>()

        hub.attachListener(
            listener = object : HlsStreamTapListener {
                override fun onPlaylistFormatResolved(
                    sourceGeneration: Long,
                    usesFmp4InitMap: Boolean,
                    hasIncompatibleExternalAudio: Boolean,
                    sourceScopeRevision: Long
                ) {
                    formatEvents.add(usesFmp4InitMap to hasIncompatibleExternalAudio)
                }

                override fun onInitSegment(
                    sourceGeneration: Long,
                    cacheKey: String,
                    url: String,
                    byteRange: HlsTapByteRange?,
                    bytes: ByteArray,
                    sourceScopeRevision: Long,
                    initCommitVersion: Long
                ) = Unit

                override fun onMediaSegment(segment: HlsTappedSegment) {
                    tappedSegments.add(segment)
                }

                override fun onTapDetached(reason: String) = Unit
            },
            fallbackSourceGeneration = 1L
        )

        val teeFactory = TeeingHlsDataSource.Factory(
            delegateFactory = DataSource.Factory { FakeHlsUpstreamDataSource(resources) },
            hub = hub,
            sourceGeneration = 1L
        )

        readFully(teeFactory.createDataSource(), buildTestDataSpec(masterUrl))
        assertTrue(hub.hasIncompatibleExternalAudio)
        assertTrue(formatEvents.any { it.second })

        // External audio playlist must be ignored (must not flip usesFmp4InitMap to true!)
        readFully(teeFactory.createDataSource(), buildTestDataSpec(audioPlaylistUrl))
        assertFalse(hub.usesFmp4InitMap)

        readFully(teeFactory.createDataSource(), buildTestDataSpec(videoPlaylistUrl))
        readFully(teeFactory.createDataSource(), buildTestDataSpec(videoSegUrl))
        readFully(teeFactory.createDataSource(), buildTestDataSpec(audioSegUrl))

        // No unmuxed segments may be emitted when hasIncompatibleExternalAudio == true
        assertTrue(tappedSegments.isEmpty())
    }

    @Test
    fun `HlsStreamTapHub bounds EXT-X-MAP byte cache to 2 entries and delegates TransferListener events`() {
        val playlistUrl = "https://cdn.example.com/multi_init.m3u8"
        val init1Url = "https://cdn.example.com/init1.mp4"
        val init2Url = "https://cdn.example.com/init2.mp4"
        val init3Url = "https://cdn.example.com/init3.mp4"

        val playlist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:1
            #EXT-X-MAP:URI="init1.mp4"
            #EXTINF:2.0,
            s1.m4s
            #EXT-X-MAP:URI="init2.mp4"
            #EXTINF:2.0,
            s2.m4s
            #EXT-X-MAP:URI="init3.mp4"
            #EXTINF:2.0,
            s3.m4s
        """.trimIndent()

        val init1Bytes = byteArrayOf(1, 1, 1, 1)
        val init2Bytes = byteArrayOf(2, 2, 2, 2)
        val init3Bytes = byteArrayOf(3, 3, 3, 3)

        val resources = mapOf(
            playlistUrl to FakeHlsResource(playlist.toByteArray(), "application/vnd.apple.mpegurl"),
            init1Url to FakeHlsResource(init1Bytes, "video/mp4"),
            init2Url to FakeHlsResource(init2Bytes, "video/mp4"),
            init3Url to FakeHlsResource(init3Bytes, "video/mp4")
        )

        val hub = HlsStreamTapHub()
        val teeFactory = TeeingHlsDataSource.Factory(
            delegateFactory = DataSource.Factory { FakeHlsUpstreamDataSource(resources) },
            hub = hub,
            sourceGeneration = 9L
        )

        var transferredBytes = 0
        val transferListener = object : TransferListener {
            override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
            override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
            override fun onBytesTransferred(
                source: DataSource,
                dataSpec: DataSpec,
                isNetwork: Boolean,
                bytesTransferred: Int
            ) {
                transferredBytes += bytesTransferred
            }
            override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
        }

        val ds = teeFactory.createDataSource()
        ds.addTransferListener(transferListener)
        readFully(ds, buildTestDataSpec(playlistUrl))
        assertTrue(transferredBytes > 0)

        readFully(teeFactory.createDataSource(), buildTestDataSpec(init1Url))
        readFully(teeFactory.createDataSource(), buildTestDataSpec(init2Url))
        readFully(teeFactory.createDataSource(), buildTestDataSpec(init3Url))

        val bootLatest = hub.snapshotBootstrap()
        assertEquals(init3Url, bootLatest.initMapUrl)
        assertEquals(
            HlsStreamTapHub.buildScopedInitMapCacheKey(
                bootLatest.sourceScopeKey,
                bootLatest.sourceScopeRevision,
                init3Url
            ),
            bootLatest.initMapCacheKey
        )
        assertArrayEquals(init3Bytes, bootLatest.initMapBytes)

        // Reloading a playlist referencing init1.mp4 verifies init1 was evicted when init3 was cached (cap = 2)
        val revertToInit1 = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:4
            #EXT-X-MAP:URI="init1.mp4"
            #EXTINF:2.0,
            s4.m4s
        """.trimIndent()
        hub.onPlaylistLoaded(9L, playlistUrl, playlistUrl, revertToInit1)
        assertNull(hub.snapshotBootstrap().initMapBytes)

        // Meanwhile init2.mp4 is still retained in the 2-entry LRU cache!
        val revertToInit2 = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:5
            #EXT-X-MAP:URI="init2.mp4"
            #EXTINF:2.0,
            s5.m4s
        """.trimIndent()
        hub.onPlaylistLoaded(9L, playlistUrl, playlistUrl, revertToInit2)
        assertArrayEquals(init2Bytes, hub.snapshotBootstrap().initMapBytes)
    }

    // -------------------------------------------------------------------------
    // 3. StreamPlayerController LiveStreamTapProvider Tests
    // -------------------------------------------------------------------------

    private class FakeTapExoPlayer {
        val listeners = ArrayList<Player.Listener>()
        val analyticsListeners = ArrayList<AnalyticsListener>()
        var playWhenReady: Boolean = false
        var playbackState: Int = Player.STATE_IDLE
        var playbackSuppressionReason: Int = Player.PLAYBACK_SUPPRESSION_REASON_NONE
        var isPlayingFlag: Boolean = false
        var playbackParameters: PlaybackParameters = PlaybackParameters.DEFAULT
        var videoFrameMetadataListener: VideoFrameMetadataListener? = null

        fun emitState(state: Int) {
            playbackState = state
            ArrayList(listeners).forEach { it.onPlaybackStateChanged(state) }
        }

        fun emitIsPlaying(playing: Boolean) {
            isPlayingFlag = playing
            ArrayList(listeners).forEach { it.onIsPlayingChanged(playing) }
        }

        fun emitSuppression(reason: Int) {
            playbackSuppressionReason = reason
            if (reason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
                isPlayingFlag = false
            }
            ArrayList(listeners).forEach { it.onPlaybackSuppressionReasonChanged(reason) }
        }

        val proxy: ExoPlayer = Proxy.newProxyInstance(
            ExoPlayer::class.java.classLoader,
            arrayOf(ExoPlayer::class.java)
        ) { self, method, args ->
            when (method.name) {
                "addListener" -> {
                    (args?.getOrNull(0) as? Player.Listener)?.let { listeners.add(it) }
                    null
                }
                "removeListener" -> {
                    (args?.getOrNull(0) as? Player.Listener)?.let { listeners.remove(it) }
                    null
                }
                "addAnalyticsListener" -> {
                    (args?.getOrNull(0) as? AnalyticsListener)?.let { analyticsListeners.add(it) }
                    null
                }
                "removeAnalyticsListener" -> {
                    (args?.getOrNull(0) as? AnalyticsListener)?.let { analyticsListeners.remove(it) }
                    null
                }
                "setVideoFrameMetadataListener" -> {
                    videoFrameMetadataListener = args?.getOrNull(0) as? VideoFrameMetadataListener
                    null
                }
                "clearVideoFrameMetadataListener" -> {
                    videoFrameMetadataListener = null
                    null
                }
                "getPlayWhenReady" -> playWhenReady
                "setPlayWhenReady" -> {
                    playWhenReady = args?.getOrNull(0) as? Boolean ?: false
                    null
                }
                "getPlaybackState" -> playbackState
                "getPlaybackSuppressionReason" -> playbackSuppressionReason
                "isPlaying" -> isPlayingFlag
                "play" -> {
                    playWhenReady = true
                    isPlayingFlag = true
                    null
                }
                "pause" -> {
                    playWhenReady = false
                    isPlayingFlag = false
                    null
                }
                "getPlaybackParameters" -> playbackParameters
                "setPlaybackParameters" -> {
                    playbackParameters = (args?.getOrNull(0) as? PlaybackParameters) ?: PlaybackParameters.DEFAULT
                    null
                }
                "prepare" -> {
                    playbackState = Player.STATE_BUFFERING
                    null
                }
                "stop" -> {
                    isPlayingFlag = false
                    playbackState = Player.STATE_IDLE
                    null
                }
                "release" -> {
                    isPlayingFlag = false
                    playbackState = Player.STATE_IDLE
                    null
                }
                "equals" -> self === args?.getOrNull(0)
                "hashCode" -> System.identityHashCode(this)
                else -> when (method.returnType) {
                    Void.TYPE -> null
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    Float::class.javaPrimitiveType -> 0f
                    Double::class.javaPrimitiveType -> 0.0
                    else -> if (method.returnType.isAssignableFrom(ExoPlayer::class.java)) self else null
                }
            }
        } as ExoPlayer
    }

    private fun fakeMediaSource(): MediaSource = Proxy.newProxyInstance(
        MediaSource::class.java.classLoader,
        arrayOf(MediaSource::class.java)
    ) { self, method, args ->
        when (method.name) {
            "equals" -> self === args?.getOrNull(0)
            "hashCode" -> System.identityHashCode(self)
            else -> null
        }
    } as MediaSource

    private fun buildRoom(
        platform: Platform = Platform.HUYA,
        roomId: String = "lpl",
        realRoomId: String = "880205"
    ): LiveRoom = LiveRoom(
        platform = platform,
        roomId = roomId,
        realRoomId = realRoomId,
        title = "LPL Live",
        streamerName = "LPL"
    )

    private fun buildPlayableStream(
        platform: Platform = Platform.HUYA,
        roomId: String = "880205",
        realRoomId: String = "880205",
        url: String = "https://tx.flv.huya.com/live/lpl.flv",
        format: StreamFormat = StreamFormat.FLV,
        lineId: String = "tx"
    ): PlayableStream {
        val q = StreamQuality(id = "origin", name = "原画")
        val line = StreamLine(id = lineId, name = lineId.uppercase())
        return PlayableStream(
            platform = platform,
            roomId = roomId,
            realRoomId = realRoomId,
            qualities = listOf(q),
            lines = listOf(line),
            currentQuality = q,
            currentLine = line,
            url = url,
            format = format
        )
    }

    @Test
    fun flvFailoverUsesTheRequestedBackupForLongResumeAndTheNextStall() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val player = FakeTapExoPlayer()
        val prepared = mutableListOf<String>()
        val first = buildPlayableStream(url = "https://example.org/a.flv")
        val b = StreamCandidateUrl(StreamLine("b", "B"), "https://example.org/b.flv", StreamFormat.FLV)
        val c = StreamCandidateUrl(StreamLine("c", "C"), "https://example.org/c.flv", StreamFormat.FLV)
        val stream = first.copy(lines = first.lines + b.line + c.line, candidateUrls = listOf(b, c))
        val requests = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request.url.toString()
            Response.Builder().protocol(Protocol.HTTP_1_1)
                .request(request.newBuilder().url("https://cdn.example.org/redirected.flv").build())
                .code(if (request.url.toString() == first.url) 503 else 200)
                .message("test").body(flvHeader().toResponseBody()).build()
        }.build()
        val controller = StreamPlayerController(
            ContextWrapper(null), client, dispatcher, dispatcher,
            exoPlayerFactory = { player.proxy },
            mediaSourceBuilder = { _, candidate -> prepared += candidate.url; fakeMediaSource() },
            clockMs = { testScheduler.currentTime }
        )
        fun open() = controller.buildFlvDataSourceFactory(
            stream, StreamCandidateUrl(first.currentLine, first.url, StreamFormat.FLV),
            controller.currentPlaybackGeneration, controller.currentMediaSourceGeneration
        ).createDataSource().apply { open(buildTestDataSpec(first.url)) }
        try {
            controller.playStream(stream)
            open().close()
            runCurrent()
            assertEquals(listOf(first.url, b.url), requests)
            assertEquals(b.line, controller.activePlaybackLine.value)
            val recording = controller.recordingSource(buildRoom(), stream)
            assertEquals(b.url, recording.url)
            assertEquals(b.line, recording.currentLine)
            player.emitState(Player.STATE_READY)
            controller.pause()
            advanceTimeBy(5_000)
            controller.play()
            runCurrent()
            assertEquals(listOf(first.url, b.url), prepared)
            player.emitState(Player.STATE_READY)
            player.emitIsPlaying(true)
            player.emitState(Player.STATE_BUFFERING)
            advanceTimeBy(2_010)
            runCurrent()
            assertEquals(listOf(first.url, b.url, c.url), prepared)

            // An activation queued on the previous source cannot replace a new room's line.
            controller.playStream(stream)
            open().close()
            val next = buildPlayableStream(roomId = "2", realRoomId = "2", lineId = "next")
            controller.playStream(next)
            runCurrent()
            assertEquals(next.currentLine, controller.activePlaybackLine.value)
            assertEquals(next, controller.recordingSource(buildRoom(roomId = "2", realRoomId = "2"), next))
        } finally {
            controller.release()
        }
    }

    @Test
    fun flvCodecChangeDetachesOldRecordingAndOnlyAcceptsCompatibleReattachment() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val player = FakeTapExoPlayer()
        val controller = StreamPlayerController(
            ContextWrapper(null), OkHttpClient(), dispatcher, dispatcher,
            exoPlayerFactory = { player.proxy },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() },
            clockMs = { testScheduler.currentTime }
        )
        fun source(codec: String): PlayableStream {
            val line = StreamLine(codec, codec, videoCodec = codec)
            return buildPlayableStream(url = "https://cdn.example.org/$codec.flv")
                .copy(lines = listOf(line), currentLine = line)
        }
        val room = buildRoom()
        val avc = source("avc")
        val hevc = source("hevc")
        fun play(stream: PlayableStream) {
            controller.playStream(stream)
            player.emitState(Player.STATE_READY)
            player.emitIsPlaying(true)
        }
        try {
            play(avc)
            val original = checkNotNull(controller.attachFlvTap(room, avc, NoopFlvTapListener))
            play(hevc)
            assertFalse(original.subscription.isAttached)
            assertNull(controller.attachFlvTap(room, avc, NoopFlvTapListener))
            assertTrue(controller.isActivelyStreamingForTap(room, hevc))
            play(avc)
            assertNotNull(controller.attachFlvTap(room, avc, NoopFlvTapListener))
        } finally {
            controller.release()
        }
    }

    @Test
    fun activatedFlvRenewalRetainsFreshCandidatesAndHeadersAcrossDecoderRebuild() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        for (failPrimary in listOf(false, true)) {
            val initial = buildPlayableStream(url = "https://example.org/a.flv?s=old")
            val backup = StreamCandidateUrl(
                StreamLine("c", "C"), "https://example.org/c.flv?s=new", StreamFormat.FLV,
                headers = mapOf("X-Route" to "C")
            )
            val renewed = initial.copy(
                url = "https://example.org/a.flv?s=new", headers = mapOf("X-Version" to "new"),
                lines = initial.lines + backup.line, candidateUrls = listOf(backup)
            )
            val prepared = mutableListOf<StreamCandidateUrl>()
            val attempts = mutableListOf<String>()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                val url = request.url.toString()
                attempts += url
                val time = if (url == initial.url) 0L else 1_000L
                val bytes = flvHeader() + makeAvcSeqHeaderTag(time, 0x11, 0x22) +
                    makeAvcFrameTag(time + 40, keyframe = true) + makeAacTag(time + 45, false)
                Response.Builder().protocol(Protocol.HTTP_1_1).request(request)
                    .code(if (failPrimary && url == renewed.url) 503 else 200)
                    .message("test").body(bytes.toResponseBody()).build()
            }.build()
            val controller = StreamPlayerController(
                ContextWrapper(null), client, dispatcher, dispatcher,
                exoPlayerFactory = { FakeTapExoPlayer().proxy },
                mediaSourceBuilder = { _, candidate -> prepared += candidate; fakeMediaSource() },
                clockMs = { testScheduler.currentTime }
            )
            var calls = 0
            controller.playStream(initial, onRenewStream = { calls++; renewed })
            val source = controller.buildFlvDataSourceFactory(
                initial, prepared.single(), controller.currentPlaybackGeneration, controller.currentMediaSourceGeneration
            ).createDataSource()
            try {
                source.open(buildTestDataSpec(initial.url))
                runCurrent()
                assertEquals(initial, controller.currentStream.value)
                val buffer = ByteArray(4_096)
                for (i in 1..5) {
                    if (calls > 0) break
                    assertTrue(source.read(buffer, 0, buffer.size) > 0)
                }
                runCurrent()
                val expected = if (failPrimary) backup.url else renewed.url
                assertEquals(1, calls)
                assertEquals(expected, attempts.last())
                assertEquals(renewed, controller.currentStream.value)
                val route = controller.recordingSource(buildRoom(), initial)
                assertEquals(expected, route.url)
                assertEquals("new", route.headers["X-Version"])
                controller.setDecodeMode(DecodeMode.SOFTWARE_ONLY)
                assertEquals(2, prepared.size)
                assertEquals(expected, prepared.last().url)
                assertEquals("new", prepared.last().headers["X-Version"])
                if (failPrimary) assertEquals("C", prepared.last().headers["X-Route"])
            } finally {
                source.close()
                controller.release()
            }
        }
    }

    @Test
    fun mediaPauseDuringWatchdogRefreshKeepsTheOpenFlvReadable() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val player = FakeTapExoPlayer()
        val stream = buildPlayableStream()
        val payload = flvHeader() + makeScriptTag() + makeAvcFrameTag(20L, keyframe = true)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().protocol(Protocol.HTTP_1_1).request(chain.request())
                .code(200).message("OK").body(payload.toResponseBody()).build()
        }.build()
        val controller = StreamPlayerController(
            ContextWrapper(null), client, dispatcher, dispatcher,
            exoPlayerFactory = { player.proxy }, mediaSourceBuilder = { _, _ -> fakeMediaSource() },
            clockMs = { testScheduler.currentTime }
        )
        val renewal = kotlinx.coroutines.CompletableDeferred<PlayableStream>()
        var calls = 0
        controller.playStream(stream, onRenewStream = { calls++; renewal.await() })
        val generation = controller.currentPlaybackGeneration
        val source = controller.buildFlvDataSourceFactory(
            stream, StreamCandidateUrl(stream.currentLine, stream.url, StreamFormat.FLV),
            generation, controller.currentMediaSourceGeneration
        ).createDataSource()
        try {
            source.open(buildTestDataSpec(stream.url))
            player.emitState(Player.STATE_READY)
            player.emitIsPlaying(true)
            player.emitState(Player.STATE_BUFFERING)
            advanceTimeBy(2_010)
            runCurrent()
            assertEquals(1, calls)
            controller.setPlaybackFromMediaControl(false)
            advanceTimeBy(1_000)
            controller.setPlaybackFromMediaControl(true)
            renewal.complete(stream.copy(url = "https://example.org/late.flv"))
            runCurrent()
            assertEquals(generation, controller.currentPlaybackGeneration)
            assertEquals(stream, controller.currentStream.value)
            assertTrue(source.read(ByteArray(8), 0, 8) > 0)
        } finally {
            source.close()
            controller.release()
        }
    }

    @Test
    fun `StreamPlayerController FLV tap attaches mid-stream, survives same-room line switch and decode switch, and tracks active state`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val flvBodiesByUrl = ConcurrentHashMap<String, ByteArray>()

        val callFactory: Call.Factory = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                val payload = flvBodiesByUrl[request.url.toString()]
                    ?: throw IOException("Unexpected URL ${request.url}")
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(payload.toResponseBody("video/x-flv".toMediaType()))
                    .build()
            }
            .build()

        val players = ArrayList<FakeTapExoPlayer>()
        val createdFlvFactories = ArrayList<SeamlessFlvRenewalDataSource.Factory>()
        lateinit var controller: StreamPlayerController

        controller = StreamPlayerController(
            context = ContextWrapper(null),
            callFactory = callFactory,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            exoPlayerFactory = {
                FakeTapExoPlayer().also { players.add(it) }.proxy
            },
            mediaSourceBuilder = { baseStream, candidate ->
                if (!StreamPlayerController.isHlsCandidate(candidate)) {
                    createdFlvFactories.add(
                        controller.buildFlvDataSourceFactory(
                            baseStream = baseStream,
                            candidate = candidate,
                            playbackGen = controller.currentPlaybackGeneration,
                            sourceGen = controller.currentMediaSourceGeneration
                        )
                    )
                }
                fakeMediaSource()
            },
            clockMs = { testScheduler.currentTime + 1_000L }
        )

        try {
            val txUrl = "https://tx.flv.huya.com/live/880205.flv"
            val alUrl = "https://al.flv.huya.com/live/880205.flv"
            val swUrl = "https://al.flv.huya.com/live/880205.flv"

            val txBytes = flvHeader(flags = 0x01) +
                makeScriptTag(0L, 0x11) +
                makeAvcSeqHeaderTag(0L, 0x11, 0x22) +
                makeAacTag(0L, seqHeader = true, payloadByte = 0x01) +
                makeAvcFrameTag(40L, keyframe = true) +
                makeAacTag(45L, seqHeader = false, payloadByte = 0x02)

            val alBytes = flvHeader(flags = 0x05) +
                makeScriptTag(0L, 0x33) +
                makeAvcSeqHeaderTag(0L, 0x44, 0x55) +
                makeAacTag(0L, seqHeader = true, payloadByte = 0x09) +
                makeAvcFrameTag(100L, keyframe = true)

            flvBodiesByUrl[txUrl] = txBytes
            flvBodiesByUrl[alUrl] = alBytes

            // Room uses vanity roomId = "lpl", realRoomId = "880205"; stream uses roomId = "880205"
            val room = buildRoom(roomId = "lpl", realRoomId = "880205")
            val txStream = buildPlayableStream(roomId = "880205", realRoomId = "880205", url = txUrl, lineId = "tx")

            assertFalse(controller.isActivelyStreamingForTap(room, txStream))
            assertNull(controller.attachFlvTap(room, txStream, NoopFlvTapListener))

            controller.playStream(txStream)
            val player0 = players.single()
            player0.emitState(Player.STATE_READY)
            player0.emitIsPlaying(true)
            assertTrue(controller.isActivelyStreamingForTap(room, txStream))

            // Wrong room or HLS format attachment must return null without disturbing FLV playback
            val otherRoom = buildRoom(roomId = "other", realRoomId = "999999")
            val otherStream = buildPlayableStream(
                roomId = "other",
                realRoomId = "999999",
                url = "https://tx.flv.huya.com/live/999999.flv"
            )
            val hlsStreamSameRoom = buildPlayableStream(
                url = "https://tx.hls.huya.com/live/880205.m3u8",
                format = StreamFormat.HLS
            )
            assertFalse(controller.isActivelyStreamingForTap(otherRoom, otherStream))
            assertFalse(controller.isActivelyStreamingForTap(room, hlsStreamSameRoom))
            assertNull(controller.attachFlvTap(otherRoom, otherStream, NoopFlvTapListener))
            assertNull(controller.attachHlsTap(room, hlsStreamSameRoom, NoopHlsTapListener))

            // Simulate playback already pulling Segment 0 BEFORE user clicks Record
            val ds1 = createdFlvFactories.last().createDataSource()
            readFully(ds1, buildTestDataSpec(txUrl))

            val resets = ArrayList<FlvTapBootstrap>()
            val headers = ArrayList<Pair<Long, ByteArray>>()
            val tags = ArrayList<Pair<Long, Int>>()
            val detachReasons = ArrayList<String>()
            val tapListener = object : FlvStreamTapListener {
                override fun onSourceReset(bootstrap: FlvTapBootstrap) {
                    resets.add(bootstrap)
                }

                override fun onFlvHeader(sourceGeneration: Long, headerBytes: ByteArray) {
                    headers.add(sourceGeneration to headerBytes)
                }

                override fun onFlvTag(
                    sourceGeneration: Long,
                    raw: ByteArray,
                    type: Int,
                    timestampMs: Long,
                    ptsMs: Long,
                    isKeyframe: Boolean,
                    isSequenceHeader: Boolean,
                    segmentIndex: Int
                ) {
                    tags.add(sourceGeneration to type)
                }

                override fun onTapDetached(reason: String) {
                    detachReasons.add(reason)
                }
            }

            // Attach mid-stream: immediately receives patched 0x05 header + script + video/audio seq headers!
            val attachment = controller.attachFlvTap(room, txStream, tapListener)
            assertNotNull(attachment)
            assertTrue(attachment!!.subscription.isAttached)
            assertEquals(1L, attachment.initialBootstrap.sourceGeneration)
            assertEquals(0x05, attachment.initialBootstrap.flvHeaderBytes!![4].toInt() and 0xFF)
            assertNotNull(attachment.initialBootstrap.scriptTagRaw)
            assertNotNull(attachment.initialBootstrap.videoSeqHeaderTagRaw)
            assertNotNull(attachment.initialBootstrap.audioSeqHeaderTagRaw)
            assertTrue(attachment.initialBootstrap.hasVideoTrack)
            assertTrue(attachment.initialBootstrap.hasAudioTrack)
            assertEquals(txUrl, attachment.latestStream()?.url)

            // Pause -> isActivelyStreamingForTap turns false; Play -> returns true
            controller.pause()
            assertFalse(controller.isActivelyStreamingForTap(room, txStream))
            advanceTimeBy(500L)
            controller.play()
            assertTrue(controller.isActivelyStreamingForTap(room, txStream))

            // Transient audio-focus loss (phone call) -> isActivelyStreamingForTap turns false until focus returns
            player0.emitSuppression(Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS)
            assertFalse(controller.isActivelyStreamingForTap(room, txStream))
            advanceTimeBy(6_000L) // >= 4.5s triggers resyncLiveEdgePreservingSelection on focus gain
            player0.emitSuppression(Player.PLAYBACK_SUPPRESSION_REASON_NONE)
            runCurrent()
            assertTrue(controller.isActivelyStreamingForTap(room, txStream))
            assertTrue(attachment.subscription.isAttached)
            assertTrue(detachReasons.isEmpty())

            // Same-room CDN line switch (TX -> AL) must keep tap attached, bump generation, and fire onSourceReset!
            val alStream = buildPlayableStream(roomId = "lpl", realRoomId = "880205", url = alUrl, lineId = "al")
            controller.playStream(alStream)
            assertTrue(attachment.subscription.isAttached)
            assertTrue(detachReasons.isEmpty())
            val genAfterLineSwitch = controller.currentMediaSourceGeneration
            assertTrue(genAfterLineSwitch > 1L)

            // Reading from stale ds1 (generation 1) must NOT leak tags into new generation
            val tagsBeforeNewSource = tags.size
            val dsAl = createdFlvFactories.last().createDataSource()
            readFully(dsAl, buildTestDataSpec(alUrl))
            assertEquals(alUrl, attachment.latestStream()?.url)

            assertEquals(1, resets.size)
            assertEquals(genAfterLineSwitch, resets.single().sourceGeneration)
            assertEquals(1, headers.size)
            assertEquals(genAfterLineSwitch, headers.single().first)
            assertTrue(tags.size > tagsBeforeNewSource)
            assertTrue(tags.all { it.first == genAfterLineSwitch })

            // Runtime decode mode switch (HW -> SW) must also keep tap attached!
            flvBodiesByUrl[swUrl] = alBytes
            controller.setDecodeMode(DecodeMode.SOFTWARE_ONLY)
            assertTrue(attachment.subscription.isAttached)
            assertTrue(detachReasons.isEmpty())
            val genAfterDecodeSwitch = controller.currentMediaSourceGeneration
            assertTrue(genAfterDecodeSwitch > genAfterLineSwitch)
            readFully(createdFlvFactories.last().createDataSource(), buildTestDataSpec(swUrl))
            assertEquals(2, resets.size)
            assertEquals(genAfterDecodeSwitch, resets.last().sourceGeneration)

            // Switching container format (FLV -> HLS) in the SAME room must detach the FLV tap!
            controller.playStream(hlsStreamSameRoom)
            assertFalse(attachment.subscription.isAttached)
            assertEquals(alUrl, attachment.latestStream()?.url)
            assertEquals(hlsStreamSameRoom, controller.recordingSource(room, hlsStreamSameRoom))
            assertEquals(listOf(StreamPlayerController.REASON_TAP_DETACHED_FORMAT_CHANGED), detachReasons)
        } finally {
            controller.release()
        }
    }

    @Test
    fun `StreamPlayerController HLS tap survives same-room reload and detaches with cache purge on room change and stop`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val playlist1Url = "https://edge1.kick.com/hls/xqc/1080p.m3u8"
        val playlist2Url = "https://edge2.kick.com/hls/xqc/1080p.m3u8"
        val initUrl = "https://edge1.kick.com/hls/xqc/init.mp4"
        val seg1Url = "https://edge1.kick.com/hls/xqc/seg1.m4s"
        val seg2Url = "https://edge2.kick.com/hls/xqc/seg2.m4s"

        val playlist1 = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:1
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:2.0,
            seg1.m4s
        """.trimIndent()

        val playlist2 = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:2
            #EXT-X-MAP:URI="https://edge1.kick.com/hls/xqc/init.mp4"
            #EXTINF:2.0,
            seg2.m4s
        """.trimIndent()

        val initBytes = byteArrayOf(0, 0, 0, 16, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte())
        val seg1Bytes = ByteArray(1024) { 0x1A }
        val seg2Bytes = ByteArray(2048) { 0x2B }

        val resources = mapOf(
            playlist1Url to FakeHlsResource(playlist1.toByteArray(), "application/vnd.apple.mpegurl"),
            playlist2Url to FakeHlsResource(playlist2.toByteArray(), "application/vnd.apple.mpegurl"),
            initUrl to FakeHlsResource(initBytes, "video/mp4"),
            seg1Url to FakeHlsResource(seg1Bytes, "video/iso.segment"),
            seg2Url to FakeHlsResource(seg2Bytes, "video/iso.segment")
        )

        val createdHlsFactories = ArrayList<DataSource.Factory>()
        lateinit var controller: StreamPlayerController
        controller = StreamPlayerController(
            context = ContextWrapper(null),
            callFactory = Call.Factory { throw UnsupportedOperationException() },
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            exoPlayerFactory = { FakeTapExoPlayer().proxy },
            mediaSourceBuilder = { baseStream, candidate ->
                if (StreamPlayerController.isHlsCandidate(candidate)) {
                    createdHlsFactories.add(
                        controller.buildHlsDataSourceFactory(
                            baseStream = baseStream,
                            candidate = candidate,
                            sourceGen = controller.currentMediaSourceGeneration,
                            upstreamFactoryOverride = DataSource.Factory { FakeHlsUpstreamDataSource(resources) }
                        )
                    )
                }
                fakeMediaSource()
            },
            clockMs = { testScheduler.currentTime + 1_000L }
        )

        try {
            val roomXqc = LiveRoom(platform = Platform.KICK, roomId = "xqc", title = "xQc", streamerName = "xQc")
        val stream1 = buildPlayableStream(
            platform = Platform.KICK,
            roomId = "xqc",
            realRoomId = "xqc",
            url = playlist1Url,
            format = StreamFormat.HLS,
            lineId = "edge1"
        )

        controller.playStream(stream1)
        val hlsFactory1 = createdHlsFactories.last()

        // ExoPlayer loads playlist1 + init.mp4 BEFORE tap attaches
        readFully(hlsFactory1.createDataSource(), buildTestDataSpec(playlist1Url))
        readFully(hlsFactory1.createDataSource(), buildTestDataSpec(initUrl))

        val tappedSegments = ArrayList<HlsTappedSegment>()
        val detachReasons = ArrayList<String>()
        val hlsListener = object : HlsStreamTapListener {
            override fun onPlaylistFormatResolved(
                sourceGeneration: Long,
                usesFmp4InitMap: Boolean,
                hasIncompatibleExternalAudio: Boolean,
                sourceScopeRevision: Long
            ) = Unit

            override fun onInitSegment(
                sourceGeneration: Long,
                cacheKey: String,
                url: String,
                byteRange: HlsTapByteRange?,
                bytes: ByteArray,
                sourceScopeRevision: Long,
                initCommitVersion: Long
            ) = Unit

            override fun onMediaSegment(segment: HlsTappedSegment) {
                tappedSegments.add(segment)
            }

            override fun onTapDetached(reason: String) {
                detachReasons.add(reason)
            }
        }

        val attachment = controller.attachHlsTap(roomXqc, stream1, hlsListener)
        assertNotNull(attachment)
        assertTrue(attachment!!.subscription.isAttached)
        assertArrayEquals(initBytes, attachment.initialBootstrap.initMapBytes)

        readFully(hlsFactory1.createDataSource(), buildTestDataSpec(seg1Url))
        assertEquals(1, tappedSegments.size)
        assertEquals(1L, tappedSegments[0].sourceGeneration)

        // Same-room line switch to edge2 -> keeps HLS tap attached and advances sourceGeneration!
        val stream2 = stream1.copy(url = playlist2Url, currentLine = StreamLine("edge2", "EDGE2"))
        controller.playStream(stream2)
        assertTrue(attachment.subscription.isAttached)
        assertTrue(detachReasons.isEmpty())

        val hlsFactory2 = createdHlsFactories.last()
        // Stale factory 1 segment must be ignored after generation advance
        readFully(hlsFactory1.createDataSource(), buildTestDataSpec(seg1Url))
        assertEquals(1, tappedSegments.size)

        readFully(hlsFactory2.createDataSource(), buildTestDataSpec(playlist2Url))
        readFully(hlsFactory2.createDataSource(), buildTestDataSpec(seg2Url))
        assertEquals(2, tappedSegments.size)
        assertEquals(2L, tappedSegments[1].sourceGeneration)
        assertEquals(2L, tappedSegments[1].sequenceNumber)

        // Switching to a DIFFERENT room detaches tap and purges HlsStreamTapHub cached init bytes
        val otherStream = buildPlayableStream(
            platform = Platform.KICK,
            roomId = "caedrel",
            realRoomId = "caedrel",
            url = "https://edge1.kick.com/hls/caedrel/1080p.m3u8",
            format = StreamFormat.HLS
        )
        controller.playStream(otherStream)
        assertFalse(attachment.subscription.isAttached)
        assertEquals(listOf(StreamPlayerController.REASON_TAP_DETACHED_ROOM_CHANGED), detachReasons)
        assertNull(controller.hlsTapHub.snapshotBootstrap().initMapBytes)

        // Re-attach on new room and verify stop() detaches cleanly
        val roomCaedrel = LiveRoom(platform = Platform.KICK, roomId = "caedrel", title = "Caedrel", streamerName = "Caedrel")
        val stopDetachReasons = ArrayList<String>()
        val attach2 = controller.attachHlsTap(
            roomCaedrel,
            otherStream,
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onTapDetached(reason: String) {
                    stopDetachReasons.add(reason)
                }
            }
        )
        assertNotNull(attach2)
            controller.stop()
            assertFalse(attach2!!.subscription.isAttached)
            assertEquals(listOf(StreamPlayerController.REASON_TAP_DETACHED_STOPPED), stopDetachReasons)
        } finally {
            controller.release()
        }
    }

    @Test
    fun hlsTapHub_rejectsMidSegmentSubrangeRetriesAndDoesNotAliasSharedPathQueryFragments() {
        val hub = HlsStreamTapHub()
        val playlistUrl = "https://cdn.example.com/live/index.m3u8"
        val initUrl = "https://cdn.example.com/live/fragment.mp4?part=init"
        val seg101Url = "https://cdn.example.com/live/fragment.mp4?part=101"
        val seg102Url = "https://cdn.example.com/live/ranged.mp4"

        val initBytes = "FTYP_MOOV_INIT_HEADER_BYTES_1234567890".toByteArray()
        val seg101Bytes = ByteArray(1024) { (it and 0xFF).toByte() }
        val rangedPoolBytes = ByteArray(2048) { ((it * 7) and 0xFF).toByte() }

        val playlistText = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:101
            #EXT-X-MAP:URI="fragment.mp4?part=init"
            #EXTINF:2.0,
            fragment.mp4?part=101
            #EXTINF:2.0,
            #EXT-X-BYTERANGE:1000@200
            ranged.mp4
            #EXT-X-PRELOAD-HINT:TYPE=PART,URI="ranged.mp4",BYTERANGE-START=1200
        """.trimIndent()

        val upstreamFactory = DataSource.Factory {
            FakeHlsUpstreamDataSource(
                mapOf(
                    playlistUrl to FakeHlsResource(playlistText.toByteArray(), contentType = "application/vnd.apple.mpegurl"),
                    initUrl to FakeHlsResource(initBytes, contentType = "video/mp4"),
                    seg101Url to FakeHlsResource(seg101Bytes, contentType = "video/mp4"),
                    seg102Url to FakeHlsResource(rangedPoolBytes, contentType = "video/mp4")
                )
            )
        }
        val teeFactory = TeeingHlsDataSource.Factory(upstreamFactory, hub, sourceGeneration = 1L)

        // 1. Fetch playlist + full init map + unattached media segment on shared `/live/fragment.mp4` path
        readFully(teeFactory.createDataSource(), buildTestDataSpec(playlistUrl))
        // Mid-init subrange retry (`position > 0, length == LENGTH_UNSET`) must NEVER poison init cache!
        readFully(teeFactory.createDataSource(), buildTestDataSpec(initUrl, position = 8L))
        assertNull(hub.snapshotBootstrap(1L).initMapBytes)

        // Full init read caches exact `ftyp+moov` bytes
        readFully(teeFactory.createDataSource(), buildTestDataSpec(initUrl, position = 0L))
        assertArrayEquals(initBytes, hub.snapshotBootstrap(1L).initMapBytes)

        // Unattached read of `fragment.mp4?part=101` must NOT overwrite cached `fragment.mp4?part=init`!
        readFully(teeFactory.createDataSource(), buildTestDataSpec(seg101Url, position = 0L))
        assertArrayEquals(initBytes, hub.snapshotBootstrap(1L).initMapBytes)

        // 2. Attach listener and verify subrange resume retries are rejected while full reads succeed
        val emittedInits = ArrayList<ByteArray>()
        val emittedMedia = ArrayList<HlsTappedSegment>()
        hub.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onInitSegment(
                    sourceGeneration: Long,
                    cacheKey: String,
                    url: String,
                    byteRange: HlsTapByteRange?,
                    bytes: ByteArray,
                    sourceScopeRevision: Long,
                    initCommitVersion: Long
                ) {
                    emittedInits.add(bytes)
                }

                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emittedMedia.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )

        // Un-ranged mid-segment resume retry (`dataSpec.subrange(256)`) -> must NOT emit headless tail!
        readFully(teeFactory.createDataSource(), buildTestDataSpec(seg101Url, position = 256L))
        assertTrue(emittedMedia.isEmpty())
        assertTrue(emittedInits.isEmpty())

        // Shifted byte-range resume retry (`offset = 200 + 100 = 300, length = 900`) -> must NOT emit headless tail!
        readFully(teeFactory.createDataSource(), buildTestDataSpec(seg102Url, position = 300L, length = 900L))
        assertTrue(emittedMedia.isEmpty())

        // Full clean reads of `fragment.mp4?part=101` and `#EXT-X-BYTERANGE:1000@200` emit exact segments!
        readFully(teeFactory.createDataSource(), buildTestDataSpec(seg101Url, position = 0L))
        readFully(teeFactory.createDataSource(), buildTestDataSpec(seg102Url, position = 200L, length = 1000L))
        assertEquals(2, emittedMedia.size)
        assertEquals(101L, emittedMedia[0].sequenceNumber)
        assertEquals(1024, emittedMedia[0].totalBytes)
        assertEquals(102L, emittedMedia[1].sequenceNumber)
        assertEquals(1000, emittedMedia[1].totalBytes)
    }

    @Test
    fun flvTagSplicer_releaseTransientBuffers_preservesBootstrapHeaders() {
        val splicer = FlvTagSplicer()
        val script = makeScriptTag(0L, 0x2A)
        val vSeq = makeAvcSeqHeaderTag(0L, 0x11, 0x22)
        val aSeq = makeAacTag(0L, seqHeader = true, payloadByte = 0x33)
        val key = makeAvcFrameTag(100L, keyframe = true)
        val full = flvHeader(0x01) + script + vSeq + aSeq + key

        splicer.processChunk(full, 0, full.size, ByteArrayOutputStream())
        splicer.releaseTransientBuffers()

        val snap = splicer.snapshotBootstrap(sourceGeneration = 7L)
        assertEquals(7L, snap.sourceGeneration)
        assertNotNull(snap.flvHeaderBytes)
        assertEquals(0x05, snap.flvHeaderBytes!![4].toInt() and 0xFF)
        assertArrayEquals(script, snap.scriptTagRaw)
        assertArrayEquals(vSeq, snap.videoSeqHeaderTagRaw)
        assertArrayEquals(aSeq, snap.audioSeqHeaderTagRaw)
        assertTrue(snap.hasVideoTrack)
        assertTrue(snap.hasAudioTrack)
    }

    @Test
    fun flvTagSplicer_onTagSliceEmitted_deliversExactBytesAcrossCompactWithoutCorruptingCopiedTapPayloads() {
        val copiedPayloads = ArrayList<ByteArray>()
        val splicer = FlvTagSplicer(
            enableAvSync = false,
            onTagSliceEmitted = { buffer, offset, length, _, _, _, _, _ ->
                // Simulates StreamPlayerController copying only when activeFlvTapListener != null
                copiedPayloads.add(buffer.copyOfRange(offset, offset + length))
            }
        )

        val out = ByteArrayOutputStream()
        val seg = ByteArrayOutputStream().apply {
            write(flvHeader(0x05))
            write(makeAvcSeqHeaderTag(0L, 0x11, 0x22))
            write(makeAacTag(0L, seqHeader = true, payloadByte = 0x33))
            for (i in 0 until 6) {
                val frameBytes = ByteArray(40 * 1024) { idx -> ((i * 17 + idx) and 0xFF).toByte() }
                write(makeAvcFrameTag(timestampMs = (i + 1) * 33L, keyframe = i == 0, naluPayload = frameBytes))
            }
        }.toByteArray()

        var pos = 0
        while (pos < seg.size) {
            val chunkLen = minOf(19 * 1024, seg.size - pos)
            splicer.processChunk(seg, pos, chunkLen, out)
            pos += chunkLen
        }

        val demuxedOut = ArrayList<FlvTag>()
        val verifyDemux = FlvDemuxer()
        verifyDemux.push(out.toByteArray())
        while (true) {
            demuxedOut.add(verifyDemux.nextTag() ?: break)
        }

        assertEquals(demuxedOut.size, copiedPayloads.size)
        for (i in demuxedOut.indices) {
            assertArrayEquals("Copied tap tag #$i must remain identical after compact()", demuxedOut[i].raw, copiedPayloads[i])
        }
    }

    @Test
    fun `FlvTagSplicer publishes atomic bootstrap snapshots and HlsStreamTapHub maintains O1 cross-host lookup across LRU eviction`() {
        val splicer = FlvTagSplicer(enableAvSync = false)
        // Before any header arrives, bootstrap snapshot is empty
        val emptyBoot = splicer.snapshotBootstrap(sourceGeneration = 3L)
        assertNull(emptyBoot.flvHeaderBytes)
        assertNull(emptyBoot.videoSeqHeaderTagRaw)
        assertNull(emptyBoot.audioSeqHeaderTagRaw)

        // Feed only the 13-byte 0x01 header (still probing for missing 0x04 audio flag)
        splicer.processChunk(flvHeader(flags = 0x01), out = ByteArrayOutputStream())
        assertNull(
            "While 0x01 header is buffered probing for audio track, snapshotBootstrap must not leak unpatched header",
            splicer.snapshotBootstrap(3L).flvHeaderBytes
        )

        // Now feed script + videoSeq + audioSeq + keyframe -> header flushes as 0x05 together with all sequence headers
        val scriptA = makeScriptTag(timestampMs = 0L, marker = 0x31)
        val videoSeqA = makeAvcSeqHeaderTag(timestampMs = 0L, spsByte = 0x41, ppsByte = 0x51)
        val audioSeqA = makeAacTag(timestampMs = 0L, seqHeader = true, payloadByte = 0x61)
        val keyA = makeAvcFrameTag(timestampMs = 33L, keyframe = true)
        splicer.processChunk(scriptA + videoSeqA + audioSeqA + keyA, out = ByteArrayOutputStream())

        val bootA = splicer.snapshotBootstrap(3L)
        assertNotNull(bootA.flvHeaderBytes)
        assertEquals(0x05, bootA.flvHeaderBytes!![4].toInt() and 0xFF)
        assertArrayEquals(scriptA, bootA.scriptTagRaw)
        assertArrayEquals(videoSeqA, bootA.videoSeqHeaderTagRaw)
        assertArrayEquals(audioSeqA, bootA.audioSeqHeaderTagRaw)

        // HlsStreamTapHub O(1) cross-host path+query lookup & LRU eviction past MAX_REGISTERED_MEDIA_SEGMENTS (192)
        val hub = HlsStreamTapHub()
        hub.ensureInitialSourceGeneration(1L)
        val playlistBody = buildString {
            appendLine("#EXTM3U")
            appendLine("#EXT-X-VERSION:3")
            appendLine("#EXT-X-TARGETDURATION:2")
            appendLine("#EXT-X-MEDIA-SEQUENCE:0")
            for (seq in 0 until 210) {
                appendLine("#EXTINF:2.0,")
                appendLine("seg_$seq.ts?seq=$seq")
            }
        }
        hub.onPlaylistLoaded(
            sourceGeneration = 1L,
            requestUrl = "https://primary.cdn.example.com/live/index.m3u8",
            resolvedUrl = "https://primary.cdn.example.com/live/index.m3u8",
            rawText = playlistBody
        )

        // Oldest 18 segments (0..17) were evicted past 192 capacity -> must be absent from both exact and cross-host indices!
        assertFalse(
            hub.isKnownMediaSegment(
                requestUrl = "https://primary.cdn.example.com/live/seg_0.ts?seq=0",
                resolvedUrl = "https://primary.cdn.example.com/live/seg_0.ts?seq=0"
            )
        )
        assertFalse(
            hub.isKnownMediaSegment(
                requestUrl = "https://redirect.cdn.example.com/live/seg_17.ts?seq=17",
                resolvedUrl = "https://redirect.cdn.example.com/live/seg_17.ts?seq=17"
            )
        )

        // Retained segments (18..209) resolve in O(1) across cross-host CDN redirects via registeredMediaPathQueries!
        assertTrue(
            hub.isKnownMediaSegment(
                requestUrl = "https://redirect.cdn.example.com/live/seg_18.ts?seq=18",
                resolvedUrl = "https://redirect.cdn.example.com/live/seg_18.ts?seq=18"
            )
        )
        val seg209 = hub.findMediaSegment(
            requestUrl = "https://edge-alt.cdn.example.com/live/seg_209.ts?seq=209",
            resolvedUrl = "https://edge-alt.cdn.example.com/live/seg_209.ts?seq=209",
            byteRange = null
        )
        assertNotNull(seg209)
        assertEquals(209L, seg209?.sequenceNumber)
    }

    @Test
    fun `TeeingHlsDataSource validates HTTP 206 Content-Range offset, missing header, unary signs, and HTTP 200 mismatch`() {
        val hub = HlsStreamTapHub()
        val baseUrl = "https://cdn-cr.example.com/live"
        val playlist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:1
            #EXTINF:1.0,
            #EXT-X-BYTERANGE:3@3
            blob.ts
        """.trimIndent()

        var nextResponseCode = 206
        var nextResponseHeaders: Map<String, List<String>> = emptyMap()
        var nextBody: ByteArray = "BBB".toByteArray()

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
                        data = playlist.toByteArray()
                    } else {
                        code = nextResponseCode
                        headers = nextResponseHeaders
                        data = nextBody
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

        val teeFactory = TeeingHlsDataSource.Factory(fakeHttpFactory, hub, sourceGeneration = 1L)
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/index.m3u8"))

        val committed = ArrayList<HlsTappedSegment>()
        val dropped = ArrayList<String>()
        hub.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    committed.add(segment)
                }

                override fun onMediaSegmentDropped(
                    sourceGeneration: Long,
                    reason: String,
                    sourceScopeRevision: Long
                ) {
                    dropped.add(reason)
                }
            },
            fallbackSourceGeneration = 1L
        )

        // 1. HTTP 206 with wrong offset (0-2/9 instead of 3-5/9) despite matching length 3 -> drop, do NOT commit!
        nextResponseCode = 206
        nextResponseHeaders = mapOf("Content-Range" to listOf("bytes 0-2/9"))
        nextBody = "AAA".toByteArray()
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/blob.ts", position = 3L, length = 3L))
        assertEquals(0, committed.size)
        assertEquals(1, dropped.size)

        // 2. HTTP 206 missing Content-Range -> drop, do NOT commit!
        nextResponseCode = 206
        nextResponseHeaders = emptyMap()
        nextBody = "XXX".toByteArray()
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/blob.ts", position = 3L, length = 3L))
        assertEquals(0, committed.size)
        assertEquals(2, dropped.size)

        // 3. HTTP 206 with unary '+' in Content-Range -> drop, do NOT commit!
        nextResponseCode = 206
        nextResponseHeaders = mapOf("Content-Range" to listOf("bytes +3-5/+9"))
        nextBody = "BBB".toByteArray()
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/blob.ts", position = 3L, length = 3L))
        assertEquals(0, committed.size)
        assertEquals(3, dropped.size)

        // 4. HTTP 206 with duplicate Content-Range headers -> drop, do NOT commit!
        nextResponseCode = 206
        nextResponseHeaders = mapOf("Content-Range" to listOf("bytes 3-5/9", "bytes 0-2/9"))
        nextBody = "BBB".toByteArray()
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/blob.ts", position = 3L, length = 3L))
        assertEquals(0, committed.size)
        assertEquals(4, dropped.size)

        // 5. HTTP 200 with mismatched Content-Range -> drop, do NOT commit!
        nextResponseCode = 200
        nextResponseHeaders = mapOf("Content-Range" to listOf("bytes 0-2/9"))
        nextBody = "AAA".toByteArray()
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/blob.ts", position = 3L, length = 3L))
        assertEquals(0, committed.size)
        assertEquals(5, dropped.size)

        // 6. Positive control: HTTP 206 with valid Content-Range: bytes 3-5/9 -> commits cleanly!
        nextResponseCode = 206
        nextResponseHeaders = mapOf("Content-Range" to listOf("bytes 3-5/9"))
        nextBody = "BBB".toByteArray()
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/blob.ts", position = 3L, length = 3L))
        assertEquals(1, committed.size)
        assertEquals(5, dropped.size)
        assertArrayEquals("BBB".toByteArray(), flattenTappedSegment(committed.single()))
    }

    @Test
    fun `HlsStreamTapHub detachListener waits for in-flight callback and supports reentrant detach without deadlock`() {
        val hub = HlsStreamTapHub()
        val baseUrl = "https://cdn-sync.example.com/live"
        val playlist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:1
            #EXTINF:1.0,
            seg1.ts
            #EXTINF:1.0,
            seg2.ts
        """.trimIndent()
        val resources = mapOf(
            "$baseUrl/index.m3u8" to FakeHlsResource(playlist.toByteArray(), "application/vnd.apple.mpegurl"),
            "$baseUrl/seg1.ts" to FakeHlsResource("SEG1".toByteArray(), "video/mp2t"),
            "$baseUrl/seg2.ts" to FakeHlsResource("SEG2".toByteArray(), "video/mp2t")
        )
        val teeFactory = TeeingHlsDataSource.Factory(
            delegateFactory = DataSource.Factory { FakeHlsUpstreamDataSource(resources) },
            hub = hub,
            sourceGeneration = 1L
        )
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/index.m3u8"))

        // 1. Cross-thread detach waits for in-flight callback to complete
        val callbackEntered = CountDownLatch(1)
        val allowCallbackFinish = CountDownLatch(1)
        val callbackCompleted = AtomicBoolean(false)
        val detachReturnedBeforeCallbackCompleted = AtomicBoolean(false)

        val listener = object : HlsStreamTapListener by NoopHlsTapListener {
            override fun onMediaSegment(segment: HlsTappedSegment) {
                callbackEntered.countDown()
                allowCallbackFinish.await(3, TimeUnit.SECONDS)
                callbackCompleted.set(true)
            }
        }
        hub.attachListener(listener, fallbackSourceGeneration = 1L)

        val producer = Thread {
            readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/seg1.ts"))
        }
        producer.start()
        assertTrue(callbackEntered.await(2, TimeUnit.SECONDS))

        val detachFinished = CountDownLatch(1)
        val detacher = Thread {
            hub.detachListener(listener)
            if (!callbackCompleted.get()) {
                detachReturnedBeforeCallbackCompleted.set(true)
            }
            detachFinished.countDown()
        }
        detacher.start()
        assertFalse("detachListener must remain blocked while callback is in flight", detachFinished.await(100, TimeUnit.MILLISECONDS))

        allowCallbackFinish.countDown()
        assertTrue("detachListener must return promptly after callback completes", detachFinished.await(2, TimeUnit.SECONDS))
        producer.join(2_000L)
        detacher.join(2_000L)
        assertTrue(callbackCompleted.get())
        assertFalse("detachListener must NEVER return before in-flight callback finishes", detachReturnedBeforeCallbackCompleted.get())

        // 2. Reentrant detachListener from inside callback must NEVER deadlock!
        val reentrantDone = AtomicBoolean(false)
        lateinit var reentrantListener: HlsStreamTapListener
        reentrantListener = object : HlsStreamTapListener by NoopHlsTapListener {
            override fun onMediaSegment(segment: HlsTappedSegment) {
                hub.detachListener(reentrantListener)
                reentrantDone.set(true)
            }
        }
        hub.attachListener(reentrantListener, fallbackSourceGeneration = 1L)
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/seg2.ts"))
        assertTrue(reentrantDone.get())
        assertNull(hub.activeListener)
    }

    @Test
    fun `StreamPlayerController propagates PlayableStream hasExternalDemuxedAudio to HlsStreamTapHub`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        lateinit var controller: StreamPlayerController
        controller = StreamPlayerController(
            context = ContextWrapper(null),
            callFactory = Call.Factory { throw UnsupportedOperationException() },
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            exoPlayerFactory = { FakeTapExoPlayer().proxy },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() },
            clockMs = { testScheduler.currentTime + 1_000L }
        )
        try {
            val demuxedStream = buildPlayableStream(
                platform = Platform.TWITCH,
                roomId = "demux_room",
                realRoomId = "demux_room",
                url = "https://cdn.example.com/live/variant_video_only.m3u8",
                format = StreamFormat.HLS
            ).copy(hasExternalDemuxedAudio = true)

            val ordered = StreamPlayerController.buildOrderedCandidates(demuxedStream)
            assertTrue(ordered.single().hasExternalDemuxedAudio)

            controller.playStream(demuxedStream)
            assertTrue(
                "HlsStreamTapHub must flag hasIncompatibleExternalAudio immediately for pre-resolved demuxed stream",
                controller.hlsTapHub.hasIncompatibleExternalAudio
            )
        } finally {
            controller.release()
        }
    }

    @Test
    fun `concurrent close and player detach share completion barrier for both HLS and FLV taps`() = runTest {
        // --- 1. Production StreamPlayerController HLS subscription close() racing with concurrent close() and stop() ---
        val dispatcherHls = StandardTestDispatcher(testScheduler)
        val fakeExoHls = FakeTapExoPlayer()
        val hlsController = StreamPlayerController(
            context = ContextWrapper(null),
            callFactory = Call.Factory { throw UnsupportedOperationException() },
            mainDispatcher = dispatcherHls,
            ioDispatcher = dispatcherHls,
            exoPlayerFactory = { fakeExoHls.proxy },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() },
            clockMs = { testScheduler.currentTime + 1_000L }
        )
        try {
            val baseUrl = "https://cdn-hls-barrier.example.com/live"
            val room = buildRoom(platform = Platform.TWITCH, roomId = "hls_barrier", realRoomId = "hls_barrier")
            val stream = buildPlayableStream(
                platform = Platform.TWITCH,
                roomId = "hls_barrier",
                realRoomId = "hls_barrier",
                url = "$baseUrl/index.m3u8",
                format = StreamFormat.HLS
            )
            hlsController.playStream(stream)
            fakeExoHls.playWhenReady = true
            fakeExoHls.emitState(Player.STATE_READY)

            val sourceGen = hlsController.currentMediaSourceGeneration
            val playlist = """
                #EXTM3U
                #EXT-X-TARGETDURATION:1
                #EXT-X-MEDIA-SEQUENCE:1
                #EXTINF:1.0,
                seg1.ts
                #EXTINF:1.0,
                seg2.ts
            """.trimIndent()
            val resources = mapOf(
                "$baseUrl/index.m3u8" to FakeHlsResource(playlist.toByteArray(), "application/vnd.apple.mpegurl"),
                "$baseUrl/seg1.ts" to FakeHlsResource("A|".toByteArray(), "video/mp2t"),
                "$baseUrl/seg2.ts" to FakeHlsResource("B".toByteArray(), "video/mp2t")
            )
            val teeFactory = TeeingHlsDataSource.Factory(
                delegateFactory = DataSource.Factory { FakeHlsUpstreamDataSource(resources) },
                hub = hlsController.hlsTapHub,
                sourceGeneration = sourceGen
            )
            readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/index.m3u8"))

            val callbackEntered = CountDownLatch(1)
            val allowCallbackFinish = CountDownLatch(1)
            val callbackDone = AtomicBoolean(false)
            val closer1ReturnedEarly = AtomicBoolean(false)
            val closer2ReturnedEarly = AtomicBoolean(false)
            val stopReturnedEarly = AtomicBoolean(false)

            val hlsAttach = hlsController.attachHlsTap(
                room = room,
                stream = stream,
                listener = object : HlsStreamTapListener by NoopHlsTapListener {
                    override fun onMediaSegment(segment: HlsTappedSegment) {
                        callbackEntered.countDown()
                        allowCallbackFinish.await(3, TimeUnit.SECONDS)
                        callbackDone.set(true)
                    }
                }
            )
            assertNotNull(hlsAttach)
            val hlsSub = hlsAttach!!.subscription

            val producer = Thread {
                readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/seg1.ts"))
            }
            producer.start()
            assertTrue(callbackEntered.await(2, TimeUnit.SECONDS))

            // Closer 1 calls subscription.close() FIRST -> marks isAttached = false & blocks on barrier
            val closer1Done = CountDownLatch(1)
            val closer1 = Thread {
                hlsSub.close()
                if (!callbackDone.get()) closer1ReturnedEarly.set(true)
                closer1Done.countDown()
            }
            closer1.start()
            Thread.sleep(60L)
            assertFalse("isAttached must already be false after closer1 entered", hlsSub.isAttached)
            assertFalse("closer1 must block while callback is in flight", closer1Done.await(60, TimeUnit.MILLISECONDS))

            // Closer 2 concurrently calls subscription.close() on the SAME subscription -> MUST ALSO block!
            val closer2Done = CountDownLatch(1)
            val closer2 = Thread {
                hlsSub.close()
                if (!callbackDone.get()) closer2ReturnedEarly.set(true)
                closer2Done.countDown()
            }
            closer2.start()

            // Closer 3 concurrently calls hlsController.stop() (detachActiveTap) -> MUST ALSO block!
            val stopDone = CountDownLatch(1)
            val stopper = Thread {
                hlsController.stop()
                if (!callbackDone.get()) stopReturnedEarly.set(true)
                stopDone.countDown()
            }
            stopper.start()

            assertFalse("closer2 must NOT return early while callback is in flight", closer2Done.await(100, TimeUnit.MILLISECONDS))
            assertFalse("player stop() must NOT return early while callback is in flight", stopDone.await(80, TimeUnit.MILLISECONDS))

            allowCallbackFinish.countDown()
            assertTrue(closer1Done.await(2, TimeUnit.SECONDS))
            assertTrue(closer2Done.await(2, TimeUnit.SECONDS))
            assertTrue(stopDone.await(2, TimeUnit.SECONDS))
            producer.join(2_000L)
            closer1.join(2_000L)
            closer2.join(2_000L)
            stopper.join(2_000L)

            assertTrue(callbackDone.get())
            assertFalse("closer1 returned before callback finished", closer1ReturnedEarly.get())
            assertFalse("closer2 returned before callback finished", closer2ReturnedEarly.get())
            assertFalse("player stop() returned before callback finished", stopReturnedEarly.get())
        } finally {
            hlsController.release()
        }

        // --- 2. Direct HlsStreamTapHub concurrent detachListener() + clear(detachActiveListener = true) ---
        val hub = HlsStreamTapHub()
        val directBase = "https://cdn-hub-barrier.example.com/live"
        val directResources = mapOf(
            "$directBase/index.m3u8" to FakeHlsResource(
                "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1.0,\ns1.ts".toByteArray(),
                "application/vnd.apple.mpegurl"
            ),
            "$directBase/s1.ts" to FakeHlsResource("S1".toByteArray(), "video/mp2t")
        )
        val directTee = TeeingHlsDataSource.Factory(
            delegateFactory = DataSource.Factory { FakeHlsUpstreamDataSource(directResources) },
            hub = hub,
            sourceGeneration = 1L
        )
        readFully(directTee.createDataSource(), buildTestDataSpec("$directBase/index.m3u8"))

        val hubEntered = CountDownLatch(1)
        val hubRelease = CountDownLatch(1)
        val hubCallbackDone = AtomicBoolean(false)
        val hubListener = object : HlsStreamTapListener by NoopHlsTapListener {
            override fun onMediaSegment(segment: HlsTappedSegment) {
                hubEntered.countDown()
                hubRelease.await(3, TimeUnit.SECONDS)
                hubCallbackDone.set(true)
            }
        }
        hub.attachListener(hubListener, fallbackSourceGeneration = 1L)
        val hubProducer = Thread {
            readFully(directTee.createDataSource(), buildTestDataSpec("$directBase/s1.ts"))
        }
        hubProducer.start()
        assertTrue(hubEntered.await(2, TimeUnit.SECONDS))

        val hubDetach1Done = CountDownLatch(1)
        val hubDetach2Done = CountDownLatch(1)
        val hubDetach2Early = AtomicBoolean(false)
        val t1 = Thread {
            hub.clear(detachActiveListener = true)
            hubDetach1Done.countDown()
        }
        t1.start()
        Thread.sleep(60L)
        val t2 = Thread {
            hub.detachListener(hubListener)
            if (!hubCallbackDone.get()) hubDetach2Early.set(true)
            hubDetach2Done.countDown()
        }
        t2.start()
        assertFalse("Concurrent hub.detachListener must ALSO wait on draining barrier", hubDetach2Done.await(100, TimeUnit.MILLISECONDS))
        hubRelease.countDown()
        assertTrue(hubDetach1Done.await(2, TimeUnit.SECONDS))
        assertTrue(hubDetach2Done.await(2, TimeUnit.SECONDS))
        hubProducer.join(2_000L)
        t1.join(2_000L)
        t2.join(2_000L)
        assertFalse(hubDetach2Early.get())

        // --- 3. Production StreamPlayerController FLV subscription close() racing with stop() & second close() ---
        val dispatcherFlv = StandardTestDispatcher(testScheduler)
        val fakeExoFlv = FakeTapExoPlayer()
        val flvController = StreamPlayerController(
            context = ContextWrapper(null),
            callFactory = Call.Factory { throw UnsupportedOperationException() },
            mainDispatcher = dispatcherFlv,
            ioDispatcher = dispatcherFlv,
            exoPlayerFactory = { fakeExoFlv.proxy },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() },
            clockMs = { testScheduler.currentTime + 1_000L }
        )
        try {
            val room = buildRoom(platform = Platform.HUYA, roomId = "flv_barrier", realRoomId = "flv_barrier")
            val stream = buildPlayableStream(
                platform = Platform.HUYA,
                roomId = "flv_barrier",
                realRoomId = "flv_barrier",
                url = "https://tx.flv.huya.com/live/flv_barrier.flv",
                format = StreamFormat.FLV
            )
            flvController.playStream(stream)
            fakeExoFlv.playWhenReady = true
            fakeExoFlv.emitState(Player.STATE_READY)

            val flvEntered = CountDownLatch(1)
            val flvRelease = CountDownLatch(1)
            val flvCallbackDone = AtomicBoolean(false)
            val flvCloser2Early = AtomicBoolean(false)

            val flvAttach = flvController.attachFlvTap(
                room = room,
                stream = stream,
                listener = object : FlvStreamTapListener by NoopFlvTapListener {
                    override fun onSourceReset(bootstrap: FlvTapBootstrap) {
                        flvEntered.countDown()
                        flvRelease.await(3, TimeUnit.SECONDS)
                        flvCallbackDone.set(true)
                    }
                }
            )
            assertNotNull(flvAttach)
            val flvSub = flvAttach!!.subscription

            val flvProducer = Thread {
                flvController.onFlvSplicerReady(flvController.currentMediaSourceGeneration, FlvTagSplicer())
            }
            flvProducer.start()
            assertTrue(flvEntered.await(2, TimeUnit.SECONDS))

            val flvStopDone = CountDownLatch(1)
            val flvStopper = Thread {
                flvController.stop()
                flvStopDone.countDown()
            }
            flvStopper.start()
            Thread.sleep(60L)
            assertFalse("FLV subscription must already be detached after stop() entered", flvSub.isAttached)

            val flvCloseDone = CountDownLatch(1)
            val flvCloser = Thread {
                flvSub.close()
                if (!flvCallbackDone.get()) flvCloser2Early.set(true)
                flvCloseDone.countDown()
            }
            flvCloser.start()
            assertFalse("Concurrent FLV subscription.close() must NOT return early while callback is in flight", flvCloseDone.await(100, TimeUnit.MILLISECONDS))

            flvRelease.countDown()
            assertTrue(flvStopDone.await(2, TimeUnit.SECONDS))
            assertTrue(flvCloseDone.await(2, TimeUnit.SECONDS))
            flvProducer.join(2_000L)
            flvStopper.join(2_000L)
            flvCloser.join(2_000L)
            assertTrue(flvCallbackDone.get())
            assertFalse("Concurrent FLV close() returned before callback finished", flvCloser2Early.get())
        } finally {
            flvController.release()
        }
    }

    @Test
    fun `Round5 Finding5B TeeingHlsDataSource rejects HTTP 206 on range-less request and conflicting Content-Length on 206 byte-range`() {
        val hub = HlsStreamTapHub()
        val baseUrl = "https://cdn-r5-5b.example.com/live"
        val playlist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:1
            #EXTINF:1.0,
            full.ts
            #EXTINF:1.0,
            #EXT-X-BYTERANGE:3@3
            blob.ts
        """.trimIndent()

        var nextResponseCode = 200
        var nextResponseHeaders: Map<String, List<String>> = emptyMap()
        var nextBody: ByteArray = "BBB".toByteArray()

        val fakeHttpFactory = DataSource.Factory {
            object : HttpDataSource, ResolvedUrlProvider {
                private var url: String = ""
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                private var code: Int = 200
                private var headers: Map<String, List<String>> = emptyMap()

                override val resolvedUrl: String get() = url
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
                        data = playlist.toByteArray()
                    } else {
                        code = nextResponseCode
                        headers = nextResponseHeaders
                        data = nextBody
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

        val teeFactory = TeeingHlsDataSource.Factory(fakeHttpFactory, hub, sourceGeneration = 1L)
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/index.m3u8"))

        val committed = ArrayList<HlsTappedSegment>()
        val dropped = ArrayList<String>()
        hub.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    committed.add(segment)
                }

                override fun onMediaSegmentDropped(
                    sourceGeneration: Long,
                    reason: String,
                    sourceScopeRevision: Long
                ) {
                    dropped.add(reason)
                }
            },
            fallbackSourceGeneration = 1L
        )

        // 1. Range-less request receiving HTTP 206 -> MUST reject & notify onMediaSegmentDropped!
        nextResponseCode = 206
        nextResponseHeaders = mapOf("Content-Range" to listOf("bytes 0-2/9"))
        nextBody = "PAR".toByteArray()
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/full.ts"))
        assertEquals(0, committed.size)
        assertEquals(1, dropped.size)

        // 2. Byte-range HTTP 206 with valid Content-Range BUT conflicting Content-Length: 9 -> MUST reject!
        nextResponseCode = 206
        nextResponseHeaders = mapOf(
            "Content-Range" to listOf("bytes 3-5/9"),
            "Content-Length" to listOf("9")
        )
        nextBody = "BBB".toByteArray()
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/blob.ts", position = 3L, length = 3L))
        assertEquals(0, committed.size)
        assertEquals(2, dropped.size)

        // 3. Byte-range HTTP 206 with invalid non-numeric Content-Length -> MUST reject!
        nextResponseCode = 206
        nextResponseHeaders = mapOf(
            "Content-Range" to listOf("bytes 3-5/9"),
            "Content-Length" to listOf("+3")
        )
        nextBody = "BBB".toByteArray()
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/blob.ts", position = 3L, length = 3L))
        assertEquals(0, committed.size)
        assertEquals(3, dropped.size)

        // 4. Positive control: Byte-range HTTP 206 with matching Content-Range AND Content-Length: 3 -> commits!
        nextResponseCode = 206
        nextResponseHeaders = mapOf(
            "Content-Range" to listOf("bytes 3-5/9"),
            "Content-Length" to listOf("3")
        )
        nextBody = "BBB".toByteArray()
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/blob.ts", position = 3L, length = 3L))
        assertEquals(1, committed.size)
        assertEquals(3, dropped.size)
        assertArrayEquals("BBB".toByteArray(), flattenTappedSegment(committed.single()))
    }

    @Test
    fun `Round5 Finding6B TeeingHlsDataSource notifies onMediaSegmentDropped on truncated EOF, read IOException, and bad init-map`() {
        val hub = HlsStreamTapHub()
        val baseUrl = "https://cdn-r5-6b.example.com/live"
        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:1
            #EXT-X-MAP:URI="init.mp4",BYTERANGE="4@0"
            #EXTINF:1.0,
            trunc_rangeless.m4s
            #EXTINF:1.0,
            #EXT-X-BYTERANGE:10@0
            trunc_range.m4s
            #EXTINF:1.0,
            io_err.m4s
        """.trimIndent()

        var nextCode = 200
        var nextHeaders: Map<String, List<String>> = emptyMap()
        var nextData: ByteArray = ByteArray(0)
        var nextOpenLen: Long = C.LENGTH_UNSET.toLong()
        var nextThrowOnSecondRead = false

        val fakeHttpFactory = DataSource.Factory {
            object : HttpDataSource, ResolvedUrlProvider {
                private var url: String = ""
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                private var code: Int = 200
                private var headers: Map<String, List<String>> = emptyMap()
                private var throwOnSecondRead = false

                override val resolvedUrl: String get() = url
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
                        data = playlist.toByteArray()
                        throwOnSecondRead = false
                        return data.size.toLong()
                    }
                    code = nextCode
                    headers = nextHeaders
                    data = nextData
                    throwOnSecondRead = nextThrowOnSecondRead
                    return nextOpenLen
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (throwOnSecondRead && pos > 0) {
                        throw IOException("Simulated upstream read IOException")
                    }
                    val rem = data.size - pos
                    if (rem <= 0) return C.RESULT_END_OF_INPUT
                    val n = if (throwOnSecondRead) minOf(2, length, rem) else minOf(length, rem)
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

        val teeFactory = TeeingHlsDataSource.Factory(fakeHttpFactory, hub, sourceGeneration = 1L)
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/index.m3u8"))

        val committed = ArrayList<HlsTappedSegment>()
        val inits = ArrayList<ByteArray>()
        val dropped = ArrayList<String>()
        hub.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onInitSegment(
                    sourceGeneration: Long,
                    cacheKey: String,
                    url: String,
                    byteRange: HlsTapByteRange?,
                    bytes: ByteArray,
                    sourceScopeRevision: Long,
                    initCommitVersion: Long
                ) {
                    inits.add(bytes)
                }

                override fun onMediaSegment(segment: HlsTappedSegment) {
                    committed.add(segment)
                }

                override fun onMediaSegmentDropped(
                    sourceGeneration: Long,
                    reason: String,
                    sourceScopeRevision: Long
                ) {
                    dropped.add(reason)
                }
            },
            fallbackSourceGeneration = 1L
        )

        // 1. Truncated EOF on range-less segment (Content-Length: 10, EOF at 4 bytes) -> drop notified!
        nextCode = 200
        nextHeaders = mapOf("Content-Length" to listOf("10"))
        nextData = "1234".toByteArray()
        nextOpenLen = 10L
        nextThrowOnSecondRead = false
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/trunc_rangeless.m4s"))
        assertEquals(0, committed.size)
        assertEquals(1, dropped.size)

        // 2. Truncated EOF on byte-ranged segment (byteRange 10@0, EOF at 5 bytes) -> drop notified!
        nextCode = 206
        nextHeaders = mapOf("Content-Range" to listOf("bytes 0-9/20"), "Content-Length" to listOf("10"))
        nextData = "12345".toByteArray()
        nextOpenLen = 10L
        nextThrowOnSecondRead = false
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/trunc_range.m4s", position = 0L, length = 10L))
        assertEquals(0, committed.size)
        assertEquals(2, dropped.size)

        // 3. Upstream read() IOException -> rethrown AND drop notified!
        nextCode = 200
        nextHeaders = mapOf("Content-Length" to listOf("10"))
        nextData = "1234567890".toByteArray()
        nextOpenLen = 10L
        nextThrowOnSecondRead = true
        try {
            readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/io_err.m4s"))
            fail("Expected IOException")
        } catch (_: IOException) {
            // expected
        }
        assertEquals(0, committed.size)
        assertEquals(3, dropped.size)

        // 4. Invalid init-map byte-range response (wrong Content-Range on 206) -> NOT cached AND drop notified!
        nextCode = 206
        nextHeaders = mapOf("Content-Range" to listOf("bytes 4-7/16"))
        nextData = "BAD!".toByteArray()
        nextOpenLen = 4L
        nextThrowOnSecondRead = false
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/init.mp4", position = 0L, length = 4L))
        assertEquals(0, inits.size)
        assertEquals(4, dropped.size)
    }

    @Test
    fun `Round6 Finding5 TeeingHlsDataSource rejects HTTP 206 and truncated Content-Length on known and sniffed playlists`() {
        val hub = HlsStreamTapHub()
        val baseUrl = "https://cdn-r6-f5.example.com/live"
        val partialPlaylist206 = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:900
            #EXTINF:2.0,
            corrupted206.ts
        """.trimIndent()
        val fullPlaylist200 = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXTINF:2.0,
            valid100.ts
        """.trimIndent()

        var nextCode = 200
        var nextHeaders: Map<String, List<String>> = emptyMap()
        var nextData: ByteArray = ByteArray(0)
        var nextOpenLen: Long = C.LENGTH_UNSET.toLong()

        val fakeHttpFactory = DataSource.Factory {
            object : HttpDataSource, ResolvedUrlProvider {
                private var url: String = ""
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                private var code: Int = 200
                private var headers: Map<String, List<String>> = emptyMap()

                override val resolvedUrl: String get() = url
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
                    code = nextCode
                    headers = nextHeaders
                    data = nextData
                    return nextOpenLen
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

        val teeFactory = TeeingHlsDataSource.Factory(fakeHttpFactory, hub, sourceGeneration = 1L)

        // 1. Known .m3u8 URL returning HTTP 206 Partial Content -> MUST NOT register/update playlist state!
        nextCode = 206
        nextHeaders = mapOf(
            "Content-Type" to listOf("application/vnd.apple.mpegurl"),
            "Content-Range" to listOf("bytes 0-${partialPlaylist206.length - 1}/9999")
        )
        nextData = partialPlaylist206.toByteArray()
        nextOpenLen = nextData.size.toLong()
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/index.m3u8"))
        assertFalse("HTTP 206 on known .m3u8 MUST NOT mark playlistKnown", hub.playlistKnown)
        assertNull(hub.findMediaSegment("$baseUrl/corrupted206.ts", "$baseUrl/corrupted206.ts", null))

        // 2. Known .m3u8 URL returning HTTP 200 with truncated Content-Length -> MUST NOT register!
        nextCode = 200
        nextHeaders = mapOf(
            "Content-Type" to listOf("application/vnd.apple.mpegurl"),
            "Content-Length" to listOf("${partialPlaylist206.length + 50}")
        )
        nextData = partialPlaylist206.toByteArray()
        nextOpenLen = (partialPlaylist206.length + 50).toLong()
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/index.m3u8"))
        assertFalse("Truncated Content-Length on known .m3u8 MUST NOT mark playlistKnown", hub.playlistKnown)
        assertNull(hub.findMediaSegment("$baseUrl/corrupted206.ts", "$baseUrl/corrupted206.ts", null))

        // 3. Extensionless sniffed playlist returning HTTP 206 -> MUST NOT register!
        nextCode = 206
        nextHeaders = mapOf("Content-Range" to listOf("bytes 0-${partialPlaylist206.length - 1}/9999"))
        nextData = partialPlaylist206.toByteArray()
        nextOpenLen = nextData.size.toLong()
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/manifest_stream"))
        assertFalse("HTTP 206 on sniffed extensionless playlist MUST NOT mark playlistKnown", hub.playlistKnown)
        assertNull(hub.findMediaSegment("$baseUrl/corrupted206.ts", "$baseUrl/corrupted206.ts", null))

        // 4. Positive control: HTTP 200 with matching Content-Length registers cleanly!
        nextCode = 200
        nextHeaders = mapOf(
            "Content-Type" to listOf("application/vnd.apple.mpegurl"),
            "Content-Length" to listOf("${fullPlaylist200.length}")
        )
        nextData = fullPlaylist200.toByteArray()
        nextOpenLen = nextData.size.toLong()
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/index.m3u8"))
        assertTrue(hub.playlistKnown)
        assertNotNull(hub.findMediaSegment("$baseUrl/valid100.ts", "$baseUrl/valid100.ts", null))
        assertNull(hub.findMediaSegment("$baseUrl/corrupted206.ts", "$baseUrl/corrupted206.ts", null))
    }

    @Test
    fun `Round6 Finding6 TeeingHlsDataSource emits keyed drops on 0-byte EOF and non-stopping early close for media and init maps`() {
        val hub = HlsStreamTapHub()
        val baseUrl = "https://cdn-r6-f6.example.com/live"
        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:50
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:1.0,
            seg50.m4s
            #EXTINF:1.0,
            seg51.m4s
        """.trimIndent()

        var nextCode = 200
        var nextHeaders: Map<String, List<String>> = emptyMap()
        var nextData: ByteArray = ByteArray(0)
        var nextOpenLen: Long = C.LENGTH_UNSET.toLong()

        val fakeHttpFactory = DataSource.Factory {
            object : HttpDataSource, ResolvedUrlProvider {
                private var url: String = ""
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                private var code: Int = 200
                private var headers: Map<String, List<String>> = emptyMap()

                override val resolvedUrl: String get() = url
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
                        data = playlist.toByteArray()
                        return data.size.toLong()
                    }
                    code = nextCode
                    headers = nextHeaders
                    data = nextData
                    return nextOpenLen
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

        val teeFactory = TeeingHlsDataSource.Factory(fakeHttpFactory, hub, sourceGeneration = 1L)
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/index.m3u8"))

        val droppedRaw = ArrayList<String>()
        hub.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegmentDropped(
                    sourceGeneration: Long,
                    reason: String,
                    sourceScopeRevision: Long
                ) {
                    droppedRaw.add(reason)
                }
            },
            fallbackSourceGeneration = 1L
        )

        // 1. Media segment declares Content-Length: 100 -> immediate 0-byte EOF -> KEYED drop!
        nextCode = 200
        nextHeaders = mapOf("Content-Length" to listOf("100"))
        nextData = ByteArray(0)
        nextOpenLen = 100L
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/seg50.m4s"))
        assertEquals(1, droppedRaw.size)
        val segZeroKey = HlsStreamTapHub.parseDropReason(droppedRaw[0]).second
        assertNotNull("0-byte EOF media segment MUST carry recoveryKey", segZeroKey)
        assertTrue(segZeroKey!!.startsWith("seg:"))

        // 2. Init map declares Content-Length: 50 -> immediate 0-byte EOF -> KEYED drop!
        nextCode = 200
        nextHeaders = mapOf("Content-Length" to listOf("50"))
        nextData = ByteArray(0)
        nextOpenLen = 50L
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/init.mp4"))
        assertEquals(2, droppedRaw.size)
        val initZeroKey = HlsStreamTapHub.parseDropReason(droppedRaw[1]).second
        assertNotNull("0-byte EOF init map MUST carry recoveryKey", initZeroKey)
        assertTrue(initZeroKey!!.startsWith("init:"))

        // 3. Early close() before EOF on active media segment (NOT stopping/switching) -> KEYED drop!
        nextCode = 200
        nextHeaders = mapOf("Content-Length" to listOf("100"))
        nextData = ByteArray(100) { 0x11 }
        nextOpenLen = 100L
        val earlyCloseDs = teeFactory.createDataSource()
        earlyCloseDs.open(buildTestDataSpec("$baseUrl/seg51.m4s"))
        earlyCloseDs.read(ByteArray(16), 0, 16)
        earlyCloseDs.close()
        assertEquals(3, droppedRaw.size)
        val earlyKey = HlsStreamTapHub.parseDropReason(droppedRaw[2]).second
        assertNotNull("Non-stopping early close() MUST carry recoveryKey", earlyKey)
        assertTrue(earlyKey!!.startsWith("seg:"))

        // 4. Intentional playback stopping / source switch BEFORE early close() -> NO spurious drop!
        val stoppingDs = teeFactory.createDataSource()
        stoppingDs.open(buildTestDataSpec("$baseUrl/seg51.m4s"))
        stoppingDs.read(ByteArray(16), 0, 16)
        hub.markPlaybackStoppingOrSwitching(1L)
        stoppingDs.close()
        assertEquals("Intentional stopping early close() must NOT emit spurious drop", 3, droppedRaw.size)
    }

    @Test
    fun `Round7 Finding2 stale rendition A playlist refresh opened before rendition B cannot overwrite scope or bump revision`() {
        val hub = HlsStreamTapHub()
        val baseUrl = "https://cdn-r7-f2.example.com/live"
        val playlistA = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXTINF:2.0,
            seg_a_100.ts
        """.trimIndent()
        val playlistB = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:200
            #EXTINF:2.0,
            seg_b_200.ts
            #EXTINF:2.0,
            seg_b_201.ts
        """.trimIndent()
        val playlistARefresh = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:101
            #EXTINF:2.0,
            seg_a_101.ts
        """.trimIndent()

        var playlistABody = playlistA
        val resources = HashMap<String, ByteArray>().apply {
            put("$baseUrl/rendition_b.m3u8", playlistB.toByteArray())
            put("$baseUrl/seg_b_200.ts", "B200".toByteArray())
            put("$baseUrl/seg_b_201.ts", "B201".toByteArray())
        }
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
                    data = if (url == "$baseUrl/rendition_a.m3u8") {
                        playlistABody.toByteArray()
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

        val teeFactory = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
        val scopeEvents = ArrayList<Pair<String, Long>>()
        val emitted = ArrayList<HlsTappedSegment>()
        hub.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onSourceScopeChanged(
                    sourceGeneration: Long,
                    sourceScopeKey: String,
                    sourceScopeRevision: Long
                ) {
                    scopeEvents.add(sourceScopeKey to sourceScopeRevision)
                }

                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )

        // 1. Rendition A becomes active
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/rendition_a.m3u8"))
        val revA = hub.currentSourceScopeRevision
        val scopeA = hub.currentSourceScopeKey
        assertTrue(scopeA.endsWith("rendition_a.m3u8"))

        // 2. Rendition A opens a playlist refresh (capturing openedAtScopeRevision == revA) and pauses mid-read
        playlistABody = playlistARefresh
        val staleRefreshA = teeFactory.createDataSource()
        staleRefreshA.open(buildTestDataSpec("$baseUrl/rendition_a.m3u8"))
        val scratch = ByteArray(64)
        assertTrue(staleRefreshA.read(scratch, 0, 8) > 0)

        // 3. Before A's refresh completes, Rendition B loads and completes -> revB = revA + 1
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/rendition_b.m3u8"))
        val revB = hub.currentSourceScopeRevision
        val scopeB = hub.currentSourceScopeKey
        assertTrue(scopeB.endsWith("rendition_b.m3u8"))
        assertEquals(revA + 1L, revB)

        // 4. Stale Rendition A refresh now finishes reading to clean EOF -> MUST BE IGNORED!
        while (staleRefreshA.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {
            // drain stale refresh
        }
        staleRefreshA.close()

        assertEquals(
            "Stale Rendition A refresh MUST NOT overwrite active Rendition B scope",
            scopeB,
            hub.currentSourceScopeKey
        )
        assertEquals(
            "Stale Rendition A refresh MUST NOT bump revision past Rendition B",
            revB,
            hub.currentSourceScopeRevision
        )
        assertEquals("Only A and B scope transitions should have fired", 2, scopeEvents.size)
        assertNull(
            "Stale Rendition A segments must NOT be registered after rejection",
            hub.findMediaSegment("$baseUrl/seg_a_101.ts", "$baseUrl/seg_a_101.ts", null)
        )

        // 5. Rendition B's real media segments MUST still emit cleanly (NOT dropped!)
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/seg_b_200.ts"))
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/seg_b_201.ts"))
        assertEquals(2, emitted.size)
        assertEquals(listOf("B200", "B201"), emitted.map { String(flattenTappedSegment(it)) })
        assertTrue(emitted.all { it.sourceScopeRevision == revB })

        // 6. Race where Rendition B's playlist open() blocks in network I/O while Rendition A's switch completes:
        //    capturing scopeRevisionAtOpenStart BEFORE delegate.open() ensures the stale in-flight open() is ALSO rejected!
        val blockingOpenEntered = java.util.concurrent.CountDownLatch(1)
        val allowBlockingOpenToFinish = java.util.concurrent.CountDownLatch(1)
        val blockingFactory = DataSource.Factory {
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
                    blockingOpenEntered.countDown()
                    allowBlockingOpenToFinish.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    data = playlistB.toByteArray()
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
        val blockingTeeFactory = TeeingHlsDataSource.Factory(blockingFactory, hub, sourceGeneration = 1L)
        val staleInFlightThread = Thread {
            readFully(blockingTeeFactory.createDataSource(), buildTestDataSpec("$baseUrl/rendition_b.m3u8"))
        }
        staleInFlightThread.start()
        assertTrue(blockingOpenEntered.await(3, java.util.concurrent.TimeUnit.SECONDS))

        // 7. Positive control: a legitimate ABR switch BACK to Rendition A opened AFTER B became active
        //    (openedAtScopeRevision == revB) MUST succeed and advance revision to revB + 1!
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/rendition_a.m3u8"))
        assertEquals(scopeA, hub.currentSourceScopeKey)
        assertEquals(revB + 1L, hub.currentSourceScopeRevision)
        assertEquals(3, scopeEvents.size)

        // Now release the stale Rendition B refresh whose delegate.open() started back at revB -> MUST BE IGNORED!
        allowBlockingOpenToFinish.countDown()
        staleInFlightThread.join(3_000L)
        assertFalse(staleInFlightThread.isAlive)
        assertEquals(
            "Stale playlist whose delegate.open() started before scope switch MUST NOT revert scope",
            scopeA,
            hub.currentSourceScopeKey
        )
        assertEquals(
            "Stale playlist whose delegate.open() started before scope switch MUST NOT bump revision",
            revB + 1L,
            hub.currentSourceScopeRevision
        )
        assertEquals(3, scopeEvents.size)
    }

    @Test
    fun `Round7 Finding6 onMediaSegmentDropped preserves sourceScopeRevision end-to-end and delegate open IOException emits keyed drops`() {
        val hub = HlsStreamTapHub()
        val baseUrl = "https://cdn-r7-f6.example.com/live"
        val playlistA = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init_a.mp4"
            #EXTINF:2.0,
            seg_a_100.m4s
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
        """.trimIndent()

        val failingOpenUrls = HashSet<String>()
        val factory = DataSource.Factory {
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
                    if (failingOpenUrls.contains(url)) {
                        throw IOException("HTTP 503 Service Unavailable for $url")
                    }
                    when (url) {
                        "$baseUrl/a.m3u8" -> {
                            data = playlistA.toByteArray()
                            headers = mapOf("Content-Type" to listOf("application/vnd.apple.mpegurl"))
                        }
                        "$baseUrl/b.m3u8" -> {
                            data = playlistB.toByteArray()
                            headers = mapOf("Content-Type" to listOf("application/vnd.apple.mpegurl"))
                        }
                        else -> {
                            data = "OK".toByteArray()
                            headers = mapOf("Content-Length" to listOf("2"))
                        }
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

        val teeFactory = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/a.m3u8"))
        val revA = hub.currentSourceScopeRevision

        data class DropRecord(val gen: Long, val reason: String, val rev: Long)
        val drops = ArrayList<DropRecord>()
        hub.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegmentDropped(
                    sourceGeneration: Long,
                    reason: String,
                    sourceScopeRevision: Long
                ) {
                    drops.add(DropRecord(sourceGeneration, reason, sourceScopeRevision))
                }
            },
            fallbackSourceGeneration = 1L
        )

        // 1. Registered media segment fails inside delegate.open() with IOException -> keyed seg drop with revA!
        failingOpenUrls.add("$baseUrl/seg_a_100.m4s")
        try {
            teeFactory.createDataSource().open(buildTestDataSpec("$baseUrl/seg_a_100.m4s"))
            fail("Expected IOException from delegate.open()")
        } catch (_: IOException) {
            // expected
        }
        assertEquals(1, drops.size)
        assertEquals(revA, drops[0].rev)
        val segKey = HlsStreamTapHub.parseDropReason(drops[0].reason).second
        assertNotNull("delegate.open() IOException on registered media segment MUST emit keyed drop", segKey)
        assertTrue(segKey!!.startsWith("seg:"))

        // 2. Registered init map fails inside delegate.open() with IOException -> keyed init drop with revA!
        failingOpenUrls.add("$baseUrl/init_a.mp4")
        try {
            teeFactory.createDataSource().open(buildTestDataSpec("$baseUrl/init_a.mp4"))
            fail("Expected IOException from delegate.open()")
        } catch (_: IOException) {
            // expected
        }
        assertEquals(2, drops.size)
        assertEquals(revA, drops[1].rev)
        val initKey = HlsStreamTapHub.parseDropReason(drops[1].reason).second
        assertNotNull("delegate.open() IOException on registered init map MUST emit keyed drop", initKey)
        assertTrue(initKey!!.startsWith("init:"))

        // 3. Playlist .m3u8 open failure -> NOT a registered media/init resource -> NO spurious drop!
        failingOpenUrls.add("$baseUrl/a.m3u8")
        try {
            teeFactory.createDataSource().open(buildTestDataSpec("$baseUrl/a.m3u8"))
            fail("Expected IOException from playlist delegate.open()")
        } catch (_: IOException) {
            // expected
        }
        assertEquals("Playlist open failure must NOT emit media drop", 2, drops.size)

        // 4. Switch to Rendition B -> stale Rendition A segment open failure MUST be suppressed (revA < revB)!
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/b.m3u8"))
        val revB = hub.currentSourceScopeRevision
        assertTrue(revB > revA)
        try {
            teeFactory.createDataSource().open(buildTestDataSpec("$baseUrl/seg_a_100.m4s"))
            fail("Expected IOException from stale seg_a_100 open")
        } catch (_: IOException) {
            // expected
        }
        assertEquals("Stale Rendition A open failure after Rendition B took over must NOT emit drop", 2, drops.size)

        // 5. Intentional stop/switch before open failure on active Rendition B -> NO spurious drop!
        failingOpenUrls.add("$baseUrl/seg_b_200.m4s")
        hub.markPlaybackStoppingOrSwitching(1L)
        try {
            teeFactory.createDataSource().open(buildTestDataSpec("$baseUrl/seg_b_200.m4s"))
            fail("Expected IOException")
        } catch (_: IOException) {
            // expected
        }
        assertEquals("Stopping/switching open failure must NOT emit spurious drop", 2, drops.size)
    }

    @Test
    fun `Round8 Finding2 ReproA late demuxed rendition A after muxed rendition B commits never poisons hasIncompatibleExternalAudio`() {
        val hub = HlsStreamTapHub()
        val baseUrl = "https://cdn-r8-f2a.example.com/live"
        val masterPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="ext_aud",NAME="English",DEFAULT=YES,URI="audio_a.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="ext_aud"
            video_a_demuxed.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            video_b_muxed.m3u8
        """.trimIndent()
        val playlistA = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:10
            #EXTINF:2.0,
            seg_a_10.ts
        """.trimIndent()
        val audioPlaylistA = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:10
            #EXTINF:2.0,
            aud_a_10.aac
        """.trimIndent()
        val playlistB = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:200
            #EXTINF:2.0,
            seg_b_200.ts
            #EXTINF:2.0,
            seg_b_201.ts
        """.trimIndent()

        val resources = mapOf(
            "$baseUrl/master.m3u8" to masterPlaylist.toByteArray(),
            "$baseUrl/video_a_demuxed.m3u8" to playlistA.toByteArray(),
            "$baseUrl/audio_a.m3u8" to audioPlaylistA.toByteArray(),
            "$baseUrl/video_b_muxed.m3u8" to playlistB.toByteArray(),
            "$baseUrl/seg_b_200.ts" to "MUXED_B_200".toByteArray(),
            "$baseUrl/seg_b_201.ts" to "MUXED_B_201".toByteArray()
        )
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
                    data = resources[url] ?: throw IOException("404: $url")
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

        val teeFactory = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
        val formatEvents = ArrayList<Pair<Boolean, Boolean>>()
        val emitted = ArrayList<HlsTappedSegment>()
        hub.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onPlaylistFormatResolved(
                    sourceGeneration: Long,
                    usesFmp4InitMap: Boolean,
                    hasIncompatibleExternalAudio: Boolean,
                    sourceScopeRevision: Long
                ) {
                    formatEvents.add(usesFmp4InitMap to hasIncompatibleExternalAudio)
                }
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )

        // 1. Load Master containing both demuxed variant A and muxed variant B
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/master.m3u8"))
        assertFalse(hub.hasIncompatibleExternalAudio)

        // 2. Demuxed Rendition A (and its external audio playlist) open FIRST and pause mid-read
        val lateDemuxedA = teeFactory.createDataSource()
        lateDemuxedA.open(buildTestDataSpec("$baseUrl/video_a_demuxed.m3u8"))
        val scratch = ByteArray(64)
        assertTrue(lateDemuxedA.read(scratch, 0, 8) > 0)

        val lateAudioA = teeFactory.createDataSource()
        lateAudioA.open(buildTestDataSpec("$baseUrl/audio_a.m3u8"))
        assertTrue(lateAudioA.read(scratch, 0, 8) > 0)

        // 3. Muxed Rendition B opens LATER and commits cleanly
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/video_b_muxed.m3u8"))
        val revB = hub.currentSourceScopeRevision
        val scopeB = hub.currentSourceScopeKey
        assertFalse(hub.hasIncompatibleExternalAudio)
        assertTrue(scopeB.endsWith("video_b_muxed.m3u8"))

        // 4. Late demuxed A and late external audio A now complete -> BOTH MUST BE REJECTED at top guard!
        while (lateDemuxedA.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {
            // drain
        }
        lateDemuxedA.close()
        while (lateAudioA.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {
            // drain
        }
        lateAudioA.close()

        // Also test legacy direct caller (playlistOpenOrder == 0L) with stale openedAtScopeRevision < revB
        hub.onPlaylistLoaded(
            sourceGeneration = 1L,
            requestUrl = "$baseUrl/video_a_demuxed.m3u8",
            resolvedUrl = "$baseUrl/video_a_demuxed.m3u8",
            rawText = playlistA,
            openedAtScopeRevision = revB - 1L,
            playlistOpenOrder = 0L
        )

        assertFalse(
            "Late demuxed rendition A MUST NOT flip hasIncompatibleExternalAudio after muxed B committed",
            hub.hasIncompatibleExternalAudio
        )
        assertEquals(scopeB, hub.currentSourceScopeKey)
        assertEquals(revB, hub.currentSourceScopeRevision)
        assertTrue(
            "No format event should have flagged incompatible external audio",
            formatEvents.none { it.second }
        )

        // 5. Subsequent muxed B media segments MUST continue producing recording events!
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/seg_b_200.ts"))
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/seg_b_201.ts"))
        assertEquals(2, emitted.size)
        assertEquals(listOf("MUXED_B_200", "MUXED_B_201"), emitted.map { String(flattenTappedSegment(it)) })
        assertTrue(emitted.all { it.sourceScopeRevision == revB })
    }

    @Test
    fun `Round8 Finding2 ReproB concurrent playlists opened before first commit accept later-opened rendition B after A finishes first`() {
        val hub = HlsStreamTapHub()
        val baseUrl = "https://cdn-r8-f2b.example.com/live"
        val playlistA = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXTINF:2.0,
            seg_a_100.ts
        """.trimIndent()
        val playlistB = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:200
            #EXTINF:2.0,
            seg_b_200.ts
            #EXTINF:2.0,
            seg_b_201.ts
        """.trimIndent()

        val resources = mapOf(
            "$baseUrl/rendition_a.m3u8" to playlistA.toByteArray(),
            "$baseUrl/rendition_b.m3u8" to playlistB.toByteArray(),
            "$baseUrl/seg_a_100.ts" to "SEG_A_100".toByteArray(),
            "$baseUrl/seg_b_200.ts" to "SEG_B_200".toByteArray(),
            "$baseUrl/seg_b_201.ts" to "SEG_B_201".toByteArray()
        )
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
                    data = resources[url] ?: throw IOException("404: $url")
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

        val teeFactory = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
        val initialRev = hub.currentSourceScopeRevision
        assertEquals(1L, initialRev)

        val scopeEvents = ArrayList<Pair<String, Long>>()
        val emitted = ArrayList<HlsTappedSegment>()
        hub.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onSourceScopeChanged(
                    sourceGeneration: Long,
                    sourceScopeKey: String,
                    sourceScopeRevision: Long
                ) {
                    scopeEvents.add(sourceScopeKey to sourceScopeRevision)
                }
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )

        // 1. Both Rendition A and Rendition B open BEFORE the first media playlist commits
        //    (both capture initial openedAtScopeRevision == 1, while A gets order=1, B gets order=2)
        val dsA = teeFactory.createDataSource()
        dsA.open(buildTestDataSpec("$baseUrl/rendition_a.m3u8"))
        val dsB = teeFactory.createDataSource()
        dsB.open(buildTestDataSpec("$baseUrl/rendition_b.m3u8"))

        val scratch = ByteArray(64)
        // 2. Rendition A completes FIRST -> bumps scope revision from 1 -> 2
        while (dsA.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {
            // drain A
        }
        dsA.close()
        val revAfterA = hub.currentSourceScopeRevision
        assertEquals(initialRev + 1L, revAfterA)
        assertTrue(hub.currentSourceScopeKey.endsWith("rendition_a.m3u8"))

        // 3. Rendition B (opened LATER, order=2 > order=1) completes SECOND -> MUST BE ACCEPTED!
        while (dsB.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {
            // drain B
        }
        dsB.close()
        val revAfterB = hub.currentSourceScopeRevision
        assertEquals(revAfterA + 1L, revAfterB)
        assertTrue(
            "Later-opened Rendition B MUST become active scope even though both opened before first commit",
            hub.currentSourceScopeKey.endsWith("rendition_b.m3u8")
        )
        assertEquals(2, scopeEvents.size)

        // 4. Stale segment from A is dropped, while B's segments emit cleanly!
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/seg_a_100.ts"))
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/seg_b_200.ts"))
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/seg_b_201.ts"))
        assertEquals(2, emitted.size)
        assertEquals(listOf("SEG_B_200", "SEG_B_201"), emitted.map { String(flattenTappedSegment(it)) })
        assertTrue(emitted.all { it.sourceScopeRevision == revAfterB })
    }

    @Test
    fun `Round8 Finding6 late fMP4 init segment from rendition A is ignored after MPEG-TS rendition B commits and explicit null initMap is preserved`() {
        val hub = HlsStreamTapHub()
        val baseUrl = "https://cdn-r8-f6.example.com/live"
        val playlistAFmp4 = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init_a.mp4"
            #EXTINF:2.0,
            seg_a_100.m4s
        """.trimIndent()
        val playlistBMpegTs = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:200
            #EXTINF:2.0,
            seg_b_200.ts
        """.trimIndent()
        val playlistMixedSameScope = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:300
            #EXTINF:2.0,
            seg_mixed_ts_300.ts
            #EXT-X-DISCONTINUITY
            #EXT-X-MAP:URI="init_mixed.mp4"
            #EXTINF:2.0,
            seg_mixed_fmp4_301.m4s
        """.trimIndent()

        val resources = mapOf(
            "$baseUrl/rendition_a.m3u8" to playlistAFmp4.toByteArray(),
            "$baseUrl/init_a.mp4" to "FTYP_MOOV_INIT_A".toByteArray(),
            "$baseUrl/rendition_b.m3u8" to playlistBMpegTs.toByteArray(),
            "$baseUrl/seg_b_200.ts" to "TS_B_200".toByteArray(),
            "$baseUrl/rendition_mixed.m3u8" to playlistMixedSameScope.toByteArray(),
            "$baseUrl/init_mixed.mp4" to "FTYP_MOOV_MIXED".toByteArray(),
            "$baseUrl/seg_mixed_ts_300.ts" to "MIXED_TS_300".toByteArray(),
            "$baseUrl/seg_mixed_fmp4_301.m4s" to "MIXED_FMP4_301".toByteArray()
        )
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
                    data = resources[url] ?: throw IOException("404: $url")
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

        val teeFactory = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
        val emittedInits = ArrayList<String>()
        val emittedSegments = ArrayList<HlsTappedSegment>()
        hub.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onInitSegment(
                    sourceGeneration: Long,
                    cacheKey: String,
                    url: String,
                    byteRange: HlsTapByteRange?,
                    bytes: ByteArray,
                    sourceScopeRevision: Long,
                    initCommitVersion: Long
                ) {
                    emittedInits.add(url)
                }
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emittedSegments.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )

        // 1. Commit fMP4 Rendition A -> start fetching init_a.mp4 and pause mid-read
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/rendition_a.m3u8"))
        val revA = hub.currentSourceScopeRevision
        val registeredInitA = hub.findInitSegment("$baseUrl/init_a.mp4", "$baseUrl/init_a.mp4", null)
        assertNotNull(registeredInitA)
        assertEquals(revA, registeredInitA!!.sourceScopeRevision)

        val lateInitADs = teeFactory.createDataSource()
        lateInitADs.open(buildTestDataSpec("$baseUrl/init_a.mp4"))
        val scratch = ByteArray(64)
        assertTrue(lateInitADs.read(scratch, 0, 4) > 0)

        // 2. Commit MPEG-TS Rendition B (NO #EXT-X-MAP) -> revB = revA + 1, clears latestInitMap & usesFmp4InitMap
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/rendition_b.m3u8"))
        val revB = hub.currentSourceScopeRevision
        assertEquals(revA + 1L, revB)
        assertFalse(hub.usesFmp4InitMap)
        assertNull(hub.snapshotBootstrap().initMapCacheKey)

        // 3. Late init_a.mp4 finishes reading to EOF -> MUST BE IGNORED!
        while (lateInitADs.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {
            // drain stale init A
        }
        lateInitADs.close()

        // Also test direct call without explicit sourceScopeRevision arg (falls back to initSeg.sourceScopeRevision == revA)
        hub.onInitSegmentLoaded(1L, registeredInitA, "FTYP_MOOV_INIT_A".toByteArray())

        assertTrue("Stale Rendition A init segment MUST NOT emit onInitSegment", emittedInits.isEmpty())
        assertFalse("Stale Rendition A init segment MUST NOT flip usesFmp4InitMap to true", hub.usesFmp4InitMap)
        val bootAfterStaleInit = hub.snapshotBootstrap()
        assertNull("Stale Rendition A init segment MUST NOT pollute latestInitMap", bootAfterStaleInit.initMapCacheKey)
        assertNull("Stale Rendition A init segment MUST NOT populate bootstrap initMapBytes", bootAfterStaleInit.initMapBytes)

        // 4. Load Rendition B's MPEG-TS segment -> usesFmp4InitMap == false & initMapCacheKey == null!
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/seg_b_200.ts"))
        assertEquals(1, emittedSegments.size)
        val segB = emittedSegments.single()
        assertFalse("MPEG-TS segment MUST have usesFmp4InitMap == false", segB.usesFmp4InitMap)
        assertNull("MPEG-TS segment MUST have initMapCacheKey == null", segB.initMapCacheKey)
        assertNull("MPEG-TS segment MUST have initMapUrl == null", segB.initMapUrl)
        assertEquals("TS_B_200", String(flattenTappedSegment(segB)))

        // 5. Same-revision mixed playlist: explicit meta.initMap == null on a registered TS segment
        //    MUST NEVER inherit latestInitMap even when latestInitMap is populated in the same scope!
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/rendition_mixed.m3u8"))
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/init_mixed.mp4"))
        assertEquals(listOf("$baseUrl/init_mixed.mp4"), emittedInits)
        assertTrue(hub.usesFmp4InitMap)
        assertNotNull(hub.snapshotBootstrap().initMapCacheKey)

        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/seg_mixed_ts_300.ts"))
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/seg_mixed_fmp4_301.m4s"))
        assertEquals(3, emittedSegments.size)

        val mixedTsSeg = emittedSegments[1]
        assertFalse("Registered MPEG-TS segment with meta.initMap == null MUST keep usesFmp4InitMap == false", mixedTsSeg.usesFmp4InitMap)
        assertNull("Registered MPEG-TS segment MUST NOT inherit latestInitMap", mixedTsSeg.initMapCacheKey)
        assertNull(mixedTsSeg.initMapUrl)
        assertEquals("MIXED_TS_300", String(flattenTappedSegment(mixedTsSeg)))

        val mixedFmp4Seg = emittedSegments[2]
        assertTrue("Registered fMP4 segment with meta.initMap != null MUST keep usesFmp4InitMap == true", mixedFmp4Seg.usesFmp4InitMap)
        assertNotNull(mixedFmp4Seg.initMapCacheKey)
        assertEquals("$baseUrl/init_mixed.mp4", mixedFmp4Seg.initMapUrl)
        assertEquals("MIXED_FMP4_301", String(flattenTappedSegment(mixedFmp4Seg)))
    }

    @Test
    fun `Round9 Finding2 blocked delegate open for stale rendition A media and init segments never rebinds to rendition B or emits drops`() {
        val hub = HlsStreamTapHub()
        val baseUrl = "https://cdn-r9-f2.example.com/live"
        val playlistA = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:2.0,
            piece.ts
        """.trimIndent()
        val playlistB = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:500
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:2.0,
            piece.ts
        """.trimIndent()

        val stalePieceEnteredOpen = CountDownLatch(1)
        val staleInitEnteredOpen = CountDownLatch(1)
        val staleFailEnteredOpen = CountDownLatch(1)
        val staleRedirectEnteredOpen = CountDownLatch(1)
        val releaseStaleOpens = CountDownLatch(1)

        val pieceOpenAttempt = AtomicInteger(0)
        val initOpenAttempt = AtomicInteger(0)

        val factory = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var reqUrl: String = ""
                private var resUrl: String = ""
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String get() = resUrl
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null

                override fun open(dataSpec: DataSpec): Long {
                    reqUrl = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    resUrl = reqUrl
                    pos = 0
                    when (reqUrl) {
                        "$baseUrl/a.m3u8" -> data = playlistA.toByteArray()
                        "$baseUrl/b.m3u8" -> data = playlistB.toByteArray()
                        "$baseUrl/piece.ts" -> {
                            when (pieceOpenAttempt.incrementAndGet()) {
                                1 -> {
                                    // Stale A piece.ts blocked in delegate.open() while B commits
                                    stalePieceEnteredOpen.countDown()
                                    assertTrue(releaseStaleOpens.await(5, TimeUnit.SECONDS))
                                    data = "STALE_A_100".toByteArray()
                                }
                                2 -> {
                                    // Stale A piece.ts blocked in delegate.open(), then throws IOException after B commits
                                    staleFailEnteredOpen.countDown()
                                    assertTrue(releaseStaleOpens.await(5, TimeUnit.SECONDS))
                                    throw IOException("HTTP 503 on stale A piece.ts")
                                }
                                else -> {
                                    // Real Rendition B piece.ts (seq = 500)
                                    data = "REAL_B_500".toByteArray()
                                }
                            }
                        }
                        "$baseUrl/init.mp4" -> {
                            if (initOpenAttempt.incrementAndGet() == 1) {
                                // Stale A init.mp4 blocked in delegate.open() while B commits
                                staleInitEnteredOpen.countDown()
                                assertTrue(releaseStaleOpens.await(5, TimeUnit.SECONDS))
                                data = "OLD_INIT_A".toByteArray()
                            } else {
                                data = "NEW_INIT_B".toByteArray()
                            }
                        }
                        "https://proxy-r9.example.com/alias_for_a" -> {
                            // Cross-host redirect where preOpen misses and resolvedUrl matches B's piece.ts
                            staleRedirectEnteredOpen.countDown()
                            assertTrue(releaseStaleOpens.await(5, TimeUnit.SECONDS))
                            resUrl = "$baseUrl/piece.ts"
                            data = "STALE_REDIRECT_A".toByteArray()
                        }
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

        val teeFactory = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
        val emittedInits = Collections.synchronizedList(ArrayList<Pair<String, ByteArray>>())
        val emittedSegments = Collections.synchronizedList(ArrayList<HlsTappedSegment>())
        val drops = Collections.synchronizedList(ArrayList<Pair<String, Long>>())

        // 1. Commit Rendition A (revA) BEFORE attaching listener for init, then attach listener
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/a.m3u8"))
        val revA = hub.currentSourceScopeRevision

        // Start stale init.mp4 while unattached (proves preOpen is NOT gated on activeListener != null!)
        val staleInitThread = Thread {
            readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/init.mp4"))
        }
        staleInitThread.start()
        assertTrue(staleInitEnteredOpen.await(3, TimeUnit.SECONDS))

        hub.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onInitSegment(
                    sourceGeneration: Long,
                    cacheKey: String,
                    url: String,
                    byteRange: HlsTapByteRange?,
                    bytes: ByteArray,
                    sourceScopeRevision: Long,
                    initCommitVersion: Long
                ) {
                    emittedInits.add(cacheKey to bytes)
                }

                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emittedSegments.add(segment)
                }

                override fun onMediaSegmentDropped(
                    sourceGeneration: Long,
                    reason: String,
                    sourceScopeRevision: Long
                ) {
                    drops.add(reason to sourceScopeRevision)
                }
            },
            fallbackSourceGeneration = 1L
        )

        // Start stale A piece.ts (succeeding), stale A piece.ts (failing IOException), and stale redirect
        val stalePieceThread = Thread {
            readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/piece.ts"))
        }
        stalePieceThread.start()
        assertTrue(stalePieceEnteredOpen.await(3, TimeUnit.SECONDS))

        val staleFailThrew = AtomicBoolean(false)
        val staleFailThread = Thread {
            try {
                teeFactory.createDataSource().open(buildTestDataSpec("$baseUrl/piece.ts"))
            } catch (_: IOException) {
                staleFailThrew.set(true)
            }
        }
        staleFailThread.start()
        assertTrue(staleFailEnteredOpen.await(3, TimeUnit.SECONDS))

        val staleRedirectThread = Thread {
            readFully(teeFactory.createDataSource(), buildTestDataSpec("https://proxy-r9.example.com/alias_for_a"))
        }
        staleRedirectThread.start()
        assertTrue(staleRedirectEnteredOpen.await(3, TimeUnit.SECONDS))

        // 2. While all 4 Rendition A requests are blocked in delegate.open(), Rendition B commits
        //    referencing the EXACT SAME init.mp4 and piece.ts (seq = 500)!
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/b.m3u8"))
        val revB = hub.currentSourceScopeRevision
        assertEquals(revA + 1L, revB)

        // 3. Release all blocked Rendition A requests
        releaseStaleOpens.countDown()
        staleInitThread.join(3_000L)
        stalePieceThread.join(3_000L)
        staleFailThread.join(3_000L)
        staleRedirectThread.join(3_000L)
        assertTrue("Stale failing open must still rethrow IOException to delegate caller", staleFailThrew.get())

        assertTrue("Stale Rendition A init.mp4 must NEVER be emitted or cached after B committed", emittedInits.isEmpty())
        assertNull("Bootstrap initMapBytes must remain null until B's own init.mp4 loads", hub.snapshotBootstrap().initMapBytes)
        assertTrue("Stale Rendition A piece.ts must NEVER be rebound to B's seq=500 or emitted", emittedSegments.isEmpty())
        assertTrue("Stale Rendition A open IOException must NEVER emit a drop against B", drops.isEmpty())

        // 4. Direct onMediaSegmentLoaded with matchedAtOpen = null and stale openedScopeRevision = revA
        //    must ALSO be rejected BEFORE fallback findMediaSegmentLocked can rebind to B!
        val staleDirectChunk = "STALE_DIRECT".toByteArray()
        hub.onMediaSegmentLoaded(
            sourceGeneration = 1L,
            requestUrl = "$baseUrl/piece.ts",
            resolvedUrl = "$baseUrl/piece.ts",
            requestByteRange = null,
            matchedAtOpen = null,
            chunks = listOf(staleDirectChunk),
            chunkLengths = intArrayOf(staleDirectChunk.size),
            totalBytes = staleDirectChunk.size,
            openedScopeRevision = revA
        )
        assertTrue("onMediaSegmentLoaded with stale openedScopeRevision must not rebind to B", emittedSegments.isEmpty())

        // 5. Real Rendition B init.mp4 and piece.ts (seq = 500) MUST deliver cleanly with B's bytes!
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/init.mp4"))
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/piece.ts"))

        assertEquals(1, emittedInits.size)
        assertEquals("NEW_INIT_B", String(emittedInits.single().second))
        assertEquals(1, emittedSegments.size)
        val segB = emittedSegments.single()
        assertEquals(500L, segB.sequenceNumber)
        assertEquals(revB, segB.sourceScopeRevision)
        assertEquals("REAL_B_500", String(flattenTappedSegment(segB)))
        assertTrue(drops.isEmpty())
    }

    @Test
    fun `Round9 Finding6 rendition switch reusing identical init mp4 URL and byteRange never leaks old init bytes in bootstrap snapshot`() {
        val hub = HlsStreamTapHub()
        val baseUrl = "https://cdn-r9-f6.example.com/live"
        val sharedInitUrl = "$baseUrl/init.mp4"
        val playlistA = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:10
            #EXT-X-MAP:URI="init.mp4",BYTERANGE="10@0"
            #EXTINF:2.0,
            #EXT-X-BYTERANGE:6@10
            seg_a.m4s
        """.trimIndent()
        val playlistB = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:20
            #EXT-X-MAP:URI="init.mp4",BYTERANGE="10@0"
            #EXTINF:2.0,
            #EXT-X-BYTERANGE:6@10
            seg_b.m4s
        """.trimIndent()
        val playlistBRefresh = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:21
            #EXT-X-MAP:URI="init.mp4",BYTERANGE="10@0"
            #EXTINF:2.0,
            #EXT-X-BYTERANGE:6@10
            seg_b2.m4s
        """.trimIndent()

        var currentInitPayload = "OLD_INIT_A".toByteArray()
        var currentPlaylistB = playlistB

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
                        "$baseUrl/rendition_a.m3u8" -> playlistA.toByteArray()
                        "$baseUrl/rendition_b.m3u8" -> currentPlaylistB.toByteArray()
                        sharedInitUrl -> currentInitPayload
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

        val teeFactory = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)

        // 1. Rendition A commits and caches OLD_INIT_A for init.mp4 (0..10)
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/rendition_a.m3u8"))
        readFully(teeFactory.createDataSource(), buildTestDataSpec(sharedInitUrl, position = 0L, length = 10L))
        val bootA = hub.snapshotBootstrap()
        assertTrue(bootA.sourceScopeKey.endsWith("rendition_a.m3u8"))
        assertEquals(sharedInitUrl, bootA.initMapUrl)
        assertEquals(
            HlsStreamTapHub.buildScopedInitMapCacheKey(
                bootA.sourceScopeKey,
                bootA.sourceScopeRevision,
                "$sharedInitUrl#0:10"
            ),
            bootA.initMapCacheKey
        )
        assertEquals("OLD_INIT_A", String(bootA.initMapBytes!!))

        // 2. Switch to Rendition B referencing the EXACT SAME init.mp4 URL + byte range
        //    and re-attach listener BEFORE B's init.mp4 loads!
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/rendition_b.m3u8"))
        val receivedInits = ArrayList<Pair<String, ByteArray>>()
        val bootB = hub.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onInitSegment(
                    sourceGeneration: Long,
                    cacheKey: String,
                    url: String,
                    byteRange: HlsTapByteRange?,
                    bytes: ByteArray,
                    sourceScopeRevision: Long,
                    initCommitVersion: Long
                ) {
                    receivedInits.add(cacheKey to bytes)
                }
            },
            fallbackSourceGeneration = 1L
        )
        assertTrue(bootB.sourceScopeKey.endsWith("rendition_b.m3u8"))
        assertTrue(bootB.sourceScopeRevision > bootA.sourceScopeRevision)
        assertEquals(sharedInitUrl, bootB.initMapUrl)
        assertNotEquals(
            "Rendition B's scoped initMapCacheKey MUST be disjoint from Rendition A's",
            bootA.initMapCacheKey,
            bootB.initMapCacheKey
        )
        assertEquals(
            HlsStreamTapHub.buildScopedInitMapCacheKey(
                bootB.sourceScopeKey,
                bootB.sourceScopeRevision,
                "$sharedInitUrl#0:10"
            ),
            bootB.initMapCacheKey
        )
        assertNull(
            "Bootstrap snapshot for Rendition B MUST NOT leak Rendition A's cached OLD_INIT_A bytes",
            bootB.initMapBytes
        )

        // 3. Now B's own init.mp4 (NEW_INIT_B) loads -> onInitSegment and bootstrap expose B's scoped key & NEW_INIT_B
        currentInitPayload = "NEW_INIT_B".toByteArray()
        readFully(teeFactory.createDataSource(), buildTestDataSpec(sharedInitUrl, position = 0L, length = 10L))
        assertEquals(1, receivedInits.size)
        assertEquals(bootB.initMapCacheKey, receivedInits.single().first)
        assertEquals("NEW_INIT_B", String(receivedInits.single().second))
        val bootBAfterInit = hub.snapshotBootstrap()
        assertEquals(bootB.initMapCacheKey, bootBAfterInit.initMapCacheKey)
        assertEquals("NEW_INIT_B", String(bootBAfterInit.initMapBytes!!))

        // 4. Same-rendition playlist refresh preserves B's scoped key and keeps LRU cache hit (0 extra HTTP fetch)
        currentPlaylistB = playlistBRefresh
        readFully(teeFactory.createDataSource(), buildTestDataSpec("$baseUrl/rendition_b.m3u8"))
        val bootBRefreshed = hub.snapshotBootstrap()
        assertEquals(bootB.initMapCacheKey, bootBRefreshed.initMapCacheKey)
        assertEquals("NEW_INIT_B", String(bootBRefreshed.initMapBytes!!))
    }

    @Test
    fun `Round9 Finding7 external audio playlist never blocks delayed muxed video playlist and respects mixed audio groups`() {
        val baseUrl = "https://cdn-r9-f7.example.com/live"
        val masterPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="ext_a",NAME="DemuxedA",DEFAULT=YES,URI="audio-a.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="mixed",NAME="English",DEFAULT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="mixed",NAME="Spanish",DEFAULT=NO,URI="audio-es.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="ext_a"
            video-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=4500000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2",AUDIO="mixed"
            video-v.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            muxed-b.m3u8
        """.trimIndent()
        val audioAPlaylist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:10
            #EXTINF:2.0,
            aud-a-10.aac
        """.trimIndent()
        val audioEsPlaylist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:10
            #EXTINF:2.0,
            aud-es-10.aac
        """.trimIndent()
        val muxedBPlaylist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:200
            #EXTINF:2.0,
            seg-b-200.ts
        """.trimIndent()
        val videoVPlaylist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:300
            #EXTINF:2.0,
            seg-v-300.ts
        """.trimIndent()

        val resources = mapOf(
            "$baseUrl/master.m3u8" to masterPlaylist.toByteArray(),
            "$baseUrl/audio-a.m3u8" to audioAPlaylist.toByteArray(),
            "$baseUrl/aud-a-10.aac" to "AUD_A_10".toByteArray(),
            "$baseUrl/audio-es.m3u8" to audioEsPlaylist.toByteArray(),
            "$baseUrl/aud-es-10.aac" to "AUD_ES_10".toByteArray(),
            "$baseUrl/muxed-b.m3u8" to muxedBPlaylist.toByteArray(),
            "$baseUrl/seg-b-200.ts" to "SEG_B_200".toByteArray(),
            "$baseUrl/video-v.m3u8" to videoVPlaylist.toByteArray(),
            "$baseUrl/seg-v-300.ts" to "SEG_V_300".toByteArray()
        )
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
                    data = resources[url] ?: throw IOException("404: $url")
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

        // --- Subcase 1: Exact Codex #7 repro (muxed B opens delayed, audio-a finishes first, then muxed B finishes) ---
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(factory, hub1, sourceGeneration = 1L)
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/master.m3u8"))
        assertFalse(hub1.hasIncompatibleExternalAudio)

        // Open muxed-b.m3u8 first (delayed read)
        val delayedMuxedB = tee1.createDataSource()
        delayedMuxedB.open(buildTestDataSpec("$baseUrl/muxed-b.m3u8"))
        val scratch = ByteArray(64)
        assertTrue(delayedMuxedB.read(scratch, 0, 8) > 0)

        // Open and finish earlier rendition's audio-a.m3u8 to EOF BEFORE muxed-b finishes
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/audio-a.m3u8"))

        // Now finish reading muxed-b.m3u8 to EOF -> MUST commit B's scope AND clear hasIncompatibleExternalAudio!
        while (delayedMuxedB.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        delayedMuxedB.close()

        assertTrue(
            "Delayed muxed-b.m3u8 MUST commit its scope after audio-a.m3u8 finished",
            hub1.currentSourceScopeKey.endsWith("muxed-b.m3u8")
        )
        assertFalse(
            "Pure-muxed muxed-b.m3u8 MUST have hasIncompatibleExternalAudio == false",
            hub1.hasIncompatibleExternalAudio
        )

        // Attach listener and verify audio-a.m3u8 + aud-a-10.aac arriving AFTER muxed-b commits still keep false!
        val emitted1 = ArrayList<HlsTappedSegment>()
        val formatEvents1 = ArrayList<Boolean>()
        hub1.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onPlaylistFormatResolved(
                    sourceGeneration: Long,
                    usesFmp4InitMap: Boolean,
                    hasIncompatibleExternalAudio: Boolean,
                    sourceScopeRevision: Long
                ) {
                    formatEvents1.add(hasIncompatibleExternalAudio)
                }

                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted1.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/audio-a.m3u8"))
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/aud-a-10.aac"))
        assertFalse(
            "Stale audio-a.m3u8 / aud-a-10.aac arriving after muxed-b committed MUST NOT flip hasIncompatibleExternalAudio",
            hub1.hasIncompatibleExternalAudio
        )
        assertTrue("No incompatible audio format event should fire for muxed-b", formatEvents1.none { it })

        // B's media segment delivers cleanly!
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/seg-b-200.ts"))
        assertEquals(1, emitted1.size)
        assertEquals("SEG_B_200", String(flattenTappedSegment(emitted1.single())))

        // --- Subcase 2: Mixed audio group variant V (default muxed English + external audio-es.m3u8) ---
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(factory, hub2, sourceGeneration = 1L)
        val formatEvents2 = ArrayList<Boolean>()
        hub2.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onPlaylistFormatResolved(
                    sourceGeneration: Long,
                    usesFmp4InitMap: Boolean,
                    hasIncompatibleExternalAudio: Boolean,
                    sourceScopeRevision: Long
                ) {
                    formatEvents2.add(hasIncompatibleExternalAudio)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/master.m3u8"))
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/video-v.m3u8"))
        assertFalse("Mixed-group variant V with default muxed English starts compatible", hub2.hasIncompatibleExternalAudio)

        // Unrelated audio-a.m3u8 MUST NOT poison mixed-group variant V!
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/audio-a.m3u8"))
        assertFalse("Unrelated audio-a.m3u8 must NOT poison variant V", hub2.hasIncompatibleExternalAudio)

        // V's OWN external audio-es.m3u8 loads -> MUST flip hasIncompatibleExternalAudio == true!
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/audio-es.m3u8"))
        assertTrue(
            "Mixed-group variant V loading its own external audio-es.m3u8 MUST flip hasIncompatibleExternalAudio == true",
            hub2.hasIncompatibleExternalAudio
        )
        assertTrue(formatEvents2.last())

        // Refreshing V stays incompatible because audio-es.m3u8 was observed for V
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/video-v.m3u8"))
        assertTrue(hub2.hasIncompatibleExternalAudio)

        // Switching to pure-muxed B (even with LL-HLS blocking reload params _HLS_msn/_HLS_part!)
        // matches Master variant B and clears hasIncompatibleExternalAudio back to false!
        hub2.onPlaylistLoaded(
            sourceGeneration = 1L,
            requestUrl = "$baseUrl/muxed-b.m3u8?_HLS_msn=200&_HLS_part=0",
            resolvedUrl = "$baseUrl/muxed-b.m3u8?_HLS_msn=200&_HLS_part=0",
            rawText = muxedBPlaylist
        )
        assertFalse(hub2.hasIncompatibleExternalAudio)
        // Late LL-HLS external audio reload from unrelated variant A still cannot poison LL-HLS muxed B
        hub2.onPlaylistLoaded(
            sourceGeneration = 1L,
            requestUrl = "$baseUrl/audio-a.m3u8?_HLS_msn=10&_HLS_part=0",
            resolvedUrl = "$baseUrl/audio-a.m3u8?_HLS_msn=10&_HLS_part=0",
            rawText = audioAPlaylist
        )
        assertFalse(hub2.hasIncompatibleExternalAudio)
    }

    @Test
    fun `Round10 Finding7A already attached listener never receives incompatible external audio before delayed muxed B commits and detects mixed or demuxed variant on commit`() {
        val baseUrl = "https://cdn-r10-f7a.example.com/live"
        val masterPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="ext_a",NAME="DemuxedA",DEFAULT=YES,URI="audio-a.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="mixed",NAME="English",DEFAULT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="mixed",NAME="Spanish",DEFAULT=NO,URI="audio-es.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="ext_a"
            video-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=4500000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2",AUDIO="mixed"
            video-v.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            muxed-b.m3u8
        """.trimIndent()
        val audioA = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:2.0,\naud-a-1.aac"
        val audioEs = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:2.0,\naud-es-1.aac"
        val videoA = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:2.0,\nvid-a-1.ts"
        val videoV = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:50\n#EXTINF:2.0,\nvid-v-50.ts"
        val muxedB = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:100\n#EXTINF:2.0,\nseg-b-100.ts"

        val resources = mapOf(
            "$baseUrl/master.m3u8" to masterPlaylist.toByteArray(),
            "$baseUrl/audio-a.m3u8" to audioA.toByteArray(),
            "$baseUrl/aud-a-1.aac" to "AUD_A_1".toByteArray(),
            "$baseUrl/audio-es.m3u8" to audioEs.toByteArray(),
            "$baseUrl/aud-es-1.aac" to "AUD_ES_1".toByteArray(),
            "$baseUrl/video-a.m3u8" to videoA.toByteArray(),
            "$baseUrl/video-v.m3u8" to videoV.toByteArray(),
            "$baseUrl/muxed-b.m3u8" to muxedB.toByteArray(),
            "$baseUrl/seg-b-100.ts" to "SEG_B_100".toByteArray()
        )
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
                    data = resources[url] ?: throw IOException("404: $url")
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

        // Case 1: Listener ALREADY attached before muxed B finishes; audio-a.m3u8 + aud-a-1.aac finish first!
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(factory, hub1, sourceGeneration = 1L)
        val formatEvents1 = ArrayList<Pair<Boolean, Long>>()
        val emitted1 = ArrayList<HlsTappedSegment>()
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/master.m3u8"))
        hub1.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onPlaylistFormatResolved(
                    sourceGeneration: Long,
                    usesFmp4InitMap: Boolean,
                    hasIncompatibleExternalAudio: Boolean,
                    sourceScopeRevision: Long
                ) {
                    formatEvents1.add(hasIncompatibleExternalAudio to sourceScopeRevision)
                }

                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted1.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )

        val delayedB = tee1.createDataSource()
        delayedB.open(buildTestDataSpec("$baseUrl/muxed-b.m3u8"))
        val scratch = ByteArray(64)
        assertTrue(delayedB.read(scratch, 0, 8) > 0)

        // Old A's external audio playlist + segment finish BEFORE delayed muxed B commits!
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/audio-a.m3u8"))
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/aud-a-1.aac"))
        assertFalse(
            "External audio arriving before video variant commits on a muxed Master MUST NOT set hasIncompatibleExternalAudio",
            hub1.hasIncompatibleExternalAudio
        )
        assertTrue(
            "Attached listener MUST NOT receive premature incompatible external audio callback",
            formatEvents1.isEmpty()
        )

        // Now muxed B finishes -> commits cleanly with hasIncompatibleExternalAudio == false and scopeRevision > 0
        while (delayedB.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        delayedB.close()
        assertFalse(hub1.hasIncompatibleExternalAudio)
        assertEquals(1, formatEvents1.size)
        assertFalse(formatEvents1.single().first)
        assertEquals(hub1.currentSourceScopeRevision, formatEvents1.single().second)

        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/seg-b-100.ts"))
        assertEquals(1, emitted1.size)
        assertEquals("SEG_B_100", String(flattenTappedSegment(emitted1.single())))

        // Case 2: Mixed-group variant V whose own audio-es.m3u8 finishes BEFORE V commits -> flags on V commit!
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(factory, hub2, sourceGeneration = 1L)
        val formatEvents2 = ArrayList<Pair<Boolean, Long>>()
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/master.m3u8"))
        hub2.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onPlaylistFormatResolved(
                    sourceGeneration: Long,
                    usesFmp4InitMap: Boolean,
                    hasIncompatibleExternalAudio: Boolean,
                    sourceScopeRevision: Long
                ) {
                    formatEvents2.add(hasIncompatibleExternalAudio to sourceScopeRevision)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/audio-es.m3u8"))
        assertFalse("Must wait for video variant commit before flagging", hub2.hasIncompatibleExternalAudio)
        assertTrue(formatEvents2.isEmpty())

        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/video-v.m3u8"))
        assertTrue(
            "Committing mixed-group variant V after its own audio-es.m3u8 MUST flag hasIncompatibleExternalAudio",
            hub2.hasIncompatibleExternalAudio
        )
        assertEquals(1, formatEvents2.size)
        assertTrue(formatEvents2.single().first)
        assertEquals(hub2.currentSourceScopeRevision, formatEvents2.single().second)

        // Case 3: Demuxed variant A committing after audio-a.m3u8 -> flags on A commit!
        val hub3 = HlsStreamTapHub()
        val tee3 = TeeingHlsDataSource.Factory(factory, hub3, sourceGeneration = 1L)
        val formatEvents3 = ArrayList<Boolean>()
        readFully(tee3.createDataSource(), buildTestDataSpec("$baseUrl/master.m3u8"))
        hub3.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onPlaylistFormatResolved(
                    sourceGeneration: Long,
                    usesFmp4InitMap: Boolean,
                    hasIncompatibleExternalAudio: Boolean,
                    sourceScopeRevision: Long
                ) {
                    formatEvents3.add(hasIncompatibleExternalAudio)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(tee3.createDataSource(), buildTestDataSpec("$baseUrl/audio-a.m3u8"))
        assertFalse(hub3.hasIncompatibleExternalAudio)
        readFully(tee3.createDataSource(), buildTestDataSpec("$baseUrl/video-a.m3u8"))
        assertTrue(hub3.hasIncompatibleExternalAudio)
        assertEquals(listOf(true), formatEvents3)
    }

    @Test
    fun `Round10 Finding7B late stale demuxed-only Master A never overwrites committed muxed Master B and Video B`() {
        val baseUrl = "https://cdn-r10-f7b.example.com/live"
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
        val videoB1 = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:10\n#EXTINF:2.0,\nseg-b-10.ts"
        val videoB2 = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:11\n#EXTINF:2.0,\nseg-b-11.ts"

        var activeVideoBText = videoB1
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
                        "$baseUrl/video-b.m3u8" -> activeVideoBText.toByteArray()
                        "$baseUrl/seg-b-10.ts" -> "SEG_B_10".toByteArray()
                        "$baseUrl/seg-b-11.ts" -> "SEG_B_11".toByteArray()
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
        val formatEvents = ArrayList<Pair<Boolean, Long>>()
        val emitted = ArrayList<HlsTappedSegment>()
        hub.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onPlaylistFormatResolved(
                    sourceGeneration: Long,
                    usesFmp4InitMap: Boolean,
                    hasIncompatibleExternalAudio: Boolean,
                    sourceScopeRevision: Long
                ) {
                    formatEvents.add(hasIncompatibleExternalAudio to sourceScopeRevision)
                }

                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )

        // 1. Demuxed-only Master A opens FIRST (order = 1) and stalls mid-read
        val staleMasterA = tee.createDataSource()
        staleMasterA.open(buildTestDataSpec("$baseUrl/master-a.m3u8"))
        val scratch = ByteArray(64)
        assertTrue(staleMasterA.read(scratch, 0, 8) > 0)

        // 2. Muxed Master B (order = 2) and Video B (order = 3) open and commit cleanly
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/master-b.m3u8"))
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/video-b.m3u8"))
        val revB = hub.currentSourceScopeRevision
        val scopeB = hub.currentSourceScopeKey
        assertFalse(hub.hasIncompatibleExternalAudio)
        assertTrue(scopeB.endsWith("video-b.m3u8"))

        // 3. Stale demuxed-only Master A (order = 1) finally finishes EOF -> MUST be rejected!
        while (staleMasterA.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        staleMasterA.close()

        assertFalse(
            "Late demuxed-only Master A MUST NOT poison hasIncompatibleExternalAudio after Master B + Video B committed",
            hub.hasIncompatibleExternalAudio
        )
        assertEquals(scopeB, hub.currentSourceScopeKey)
        assertEquals(revB, hub.currentSourceScopeRevision)
        assertTrue("No incompatible audio event may fire for stale Master A", formatEvents.none { it.first })

        // 4. Direct callers (playlistOpenOrder == 0L) with stale scope revision OR unrelated demuxed-only Master
        //    MUST ALSO be rejected!
        hub.onPlaylistLoaded(
            sourceGeneration = 1L,
            requestUrl = "$baseUrl/master-a.m3u8",
            resolvedUrl = "$baseUrl/master-a.m3u8",
            rawText = demuxedOnlyMasterA,
            openedAtScopeRevision = revB - 1L,
            playlistOpenOrder = 0L
        )
        hub.onPlaylistLoaded(
            sourceGeneration = 1L,
            requestUrl = "$baseUrl/master-a.m3u8",
            resolvedUrl = "$baseUrl/master-a.m3u8",
            rawText = demuxedOnlyMasterA,
            openedAtScopeRevision = 0L,
            playlistOpenOrder = 0L
        )
        assertFalse(hub.hasIncompatibleExternalAudio)
        assertTrue(formatEvents.none { it.first })

        // 5. Refreshing Video B and reading B segments stays compatible and delivers all bytes!
        activeVideoBText = videoB2
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/video-b.m3u8"))
        assertFalse("Refreshing Video B MUST keep hasIncompatibleExternalAudio == false", hub.hasIncompatibleExternalAudio)
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/seg-b-10.ts"))
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/seg-b-11.ts"))
        assertEquals(listOf("SEG_B_10", "SEG_B_11"), emitted.map { String(flattenTappedSegment(it)) })
    }

    @Test
    fun `Round10 Finding7C shared URI with distinct byte ranges classifies muxed B range as video and keeps old external audio range pass-through`() {
        val baseUrl = "https://cdn-r10-f7c.example.com/live"
        val masterPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="ext_a",NAME="DemuxedA",DEFAULT=YES,URI="audio-a.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="ext_a"
            video-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            muxed-b.m3u8
        """.trimIndent()
        val audioAPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:10
            #EXTINF:2.0,
            #EXT-X-BYTERANGE:64@0
            common.m4s
        """.trimIndent()
        val muxedBPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:20
            #EXTINF:2.0,
            #EXT-X-BYTERANGE:64@64
            common.m4s
        """.trimIndent()

        val audioPayload = ByteArray(64) { ('A'.code + (it % 26)).toByte() }
        val videoPayload = ByteArray(64) { ('V'.code + (it % 5)).toByte() }
        val combinedCommonM4s = audioPayload + videoPayload

        val resources = mapOf(
            "$baseUrl/master.m3u8" to masterPlaylist.toByteArray(),
            "$baseUrl/audio-a.m3u8" to audioAPlaylist.toByteArray(),
            "$baseUrl/muxed-b.m3u8" to muxedBPlaylist.toByteArray(),
            "$baseUrl/common.m4s" to combinedCommonM4s
        )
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
        val emitted = ArrayList<HlsTappedSegment>()
        val drops = ArrayList<String>()
        hub.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted.add(segment)
                }

                override fun onMediaSegmentDropped(
                    sourceGeneration: Long,
                    reason: String,
                    sourceScopeRevision: Long
                ) {
                    drops.add(reason)
                }
            },
            fallbackSourceGeneration = 1L
        )

        // 1. Load Master, old A's external audio playlist (common.m4s 64@0), and muxed B (common.m4s 64@64)
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/master.m3u8"))
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/audio-a.m3u8"))
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/muxed-b.m3u8"))
        assertFalse(hub.hasIncompatibleExternalAudio)

        // Byte-range-aware classification checks
        assertTrue(
            hub.isExternalAudioResource(
                "$baseUrl/common.m4s",
                "$baseUrl/common.m4s",
                HlsTapByteRange(offset = 0L, length = 64L)
            )
        )
        assertFalse(
            hub.isExternalAudioResource(
                "$baseUrl/common.m4s",
                "$baseUrl/common.m4s",
                HlsTapByteRange(offset = 64L, length = 64L)
            )
        )
        val peekAudio = hub.peekRegisteredResource("$baseUrl/common.m4s", HlsTapByteRange(0L, 64L))
        assertTrue("common.m4s 64@0 MUST be classified as external audio", peekAudio.isExternalAudio)
        val peekVideo = hub.peekRegisteredResource("$baseUrl/common.m4s", HlsTapByteRange(64L, 64L))
        assertFalse("common.m4s 64@64 MUST NOT be misclassified as external audio", peekVideo.isExternalAudio)
        assertNotNull("common.m4s 64@64 MUST resolve to B's registered video media segment", peekVideo.mediaSegment)

        // 2. Read old external audio common.m4s 64@0 -> pass-through (0 emitted, stays compatible)
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/common.m4s", position = 0L, length = 64L))
        assertTrue("External audio range 64@0 MUST remain pass-through", emitted.isEmpty())
        assertFalse(hub.hasIncompatibleExternalAudio)

        // 3. Read B's video common.m4s 64@64 -> MUST deliver B's 64 video bytes cleanly!
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/common.m4s", position = 64L, length = 64L))
        assertEquals("B's video range 64@64 MUST emit 1 segment", 1, emitted.size)
        val segB = emitted.single()
        assertEquals(20L, segB.sequenceNumber)
        assertEquals(HlsTapByteRange(offset = 64L, length = 64L), segB.byteRange)
        assertArrayEquals(videoPayload, flattenTappedSegment(segB))
        assertTrue(drops.isEmpty())
    }

    @Test
    fun `Round11 Finding7C_2 cross-host redirect to external audio never hijacks video segment or init via path-query fallback`() {
        val masterUrl = "https://master.example/master.m3u8"
        val audioPlaylistUrl = "https://audio.example/audio-a.m3u8"
        val videoPlaylistUrl = "https://video.example/muxed-b.m3u8"
        val audioChunkUrl = "https://audio.example/chunk.m4s"
        val videoChunkUrl = "https://video.example/chunk.m4s"
        val audioInitUrl = "https://audio.example/init.mp4"
        val videoInitUrl = "https://video.example/init.mp4"
        val redirStartUrl = "https://redir.example/start"
        val redirSamePathUrl = "https://redir.example/chunk.m4s"
        val redirInitStartUrl = "https://redir.example/init-start"

        val masterPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="ext_a",NAME="DemuxedA",DEFAULT=YES,URI="$audioPlaylistUrl"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="ext_a"
            https://video.example/video-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            $videoPlaylistUrl
        """.trimIndent()
        val audioAPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:10
            #EXT-X-MAP:URI="init.mp4",BYTERANGE="64@0"
            #EXTINF:2.0,
            #EXT-X-BYTERANGE:64@0
            chunk.m4s
        """.trimIndent()
        val muxedBPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:20
            #EXT-X-MAP:URI="init.mp4",BYTERANGE="64@0"
            #EXTINF:2.0,
            #EXT-X-BYTERANGE:64@0
            chunk.m4s
        """.trimIndent()

        val audioInitBytes = ByteArray(64) { 'a'.code.toByte() }
        val videoInitBytes = ByteArray(64) { 'v'.code.toByte() }
        val audioChunkBytes = ByteArray(64) { 'A'.code.toByte() }
        val videoChunkBytes = ByteArray(64) { 'V'.code.toByte() }

        val redirects = mapOf(
            redirStartUrl to audioChunkUrl,
            redirSamePathUrl to audioChunkUrl,
            redirInitStartUrl to audioInitUrl
        )
        val resources = mapOf(
            masterUrl to masterPlaylist.toByteArray(),
            audioPlaylistUrl to audioAPlaylist.toByteArray(),
            videoPlaylistUrl to muxedBPlaylist.toByteArray(),
            audioInitUrl to audioInitBytes,
            videoInitUrl to videoInitBytes,
            audioChunkUrl to audioChunkBytes,
            videoChunkUrl to videoChunkBytes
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
        val emittedSegments = ArrayList<HlsTappedSegment>()
        val emittedInits = ArrayList<ByteArray>()
        val drops = ArrayList<String>()
        hub.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onInitSegment(
                    sourceGeneration: Long,
                    cacheKey: String,
                    url: String,
                    byteRange: HlsTapByteRange?,
                    bytes: ByteArray,
                    sourceScopeRevision: Long,
                    initCommitVersion: Long
                ) {
                    emittedInits.add(bytes)
                }

                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emittedSegments.add(segment)
                }

                override fun onMediaSegmentDropped(
                    sourceGeneration: Long,
                    reason: String,
                    sourceScopeRevision: Long
                ) {
                    drops.add(reason)
                }
            },
            fallbackSourceGeneration = 1L
        )

        readFully(tee.createDataSource(), buildTestDataSpec(masterUrl))
        readFully(tee.createDataSource(), buildTestDataSpec(audioPlaylistUrl))
        readFully(tee.createDataSource(), buildTestDataSpec(videoPlaylistUrl))
        assertFalse(hub.hasIncompatibleExternalAudio)
        val revB = hub.currentSourceScopeRevision
        val range64 = HlsTapByteRange(offset = 0L, length = 64L)

        // Confirmed external audio check MUST return true for cross-host redirects to audio.example,
        // and false for exact current-scope video.example!
        assertTrue(hub.isConfirmedExternalAudioResource(redirStartUrl, audioChunkUrl, range64))
        assertTrue(hub.isConfirmedExternalAudioResource(redirSamePathUrl, audioChunkUrl, range64))
        assertTrue(hub.isConfirmedExternalAudioResource(redirInitStartUrl, audioInitUrl, range64))
        assertFalse(hub.isConfirmedExternalAudioResource(videoChunkUrl, videoChunkUrl, range64))
        assertFalse(hub.isConfirmedExternalAudioResource(videoInitUrl, videoInitUrl, range64))

        // 1. Redirect to external audio init -> MUST stay pass-through (0 init callbacks, cache stays empty!)
        readFully(tee.createDataSource(), buildTestDataSpec(redirInitStartUrl, position = 0L, length = 64L))
        assertTrue("Cross-host redirect to external audio init MUST NOT emit or cache audio init", emittedInits.isEmpty())
        assertNull(hub.snapshotBootstrap().initMapBytes)

        // 2. Redirect from unregistered /start AND same-path /chunk.m4s -> external audio chunk.m4s:
        //    MUST stay pass-through (0 video segments emitted!)
        readFully(tee.createDataSource(), buildTestDataSpec(redirStartUrl, position = 0L, length = 64L))
        readFully(tee.createDataSource(), buildTestDataSpec(redirSamePathUrl, position = 0L, length = 64L))
        assertTrue("Cross-host redirect to external audio chunk MUST NOT emit as video segment", emittedSegments.isEmpty())

        // 3. Direct onMediaSegmentLoaded with cross-host redirect to external audio (both null and fuzzy matchedAtOpen)
        //    MUST drop silently!
        val segBMeta = hub.findMediaSegment(videoChunkUrl, videoChunkUrl, range64)
        assertNotNull(segBMeta)
        hub.onMediaSegmentLoaded(
            sourceGeneration = 1L,
            requestUrl = redirStartUrl,
            resolvedUrl = audioChunkUrl,
            requestByteRange = range64,
            matchedAtOpen = null,
            chunks = listOf(audioChunkBytes),
            chunkLengths = intArrayOf(audioChunkBytes.size),
            totalBytes = audioChunkBytes.size,
            openedScopeRevision = revB
        )
        hub.onMediaSegmentLoaded(
            sourceGeneration = 1L,
            requestUrl = redirSamePathUrl,
            resolvedUrl = audioChunkUrl,
            requestByteRange = range64,
            matchedAtOpen = segBMeta,
            chunks = listOf(audioChunkBytes),
            chunkLengths = intArrayOf(audioChunkBytes.size),
            totalBytes = audioChunkBytes.size,
            openedScopeRevision = revB
        )
        assertTrue("Direct onMediaSegmentLoaded for external audio redirect MUST drop silently", emittedSegments.isEmpty())
        assertTrue(drops.isEmpty())

        // 4. Real video init + real video chunk.m4s -> MUST deliver B's init and B's seq=20 cleanly!
        readFully(tee.createDataSource(), buildTestDataSpec(videoInitUrl, position = 0L, length = 64L))
        readFully(tee.createDataSource(), buildTestDataSpec(videoChunkUrl, position = 0L, length = 64L))
        assertEquals(1, emittedInits.size)
        assertArrayEquals(videoInitBytes, emittedInits.single())
        assertEquals(1, emittedSegments.size)
        assertEquals(20L, emittedSegments.single().sequenceNumber)
        assertArrayEquals(videoChunkBytes, flattenTappedSegment(emittedSegments.single()))
        assertTrue(drops.isEmpty())
    }

    @Test
    fun `Round11 Finding7A mixed variant B does not inherit stale external audio observation from demuxed A sharing same audio URI`() {
        val baseUrl = "https://cdn-r11-f7a.example.com/live"
        val masterPlaylist = """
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
        val videoA = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:2.0,\nseg-a-1.ts"
        val sharedAudio = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:2.0,\naud-1.aac"
        val mixedB1 = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:10\n#EXTINF:2.0,\nseg-b-10.ts"
        val mixedB2 = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:11\n#EXTINF:2.0,\nseg-b-11.ts"

        var currentMixedB = mixedB1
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
                        "$baseUrl/master.m3u8" -> masterPlaylist.toByteArray()
                        "$baseUrl/video-a.m3u8" -> videoA.toByteArray()
                        "$baseUrl/shared-audio.m3u8" -> sharedAudio.toByteArray()
                        "$baseUrl/mixed-b.m3u8" -> currentMixedB.toByteArray()
                        "$baseUrl/seg-b-10.ts" -> "MIXED_B_10".toByteArray()
                        "$baseUrl/seg-b-11.ts" -> "MIXED_B_11".toByteArray()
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

        // Case 1: video-a -> shared-audio -> switch to mixed-b (no external audio requested for B!)
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(factory, hub1, sourceGeneration = 1L)
        val emitted1 = ArrayList<HlsTappedSegment>()
        val formatEvents1 = ArrayList<Boolean>()
        hub1.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onPlaylistFormatResolved(
                    sourceGeneration: Long,
                    usesFmp4InitMap: Boolean,
                    hasIncompatibleExternalAudio: Boolean,
                    sourceScopeRevision: Long
                ) {
                    formatEvents1.add(hasIncompatibleExternalAudio)
                }

                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted1.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )

        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/master.m3u8"))
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/video-a.m3u8"))
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/shared-audio.m3u8"))
        assertTrue(hub1.hasIncompatibleExternalAudio)

        // Switch to mixed B using default muxed audio (NO shared-audio.m3u8 request for B)
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/mixed-b.m3u8"))
        assertFalse(
            "Mixed variant B MUST NOT inherit stale shared-audio.m3u8 observation from demuxed A",
            hub1.hasIncompatibleExternalAudio
        )
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/seg-b-10.ts"))
        currentMixedB = mixedB2
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/mixed-b.m3u8"))
        assertFalse("Refreshing mixed B MUST remain compatible", hub1.hasIncompatibleExternalAudio)
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/seg-b-11.ts"))
        assertEquals(listOf("MIXED_B_10", "MIXED_B_11"), emitted1.map { String(flattenTappedSegment(it)) })

        // Control: if B subsequently opens shared-audio.m3u8, Hub MUST flip hasIncompatibleExternalAudio = true!
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/shared-audio.m3u8"))
        assertTrue(
            "Explicitly opening shared-audio.m3u8 while on mixed B MUST flip hasIncompatibleExternalAudio = true",
            hub1.hasIncompatibleExternalAudio
        )
        assertTrue(formatEvents1.last())

        // Case 2: shared-audio finished BEFORE video-a committed, then switch to mixed-b -> STILL compatible!
        currentMixedB = mixedB1
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(factory, hub2, sourceGeneration = 1L)
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/master.m3u8"))
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/shared-audio.m3u8"))
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/video-a.m3u8"))
        assertTrue(hub2.hasIncompatibleExternalAudio)
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/mixed-b.m3u8"))
        assertFalse(
            "Mixed variant B MUST NOT inherit shared-audio.m3u8 observed before demuxed A committed",
            hub2.hasIncompatibleExternalAudio
        )
    }

    @Test
    fun `Round11 Finding7B replacement Master B promoting shared m3u8 from external audio to muxed video commits B scope cleanly`() {
        val baseUrl = "https://cdn-r11-f7b.example.com/live"
        val masterAMixed = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="ext_a",NAME="ExtAudio",DEFAULT=YES,URI="shared.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="ext_a"
            video-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            muxed-a.m3u8
        """.trimIndent()
        val masterADemuxedOnly = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="ext_a",NAME="ExtAudio",DEFAULT=YES,URI="shared.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="ext_a"
            video-a.m3u8
        """.trimIndent()
        val masterB = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2"
            shared.m3u8
        """.trimIndent()
        val sharedAsAudio = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:2.0,\naud-a-1.aac"
        val sharedAsVideo = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:30
            #EXTINF:2.0,
            seg-b-30.ts
            #EXTINF:2.0,
            seg-b-31.ts
        """.trimIndent()

        var sharedPlaylistText = sharedAsAudio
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
                        "$baseUrl/master-a-mixed.m3u8" -> masterAMixed.toByteArray()
                        "$baseUrl/master-a-demux.m3u8" -> masterADemuxedOnly.toByteArray()
                        "$baseUrl/master-b.m3u8" -> masterB.toByteArray()
                        "$baseUrl/shared.m3u8" -> sharedPlaylistText.toByteArray()
                        "$baseUrl/seg-b-30.ts" -> "PROMOTED_B_30".toByteArray()
                        "$baseUrl/seg-b-31.ts" -> "PROMOTED_B_31".toByteArray()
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

        // Case 1: Master A (mixed) declares shared.m3u8 as external audio, loads it as audio, then
        //         Master B replaces Master A promoting shared.m3u8 to muxed video!
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(factory, hub1, sourceGeneration = 1L)
        val emitted1 = ArrayList<HlsTappedSegment>()
        hub1.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted1.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )
        sharedPlaylistText = sharedAsAudio
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/master-a-mixed.m3u8"))
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/shared.m3u8"))
        assertTrue(hub1.isExternalAudioResource("$baseUrl/shared.m3u8", "$baseUrl/shared.m3u8"))

        sharedPlaylistText = sharedAsVideo
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/master-b.m3u8"))
        assertFalse(
            "After Master B declares shared.m3u8 as video, it MUST no longer be classified as external audio",
            hub1.isExternalAudioResource("$baseUrl/shared.m3u8", "$baseUrl/shared.m3u8")
        )
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/shared.m3u8"))

        assertFalse(hub1.hasIncompatibleExternalAudio)
        assertTrue(hub1.currentSourceScopeKey.endsWith("shared.m3u8"))
        assertNotNull(hub1.findMediaSegment("$baseUrl/seg-b-30.ts", "$baseUrl/seg-b-30.ts", null))
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/seg-b-30.ts"))
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/seg-b-31.ts"))
        assertEquals(listOf("PROMOTED_B_30", "PROMOTED_B_31"), emitted1.map { String(flattenTappedSegment(it)) })

        // Case 2: Master A was demuxed-only (hasIncompatibleExternalAudio = true), then Master B replaces
        //         it promoting shared.m3u8 to muxed video -> loading shared.m3u8 resets incompatible flag!
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(factory, hub2, sourceGeneration = 1L)
        sharedPlaylistText = sharedAsAudio
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/master-a-demux.m3u8"))
        assertTrue(hub2.hasIncompatibleExternalAudio)

        sharedPlaylistText = sharedAsVideo
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/master-b.m3u8"))
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/shared.m3u8"))
        assertFalse(
            "Committing Master B's promoted muxed shared.m3u8 MUST reset hasIncompatibleExternalAudio = false",
            hub2.hasIncompatibleExternalAudio
        )
        assertTrue(hub2.currentSourceScopeKey.endsWith("shared.m3u8"))
    }

    @Test
    fun `Round12 Finding2_7C exact video redirecting to old external audio or opposite role never emits wrong bytes and retry succeeds`() {
        val masterUrl = "https://streams.test/master.m3u8"
        val audioPlaylistUrl = "https://audio.test/audio-old.m3u8"
        val audioSegUrl = "https://audio.test/aud-old-1.m4s"
        val videoPlaylistUrl = "https://streams.test/muxed-a.m3u8"
        val initUrl = "https://streams.test/init.m4s"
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
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:1
            #EXTINF:2.0,
            $audioSegUrl
        """.trimIndent()
        val muxedA = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-MAP:URI="$initUrl"
            #EXTINF:2.0,
            $seg41Url
            #EXTINF:2.0,
            $seg42Url
        """.trimIndent()

        val seg41RedirectMode = AtomicInteger(0) // 0 -> redirect to audioSegUrl, 1 -> redirect to initUrl, 2 -> real video
        val initRedirectToMedia = AtomicBoolean(false)
        val resources = mapOf(
            masterUrl to master.toByteArray(),
            audioPlaylistUrl to audioOld.toByteArray(),
            audioSegUrl to "OLD_EXTERNAL_AUDIO_BYTES".toByteArray(),
            videoPlaylistUrl to muxedA.toByteArray(),
            initUrl to "REAL_INIT_BYTES".toByteArray(),
            seg41Url to "REAL_VIDEO_41".toByteArray(),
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
                    finalUrl = when {
                        reqUrl == seg41Url && seg41RedirectMode.get() == 0 -> audioSegUrl
                        reqUrl == seg41Url && seg41RedirectMode.get() == 1 -> initUrl
                        reqUrl == initUrl && initRedirectToMedia.get() -> seg42Url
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

        val hub = HlsStreamTapHub()
        val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
        val emittedInits = ArrayList<ByteArray>()
        val emittedSegments = ArrayList<HlsTappedSegment>()
        val drops = ArrayList<String>()
        hub.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onInitSegment(
                    sourceGeneration: Long,
                    cacheKey: String,
                    url: String,
                    byteRange: HlsTapByteRange?,
                    bytes: ByteArray,
                    sourceScopeRevision: Long,
                    initCommitVersion: Long
                ) {
                    emittedInits.add(bytes)
                }

                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emittedSegments.add(segment)
                }

                override fun onMediaSegmentDropped(
                    sourceGeneration: Long,
                    reason: String,
                    sourceScopeRevision: Long
                ) {
                    drops.add(reason)
                }
            },
            fallbackSourceGeneration = 1L
        )

        readFully(tee.createDataSource(), buildTestDataSpec(masterUrl))
        readFully(tee.createDataSource(), buildTestDataSpec(audioPlaylistUrl))
        readFully(tee.createDataSource(), buildTestDataSpec(videoPlaylistUrl))
        assertFalse(hub.hasIncompatibleExternalAudio)

        // 1. Exact Codex Repro 1: seg-a-41.m4s redirects to known old external audio URL -> MUST NOT deliver audio bytes!
        seg41RedirectMode.set(0)
        readFully(tee.createDataSource(), buildTestDataSpec(seg41Url))
        assertTrue("Redirected external audio bytes MUST NOT emit as seg-a-41.m4s", emittedSegments.isEmpty())
        assertEquals("Redirect conflict MUST emit 1 recoverable keyed drop", 1, drops.size)
        val (_, dropKey1) = HlsStreamTapHub.parseDropReason(drops.single())
        assertTrue("Drop recovery key MUST reference seg-a-41.m4s, got $dropKey1", dropKey1?.startsWith("seg:") == true)

        // 2. Exact media -> exact init role conflict -> MUST NOT emit init bytes as video segment!
        seg41RedirectMode.set(1)
        readFully(tee.createDataSource(), buildTestDataSpec(seg41Url))
        assertTrue("Media redirecting to exact init MUST NOT emit as media segment", emittedSegments.isEmpty())
        assertEquals(2, drops.size)

        // 3. Exact init -> exact media role conflict -> MUST NOT pollute init cache with video bytes!
        initRedirectToMedia.set(true)
        readFully(tee.createDataSource(), buildTestDataSpec(initUrl))
        assertTrue("Init redirecting to exact media MUST NOT emit or cache init", emittedInits.isEmpty())
        assertNull(hub.snapshotBootstrap().initMapBytes)
        assertEquals(3, drops.size)
        val (_, initDropKey) = HlsStreamTapHub.parseDropReason(drops.last())
        assertTrue("Init role conflict drop key MUST start with init:, got $initDropKey", initDropKey?.startsWith("init:") == true)

        // 4. Direct onMediaSegmentLoaded / onInitSegmentLoaded with conflicting redirect URLs MUST also reject!
        val seg41Meta = hub.findMediaSegment(seg41Url, seg41Url, null)!!
        val initMeta = hub.findInitSegment(initUrl, initUrl, null)!!
        val badBytes = "BAD_REDIRECT_PAYLOAD".toByteArray()
        hub.onMediaSegmentLoaded(
            sourceGeneration = 1L,
            requestUrl = seg41Url,
            resolvedUrl = audioSegUrl,
            requestByteRange = null,
            matchedAtOpen = seg41Meta,
            chunks = listOf(badBytes),
            chunkLengths = intArrayOf(badBytes.size),
            totalBytes = badBytes.size,
            openedScopeRevision = hub.currentSourceScopeRevision
        )
        hub.onInitSegmentLoaded(
            sourceGeneration = 1L,
            initSegment = initMeta,
            bytes = badBytes,
            sourceScopeRevision = hub.currentSourceScopeRevision,
            requestUrl = initUrl,
            resolvedUrl = audioSegUrl
        )
        assertTrue(emittedSegments.isEmpty())
        assertTrue(emittedInits.isEmpty())

        // 5. Real retry of init.m4s and seg-a-41.m4s -> MUST deliver real init and real video bytes cleanly!
        initRedirectToMedia.set(false)
        seg41RedirectMode.set(2)
        readFully(tee.createDataSource(), buildTestDataSpec(initUrl))
        readFully(tee.createDataSource(), buildTestDataSpec(seg41Url))
        assertEquals(1, emittedInits.size)
        assertEquals("REAL_INIT_BYTES", String(emittedInits.single()))
        assertEquals(1, emittedSegments.size)
        assertEquals(41L, emittedSegments.single().sequenceNumber)
        assertEquals("REAL_VIDEO_41", String(flattenTappedSegment(emittedSegments.single())))
    }

    @Test
    fun `Round12 Finding2_7C fuzzy pre-open alias init redirecting to exact media delivers media without overwriting init cache`() {
        val playlistUrl = "https://streams.test/live.m3u8"
        val initUrl = "https://streams.test/init.m4s"
        val seg44Url = "https://streams.test/seg-44.m4s"
        val aliasInitUrl = "https://alias.test/init.m4s"

        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:44
            #EXT-X-MAP:URI="$initUrl"
            #EXTINF:2.0,
            $seg44Url
        """.trimIndent()

        val resources = mapOf(
            playlistUrl to playlist.toByteArray(),
            initUrl to "REAL_INIT_M4S".toByteArray(),
            seg44Url to "VIDEO_SEG_44_PAYLOAD".toByteArray()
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
        val emittedInits = ArrayList<ByteArray>()
        val emittedSegments = ArrayList<HlsTappedSegment>()
        val drops = ArrayList<String>()
        hub.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onInitSegment(
                    sourceGeneration: Long,
                    cacheKey: String,
                    url: String,
                    byteRange: HlsTapByteRange?,
                    bytes: ByteArray,
                    sourceScopeRevision: Long,
                    initCommitVersion: Long
                ) {
                    emittedInits.add(bytes)
                }

                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emittedSegments.add(segment)
                }

                override fun onMediaSegmentDropped(
                    sourceGeneration: Long,
                    reason: String,
                    sourceScopeRevision: Long
                ) {
                    drops.add(reason)
                }
            },
            fallbackSourceGeneration = 1L
        )

        readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
        // Pre-populate real init.m4s first to prove it is never overwritten
        readFully(tee.createDataSource(), buildTestDataSpec(initUrl))
        assertEquals(1, emittedInits.size)
        assertEquals("REAL_INIT_M4S", String(hub.snapshotBootstrap().initMapBytes!!))

        // peekRegisteredResource MUST NOT fuzzy-pin alias.test/init.m4s to streams.test/init.m4s!
        val preOpen = hub.peekRegisteredResource(aliasInitUrl, null)
        assertNull("peekRegisteredResource MUST NOT fuzzy-pin cross-host init.m4s", preOpen.initSegment)
        assertNull(preOpen.mediaSegment)
        assertEquals(hub.currentSourceScopeRevision, preOpen.sourceScopeRevision)

        // findInitSegment MUST yield null when resolvedUrl is an exact registered media segment!
        assertNull(
            "findInitSegment MUST yield null when resolvedUrl matches exact media segment seg-44.m4s",
            hub.findInitSegment(aliasInitUrl, seg44Url, null, maxScopeRevision = preOpen.sourceScopeRevision)
        )

        // Exact Codex Repro 2: open alias.test/init.m4s redirecting to exact streams.test/seg-44.m4s
        readFully(tee.createDataSource(), buildTestDataSpec(aliasInitUrl))
        assertEquals("Init cache MUST NOT be overwritten by seg-44.m4s", 1, emittedInits.size)
        assertEquals("REAL_INIT_M4S", String(hub.snapshotBootstrap().initMapBytes!!))
        assertEquals("seg-44.m4s MUST be delivered as media segment", 1, emittedSegments.size)
        assertEquals(44L, emittedSegments.single().sequenceNumber)
        assertEquals(seg44Url, emittedSegments.single().url)
        assertEquals("VIDEO_SEG_44_PAYLOAD", String(flattenTappedSegment(emittedSegments.single())))
        assertTrue(drops.isEmpty())
    }

    @Test
    fun `Round12 Finding7A delayed mixed B flags incompatible audio when B exclusive audio finishes while A muxed is still active`() {
        val baseUrl = "https://cdn-r12-f7a.example.com/live"
        val masterPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_b",NAME="MuxedDefault",DEFAULT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_b",NAME="ExclusiveB",DEFAULT=NO,URI="audio-b.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_demux",NAME="SharedAud",DEFAULT=YES,URI="shared-audio.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_c",NAME="MuxedC",DEFAULT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_c",NAME="OptionalShared",DEFAULT=NO,URI="shared-audio.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            muxed-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="grp_b"
            mixed-b.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="grp_demux"
            demux-d.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=4000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2",AUDIO="grp_c"
            mixed-c.m3u8
        """.trimIndent()
        val muxedA = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:2.0,\nseg-a-1.ts"
        val mixedB = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:10\n#EXTINF:2.0,\nseg-b-10.ts"
        val audioB = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:10\n#EXTINF:2.0,\naud-b-10.aac"
        val demuxD = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:20\n#EXTINF:2.0,\nseg-d-20.ts"
        val sharedAudio = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:20\n#EXTINF:2.0,\naud-s-20.aac"
        val mixedC = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:30\n#EXTINF:2.0,\nseg-c-30.ts"

        val resources = mapOf(
            "$baseUrl/master.m3u8" to masterPlaylist.toByteArray(),
            "$baseUrl/muxed-a.m3u8" to muxedA.toByteArray(),
            "$baseUrl/mixed-b.m3u8" to mixedB.toByteArray(),
            "$baseUrl/seg-b-10.ts" to "SEG_B_10".toByteArray(),
            "$baseUrl/audio-b.m3u8" to audioB.toByteArray(),
            "$baseUrl/aud-b-10.aac" to "AUD_B_10".toByteArray(),
            "$baseUrl/demux-d.m3u8" to demuxD.toByteArray(),
            "$baseUrl/shared-audio.m3u8" to sharedAudio.toByteArray(),
            "$baseUrl/aud-s-20.aac" to "AUD_S_20".toByteArray(),
            "$baseUrl/mixed-c.m3u8" to mixedC.toByteArray(),
            "$baseUrl/seg-c-30.ts" to "SEG_C_30".toByteArray()
        )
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
                    data = resources[url] ?: throw IOException("404: $url")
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

        // Exact Codex Repro #7A: A muxed active -> delayed mixed B opens -> B's exclusive audio-b.m3u8
        // + audio segment finish before B -> B finishes -> MUST immediately mark incompatible and emit 0 video!
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(factory, hub1, sourceGeneration = 1L)
        val emitted1 = ArrayList<HlsTappedSegment>()
        val formatEvents1 = ArrayList<Boolean>()
        hub1.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onPlaylistFormatResolved(
                    sourceGeneration: Long,
                    usesFmp4InitMap: Boolean,
                    hasIncompatibleExternalAudio: Boolean,
                    sourceScopeRevision: Long
                ) {
                    formatEvents1.add(hasIncompatibleExternalAudio)
                }

                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted1.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )

        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/master.m3u8"))
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/muxed-a.m3u8"))
        assertFalse(hub1.hasIncompatibleExternalAudio)

        // Open mixed B delayed (openOrder = 3)
        val delayedB = tee1.createDataSource()
        delayedB.open(buildTestDataSpec("$baseUrl/mixed-b.m3u8"))
        val scratch = ByteArray(64)
        assertTrue(delayedB.read(scratch, 0, 8) > 0)

        // B's exclusive audio-b.m3u8 (openOrder = 4) and audio segment aud-b-10.aac (openOrder = 5) finish first!
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/audio-b.m3u8"))
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/aud-b-10.aac"))
        assertFalse("A muxed is still active before B commits", hub1.hasIncompatibleExternalAudio)

        // Now delayed mixed B finishes -> MUST immediately flag hasIncompatibleExternalAudio == true!
        while (delayedB.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        delayedB.close()
        assertTrue(
            "Committing mixed B after its exclusive audio-b.m3u8 finished MUST flag hasIncompatibleExternalAudio == true",
            hub1.hasIncompatibleExternalAudio
        )
        assertTrue(formatEvents1.last())

        // Video segments of B MUST NOT be delivered (0 video segments)!
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/seg-b-10.ts"))
        assertTrue("Incompatible mixed B MUST deliver 0 video segments", emitted1.isEmpty())

        // Refreshing B stays incompatible!
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/mixed-b.m3u8"))
        assertTrue(hub1.hasIncompatibleExternalAudio)

        // Control (Round 11 #7A): demux D's shared-audio.m3u8 opened BEFORE mixed C MUST NOT poison mixed C!
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(factory, hub2, sourceGeneration = 1L)
        val emitted2 = ArrayList<HlsTappedSegment>()
        hub2.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted2.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/master.m3u8"))
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/demux-d.m3u8"))
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/shared-audio.m3u8"))
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/aud-s-20.aac"))
        assertTrue(hub2.hasIncompatibleExternalAudio)

        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/mixed-c.m3u8"))
        assertFalse("Earlier demux D shared-audio MUST NOT poison mixed C opened later", hub2.hasIncompatibleExternalAudio)
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/seg-c-30.ts"))
        assertEquals(listOf("SEG_C_30"), emitted2.map { String(flattenTappedSegment(it)) })
    }

    @Test
    fun `Round12 Finding7B same-Master reload preserves incompatible external audio and in-flight Master A audio cannot poison Master B`() {
        val baseUrl = "https://cdn-r12-f7b.example.com/live"
        val masterA = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_a",NAME="MuxedDefault",DEFAULT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_a",NAME="ExtShared",DEFAULT=NO,URI="shared-audio.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=4500000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2",AUDIO="grp_a"
            mixed-a.m3u8
        """.trimIndent()
        val masterB = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_b",NAME="MuxedDefault",DEFAULT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_b",NAME="OptionalShared",DEFAULT=NO,URI="shared-audio.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="grp_b"
            mixed-b.m3u8
        """.trimIndent()
        val mixedA = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:10\n#EXTINF:2.0,\nseg-a-10.ts"
        val mixedB = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:20\n#EXTINF:2.0,\nseg-b-20.ts"
        val sharedAudio = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:2.0,\naud-1.aac"

        val resources = mapOf(
            "$baseUrl/master-a.m3u8" to masterA.toByteArray(),
            "$baseUrl/master-b.m3u8" to masterB.toByteArray(),
            "$baseUrl/mixed-a.m3u8" to mixedA.toByteArray(),
            "$baseUrl/seg-a-10.ts" to "SEG_A_10".toByteArray(),
            "$baseUrl/mixed-b.m3u8" to mixedB.toByteArray(),
            "$baseUrl/seg-b-20.ts" to "SEG_B_20".toByteArray(),
            "$baseUrl/shared-audio.m3u8" to sharedAudio.toByteArray(),
            "$baseUrl/aud-1.aac" to "AUD_1".toByteArray()
        )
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
                    data = resources[url] ?: throw IOException("404: $url")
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

        // --- Subcase 1 (#7B-1): Reloading EXACT SAME Master URL/content MUST preserve incompatible state! ---
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(factory, hub1, sourceGeneration = 1L)
        val emitted1 = ArrayList<HlsTappedSegment>()
        hub1.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted1.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )

        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/master-a.m3u8"))
        val initialMasterGen = hub1.currentMasterGeneration
        assertEquals(1L, initialMasterGen)
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/mixed-a.m3u8"))
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/shared-audio.m3u8"))
        assertTrue(hub1.hasIncompatibleExternalAudio)

        // Reload the EXACT SAME master-a.m3u8 and refresh mixed-a.m3u8 -> MUST remain incompatible!
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/master-a.m3u8"))
        assertEquals("Reloading same Master MUST NOT increment currentMasterGeneration", initialMasterGen, hub1.currentMasterGeneration)
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/mixed-a.m3u8"))
        assertTrue(
            "Refreshing mixed-a.m3u8 after reloading same Master MUST preserve hasIncompatibleExternalAudio == true",
            hub1.hasIncompatibleExternalAudio
        )
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/seg-a-10.ts"))
        assertTrue("Still-incompatible mixed-a MUST deliver 0 video segments", emitted1.isEmpty())

        // --- Subcase 2 (#7B-2): In-flight shared-audio.m3u8 opened under Master A arrives AFTER Master B + mixed B! ---
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(factory, hub2, sourceGeneration = 1L)
        val emitted2 = ArrayList<HlsTappedSegment>()
        val formatEvents2 = ArrayList<Boolean>()
        hub2.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onPlaylistFormatResolved(
                    sourceGeneration: Long,
                    usesFmp4InitMap: Boolean,
                    hasIncompatibleExternalAudio: Boolean,
                    sourceScopeRevision: Long
                ) {
                    formatEvents2.add(hasIncompatibleExternalAudio)
                }

                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted2.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )

        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/master-a.m3u8"))
        assertEquals(1L, hub2.currentMasterGeneration)

        // Open shared-audio.m3u8 under Master A (masterGen = 1) and pause mid-read!
        val staleMasterAAudio = tee2.createDataSource()
        staleMasterAAudio.open(buildTestDataSpec("$baseUrl/shared-audio.m3u8"))
        val scratch = ByteArray(64)
        assertTrue(staleMasterAAudio.read(scratch, 0, 8) > 0)

        // Switch to Master B (masterGen = 2) and commit mixed-b.m3u8 (default muxed audio -> compatible!)
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/master-b.m3u8"))
        assertEquals(2L, hub2.currentMasterGeneration)
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/mixed-b.m3u8"))
        assertFalse(hub2.hasIncompatibleExternalAudio)

        // Release paused Master A shared-audio.m3u8 to EOF -> MUST be rejected by openedAtMasterGeneration / lastMasterSwitchOpenOrder!
        while (staleMasterAAudio.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        staleMasterAAudio.close()

        assertFalse(
            "In-flight Master A shared-audio.m3u8 MUST NOT poison Master B's mixed-b.m3u8",
            hub2.hasIncompatibleExternalAudio
        )
        assertTrue("No incompatible audio format event may fire for Master B", formatEvents2.none { it })

        // Refreshing mixed-b.m3u8 and reading seg-b-20.ts MUST stay compatible and deliver video!
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/mixed-b.m3u8"))
        assertFalse(hub2.hasIncompatibleExternalAudio)
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/seg-b-20.ts"))
        assertEquals(listOf("SEG_B_20"), emitted2.map { String(flattenTappedSegment(it)) })
    }

    @Test
    fun `Round13 Finding2_7C same-role redirect seg41 to seg42 and init-a to init-b reject wrong bytes and retry succeeds`() {
        val baseUrl = "https://cdn-r13-f2a.example.com/live"
        val playlistUrl = "$baseUrl/live.m3u8"
        val initAUrl = "$baseUrl/init-a.m4s"
        val initBUrl = "$baseUrl/init-b.m4s"
        val seg41Url = "$baseUrl/seg-41.m4s"
        val seg42Url = "$baseUrl/seg-42.m4s"
        val part43_0Url = "$baseUrl/part-43-0.m4s"
        val part43_1Url = "$baseUrl/part-43-1.m4s"
        val legitEdgeSeg42Url = "https://edge99.example.com/seg-42-edge.m4s"

        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-MAP:URI="$initAUrl"
            #EXTINF:2.0,
            $seg41Url
            #EXT-X-DISCONTINUITY
            #EXT-X-MAP:URI="$initBUrl"
            #EXTINF:2.0,
            $seg42Url
            #EXT-X-PART:DURATION=1.0,URI="$part43_0Url"
            #EXT-X-PART:DURATION=1.0,URI="$part43_1Url"
        """.trimIndent()

        val redirectInitAToInitB = AtomicBoolean(true)
        val redirectSeg41ToSeg42 = AtomicBoolean(true)
        val redirectPart0ToPart1 = AtomicBoolean(true)
        val redirectSeg42ToLegitEdge = AtomicBoolean(false)

        val resources = mapOf(
            playlistUrl to playlist.toByteArray(),
            initAUrl to "REAL_INIT_A".toByteArray(),
            initBUrl to "WRONG_INIT_B".toByteArray(),
            seg41Url to "REAL_SEG_41".toByteArray(),
            seg42Url to "REAL_SEG_42".toByteArray(),
            legitEdgeSeg42Url to "LEGIT_EDGE_SEG_42".toByteArray(),
            part43_0Url to "REAL_PART_43_0".toByteArray(),
            part43_1Url to "REAL_PART_43_1".toByteArray()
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
                        reqUrl == initAUrl && redirectInitAToInitB.get() -> initBUrl
                        reqUrl == seg41Url && redirectSeg41ToSeg42.get() -> seg42Url
                        reqUrl == part43_0Url && redirectPart0ToPart1.get() -> part43_1Url
                        reqUrl == seg42Url && redirectSeg42ToLegitEdge.get() -> legitEdgeSeg42Url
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

        val hub = HlsStreamTapHub()
        val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
        val emittedInits = ArrayList<Pair<String, ByteArray>>()
        val emittedSegments = ArrayList<HlsTappedSegment>()
        val drops = ArrayList<String>()
        hub.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onInitSegment(
                    sourceGeneration: Long,
                    cacheKey: String,
                    url: String,
                    byteRange: HlsTapByteRange?,
                    bytes: ByteArray,
                    sourceScopeRevision: Long,
                    initCommitVersion: Long
                ) {
                    emittedInits.add(cacheKey to bytes)
                }

                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emittedSegments.add(segment)
                }

                override fun onMediaSegmentDropped(
                    sourceGeneration: Long,
                    reason: String,
                    sourceScopeRevision: Long
                ) {
                    drops.add(reason)
                }
            },
            fallbackSourceGeneration = 1L
        )

        readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
        val initAMeta = hub.findInitSegment(initAUrl, initAUrl, null)!!
        val seg41Meta = hub.findMediaSegment(seg41Url, seg41Url, null)!!

        // 1. init-a -> init-b same-role redirect MUST NOT cache/emit init-b under init-a's key
        readFully(tee.createDataSource(), buildTestDataSpec(initAUrl))
        assertTrue("init-a redirecting to init-b MUST NOT emit init-b bytes", emittedInits.isEmpty())
        assertEquals(1, drops.size)
        assertEquals("init:${initAMeta.cacheKey}", HlsStreamTapHub.parseDropReason(drops.last()).second)

        // 2. seg41 -> seg42 same-role redirect MUST NOT deliver seg42's bytes as seq=41
        readFully(tee.createDataSource(), buildTestDataSpec(seg41Url))
        assertTrue("seg41 redirecting to seg42 MUST NOT deliver seg42 as seq=41", emittedSegments.isEmpty())
        assertEquals(2, drops.size)
        assertTrue(HlsStreamTapHub.parseDropReason(drops.last()).second?.startsWith("seg:") == true)

        // 3. part43_0 -> part43_1 same-sequence different-partIndex redirect MUST also be rejected
        readFully(tee.createDataSource(), buildTestDataSpec(part43_0Url))
        assertTrue("part43_0 redirecting to part43_1 MUST NOT deliver part43_1 as partIndex=0", emittedSegments.isEmpty())
        assertEquals(3, drops.size)

        // 4. Direct onMediaSegmentLoaded / onInitSegmentLoaded MUST enforce the exact same identity check
        val badBytes = "DIRECT_CONFLICT_BYTES".toByteArray()
        hub.onMediaSegmentLoaded(
            sourceGeneration = 1L,
            requestUrl = seg41Url,
            resolvedUrl = seg42Url,
            requestByteRange = null,
            matchedAtOpen = seg41Meta,
            chunks = listOf(badBytes),
            chunkLengths = intArrayOf(badBytes.size),
            totalBytes = badBytes.size,
            openedScopeRevision = hub.currentSourceScopeRevision
        )
        hub.onMediaSegmentLoaded(
            sourceGeneration = 1L,
            requestUrl = seg41Url,
            resolvedUrl = seg42Url,
            requestByteRange = null,
            matchedAtOpen = null,
            chunks = listOf(badBytes),
            chunkLengths = intArrayOf(badBytes.size),
            totalBytes = badBytes.size,
            openedScopeRevision = hub.currentSourceScopeRevision
        )
        hub.onInitSegmentLoaded(
            sourceGeneration = 1L,
            initSegment = initAMeta,
            bytes = badBytes,
            sourceScopeRevision = hub.currentSourceScopeRevision,
            requestUrl = initAUrl,
            resolvedUrl = initBUrl
        )
        hub.onInitSegmentLoaded(
            sourceGeneration = 1L,
            initSegment = initAMeta,
            bytes = badBytes,
            sourceScopeRevision = hub.currentSourceScopeRevision,
            requestUrl = "",
            resolvedUrl = initBUrl
        )
        assertTrue(emittedSegments.isEmpty())
        assertTrue(emittedInits.isEmpty())

        // 5. Real retries of init-a, seg41, part43_0 and legitimate unregistered CDN redirect for seg42 succeed!
        redirectInitAToInitB.set(false)
        redirectSeg41ToSeg42.set(false)
        redirectPart0ToPart1.set(false)
        redirectSeg42ToLegitEdge.set(true)

        readFully(tee.createDataSource(), buildTestDataSpec(initAUrl))
        readFully(tee.createDataSource(), buildTestDataSpec(seg41Url))
        readFully(tee.createDataSource(), buildTestDataSpec(seg42Url))
        readFully(tee.createDataSource(), buildTestDataSpec(part43_0Url))

        assertEquals(1, emittedInits.size)
        assertEquals(initAMeta.cacheKey, emittedInits.single().first)
        assertEquals("REAL_INIT_A", String(emittedInits.single().second))

        assertEquals(3, emittedSegments.size)
        assertEquals(41L, emittedSegments[0].sequenceNumber)
        assertEquals("REAL_SEG_41", String(flattenTappedSegment(emittedSegments[0])))
        assertEquals(42L, emittedSegments[1].sequenceNumber)
        assertEquals("LEGIT_EDGE_SEG_42", String(flattenTappedSegment(emittedSegments[1])))
        assertEquals(43L, emittedSegments[2].sequenceNumber)
        assertEquals(0, emittedSegments[2].partIndex)
        assertEquals("REAL_PART_43_0", String(flattenTappedSegment(emittedSegments[2])))
    }

    @Test
    fun `Round13 Finding2_7C same-URL Master topology change moves b-audio from video to external audio while identical reload preserves state`() {
        val baseUrl = "https://cdn-r13-f2b.example.com/live"
        val masterUrl = "$baseUrl/master.m3u8"
        val masterV1 = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-STREAM-INF:BANDWIDTH=3500000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=854x480,CODECS="avc1.4d401f,mp4a.40.2"
            b-audio.m3u8
        """.trimIndent()
        val masterV2SameUrl = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud_b",NAME="AudioB",DEFAULT=YES,URI="b-audio.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=3500000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="aud_b"
            b.m3u8
        """.trimIndent()
        val playlistA = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:10\n#EXTINF:2.0,\nseg-a-10.ts"
        val playlistBAudio = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:20\n#EXTINF:2.0,\naud-20.m4s"

        var currentMaster = masterV1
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
                        masterUrl -> currentMaster.toByteArray()
                        "$baseUrl/a.m3u8" -> playlistA.toByteArray()
                        "$baseUrl/b-audio.m3u8" -> playlistBAudio.toByteArray()
                        "$baseUrl/seg-a-10.ts" -> "VIDEO_A_10".toByteArray()
                        "$baseUrl/aud-20.m4s" -> "AUDIO_ONLY_20".toByteArray()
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

        // Case 1: Master v1 declares b-audio.m3u8 as video, a.m3u8 is active, then Master v2 at SAME URL
        //         moves b-audio.m3u8 to external audio -> MUST classify b-audio.m3u8 as external audio!
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(factory, hub1, sourceGeneration = 1L)
        val emitted1 = ArrayList<HlsTappedSegment>()
        hub1.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted1.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )

        currentMaster = masterV1
        readFully(tee1.createDataSource(), buildTestDataSpec(masterUrl))
        assertEquals(1L, hub1.currentMasterGeneration)
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/a.m3u8"))
        assertFalse(hub1.isExternalAudioResource("$baseUrl/b-audio.m3u8", "$baseUrl/b-audio.m3u8"))

        currentMaster = masterV2SameUrl
        readFully(tee1.createDataSource(), buildTestDataSpec(masterUrl))
        assertEquals(
            "Same-URL Master reload changing topology MUST advance currentMasterGeneration",
            2L,
            hub1.currentMasterGeneration
        )
        assertTrue(
            "b-audio.m3u8 demoted from video to external audio MUST be classified as external audio",
            hub1.isExternalAudioResource("$baseUrl/b-audio.m3u8", "$baseUrl/b-audio.m3u8")
        )

        // Loading b-audio.m3u8 and reading aud-20.m4s MUST deliver 0 AUDIO_ONLY bytes as video!
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/b-audio.m3u8"))
        assertTrue("Active video scope MUST remain a.m3u8", hub1.currentSourceScopeKey.endsWith("a.m3u8"))
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/aud-20.m4s"))
        assertTrue("AUDIO_ONLY_20 MUST NEVER be delivered as video", emitted1.isEmpty())

        // Video a.m3u8 still delivers cleanly
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/seg-a-10.ts"))
        assertEquals(listOf("VIDEO_A_10"), emitted1.map { String(flattenTappedSegment(it)) })

        // Case 2: Even if b-audio.m3u8 WAS previously loaded as active video in Master v1 (registering
        //         aud-20.m4s in registeredMediaSegments), Master v2 at SAME URL moving b-audio.m3u8 to
        //         external audio invalidates the stale video scope and delivers 0 AUDIO_ONLY bytes!
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(factory, hub2, sourceGeneration = 1L)
        val emitted2 = ArrayList<HlsTappedSegment>()
        hub2.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted2.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )
        currentMaster = masterV1
        readFully(tee2.createDataSource(), buildTestDataSpec(masterUrl))
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/b-audio.m3u8"))
        assertNotNull(hub2.findMediaSegment("$baseUrl/aud-20.m4s", "$baseUrl/aud-20.m4s", null))

        currentMaster = masterV2SameUrl
        readFully(tee2.createDataSource(), buildTestDataSpec(masterUrl))
        assertEquals(2L, hub2.currentMasterGeneration)
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/b-audio.m3u8"))
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/aud-20.m4s"))
        assertTrue("Demoted active video b-audio.m3u8 MUST deliver 0 AUDIO_ONLY bytes", emitted2.isEmpty())

        // Case 3 (Control): Same-URL Master reload with IDENTICAL topology preserves generation & incompatible audio!
        val mixedMaster = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_m",NAME="MuxedDefault",DEFAULT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_m",NAME="ExtAudio",DEFAULT=NO,URI="b-audio.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=4000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2",AUDIO="grp_m"
            a.m3u8
        """.trimIndent()
        currentMaster = mixedMaster
        val hub3 = HlsStreamTapHub()
        val tee3 = TeeingHlsDataSource.Factory(factory, hub3, sourceGeneration = 1L)
        val emitted3 = ArrayList<HlsTappedSegment>()
        hub3.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted3.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(tee3.createDataSource(), buildTestDataSpec(masterUrl))
        assertEquals(1L, hub3.currentMasterGeneration)
        readFully(tee3.createDataSource(), buildTestDataSpec("$baseUrl/a.m3u8"))
        readFully(tee3.createDataSource(), buildTestDataSpec("$baseUrl/b-audio.m3u8"))
        assertTrue(hub3.hasIncompatibleExternalAudio)

        // Identical topology reload at SAME URL MUST NOT bump masterGeneration or lose incompatible state!
        readFully(tee3.createDataSource(), buildTestDataSpec(masterUrl))
        assertEquals(1L, hub3.currentMasterGeneration)
        readFully(tee3.createDataSource(), buildTestDataSpec("$baseUrl/a.m3u8"))
        assertTrue(hub3.hasIncompatibleExternalAudio)
        readFully(tee3.createDataSource(), buildTestDataSpec("$baseUrl/seg-a-10.ts"))
        assertTrue(emitted3.isEmpty())
    }

    @Test
    fun `Round13 Finding7A irrelevant A playlist refresh neither invalidates B exclusive audio nor poisons delayed mixed B with A shared audio`() {
        val baseUrl = "https://cdn-r13-f7a.example.com/live"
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
        val muxedA = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:2.0,\nseg-a-1.ts"
        val mixedBExcl = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:10\n#EXTINF:2.0,\nseg-b-excl-10.ts"
        val audioB = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:10\n#EXTINF:2.0,\naud-b-10.aac"
        val demuxAShared = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:20\n#EXTINF:2.0,\nseg-da-20.ts"
        val mixedBShared = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:30\n#EXTINF:2.0,\nseg-b-shared-30.ts"
        val sharedAudio = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:20\n#EXTINF:2.0,\naud-s-20.aac"

        val resources = mapOf(
            "$baseUrl/master.m3u8" to master.toByteArray(),
            "$baseUrl/muxed-a.m3u8" to muxedA.toByteArray(),
            "$baseUrl/mixed-b-excl.m3u8" to mixedBExcl.toByteArray(),
            "$baseUrl/seg-b-excl-10.ts" to "SEG_B_EXCL_10".toByteArray(),
            "$baseUrl/audio-b.m3u8" to audioB.toByteArray(),
            "$baseUrl/aud-b-10.aac" to "AUD_B_10".toByteArray(),
            "$baseUrl/demux-a-shared.m3u8" to demuxAShared.toByteArray(),
            "$baseUrl/mixed-b-shared.m3u8" to mixedBShared.toByteArray(),
            "$baseUrl/seg-b-shared-30.ts" to "SEG_B_SHARED_30".toByteArray(),
            "$baseUrl/shared-audio.m3u8" to sharedAudio.toByteArray(),
            "$baseUrl/aud-s-20.aac" to "AUD_S_20".toByteArray()
        )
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
                    data = resources[url] ?: throw IOException("404: $url")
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

        // Exact Codex Repro 1: A muxed active -> B exclusive audio-b.m3u8 completes -> A refreshes
        //                      its own playlist -> B commits -> MUST be marked incompatible (0 video)!
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(factory, hub1, sourceGeneration = 1L)
        val emitted1 = ArrayList<HlsTappedSegment>()
        hub1.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted1.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/master.m3u8"))
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/muxed-a.m3u8"))
        assertFalse(hub1.hasIncompatibleExternalAudio)

        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/audio-b.m3u8"))
        assertFalse("Muxed A is still active before B commits", hub1.hasIncompatibleExternalAudio)

        // A refreshes its OWN playlist before B opens/commits!
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/muxed-a.m3u8"))
        assertFalse(hub1.hasIncompatibleExternalAudio)

        // Now B commits -> A's self-refresh MUST NOT invalidate B's exclusive audio-b.m3u8 evidence!
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/mixed-b-excl.m3u8"))
        assertTrue(
            "B MUST be marked incompatible after its exclusive audio-b.m3u8 completed despite A refreshing itself",
            hub1.hasIncompatibleExternalAudio
        )
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/seg-b-excl-10.ts"))
        assertTrue("Incompatible B MUST deliver 0 video segments", emitted1.isEmpty())

        // Exact Codex Repro 2: A using shared-audio.m3u8 active -> mixed B (default muxed) opens
        //                      delayed -> active A refreshes shared-audio.m3u8 -> B commits ->
        //                      MUST be marked compatible and deliver video segments cleanly!
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(factory, hub2, sourceGeneration = 1L)
        val emitted2 = ArrayList<HlsTappedSegment>()
        hub2.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted2.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/master.m3u8"))
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/demux-a-shared.m3u8"))
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/shared-audio.m3u8"))
        assertTrue(hub2.hasIncompatibleExternalAudio)

        // Mixed B opens delayed and pauses mid-read
        val delayedB = tee2.createDataSource()
        delayedB.open(buildTestDataSpec("$baseUrl/mixed-b-shared.m3u8"))
        val scratch = ByteArray(64)
        assertTrue(delayedB.read(scratch, 0, 8) > 0)

        // Active A refreshes shared-audio.m3u8 and fetches audio segment WHILE B is open!
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/shared-audio.m3u8"))
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/aud-s-20.aac"))
        assertTrue(hub2.hasIncompatibleExternalAudio)

        // Now delayed mixed B finishes and commits -> A's shared-audio refresh MUST NOT poison B!
        while (delayedB.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        delayedB.close()
        assertFalse(
            "Mixed B MUST be marked compatible when shared-audio.m3u8 was refreshed by active A",
            hub2.hasIncompatibleExternalAudio
        )
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/seg-b-shared-30.ts"))
        assertEquals(listOf("SEG_B_SHARED_30"), emitted2.map { String(flattenTappedSegment(it)) })
    }

    @Test
    fun `Round14 Finding2_7 P1-3 Repro1 delayed same-URL Master v2 demoting audio succeeds despite active A self-refresh`() {
        val baseUrl = "https://cdn-r14-p13-r1.example.com/live"
        val masterUrl = "$baseUrl/master.m3u8"
        val masterV1 = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-STREAM-INF:BANDWIDTH=3500000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=854x480,CODECS="avc1.4d401f,mp4a.40.2"
            audio.m3u8
        """.trimIndent()
        val masterV2 = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud_b",NAME="AudioB",DEFAULT=YES,URI="audio.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=3500000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="aud_b"
            b.m3u8
        """.trimIndent()
        val playlistA1 = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:10\n#EXTINF:2.0,\nseg-a-10.ts"
        val playlistA2 = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:11\n#EXTINF:2.0,\nseg-a-11.ts"
        val playlistAudio = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:20\n#EXTINF:2.0,\naud-20.m4s"

        var currentMaster = masterV1
        var currentPlaylistA = playlistA1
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
                        masterUrl -> currentMaster.toByteArray()
                        "$baseUrl/a.m3u8" -> currentPlaylistA.toByteArray()
                        "$baseUrl/audio.m3u8" -> playlistAudio.toByteArray()
                        "$baseUrl/seg-a-10.ts" -> "VIDEO_A_10".toByteArray()
                        "$baseUrl/seg-a-11.ts" -> "VIDEO_A_11".toByteArray()
                        "$baseUrl/aud-20.m4s" -> "AUDIO_ONLY_20".toByteArray()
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
        val emitted = ArrayList<HlsTappedSegment>()
        hub.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )

        // 1. Load Master v1 and commit active variant A
        readFully(tee.createDataSource(), buildTestDataSpec(masterUrl))
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/a.m3u8"))
        assertEquals(1L, hub.currentMasterGeneration)
        assertFalse(hub.isExternalAudioResource("$baseUrl/audio.m3u8", "$baseUrl/audio.m3u8"))

        // 2. Open delayed same-URL Master v2 (demoting audio.m3u8 from video -> external audio) and pause mid-read
        currentMaster = masterV2
        val delayedMasterV2 = tee.createDataSource()
        delayedMasterV2.open(buildTestDataSpec(masterUrl))
        val scratch = ByteArray(64)
        assertTrue(delayedMasterV2.read(scratch, 0, 12) > 0)

        // 3. While Master v2 is in flight, active variant A performs a routine sliding-window self-refresh!
        currentPlaylistA = playlistA2
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/a.m3u8"))

        // 4. Release delayed Master v2 -> MUST BE ACCEPTED despite A's routine self-refresh!
        while (delayedMasterV2.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        delayedMasterV2.close()

        assertEquals(
            "Delayed same-URL Master v2 MUST be accepted despite active A self-refresh",
            2L,
            hub.currentMasterGeneration
        )
        assertTrue(
            "audio.m3u8 MUST now be classified as external audio",
            hub.isExternalAudioResource("$baseUrl/audio.m3u8", "$baseUrl/audio.m3u8")
        )

        // 5. Loading audio.m3u8 and reading aud-20.m4s MUST deliver 0 AUDIO_ONLY_20 bytes!
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/audio.m3u8"))
        assertTrue("Active scope MUST stay on a.m3u8", hub.currentSourceScopeKey.endsWith("a.m3u8"))
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/aud-20.m4s"))
        assertTrue("AUDIO_ONLY_20 MUST NEVER be delivered as video", emitted.isEmpty())

        // 6. Active variant A still delivers its own video segment cleanly!
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/seg-a-11.ts"))
        assertEquals(listOf("VIDEO_A_11"), emitted.map { String(flattenTappedSegment(it)) })
    }

    @Test
    fun `Round14 Finding2_7 P1-3 Repro2 delayed B commits after B audio and A self-refresh and unregistered B segments never leak under A`() {
        val baseUrl = "https://cdn-r14-p13-r2.example.com/live"
        val master = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_b",NAME="MuxedDefault",DEFAULT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_b",NAME="ExclusiveB",DEFAULT=NO,URI="audio-b.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            muxed-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="grp_b"
            mixed-b.m3u8
        """.trimIndent()
        val muxedA1 = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:10\n#EXTINF:2.0,\nseg-a-10.ts"
        val muxedA2 = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:11\n#EXTINF:2.0,\nseg-a-11.ts"
        val mixedB = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:20\n#EXTINF:2.0,\nseg-b-20.ts"
        val audioB = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:20\n#EXTINF:2.0,\naud-b-20.aac"

        var currentMuxedA = muxedA1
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
                        "$baseUrl/muxed-a.m3u8" -> currentMuxedA.toByteArray()
                        "$baseUrl/mixed-b.m3u8" -> mixedB.toByteArray()
                        "$baseUrl/audio-b.m3u8" -> audioB.toByteArray()
                        "$baseUrl/seg-a-10.ts" -> "VIDEO_A_10".toByteArray()
                        "$baseUrl/seg-a-11.ts" -> "VIDEO_A_11".toByteArray()
                        "$baseUrl/seg-b-20.ts" -> "VIDEO_ONLY_B20".toByteArray()
                        "$baseUrl/aud-b-20.aac" -> "AUD_B_20".toByteArray()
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

        // --- Subcase 1: Exact Codex Repro 2 (delayed B opens, B audio finishes, A self-refreshes, delayed B finishes) ---
        val hub = HlsStreamTapHub()
        val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
        val emitted = ArrayList<HlsTappedSegment>()
        val drops = ArrayList<String>()
        hub.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted.add(segment)
                }

                override fun onMediaSegmentDropped(
                    sourceGeneration: Long,
                    reason: String,
                    sourceScopeRevision: Long
                ) {
                    drops.add(reason)
                }
            },
            fallbackSourceGeneration = 1L
        )

        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/master.m3u8"))
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/muxed-a.m3u8"))
        assertFalse(hub.hasIncompatibleExternalAudio)
        assertTrue(hub.currentScopeHasRegisteredMedia)

        // Open delayed mixed-b.m3u8 and pause mid-read!
        val delayedB = tee.createDataSource()
        delayedB.open(buildTestDataSpec("$baseUrl/mixed-b.m3u8"))
        val scratch = ByteArray(64)
        assertTrue(delayedB.read(scratch, 0, 12) > 0)

        // B's exclusive external audio finishes while A is still active!
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/audio-b.m3u8"))
        assertFalse("Muxed A is still active before B commits", hub.hasIncompatibleExternalAudio)

        // Active A performs a routine sliding-window self-refresh while delayed B is STILL open!
        currentMuxedA = muxedA2
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/muxed-a.m3u8"))
        assertFalse(hub.hasIncompatibleExternalAudio)

        // Before B commits, an unregistered B segment arriving under A's scope MUST drop silently (0 leaks, 0 drops)!
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/seg-b-20.ts"))
        val rawB20 = "VIDEO_ONLY_B20".toByteArray()
        hub.onMediaSegmentLoaded(
            sourceGeneration = 1L,
            requestUrl = "$baseUrl/seg-b-20.ts",
            resolvedUrl = "$baseUrl/seg-b-20.ts",
            requestByteRange = null,
            matchedAtOpen = null,
            chunks = listOf(rawB20),
            chunkLengths = intArrayOf(rawB20.size),
            totalBytes = rawB20.size,
            openedScopeRevision = hub.currentSourceScopeRevision
        )
        hub.onMediaSegmentLoaded(
            sourceGeneration = 1L,
            requestUrl = "$baseUrl/seg-b-20.ts",
            resolvedUrl = "$baseUrl/seg-b-20.ts",
            requestByteRange = null,
            matchedAtOpen = null,
            chunks = emptyList(),
            chunkLengths = IntArray(0),
            totalBytes = 0,
            openedScopeRevision = hub.currentSourceScopeRevision
        )
        assertTrue("Unregistered B segment MUST NEVER leak under A's scope", emitted.isEmpty())
        assertTrue("Unregistered B segment MUST NEVER emit spurious drops under A's scope", drops.isEmpty())

        // Release delayed B -> MUST BE ACCEPTED (NOT rejected by A's self-refresh!), and marked incompatible!
        while (delayedB.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        delayedB.close()

        assertTrue("Scope MUST switch to mixed-b.m3u8", hub.currentSourceScopeKey.endsWith("mixed-b.m3u8"))
        assertTrue(
            "Delayed B MUST be marked hasIncompatibleExternalAudio == true after its exclusive audio finished",
            hub.hasIncompatibleExternalAudio
        )
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/seg-b-20.ts"))
        assertTrue("Incompatible B MUST deliver 0 VIDEO_ONLY_B20 segments", emitted.isEmpty())
    }

    @Test
    fun `Round14 Finding7 P2-4 same-URL Master adding unrelated variant C or removing unrelated D preserves active A external audio state`() {
        val baseUrl = "https://cdn-r14-p24.example.com/live"
        val masterUrl = "$baseUrl/master.m3u8"
        val masterV1 = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_a",NAME="MuxedDefault",DEFAULT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_a",NAME="AudioA",DEFAULT=NO,URI="audio-a.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=4500000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2",AUDIO="grp_a"
            mixed-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=854x480,CODECS="avc1.4d401f,mp4a.40.2"
            unrelated-d.m3u8
        """.trimIndent()
        val masterV2AddCOnly = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_a",NAME="MuxedDefault",DEFAULT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_a",NAME="AudioA",DEFAULT=NO,URI="audio-a.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=4500000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2",AUDIO="grp_a"
            mixed-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=854x480,CODECS="avc1.4d401f,mp4a.40.2"
            unrelated-d.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2"
            unrelated-c.m3u8
        """.trimIndent()
        val masterV3RemoveDAddC = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_a",NAME="MuxedDefault",DEFAULT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_a",NAME="AudioA",DEFAULT=NO,URI="audio-a.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=4500000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2",AUDIO="grp_a"
            mixed-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2"
            unrelated-c.m3u8
        """.trimIndent()
        val mixedA1 = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:10\n#EXTINF:2.0,\nseg-a-10.ts"
        val mixedA2 = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:11\n#EXTINF:2.0,\nseg-a-11.ts"
        val audioA = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:10\n#EXTINF:2.0,\naud-a-10.aac"

        var currentMaster = masterV1
        var currentMixedA = mixedA1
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
                        masterUrl -> currentMaster.toByteArray()
                        "$baseUrl/mixed-a.m3u8" -> currentMixedA.toByteArray()
                        "$baseUrl/audio-a.m3u8" -> audioA.toByteArray()
                        "$baseUrl/seg-a-10.ts" -> "VIDEO_ONLY_A10".toByteArray()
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

        // Subcase 1 (Exact Codex Repro): Same-URL Master reloads ONLY adding unrelated variant C
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(factory, hub1, sourceGeneration = 1L)
        val emitted1 = ArrayList<HlsTappedSegment>()
        hub1.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted1.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )
        currentMaster = masterV1
        currentMixedA = mixedA1
        readFully(tee1.createDataSource(), buildTestDataSpec(masterUrl))
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/mixed-a.m3u8"))
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/audio-a.m3u8"))
        assertTrue(hub1.hasIncompatibleExternalAudio)

        currentMaster = masterV2AddCOnly
        readFully(tee1.createDataSource(), buildTestDataSpec(masterUrl))
        assertTrue(hub1.hasIncompatibleExternalAudio)

        currentMixedA = mixedA2
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/mixed-a.m3u8"))
        assertTrue(
            "Refreshing active variant A after same-URL Master added unrelated C MUST keep hasIncompatibleExternalAudio == true",
            hub1.hasIncompatibleExternalAudio
        )
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/seg-a-11.ts"))
        assertTrue("Active A MUST deliver 0 VIDEO_ONLY_A11 segments", emitted1.isEmpty())

        // Subcase 2: Same-URL Master removes unrelated variant D while keeping active A unchanged
        currentMaster = masterV3RemoveDAddC
        readFully(tee1.createDataSource(), buildTestDataSpec(masterUrl))
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/mixed-a.m3u8"))
        assertTrue(
            "Removing unrelated variant D in same-URL Master MUST STILL preserve active A's external audio state",
            hub1.hasIncompatibleExternalAudio
        )
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/seg-a-11.ts"))
        assertTrue(emitted1.isEmpty())

        // Subcase 3: In-flight audio-a.m3u8 opened BEFORE same-URL Master removed unrelated D still flags A!
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(factory, hub2, sourceGeneration = 1L)
        currentMaster = masterV1
        currentMixedA = mixedA1
        readFully(tee2.createDataSource(), buildTestDataSpec(masterUrl))
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/mixed-a.m3u8"))
        assertFalse(hub2.hasIncompatibleExternalAudio)

        val delayedAudioA = tee2.createDataSource()
        delayedAudioA.open(buildTestDataSpec("$baseUrl/audio-a.m3u8"))
        val scratch = ByteArray(64)
        assertTrue(delayedAudioA.read(scratch, 0, 12) > 0)

        currentMaster = masterV3RemoveDAddC
        readFully(tee2.createDataSource(), buildTestDataSpec(masterUrl))

        while (delayedAudioA.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        delayedAudioA.close()
        assertTrue(
            "In-flight audio-a.m3u8 for unchanged active variant A MUST still flag incompatible audio after unrelated Master edit",
            hub2.hasIncompatibleExternalAudio
        )
        currentMixedA = mixedA2
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/mixed-a.m3u8"))
        assertTrue(hub2.hasIncompatibleExternalAudio)
    }

    @Test
    fun `Round14 Finding2_6_1 P2-2 EOF-discovered redirect conflict emits recoverable keyed drops for seg41 and init-a`() {
        val baseUrl = "https://cdn-r14-p22.example.com/live"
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

        var currentPlaylist = playlistV1
        val redirectSeg41ToSeg42 = AtomicBoolean(true)
        val redirectInitAToInitB = AtomicBoolean(true)
        val resources = mapOf(
            initAUrl to "REAL_INIT_A".toByteArray(),
            initBUrl to "WRONG_INIT_B".toByteArray(),
            seg40Url to "REAL_SEG_40".toByteArray(),
            seg41Url to "REAL_SEG_41".toByteArray(),
            seg42Url to "WRONG_SEG_42".toByteArray()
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
                    finalUrl = when {
                        reqUrl == seg41Url && redirectSeg41ToSeg42.get() -> seg42Url
                        reqUrl == initAUrl && redirectInitAToInitB.get() -> initBUrl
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

        val hub = HlsStreamTapHub()
        val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
        val emittedInits = ArrayList<Pair<String, ByteArray>>()
        val emittedSegments = ArrayList<HlsTappedSegment>()
        val drops = ArrayList<Pair<String, Long>>()
        hub.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onInitSegment(
                    sourceGeneration: Long,
                    cacheKey: String,
                    url: String,
                    byteRange: HlsTapByteRange?,
                    bytes: ByteArray,
                    sourceScopeRevision: Long,
                    initCommitVersion: Long
                ) {
                    emittedInits.add(cacheKey to bytes)
                }

                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emittedSegments.add(segment)
                }

                override fun onMediaSegmentDropped(
                    sourceGeneration: Long,
                    reason: String,
                    sourceScopeRevision: Long
                ) {
                    drops.add(reason to sourceScopeRevision)
                }
            },
            fallbackSourceGeneration = 1L
        )

        // 1. Load playlist v1 (ONLY init-a, seg40, seg41 registered — seg42 & init-b are NOT registered yet!)
        readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
        val rev1 = hub.currentSourceScopeRevision
        val initAMeta = hub.findInitSegment(initAUrl, initAUrl, null)!!
        val seg41Meta = hub.findMediaSegment(seg41Url, seg41Url, null)!!
        assertNull(hub.findMediaSegment(seg42Url, seg42Url, null))
        assertNull(hub.findInitSegment(initBUrl, initBUrl, null))

        // 2. Open seg41 (redirects to unregistered seg42) and init-a (redirects to unregistered init-b); pause mid-read!
        val inFlightSeg41 = tee.createDataSource()
        inFlightSeg41.open(buildTestDataSpec(seg41Url))
        val scratch = ByteArray(64)
        assertTrue(inFlightSeg41.read(scratch, 0, 4) > 0)

        val inFlightInitA = tee.createDataSource()
        inFlightInitA.open(buildTestDataSpec(initAUrl))
        assertTrue(inFlightInitA.read(scratch, 0, 4) > 0)
        assertTrue("No drop should fire before playlist refresh discovers conflict", drops.isEmpty())

        // 3. BEFORE EOF, playlist refreshes to v2 registering seg42 and init-b!
        currentPlaylist = playlistV2
        readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
        assertNotNull(hub.findMediaSegment(seg42Url, seg42Url, null))
        assertNotNull(hub.findInitSegment(initBUrl, initBUrl, null))

        // 4. Finish seg41 EOF -> MUST NOT deliver seg42 as #41 AND MUST emit recoverable keyed drop for #41!
        while (inFlightSeg41.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        inFlightSeg41.close()
        assertTrue("EOF-discovered seg41 -> seg42 MUST NOT emit wrong bytes", emittedSegments.isEmpty())
        assertEquals("EOF-discovered seg41 -> seg42 MUST emit 1 recoverable keyed drop", 1, drops.size)
        assertEquals(rev1, drops.last().second)
        val seg41DropKey = HlsStreamTapHub.parseDropReason(drops.last().first).second
        assertNotNull(seg41DropKey)
        assertTrue("Recovery key MUST identify seg41 and #41, got $seg41DropKey", seg41DropKey!!.startsWith("seg:") && seg41DropKey.endsWith("#41"))

        // 5. Finish init-a EOF -> MUST NOT cache/emit init-b under init-a AND MUST emit recoverable keyed drop for init-a!
        while (inFlightInitA.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        inFlightInitA.close()
        assertTrue("EOF-discovered init-a -> init-b MUST NOT emit wrong init", emittedInits.isEmpty())
        assertNull(hub.snapshotBootstrap().initMapBytes)
        assertEquals("EOF-discovered init-a -> init-b MUST emit 1 recoverable keyed drop", 2, drops.size)
        assertEquals(rev1, drops.last().second)
        assertEquals("init:${initAMeta.cacheKey}", HlsStreamTapHub.parseDropReason(drops.last().first).second)

        // 6. Control: When playback is stopping/switching, EOF-discovered conflict MUST be silently ignored!
        hub.markPlaybackStoppingOrSwitching(1L)
        hub.onMediaSegmentLoaded(
            sourceGeneration = 1L,
            requestUrl = seg41Url,
            resolvedUrl = seg42Url,
            requestByteRange = null,
            matchedAtOpen = seg41Meta,
            chunks = listOf("WRONG_SEG_42".toByteArray()),
            chunkLengths = intArrayOf("WRONG_SEG_42".length),
            totalBytes = "WRONG_SEG_42".length,
            openedScopeRevision = rev1
        )
        hub.onInitSegmentLoaded(
            sourceGeneration = 1L,
            initSegment = initAMeta,
            bytes = "WRONG_INIT_B".toByteArray(),
            sourceScopeRevision = rev1,
            requestUrl = initAUrl,
            resolvedUrl = initBUrl
        )
        assertEquals("Stopping playback MUST NOT emit additional drops", 2, drops.size)
    }

    @Test
    fun `Round15 Finding2_7 P1-2 open-time refresh role blocks stale A refresh from reverting committed switch to B`() {
        val baseUrl = "https://cdn-r15-p12.example.com/live"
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
                        "$baseUrl/seg-a-10.ts" -> "SEG_A10".toByteArray()
                        "$baseUrl/seg-a-11.ts" -> "SEG_A11".toByteArray()
                        "$baseUrl/seg-b-20.ts" -> "SEG_B20".toByteArray()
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

        // Subcase 1 (Exact Codex P1-2 Repro): A active -> open B -> open A refresh -> complete audio-b ->
        // B finishes EOF first (scope=B, incompatible=true) -> A refresh finishes EOF -> MUST be rejected!
        val hub = HlsStreamTapHub()
        val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
        val emitted = ArrayList<HlsTappedSegment>()
        hub.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )

        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/master.m3u8"))
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/muxed-a.m3u8"))
        assertEquals("gen:1:$baseUrl/muxed-a.m3u8", hub.currentSourceScopeKey)
        assertFalse(hub.hasIncompatibleExternalAudio)

        // Open B (new variant switch) and pause mid-read
        val scratch = ByteArray(64)
        val inFlightB = tee.createDataSource()
        inFlightB.open(buildTestDataSpec("$baseUrl/mixed-b.m3u8"))
        assertTrue(inFlightB.read(scratch, 0, 10) > 0)

        // Open A's routine refresh (higher openOrder than B!) and pause mid-read
        currentA = muxedA2
        val inFlightRefreshA = tee.createDataSource()
        inFlightRefreshA.open(buildTestDataSpec("$baseUrl/muxed-a.m3u8"))
        assertTrue(inFlightRefreshA.read(scratch, 0, 10) > 0)

        // Complete B's external audio
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/audio-b.m3u8"))

        // B finishes EOF FIRST -> scope switches to B, incompatible = true
        while (inFlightB.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        inFlightB.close()
        assertEquals("gen:1:$baseUrl/mixed-b.m3u8", hub.currentSourceScopeKey)
        assertTrue(hub.hasIncompatibleExternalAudio)

        // Now A's routine refresh finishes EOF -> MUST be rejected (NOT treated as a brand-new switch to A!)
        while (inFlightRefreshA.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        inFlightRefreshA.close()
        assertEquals(
            "Stale A routine refresh MUST NOT revert scope from B back to A",
            "gen:1:$baseUrl/mixed-b.m3u8",
            hub.currentSourceScopeKey
        )
        assertTrue(
            "Stale A routine refresh MUST NOT clear hasIncompatibleExternalAudio",
            hub.hasIncompatibleExternalAudio
        )
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/seg-a-11.ts"))
        assertTrue("0 segments from stale A refresh may be delivered", emitted.isEmpty())

        // Subcase 2 (Control: inverse finish order): A refresh finishes BEFORE B -> both accepted cleanly!
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(factory, hub2, sourceGeneration = 1L)
        currentA = muxedA1
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/master.m3u8"))
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/muxed-a.m3u8"))

        val inFlightB2 = tee2.createDataSource()
        inFlightB2.open(buildTestDataSpec("$baseUrl/mixed-b.m3u8"))
        assertTrue(inFlightB2.read(scratch, 0, 10) > 0)

        currentA = muxedA2
        val inFlightRefreshA2 = tee2.createDataSource()
        inFlightRefreshA2.open(buildTestDataSpec("$baseUrl/muxed-a.m3u8"))
        assertTrue(inFlightRefreshA2.read(scratch, 0, 10) > 0)

        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/audio-b.m3u8"))

        while (inFlightRefreshA2.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        inFlightRefreshA2.close()
        assertEquals("gen:1:$baseUrl/muxed-a.m3u8", hub2.currentSourceScopeKey)
        assertFalse(hub2.hasIncompatibleExternalAudio)

        while (inFlightB2.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        inFlightB2.close()
        assertEquals("gen:1:$baseUrl/mixed-b.m3u8", hub2.currentSourceScopeKey)
        assertTrue(hub2.hasIncompatibleExternalAudio)
    }

    @Test
    fun `Round15 Finding2 P2-3 same-variant refresh watermark uses stable pre-redirect request URL across CDN edges`() {
        val stableReqUrl = "https://cdn-r15-p23.example.com/live/v.m3u8"
        val edgeAUrl = "https://edge-a.example.com/live/v.m3u8"
        val edgeBUrl = "https://edge-b.example.com/live/v.m3u8"
        val edgeAPlaylist1 = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:10\n#EXTINF:1.0,\nseg10.ts"
        val edgeAPlaylist2 = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:11\n#EXTINF:1.0,\nseg11_old.ts"
        val edgeBPlaylist = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:12\n#EXTINF:1.0,\nseg12_new.ts"
        val edgeAPlaylistNewer = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:13\n#EXTINF:1.0,\nseg13_newer.ts"

        val nextRedirectUrl = AtomicReference(edgeAUrl)
        val nextPlaylistBody = AtomicReference(edgeAPlaylist1)
        val factory = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var finalUrl: String = ""
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String get() = finalUrl
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    val req = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    if (req == stableReqUrl) {
                        finalUrl = nextRedirectUrl.get()
                        data = nextPlaylistBody.get().toByteArray()
                    } else {
                        finalUrl = req
                        data = when (req) {
                            "https://edge-a.example.com/live/seg11_old.ts" -> "OLD_A11".toByteArray()
                            "https://edge-b.example.com/live/seg12_new.ts" -> "NEW_B12".toByteArray()
                            "https://edge-a.example.com/live/seg13_newer.ts" -> "NEWER_A13".toByteArray()
                            else -> throw IOException("404: $req")
                        }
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
        val emitted = ArrayList<HlsTappedSegment>()
        hub.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )

        // Initial load -> edge-a
        readFully(tee.createDataSource(), buildTestDataSpec(stableReqUrl))
        assertEquals("gen:1:$edgeAUrl", hub.currentSourceScopeKey)

        // Delayed refresh (order = 2) -> edge-a, paused mid-read
        nextRedirectUrl.set(edgeAUrl)
        nextPlaylistBody.set(edgeAPlaylist2)
        val delayedEdgeA = tee.createDataSource()
        delayedEdgeA.open(buildTestDataSpec(stableReqUrl))
        val scratch = ByteArray(64)
        assertTrue(delayedEdgeA.read(scratch, 0, 10) > 0)

        // Newer refresh (order = 3) -> edge-b, commits scope edge-b
        nextRedirectUrl.set(edgeBUrl)
        nextPlaylistBody.set(edgeBPlaylist)
        readFully(tee.createDataSource(), buildTestDataSpec(stableReqUrl))
        assertEquals("gen:1:$edgeBUrl", hub.currentSourceScopeKey)
        val revAtEdgeB = hub.currentSourceScopeRevision

        // Delayed older refresh (order = 2 -> edge-a) finishes EOF -> MUST be rejected!
        while (delayedEdgeA.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        delayedEdgeA.close()
        assertEquals(
            "Stale same-variant refresh on edge-a MUST NOT revert scope from edge-b",
            "gen:1:$edgeBUrl",
            hub.currentSourceScopeKey
        )
        assertEquals(revAtEdgeB, hub.currentSourceScopeRevision)

        // edge-b seg12 delivers cleanly, while stale edge-a seg11_old is NOT delivered
        readFully(tee.createDataSource(), buildTestDataSpec("https://edge-a.example.com/live/seg11_old.ts"))
        assertTrue(emitted.isEmpty())
        readFully(tee.createDataSource(), buildTestDataSpec("https://edge-b.example.com/live/seg12_new.ts"))
        assertEquals(1, emitted.size)
        assertEquals(12L, emitted[0].sequenceNumber)

        // Control: a genuinely NEWER refresh (order = 4) redirecting back to edge-a IS accepted!
        nextRedirectUrl.set(edgeAUrl)
        nextPlaylistBody.set(edgeAPlaylistNewer)
        readFully(tee.createDataSource(), buildTestDataSpec(stableReqUrl))
        assertEquals("gen:1:$edgeAUrl", hub.currentSourceScopeKey)
        readFully(tee.createDataSource(), buildTestDataSpec("https://edge-a.example.com/live/seg13_newer.ts"))
        assertEquals(2, emitted.size)
        assertEquals(13L, emitted[1].sequenceNumber)
    }

    @Test
    fun `Round15 Finding2_7 P2-4 same-URL Master removing unrelated D allows unaffected in-flight B while invalidating mutated variants`() {
        val baseUrl = "https://cdn-r15-p24.example.com/live"
        val masterV1 = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            var-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2"
            var-b.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=854x480,CODECS="avc1.4d401e,mp4a.40.2"
            var-d.m3u8
        """.trimIndent()
        val masterV2RemoveDOnly = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            var-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2"
            var-b.m3u8
        """.trimIndent()
        val masterV3MutateBToDemuxed = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_b",NAME="AudioB",DEFAULT=YES,URI="audio-b.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            var-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="grp_b"
            var-b.m3u8
        """.trimIndent()
        val varA = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:10\n#EXTINF:1.0,\nseg-a-10.ts"
        val varB = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:20\n#EXTINF:1.0,\nseg-b-20.ts"
        val varD = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:30\n#EXTINF:1.0,\nseg-d-30.ts"

        var currentMaster = masterV1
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
                        "$baseUrl/master.m3u8" -> currentMaster.toByteArray()
                        "$baseUrl/var-a.m3u8" -> varA.toByteArray()
                        "$baseUrl/var-b.m3u8" -> varB.toByteArray()
                        "$baseUrl/var-d.m3u8" -> varD.toByteArray()
                        "$baseUrl/seg-b-20.ts" -> "SEG_B20".toByteArray()
                        "$baseUrl/seg-d-30.ts" -> "SEG_D30".toByteArray()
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

        // Subcase 1 (Exact Codex P2-4 Repro): Master [A, B, D] -> A active -> open B (delayed) & D (delayed) ->
        // same-URL Master [A, B] removes only unrelated D -> release B -> B MUST commit & deliver seg-b-20.ts;
        // removed D MUST be rejected!
        val hub = HlsStreamTapHub()
        val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
        val emitted = ArrayList<HlsTappedSegment>()
        hub.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )
        val scratch = ByteArray(64)
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/master.m3u8"))
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/var-a.m3u8"))
        assertEquals("gen:1:$baseUrl/var-a.m3u8", hub.currentSourceScopeKey)

        val delayedB = tee.createDataSource()
        delayedB.open(buildTestDataSpec("$baseUrl/var-b.m3u8"))
        assertTrue(delayedB.read(scratch, 0, 10) > 0)

        val delayedD = tee.createDataSource()
        delayedD.open(buildTestDataSpec("$baseUrl/var-d.m3u8"))
        assertTrue(delayedD.read(scratch, 0, 10) > 0)

        currentMaster = masterV2RemoveDOnly
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/master.m3u8"))

        while (delayedB.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        delayedB.close()
        assertEquals(
            "Unaffected in-flight switch to B MUST commit after same-URL Master removed unrelated D",
            "gen:1:$baseUrl/var-b.m3u8",
            hub.currentSourceScopeKey
        )
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/seg-b-20.ts"))
        assertEquals(1, emitted.size)
        assertEquals(20L, emitted[0].sequenceNumber)

        // Removed variant D opened before Master v2 MUST be rejected
        while (delayedD.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        delayedD.close()
        assertEquals("gen:1:$baseUrl/var-b.m3u8", hub.currentSourceScopeKey)
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/seg-d-30.ts"))
        assertEquals(1, emitted.size)

        // Subcase 2 (Control): Same-URL Master mutating B's own role (muxed -> demuxed) MUST invalidate in-flight B!
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(factory, hub2, sourceGeneration = 1L)
        currentMaster = masterV2RemoveDOnly
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/master.m3u8"))
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/var-a.m3u8"))

        val staleMuxedB = tee2.createDataSource()
        staleMuxedB.open(buildTestDataSpec("$baseUrl/var-b.m3u8"))
        assertTrue(staleMuxedB.read(scratch, 0, 10) > 0)

        currentMaster = masterV3MutateBToDemuxed
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/master.m3u8"))

        while (staleMuxedB.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        staleMuxedB.close()
        assertEquals(
            "In-flight B opened before Master mutated B's role MUST be rejected",
            "gen:1:$baseUrl/var-a.m3u8",
            hub2.currentSourceScopeKey
        )
        assertFalse(hub2.hasIncompatibleExternalAudio)
    }

    @Test
    fun `Round15 Finding2_6_1 P2-5 Hub expands EXT-X-DEFINE variables and flags unresolved variable drops`() {
        val baseUrl = "https://cdn-r15-p25.example.com/live"
        val masterWithDefine = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-DEFINE:NAME="clip",VALUE="segment40"
            #EXT-X-DEFINE:QUERYPARAM="dir"
            #EXT-X-STREAM-INF:BANDWIDTH=4000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2"
            {${'$'}dir}/media.m3u8?suffix=ok
        """.trimIndent()
        val mediaWithDefine = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-DEFINE:IMPORT="clip"
            #EXT-X-DEFINE:QUERYPARAM="suffix"
            #EXT-X-DEFINE:NAME="localClip",VALUE="segment41"
            #EXTINF:2.0,
            {${'$'}clip}_{${'$'}suffix}.ts
            #EXTINF:2.0,
            {${'$'}localClip}.ts
        """.trimIndent()
        val mediaUnresolved = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:50
            #EXTINF:2.0,
            {${'$'}missing}.ts
        """.trimIndent()

        val resources = mapOf(
            "$baseUrl/master.m3u8?dir=v2" to masterWithDefine.toByteArray(),
            "$baseUrl/v2/media.m3u8?suffix=ok" to mediaWithDefine.toByteArray(),
            "$baseUrl/v2/segment40_ok.ts" to "SEG40_OK".toByteArray(),
            "$baseUrl/v2/segment41.ts" to "SEG41_LOCAL".toByteArray(),
            "$baseUrl/unresolved.m3u8" to mediaUnresolved.toByteArray(),
            "$baseUrl/actual50.ts" to "ACTUAL50".toByteArray()
        )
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
                    data = resources[url] ?: throw IOException("404: $url")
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
        val emitted = ArrayList<HlsTappedSegment>()
        val drops = ArrayList<String>()
        hub.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted.add(segment)
                }
                override fun onMediaSegmentDropped(
                    sourceGeneration: Long,
                    reason: String,
                    sourceScopeRevision: Long
                ) {
                    drops.add(reason)
                }
            },
            fallbackSourceGeneration = 1L
        )

        // 1. Valid EXT-X-DEFINE (IMPORT + QUERYPARAM + NAME/VALUE) registers and delivers cleanly
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/master.m3u8?dir=v2"))
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/v2/media.m3u8?suffix=ok"))
        assertFalse(hub.currentScopeHasUnresolvedPlaylistVariables)
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/v2/segment40_ok.ts"))
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/v2/segment41.ts"))
        assertEquals(2, emitted.size)
        assertEquals(40L, emitted[0].sequenceNumber)
        assertEquals(41L, emitted[1].sequenceNumber)
        assertTrue(drops.isEmpty())

        // 2. Unresolved {$missing}.ts emits a drop alert when an unrecognized segment arrives
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/unresolved.m3u8"))
        assertTrue(hub.currentScopeHasUnresolvedPlaylistVariables)
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/actual50.ts"))
        assertEquals(2, emitted.size)
        assertEquals("Unresolved EXT-X-DEFINE MUST emit drop alert instead of silent loss", 1, drops.size)
        assertTrue(drops[0].contains("#EXT-X-DEFINE"))
    }

    @Test
    fun `Round16 Finding2_7 P1-2 distinct variants sharing same redirect final URL preserve variant identity and reject late A refresh`() {
        val baseUrl = "https://cdn-r16-p12.example.com/live"
        val sharedEdgeUrl = "https://edge-shared.example.com/shared-edge.m3u8"
        val masterMixedB = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_b",NAME="MuxedDefault",DEFAULT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_b",NAME="ExtAudioB",DEFAULT=NO,URI="audio-b.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="grp_b"
            b.m3u8
        """.trimIndent()
        val masterMuxedBoth = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2"
            b.m3u8
        """.trimIndent()
        val playlistA1 = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:10\n#EXTINF:1.0,\nseg-a-10.ts"
        val playlistA2 = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:11\n#EXTINF:1.0,\nseg-a-11.ts"
        val playlistB = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:20\n#EXTINF:1.0,\nseg-b-20.ts"
        val audioB = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:20\n#EXTINF:1.0,\naud-b-20.aac"

        var currentMaster = masterMixedB
        var currentA = playlistA1
        val factory = DataSource.Factory {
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
                        "$baseUrl/master.m3u8" -> {
                            finalUrl = req
                            data = currentMaster.toByteArray()
                        }
                        "$baseUrl/a.m3u8" -> {
                            finalUrl = sharedEdgeUrl
                            data = currentA.toByteArray()
                        }
                        "$baseUrl/b.m3u8" -> {
                            finalUrl = sharedEdgeUrl
                            data = playlistB.toByteArray()
                        }
                        "$baseUrl/audio-b.m3u8" -> {
                            finalUrl = req
                            data = audioB.toByteArray()
                        }
                        "https://edge-shared.example.com/seg-a-10.ts" -> {
                            finalUrl = req
                            data = "SEG_A10".toByteArray()
                        }
                        "https://edge-shared.example.com/seg-a-11.ts" -> {
                            finalUrl = req
                            data = "SEG_A11".toByteArray()
                        }
                        "https://edge-shared.example.com/seg-b-20.ts" -> {
                            finalUrl = req
                            data = "SEG_B20".toByteArray()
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

        // Subcase 1 (Exact Codex Round 15 P1-2 Repro):
        // A (muxed) & B (external audio-b.m3u8) both redirect to /shared-edge.m3u8.
        // A active -> open B -> open A refresh -> complete B audio -> complete B playlist ->
        // complete late A playlist -> B MUST stay active with hasIncompatibleExternalAudio == true,
        // scope revision bumped, and A segment 11 MUST NOT leak!
        val hub = HlsStreamTapHub()
        val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
        val emitted = ArrayList<HlsTappedSegment>()
        val scopeChanges = ArrayList<Pair<String, Long>>()
        hub.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onSourceScopeChanged(
                    sourceGeneration: Long,
                    sourceScopeKey: String,
                    sourceScopeRevision: Long
                ) {
                    scopeChanges.add(sourceScopeKey to sourceScopeRevision)
                }
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )

        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/master.m3u8"))
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/a.m3u8"))
        val revA = hub.currentSourceScopeRevision
        assertEquals("gen:1:$sharedEdgeUrl", hub.currentSourceScopeKey)
        assertFalse(hub.hasIncompatibleExternalAudio)
        assertEquals(1, scopeChanges.size)

        // Normal same-variant refresh of A MUST NOT spuriously fire SourceScopeChanged!
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/a.m3u8"))
        assertEquals(revA, hub.currentSourceScopeRevision)
        assertEquals("Same-variant refresh MUST NOT spuriously fire SourceScopeChanged", 1, scopeChanges.size)

        val scratch = ByteArray(64)
        // (1) Open B (requestUrl = b.m3u8)
        val inFlightB = tee.createDataSource()
        inFlightB.open(buildTestDataSpec("$baseUrl/b.m3u8"))
        assertTrue(inFlightB.read(scratch, 0, 10) > 0)

        // (2) Open routine refresh of A (requestUrl = a.m3u8, higher openOrder than B)
        currentA = playlistA2
        val inFlightRefreshA = tee.createDataSource()
        inFlightRefreshA.open(buildTestDataSpec("$baseUrl/a.m3u8"))
        assertTrue(inFlightRefreshA.read(scratch, 0, 10) > 0)

        // (3) Complete B audio
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/audio-b.m3u8"))
        assertFalse("Active A must remain compatible before B commits", hub.hasIncompatibleExternalAudio)

        // (4) Complete B playlist (requestUrl = b.m3u8, resolvedUrl = /shared-edge.m3u8)
        while (inFlightB.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        inFlightB.close()
        val revB = hub.currentSourceScopeRevision
        assertTrue("Switching A -> B sharing /shared-edge.m3u8 MUST bump scope revision", revB > revA)
        assertEquals("Switching A -> B sharing /shared-edge.m3u8 MUST fire SourceScopeChanged", 2, scopeChanges.size)
        assertEquals(revB, scopeChanges.last().second)
        assertTrue("B MUST commit with hasIncompatibleExternalAudio == true", hub.hasIncompatibleExternalAudio)

        // (5) Complete late A playlist (requestUrl = a.m3u8, resolvedUrl = /shared-edge.m3u8)
        while (inFlightRefreshA.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        inFlightRefreshA.close()
        assertEquals("Late A refresh MUST NOT bump revision past B", revB, hub.currentSourceScopeRevision)
        assertEquals("Late A refresh MUST NOT emit SourceScopeChanged", 2, scopeChanges.size)
        assertTrue(
            "Late A refresh sharing /shared-edge.m3u8 MUST NOT clear hasIncompatibleExternalAudio",
            hub.hasIncompatibleExternalAudio
        )
        readFully(tee.createDataSource(), buildTestDataSpec("https://edge-shared.example.com/seg-a-11.ts"))
        assertTrue("Late A segment 11 MUST NOT leak to recorder", emitted.isEmpty())

        // Subcase 2 (Control: both A and B muxed sharing /shared-edge.m3u8):
        // Switching A -> B bumps revision, clears stale A segments, blocks late A seg-a-10, delivers B seg-b-20!
        currentMaster = masterMuxedBoth
        currentA = playlistA1
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(factory, hub2, sourceGeneration = 1L)
        val emitted2 = ArrayList<HlsTappedSegment>()
        val scopeChanges2 = ArrayList<Long>()
        hub2.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onSourceScopeChanged(
                    sourceGeneration: Long,
                    sourceScopeKey: String,
                    sourceScopeRevision: Long
                ) {
                    scopeChanges2.add(sourceScopeRevision)
                }
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted2.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/master.m3u8"))
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/a.m3u8"))
        val revA2 = hub2.currentSourceScopeRevision
        val inFlightSegA10 = tee2.createDataSource()
        inFlightSegA10.open(buildTestDataSpec("https://edge-shared.example.com/seg-a-10.ts"))
        assertTrue(inFlightSegA10.read(scratch, 0, 3) > 0)

        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/b.m3u8"))
        val revB2 = hub2.currentSourceScopeRevision
        assertEquals(revA2 + 1L, revB2)
        assertEquals(listOf(revA2, revB2), scopeChanges2)
        assertNull(
            "Stale A segment MUST be evicted on variant switch sharing /shared-edge.m3u8",
            hub2.findMediaSegment(
                "https://edge-shared.example.com/seg-a-10.ts",
                "https://edge-shared.example.com/seg-a-10.ts",
                null
            )
        )
        while (inFlightSegA10.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        inFlightSegA10.close()
        readFully(tee2.createDataSource(), buildTestDataSpec("https://edge-shared.example.com/seg-a-10.ts"))
        assertTrue("Stale A segments MUST NOT pass as B", emitted2.isEmpty())

        readFully(tee2.createDataSource(), buildTestDataSpec("https://edge-shared.example.com/seg-b-20.ts"))
        assertEquals(1, emitted2.size)
        assertEquals(20L, emitted2.single().sequenceNumber)
        assertEquals(revB2, emitted2.single().sourceScopeRevision)
    }

    @Test
    fun `Round16 Finding2_7 P2-2 in-flight external audio of B survives unrelated D removal while mutated or switched Master rejects stale audio`() {
        val baseUrl = "https://cdn-r16-p22.example.com/live"
        val masterUrl = "$baseUrl/master.m3u8"
        val masterOtherUrl = "$baseUrl/master-other.m3u8"
        val masterV1 = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_b",NAME="MuxedDefault",DEFAULT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_b",NAME="AudioB",DEFAULT=NO,URI="audio-b.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            var-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="grp_b"
            var-b.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=854x480,CODECS="avc1.4d401e,mp4a.40.2"
            var-d.m3u8
        """.trimIndent()
        val masterV2RemoveDOnly = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_b",NAME="MuxedDefault",DEFAULT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_b",NAME="AudioB",DEFAULT=NO,URI="audio-b.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            var-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="grp_b"
            var-b.m3u8
        """.trimIndent()
        val masterV3RemoveAudioB = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            var-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2"
            var-b.m3u8
        """.trimIndent()
        val varA = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:10\n#EXTINF:1.0,\nseg-a-10.ts"
        val varB = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:20\n#EXTINF:1.0,\nseg-b-20.ts"
        val audioB = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:20\n#EXTINF:1.0,\naud-b-20.aac"

        var currentMaster = masterV1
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
                        masterUrl, masterOtherUrl -> currentMaster.toByteArray()
                        "$baseUrl/var-a.m3u8" -> varA.toByteArray()
                        "$baseUrl/var-b.m3u8" -> varB.toByteArray()
                        "$baseUrl/audio-b.m3u8" -> audioB.toByteArray()
                        "$baseUrl/seg-b-20.ts" -> "SEG_B20".toByteArray()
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

        val scratch = ByteArray(64)

        // Subcase 1 (Exact Codex Round 15 P2-2 Repro):
        // A active -> open B video + B external audio (gen 1) -> same-URL Master removes ONLY unrelated D (gen -> 2) ->
        // complete B external audio -> complete B video -> MUST set hasIncompatibleExternalAudio == true & emit 0 B segments!
        currentMaster = masterV1
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(factory, hub1, sourceGeneration = 1L)
        val emitted1 = ArrayList<HlsTappedSegment>()
        hub1.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted1.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(tee1.createDataSource(), buildTestDataSpec(masterUrl))
        assertEquals(1L, hub1.currentMasterGeneration)
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/var-a.m3u8"))
        assertFalse(hub1.hasIncompatibleExternalAudio)

        val inFlightBVideo = tee1.createDataSource()
        inFlightBVideo.open(buildTestDataSpec("$baseUrl/var-b.m3u8"))
        assertTrue(inFlightBVideo.read(scratch, 0, 10) > 0)

        val inFlightBAudio = tee1.createDataSource()
        inFlightBAudio.open(buildTestDataSpec("$baseUrl/audio-b.m3u8"))
        assertTrue(inFlightBAudio.read(scratch, 0, 10) > 0)

        currentMaster = masterV2RemoveDOnly
        readFully(tee1.createDataSource(), buildTestDataSpec(masterUrl))
        assertEquals(2L, hub1.currentMasterGeneration)

        while (inFlightBAudio.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        inFlightBAudio.close()
        while (inFlightBVideo.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        inFlightBVideo.close()

        assertEquals("gen:1:$baseUrl/var-b.m3u8", hub1.currentSourceScopeKey)
        assertTrue(
            "In-flight audio-b opened before unrelated D removal MUST survive and flag B incompatible",
            hub1.hasIncompatibleExternalAudio
        )
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/seg-b-20.ts"))
        assertTrue("Video-only B segment 20 MUST NOT leak", emitted1.isEmpty())

        // Subcase 2 (Already-completed audio-b before unrelated D removal, including when no video committed yet):
        currentMaster = masterV1
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(factory, hub2, sourceGeneration = 1L)
        val emitted2 = ArrayList<HlsTappedSegment>()
        hub2.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted2.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(tee2.createDataSource(), buildTestDataSpec(masterUrl))
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/audio-b.m3u8"))
        currentMaster = masterV2RemoveDOnly
        readFully(tee2.createDataSource(), buildTestDataSpec(masterUrl))
        assertEquals(2L, hub2.currentMasterGeneration)
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/var-b.m3u8"))
        assertTrue(
            "Pre-completed audio-b MUST survive unrelated D removal even before any video variant committed",
            hub2.hasIncompatibleExternalAudio
        )
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/seg-b-20.ts"))
        assertTrue(emitted2.isEmpty())

        // Subcase 3 (Control: same-URL Master removing B's audio-b MUST invalidate in-flight audio-b):
        currentMaster = masterV1
        val hub3 = HlsStreamTapHub()
        val tee3 = TeeingHlsDataSource.Factory(factory, hub3, sourceGeneration = 1L)
        val emitted3 = ArrayList<HlsTappedSegment>()
        hub3.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted3.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(tee3.createDataSource(), buildTestDataSpec(masterUrl))
        readFully(tee3.createDataSource(), buildTestDataSpec("$baseUrl/var-a.m3u8"))
        val staleAudioB3 = tee3.createDataSource()
        staleAudioB3.open(buildTestDataSpec("$baseUrl/audio-b.m3u8"))
        assertTrue(staleAudioB3.read(scratch, 0, 10) > 0)

        currentMaster = masterV3RemoveAudioB
        readFully(tee3.createDataSource(), buildTestDataSpec(masterUrl))
        assertEquals(2L, hub3.currentMasterGeneration)

        while (staleAudioB3.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        staleAudioB3.close()
        readFully(tee3.createDataSource(), buildTestDataSpec("$baseUrl/var-b.m3u8"))
        assertFalse(
            "Stale in-flight audio-b MUST be rejected after same-URL Master removed audio-b from B",
            hub3.hasIncompatibleExternalAudio
        )
        readFully(tee3.createDataSource(), buildTestDataSpec("$baseUrl/seg-b-20.ts"))
        assertEquals(1, emitted3.size)
        assertEquals(20L, emitted3.single().sequenceNumber)

        // Subcase 4 (Control: switching to a DIFFERENT Master URL MUST reject stale in-flight audio-b):
        currentMaster = masterV1
        val hub4 = HlsStreamTapHub()
        val tee4 = TeeingHlsDataSource.Factory(factory, hub4, sourceGeneration = 1L)
        val emitted4 = ArrayList<HlsTappedSegment>()
        hub4.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted4.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(tee4.createDataSource(), buildTestDataSpec(masterUrl))
        readFully(tee4.createDataSource(), buildTestDataSpec("$baseUrl/var-a.m3u8"))
        val staleAudioB4 = tee4.createDataSource()
        staleAudioB4.open(buildTestDataSpec("$baseUrl/audio-b.m3u8"))
        assertTrue(staleAudioB4.read(scratch, 0, 10) > 0)

        currentMaster = masterV2RemoveDOnly
        readFully(tee4.createDataSource(), buildTestDataSpec(masterOtherUrl))
        assertEquals(2L, hub4.currentMasterGeneration)

        while (staleAudioB4.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        staleAudioB4.close()
        readFully(tee4.createDataSource(), buildTestDataSpec("$baseUrl/var-b.m3u8"))
        assertFalse(
            "Stale in-flight audio-b from previous Master URL MUST be rejected on different Master switch",
            hub4.hasIncompatibleExternalAudio
        )
        readFully(tee4.createDataSource(), buildTestDataSpec("$baseUrl/seg-b-20.ts"))
        assertEquals(1, emitted4.size)
        assertEquals(20L, emitted4.single().sequenceNumber)
    }

    @Test
    fun `Round17 Finding2_7 P2-2 Master identity uses stable pre-redirect requestUrl across CDN edge redirects`() {
        val originMasterUrl = "https://origin-r17-p22.example.com/live/master.m3u8"
        val otherMasterUrl = "https://origin-r17-p22.example.com/live/master-other.m3u8"
        val edge1MasterUrl = "https://edge-1.example.com/live/master.m3u8"
        val edge2MasterUrl = "https://edge-2.example.com/live/master.m3u8"
        val mediaBase = "https://media-r17-p22.example.com/live"

        val absoluteMaster = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_b",NAME="MuxedDefault",DEFAULT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_b",NAME="AudioB",DEFAULT=NO,URI="$mediaBase/audio-b.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            $mediaBase/var-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="grp_b"
            $mediaBase/var-b.m3u8
        """.trimIndent()
        val relativeMaster = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            var-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2"
            var-b.m3u8
        """.trimIndent()
        val varA = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:10\n#EXTINF:2.0,\nseg-a-10.ts"
        val varB = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:20\n#EXTINF:2.0,\nseg-b-20.ts"
        val audioB = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:20\n#EXTINF:2.0,\naud-b-20.aac"

        val masterEdgeRedirect = AtomicReference(edge1MasterUrl)
        val masterBody = AtomicReference(absoluteMaster)
        val factory = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var finalUrl: String = ""
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String get() = finalUrl
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    val req = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    if (req == originMasterUrl || req == otherMasterUrl) {
                        finalUrl = masterEdgeRedirect.get()
                        data = masterBody.get().toByteArray()
                    } else {
                        finalUrl = req
                        data = when {
                            req.endsWith("/var-a.m3u8") -> varA.toByteArray()
                            req.endsWith("/var-b.m3u8") -> varB.toByteArray()
                            req.endsWith("/audio-b.m3u8") -> audioB.toByteArray()
                            req.endsWith("/seg-b-20.ts") -> "VIDEO_ONLY_B20".toByteArray()
                            else -> throw IOException("404: $req")
                        }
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

        // Subcase 1 (Exact Codex P2-2 Repro): Same Master requestUrl redirects edge-1 -> edge-2
        // with identical absolute URIs -> in-flight B video & B audio MUST survive and flag B incompatible!
        val hub = HlsStreamTapHub()
        val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
        val emitted = ArrayList<HlsTappedSegment>()
        hub.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )
        val scratch = ByteArray(64)
        masterEdgeRedirect.set(edge1MasterUrl)
        masterBody.set(absoluteMaster)
        readFully(tee.createDataSource(), buildTestDataSpec(originMasterUrl))
        readFully(tee.createDataSource(), buildTestDataSpec("$mediaBase/var-a.m3u8"))
        assertEquals(1L, hub.currentMasterGeneration)
        assertFalse(hub.hasIncompatibleExternalAudio)

        val inFlightVarB = tee.createDataSource()
        inFlightVarB.open(buildTestDataSpec("$mediaBase/var-b.m3u8"))
        assertTrue(inFlightVarB.read(scratch, 0, 10) > 0)

        val inFlightAudioB = tee.createDataSource()
        inFlightAudioB.open(buildTestDataSpec("$mediaBase/audio-b.m3u8"))
        assertTrue(inFlightAudioB.read(scratch, 0, 10) > 0)

        // Same Master request URL reloads and redirects to edge-2 with identical content & absolute URIs
        masterEdgeRedirect.set(edge2MasterUrl)
        readFully(tee.createDataSource(), buildTestDataSpec(originMasterUrl))
        assertEquals("CDN edge redirect on same Master requestUrl MUST NOT advance master generation", 1L, hub.currentMasterGeneration)

        while (inFlightAudioB.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        inFlightAudioB.close()
        while (inFlightVarB.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        inFlightVarB.close()

        assertEquals("gen:1:$mediaBase/var-b.m3u8", hub.currentSourceScopeKey)
        assertTrue(
            "In-flight B video + B audio MUST commit with hasIncompatibleExternalAudio == true after edge redirect",
            hub.hasIncompatibleExternalAudio
        )
        readFully(tee.createDataSource(), buildTestDataSpec("$mediaBase/seg-b-20.ts"))
        assertTrue("Video-only B segment 20 MUST NOT leak", emitted.isEmpty())

        // Subcase 2 (Control): Switching to a genuinely DIFFERENT Master requestUrl MUST invalidate prior in-flight audio & video!
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(factory, hub2, sourceGeneration = 1L)
        val emitted2 = ArrayList<HlsTappedSegment>()
        hub2.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted2.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )
        masterEdgeRedirect.set(edge1MasterUrl)
        masterBody.set(absoluteMaster)
        readFully(tee2.createDataSource(), buildTestDataSpec(originMasterUrl))
        readFully(tee2.createDataSource(), buildTestDataSpec("$mediaBase/var-a.m3u8"))

        val staleVarB = tee2.createDataSource()
        staleVarB.open(buildTestDataSpec("$mediaBase/var-b.m3u8"))
        assertTrue(staleVarB.read(scratch, 0, 10) > 0)

        val staleAudioB = tee2.createDataSource()
        staleAudioB.open(buildTestDataSpec("$mediaBase/audio-b.m3u8"))
        assertTrue(staleAudioB.read(scratch, 0, 10) > 0)

        // Load a genuinely DIFFERENT Master request URL (master-other.m3u8)
        masterEdgeRedirect.set(edge2MasterUrl)
        readFully(tee2.createDataSource(), buildTestDataSpec(otherMasterUrl))
        assertEquals(2L, hub2.currentMasterGeneration)

        while (staleAudioB.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        staleAudioB.close()
        while (staleVarB.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        staleVarB.close()
        assertEquals(
            "In-flight B from previous Master requestUrl MUST be rejected after switching to master-other.m3u8",
            "gen:1:$mediaBase/var-a.m3u8",
            hub2.currentSourceScopeKey
        )
        assertFalse(hub2.hasIncompatibleExternalAudio)

        // Subcase 3 (Control): Same Master requestUrl redirecting edge-1 -> edge-2 with RELATIVE variant URIs
        // mutates resolved variant URIs (edge-1/var-b -> edge-2/var-b) -> precisely invalidates stale edge-1/var-b!
        val hub3 = HlsStreamTapHub()
        val tee3 = TeeingHlsDataSource.Factory(factory, hub3, sourceGeneration = 1L)
        masterEdgeRedirect.set(edge1MasterUrl)
        masterBody.set(relativeMaster)
        readFully(tee3.createDataSource(), buildTestDataSpec(originMasterUrl))
        readFully(tee3.createDataSource(), buildTestDataSpec("https://edge-1.example.com/live/var-a.m3u8"))

        val staleEdge1VarB = tee3.createDataSource()
        staleEdge1VarB.open(buildTestDataSpec("https://edge-1.example.com/live/var-b.m3u8"))
        assertTrue(staleEdge1VarB.read(scratch, 0, 10) > 0)

        masterEdgeRedirect.set(edge2MasterUrl)
        readFully(tee3.createDataSource(), buildTestDataSpec(originMasterUrl))
        assertEquals(2L, hub3.currentMasterGeneration)

        while (staleEdge1VarB.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        staleEdge1VarB.close()
        assertEquals(
            "Relative URI resolved against old edge-1 MUST be invalidated when redirect changes topology to edge-2",
            "gen:1:https://edge-1.example.com/live/var-a.m3u8",
            hub3.currentSourceScopeKey
        )
    }

    @Test
    fun `Round17 Finding7 P2-3 in-flight exclusive B external audio opened before B video flags B after B commits while stale shared A audio stays rejected`() {
        val baseUrl = "https://cdn-r17-p23.example.com/live"
        val masterExclusive = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_b",NAME="MuxedDefault",DEFAULT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_b",NAME="AudioB",DEFAULT=NO,URI="audio-b.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            muxed-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="grp_b"
            mixed-b.m3u8
        """.trimIndent()
        val masterCrossGroupShared = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_demux_a",NAME="AudioShared",DEFAULT=YES,URI="audio-shared.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_mixed_b",NAME="MuxedDefault",DEFAULT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_mixed_b",NAME="AudioShared",DEFAULT=NO,URI="audio-shared.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2",AUDIO="grp_demux_a"
            mixed-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="grp_mixed_b"
            mixed-b.m3u8
        """.trimIndent()
        val muxedA = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:10\n#EXTINF:2.0,\nseg-a-10.ts"
        val mixedB1 = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:20\n#EXTINF:2.0,\nseg-b-20.ts"
        val mixedB2 = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:21\n#EXTINF:2.0,\nseg-b-21.ts"
        val audioB = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:20\n#EXTINF:2.0,\naud-b-20.aac"
        val audioShared = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:10\n#EXTINF:2.0,\naud-shared-10.aac"

        var activeMaster = masterExclusive
        var activeMixedB = mixedB1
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
                        "$baseUrl/master.m3u8" -> activeMaster.toByteArray()
                        "$baseUrl/muxed-a.m3u8", "$baseUrl/mixed-a.m3u8" -> muxedA.toByteArray()
                        "$baseUrl/mixed-b.m3u8" -> activeMixedB.toByteArray()
                        "$baseUrl/audio-b.m3u8" -> audioB.toByteArray()
                        "$baseUrl/audio-shared.m3u8" -> audioShared.toByteArray()
                        "$baseUrl/seg-b-20.ts" -> "SEG_B20".toByteArray()
                        "$baseUrl/seg-b-21.ts" -> "SEG_B21".toByteArray()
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

        // Subcase 1 (Exact Codex P2-3 Repro):
        // A active -> open audio-b FIRST (openOrder = 2) -> open & complete mixed-b (openOrder = 3) ->
        // complete audio-b (openOrder = 2) -> read B seg 20 BEFORE any audio segment opens -> MUST NOT leak!
        val hub = HlsStreamTapHub()
        val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
        val emitted = ArrayList<HlsTappedSegment>()
        val formatEvents = ArrayList<Boolean>()
        hub.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onPlaylistFormatResolved(
                    sourceGeneration: Long,
                    usesFmp4InitMap: Boolean,
                    hasIncompatibleExternalAudio: Boolean,
                    sourceScopeRevision: Long
                ) {
                    formatEvents.add(hasIncompatibleExternalAudio)
                }
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )
        val scratch = ByteArray(64)
        activeMaster = masterExclusive
        activeMixedB = mixedB1
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/master.m3u8"))
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/muxed-a.m3u8"))
        assertFalse(hub.hasIncompatibleExternalAudio)

        // Open B's exclusive external audio FIRST (lower openOrder than B video)
        val inFlightAudioB = tee.createDataSource()
        inFlightAudioB.open(buildTestDataSpec("$baseUrl/audio-b.m3u8"))
        assertTrue(inFlightAudioB.read(scratch, 0, 10) > 0)

        // Open & complete B's video playlist (advances lastVideoVariantSwitchOpenOrder)
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/mixed-b.m3u8"))
        assertEquals("gen:1:$baseUrl/mixed-b.m3u8", hub.currentSourceScopeKey)
        assertFalse(hub.hasIncompatibleExternalAudio)

        // Now complete B's external audio opened right before B's video playlist
        while (inFlightAudioB.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        inFlightAudioB.close()

        assertTrue(
            "B's own exclusive audio-b.m3u8 opened just before mixed-b.m3u8 MUST flag hasIncompatibleExternalAudio == true",
            hub.hasIncompatibleExternalAudio
        )
        assertTrue("Format callback MUST notify hasIncompatibleExternalAudio == true", formatEvents.last())

        // Read B video segment 20 before any B audio segment opens -> MUST NOT emit!
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/seg-b-20.ts"))
        assertTrue("Video-only B segment 20 MUST NOT leak", emitted.isEmpty())

        // Subsequent B refresh MUST KEEP hasIncompatibleExternalAudio == true!
        activeMixedB = mixedB2
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/mixed-b.m3u8"))
        assertTrue(
            "Refreshing B MUST retain hasIncompatibleExternalAudio == true",
            hub.hasIncompatibleExternalAudio
        )
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/seg-b-21.ts"))
        assertTrue("Video-only B segment 21 MUST NOT leak after refresh", emitted.isEmpty())

        // Subcase 2 (Control: stale shared audio from demuxed A in a DIFFERENT audio group MUST STILL
        // be rejected after switching to mixed B using muxed default!):
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(factory, hub2, sourceGeneration = 1L)
        val emitted2 = ArrayList<HlsTappedSegment>()
        hub2.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted2.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )
        activeMaster = masterCrossGroupShared
        activeMixedB = mixedB1
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/master.m3u8"))
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/mixed-a.m3u8"))
        assertTrue(hub2.hasIncompatibleExternalAudio)

        // A (which uses grp_demux_a / audio-shared.m3u8) opens audio-shared.m3u8 FIRST
        val staleSharedAudioA = tee2.createDataSource()
        staleSharedAudioA.open(buildTestDataSpec("$baseUrl/audio-shared.m3u8"))
        assertTrue(staleSharedAudioA.read(scratch, 0, 10) > 0)

        // Switch to mixed-b (distinct audio group grp_mixed_b choosing muxed default rendition)
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/mixed-b.m3u8"))
        assertFalse(hub2.hasIncompatibleExternalAudio)

        // Stale audio-shared opened while demuxed A was active completes -> MUST be rejected!
        while (staleSharedAudioA.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        staleSharedAudioA.close()
        assertFalse(
            "Stale shared audio opened while demuxed A used grp_demux_a MUST NOT poison newly active mixed-group B",
            hub2.hasIncompatibleExternalAudio
        )
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/seg-b-20.ts"))
        assertEquals(1, emitted2.size)
        assertEquals(20L, emitted2.single().sequenceNumber)
    }

    @Test
    fun `Round17 Finding2_7 P2-4 normalizePlaylistScopeUrl preserves raw plus vs percent20 query values preventing variant collision`() {
        val baseUrl = "https://cdn-r17-p24.example.com/live"
        val variantAUrl = "$baseUrl/variants.m3u8?slot=x+y"
        val variantBUrl = "$baseUrl/variants.m3u8?slot=x%20y"
        val variantBEncodedPlusUrl = "$baseUrl/variants.m3u8?slot=x%2By"

        // 1. Direct unit checks on HlsPlaylistParser.normalizePlaylistScopeUrl & HlsStreamTapHub.normalizeUrl
        assertEquals(
            variantAUrl,
            HlsPlaylistParser.normalizePlaylistScopeUrl("$variantAUrl&_HLS_msn=3&_HLS_part=1&_HLS_skip=YES#frag")
        )
        assertEquals(
            variantBUrl,
            HlsPlaylistParser.normalizePlaylistScopeUrl("$variantBUrl&_HLS_msn=3&_HLS_part=1#frag")
        )
        assertEquals(
            variantBEncodedPlusUrl,
            HlsPlaylistParser.normalizePlaylistScopeUrl("$variantBEncodedPlusUrl&_HLS_msn=4")
        )
        assertNotEquals(
            "slot=x+y and slot=x%20y MUST remain strictly distinct after normalizePlaylistScopeUrl",
            HlsPlaylistParser.normalizePlaylistScopeUrl(variantAUrl),
            HlsPlaylistParser.normalizePlaylistScopeUrl(variantBUrl)
        )
        assertNotEquals(
            "slot=x+y and slot=x%20y MUST remain strictly distinct after normalizeUrl",
            HlsStreamTapHub.normalizeUrl(variantAUrl),
            HlsStreamTapHub.normalizeUrl(variantBUrl)
        )
        // Percent-encoded transient LL-HLS key name (%5Fhls%5Fmsn) is stripped while preserving slot=x+y
        assertEquals(
            variantAUrl,
            HlsPlaylistParser.normalizePlaylistScopeUrl("$variantAUrl&%5Fhls%5Fmsn=9")
        )

        // 2. Exact Codex P2-4 Repro: Master declares Variant A (slot=x+y, muxed) and Variant B
        //    (slot=x%20y, mixed external audio-b.m3u8). While A is active, completing B's audio
        //    WITHOUT completing B's video MUST NOT mark A as incompatible!
        val master = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_b",NAME="MuxedDefault",DEFAULT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_b",NAME="AudioB",DEFAULT=NO,URI="audio-b.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            variants.m3u8?slot=x+y
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="grp_b"
            variants.m3u8?slot=x%20y
        """.trimIndent()
        val mediaA = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:10\n#EXTINF:2.0,\nseg-a-10.ts"
        val mediaB = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:20\n#EXTINF:2.0,\nseg-b-20.ts"
        val audioB = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:20\n#EXTINF:2.0,\naud-b-20.aac"

        val resources = mapOf(
            "$baseUrl/master.m3u8" to master.toByteArray(),
            variantAUrl to mediaA.toByteArray(),
            variantBUrl to mediaB.toByteArray(),
            "$baseUrl/audio-b.m3u8" to audioB.toByteArray(),
            "$baseUrl/seg-a-10.ts" to "MUXED_A10".toByteArray(),
            "$baseUrl/seg-b-20.ts" to "VIDEO_ONLY_B20".toByteArray()
        )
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
                    data = resources[url] ?: throw IOException("404: $url")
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
        val emitted = ArrayList<HlsTappedSegment>()
        hub.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )

        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/master.m3u8"))
        readFully(tee.createDataSource(), buildTestDataSpec(variantAUrl))
        assertEquals("gen:1:$variantAUrl", hub.currentSourceScopeKey)
        assertFalse(hub.hasIncompatibleExternalAudio)

        // Complete B's audio WITHOUT completing B's video -> MUST NOT flag muxed A as incompatible!
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/audio-b.m3u8"))
        assertFalse(
            "Completing B's audio while muxed A (slot=x+y) is active MUST NOT collide with B (slot=x%20y) or flag A incompatible",
            hub.hasIncompatibleExternalAudio
        )
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/seg-a-10.ts"))
        assertEquals(1, emitted.size)
        assertEquals(10L, emitted.single().sequenceNumber)

        // Now switch to B (slot=x%20y) -> MUST immediately flag hasIncompatibleExternalAudio == true and block B20!
        readFully(tee.createDataSource(), buildTestDataSpec(variantBUrl))
        assertEquals("gen:1:$variantBUrl", hub.currentSourceScopeKey)
        assertTrue(hub.hasIncompatibleExternalAudio)
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/seg-b-20.ts"))
        assertEquals(1, emitted.size)
    }

    @Test
    fun `Round18 Finding7 P2-5 preserves confirmed shared external audio across video ABR switch within same mixed audio group while pure muxed switch clears`() {
        val baseUrl = "https://cdn-r18-p25.example.com/live"
        val master = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_shared",NAME="MuxedDefault",DEFAULT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="grp_shared",NAME="AudioShared",DEFAULT=NO,URI="audio-shared.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2",AUDIO="grp_shared"
            mixed-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="grp_shared"
            mixed-b.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=854x480,CODECS="avc1.4d401f,mp4a.40.2"
            muxed-c.m3u8
        """.trimIndent()
        val mixedA = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:10\n#EXTINF:2.0,\nseg-a-10.ts"
        val mixedB1 = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:20\n#EXTINF:2.0,\nseg-b-20.ts"
        val mixedB2 = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:21\n#EXTINF:2.0,\nseg-b-21.ts"
        val muxedC = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:30\n#EXTINF:2.0,\nseg-c-30.ts"
        val audioShared = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:10\n#EXTINF:2.0,\naud-shared-10.aac"

        var currentMixedB = mixedB1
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
                        "$baseUrl/mixed-a.m3u8" -> mixedA.toByteArray()
                        "$baseUrl/mixed-b.m3u8" -> currentMixedB.toByteArray()
                        "$baseUrl/muxed-c.m3u8" -> muxedC.toByteArray()
                        "$baseUrl/audio-shared.m3u8" -> audioShared.toByteArray()
                        "$baseUrl/seg-b-20.ts" -> "VIDEO_ONLY_B20".toByteArray()
                        "$baseUrl/seg-b-21.ts" -> "VIDEO_ONLY_B21".toByteArray()
                        "$baseUrl/seg-c-30.ts" -> "MUXED_C30".toByteArray()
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
        val emitted = ArrayList<HlsTappedSegment>()
        val formatEvents = ArrayList<Boolean>()
        hub.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onPlaylistFormatResolved(
                    sourceGeneration: Long,
                    usesFmp4InitMap: Boolean,
                    hasIncompatibleExternalAudio: Boolean,
                    sourceScopeRevision: Long
                ) {
                    formatEvents.add(hasIncompatibleExternalAudio)
                }
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )
        val scratch = ByteArray(64)

        // 1. A (grp_shared) commits and loads audio-shared.m3u8 -> hasIncompatibleExternalAudio == true
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/master.m3u8"))
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/mixed-a.m3u8"))
        assertFalse(hub.hasIncompatibleExternalAudio)
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/audio-shared.m3u8"))
        assertTrue(hub.hasIncompatibleExternalAudio)

        // 2. Routine refresh of audio-shared.m3u8 opens BEFORE video ABR switch to B
        val inFlightAudioRefresh = tee.createDataSource()
        inFlightAudioRefresh.open(buildTestDataSpec("$baseUrl/audio-shared.m3u8"))
        assertTrue(inFlightAudioRefresh.read(scratch, 0, 10) > 0)

        // 3. Video ABR switches to B (SAME grp_shared) and completes B's video playlist
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/mixed-b.m3u8"))
        assertEquals("gen:1:$baseUrl/mixed-b.m3u8", hub.currentSourceScopeKey)
        assertTrue(
            "Switching A -> B within the SAME shared mixed audio group MUST preserve hasIncompatibleExternalAudio == true",
            hub.hasIncompatibleExternalAudio
        )
        assertTrue("Format event for B MUST keep hasIncompatibleExternalAudio == true", formatEvents.last())

        // 4. In-flight refresh of audio-shared.m3u8 completes -> MUST stay valid (never rejected as stale!)
        while (inFlightAudioRefresh.read(scratch, 0, scratch.size) != C.RESULT_END_OF_INPUT) {}
        inFlightAudioRefresh.close()
        assertTrue(hub.hasIncompatibleExternalAudio)

        // 5. Read B video-only seg 20 BEFORE any next audio segment opens -> MUST NOT emit!
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/seg-b-20.ts"))
        assertTrue("Video-only B segment 20 MUST NOT leak after same-group ABR switch", emitted.isEmpty())

        // 6. Refresh B -> MUST STAY incompatible and block seg 21 too
        currentMixedB = mixedB2
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/mixed-b.m3u8"))
        assertTrue(hub.hasIncompatibleExternalAudio)
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/seg-b-21.ts"))
        assertTrue("Video-only B segment 21 MUST NOT leak after refresh", emitted.isEmpty())

        // 7. Control: switch from B (grp_shared) to purely muxed C (NO external audio group) -> clears cleanly!
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/muxed-c.m3u8"))
        assertFalse(
            "Switching to purely muxed C MUST clear hasIncompatibleExternalAudio = false",
            hub.hasIncompatibleExternalAudio
        )
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/seg-c-30.ts"))
        assertEquals(1, emitted.size)
        assertEquals(30L, emitted.single().sequenceNumber)
        assertEquals("MUXED_C30", String(flattenTappedSegment(emitted.single())))
    }

    @Test
    fun `Round18 Finding2_6 P2-4 Hub tees Media3 QUERYPARAM plus-as-space and chained EXT-X-DEFINE and flags unmatched DEFINE segments`() {
        val baseUrl = "https://cdn-r18-p24.example.com/live"
        val queryPlusMedia = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:42
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXTINF:2.0,
            {${'$'}clip}.ts
        """.trimIndent()
        val chainedMedia = """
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
            "$baseUrl/qplus.m3u8?clip=a+b" to queryPlusMedia.toByteArray(),
            "$baseUrl/a%20b.ts" to "MEDIA3_SPACE_42".toByteArray(),
            "$baseUrl/chained.m3u8" to chainedMedia.toByteArray(),
            "$baseUrl/file42.ts" to "CHAINED_FILE_42".toByteArray(),
            "$baseUrl/unexpected99.ts" to "UNEXPECTED_99".toByteArray()
        )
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
                    data = resources[url] ?: throw IOException("404: $url")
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

        // Subcase 1: Media3 1.11.1 QUERYPARAM ?clip=a+b fetches a%20b.ts -> tees cleanly with 0 drops!
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(factory, hub1, sourceGeneration = 1L)
        val emitted1 = ArrayList<HlsTappedSegment>()
        val drops1 = ArrayList<String>()
        hub1.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted1.add(segment)
                }
                override fun onMediaSegmentDropped(
                    sourceGeneration: Long,
                    reason: String,
                    sourceScopeRevision: Long
                ) {
                    drops1.add(reason)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/qplus.m3u8?clip=a+b"))
        assertTrue(hub1.currentScopeUsesDefineVariables)
        assertFalse(hub1.currentScopeHasUnresolvedPlaylistVariables)
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/a%20b.ts"))
        assertEquals(1, emitted1.size)
        assertEquals(42L, emitted1.single().sequenceNumber)
        assertEquals("MEDIA3_SPACE_42", String(flattenTappedSegment(emitted1.single())))
        assertTrue("Media3 a%20b.ts match MUST NOT emit drops", drops1.isEmpty())

        // Subcase 2: Chained NAME/VALUE (prefix=file, clip={$prefix}42) -> file42.ts tees cleanly,
        // AND unmatched segment in DEFINE scope emits explicit drop callback (defense-in-depth)!
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(factory, hub2, sourceGeneration = 1L)
        val emitted2 = ArrayList<HlsTappedSegment>()
        val drops2 = ArrayList<String>()
        hub2.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted2.add(segment)
                }
                override fun onMediaSegmentDropped(
                    sourceGeneration: Long,
                    reason: String,
                    sourceScopeRevision: Long
                ) {
                    drops2.add(reason)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/chained.m3u8"))
        assertTrue(hub2.currentScopeUsesDefineVariables)
        assertFalse(hub2.currentScopeHasUnresolvedPlaylistVariables)
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/file42.ts"))
        assertEquals(1, emitted2.size)
        assertEquals(42L, emitted2.single().sequenceNumber)
        assertEquals("CHAINED_FILE_42", String(flattenTappedSegment(emitted2.single())))
        assertTrue(drops2.isEmpty())

        // Defense-in-depth: unmatched segment arriving in a #EXT-X-DEFINE scope MUST emit onMediaSegmentDropped
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/unexpected99.ts"))
        assertEquals(1, emitted2.size)
        assertEquals(1, drops2.size)
        assertTrue(drops2.single().contains("#EXT-X-DEFINE"))
    }

    @Test
    fun `Round19 Finding7 P2-4 Master isolates Media3 QUERYPARAM variant alias from distinct literal muxed variant`() {
        val baseUrl = "https://cdn-r19-p24.example.com/live"
        // Exact Codex Round 18 P2-4 Repro:
        // Master at ?clip=a+b declares demuxed Variant A = {$clip}.m3u8 (Media3 requests a%20b.m3u8)
        // AND pure-muxed Variant C = literal a+b.m3u8 (Media3 requests a+b.m3u8).
        val masterText = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="English",DEFAULT=YES,URI="audio.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="aud"
            {${'$'}clip}.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            a+b.m3u8
        """.trimIndent()
        val variantCMedia = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:30
            #EXTINF:2.0,
            seg30.ts
        """.trimIndent()
        val variantAMedia = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:10
            #EXTINF:2.0,
            seg10.ts
        """.trimIndent()
        val resources = mapOf(
            "$baseUrl/master.m3u8?clip=a+b" to masterText.toByteArray(),
            "$baseUrl/a+b.m3u8" to variantCMedia.toByteArray(),
            "$baseUrl/a%20b.m3u8" to variantAMedia.toByteArray(),
            "$baseUrl/seg30.ts" to "MUXED_C30".toByteArray(),
            "$baseUrl/seg10.ts" to "DEMUXED_A10".toByteArray()
        )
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
                    data = resources[url] ?: throw IOException("404: $url")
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

        // Subcase 1: Load ONLY pure-muxed Variant C (a+b.m3u8) + Seg #30 -> MUST stay muxed and tee cleanly!
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(factory, hub1, sourceGeneration = 1L)
        val emitted1 = ArrayList<HlsTappedSegment>()
        hub1.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted1.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/master.m3u8?clip=a+b"))
        assertFalse("Master has pure-muxed Variant C, must NOT pre-flag incompatible", hub1.hasIncompatibleExternalAudio)

        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/a+b.m3u8"))
        assertFalse(
            "Pure-muxed Variant C (literal a+b.m3u8) MUST NOT match demuxed Variant A's RFC alias",
            hub1.hasIncompatibleExternalAudio
        )
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/seg30.ts"))
        assertEquals(1, emitted1.size)
        assertEquals(30L, emitted1.single().sequenceNumber)
        assertEquals("MUXED_C30", String(flattenTappedSegment(emitted1.single())))

        // Master refresh while Variant C is active MUST keep Variant C muxed!
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/master.m3u8?clip=a+b"))
        assertFalse(hub1.hasIncompatibleExternalAudio)

        // Subcase 2 (Control): Load demuxed Variant A (a%20b.m3u8) -> MUST flag incompatible and block seg10!
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(factory, hub2, sourceGeneration = 1L)
        val emitted2 = ArrayList<HlsTappedSegment>()
        hub2.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted2.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/master.m3u8?clip=a+b"))
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/a%20b.m3u8"))
        assertTrue(
            "Demuxed Variant A (a%20b.m3u8) MUST set hasIncompatibleExternalAudio == true",
            hub2.hasIncompatibleExternalAudio
        )
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/seg10.ts"))
        assertTrue("Demuxed Variant A segment MUST NOT emit", emitted2.isEmpty())

        // Subcase 3 (Control): External audio URI="{$clip}.m3u8" (Media3 a%20b.m3u8) vs pure-muxed literal a+b.m3u8
        val audioAliasMaster = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="English",DEFAULT=YES,URI="{${'$'}clip}.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="aud"
            video-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            a+b.m3u8
        """.trimIndent()
        val resources3 = resources + ("$baseUrl/master-aud.m3u8?clip=a+b" to audioAliasMaster.toByteArray())
        val factory3 = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var url: String = ""
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String get() = url
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    url = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    data = resources3[url] ?: throw IOException("404: $url")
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
        val emitted3 = ArrayList<HlsTappedSegment>()
        hub3.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted3.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(tee3.createDataSource(), buildTestDataSpec("$baseUrl/master-aud.m3u8?clip=a+b"))
        readFully(tee3.createDataSource(), buildTestDataSpec("$baseUrl/a+b.m3u8"))
        assertFalse(
            "Pure-muxed Variant C (literal a+b.m3u8) MUST NOT be misclassified as external audio's RFC alias",
            hub3.hasIncompatibleExternalAudio
        )
        readFully(tee3.createDataSource(), buildTestDataSpec("$baseUrl/seg30.ts"))
        assertEquals(1, emitted3.size)
        assertEquals("MUXED_C30", String(flattenTappedSegment(emitted3.single())))
    }

    @Test
    fun `Round19 Finding1_2_6 P1-2 Hub preserves distinct Media3 vs literal identities and flags alias collisions explicitly`() {
        val baseUrl = "https://cdn-r19-p12-hub.example.com/live"

        // 1. Ambiguous RFC fallback collision: ?p=x+y&q=y+z
        //    Seg #42 = {$p}+z.ts (Media3: x%20y+z.ts, RFC: x+y+z.ts)
        //    Seg #43 = x+{$q}.ts (Media3: x+y%20z.ts, RFC: x+y+z.ts)
        val rfcCollisionPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:42
            #EXT-X-DEFINE:QUERYPARAM="p"
            #EXT-X-DEFINE:QUERYPARAM="q"
            #EXTINF:2.0,
            {${'$'}p}+z.ts
            #EXTINF:2.0,
            x+{${'$'}q}.ts
        """.trimIndent()

        // 2. Primary Media3 collision: ?clip=a+b
        //    Seg #42 = {$clip}.ts (Media3: a%20b.ts)
        //    Seg #43 = a%20b.ts   (Media3: a%20b.ts) -> SAME Primary key!
        val primaryCollisionPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:42
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXTINF:2.0,
            {${'$'}clip}.ts
            #EXTINF:2.0,
            a%20b.ts
        """.trimIndent()

        val resources = mapOf(
            "$baseUrl/rfc-collide.m3u8?p=x+y&q=y+z" to rfcCollisionPlaylist.toByteArray(),
            "$baseUrl/x%20y+z.ts" to "M3_42".toByteArray(),
            "$baseUrl/x+y%20z.ts" to "M3_43".toByteArray(),
            "$baseUrl/x+y+z.ts" to "AMBIGUOUS_RFC".toByteArray(),
            "$baseUrl/m3-collide.m3u8?clip=a+b" to primaryCollisionPlaylist.toByteArray(),
            "$baseUrl/a%20b.ts" to "AMBIGUOUS_M3".toByteArray()
        )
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
                    data = resources[url] ?: throw IOException("404: $url")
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

        // Media3 player hits distinct Primary keys -> BOTH #42 and #43 emit cleanly with distinct URLs!
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(factory, hub1, sourceGeneration = 1L)
        val emitted1 = ArrayList<HlsTappedSegment>()
        val drops1 = ArrayList<String>()
        hub1.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted1.add(segment)
                }
                override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                    drops1.add(reason)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/rfc-collide.m3u8?p=x+y&q=y+z"))
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/x%20y+z.ts"))
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/x+y%20z.ts"))
        assertEquals(2, emitted1.size)
        assertEquals("$baseUrl/x%20y+z.ts", emitted1[0].url)
        assertEquals(42L, emitted1[0].sequenceNumber)
        assertEquals("$baseUrl/x+y%20z.ts", emitted1[1].url)
        assertEquals(43L, emitted1[1].sequenceNumber)
        assertTrue(drops1.isEmpty())

        // Non-Media3 RFC player hits conflicting RFC fallback key x+y+z.ts -> MUST emit explicit conflict drop!
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/x+y+z.ts"))
        assertEquals(2, emitted1.size)
        assertEquals(1, drops1.size)
        assertEquals(HlsStreamTapHub.DEFINE_ALIAS_COLLISION_DROP_REASON, drops1.single())

        // Primary-vs-Primary Media3 collision: requesting a%20b.ts MUST emit explicit conflict drop!
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(factory, hub2, sourceGeneration = 1L)
        val emitted2 = ArrayList<HlsTappedSegment>()
        val drops2 = ArrayList<String>()
        hub2.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted2.add(segment)
                }
                override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                    drops2.add(reason)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/m3-collide.m3u8?clip=a+b"))
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/a%20b.ts"))
        assertTrue("Primary colliding segment MUST NOT emit", emitted2.isEmpty())
        assertEquals(1, drops2.size)
        assertEquals(HlsStreamTapHub.DEFINE_ALIAS_COLLISION_DROP_REASON, drops2.single())

        // 3. Init alias collision controls (Primary-vs-Primary AND RFC fallback collision):
        val initCollisionPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:42
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="{${'$'}clip}.mp4"
            #EXTINF:2.0,
            seg42.m4s
            #EXT-X-DISCONTINUITY
            #EXT-X-MAP:URI="a%20b.mp4"
            #EXTINF:2.0,
            seg43.m4s
        """.trimIndent()
        val initRfcCollisionPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:42
            #EXT-X-DEFINE:QUERYPARAM="p"
            #EXT-X-DEFINE:QUERYPARAM="q"
            #EXT-X-MAP:URI="{${'$'}p}+z.mp4"
            #EXTINF:2.0,
            seg42.m4s
            #EXT-X-DISCONTINUITY
            #EXT-X-MAP:URI="x+{${'$'}q}.mp4"
            #EXTINF:2.0,
            seg43.m4s
        """.trimIndent()
        val initResources = mapOf(
            "$baseUrl/init-m3-collide.m3u8?clip=a+b" to initCollisionPlaylist.toByteArray(),
            "$baseUrl/a%20b.mp4" to "COLLIDING_INIT".toByteArray(),
            "$baseUrl/seg42.m4s" to "SEG42".toByteArray(),
            "$baseUrl/init-rfc-collide.m3u8?p=x+y&q=y+z" to initRfcCollisionPlaylist.toByteArray(),
            "$baseUrl/x+y+z.mp4" to "COLLIDING_RFC_INIT".toByteArray()
        )
        val initFactory = DataSource.Factory {
            object : DataSource, ResolvedUrlProvider {
                private var url: String = ""
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String get() = url
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    url = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    data = initResources[url] ?: throw IOException("404: $url")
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
        val tee3 = TeeingHlsDataSource.Factory(initFactory, hub3, sourceGeneration = 1L)
        val emitted3 = ArrayList<HlsTappedSegment>()
        val drops3 = ArrayList<String>()
        hub3.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted3.add(segment)
                }
                override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                    drops3.add(reason)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(tee3.createDataSource(), buildTestDataSpec("$baseUrl/init-m3-collide.m3u8?clip=a+b"))
        readFully(tee3.createDataSource(), buildTestDataSpec("$baseUrl/a%20b.mp4"))
        readFully(tee3.createDataSource(), buildTestDataSpec("$baseUrl/seg42.m4s"))
        assertTrue("Segment under colliding Primary init MUST NOT emit", emitted3.isEmpty())
        assertTrue(
            "Primary init collision MUST emit DEFINE_INIT_ALIAS_COLLISION_DROP_REASON",
            drops3.any { it == HlsStreamTapHub.DEFINE_INIT_ALIAS_COLLISION_DROP_REASON }
        )

        val hub4 = HlsStreamTapHub()
        val tee4 = TeeingHlsDataSource.Factory(initFactory, hub4, sourceGeneration = 1L)
        val drops4 = ArrayList<String>()
        hub4.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                    drops4.add(reason)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(tee4.createDataSource(), buildTestDataSpec("$baseUrl/init-rfc-collide.m3u8?p=x+y&q=y+z"))
        readFully(tee4.createDataSource(), buildTestDataSpec("$baseUrl/x+y+z.mp4"))
        assertEquals(1, drops4.size)
        assertEquals(HlsStreamTapHub.DEFINE_INIT_ALIAS_COLLISION_DROP_REASON, drops4.single())
    }

    @Test
    fun `Round20 Finding1_7 P1-1 Hub separates Media3 vs RFC GROUP-ID and flags Variant A demuxed before external audio arrives`() {
        val baseUrl = "https://cdn-r20-p11-hub.example.com/live"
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
            "$baseUrl/master.m3u8?grp=a+b" to masterText.toByteArray(),
            "$baseUrl/video-a.m3u8" to videoAText.toByteArray(),
            "$baseUrl/seg-a10.ts" to "VIDEO_ONLY_A10".toByteArray(),
            "$baseUrl/video-c.m3u8" to videoCText.toByteArray(),
            "$baseUrl/seg-c20.ts" to "MUXED_C20".toByteArray()
        )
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
                    data = resources[url] ?: throw IOException("404: $url")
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

        // Case 1: Variant A (AUDIO="{$grp}" -> Media3 group "a b", external-only!) commits BEFORE ext-audio.m3u8 arrives
        val hubA = HlsStreamTapHub()
        val teeA = TeeingHlsDataSource.Factory(factory, hubA, sourceGeneration = 1L)
        val emittedA = ArrayList<HlsTappedSegment>()
        hubA.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emittedA.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(teeA.createDataSource(), buildTestDataSpec("$baseUrl/master.m3u8?grp=a+b"))
        assertFalse(
            "Master still has muxed Variant C, so incompatible audio MUST NOT flag on master load alone",
            hubA.hasIncompatibleExternalAudio
        )
        readFully(teeA.createDataSource(), buildTestDataSpec("$baseUrl/video-a.m3u8"))
        assertTrue(
            "Committing Variant A (Media3 group 'a b', external-only) MUST immediately set hasIncompatibleExternalAudio == true BEFORE ext-audio.m3u8 arrives",
            hubA.hasIncompatibleExternalAudio
        )
        readFully(teeA.createDataSource(), buildTestDataSpec("$baseUrl/seg-a10.ts"))
        assertTrue("Video-only segment of Variant A MUST NOT emit", emittedA.isEmpty())

        // Case 2 (Control): Variant C (AUDIO="a+b", muxed!) commits and emits cleanly
        val hubC = HlsStreamTapHub()
        val teeC = TeeingHlsDataSource.Factory(factory, hubC, sourceGeneration = 1L)
        val emittedC = ArrayList<HlsTappedSegment>()
        hubC.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emittedC.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(teeC.createDataSource(), buildTestDataSpec("$baseUrl/master.m3u8?grp=a+b"))
        readFully(teeC.createDataSource(), buildTestDataSpec("$baseUrl/video-c.m3u8"))
        assertFalse("Muxed Variant C MUST keep hasIncompatibleExternalAudio == false", hubC.hasIncompatibleExternalAudio)
        readFully(teeC.createDataSource(), buildTestDataSpec("$baseUrl/seg-c20.ts"))
        assertEquals(1, emittedC.size)
        assertEquals("MUXED_C20", String(flattenTappedSegment(emittedC.single())))
    }

    @Test
    fun `Round20 Finding2_6 P2-2 Hub allows full segment takeover from sole whole-segment EXT-X-PART while blocking ambiguous collisions`() {
        val baseUrl = "https://cdn-r20-p22-hub.example.com/live"
        val initialPlaylist = """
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
        val twoPartAmbiguousPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-PART:DURATION=1.0,URI="seg41.ts",INDEPENDENT=YES
            #EXT-X-PART:DURATION=1.0,URI="seg41-p1.ts"
            #EXTINF:2.0,
            seg41.ts
        """.trimIndent()
        val mismatchedDurationPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-PART:DURATION=1.0,URI="seg41.ts",INDEPENDENT=YES
            #EXTINF:2.0,
            seg41.ts
        """.trimIndent()
        val preloadHintCollisionPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-PRELOAD-HINT:TYPE=PART,URI="seg41.ts"
            #EXTINF:2.0,
            seg41.ts
        """.trimIndent()
        val differentInitMapPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-MAP:URI="initA.mp4"
            #EXT-X-PART:DURATION=2.0,URI="seg41.m4s",INDEPENDENT=YES
            #EXT-X-MAP:URI="initB.mp4"
            #EXTINF:2.0,
            seg41.m4s
        """.trimIndent()

        var activeDeltaPlaylist = initialPlaylist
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
                        "$baseUrl/live.m3u8", "$baseUrl/live.m3u8?_HLS_skip=YES" -> activeDeltaPlaylist.toByteArray()
                        "$baseUrl/two-part.m3u8" -> twoPartAmbiguousPlaylist.toByteArray()
                        "$baseUrl/mismatch-dur.m3u8" -> mismatchedDurationPlaylist.toByteArray()
                        "$baseUrl/preload-hint.m3u8" -> preloadHintCollisionPlaylist.toByteArray()
                        "$baseUrl/diff-init.m3u8" -> differentInitMapPlaylist.toByteArray()
                        "$baseUrl/seg40.ts" -> "SEG40".toByteArray()
                        "$baseUrl/seg41.ts" -> "SEG41".toByteArray()
                        "$baseUrl/seg41.m4s" -> "SEG41_M4S".toByteArray()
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

        // 1. Valid whole-segment sole part takeover in verified delta playlist -> promotes full segment (partIndex == null)
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(factory, hub1, sourceGeneration = 1L)
        val emitted1 = ArrayList<HlsTappedSegment>()
        val drops1 = ArrayList<String>()
        hub1.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted1.add(segment)
                }
                override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                    drops1.add(reason)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/live.m3u8"))
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/seg40.ts"))
        activeDeltaPlaylist = solePartTakeoverDelta
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/live.m3u8?_HLS_skip=YES"))
        val registered41 = hub1.findMediaSegment("$baseUrl/seg41.ts", "$baseUrl/seg41.ts", null)
        assertNotNull("Full segment #41 MUST remain registered after sole whole-segment part takeover", registered41)
        assertEquals(41L, registered41!!.sequenceNumber)
        assertNull("Full segment MUST win over sole part 0 (partIndex == null)", registered41.partIndex)
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/seg41.ts"))
        assertEquals(2, emitted1.size)
        assertEquals(41L, emitted1[1].sequenceNumber)
        assertNull(emitted1[1].partIndex)
        assertEquals("SEG41", String(flattenTappedSegment(emitted1[1])))
        assertTrue("Valid sole-part takeover MUST NOT emit any drop alerts", drops1.isEmpty())

        // 2. Controls: 2-part segment, mismatched duration, preload hint, and differing initMap MUST STILL collide & drop!
        val controlCases = listOf(
            "two-part.m3u8" to "$baseUrl/seg41.ts",
            "mismatch-dur.m3u8" to "$baseUrl/seg41.ts",
            "preload-hint.m3u8" to "$baseUrl/seg41.ts",
            "diff-init.m3u8" to "$baseUrl/seg41.m4s"
        )
        for ((playlistFile, segUrl) in controlCases) {
            val hubCtrl = HlsStreamTapHub()
            val teeCtrl = TeeingHlsDataSource.Factory(factory, hubCtrl, sourceGeneration = 1L)
            val emittedCtrl = ArrayList<HlsTappedSegment>()
            val dropsCtrl = ArrayList<String>()
            hubCtrl.attachListener(
                object : HlsStreamTapListener by NoopHlsTapListener {
                    override fun onMediaSegment(segment: HlsTappedSegment) {
                        emittedCtrl.add(segment)
                    }
                    override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                        dropsCtrl.add(reason)
                    }
                },
                fallbackSourceGeneration = 1L
            )
            readFully(teeCtrl.createDataSource(), buildTestDataSpec("$baseUrl/$playlistFile"))
            assertNull("Ambiguous collision in $playlistFile MUST evict $segUrl", hubCtrl.findMediaSegment(segUrl, segUrl, null))
            readFully(teeCtrl.createDataSource(), buildTestDataSpec(segUrl))
            assertTrue("Ambiguous collision in $playlistFile MUST NOT emit bytes", emittedCtrl.isEmpty())
            assertEquals("Ambiguous collision in $playlistFile MUST emit DEFINE_ALIAS_COLLISION_DROP_REASON", 1, dropsCtrl.size)
            assertEquals(HlsStreamTapHub.DEFINE_ALIAS_COLLISION_DROP_REASON, dropsCtrl.single())
        }
    }

    @Test
    fun `Round20 Finding2_6 P2-3 Hub preserves trusted delta merge history across rejected unverified delta playlist`() {
        val baseUrl = "https://cdn-r20-p23-hub.example.com/live"
        val initialTsPlaylist = """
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

        var activePlaylist = initialTsPlaylist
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
                        "$baseUrl/live.m3u8", "$baseUrl/live.m3u8?_HLS_skip=YES" -> activePlaylist.toByteArray()
                        "$baseUrl/seg40.ts" -> "SEG40".toByteArray()
                        "$baseUrl/seg41.ts" -> "SEG41".toByteArray()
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
        val emitted = ArrayList<HlsTappedSegment>()
        val drops = ArrayList<String>()
        hub.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted.add(segment)
                }
                override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                    drops.add(reason)
                }
            },
            fallbackSourceGeneration = 1L
        )

        // 1. Load & emit #40
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/live.m3u8"))
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/seg40.ts"))
        assertEquals(1, emitted.size)
        assertEquals("SEG40", String(flattenTappedSegment(emitted[0])))

        // 2. Receive unverified delta MEDIA-SEQUENCE:39, SKIPPED-SEGMENTS=2 -> rejected, trusted history preserved!
        activePlaylist = unverifiedDelta
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/live.m3u8?_HLS_skip=YES"))
        assertTrue(hub.currentScopeHasUnverifiedDeltaSkip)
        assertNull(hub.findMediaSegment("$baseUrl/seg41.ts", "$baseUrl/seg41.ts", null))
        assertEquals(1, drops.size)

        // 3. Receive valid delta MEDIA-SEQUENCE:40, SKIPPED-SEGMENTS=1, seg41.ts -> verifies against preserved #40!
        activePlaylist = validDelta
        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/live.m3u8?_HLS_skip=YES"))
        assertFalse(
            "Valid delta playlist MUST verify against preserved trusted #40 history and clear unverified flag",
            hub.currentScopeHasUnverifiedDeltaSkip
        )
        val reg41 = hub.findMediaSegment("$baseUrl/seg41.ts", "$baseUrl/seg41.ts", null)
        assertNotNull("seg41.ts MUST be unblocked and registered after valid delta verifies", reg41)
        assertEquals(41L, reg41!!.sequenceNumber)

        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/seg41.ts"))
        assertEquals(2, emitted.size)
        assertEquals(41L, emitted[1].sequenceNumber)
        assertEquals("SEG41", String(flattenTappedSegment(emitted[1])))
        assertEquals("No additional drop alert should occur when valid delta verifies and seg41.ts loads", 1, drops.size)

        // 4. fMP4 control: preserved trusted #40 initMap is cleanly inherited by valid delta after a rejected unverified delta
        val fmp4InitPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-MAP:URI="init40.mp4"
            #EXTINF:2.0,
            seg40.m4s
        """.trimIndent()
        val fmp4UnverifiedDelta = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:39
            #EXT-X-SKIP:SKIPPED-SEGMENTS=2
            #EXTINF:2.0,
            seg41.m4s
        """.trimIndent()
        val fmp4ValidDelta = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-SKIP:SKIPPED-SEGMENTS=1
            #EXTINF:2.0,
            seg41.m4s
        """.trimIndent()
        var activeFmp4Playlist = fmp4InitPlaylist
        val fmp4Factory = DataSource.Factory {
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
                        "$baseUrl/fmp4.m3u8", "$baseUrl/fmp4.m3u8?_HLS_skip=YES" -> activeFmp4Playlist.toByteArray()
                        "$baseUrl/init40.mp4" -> "INIT40".toByteArray()
                        "$baseUrl/seg40.m4s" -> "SEG40_M4S".toByteArray()
                        "$baseUrl/seg41.m4s" -> "SEG41_M4S".toByteArray()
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
        val hubFmp4 = HlsStreamTapHub()
        val teeFmp4 = TeeingHlsDataSource.Factory(fmp4Factory, hubFmp4, sourceGeneration = 1L)
        val emittedFmp4 = ArrayList<HlsTappedSegment>()
        hubFmp4.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emittedFmp4.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(teeFmp4.createDataSource(), buildTestDataSpec("$baseUrl/fmp4.m3u8"))
        readFully(teeFmp4.createDataSource(), buildTestDataSpec("$baseUrl/init40.mp4"))
        readFully(teeFmp4.createDataSource(), buildTestDataSpec("$baseUrl/seg40.m4s"))
        activeFmp4Playlist = fmp4UnverifiedDelta
        readFully(teeFmp4.createDataSource(), buildTestDataSpec("$baseUrl/fmp4.m3u8?_HLS_skip=YES"))
        assertTrue(hubFmp4.currentScopeHasUnverifiedDeltaSkip)
        activeFmp4Playlist = fmp4ValidDelta
        readFully(teeFmp4.createDataSource(), buildTestDataSpec("$baseUrl/fmp4.m3u8?_HLS_skip=YES"))
        assertFalse(hubFmp4.currentScopeHasUnverifiedDeltaSkip)
        readFully(teeFmp4.createDataSource(), buildTestDataSpec("$baseUrl/seg41.m4s"))
        assertEquals(2, emittedFmp4.size)
        assertEquals("$baseUrl/init40.mp4", emittedFmp4[1].initMapUrl)
        assertEquals("SEG41_M4S", String(flattenTappedSegment(emittedFmp4[1])))
    }

    @Test
    fun `Round20 Finding2_6 P2-4 Hub unified precedence prevents Secondary RFC init or media conflict from vetoing exact Primary Media3 entry`() {
        val baseUrl = "https://cdn-r20-p24-hub.example.com/live"

        // 1. Exact Codex repro: Secondary RFC init collision on x+y+z.mp4 vs exact Primary Media3 media Seg #43 = x+y+z.mp4
        val rfcInitVsPrimaryMediaPlaylist = """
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

        // 2. Symmetric reverse: Secondary RFC media collision on x+y+z.mp4 vs exact Primary Media3 init = x+y+z.mp4
        val rfcMediaVsPrimaryInitPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-DEFINE:QUERYPARAM="p"
            #EXT-X-DEFINE:QUERYPARAM="q"
            #EXT-X-MAP:URI="x+y+z.mp4"
            #EXTINF:2.0,
            {${'$'}p}+z.mp4
            #EXTINF:2.0,
            x+{${'$'}q}.mp4
        """.trimIndent()

        // 3. Control: True Primary-vs-Primary init collision on a%20b.mp4 MUST STILL veto even if a literal media shares a%20b.mp4
        val primaryInitCollisionPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="{${'$'}clip}.mp4"
            #EXTINF:2.0,
            seg41.m4s
            #EXT-X-MAP:URI="a%20b.mp4"
            #EXTINF:2.0,
            seg42.m4s
            #EXTINF:2.0,
            a%20b.mp4
        """.trimIndent()

        val resources = mapOf(
            "$baseUrl/media.m3u8?p=x+y&q=y+z" to rfcInitVsPrimaryMediaPlaylist.toByteArray(),
            "$baseUrl/x+y%20z.mp4" to "INIT2".toByteArray(),
            "$baseUrl/x+y+z.mp4" to "LITERAL_XYZ".toByteArray(),
            "$baseUrl/reverse.m3u8?p=x+y&q=y+z" to rfcMediaVsPrimaryInitPlaylist.toByteArray(),
            "$baseUrl/x%20y+z.mp4" to "SEG41_M3".toByteArray(),
            "$baseUrl/primary-init-collide.m3u8?clip=a+b" to primaryInitCollisionPlaylist.toByteArray(),
            "$baseUrl/a%20b.mp4" to "PRIMARY_COLLIDE".toByteArray()
        )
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
                    data = resources[url] ?: throw IOException("404: $url")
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

        // Case 1: Secondary RFC init conflict MUST NOT veto exact Primary Media3 media Seg #43 (x+y+z.mp4)
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(factory, hub1, sourceGeneration = 1L)
        val emitted1 = ArrayList<HlsTappedSegment>()
        val inits1 = ArrayList<String>()
        val drops1 = ArrayList<String>()
        hub1.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onInitSegment(
                    sourceGeneration: Long,
                    cacheKey: String,
                    url: String,
                    byteRange: HlsTapByteRange?,
                    bytes: ByteArray,
                    sourceScopeRevision: Long,
                    initCommitVersion: Long
                ) {
                    inits1.add(url)
                }
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted1.add(segment)
                }
                override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                    drops1.add(reason)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/media.m3u8?p=x+y&q=y+z"))
        assertNull(
            "Secondary RFC init collision MUST NOT report conflict for exact Primary Media3 media segment x+y+z.mp4",
            hub1.findInitConflictDropReason("$baseUrl/x+y+z.mp4", "$baseUrl/x+y+z.mp4", null)
        )
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/x+y%20z.mp4"))
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/x+y+z.mp4"))
        assertEquals(listOf("$baseUrl/x+y%20z.mp4"), inits1)
        assertEquals(1, emitted1.size)
        assertEquals(43L, emitted1.single().sequenceNumber)
        assertEquals("$baseUrl/x+y%20z.mp4", emitted1.single().initMapUrl)
        assertEquals("LITERAL_XYZ", String(flattenTappedSegment(emitted1.single())))
        assertTrue("Exact Primary Media3 Seg #43 MUST tee with ZERO conflict alerts", drops1.isEmpty())

        // Case 2 (Symmetric reverse): Secondary RFC media conflict MUST NOT veto exact Primary Media3 init x+y+z.mp4
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(factory, hub2, sourceGeneration = 1L)
        val inits2 = ArrayList<String>()
        val emitted2 = ArrayList<HlsTappedSegment>()
        val drops2 = ArrayList<String>()
        hub2.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onInitSegment(
                    sourceGeneration: Long,
                    cacheKey: String,
                    url: String,
                    byteRange: HlsTapByteRange?,
                    bytes: ByteArray,
                    sourceScopeRevision: Long,
                    initCommitVersion: Long
                ) {
                    inits2.add(url)
                }
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted2.add(segment)
                }
                override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                    drops2.add(reason)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/reverse.m3u8?p=x+y&q=y+z"))
        assertNull(
            "Secondary RFC media collision MUST NOT report conflict for exact Primary Media3 init x+y+z.mp4",
            hub2.findBlockedOrConflictMediaReason("$baseUrl/x+y+z.mp4", "$baseUrl/x+y+z.mp4", null)
        )
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/x+y+z.mp4"))
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/x%20y+z.mp4"))
        assertEquals(listOf("$baseUrl/x+y+z.mp4"), inits2)
        assertEquals(1, emitted2.size)
        assertEquals(41L, emitted2.single().sequenceNumber)
        assertTrue("Exact Primary Media3 init MUST load with ZERO conflict alerts", drops2.isEmpty())

        // Case 3 (Control): True Primary-vs-Primary init conflict STILL drops cleanly!
        val hub3 = HlsStreamTapHub()
        val tee3 = TeeingHlsDataSource.Factory(factory, hub3, sourceGeneration = 1L)
        val emitted3 = ArrayList<HlsTappedSegment>()
        val drops3 = ArrayList<String>()
        hub3.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted3.add(segment)
                }
                override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                    drops3.add(reason)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(tee3.createDataSource(), buildTestDataSpec("$baseUrl/primary-init-collide.m3u8?clip=a+b"))
        readFully(tee3.createDataSource(), buildTestDataSpec("$baseUrl/a%20b.mp4"))
        assertTrue("True Primary-vs-Primary init collision MUST NOT emit bytes", emitted3.isEmpty())
        assertEquals(1, drops3.size)
        assertEquals(HlsStreamTapHub.DEFINE_INIT_ALIAS_COLLISION_DROP_REASON, drops3.single())
    }

    @Test
    fun `Round21 Finding1_7 P1-1 HlsStreamTapHub keeps quoted trailing-space AUDIO groups distinct for literal and queryparam masters`() {
        val baseUrl = "https://cdn-r21-p11-hub.example.com/live"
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
        val mediaPlaylist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:10
            #EXTINF:2.0,
            seg10.ts
        """.trimIndent()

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
                        "$baseUrl/master-literal.m3u8" -> literalMaster.toByteArray()
                        "$baseUrl/master-qp.m3u8?grp=a+" -> queryParamMaster.toByteArray()
                        "$baseUrl/video-a.m3u8", "$baseUrl/video-c.m3u8" -> mediaPlaylist.toByteArray()
                        "$baseUrl/seg10.ts" -> "SEG10".toByteArray()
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

        // Repro A: literal AUDIO="voice " flags incompatible immediately BEFORE any external audio arrives; AUDIO="voice" stays muxed
        val hubA1 = HlsStreamTapHub()
        val teeA1 = TeeingHlsDataSource.Factory(factory, hubA1, sourceGeneration = 1L)
        val emittedA1 = ArrayList<HlsTappedSegment>()
        hubA1.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emittedA1.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(teeA1.createDataSource(), buildTestDataSpec("$baseUrl/master-literal.m3u8"))
        assertFalse(hubA1.hasIncompatibleExternalAudio)
        readFully(teeA1.createDataSource(), buildTestDataSpec("$baseUrl/video-a.m3u8"))
        assertTrue("Variant A (AUDIO=\"voice \") MUST set hasIncompatibleExternalAudio == true immediately", hubA1.hasIncompatibleExternalAudio)
        readFully(teeA1.createDataSource(), buildTestDataSpec("$baseUrl/seg10.ts"))
        assertTrue("ZERO video-only bytes may be emitted for AUDIO=\"voice \"", emittedA1.isEmpty())

        val hubA2 = HlsStreamTapHub()
        val teeA2 = TeeingHlsDataSource.Factory(factory, hubA2, sourceGeneration = 1L)
        val emittedA2 = ArrayList<HlsTappedSegment>()
        hubA2.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emittedA2.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(teeA2.createDataSource(), buildTestDataSpec("$baseUrl/master-literal.m3u8"))
        readFully(teeA2.createDataSource(), buildTestDataSpec("$baseUrl/video-c.m3u8"))
        assertFalse("Variant C (AUDIO=\"voice\") MUST stay muxed", hubA2.hasIncompatibleExternalAudio)
        readFully(teeA2.createDataSource(), buildTestDataSpec("$baseUrl/seg10.ts"))
        assertEquals(1, emittedA2.size)

        // Repro B: ?grp=a+ expanding AUDIO="{$grp}" -> "a " under Media3 vs AUDIO="a" (muxed)
        val hubB1 = HlsStreamTapHub()
        val teeB1 = TeeingHlsDataSource.Factory(factory, hubB1, sourceGeneration = 1L)
        val emittedB1 = ArrayList<HlsTappedSegment>()
        hubB1.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emittedB1.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(teeB1.createDataSource(), buildTestDataSpec("$baseUrl/master-qp.m3u8?grp=a+"))
        assertFalse(hubB1.hasIncompatibleExternalAudio)
        readFully(teeB1.createDataSource(), buildTestDataSpec("$baseUrl/video-a.m3u8"))
        assertTrue("Variant A (Media3 AUDIO=\"a \") MUST set hasIncompatibleExternalAudio == true immediately", hubB1.hasIncompatibleExternalAudio)
        readFully(teeB1.createDataSource(), buildTestDataSpec("$baseUrl/seg10.ts"))
        assertTrue("ZERO video-only bytes may be emitted for Media3 AUDIO=\"a \"", emittedB1.isEmpty())

        val hubB2 = HlsStreamTapHub()
        val teeB2 = TeeingHlsDataSource.Factory(factory, hubB2, sourceGeneration = 1L)
        val emittedB2 = ArrayList<HlsTappedSegment>()
        hubB2.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emittedB2.add(segment)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(teeB2.createDataSource(), buildTestDataSpec("$baseUrl/master-qp.m3u8?grp=a+"))
        readFully(teeB2.createDataSource(), buildTestDataSpec("$baseUrl/video-c.m3u8"))
        assertFalse("Variant C (AUDIO=\"a\") MUST stay muxed", hubB2.hasIncompatibleExternalAudio)
        readFully(teeB2.createDataSource(), buildTestDataSpec("$baseUrl/seg10.ts"))
        assertEquals(1, emittedB2.size)
    }

    @Test
    fun `Round21 Finding1_2_6 P2-3 Primary media conflict overrides same-key init at open AND at in-flight EOF`() {
        val baseUrl = "https://cdn-r21-p23-hub.example.com/live"
        val cleanPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="a%20b.mp4"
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
        val cleanMediaBeforeInitConflict = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="init0.mp4"
            #EXTINF:2.0,
            a%20b.mp4
        """.trimIndent()
        val primaryInitConflictPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="{${'$'}clip}.mp4"
            #EXTINF:2.0,
            seg41.m4s
            #EXT-X-MAP:URI="a%20b.mp4"
            #EXTINF:2.0,
            seg42.m4s
        """.trimIndent()

        var activePlaylist = cleanPlaylist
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
                        "$baseUrl/media.m3u8?clip=a+b" -> activePlaylist.toByteArray()
                        "$baseUrl/init0.mp4" -> "INIT0".toByteArray()
                        "$baseUrl/seg40.m4s" -> "SEG40".toByteArray()
                        "$baseUrl/a%20b.mp4" -> "AMBIGUOUS".toByteArray()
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

        // Case 1: At open() — collidingPlaylist sets BOTH registeredInitSegments[a%20b.mp4] AND conflictingPrimaryMediaKeys[a%20b.mp4]
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(factory, hub1, sourceGeneration = 1L)
        val inits1 = ArrayList<String>()
        val emitted1 = ArrayList<HlsTappedSegment>()
        val drops1 = ArrayList<String>()
        hub1.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onInitSegment(sourceGeneration: Long, cacheKey: String, url: String, byteRange: HlsTapByteRange?, bytes: ByteArray, sourceScopeRevision: Long, initCommitVersion: Long) {
                    inits1.add(url)
                }
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted1.add(segment)
                }
                override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                    drops1.add(reason)
                }
            },
            fallbackSourceGeneration = 1L
        )
        activePlaylist = collidingPlaylist
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/media.m3u8?clip=a+b"))
        assertEquals(
            HlsStreamTapHub.DEFINE_ALIAS_COLLISION_DROP_REASON,
            hub1.findPrimaryAliasConflictDropReason("$baseUrl/a%20b.mp4", "$baseUrl/a%20b.mp4", null)
        )
        assertNull(
            "findInitSegment MUST return null when same key has Tier-1 Primary media conflict",
            hub1.findInitSegment("$baseUrl/a%20b.mp4", "$baseUrl/a%20b.mp4", null)
        )
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/a%20b.mp4"))
        assertTrue("Primary media conflict MUST NOT be swallowed as init", inits1.isEmpty())
        assertTrue("Primary media conflict MUST NOT emit media", emitted1.isEmpty())
        assertEquals(listOf(HlsStreamTapHub.DEFINE_ALIAS_COLLISION_DROP_REASON), drops1)

        // Case 2: At in-flight init EOF — open a%20b.mp4 while clean init, refresh creates Primary media conflict, then finish read
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(factory, hub2, sourceGeneration = 1L)
        val inits2 = ArrayList<String>()
        val drops2 = ArrayList<String>()
        hub2.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onInitSegment(sourceGeneration: Long, cacheKey: String, url: String, byteRange: HlsTapByteRange?, bytes: ByteArray, sourceScopeRevision: Long, initCommitVersion: Long) {
                    inits2.add(url)
                }
                override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                    drops2.add(reason)
                }
            },
            fallbackSourceGeneration = 1L
        )
        activePlaylist = cleanPlaylist
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/media.m3u8?clip=a+b"))
        val inFlightInitDs = tee2.createDataSource()
        inFlightInitDs.open(buildTestDataSpec("$baseUrl/a%20b.mp4"))
        // Refresh same-scope playlist BEFORE EOF -> creates conflictingPrimaryMediaKeys[a%20b.mp4]
        activePlaylist = collidingPlaylist
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/media.m3u8?clip=a+b"))
        val buf = ByteArray(1024)
        while (inFlightInitDs.read(buf, 0, buf.size) != C.RESULT_END_OF_INPUT) {
            // drain to EOF
        }
        inFlightInitDs.close()
        assertTrue("In-flight init EOF MUST be blocked by newly introduced Primary media conflict", inits2.isEmpty())
        assertEquals(listOf(HlsStreamTapHub.DEFINE_ALIAS_COLLISION_DROP_REASON), drops2)

        // Case 3: At in-flight media EOF — open a%20b.mp4 while clean media, refresh creates Primary init conflict, then finish read
        val hub3 = HlsStreamTapHub()
        val tee3 = TeeingHlsDataSource.Factory(factory, hub3, sourceGeneration = 1L)
        val emitted3 = ArrayList<HlsTappedSegment>()
        val drops3 = ArrayList<String>()
        hub3.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted3.add(segment)
                }
                override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                    drops3.add(reason)
                }
            },
            fallbackSourceGeneration = 1L
        )
        activePlaylist = cleanMediaBeforeInitConflict
        readFully(tee3.createDataSource(), buildTestDataSpec("$baseUrl/media.m3u8?clip=a+b"))
        val inFlightMediaDs = tee3.createDataSource()
        inFlightMediaDs.open(buildTestDataSpec("$baseUrl/a%20b.mp4"))
        activePlaylist = primaryInitConflictPlaylist
        readFully(tee3.createDataSource(), buildTestDataSpec("$baseUrl/media.m3u8?clip=a+b"))
        while (inFlightMediaDs.read(buf, 0, buf.size) != C.RESULT_END_OF_INPUT) {
            // drain to EOF
        }
        inFlightMediaDs.close()
        assertTrue("In-flight media EOF MUST be blocked by newly introduced Primary init conflict", emitted3.isEmpty())
        assertEquals(listOf(HlsStreamTapHub.DEFINE_INIT_ALIAS_COLLISION_DROP_REASON), drops3)
    }

    @Test
    fun `Round21 Finding1_2_6 P2-4 rejected unverified delta preserves trusted fMP4 format and delays format when no trusted history exists`() {
        val baseUrl = "https://cdn-r21-p24-hub.example.com/live"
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
                private var url: String = ""
                private var data: ByteArray = ByteArray(0)
                private var pos: Int = 0
                override val resolvedUrl: String get() = url
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun open(dataSpec: DataSpec): Long {
                    url = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                    data = when (url) {
                        "$baseUrl/fmp4.m3u8", "$baseUrl/fmp4.m3u8?_HLS_skip=YES" -> activePlaylist.toByteArray()
                        "$baseUrl/init.mp4" -> "INIT".toByteArray()
                        "$baseUrl/seg41.m4s" -> "SEG41".toByteArray()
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

        // Case 1: Trusted fMP4 playlist -> rejected unverified delta (omitting #EXT-X-MAP) MUST preserve usesFmp4InitMap == true & initMapBytes!
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(factory, hub1, sourceGeneration = 1L)
        activePlaylist = verifiedFmp4
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/fmp4.m3u8"))
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/init.mp4"))
        assertTrue(hub1.playlistKnown)
        assertTrue(hub1.usesFmp4InitMap)

        activePlaylist = rejectedUnverifiedDelta
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/fmp4.m3u8?_HLS_skip=YES"))
        assertTrue(hub1.currentScopeHasUnverifiedDeltaSkip)
        assertTrue("playlistKnown MUST stay true when scope already had trusted playlist", hub1.playlistKnown)
        assertTrue("usesFmp4InitMap MUST be preserved across rejected unverified delta", hub1.usesFmp4InitMap)
        val boot1 = hub1.snapshotBootstrap(1L)
        assertTrue(boot1.playlistKnown)
        assertTrue(boot1.usesFmp4InitMap)
        assertEquals("INIT", boot1.initMapBytes?.toString(Charsets.UTF_8))

        // Case 2 (Control): First playlist in scope is rejected unverified delta (NO prior trusted history!)
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(factory, hub2, sourceGeneration = 1L)
        val formatEvents = ArrayList<Boolean>()
        val scopeChanges = ArrayList<String>()
        val drops2 = ArrayList<String>()
        hub2.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onSourceScopeChanged(sourceGeneration: Long, sourceScopeKey: String, sourceScopeRevision: Long) {
                    scopeChanges.add(sourceScopeKey)
                }
                override fun onPlaylistFormatResolved(
                    sourceGeneration: Long,
                    usesFmp4InitMap: Boolean,
                    hasIncompatibleExternalAudio: Boolean,
                    sourceScopeRevision: Long
                ) {
                    formatEvents.add(usesFmp4InitMap)
                }
                override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                    drops2.add(reason)
                }
            },
            fallbackSourceGeneration = 1L
        )
        activePlaylist = rejectedUnverifiedDelta
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/fmp4.m3u8?_HLS_skip=YES"))
        assertFalse("playlistKnown MUST remain false when first playlist in scope is rejected unverified delta", hub2.playlistKnown)
        assertFalse(hub2.usesFmp4InitMap)
        assertTrue("onPlaylistFormatResolved MUST NOT fire with unverified format", formatEvents.isEmpty())
        assertEquals(1, scopeChanges.size)
        assertEquals(listOf(HlsStreamTapHub.UNVERIFIED_DELTA_SKIP_DROP_REASON), drops2)
        val boot2 = hub2.snapshotBootstrap(1L)
        assertFalse(boot2.playlistKnown)
        assertFalse(boot2.usesFmp4InitMap)

        // When valid fMP4 playlist finally arrives, playlistKnown & usesFmp4InitMap resolve cleanly to true
        activePlaylist = verifiedFmp4
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/fmp4.m3u8"))
        assertTrue(hub2.playlistKnown)
        assertTrue(hub2.usesFmp4InitMap)
        assertEquals(listOf(true), formatEvents)

        // And valid delta right after still verifies cleanly
        activePlaylist = validDelta
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/fmp4.m3u8?_HLS_skip=YES"))
        assertFalse(hub2.currentScopeHasUnverifiedDeltaSkip)
        assertTrue(hub2.usesFmp4InitMap)
    }

    @Test
    fun `Round22 Finding1_2_6 P2-2 rejected unverified delta with EXT-X-MAP never sets fMP4 format for new scope or trusted MPEG-TS history`() {
        val baseUrl = "https://cdn-r22-p22-hub.example.com/live"
        val validTsPlaylist1 = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXTINF:2.0,
            seg40.ts
        """.trimIndent()
        val rejectedUnverifiedDeltaWithInitMap = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:39
            #EXT-X-SKIP:SKIPPED-SEGMENTS=2
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:2.0,
            seg41.m4s
        """.trimIndent()
        val validTsPlaylist2 = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXTINF:2.0,
            seg41.ts
        """.trimIndent()

        var activePlaylist = rejectedUnverifiedDeltaWithInitMap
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
                        "$baseUrl/live.m3u8", "$baseUrl/live.m3u8?_HLS_skip=YES" -> activePlaylist.toByteArray()
                        "$baseUrl/seg40.ts" -> "SEG40".toByteArray()
                        "$baseUrl/seg41.ts" -> "SEG41".toByteArray()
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

        // Case A (New scope with NO trusted history): rejected unverified delta WITH #EXT-X-MAP MUST keep playlistKnown=false & usesFmp4InitMap=false
        val hubA = HlsStreamTapHub()
        val teeA = TeeingHlsDataSource.Factory(factory, hubA, sourceGeneration = 1L)
        val formatEventsA = ArrayList<Boolean>()
        hubA.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onPlaylistFormatResolved(
                    sourceGeneration: Long,
                    usesFmp4InitMap: Boolean,
                    hasIncompatibleExternalAudio: Boolean,
                    sourceScopeRevision: Long
                ) {
                    formatEventsA.add(usesFmp4InitMap)
                }
            },
            fallbackSourceGeneration = 1L
        )
        activePlaylist = rejectedUnverifiedDeltaWithInitMap
        readFully(teeA.createDataSource(), buildTestDataSpec("$baseUrl/live.m3u8?_HLS_skip=YES"))
        assertFalse("New scope rejected unverified delta MUST keep playlistKnown == false", hubA.playlistKnown)
        assertFalse("New scope rejected unverified delta WITH #EXT-X-MAP MUST keep usesFmp4InitMap == false", hubA.usesFmp4InitMap)
        assertTrue("onPlaylistFormatResolved MUST NOT fire for unverified delta", formatEventsA.isEmpty())
        val bootA = hubA.snapshotBootstrap(1L)
        assertFalse(bootA.playlistKnown)
        assertFalse(bootA.usesFmp4InitMap)
        assertNull(bootA.initMapBytes)

        // When valid MPEG-TS playlist arrives next, resolves cleanly to TS (false)
        activePlaylist = validTsPlaylist2
        readFully(teeA.createDataSource(), buildTestDataSpec("$baseUrl/live.m3u8"))
        assertTrue(hubA.playlistKnown)
        assertFalse(hubA.usesFmp4InitMap)
        assertEquals(listOf(false), formatEventsA)

        // Case B (Existing trusted MPEG-TS history): rejected unverified delta WITH #EXT-X-MAP MUST NOT flip trusted TS -> fMP4!
        val hubB = HlsStreamTapHub()
        val teeB = TeeingHlsDataSource.Factory(factory, hubB, sourceGeneration = 1L)
        val formatEventsB = ArrayList<Boolean>()
        hubB.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onPlaylistFormatResolved(
                    sourceGeneration: Long,
                    usesFmp4InitMap: Boolean,
                    hasIncompatibleExternalAudio: Boolean,
                    sourceScopeRevision: Long
                ) {
                    formatEventsB.add(usesFmp4InitMap)
                }
            },
            fallbackSourceGeneration = 1L
        )
        activePlaylist = validTsPlaylist1
        readFully(teeB.createDataSource(), buildTestDataSpec("$baseUrl/live.m3u8"))
        assertTrue(hubB.playlistKnown)
        assertFalse(hubB.usesFmp4InitMap)

        activePlaylist = rejectedUnverifiedDeltaWithInitMap
        readFully(teeB.createDataSource(), buildTestDataSpec("$baseUrl/live.m3u8?_HLS_skip=YES"))
        assertTrue(hubB.currentScopeHasUnverifiedDeltaSkip)
        assertTrue("Trusted MPEG-TS history MUST keep playlistKnown == true", hubB.playlistKnown)
        assertFalse("Rejected unverified delta WITH #EXT-X-MAP MUST NOT flip trusted MPEG-TS usesFmp4InitMap to true", hubB.usesFmp4InitMap)
        val bootB = hubB.snapshotBootstrap(1L)
        assertTrue(bootB.playlistKnown)
        assertFalse(bootB.usesFmp4InitMap)
        assertNull(bootB.initMapBytes)
        assertEquals(listOf(false, false), formatEventsB)
    }

    @Test
    fun `Round22 Finding1_2_6 P2-4 same-key Primary init and Primary media flag role ambiguity at open and EOF while distinct byte ranges succeed`() {
        val baseUrl = "https://cdn-r22-p24-hub.example.com/live"
        // Exact Codex repro: 1 Primary init (a%20b.mp4) + 1 Primary media ({$clip}.mp4 -> Media3 URL a%20b.mp4), both rangeless
        val singleRoleAmbiguityPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="a%20b.mp4"
            #EXTINF:2.0,
            {${'$'}clip}.mp4
        """.trimIndent()
        val cleanInitPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="a%20b.mp4"
            #EXTINF:2.0,
            seg40.m4s
        """.trimIndent()
        val refreshMediaOnPriorInitPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="init2.mp4"
            #EXTINF:2.0,
            {${'$'}clip}.mp4
        """.trimIndent()
        val cleanMediaPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="init0.mp4"
            #EXTINF:2.0,
            a%20b.mp4
        """.trimIndent()
        val refreshInitOnPriorMediaPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="a%20b.mp4"
            #EXTINF:2.0,
            seg41.m4s
        """.trimIndent()
        // Control: same URI stream.mp4 with DISTINCT byte ranges (720@0 vs 1000@720) MUST NOT collide!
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

        val streamBytes = ByteArray(1720) { idx -> if (idx < 720) 'I'.code.toByte() else 'M'.code.toByte() }
        var activePlaylist = singleRoleAmbiguityPlaylist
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
                    val full = when (url) {
                        "$baseUrl/media.m3u8?clip=a+b" -> activePlaylist.toByteArray()
                        "$baseUrl/byterange.m3u8" -> distinctByteRangePlaylist.toByteArray()
                        "$baseUrl/a%20b.mp4" -> "AMBIGUOUS_PAYLOAD".toByteArray()
                        "$baseUrl/stream.mp4" -> streamBytes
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

        // Case 1 (Exact Codex repro at open()): same-playlist rangeless init a%20b.mp4 + media {$clip}.mp4
        val hub1 = HlsStreamTapHub()
        val tee1 = TeeingHlsDataSource.Factory(factory, hub1, sourceGeneration = 1L)
        val inits1 = ArrayList<String>()
        val emitted1 = ArrayList<HlsTappedSegment>()
        val drops1 = ArrayList<String>()
        hub1.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onInitSegment(sourceGeneration: Long, cacheKey: String, url: String, byteRange: HlsTapByteRange?, bytes: ByteArray, sourceScopeRevision: Long, initCommitVersion: Long) {
                    inits1.add(url)
                }
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted1.add(segment)
                }
                override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                    drops1.add(reason)
                }
            },
            fallbackSourceGeneration = 1L
        )
        activePlaylist = singleRoleAmbiguityPlaylist
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/media.m3u8?clip=a+b"))
        val peek1 = hub1.peekRegisteredResource("$baseUrl/a%20b.mp4", null)
        assertNull(peek1.initSegment)
        assertNull(peek1.mediaSegment)
        assertEquals(HlsStreamTapHub.DEFINE_ROLE_AMBIGUITY_DROP_REASON, peek1.conflictDropReason)
        assertNull(hub1.findInitSegment("$baseUrl/a%20b.mp4", "$baseUrl/a%20b.mp4", null))
        assertNull(hub1.findMediaSegment("$baseUrl/a%20b.mp4", "$baseUrl/a%20b.mp4", null))
        readFully(tee1.createDataSource(), buildTestDataSpec("$baseUrl/a%20b.mp4"))
        assertTrue("Role-ambiguous a%20b.mp4 MUST NOT be swallowed as init", inits1.isEmpty())
        assertTrue("Role-ambiguous a%20b.mp4 MUST NOT emit media", emitted1.isEmpty())
        assertEquals(listOf(HlsStreamTapHub.DEFINE_ROLE_AMBIGUITY_DROP_REASON), drops1)

        // Case 2 (Cross-refresh in-flight init EOF): Refresh 1 registers init a%20b.mp4 -> open in-flight -> Refresh 2 registers media {$clip}.mp4 (a%20b.mp4) -> EOF drops!
        val hub2 = HlsStreamTapHub()
        val tee2 = TeeingHlsDataSource.Factory(factory, hub2, sourceGeneration = 1L)
        val inits2 = ArrayList<String>()
        val drops2 = ArrayList<String>()
        hub2.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onInitSegment(sourceGeneration: Long, cacheKey: String, url: String, byteRange: HlsTapByteRange?, bytes: ByteArray, sourceScopeRevision: Long, initCommitVersion: Long) {
                    inits2.add(url)
                }
                override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                    drops2.add(reason)
                }
            },
            fallbackSourceGeneration = 1L
        )
        activePlaylist = cleanInitPlaylist
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/media.m3u8?clip=a+b"))
        val inFlightInitDs = tee2.createDataSource()
        inFlightInitDs.open(buildTestDataSpec("$baseUrl/a%20b.mp4"))
        activePlaylist = refreshMediaOnPriorInitPlaylist
        readFully(tee2.createDataSource(), buildTestDataSpec("$baseUrl/media.m3u8?clip=a+b"))
        val buf = ByteArray(1024)
        while (inFlightInitDs.read(buf, 0, buf.size) != C.RESULT_END_OF_INPUT) {}
        inFlightInitDs.close()
        assertTrue("Cross-refresh role ambiguity MUST reject in-flight init at EOF", inits2.isEmpty())
        assertEquals(listOf(HlsStreamTapHub.DEFINE_ROLE_AMBIGUITY_DROP_REASON), drops2)

        // Case 3 (Cross-refresh in-flight media EOF): Refresh 1 registers media a%20b.mp4 -> open in-flight -> Refresh 2 registers init a%20b.mp4 -> EOF drops!
        val hub3 = HlsStreamTapHub()
        val tee3 = TeeingHlsDataSource.Factory(factory, hub3, sourceGeneration = 1L)
        val emitted3 = ArrayList<HlsTappedSegment>()
        val drops3 = ArrayList<String>()
        hub3.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted3.add(segment)
                }
                override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                    drops3.add(reason)
                }
            },
            fallbackSourceGeneration = 1L
        )
        activePlaylist = cleanMediaPlaylist
        readFully(tee3.createDataSource(), buildTestDataSpec("$baseUrl/media.m3u8?clip=a+b"))
        val inFlightMediaDs = tee3.createDataSource()
        inFlightMediaDs.open(buildTestDataSpec("$baseUrl/a%20b.mp4"))
        activePlaylist = refreshInitOnPriorMediaPlaylist
        readFully(tee3.createDataSource(), buildTestDataSpec("$baseUrl/media.m3u8?clip=a+b"))
        while (inFlightMediaDs.read(buf, 0, buf.size) != C.RESULT_END_OF_INPUT) {}
        inFlightMediaDs.close()
        assertTrue("Cross-refresh role ambiguity MUST reject in-flight media at EOF", emitted3.isEmpty())
        assertEquals(listOf(HlsStreamTapHub.DEFINE_ROLE_AMBIGUITY_DROP_REASON), drops3)

        // Case 4 (Control): same URI stream.mp4 with DISTINCT byte ranges (720@0 init vs 1000@720 media) works 100% cleanly!
        val hub4 = HlsStreamTapHub()
        val tee4 = TeeingHlsDataSource.Factory(factory, hub4, sourceGeneration = 1L)
        val inits4 = ArrayList<ByteArray>()
        val emitted4 = ArrayList<HlsTappedSegment>()
        val drops4 = ArrayList<String>()
        hub4.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onInitSegment(sourceGeneration: Long, cacheKey: String, url: String, byteRange: HlsTapByteRange?, bytes: ByteArray, sourceScopeRevision: Long, initCommitVersion: Long) {
                    inits4.add(bytes)
                }
                override fun onMediaSegment(segment: HlsTappedSegment) {
                    emitted4.add(segment)
                }
                override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                    drops4.add(reason)
                }
            },
            fallbackSourceGeneration = 1L
        )
        readFully(tee4.createDataSource(), buildTestDataSpec("$baseUrl/byterange.m3u8"))
        readFully(tee4.createDataSource(), buildTestDataSpec("$baseUrl/stream.mp4", position = 0L, length = 720L))
        readFully(tee4.createDataSource(), buildTestDataSpec("$baseUrl/stream.mp4", position = 720L, length = 1000L))
        assertEquals(1, inits4.size)
        assertEquals(720, inits4.single().size)
        assertEquals(1, emitted4.size)
        assertEquals(50L, emitted4.single().sequenceNumber)
        assertEquals(1000, emitted4.single().totalBytes)
        assertTrue("Distinct byte ranges on same URI MUST emit ZERO drops", drops4.isEmpty())
    }

    @Test
    fun `Round23 Finding1_2_6 P2-3 clears both role conflict tables when subsequent same-scope playlist resolves key to clean single role while blocking stale in-flight requests`() {
        val baseUrl = "https://cdn-r23-p23-hub.example.com/live"
        val playlist0Init0 = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="init0.mp4"
            #EXTINF:2.0,
            seg40.m4s
        """.trimIndent()
        val playlist0InitAb = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="a%20b.mp4"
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
        // Playlist 2 (corrected media-only): init moved to init_fixed.mp4, #41 stays at a%20b.mp4
        val playlist2CleanMedia = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="init_fixed.mp4"
            #EXTINF:2.0,
            {${'$'}clip}.mp4
        """.trimIndent()
        // Playlist 2 (corrected init-only): init stays at a%20b.mp4, #41 moved to seg41.m4s
        val playlist2CleanInit = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="a%20b.mp4"
            #EXTINF:2.0,
            seg41.m4s
        """.trimIndent()
        // Pure RFC-vs-RFC role ambiguity (both init & media have distinct RFC=a+b.mp4 and Media3=a%20b.mp4):
        val rfcPureBadPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="{${'$'}clip}.mp4"
            #EXTINF:2.0,
            {${'$'}clip}.mp4
        """.trimIndent()
        val rfcPureFixedMediaPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="init_fixed.mp4"
            #EXTINF:2.0,
            {${'$'}clip}.mp4
        """.trimIndent()

        var activePlaylist = playlist0Init0
        var abBytes = "SEG41".toByteArray()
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
                        "$baseUrl/media.m3u8?clip=a+b" -> activePlaylist.toByteArray()
                        "$baseUrl/init0.mp4" -> "INIT0".toByteArray()
                        "$baseUrl/seg40.m4s" -> "SEG40".toByteArray()
                        "$baseUrl/init_fixed.mp4" -> "INIT_FIXED".toByteArray()
                        "$baseUrl/seg41.m4s" -> "SEG41".toByteArray()
                        "$baseUrl/a%20b.mp4" -> abBytes
                        "$baseUrl/a+b.mp4" -> "RFC_SEG41".toByteArray()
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

        // Case 1 (Exact Codex Round 22 repro): Playlist 0 -> bad Playlist 1 (no fetch of K) -> corrected Playlist 2 (media-only K)
        run {
            val hub = HlsStreamTapHub()
            val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
            val inits = ArrayList<String>()
            val emitted = ArrayList<HlsTappedSegment>()
            val drops = ArrayList<String>()
            hub.attachListener(
                object : HlsStreamTapListener by NoopHlsTapListener {
                    override fun onInitSegment(sourceGeneration: Long, cacheKey: String, url: String, byteRange: HlsTapByteRange?, bytes: ByteArray, sourceScopeRevision: Long, initCommitVersion: Long) {
                        inits.add(url)
                    }
                    override fun onMediaSegment(segment: HlsTappedSegment) {
                        emitted.add(segment)
                    }
                    override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                        drops.add(reason)
                    }
                },
                fallbackSourceGeneration = 1L
            )

            activePlaylist = playlist0Init0
            abBytes = "SEG41".toByteArray()
            readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/media.m3u8?clip=a+b"))
            readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/init0.mp4"))
            readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/seg40.m4s"))

            // Playlist 1 (bad): marks a%20b.mp4 in BOTH conflictingPrimaryInitKeys and conflictingPrimaryMediaKeys
            activePlaylist = playlist1Bad
            readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/media.m3u8?clip=a+b"))
            assertEquals(
                HlsStreamTapHub.DEFINE_ROLE_AMBIGUITY_DROP_REASON,
                hub.peekRegisteredResource("$baseUrl/a%20b.mp4", null).conflictDropReason
            )

            // Playlist 2 (corrected): init moved to init_fixed.mp4, #41 stays at a%20b.mp4
            activePlaylist = playlist2CleanMedia
            readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/media.m3u8?clip=a+b"))
            val peekAfterFix = hub.peekRegisteredResource("$baseUrl/a%20b.mp4", null)
            assertNull("Corrected playlist MUST clear BOTH conflict maps for a%20b.mp4", peekAfterFix.conflictDropReason)
            assertNull(peekAfterFix.initSegment)
            assertEquals(41L, peekAfterFix.mediaSegment?.sequenceNumber)

            readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/init_fixed.mp4"))
            readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/a%20b.mp4"))

            assertEquals(listOf("$baseUrl/init0.mp4", "$baseUrl/init_fixed.mp4"), inits)
            assertEquals(listOf(40L, 41L), emitted.map { it.sequenceNumber })
            assertTrue("Recovered single-role #41 MUST emit ZERO drops, got $drops", drops.isEmpty())
        }

        // Case 2 (Symmetric): bad Playlist 1 -> corrected Playlist 2 making a%20b.mp4 init-only + seg41.m4s
        run {
            val hub = HlsStreamTapHub()
            val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
            val inits = ArrayList<String>()
            val emitted = ArrayList<HlsTappedSegment>()
            val drops = ArrayList<String>()
            hub.attachListener(
                object : HlsStreamTapListener by NoopHlsTapListener {
                    override fun onInitSegment(sourceGeneration: Long, cacheKey: String, url: String, byteRange: HlsTapByteRange?, bytes: ByteArray, sourceScopeRevision: Long, initCommitVersion: Long) {
                        inits.add(url)
                    }
                    override fun onMediaSegment(segment: HlsTappedSegment) {
                        emitted.add(segment)
                    }
                    override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                        drops.add(reason)
                    }
                },
                fallbackSourceGeneration = 1L
            )

            activePlaylist = playlist0Init0
            abBytes = "INIT_AB".toByteArray()
            readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/media.m3u8?clip=a+b"))
            readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/init0.mp4"))
            readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/seg40.m4s"))

            activePlaylist = playlist1Bad
            readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/media.m3u8?clip=a+b"))

            activePlaylist = playlist2CleanInit
            readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/media.m3u8?clip=a+b"))
            val peekAfterFix = hub.peekRegisteredResource("$baseUrl/a%20b.mp4", null)
            assertNull("Corrected init-only playlist MUST clear BOTH conflict maps", peekAfterFix.conflictDropReason)
            assertNotNull("a%20b.mp4 MUST now be cleanly registered as init", peekAfterFix.initSegment)
            assertNull(peekAfterFix.mediaSegment)

            readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/a%20b.mp4"))
            readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/seg41.m4s"))

            assertEquals(listOf("$baseUrl/init0.mp4", "$baseUrl/a%20b.mp4"), inits)
            assertEquals(listOf(40L, 41L), emitted.map { it.sequenceNumber })
            assertTrue("Recovered init-only a%20b.mp4 + seg41 MUST emit ZERO drops, got $drops", drops.isEmpty())
        }

        // Case 3 (Control — stale in-flight init opened during Playlist 0 BEFORE bad Playlist 1 & corrected Playlist 2):
        // Old in-flight init from Playlist 0 MUST be rejected at EOF, while a fresh #41 request from Playlist 2 succeeds!
        run {
            val hub = HlsStreamTapHub()
            val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
            val inits = ArrayList<String>()
            val emitted = ArrayList<HlsTappedSegment>()
            val drops = ArrayList<String>()
            hub.attachListener(
                object : HlsStreamTapListener by NoopHlsTapListener {
                    override fun onInitSegment(sourceGeneration: Long, cacheKey: String, url: String, byteRange: HlsTapByteRange?, bytes: ByteArray, sourceScopeRevision: Long, initCommitVersion: Long) {
                        inits.add(url)
                    }
                    override fun onMediaSegment(segment: HlsTappedSegment) {
                        emitted.add(segment)
                    }
                    override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                        drops.add(reason)
                    }
                },
                fallbackSourceGeneration = 1L
            )

            // Playlist 0: a%20b.mp4 is a valid init -> open in-flight request!
            activePlaylist = playlist0InitAb
            abBytes = "STALE_INIT_P0".toByteArray()
            readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/media.m3u8?clip=a+b"))
            val staleInitDs = tee.createDataSource()
            staleInitDs.open(buildTestDataSpec("$baseUrl/a%20b.mp4"))

            // Playlist 1 (bad): role ambiguity on a%20b.mp4
            activePlaylist = playlist1Bad
            readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/media.m3u8?clip=a+b"))

            // Playlist 2 (corrected): init_fixed.mp4 + #41 media at a%20b.mp4
            activePlaylist = playlist2CleanMedia
            readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/media.m3u8?clip=a+b"))

            // Old in-flight init from Playlist 0 finishes at EOF -> MUST be rejected (NOT cached/emitted)!
            val buf = ByteArray(1024)
            while (staleInitDs.read(buf, 0, buf.size) != C.RESULT_END_OF_INPUT) {}
            staleInitDs.close()
            assertTrue("Stale in-flight init from Playlist 0 MUST NOT emit after Playlist 1 conflict & Playlist 2 role change", inits.isEmpty())
            assertEquals(listOf(HlsStreamTapHub.DEFINE_ROLE_AMBIGUITY_DROP_REASON), drops)

            // Now fresh requests from Playlist 2 succeed cleanly!
            abBytes = "FRESH_SEG41".toByteArray()
            readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/init_fixed.mp4"))
            readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/a%20b.mp4"))
            assertEquals(listOf("$baseUrl/init_fixed.mp4"), inits)
            assertEquals(listOf(41L), emitted.map { it.sequenceNumber })
            assertEquals(1, drops.size)
        }

        // Case 4 (Symmetric RFC fallback recovery): bad RFC role ambiguity -> corrected media-only playlist clears BOTH RFC conflict maps!
        run {
            val hub = HlsStreamTapHub()
            val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
            val emitted = ArrayList<HlsTappedSegment>()
            val drops = ArrayList<String>()
            hub.attachListener(
                object : HlsStreamTapListener by NoopHlsTapListener {
                    override fun onMediaSegment(segment: HlsTappedSegment) {
                        emitted.add(segment)
                    }
                    override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                        drops.add(reason)
                    }
                },
                fallbackSourceGeneration = 1L
            )

            activePlaylist = rfcPureBadPlaylist
            readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/media.m3u8?clip=a+b"))
            assertEquals(
                HlsStreamTapHub.DEFINE_ROLE_AMBIGUITY_DROP_REASON,
                hub.peekRegisteredResource("$baseUrl/a+b.mp4", null).conflictDropReason
            )

            activePlaylist = rfcPureFixedMediaPlaylist
            readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/media.m3u8?clip=a+b"))
            val peekRfcAfterFix = hub.peekRegisteredResource("$baseUrl/a+b.mp4", null)
            assertNull("Corrected playlist MUST clear BOTH RFC fallback conflict maps", peekRfcAfterFix.conflictDropReason)
            assertEquals(41L, peekRfcAfterFix.mediaSegment?.sequenceNumber)

            readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/init_fixed.mp4"))
            readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/a+b.mp4"))
            assertEquals(listOf(41L), emitted.map { it.sequenceNumber })
            assertTrue("Recovered RFC fallback #41 MUST emit ZERO drops, got $drops", drops.isEmpty())
        }
    }

    @Test
    fun `Round24 Finding1_2_6 P1-2 delayed redirect from unregistered alias cannot poison repaired init across conflict or direct role flip while legitimate redirect succeeds`() {
        val baseUrl = "https://cdn-r24-p12.example.com/live"
        val playlistUrl = "$baseUrl/media.m3u8?clip=a+b"
        val keyK = "$baseUrl/a%20b.mp4"
        val aliasA = "https://edge-alias-r24.example.com/old-route"

        val playlist0MediaK = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="init0.mp4"
            #EXTINF:2.0,
            a%20b.mp4
        """.trimIndent()
        val playlist1ConflictK = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="a%20b.mp4"
            #EXTINF:2.0,
            {${'$'}clip}.mp4
        """.trimIndent()
        val playlist2RepairInitK = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="a%20b.mp4"
            #EXTINF:2.0,
            seg41.m4s
        """.trimIndent()
        val playlist3HarmlessRefreshInitK = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:42
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="a%20b.mp4"
            #EXTINF:2.0,
            seg42.m4s
        """.trimIndent()
        val playlistFlipMediaK = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:43
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="init_new.mp4"
            #EXTINF:2.0,
            a%20b.mp4
        """.trimIndent()

        // Case 1 (Exact Codex P1-2 repro):
        // Playlist 0 (K = MEDIA) -> unregistered alias_A blocks in delegate.open() ->
        // Playlist 1 (role conflict on K) -> Playlist 2 (repairs K to INIT-only) ->
        // Fresh request caches FRESH_INIT -> alias_A unblocks redirecting to K with OLD_BODY_FROM_MEDIA_ROUTE!
        run {
            val hub = HlsStreamTapHub()
            var activePlaylist = playlist0MediaK
            val aliasEnteredOpen = CountDownLatch(1)
            val releaseAliasOpen = CountDownLatch(1)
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
                            aliasA -> {
                                aliasEnteredOpen.countDown()
                                assertTrue(releaseAliasOpen.await(5, TimeUnit.SECONDS))
                                resUrl = keyK
                                "OLD_BODY_FROM_MEDIA_ROUTE".toByteArray()
                            }
                            keyK -> "FRESH_INIT".toByteArray()
                            "$baseUrl/seg41.m4s" -> "SEG41_BODY".toByteArray()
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
            val inits = Collections.synchronizedList(ArrayList<Pair<String, String>>())
            val drops = Collections.synchronizedList(ArrayList<String>())
            hub.attachListener(
                object : HlsStreamTapListener by NoopHlsTapListener {
                    override fun onInitSegment(
                        sourceGeneration: Long,
                        cacheKey: String,
                        url: String,
                        byteRange: HlsTapByteRange?,
                        bytes: ByteArray,
                        sourceScopeRevision: Long,
                        initCommitVersion: Long
                    ) {
                        inits.add(url to String(bytes))
                    }
                    override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                        drops.add(reason)
                    }
                },
                fallbackSourceGeneration = 1L
            )

            // Playlist 0: K is MEDIA
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            assertNull(hub.peekRegisteredResource(aliasA, null).initSegment)
            assertNull(hub.peekRegisteredResource(aliasA, null).mediaSegment)

            // Unregistered alias_A starts open() and blocks before delegate.open() resolves redirect -> K
            val aliasThread = Thread {
                readFully(tee.createDataSource(), buildTestDataSpec(aliasA))
            }
            aliasThread.start()
            assertTrue(aliasEnteredOpen.await(3, TimeUnit.SECONDS))

            // Playlist 1: role conflict on K; Playlist 2: repair K to INIT-only
            activePlaylist = playlist1ConflictK
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            activePlaylist = playlist2RepairInitK
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))

            // Fresh request loads & caches FRESH_INIT for K
            readFully(tee.createDataSource(), buildTestDataSpec(keyK))
            assertEquals("FRESH_INIT", String(hub.snapshotBootstrap(1L).initMapBytes!!))
            assertEquals(listOf(keyK to "FRESH_INIT"), inits)

            // Unblock old alias_A redirecting to K with OLD_BODY_FROM_MEDIA_ROUTE
            releaseAliasOpen.countDown()
            aliasThread.join(3_000L)
            assertFalse(aliasThread.isAlive)

            assertEquals(
                "FRESH_INIT MUST NOT be overwritten by delayed redirect from old media route",
                "FRESH_INIT",
                String(hub.snapshotBootstrap(1L).initMapBytes!!)
            )
            assertEquals("Listener MUST only receive FRESH_INIT", listOf(keyK to "FRESH_INIT"), inits)
            assertEquals(
                "Delayed pre-conflict alias redirect MUST report role ambiguity drop/gap",
                listOf(HlsStreamTapHub.DEFINE_ROLE_AMBIGUITY_DROP_REASON),
                drops
            )
            // Subsequent new recorder attach MUST receive preserved FRESH_INIT in bootstrap
            val lateBootstrap = hub.attachListener(NoopHlsTapListener, fallbackSourceGeneration = 1L)
            assertEquals("FRESH_INIT", String(lateBootstrap.initMapBytes!!))
            assertEquals("In-flight capture tokens MUST NOT leak", 0, hub.activeInFlightCaptureCount())
        }

        // Case 2 (Direct role flip WITHOUT intermediate conflict playlist):
        // Playlist 0 (K = MEDIA) -> alias_A blocks -> Playlist 1 flips K directly to INIT-only ->
        // Fresh request caches FRESH_INIT -> alias_A unblocks redirecting to K -> rejected, FRESH_INIT preserved!
        run {
            val hub = HlsStreamTapHub()
            var activePlaylist = playlist0MediaK
            val aliasEnteredOpen = CountDownLatch(1)
            val releaseAliasOpen = CountDownLatch(1)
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
                            aliasA -> {
                                aliasEnteredOpen.countDown()
                                assertTrue(releaseAliasOpen.await(5, TimeUnit.SECONDS))
                                resUrl = keyK
                                "OLD_BODY_BEFORE_DIRECT_FLIP".toByteArray()
                            }
                            keyK -> "FRESH_INIT_DIRECT_FLIP".toByteArray()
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
            val inits = Collections.synchronizedList(ArrayList<String>())
            val drops = Collections.synchronizedList(ArrayList<String>())
            hub.attachListener(
                object : HlsStreamTapListener by NoopHlsTapListener {
                    override fun onInitSegment(
                        sourceGeneration: Long,
                        cacheKey: String,
                        url: String,
                        byteRange: HlsTapByteRange?,
                        bytes: ByteArray,
                        sourceScopeRevision: Long,
                        initCommitVersion: Long
                    ) {
                        inits.add(String(bytes))
                    }
                    override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                        drops.add(reason)
                    }
                },
                fallbackSourceGeneration = 1L
            )

            // Playlist 0: K = MEDIA
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))

            val aliasThread = Thread {
                readFully(tee.createDataSource(), buildTestDataSpec(aliasA))
            }
            aliasThread.start()
            assertTrue(aliasEnteredOpen.await(3, TimeUnit.SECONDS))

            // Playlist 1: directly flip K from MEDIA to INIT-only (NO intermediate conflict playlist!)
            activePlaylist = playlist2RepairInitK
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))

            // Fresh request opened AFTER direct flip MUST succeed and cache FRESH_INIT_DIRECT_FLIP
            readFully(tee.createDataSource(), buildTestDataSpec(keyK))
            assertEquals("FRESH_INIT_DIRECT_FLIP", String(hub.snapshotBootstrap(1L).initMapBytes!!))

            // Now unblock delayed pre-flip alias redirect -> MUST be rejected!
            releaseAliasOpen.countDown()
            aliasThread.join(3_000L)
            assertFalse(aliasThread.isAlive)

            assertEquals("FRESH_INIT_DIRECT_FLIP", String(hub.snapshotBootstrap(1L).initMapBytes!!))
            assertEquals(listOf("FRESH_INIT_DIRECT_FLIP"), inits)
            assertEquals(listOf(HlsStreamTapHub.DEFINE_ROLE_AMBIGUITY_DROP_REASON), drops)
            assertEquals(0, hub.activeInFlightCaptureCount())
        }

        // Case 3 (Reverse direct role flip INIT -> MEDIA without conflict playlist):
        // Playlist 0 (K = INIT) -> alias_A blocks -> Playlist 1 flips K directly to MEDIA ->
        // alias_A redirects to K with stale INIT bytes -> rejected; fresh media request at K succeeds!
        run {
            val hub = HlsStreamTapHub()
            var activePlaylist = playlist2RepairInitK
            val aliasEnteredOpen = CountDownLatch(1)
            val releaseAliasOpen = CountDownLatch(1)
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
                            aliasA -> {
                                aliasEnteredOpen.countDown()
                                assertTrue(releaseAliasOpen.await(5, TimeUnit.SECONDS))
                                resUrl = keyK
                                "OLD_INIT_BYTES_AFTER_FLIP_TO_MEDIA".toByteArray()
                            }
                            "$baseUrl/init_new.mp4" -> "INIT_NEW".toByteArray()
                            keyK -> "FRESH_MEDIA_43".toByteArray()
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
            val emitted = Collections.synchronizedList(ArrayList<HlsTappedSegment>())
            val drops = Collections.synchronizedList(ArrayList<String>())
            hub.attachListener(
                object : HlsStreamTapListener by NoopHlsTapListener {
                    override fun onMediaSegment(segment: HlsTappedSegment) {
                        emitted.add(segment)
                    }
                    override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                        drops.add(reason)
                    }
                },
                fallbackSourceGeneration = 1L
            )

            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            val aliasThread = Thread {
                readFully(tee.createDataSource(), buildTestDataSpec(aliasA))
            }
            aliasThread.start()
            assertTrue(aliasEnteredOpen.await(3, TimeUnit.SECONDS))

            // Directly flip K from INIT -> MEDIA
            activePlaylist = playlistFlipMediaK
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))

            releaseAliasOpen.countDown()
            aliasThread.join(3_000L)
            assertFalse(aliasThread.isAlive)
            assertTrue("Pre-flip delayed alias MUST NOT emit old init bytes as media", emitted.isEmpty())
            assertEquals(listOf(HlsStreamTapHub.DEFINE_ROLE_AMBIGUITY_DROP_REASON), drops)

            // Fresh request after flip MUST succeed cleanly as media #43!
            readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/init_new.mp4"))
            readFully(tee.createDataSource(), buildTestDataSpec(keyK))
            assertEquals(listOf(43L), emitted.map { it.sequenceNumber })
            assertEquals("FRESH_MEDIA_43", String(flattenTappedSegment(emitted.single())))
            assertEquals(1, drops.size)
            assertEquals(0, hub.activeInFlightCaptureCount())
        }

        // Case 4 (Control — legitimate redirect with NO conflict/role flip, even across harmless same-role refresh):
        run {
            val hub = HlsStreamTapHub()
            var activePlaylist = playlist2RepairInitK
            val aliasEnteredOpen = CountDownLatch(1)
            val releaseAliasOpen = CountDownLatch(1)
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
                            aliasA -> {
                                aliasEnteredOpen.countDown()
                                assertTrue(releaseAliasOpen.await(5, TimeUnit.SECONDS))
                                resUrl = keyK
                                "LEGIT_REDIRECT_INIT".toByteArray()
                            }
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
            val inits = Collections.synchronizedList(ArrayList<String>())
            val drops = Collections.synchronizedList(ArrayList<String>())
            hub.attachListener(
                object : HlsStreamTapListener by NoopHlsTapListener {
                    override fun onInitSegment(
                        sourceGeneration: Long,
                        cacheKey: String,
                        url: String,
                        byteRange: HlsTapByteRange?,
                        bytes: ByteArray,
                        sourceScopeRevision: Long,
                        initCommitVersion: Long
                    ) {
                        inits.add(String(bytes))
                    }
                    override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                        drops.add(reason)
                    }
                },
                fallbackSourceGeneration = 1L
            )

            // Playlist 0: K = INIT
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))

            val aliasThread = Thread {
                readFully(tee.createDataSource(), buildTestDataSpec(aliasA))
            }
            aliasThread.start()
            assertTrue(aliasEnteredOpen.await(3, TimeUnit.SECONDS))

            // Harmless same-role refresh keeping K as the exact same INIT!
            activePlaylist = playlist3HarmlessRefreshInitK
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))

            releaseAliasOpen.countDown()
            aliasThread.join(3_000L)
            assertFalse(aliasThread.isAlive)

            assertEquals("LEGIT_REDIRECT_INIT", String(hub.snapshotBootstrap(1L).initMapBytes!!))
            assertEquals(listOf("LEGIT_REDIRECT_INIT"), inits)
            assertTrue("Legitimate redirect MUST emit ZERO drops, got $drops", drops.isEmpty())
            assertEquals(0, hub.activeInFlightCaptureCount())
        }
    }

    @Test
    fun `Round24 Finding1_2_6 P2-4 active in-flight tainting and monotonic eviction watermark defeat 200-conflict LRU eviction without falsely dropping fresh requests`() {
        val baseUrl = "https://cdn-r24-p24.example.com/live"
        val playlistUrl = "$baseUrl/media.m3u8?clip=a+b"
        val keyK = "$baseUrl/a%20b.mp4"
        val aliasA = "https://edge-alias-p24.example.com/delayed-init"

        val playlist0InitK = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="a%20b.mp4"
            #EXTINF:2.0,
            seg40.m4s
        """.trimIndent()
        val playlist1ConflictK = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="a%20b.mp4"
            #EXTINF:2.0,
            {${'$'}clip}.mp4
        """.trimIndent()
        val playlist2RepairInitK = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="a%20b.mp4"
            #EXTINF:2.0,
            seg41.m4s
        """.trimIndent()

        fun buildEvictingConflictPlaylist(idx: Int): String = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:${100 + idx}
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="evict_$idx.mp4"
            #EXTINF:2.0,
            evict_$idx.mp4
        """.trimIndent()

        // Case 1 (Exact Codex P2-4 repro):
        // K INIT -> R_old opens K and stays in-flight -> conflict on K -> repair K to INIT-only ->
        // FRESH_INIT cached -> 200 OTHER keys conflict on same scope evicting K from 192-entry LRU ->
        // R_old finishes EOF with OLD_INIT -> MUST NOT overwrite FRESH_INIT and MUST report gap!
        run {
            val hub = HlsStreamTapHub()
            var activePlaylist = playlist0InitK
            var kPayload = "OLD_INIT_P0"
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
                            keyK -> kPayload.toByteArray()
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
            val inits = ArrayList<String>()
            val drops = ArrayList<String>()
            hub.attachListener(
                object : HlsStreamTapListener by NoopHlsTapListener {
                    override fun onInitSegment(
                        sourceGeneration: Long,
                        cacheKey: String,
                        url: String,
                        byteRange: HlsTapByteRange?,
                        bytes: ByteArray,
                        sourceScopeRevision: Long,
                        initCommitVersion: Long
                    ) {
                        inits.add(String(bytes))
                    }
                    override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                        drops.add(reason)
                    }
                },
                fallbackSourceGeneration = 1L
            )

            // Playlist 0: K = INIT -> open R_old and keep it in-flight!
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            val oldInitDs = tee.createDataSource()
            kPayload = "OLD_INIT_P0"
            oldInitDs.open(buildTestDataSpec(keyK))
            assertEquals(1, hub.activeInFlightCaptureCount())

            // Playlist 1: conflict on K; Playlist 2: repair K to INIT-only; cache FRESH_INIT
            activePlaylist = playlist1ConflictK
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            activePlaylist = playlist2RepairInitK
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            kPayload = "FRESH_INIT_P2"
            readFully(tee.createDataSource(), buildTestDataSpec(keyK))
            assertEquals("FRESH_INIT_P2", String(hub.snapshotBootstrap(1L).initMapBytes!!))

            // 200 OTHER keys conflict on the EXACT SAME scope, evicting K from 192-entry conflict history!
            for (i in 0 until 200) {
                activePlaylist = buildEvictingConflictPlaylist(i)
                readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            }
            // Restore K as latestInitMap on same scope so bootstrap points to K's cacheKey
            activePlaylist = playlist2RepairInitK
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            assertEquals("FRESH_INIT_P2", String(hub.snapshotBootstrap(1L).initMapBytes!!))

            // Now R_old reaches EOF -> MUST be rejected by its tainted InFlightCaptureToken!
            val buf = ByteArray(1024)
            while (oldInitDs.read(buf, 0, buf.size) != C.RESULT_END_OF_INPUT) {}
            oldInitDs.close()

            assertEquals(
                "FRESH_INIT_P2 MUST NOT be overwritten after 200-conflict LRU eviction",
                "FRESH_INIT_P2",
                String(hub.snapshotBootstrap(1L).initMapBytes!!)
            )
            assertEquals("Listener MUST NOT receive OLD_INIT_P0", listOf("FRESH_INIT_P2"), inits)
            assertEquals(
                "Eviction-surviving in-flight taint MUST report drop/gap",
                listOf(HlsStreamTapHub.DEFINE_ROLE_AMBIGUITY_DROP_REASON),
                drops
            )
            assertEquals(0, hub.activeInFlightCaptureCount())
        }

        // Case 2 (Delayed redirect + 200-conflict eviction):
        // Unbound alias_A blocks in open() across conflict + repair + 200 evicting conflicts ->
        // conservatively rejected on monotonic eviction watermark, FRESH_INIT preserved!
        run {
            val hub = HlsStreamTapHub()
            var activePlaylist = playlist0InitK
            val aliasEnteredOpen = CountDownLatch(1)
            val releaseAliasOpen = CountDownLatch(1)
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
                            aliasA -> {
                                aliasEnteredOpen.countDown()
                                assertTrue(releaseAliasOpen.await(5, TimeUnit.SECONDS))
                                resUrl = keyK
                                "STALE_ALIAS_AFTER_200_EVICTIONS".toByteArray()
                            }
                            keyK -> "FRESH_INIT_WATERMARK".toByteArray()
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
            val inits = Collections.synchronizedList(ArrayList<String>())
            val drops = Collections.synchronizedList(ArrayList<String>())
            hub.attachListener(
                object : HlsStreamTapListener by NoopHlsTapListener {
                    override fun onInitSegment(
                        sourceGeneration: Long,
                        cacheKey: String,
                        url: String,
                        byteRange: HlsTapByteRange?,
                        bytes: ByteArray,
                        sourceScopeRevision: Long,
                        initCommitVersion: Long
                    ) {
                        inits.add(String(bytes))
                    }
                    override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                        drops.add(reason)
                    }
                },
                fallbackSourceGeneration = 1L
            )

            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            val aliasThread = Thread {
                readFully(tee.createDataSource(), buildTestDataSpec(aliasA))
            }
            aliasThread.start()
            assertTrue(aliasEnteredOpen.await(3, TimeUnit.SECONDS))

            activePlaylist = playlist1ConflictK
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            activePlaylist = playlist2RepairInitK
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            readFully(tee.createDataSource(), buildTestDataSpec(keyK))
            assertEquals("FRESH_INIT_WATERMARK", String(hub.snapshotBootstrap(1L).initMapBytes!!))

            for (i in 0 until 200) {
                activePlaylist = buildEvictingConflictPlaylist(i)
                readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            }
            activePlaylist = playlist2RepairInitK
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))

            releaseAliasOpen.countDown()
            aliasThread.join(3_000L)
            assertFalse(aliasThread.isAlive)

            assertEquals("FRESH_INIT_WATERMARK", String(hub.snapshotBootstrap(1L).initMapBytes!!))
            assertEquals(listOf("FRESH_INIT_WATERMARK"), inits)
            assertEquals(listOf(HlsStreamTapHub.DEFINE_ROLE_AMBIGUITY_DROP_REASON), drops)
            assertEquals(0, hub.activeInFlightCaptureCount())
        }

        // Case 3 (Control — fresh request opened cleanly on K AFTER repair stays in-flight across 200 UNRELATED conflicts):
        // Because its pre-open bound token was never tainted, R_fresh MUST STILL SUCCEED with ZERO drops!
        // Also verifies playlist refreshes opened before 200 conflicts are NOT falsely dropped!
        run {
            val hub = HlsStreamTapHub()
            var activePlaylist = playlist0InitK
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
                            keyK -> "CLEAN_FRESH_INIT".toByteArray()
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
            val inits = ArrayList<String>()
            val drops = ArrayList<String>()
            hub.attachListener(
                object : HlsStreamTapListener by NoopHlsTapListener {
                    override fun onInitSegment(
                        sourceGeneration: Long,
                        cacheKey: String,
                        url: String,
                        byteRange: HlsTapByteRange?,
                        bytes: ByteArray,
                        sourceScopeRevision: Long,
                        initCommitVersion: Long
                    ) {
                        inits.add(String(bytes))
                    }
                    override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                        drops.add(reason)
                    }
                },
                fallbackSourceGeneration = 1L
            )

            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            activePlaylist = playlist1ConflictK
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            activePlaylist = playlist2RepairInitK
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))

            // Open R_fresh cleanly AFTER repair and keep it in-flight while 200 OTHER keys conflict!
            val freshInitDs = tee.createDataSource()
            freshInitDs.open(buildTestDataSpec(keyK))
            assertEquals(1, hub.activeInFlightCaptureCount())

            for (i in 0 until 200) {
                activePlaylist = buildEvictingConflictPlaylist(i)
                readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            }
            activePlaylist = playlist2RepairInitK
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))

            val buf = ByteArray(1024)
            while (freshInitDs.read(buf, 0, buf.size) != C.RESULT_END_OF_INPUT) {}
            freshInitDs.close()

            assertEquals("CLEAN_FRESH_INIT", String(hub.snapshotBootstrap(1L).initMapBytes!!))
            assertEquals(listOf("CLEAN_FRESH_INIT"), inits)
            assertTrue("Fresh request MUST NOT be falsely dropped by unrelated conflicts, got $drops", drops.isEmpty())
            assertEquals(0, hub.activeInFlightCaptureCount())
        }

        // Case 4 (Cache overwrite protection + openStartPlaylistSeq == 0L edge check):
        // Older openStartPlaylistSeq request MUST NOT overwrite cached init from strictly newer openStartPlaylistSeq;
        // AND openStartPlaylistSeq == 0L MUST NOT skip conflict checks!
        run {
            val hub = HlsStreamTapHub()
            var activePlaylist = playlist0InitK
            var payload = "INIT_SEQ_1"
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
                            keyK -> payload.toByteArray()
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
            val inits = ArrayList<String>()
            val drops = ArrayList<String>()
            hub.attachListener(
                object : HlsStreamTapListener by NoopHlsTapListener {
                    override fun onInitSegment(
                        sourceGeneration: Long,
                        cacheKey: String,
                        url: String,
                        byteRange: HlsTapByteRange?,
                        bytes: ByteArray,
                        sourceScopeRevision: Long,
                        initCommitVersion: Long
                    ) {
                        inits.add(String(bytes))
                    }
                    override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                        drops.add(reason)
                    }
                },
                fallbackSourceGeneration = 1L
            )

            // Playlist 0 (seq 1): K = INIT -> open slow seq-1 request
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            val slowSeq1Ds = tee.createDataSource()
            payload = "OLD_INIT_SEQ_1"
            slowSeq1Ds.open(buildTestDataSpec(keyK))

            // Harmless refresh Playlist 1 (seq 2): K still INIT -> fast seq-2 request finishes & caches first!
            activePlaylist = playlist2RepairInitK
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            payload = "NEWER_INIT_SEQ_2"
            readFully(tee.createDataSource(), buildTestDataSpec(keyK))
            assertEquals("NEWER_INIT_SEQ_2", String(hub.snapshotBootstrap(1L).initMapBytes!!))

            // Slow seq-1 finishes second -> MUST NOT overwrite NEWER_INIT_SEQ_2 and emits NO spurious drop!
            val buf = ByteArray(1024)
            while (slowSeq1Ds.read(buf, 0, buf.size) != C.RESULT_END_OF_INPUT) {}
            slowSeq1Ds.close()
            assertEquals("NEWER_INIT_SEQ_2", String(hub.snapshotBootstrap(1L).initMapBytes!!))
            assertEquals(listOf("NEWER_INIT_SEQ_2"), inits)
            assertTrue("Non-invalidated older openStartPlaylistSeq MUST silently preserve newer cache", drops.isEmpty())

            // Now commit conflict -> repair, and verify openStartPlaylistSeq == 0L is NEVER skipped!
            activePlaylist = playlist1ConflictK
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            activePlaylist = playlist2RepairInitK
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            val repairedInit = hub.findInitSegment(keyK, keyK, null)!!
            hub.onInitSegmentLoaded(
                sourceGeneration = 1L,
                initSegment = repairedInit,
                bytes = "ZERO_SEQ_STALE".toByteArray(),
                sourceScopeRevision = repairedInit.sourceScopeRevision,
                requestUrl = keyK,
                resolvedUrl = keyK,
                openStartPlaylistSeq = 0L
            )
            assertEquals(
                "openStartPlaylistSeq == 0L MUST NOT bypass conflict history",
                listOf(HlsStreamTapHub.DEFINE_ROLE_AMBIGUITY_DROP_REASON),
                drops
            )
            assertNull("Rejected openStartPlaylistSeq == 0L MUST NOT populate init cache", hub.snapshotBootstrap(1L).initMapBytes)
            assertEquals(0, hub.activeInFlightCaptureCount())
        }
    }

    @Test
    fun `Round24 Finding1_2_6 symmetric Secondary RFC fallback defends delayed redirects direct role flips and 200-conflict LRU eviction`() {
        val baseUrl = "https://cdn-r24-rfc.example.com/live"
        val playlistUrl = "$baseUrl/media.m3u8?clip=a+b"
        val rfcKey = "$baseUrl/a+b.mp4" // RFC canonical (distinct from Media3 a%20b.mp4!)
        val aliasA = "https://edge-rfc-r24.example.com/old-rfc-route"

        val rfcPlaylist0Media = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="init0.mp4"
            #EXTINF:2.0,
            {${'$'}clip}.mp4
        """.trimIndent()
        val rfcPlaylist0Init = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="{${'$'}clip}.mp4"
            #EXTINF:2.0,
            seg40.m4s
        """.trimIndent()
        val rfcPlaylist1Conflict = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="{${'$'}clip}.mp4"
            #EXTINF:2.0,
            {${'$'}clip}.mp4
        """.trimIndent()
        val rfcPlaylist2RepairInit = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:41
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="{${'$'}clip}.mp4"
            #EXTINF:2.0,
            seg41.m4s
        """.trimIndent()

        fun buildEvictingRfcConflictPlaylist(idx: Int): String = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:${200 + idx}
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MAP:URI="{${'$'}clip}_evict_$idx.mp4"
            #EXTINF:2.0,
            {${'$'}clip}_evict_$idx.mp4
        """.trimIndent()

        // Case 1 (Symmetric RFC P1-2 delayed redirect across conflict + repair):
        run {
            val hub = HlsStreamTapHub()
            var activePlaylist = rfcPlaylist0Media
            val aliasEnteredOpen = CountDownLatch(1)
            val releaseAliasOpen = CountDownLatch(1)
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
                            aliasA -> {
                                aliasEnteredOpen.countDown()
                                assertTrue(releaseAliasOpen.await(5, TimeUnit.SECONDS))
                                resUrl = rfcKey
                                "OLD_RFC_MEDIA_BODY".toByteArray()
                            }
                            rfcKey -> "FRESH_RFC_INIT".toByteArray()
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
            val inits = Collections.synchronizedList(ArrayList<Pair<String, String>>())
            val drops = Collections.synchronizedList(ArrayList<String>())
            hub.attachListener(
                object : HlsStreamTapListener by NoopHlsTapListener {
                    override fun onInitSegment(
                        sourceGeneration: Long,
                        cacheKey: String,
                        url: String,
                        byteRange: HlsTapByteRange?,
                        bytes: ByteArray,
                        sourceScopeRevision: Long,
                        initCommitVersion: Long
                    ) {
                        inits.add(url to String(bytes))
                    }
                    override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                        drops.add(reason)
                    }
                },
                fallbackSourceGeneration = 1L
            )

            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            val aliasThread = Thread {
                readFully(tee.createDataSource(), buildTestDataSpec(aliasA))
            }
            aliasThread.start()
            assertTrue(aliasEnteredOpen.await(3, TimeUnit.SECONDS))

            activePlaylist = rfcPlaylist1Conflict
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            activePlaylist = rfcPlaylist2RepairInit
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))

            // Fresh RFC request caches FRESH_RFC_INIT
            readFully(tee.createDataSource(), buildTestDataSpec(rfcKey))
            assertEquals("FRESH_RFC_INIT", String(hub.snapshotBootstrap(1L).initMapBytes!!))

            releaseAliasOpen.countDown()
            aliasThread.join(3_000L)
            assertFalse(aliasThread.isAlive)

            assertEquals("FRESH_RFC_INIT", String(hub.snapshotBootstrap(1L).initMapBytes!!))
            assertEquals(listOf(rfcKey to "FRESH_RFC_INIT"), inits)
            assertEquals(listOf(HlsStreamTapHub.DEFINE_ROLE_AMBIGUITY_DROP_REASON), drops)
            assertEquals(0, hub.activeInFlightCaptureCount())
        }

        // Case 2 (Symmetric RFC P1-2 direct role flip WITHOUT conflict playlist):
        run {
            val hub = HlsStreamTapHub()
            var activePlaylist = rfcPlaylist0Media
            val aliasEnteredOpen = CountDownLatch(1)
            val releaseAliasOpen = CountDownLatch(1)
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
                            aliasA -> {
                                aliasEnteredOpen.countDown()
                                assertTrue(releaseAliasOpen.await(5, TimeUnit.SECONDS))
                                resUrl = rfcKey
                                "OLD_RFC_BEFORE_FLIP".toByteArray()
                            }
                            rfcKey -> "FRESH_RFC_DIRECT_FLIP".toByteArray()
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
            val inits = Collections.synchronizedList(ArrayList<String>())
            val drops = Collections.synchronizedList(ArrayList<String>())
            hub.attachListener(
                object : HlsStreamTapListener by NoopHlsTapListener {
                    override fun onInitSegment(
                        sourceGeneration: Long,
                        cacheKey: String,
                        url: String,
                        byteRange: HlsTapByteRange?,
                        bytes: ByteArray,
                        sourceScopeRevision: Long,
                        initCommitVersion: Long
                    ) {
                        inits.add(String(bytes))
                    }
                    override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                        drops.add(reason)
                    }
                },
                fallbackSourceGeneration = 1L
            )

            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            val aliasThread = Thread {
                readFully(tee.createDataSource(), buildTestDataSpec(aliasA))
            }
            aliasThread.start()
            assertTrue(aliasEnteredOpen.await(3, TimeUnit.SECONDS))

            // Direct flip RFC MEDIA -> INIT without conflict playlist
            activePlaylist = rfcPlaylist2RepairInit
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            readFully(tee.createDataSource(), buildTestDataSpec(rfcKey))
            assertEquals("FRESH_RFC_DIRECT_FLIP", String(hub.snapshotBootstrap(1L).initMapBytes!!))

            releaseAliasOpen.countDown()
            aliasThread.join(3_000L)
            assertFalse(aliasThread.isAlive)

            assertEquals("FRESH_RFC_DIRECT_FLIP", String(hub.snapshotBootstrap(1L).initMapBytes!!))
            assertEquals(listOf("FRESH_RFC_DIRECT_FLIP"), inits)
            assertEquals(listOf(HlsStreamTapHub.DEFINE_ROLE_AMBIGUITY_DROP_REASON), drops)
            assertEquals(0, hub.activeInFlightCaptureCount())
        }

        // Case 3 (Symmetric RFC P2-4: in-flight old RFC init + delayed RFC redirect across 200 RFC conflicts + clean fresh RFC control):
        run {
            val hub = HlsStreamTapHub()
            var activePlaylist = rfcPlaylist0Init
            var rfcPayload = "OLD_RFC_INIT_P0"
            val aliasEnteredOpen = CountDownLatch(1)
            val releaseAliasOpen = CountDownLatch(1)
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
                            aliasA -> {
                                aliasEnteredOpen.countDown()
                                assertTrue(releaseAliasOpen.await(5, TimeUnit.SECONDS))
                                resUrl = rfcKey
                                "OLD_RFC_ALIAS_AFTER_200".toByteArray()
                            }
                            rfcKey -> rfcPayload.toByteArray()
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
            val inits = Collections.synchronizedList(ArrayList<String>())
            val drops = Collections.synchronizedList(ArrayList<String>())
            hub.attachListener(
                object : HlsStreamTapListener by NoopHlsTapListener {
                    override fun onInitSegment(
                        sourceGeneration: Long,
                        cacheKey: String,
                        url: String,
                        byteRange: HlsTapByteRange?,
                        bytes: ByteArray,
                        sourceScopeRevision: Long,
                        initCommitVersion: Long
                    ) {
                        inits.add(String(bytes))
                    }
                    override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                        drops.add(reason)
                    }
                },
                fallbackSourceGeneration = 1L
            )

            // Playlist 0: RFC init -> open R_old_rfc AND start blocked alias_A!
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            val oldRfcDs = tee.createDataSource()
            rfcPayload = "OLD_RFC_INIT_P0"
            oldRfcDs.open(buildTestDataSpec(rfcKey))

            val aliasThread = Thread {
                readFully(tee.createDataSource(), buildTestDataSpec(aliasA))
            }
            aliasThread.start()
            assertTrue(aliasEnteredOpen.await(3, TimeUnit.SECONDS))

            // Playlist 1: RFC conflict on a+b.mp4; Playlist 2: repair to INIT-only
            activePlaylist = rfcPlaylist1Conflict
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            activePlaylist = rfcPlaylist2RepairInit
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))

            // Open clean fresh RFC request AFTER repair and keep it in-flight across 200 unrelated RFC conflicts!
            val freshRfcDs = tee.createDataSource()
            rfcPayload = "FRESH_RFC_INIT_CLEAN"
            freshRfcDs.open(buildTestDataSpec(rfcKey))

            // 200 OTHER RFC keys conflict on the same scope, evicting a+b.mp4 from lastRfcConflictPlaylistSeq!
            for (i in 0 until 200) {
                activePlaylist = buildEvictingRfcConflictPlaylist(i)
                readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            }
            activePlaylist = rfcPlaylist2RepairInit
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))

            // 1. Fresh RFC request (opened cleanly after repair) MUST STILL SUCCEED!
            val buf = ByteArray(1024)
            while (freshRfcDs.read(buf, 0, buf.size) != C.RESULT_END_OF_INPUT) {}
            freshRfcDs.close()
            assertEquals("FRESH_RFC_INIT_CLEAN", String(hub.snapshotBootstrap(1L).initMapBytes!!))
            assertEquals(listOf("FRESH_RFC_INIT_CLEAN"), inits)
            assertTrue("Fresh RFC request MUST NOT emit drops", drops.isEmpty())

            // 2. Old in-flight RFC init from Playlist 0 reaches EOF -> MUST be rejected & report gap!
            while (oldRfcDs.read(buf, 0, buf.size) != C.RESULT_END_OF_INPUT) {}
            oldRfcDs.close()
            assertEquals("FRESH_RFC_INIT_CLEAN", String(hub.snapshotBootstrap(1L).initMapBytes!!))
            assertEquals(listOf("FRESH_RFC_INIT_CLEAN"), inits)
            assertEquals(listOf(HlsStreamTapHub.DEFINE_ROLE_AMBIGUITY_DROP_REASON), drops)

            // 3. Delayed unbound RFC alias unblocks redirecting to a+b.mp4 -> conservatively rejected on RFC watermark!
            releaseAliasOpen.countDown()
            aliasThread.join(3_000L)
            assertFalse(aliasThread.isAlive)
            assertEquals("FRESH_RFC_INIT_CLEAN", String(hub.snapshotBootstrap(1L).initMapBytes!!))
            assertEquals(listOf("FRESH_RFC_INIT_CLEAN"), inits)
            assertEquals(
                listOf(
                    HlsStreamTapHub.DEFINE_ROLE_AMBIGUITY_DROP_REASON,
                    HlsStreamTapHub.DEFINE_ROLE_AMBIGUITY_DROP_REASON
                ),
                drops
            )
            assertEquals(0, hub.activeInFlightCaptureCount())
        }
    }

    @Test
    fun `Round25 Finding1_2_6 P1-1 monotonic initCommitVersion blocks out-of-order init callbacks in hub, queue, and tracker`() {
        val baseUrl = "https://cdn-r25-p11.example.com/live"
        val playlistUrl = "$baseUrl/index.m3u8"
        val initUrl = "$baseUrl/init.mp4"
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

        // Subcase 1: Old init commits inside Hub lock, pauses on a latch right before Hub callback
        // dispatch -> playlist refreshes & FRESH_INIT commits and dispatches -> release old latch
        // -> Hub bootstrap retains FRESH_INIT and listener NEVER receives stale OLD_INIT!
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
            val receivedInits = Collections.synchronizedList(ArrayList<Pair<Long, String>>())
            hub.attachListener(
                object : HlsStreamTapListener by NoopHlsTapListener {
                    override fun onInitSegment(
                        sourceGeneration: Long,
                        cacheKey: String,
                        url: String,
                        byteRange: HlsTapByteRange?,
                        bytes: ByteArray,
                        sourceScopeRevision: Long,
                        initCommitVersion: Long
                    ) {
                        receivedInits.add(initCommitVersion to String(bytes))
                    }
                },
                fallbackSourceGeneration = 1L
            )

            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            val oldThread = Thread {
                readFully(tee.createDataSource(), buildTestDataSpec(initUrl))
            }
            oldThread.start()
            assertTrue("Old init MUST pause right before Hub dispatch", oldPausedBeforeDispatch.await(3, TimeUnit.SECONDS))

            activePlaylist = playlist2
            initPayload = "FRESH_INIT|"
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            readFully(tee.createDataSource(), buildTestDataSpec(initUrl))

            val bootBeforeRelease = hub.snapshotBootstrap(1L)
            assertEquals("FRESH_INIT|", String(bootBeforeRelease.initMapBytes!!))
            assertTrue("Expected commitVersion >= 2", bootBeforeRelease.initMapCommitVersion >= 2L)

            releaseOldDispatch.countDown()
            oldThread.join(3_000L)
            assertFalse(oldThread.isAlive)

            assertEquals("FRESH_INIT|", String(hub.snapshotBootstrap(1L).initMapBytes!!))
            assertEquals(
                "Stale OLD_INIT paused before dispatch MUST NOT be delivered after FRESH_INIT",
                listOf(bootBeforeRelease.initMapCommitVersion to "FRESH_INIT|"),
                receivedInits
            )
        }

        // Subcase 2: HlsTapEventQueue AND HlsSegmentTracker independently enforce monotonic
        // initCommitVersion even if out-of-order callbacks arrive after Hub already invoked listener.
        run {
            val queue = io.github.kasuganobot.stream.recorder.HlsTapEventQueue()
            queue.onInitSegment(1L, "scope1#1::$initUrl", initUrl, null, "FRESH_INIT|".toByteArray(), 1L, 2L)
            queue.onInitSegment(1L, "scope1#1::$initUrl", initUrl, null, "OLD_INIT|".toByteArray(), 1L, 1L)
            val first = queue.channel.tryReceive().getOrNull() as? io.github.kasuganobot.stream.recorder.HlsTapEvent.InitSegment
            val second = queue.channel.tryReceive().getOrNull()
            assertNotNull(first)
            assertEquals("FRESH_INIT|", String(first!!.bytes))
            assertEquals(2L, first.initCommitVersion)
            assertNull("Stale lower initCommitVersion MUST be dropped by HlsTapEventQueue", second)

            val tracker = io.github.kasuganobot.stream.recorder.HlsSegmentTracker()
            assertTrue(tracker.cacheInitMap("scope1#1::$initUrl", "FRESH_INIT|".toByteArray(), initCommitVersion = 5L))
            assertFalse(
                "HlsSegmentTracker MUST reject lower initCommitVersion overwrite",
                tracker.cacheInitMap("scope1#1::$initUrl", "OLD_INIT|".toByteArray(), initCommitVersion = 4L)
            )
            assertFalse(
                "HlsSegmentTracker MUST reject equal initCommitVersion overwrite",
                tracker.cacheInitMap("scope1#1::$initUrl", "DUP_OLD_INIT|".toByteArray(), initCommitVersion = 5L)
            )
            assertEquals("FRESH_INIT|", String(tracker.getCachedInitMap("scope1#1::$initUrl")!!))
            assertTrue(
                "HlsSegmentTracker MUST accept strictly higher initCommitVersion",
                tracker.cacheInitMap("scope1#1::$initUrl", "NEWER_INIT|".toByteArray(), initCommitVersion = 6L)
            )
            assertEquals("NEWER_INIT|", String(tracker.getCachedInitMap("scope1#1::$initUrl")!!))
            // Standalone unversioned (0L) caching of a missing key MUST still succeed!
            assertTrue(tracker.cacheInitMap("standalone::init2.mp4", "STANDALONE_INIT|".toByteArray()))
            assertEquals("STANDALONE_INIT|", String(tracker.getCachedInitMap("standalone::init2.mp4")!!))
        }
    }

    @Test
    fun `Round25 Finding1_2_6 P2-2 init cache ordering ranks actual openStartPlaylistSeq and captureOpenOrder rather than registeredAtPlaylistSeq`() {
        val baseUrl = "https://cdn-r25-p22.example.com/live"
        val playlistUrl = "$baseUrl/index.m3u8"
        val initKUrl = "$baseUrl/init_k.mp4"
        val initLUrl = "$baseUrl/init_l.mp4"
        val playlist1K = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:10
            #EXT-X-MAP:URI="init_k.mp4"
            #EXTINF:2.0,
            seg10.m4s
        """.trimIndent()
        val playlist2L = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:11
            #EXT-X-MAP:URI="init_l.mp4"
            #EXTINF:2.0,
            seg11.m4s
        """.trimIndent()

        // Subcase 1 (Exact Codex P2-2 repro):
        // Playlist seq 1 registers K (registeredAtPlaylistSeq = 1) and opens slow R_slow on K.
        // Playlist seq 2 (same scope) switches to L while K remains registered at seq 1.
        // Fresh R_fresh opens K at seq 2 and finishes FIRST; R_slow finishes SECOND.
        // Hub MUST retain FRESH_K and NEVER overwrite cache or emit SLOW_OLD_K!
        run {
            val hub = HlsStreamTapHub()
            var activePlaylist = playlist1K
            var kPayload = "SLOW_OLD_K"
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
                            initKUrl -> kPayload.toByteArray()
                            initLUrl -> "INIT_L".toByteArray()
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
            val emittedInits = Collections.synchronizedList(ArrayList<Pair<String, String>>())
            hub.attachListener(
                object : HlsStreamTapListener by NoopHlsTapListener {
                    override fun onInitSegment(
                        sourceGeneration: Long,
                        cacheKey: String,
                        url: String,
                        byteRange: HlsTapByteRange?,
                        bytes: ByteArray,
                        sourceScopeRevision: Long,
                        initCommitVersion: Long
                    ) {
                        emittedInits.add(url to String(bytes))
                    }
                },
                fallbackSourceGeneration = 1L
            )

            // Playlist seq 1 registers K; open slow R_slow on K (stays open!)
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            kPayload = "SLOW_OLD_K"
            val slowDs = tee.createDataSource()
            slowDs.open(buildTestDataSpec(initKUrl))

            // Playlist seq 2 switches active init to L while K remains registered at registeredAtPlaylistSeq = 1
            activePlaylist = playlist2L
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))

            // Fresh R_fresh opens K at seq 2 and finishes FIRST
            kPayload = "FRESH_K"
            readFully(tee.createDataSource(), buildTestDataSpec(initKUrl))
            assertEquals(listOf(initKUrl to "FRESH_K"), emittedInits)

            // Slow R_slow from seq 1 finishes SECOND -> MUST be rejected!
            val buf = ByteArray(1024)
            while (slowDs.read(buf, 0, buf.size) != C.RESULT_END_OF_INPUT) {}
            slowDs.close()

            assertEquals(
                "Slow seq-1 request on K MUST NOT emit after seq-2 FRESH_K completed",
                listOf(initKUrl to "FRESH_K"),
                emittedInits
            )
            // Reload playlist1K to inspect bootstrap for K and prove cache still holds FRESH_K
            activePlaylist = playlist1K
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            assertEquals("FRESH_K", String(hub.snapshotBootstrap(1L).initMapBytes!!))
            assertEquals(0, hub.activeInFlightCaptureCount())
        }

        // Subcase 2 (Same-playlist-seq captureOpenOrder tie-breaker):
        // R_slow opens K FIRST at seq 1; R_fresh opens K SECOND at seq 1 and finishes FIRST;
        // R_slow finishes SECOND -> captureOpenOrder guarantees FRESH_SAME_SEQ_K wins!
        run {
            val hub = HlsStreamTapHub()
            var kPayload = "SLOW_SAME_SEQ_K"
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
                            playlistUrl -> playlist1K.toByteArray()
                            initKUrl -> kPayload.toByteArray()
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
            val emittedInits = Collections.synchronizedList(ArrayList<String>())
            hub.attachListener(
                object : HlsStreamTapListener by NoopHlsTapListener {
                    override fun onInitSegment(
                        sourceGeneration: Long,
                        cacheKey: String,
                        url: String,
                        byteRange: HlsTapByteRange?,
                        bytes: ByteArray,
                        sourceScopeRevision: Long,
                        initCommitVersion: Long
                    ) {
                        emittedInits.add(String(bytes))
                    }
                },
                fallbackSourceGeneration = 1L
            )

            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            kPayload = "SLOW_SAME_SEQ_K"
            val slowDs = tee.createDataSource()
            slowDs.open(buildTestDataSpec(initKUrl))

            kPayload = "FRESH_SAME_SEQ_K"
            readFully(tee.createDataSource(), buildTestDataSpec(initKUrl))
            assertEquals("FRESH_SAME_SEQ_K", String(hub.snapshotBootstrap(1L).initMapBytes!!))
            assertEquals(listOf("FRESH_SAME_SEQ_K"), emittedInits)

            val buf = ByteArray(1024)
            while (slowDs.read(buf, 0, buf.size) != C.RESULT_END_OF_INPUT) {}
            slowDs.close()

            assertEquals("FRESH_SAME_SEQ_K", String(hub.snapshotBootstrap(1L).initMapBytes!!))
            assertEquals(
                "Earlier captureOpenOrder within same playlist seq MUST NOT overwrite newer init",
                listOf("FRESH_SAME_SEQ_K"),
                emittedInits
            )
            assertEquals(0, hub.activeInFlightCaptureCount())
        }
    }

    @Test
    fun `Round25 Finding1_2_6 P2-3 unrelated conflict history eviction never blocks freshly opened delayed redirect while still blocking stale aliases`() {
        val baseUrl = "https://cdn-r25-p23.example.com/live"
        val playlistUrl = "$baseUrl/index.m3u8"
        val validInitK = "$baseUrl/init_k.mp4"
        val staleAlias = "$baseUrl/alias_stale.mp4"
        val freshAlias = "$baseUrl/alias_fresh.mp4"

        val playlist1RegisterK = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:1
            #EXT-X-MAP:URI="init_k.mp4"
            #EXTINF:2.0,
            seg_clean_1.m4s
        """.trimIndent()

        fun buildOtherPrimaryConflictPlaylist(idx: Int): String = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:${10 + idx}
            #EXT-X-MAP:URI="other_conflict_$idx.mp4"
            #EXTINF:2.0,
            other_conflict_$idx.mp4
        """.trimIndent()

        // Subcase 1 (Exact Codex P2-3 repro + negative stale-alias control on Primary path):
        run {
            val hub = HlsStreamTapHub()
            var activePlaylist = playlist1RegisterK
            val staleAliasEnteredOpen = CountDownLatch(1)
            val releaseStaleAliasOpen = CountDownLatch(1)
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
                            freshAlias -> {
                                resUrl = validInitK
                                "VALID_K_INIT".toByteArray()
                            }
                            staleAlias -> {
                                staleAliasEnteredOpen.countDown()
                                assertTrue(releaseStaleAliasOpen.await(5, TimeUnit.SECONDS))
                                resUrl = validInitK
                                "STALE_ALIAS_K_INIT".toByteArray()
                            }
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
            val inits = Collections.synchronizedList(ArrayList<String>())
            val drops = Collections.synchronizedList(ArrayList<String>())
            hub.attachListener(
                object : HlsStreamTapListener by NoopHlsTapListener {
                    override fun onInitSegment(
                        sourceGeneration: Long,
                        cacheKey: String,
                        url: String,
                        byteRange: HlsTapByteRange?,
                        bytes: ByteArray,
                        sourceScopeRevision: Long,
                        initCommitVersion: Long
                    ) {
                        inits.add(String(bytes))
                    }
                    override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                        drops.add(reason)
                    }
                },
                fallbackSourceGeneration = 1L
            )

            // Playlist seq 1 registers valid init K (registeredAtPlaylistSeq = 1)
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))

            // Open stale unregistered alias at seq 1 (BEFORE the 200 conflicts)
            val staleThread = Thread {
                readFully(tee.createDataSource(), buildTestDataSpec(staleAlias))
            }
            staleThread.start()
            assertTrue(staleAliasEnteredOpen.await(3, TimeUnit.SECONDS))

            // Seqs 2..201 produce 200 unrelated role conflicts on OTHER keys in the same scope,
            // evicting old entries and raising maxEvictedPrimaryConflictMinValidOpenSeq!
            for (i in 0 until 200) {
                activePlaylist = buildOtherPrimaryConflictPlaylist(i)
                readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            }

            // At seq 201, brand-new unregistered alias opens and redirects to K (registeredAtPlaylistSeq = 1):
            // actualOpenStartPlaylistSeq = 201 >= maxEvictedPrimaryConflictMinValidOpenSeq -> MUST SUCCEED!
            readFully(tee.createDataSource(), buildTestDataSpec(freshAlias))
            assertEquals("Fresh alias opened at seq 201 redirecting to clean K MUST succeed", listOf("VALID_K_INIT"), inits)
            assertTrue("Fresh alias MUST NOT produce any conflict drop", drops.isEmpty())

            // Stale alias opened at seq 1 across 200 conflicts MUST STILL be conservatively rejected!
            releaseStaleAliasOpen.countDown()
            staleThread.join(3_000L)
            assertFalse(staleThread.isAlive)
            assertEquals(listOf("VALID_K_INIT"), inits)
            assertEquals(listOf(HlsStreamTapHub.DEFINE_ROLE_AMBIGUITY_DROP_REASON), drops)
            assertEquals(0, hub.activeInFlightCaptureCount())
        }

        // Subcase 2 (Symmetric Secondary RFC fallback path):
        // Seq 1 registers valid RFC fallback init K_rfc -> 200 unrelated RFC conflicts evict
        // lastRfcConflictPlaylistSeq -> fresh alias at seq 201 redirecting to K_rfc SUCCEEDS,
        // while stale alias opened at seq 1 redirecting to K_rfc is STILL rejected!
        run {
            val rfcPlaylistUrl = "$baseUrl/rfc.m3u8?k=a+b"
            val rfcValidInitK = "$baseUrl/init_a%20b.mp4"
            val rfcPlaylist1RegisterK = """
                #EXTM3U
                #EXT-X-VERSION:8
                #EXT-X-TARGETDURATION:2
                #EXT-X-MEDIA-SEQUENCE:1
                #EXT-X-DEFINE:QUERYPARAM="k"
                #EXT-X-MAP:URI="init_${'$'}{k}.mp4"
                #EXTINF:2.0,
                seg_rfc_1.m4s
            """.trimIndent().replace("${'$'}{k}", "{\$" + "k}")

            fun buildOtherRfcConflictPlaylist(idx: Int): String = """
                #EXTM3U
                #EXT-X-VERSION:8
                #EXT-X-TARGETDURATION:2
                #EXT-X-MEDIA-SEQUENCE:${10 + idx}
                #EXT-X-DEFINE:QUERYPARAM="k"
                #EXT-X-MAP:URI="other_${idx}_${'$'}{k}.mp4"
                #EXTINF:2.0,
                other_${idx}_${'$'}{k}.mp4
            """.trimIndent().replace("${'$'}{k}", "{\$" + "k}")

            val hub = HlsStreamTapHub()
            var activePlaylist = rfcPlaylist1RegisterK
            val staleAliasEnteredOpen = CountDownLatch(1)
            val releaseStaleAliasOpen = CountDownLatch(1)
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
                            rfcPlaylistUrl -> activePlaylist.toByteArray()
                            freshAlias -> {
                                resUrl = rfcValidInitK
                                "VALID_RFC_K_INIT".toByteArray()
                            }
                            staleAlias -> {
                                staleAliasEnteredOpen.countDown()
                                assertTrue(releaseStaleAliasOpen.await(5, TimeUnit.SECONDS))
                                resUrl = rfcValidInitK
                                "STALE_RFC_K_INIT".toByteArray()
                            }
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
            val inits = Collections.synchronizedList(ArrayList<String>())
            val drops = Collections.synchronizedList(ArrayList<String>())
            hub.attachListener(
                object : HlsStreamTapListener by NoopHlsTapListener {
                    override fun onInitSegment(
                        sourceGeneration: Long,
                        cacheKey: String,
                        url: String,
                        byteRange: HlsTapByteRange?,
                        bytes: ByteArray,
                        sourceScopeRevision: Long,
                        initCommitVersion: Long
                    ) {
                        inits.add(String(bytes))
                    }
                    override fun onMediaSegmentDropped(sourceGeneration: Long, reason: String, sourceScopeRevision: Long) {
                        drops.add(reason)
                    }
                },
                fallbackSourceGeneration = 1L
            )

            readFully(tee.createDataSource(), buildTestDataSpec(rfcPlaylistUrl))
            val staleThread = Thread {
                readFully(tee.createDataSource(), buildTestDataSpec(staleAlias))
            }
            staleThread.start()
            assertTrue(staleAliasEnteredOpen.await(3, TimeUnit.SECONDS))

            for (i in 0 until 200) {
                activePlaylist = buildOtherRfcConflictPlaylist(i)
                readFully(tee.createDataSource(), buildTestDataSpec(rfcPlaylistUrl))
            }

            readFully(tee.createDataSource(), buildTestDataSpec(freshAlias))
            assertEquals(
                "Fresh alias opened at seq 201 redirecting to clean RFC fallback K MUST succeed",
                listOf("VALID_RFC_K_INIT"),
                inits
            )
            assertTrue("Fresh RFC alias MUST NOT emit drops", drops.isEmpty())

            releaseStaleAliasOpen.countDown()
            staleThread.join(3_000L)
            assertFalse(staleThread.isAlive)
            assertEquals(listOf("VALID_RFC_K_INIT"), inits)
            assertEquals(listOf(HlsStreamTapHub.DEFINE_ROLE_AMBIGUITY_DROP_REASON), drops)
            assertEquals(0, hub.activeInFlightCaptureCount())
        }
    }

    @Test
    fun `Round26 Finding1_2_6 P1-1 monotonic eviction watermarks block delayed OLD_INIT across 70-key LRU eviction in hub, queue, and tracker while accepting fresh init`() {
        val baseUrl = "https://cdn-r26-p11.example.com/live"
        val playlistUrl = "$baseUrl/index.m3u8"
        val initKUrl = "$baseUrl/init_k.mp4"

        fun playlistForInit(initName: String, seq: Int): String = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:$seq
            #EXT-X-MAP:URI="$initName"
            #EXTINF:2.0,
            seg_$seq.m4s
        """.trimIndent()

        // Subcase 1 (Hub watermark across >32 distinct init keys evicting K from latestInitCommitVersionByKey):
        run {
            val hub = HlsStreamTapHub()
            var activePlaylist = playlistForInit("init_k.mp4", 1)
            var initKPayload = "OLD_INIT_K|"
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
                        data = when {
                            reqUrl == playlistUrl -> activePlaylist.toByteArray()
                            reqUrl == initKUrl -> initKPayload.toByteArray()
                            reqUrl.startsWith("$baseUrl/init_other_") -> "OTHER|".toByteArray()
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
            val kInitsReceived = Collections.synchronizedList(ArrayList<Pair<Long, String>>())
            hub.attachListener(
                object : HlsStreamTapListener by NoopHlsTapListener {
                    override fun onInitSegment(
                        sourceGeneration: Long,
                        cacheKey: String,
                        url: String,
                        byteRange: HlsTapByteRange?,
                        bytes: ByteArray,
                        sourceScopeRevision: Long,
                        initCommitVersion: Long
                    ) {
                        if (url == initKUrl) {
                            kInitsReceived.add(initCommitVersion to String(bytes))
                        }
                    }
                },
                fallbackSourceGeneration = 1L
            )

            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            val oldThread = Thread { readFully(tee.createDataSource(), buildTestDataSpec(initKUrl)) }
            oldThread.start()
            assertTrue(oldPaused.await(3, TimeUnit.SECONDS))

            // Commit FRESH_INIT_K (v=2), then 40 distinct init keys (v=3..42) evicting K from Hub's 32-entry map!
            activePlaylist = playlistForInit("init_k.mp4", 2)
            initKPayload = "FRESH_INIT_K|"
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            readFully(tee.createDataSource(), buildTestDataSpec(initKUrl))
            for (i in 1..40) {
                val otherName = "init_other_$i.mp4"
                activePlaylist = playlistForInit(otherName, 2 + i)
                readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
                readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/$otherName"))
            }

            releaseOld.countDown()
            oldThread.join(3_000L)
            assertFalse(oldThread.isAlive)
            assertEquals(
                "Delayed OLD_INIT_K (v=1) MUST be dropped by Hub eviction watermark + live cache check",
                listOf(2L to "FRESH_INIT_K|"),
                kInitsReceived
            )

            // Genuinely newer NEW_INIT_K (v=43 > maxEvicted) MUST be accepted!
            activePlaylist = playlistForInit("init_k.mp4", 50)
            initKPayload = "NEW_INIT_K|"
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            readFully(tee.createDataSource(), buildTestDataSpec(initKUrl))
            assertEquals(2, kInitsReceived.size)
            assertEquals("NEW_INIT_K|", kInitsReceived[1].second)
            assertTrue("Expected commitVersion >= 43", kInitsReceived[1].first >= 43L)
        }

        // Subcase 2 (HlsTapEventQueue 64-entry map AND HlsSegmentTracker 32-entry map watermarks):
        run {
            val queue = io.github.kasuganobot.stream.recorder.HlsTapEventQueue()
            val tracker = io.github.kasuganobot.stream.recorder.HlsSegmentTracker()
            val keyK = "scope1#1::$initKUrl"

            // Enqueue & cache FRESH_INIT (v=2), then 70 distinct keys (v=3..72) evicting K from BOTH maps!
            queue.onInitSegment(1L, keyK, initKUrl, null, "FRESH_INIT|".toByteArray(), 1L, 2L)
            assertTrue(tracker.cacheInitMap(keyK, "FRESH_INIT|".toByteArray(), initCommitVersion = 2L))
            for (i in 1..70) {
                val otherKey = "scope1#1::$baseUrl/other_$i.mp4"
                val ver = 2L + i
                queue.onInitSegment(1L, otherKey, "$baseUrl/other_$i.mp4", null, "O$i|".toByteArray(), 1L, ver)
                assertTrue(tracker.cacheInitMap(otherKey, "O$i|".toByteArray(), initCommitVersion = ver))
            }
            // Drain all 71 prior events from queue
            var drained = 0
            while (queue.channel.tryReceive().getOrNull() != null) {
                drained += 1
            }
            assertEquals(71, drained)

            // Delayed OLD_INIT(K, v=1) arrives AFTER 70-key eviction -> MUST be rejected by BOTH layers!
            queue.onInitSegment(1L, keyK, initKUrl, null, "OLD_INIT|".toByteArray(), 1L, 1L)
            assertNull(
                "HlsTapEventQueue monotonic eviction watermark MUST drop delayed OLD_INIT(v=1) after 70 keys",
                queue.channel.tryReceive().getOrNull()
            )
            assertFalse(
                "HlsSegmentTracker monotonic eviction watermark MUST reject delayed OLD_INIT(v=1) after 70 keys",
                tracker.cacheInitMap(keyK, "OLD_INIT|".toByteArray(), initCommitVersion = 1L)
            )
            assertNull("Rejected OLD_INIT MUST NOT populate tracker cache", tracker.getCachedInitMap(keyK))

            // Brand-new NEW_INIT(K, v=73 > maxEvicted) MUST succeed in BOTH layers!
            queue.onInitSegment(1L, keyK, initKUrl, null, "NEW_INIT|".toByteArray(), 1L, 73L)
            val acceptedEv = queue.channel.tryReceive().getOrNull() as? io.github.kasuganobot.stream.recorder.HlsTapEvent.InitSegment
            assertNotNull("Fresh NEW_INIT(v=73) MUST be accepted by HlsTapEventQueue", acceptedEv)
            assertEquals("NEW_INIT|", String(acceptedEv!!.bytes))
            assertEquals(73L, acceptedEv.initCommitVersion)

            assertTrue(
                "Fresh NEW_INIT(v=73) MUST be accepted by HlsSegmentTracker",
                tracker.cacheInitMap(keyK, "NEW_INIT|".toByteArray(), initCommitVersion = 73L)
            )
            assertEquals("NEW_INIT|", String(tracker.getCachedInitMap(keyK)!!))
        }
    }

    @Test
    fun `Round26 Finding1_2_6 P1-2 playlist role conflict and direct role flip revoke cached init at hub, queue, and tracker even when clean playlist restores key without redownload`() {
        val baseUrl = "https://cdn-r26-p12.example.com/live"
        val playlistUrl = "$baseUrl/index.m3u8"
        val keyKUrl = "$baseUrl/k.mp4"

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
            #EXT-X-MEDIA-SEQUENCE:42
            #EXT-X-MAP:URI="k.mp4"
            #EXTINF:2.0,
            seg42.m4s
        """.trimIndent()
        val playlist4DirectFlipToMedia = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:43
            #EXTINF:2.0,
            k.mp4
        """.trimIndent()

        // Subcase 1 (Exact Codex P1-2 Hub pre-dispatch pause + conflict + clean restore + direct flip):
        run {
            val hub = HlsStreamTapHub()
            var activePlaylist = playlist1InitK
            var kPayload = "OLD_INIT_K|"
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
                            keyKUrl -> kPayload.toByteArray()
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
            val emittedInits = Collections.synchronizedList(ArrayList<Pair<Long, String>>())
            val revokedEvents = Collections.synchronizedList(ArrayList<Pair<String, Long>>())
            hub.attachListener(
                object : HlsStreamTapListener by NoopHlsTapListener {
                    override fun onInitSegment(
                        sourceGeneration: Long,
                        cacheKey: String,
                        url: String,
                        byteRange: HlsTapByteRange?,
                        bytes: ByteArray,
                        sourceScopeRevision: Long,
                        initCommitVersion: Long
                    ) {
                        emittedInits.add(initCommitVersion to String(bytes))
                    }
                    override fun onInitSegmentRevoked(
                        sourceGeneration: Long,
                        cacheKey: String,
                        sourceScopeRevision: Long,
                        revokedUpToCommitVersion: Long
                    ) {
                        revokedEvents.add(cacheKey to revokedUpToCommitVersion)
                    }
                },
                fallbackSourceGeneration = 1L
            )

            // 1. Register K as init and pause OLD_INIT(v=1) right before Hub dispatch
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            val oldThread = Thread { readFully(tee.createDataSource(), buildTestDataSpec(keyKUrl)) }
            oldThread.start()
            assertTrue(oldPaused.await(3, TimeUnit.SECONDS))

            // 2. Conflict playlist revokes K -> emits onInitSegmentRevoked with version >= 2
            activePlaylist = playlist2ConflictK
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            assertEquals("Conflict playlist MUST emit one init revocation", 1, revokedEvents.size)
            assertTrue("Revocation version MUST be > 1", revokedEvents[0].second > 1L)
            val firstRevokeVer = revokedEvents[0].second

            // 3. Clean playlist restores K as init-only WITHOUT re-downloading K
            activePlaylist = playlist3RestoreInitK
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))

            // 4. Resume paused OLD_INIT(v=1) -> Hub MUST drop it!
            releaseOld.countDown()
            oldThread.join(3_000L)
            assertFalse(oldThread.isAlive)
            assertTrue("Revoked OLD_INIT(v=1) MUST NEVER be emitted after conflict+restore", emittedInits.isEmpty())
            assertNull("Bootstrap MUST NOT contain revoked OLD_INIT", hub.snapshotBootstrap(1L).initMapBytes)

            // 5. Fresh download of K after restore -> MUST succeed with commitVersion > firstRevokeVer!
            kPayload = "FRESH_INIT_K|"
            readFully(tee.createDataSource(), buildTestDataSpec(keyKUrl))
            assertEquals(1, emittedInits.size)
            assertEquals("FRESH_INIT_K|", emittedInits[0].second)
            assertTrue("Fresh init version MUST exceed revocation version", emittedInits[0].first > firstRevokeVer)

            // 6. Direct INIT -> MEDIA role flip MUST also revoke K and emit onInitSegmentRevoked!
            activePlaylist = playlist4DirectFlipToMedia
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            assertEquals("Direct INIT->MEDIA flip MUST emit second init revocation", 2, revokedEvents.size)
            assertTrue("Second revocation version MUST exceed FRESH_INIT version", revokedEvents[1].second > emittedInits[0].first)
            assertNull(hub.snapshotBootstrap(1L).initMapBytes)
        }

        // Subcase 2 (Queue + Tracker revocation semantics & out-of-order delayed revocation safety):
        run {
            val queue = io.github.kasuganobot.stream.recorder.HlsTapEventQueue()
            val tracker = io.github.kasuganobot.stream.recorder.HlsSegmentTracker()
            val keyK = "scope1#1::$keyKUrl"

            // Cache and mark written OLD_INIT(v=1), then revoke up to v=2 -> evicts cache AND clears writtenInitMapKey!
            assertTrue(tracker.cacheInitMap(keyK, "OLD_INIT|".toByteArray(), initCommitVersion = 1L))
            tracker.markInitMapWritten(keyK)
            assertEquals(keyK, tracker.writtenInitMapKey)

            queue.onInitSegmentRevoked(1L, keyK, 1L, 2L)
            val revEv = queue.channel.tryReceive().getOrNull() as? io.github.kasuganobot.stream.recorder.HlsTapEvent.InitSegmentRevoked
            assertNotNull(revEv)
            assertEquals(2L, revEv!!.revokedUpToCommitVersion)

            tracker.revokeInitMap(revEv.cacheKey, revEv.revokedUpToCommitVersion)
            assertNull("Revocation MUST evict cached OLD_INIT(v=1)", tracker.getCachedInitMap(keyK))
            assertNull("Revocation MUST clear writtenInitMapKey for revoked v=1", tracker.writtenInitMapKey)

            // Delayed OLD_INIT(v=1) arriving AFTER revocation -> dropped by BOTH Queue and Tracker!
            queue.onInitSegment(1L, keyK, keyKUrl, null, "OLD_INIT|".toByteArray(), 1L, 1L)
            assertNull("Queue MUST drop OLD_INIT(v=1) after revocation(v=2)", queue.channel.tryReceive().getOrNull())
            assertFalse(
                "Tracker MUST reject OLD_INIT(v=1) after revocation(v=2)",
                tracker.cacheInitMap(keyK, "OLD_INIT|".toByteArray(), initCommitVersion = 1L)
            )

            // Fresh FRESH_INIT(v=3) -> accepted, AND delayed stale revocation(v=2) MUST NOT evict v=3!
            queue.onInitSegment(1L, keyK, keyKUrl, null, "FRESH_INIT|".toByteArray(), 1L, 3L)
            val freshEv = queue.channel.tryReceive().getOrNull() as? io.github.kasuganobot.stream.recorder.HlsTapEvent.InitSegment
            assertNotNull(freshEv)
            assertTrue(tracker.cacheInitMap(keyK, freshEv!!.bytes, initCommitVersion = 3L))
            tracker.markInitMapWritten(keyK)

            tracker.revokeInitMap(keyK, revokedUpToCommitVersion = 2L)
            assertEquals("Stale revocation(v=2) MUST NOT evict FRESH_INIT(v=3)", "FRESH_INIT|", String(tracker.getCachedInitMap(keyK)!!))
            assertEquals("Stale revocation(v=2) MUST NOT clear writtenInitMapKey(v=3)", keyK, tracker.writtenInitMapKey)
        }
    }

    @Test
    fun `Round26 Finding1_2_6 P1-3 and P2-1 adjudicateSegmentContainer detects init-media conflicts and Hub defers ambiguous extension-less EXT-X-MAP format until bytes arrive`() {
        val tsPacket188 = ByteArray(188) { idx -> if (idx == 0) 0x47.toByte() else 0x11.toByte() }
        val ftyp24 = byteArrayOf(
            0x00, 0x00, 0x00, 0x18,
            'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            0x00, 0x00, 0x02, 0x00,
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), '6'.code.toByte()
        )
        val moof24 = byteArrayOf(
            0x00, 0x00, 0x00, 0x18,
            'm'.code.toByte(), 'o'.code.toByte(), 'o'.code.toByte(), 'f'.code.toByte(),
            0x00, 0x00, 0x00, 0x10,
            'm'.code.toByte(), 'f'.code.toByte(), 'h'.code.toByte(), 'd'.code.toByte(),
            0x00, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x01
        )

        // Subcase 1: Independent init + media byte adjudication
        val tsInitMoofMedia = HlsStreamTapHub.adjudicateSegmentContainer(
            segmentUrl = "https://cdn.example.com/seg1",
            initMapUrl = "https://cdn.example.com/init",
            initBytes = tsPacket188,
            mediaChunks = listOf(moof24),
            mediaChunkLengths = intArrayOf(moof24.size),
            mediaTotalBytes = moof24.size,
            hasInitMap = true
        )
        assertTrue("TS init + 24-byte moof media MUST flag init/media conflict", tsInitMoofMedia.hasInitMediaConflict)
        assertEquals(HlsContainerKind.MPEG_TS, tsInitMoofMedia.initByteKind)
        assertEquals(HlsContainerKind.FMP4, tsInitMoofMedia.mediaByteKind)
        assertFalse(tsInitMoofMedia.isCompatibleWithOutput(outputIsFmp4 = false))
        assertFalse(tsInitMoofMedia.isCompatibleWithOutput(outputIsFmp4 = true))

        val ftypInitTsMedia = HlsStreamTapHub.adjudicateSegmentContainer(
            segmentUrl = "https://cdn.example.com/seg1",
            initMapUrl = "https://cdn.example.com/init",
            initBytes = ftyp24,
            mediaChunks = listOf(tsPacket188),
            mediaChunkLengths = intArrayOf(tsPacket188.size),
            mediaTotalBytes = tsPacket188.size,
            hasInitMap = true
        )
        assertTrue("ftyp init + TS media MUST flag init/media conflict", ftypInitTsMedia.hasInitMediaConflict)
        assertFalse(ftypInitTsMedia.isCompatibleWithOutput(outputIsFmp4 = false))
        assertFalse(ftypInitTsMedia.isCompatibleWithOutput(outputIsFmp4 = true))

        val pureTsWithMap = HlsStreamTapHub.adjudicateSegmentContainer(
            segmentUrl = "https://cdn.example.com/seg1",
            initMapUrl = "https://cdn.example.com/init",
            initBytes = tsPacket188,
            mediaChunks = listOf(tsPacket188),
            mediaChunkLengths = intArrayOf(tsPacket188.size),
            mediaTotalBytes = tsPacket188.size,
            hasInitMap = true
        )
        assertFalse(pureTsWithMap.hasInitMediaConflict)
        assertEquals(HlsContainerKind.MPEG_TS, pureTsWithMap.kind)
        assertTrue(pureTsWithMap.isCompatibleWithOutput(outputIsFmp4 = false))
        assertFalse(pureTsWithMap.isCompatibleWithOutput(outputIsFmp4 = true))

        // Subcase 2: Hub defers premature PlaylistFormatResolved on cold-start extension-less #EXT-X-MAP
        val baseUrl = "https://cdn-r26-p21.example.com/live"
        val playlistUrl = "$baseUrl/index.m3u8"
        val ambiguousPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:5
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:1
            #EXT-X-MAP:URI="/live/init"
            #EXTINF:1.0,
            /live/seg1
        """.trimIndent()
        val hub = HlsStreamTapHub()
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
                        playlistUrl -> ambiguousPlaylist.toByteArray()
                        "$baseUrl/init" -> tsPacket188
                        "$baseUrl/seg1" -> tsPacket188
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
        val formatEvents = Collections.synchronizedList(ArrayList<Boolean>())
        hub.attachListener(
            object : HlsStreamTapListener by NoopHlsTapListener {
                override fun onPlaylistFormatResolved(
                    sourceGeneration: Long,
                    usesFmp4InitMap: Boolean,
                    hasIncompatibleExternalAudio: Boolean,
                    sourceScopeRevision: Long
                ) {
                    formatEvents.add(usesFmp4InitMap)
                }
            },
            fallbackSourceGeneration = 1L
        )

        readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
        assertTrue(
            "Ambiguous extension-less #EXT-X-MAP playlist MUST defer format lock until init/media bytes are sniffed",
            formatEvents.isEmpty()
        )
        assertFalse(hub.snapshotBootstrap(1L).playlistKnown)

        readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/init"))
        assertEquals(
            "Sniffing 188B TS init bytes MUST resolve format to TS (usesFmp4InitMap = false)",
            listOf(false),
            formatEvents
        )
        assertTrue(hub.snapshotBootstrap(1L).playlistKnown)
        assertFalse(hub.snapshotBootstrap(1L).usesFmp4InitMap)
    }

    @Test
    fun `Round27 P1-1 restored media segment carries minRequiredInitCommitVersion floor even when onInitSegmentRevoked callback is paused`() {
        val baseUrl = "https://cdn-r27-p11.example.com/live"
        val playlistUrl = "$baseUrl/index.m3u8"
        val keyKUrl = "$baseUrl/k.mp4"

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
        """.trimIndent()

        // Subcase 1: Paused onInitSegmentRevoked overtaken by restored seg41
        run {
            val hub = HlsStreamTapHub()
            var activePlaylist = playlist1InitK
            var kPayload = "OLD_INIT_K|"
            val revokePaused = CountDownLatch(1)
            val releaseRevoke = CountDownLatch(1)
            val pausedRevocationVersion = AtomicLong(0L)
            hub.beforeInitRevokedCallbackDispatchForTest = { _, revokedVer ->
                pausedRevocationVersion.set(revokedVer)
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
                            keyKUrl -> kPayload.toByteArray()
                            "$baseUrl/seg41.m4s" -> "SEG41|".toByteArray()
                            "$baseUrl/seg42.m4s" -> "SEG42|".toByteArray()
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
            val queue = io.github.kasuganobot.stream.recorder.HlsTapEventQueue()
            val tracker = io.github.kasuganobot.stream.recorder.HlsSegmentTracker()
            val receivedSegments = Collections.synchronizedList(ArrayList<HlsTappedSegment>())
            val revokedCount = AtomicInteger(0)

            hub.attachListener(
                object : HlsStreamTapListener by NoopHlsTapListener {
                    override fun onInitSegment(
                        sourceGeneration: Long,
                        cacheKey: String,
                        url: String,
                        byteRange: HlsTapByteRange?,
                        bytes: ByteArray,
                        sourceScopeRevision: Long,
                        initCommitVersion: Long
                    ) {
                        queue.onInitSegment(
                            sourceGeneration, cacheKey, url, byteRange, bytes, sourceScopeRevision, initCommitVersion
                        )
                    }

                    override fun onInitSegmentRevoked(
                        sourceGeneration: Long,
                        cacheKey: String,
                        sourceScopeRevision: Long,
                        revokedUpToCommitVersion: Long
                    ) {
                        revokedCount.incrementAndGet()
                        queue.onInitSegmentRevoked(
                            sourceGeneration, cacheKey, sourceScopeRevision, revokedUpToCommitVersion
                        )
                    }

                    override fun onMediaSegment(segment: HlsTappedSegment) {
                        receivedSegments.add(segment)
                        queue.onMediaSegment(segment)
                    }
                },
                fallbackSourceGeneration = 1L
            )

            // 1. Cache OLD_INIT(K, v=1) in Hub, Queue, and Tracker (and mark written)
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            readFully(tee.createDataSource(), buildTestDataSpec(keyKUrl))
            val oldInitEv = queue.channel.tryReceive().getOrNull() as? io.github.kasuganobot.stream.recorder.HlsTapEvent.InitSegment
            assertNotNull(oldInitEv)
            assertEquals(1L, oldInitEv!!.initCommitVersion)
            assertTrue(tracker.cacheInitMap(oldInitEv.cacheKey, oldInitEv.bytes, oldInitEv.initCommitVersion))
            tracker.markInitMapWritten(oldInitEv.cacheKey)

            // 2. Conflict playlist revokes K in hub.lock (v=2) and PAUSES before onInitSegmentRevoked!
            activePlaylist = playlist2ConflictK
            val conflictThread = Thread {
                readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            }
            conflictThread.start()
            assertTrue(revokePaused.await(3, TimeUnit.SECONDS))
            val revokeVer = pausedRevocationVersion.get()
            assertTrue("Revocation version MUST exceed v=1, got $revokeVer", revokeVer > 1L)
            assertEquals("onInitSegmentRevoked MUST still be paused", 0, revokedCount.get())

            // 3. Clean playlist restores K as init-only WITHOUT re-downloading K, then SEG41 arrives!
            activePlaylist = playlist3RestoreInitK
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/seg41.m4s"))

            assertEquals(1, receivedSegments.size)
            val seg41 = receivedSegments[0]
            assertEquals("onInitSegmentRevoked MUST STILL be paused when SEG41 arrives", 0, revokedCount.get())
            assertEquals(
                "SEG41 MUST carry minRequiredInitCommitVersion = revokeVer + 1",
                revokeVer + 1L,
                seg41.minRequiredInitCommitVersion
            )

            // 4. Queue & Tracker enforce minRequiredInitCommitVersion immediately before onInitSegmentRevoked!
            val seg41Ev = queue.channel.tryReceive().getOrNull() as? io.github.kasuganobot.stream.recorder.HlsTapEvent.MediaSegment
            assertNotNull(seg41Ev)
            tracker.enforceMinimumInitCommitVersion(seg41.initMapCacheKey, seg41.minRequiredInitCommitVersion)
            assertNull("Tracker MUST evict revoked OLD_INIT(v=1) immediately", tracker.getCachedInitMap(oldInitEv.cacheKey))
            assertNull("Tracker MUST clear writtenInitMapKey for revoked OLD_INIT(v=1)", tracker.writtenInitMapKey)
            // Late OLD_INIT(v=1) MUST be rejected by BOTH Queue and Tracker even before onInitSegmentRevoked arrives!
            assertEquals(oldInitEv.sourceScopeRevision, seg41.sourceScopeRevision)
            queue.onInitSegment(
                1L,
                oldInitEv.cacheKey,
                keyKUrl,
                null,
                "OLD_INIT_K|".toByteArray(),
                oldInitEv.sourceScopeRevision,
                1L
            )
            assertNull("Queue MUST reject late OLD_INIT(v=1) after SEG41 floor", queue.channel.tryReceive().getOrNull())
            assertFalse(
                "Tracker MUST reject late OLD_INIT(v=1) after SEG41 floor",
                tracker.cacheInitMap(oldInitEv.cacheKey, "OLD_INIT_K|".toByteArray(), 1L)
            )

            // 5. Release paused onInitSegmentRevoked, then commit FRESH_INIT(v=3) + SEG42
            releaseRevoke.countDown()
            conflictThread.join(3_000L)
            assertFalse(conflictThread.isAlive)
            assertEquals(1, revokedCount.get())

            kPayload = "FRESH_INIT_K|"
            readFully(tee.createDataSource(), buildTestDataSpec(keyKUrl))
            readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/seg42.m4s"))
            assertEquals(2, receivedSegments.size)
            val seg42 = receivedSegments[1]
            assertTrue(
                "SEG42 minRequiredInitCommitVersion (${seg42.minRequiredInitCommitVersion}) MUST be >= ${revokeVer + 1L}",
                seg42.minRequiredInitCommitVersion >= revokeVer + 1L
            )
            // Drain revoke + fresh init + seg42 from queue and verify fresh init is accepted
            var acceptedFreshInit: io.github.kasuganobot.stream.recorder.HlsTapEvent.InitSegment? = null
            while (true) {
                val ev = queue.channel.tryReceive().getOrNull() ?: break
                if (ev is io.github.kasuganobot.stream.recorder.HlsTapEvent.InitSegment) {
                    acceptedFreshInit = ev
                }
            }
            assertNotNull("FRESH_INIT_K MUST pass queue", acceptedFreshInit)
            assertEquals("FRESH_INIT_K|", String(acceptedFreshInit!!.bytes))
            assertTrue(tracker.cacheInitMap(acceptedFreshInit.cacheKey, acceptedFreshInit.bytes, acceptedFreshInit.initCommitVersion))
            assertEquals("FRESH_INIT_K|", String(tracker.getCachedInitMap(acceptedFreshInit.cacheKey)!!))
        }

        // Subcase 2: Evicting >192 revoked init keys preserves monotonic revocation watermark floor
        run {
            val hub = HlsStreamTapHub()
            var activePlaylist = ""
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
                            reqUrl.endsWith(".m4s") -> "SEG|".toByteArray()
                            else -> "INIT|".toByteArray()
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
            val segments = Collections.synchronizedList(ArrayList<HlsTappedSegment>())
            val revokedVersions = Collections.synchronizedMap(HashMap<String, Long>())
            hub.attachListener(
                object : HlsStreamTapListener by NoopHlsTapListener {
                    override fun onInitSegmentRevoked(
                        sourceGeneration: Long,
                        cacheKey: String,
                        sourceScopeRevision: Long,
                        revokedUpToCommitVersion: Long
                    ) {
                        revokedVersions[cacheKey] = revokedUpToCommitVersion
                    }
                    override fun onMediaSegment(segment: HlsTappedSegment) {
                        segments.add(segment)
                    }
                },
                fallbackSourceGeneration = 1L
            )

            // Revoke 200 distinct init keys so rk_1 is evicted from Hub's 192-entry latestRevokedInitCommitVersionByKey
            for (i in 1..200) {
                val initName = "rk_$i.mp4"
                activePlaylist = """
                    #EXTM3U
                    #EXT-X-VERSION:7
                    #EXT-X-TARGETDURATION:2
                    #EXT-X-MEDIA-SEQUENCE:${i * 2}
                    #EXT-X-MAP:URI="$initName"
                    #EXTINF:2.0,
                    $initName
                """.trimIndent()
                readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            }
            val rk1RevokeEntry = revokedVersions.entries.firstOrNull { it.key.contains("rk_1.mp4") }
            assertNotNull("rk_1.mp4 MUST have been revoked", rk1RevokeEntry)
            val rk1RevokeVer = rk1RevokeEntry!!.value

            // Restore rk_1.mp4 WITHOUT re-downloading it, then deliver seg referencing rk_1.mp4
            activePlaylist = """
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-TARGETDURATION:2
                #EXT-X-MEDIA-SEQUENCE:500
                #EXT-X-MAP:URI="rk_1.mp4"
                #EXTINF:2.0,
                seg500.m4s
            """.trimIndent()
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))
            readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/seg500.m4s"))

            assertEquals(1, segments.size)
            assertTrue(
                "Evicted revoked key rk_1 MUST still carry minRequiredInitCommitVersion > $rk1RevokeVer, got ${segments[0].minRequiredInitCommitVersion}",
                segments[0].minRequiredInitCommitVersion > rk1RevokeVer
            )
        }
    }

    @Test
    fun `Round27 P1-2 delayed old init EOF cannot allocate newer initCommitVersion after 2-entry byte cache or 192-entry open-age eviction`() {
        val baseUrl = "https://cdn-r27-p12.example.com/live"
        val playlistUrl = "$baseUrl/index.m3u8"
        val initKUrl = "$baseUrl/k.mp4"

        fun playlistWithInits(vararg initsAndSeqs: Pair<String, Int>): String = buildString {
            appendLine("#EXTM3U")
            appendLine("#EXT-X-VERSION:7")
            appendLine("#EXT-X-TARGETDURATION:2")
            appendLine("#EXT-X-MEDIA-SEQUENCE:${initsAndSeqs.first().second}")
            for ((initName, seq) in initsAndSeqs) {
                appendLine("""#EXT-X-MAP:URI="$initName"""")
                appendLine("#EXTINF:2.0,")
                appendLine("seg$seq.m4s")
            }
        }

        // Subcase 1 (Exact Codex P1-2 repro via TeeingHlsDataSource + 2-entry initSegmentBytesCache eviction by L and M):
        run {
            val hub = HlsStreamTapHub()
            var activePlaylist = playlistWithInits("k.mp4" to 1, "l.mp4" to 2, "m.mp4" to 3)
            val kOpenCount = AtomicInteger(0)
            val oldMidRead = CountDownLatch(1)
            val releaseOld = CountDownLatch(1)
            val factory = DataSource.Factory {
                object : DataSource, ResolvedUrlProvider {
                    private var resUrl: String = ""
                    private var data: ByteArray = ByteArray(0)
                    private var pos: Int = 0
                    private var pauseBeforeEof: Boolean = false
                    override val resolvedUrl: String get() = resUrl
                    override fun addTransferListener(transferListener: TransferListener) = Unit
                    override fun getUri(): Uri? = null
                    override fun open(dataSpec: DataSpec): Long {
                        val reqUrl = TeeingHlsDataSource.extractDataSpecUrl(dataSpec)
                        resUrl = reqUrl
                        pos = 0
                        pauseBeforeEof = false
                        data = when (reqUrl) {
                            playlistUrl -> activePlaylist.toByteArray()
                            initKUrl -> {
                                when (kOpenCount.incrementAndGet()) {
                                    1 -> {
                                        pauseBeforeEof = true
                                        "OLD_K|".toByteArray()
                                    }
                                    2 -> "FRESH_K|".toByteArray()
                                    else -> "BRAND_NEW_K|".toByteArray()
                                }
                            }
                            "$baseUrl/l.mp4" -> "INIT_L|".toByteArray()
                            "$baseUrl/m.mp4" -> "INIT_M|".toByteArray()
                            else -> throw IOException("404: $reqUrl")
                        }
                        return data.size.toLong()
                    }
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        val rem = data.size - pos
                        if (rem <= 0) {
                            if (pauseBeforeEof) {
                                pauseBeforeEof = false
                                oldMidRead.countDown()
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
                        pauseBeforeEof = false
                    }
                }
            }
            val tee = TeeingHlsDataSource.Factory(factory, hub, sourceGeneration = 1L)
            val kInits = Collections.synchronizedList(ArrayList<Pair<Long, String>>())
            val allInitVersions = Collections.synchronizedList(ArrayList<Pair<String, Long>>())
            hub.attachListener(
                object : HlsStreamTapListener by NoopHlsTapListener {
                    override fun onInitSegment(
                        sourceGeneration: Long,
                        cacheKey: String,
                        url: String,
                        byteRange: HlsTapByteRange?,
                        bytes: ByteArray,
                        sourceScopeRevision: Long,
                        initCommitVersion: Long
                    ) {
                        allInitVersions.add(url to initCommitVersion)
                        if (url == initKUrl) {
                            kInits.add(initCommitVersion to String(bytes))
                        }
                    }
                },
                fallbackSourceGeneration = 1L
            )

            // 1. Register k.mp4, l.mp4, m.mp4 in the same scope
            readFully(tee.createDataSource(), buildTestDataSpec(playlistUrl))

            // 2. R_old opens k.mp4 (openOrder = 1) and pauses right before EOF
            val oldThread = Thread {
                readFully(tee.createDataSource(), buildTestDataSpec(initKUrl))
            }
            oldThread.start()
            assertTrue(oldMidRead.await(3, TimeUnit.SECONDS))

            // 3. R_fresh opens k.mp4 (openOrder = 2) and commits FRESH_K (v=1)
            readFully(tee.createDataSource(), buildTestDataSpec(initKUrl))
            assertEquals(listOf(1L to "FRESH_K|"), kInits)

            // 4. Commit L (v=2) and M (v=3) -> EVICTS K from 2-entry initSegmentBytesCache!
            readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/l.mp4"))
            readFully(tee.createDataSource(), buildTestDataSpec("$baseUrl/m.mp4"))
            assertEquals(3, allInitVersions.size)
            assertEquals(3L, allInitVersions.last().second)

            // 5. Release R_old EOF -> MUST be rejected WITHOUT allocating v=4 or emitting OLD_K!
            releaseOld.countDown()
            oldThread.join(3_000L)
            assertFalse(oldThread.isAlive)
            assertEquals(
                "Delayed R_old MUST NEVER overwrite cache or emit OLD_K after 2-entry eviction",
                listOf(1L to "FRESH_K|"),
                kInits
            )
            assertEquals("R_old MUST NOT emit any init event", 3, allInitVersions.size)

            // 6. Verify nextInitCommitVersion was NOT consumed by rejected R_old: next commit gets v=4!
            readFully(tee.createDataSource(), buildTestDataSpec(initKUrl))
            assertEquals(
                "Fresh BRAND_NEW_K MUST receive v=4 (proving rejected R_old allocated NO version)",
                listOf(1L to "FRESH_K|", 4L to "BRAND_NEW_K|"),
                kInits
            )
        }

        // Subcase 2 (No-token direct open-age tracking: survives BOTH 2-entry byte cache eviction AND 192-entry open-age eviction watermark!):
        run {
            val hub = HlsStreamTapHub()
            hub.ensureInitialSourceGeneration(1L)
            val initK = HlsStreamTapHub.RegisteredInitSegment(
                url = initKUrl,
                byteRange = null,
                cacheKey = "scope1#rev:1|$initKUrl",
                sourceScopeRevision = 1L,
                registeredAtPlaylistSeq = 1L
            )
            val kEmissions = Collections.synchronizedList(ArrayList<Pair<Long, String>>())
            hub.attachListener(
                object : HlsStreamTapListener by NoopHlsTapListener {
                    override fun onInitSegment(
                        sourceGeneration: Long,
                        cacheKey: String,
                        url: String,
                        byteRange: HlsTapByteRange?,
                        bytes: ByteArray,
                        sourceScopeRevision: Long,
                        initCommitVersion: Long
                    ) {
                        if (url == initKUrl) {
                            kEmissions.add(initCommitVersion to String(bytes))
                        }
                    }
                },
                fallbackSourceGeneration = 1L
            )

            // 1. Commit FRESH_K at (seq=1, openOrder=2)
            hub.onInitSegmentLoaded(
                sourceGeneration = 1L,
                initSegment = initK,
                bytes = "FRESH_K|".toByteArray(),
                sourceScopeRevision = 1L,
                openStartPlaylistSeq = 1L,
                openOrder = 2L
            )
            assertEquals(listOf(1L to "FRESH_K|"), kEmissions)

            // 2. Commit L (openOrder=3) and M (openOrder=4) -> evicts K from 2-entry initSegmentBytesCache
            for (i in 1..2) {
                val otherUrl = "$baseUrl/lm_$i.mp4"
                hub.onInitSegmentLoaded(
                    sourceGeneration = 1L,
                    initSegment = HlsStreamTapHub.RegisteredInitSegment(
                        url = otherUrl,
                        byteRange = null,
                        cacheKey = "scope1#rev:1|$otherUrl",
                        sourceScopeRevision = 1L,
                        registeredAtPlaylistSeq = 1L
                    ),
                    bytes = "LM_$i|".toByteArray(),
                    sourceScopeRevision = 1L,
                    openStartPlaylistSeq = 1L,
                    openOrder = 2L + i
                )
            }

            // 3. Delayed OLD_K (seq=1, openOrder=1) WITHOUT captureToken -> rejected by latestCommittedInitOpenAgeByKey!
            hub.onInitSegmentLoaded(
                sourceGeneration = 1L,
                initSegment = initK,
                bytes = "OLD_K|".toByteArray(),
                sourceScopeRevision = 1L,
                openStartPlaylistSeq = 1L,
                openOrder = 1L
            )
            assertEquals("latestCommittedInitOpenAgeByKey MUST reject OLD_K after 2-entry cache eviction", 1, kEmissions.size)

            // 4. Commit 200 distinct inits (openOrder=5..204) -> evicts K from 192-entry latestCommittedInitOpenAgeByKey!
            for (i in 1..200) {
                val otherUrl = "$baseUrl/evict_$i.mp4"
                hub.onInitSegmentLoaded(
                    sourceGeneration = 1L,
                    initSegment = HlsStreamTapHub.RegisteredInitSegment(
                        url = otherUrl,
                        byteRange = null,
                        cacheKey = "scope1#rev:1|$otherUrl",
                        sourceScopeRevision = 1L,
                        registeredAtPlaylistSeq = 1L
                    ),
                    bytes = "E_$i|".toByteArray(),
                    sourceScopeRevision = 1L,
                    openStartPlaylistSeq = 1L,
                    openOrder = 4L + i
                )
            }

            // 5. Ancient OLD_K (seq=1, openOrder=1) -> STILL rejected by maxEvictedCommittedInitOpenAge watermark!
            hub.onInitSegmentLoaded(
                sourceGeneration = 1L,
                initSegment = initK,
                bytes = "ANCIENT_K|".toByteArray(),
                sourceScopeRevision = 1L,
                openStartPlaylistSeq = 1L,
                openOrder = 1L
            )
            assertEquals("maxEvictedCommittedInitOpenAge watermark MUST reject ANCIENT_K after 200 evictions", 1, kEmissions.size)

            // 6. Brand-new NEW_K (seq=1, openOrder=250) -> ACCEPTED cleanly!
            hub.onInitSegmentLoaded(
                sourceGeneration = 1L,
                initSegment = initK,
                bytes = "NEW_K|".toByteArray(),
                sourceScopeRevision = 1L,
                openStartPlaylistSeq = 1L,
                openOrder = 250L
            )
            assertEquals(2, kEmissions.size)
            assertEquals("NEW_K|", kEmissions[1].second)
        }
    }

    private object NoopFlvTapListener : FlvStreamTapListener {
        override fun onSourceReset(bootstrap: FlvTapBootstrap) = Unit
        override fun onFlvHeader(sourceGeneration: Long, headerBytes: ByteArray) = Unit
        override fun onFlvTag(
            sourceGeneration: Long,
            raw: ByteArray,
            type: Int,
            timestampMs: Long,
            ptsMs: Long,
            isKeyframe: Boolean,
            isSequenceHeader: Boolean,
            segmentIndex: Int
        ) = Unit
        override fun onTapDetached(reason: String) = Unit
    }

    private object NoopHlsTapListener : HlsStreamTapListener {
        override fun onPlaylistFormatResolved(
            sourceGeneration: Long,
            usesFmp4InitMap: Boolean,
            hasIncompatibleExternalAudio: Boolean,
            sourceScopeRevision: Long
        ) = Unit
        override fun onInitSegment(
            sourceGeneration: Long,
            cacheKey: String,
            url: String,
            byteRange: HlsTapByteRange?,
            bytes: ByteArray,
            sourceScopeRevision: Long,
            initCommitVersion: Long
        ) = Unit
        override fun onMediaSegment(segment: HlsTappedSegment) = Unit
        override fun onTapDetached(reason: String) = Unit
    }
}
