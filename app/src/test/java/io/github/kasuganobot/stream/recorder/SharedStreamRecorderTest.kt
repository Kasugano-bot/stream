package io.github.kasuganobot.stream.recorder

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.model.RecordingState
import io.github.kasuganobot.stream.core.model.StreamCandidateUrl
import io.github.kasuganobot.stream.core.model.StreamFormat
import io.github.kasuganobot.stream.core.model.StreamLine
import io.github.kasuganobot.stream.core.model.StreamQuality
import io.github.kasuganobot.stream.core.platform.FlvStreamTapListener
import io.github.kasuganobot.stream.core.platform.FlvTapAttachment
import io.github.kasuganobot.stream.core.platform.FlvTapBootstrap
import io.github.kasuganobot.stream.core.platform.HlsStreamTapListener
import io.github.kasuganobot.stream.core.platform.HlsTapAttachment
import io.github.kasuganobot.stream.core.platform.LiveStreamTapProvider
import io.github.kasuganobot.stream.core.platform.LiveStreamTapSubscription
import io.github.kasuganobot.stream.player.FlvConstants
import io.github.kasuganobot.stream.player.FlvDemuxer
import io.github.kasuganobot.stream.player.FlvKeyframeHistory
import io.github.kasuganobot.stream.player.FlvTag
import io.github.kasuganobot.stream.player.FlvTagSplicer
import io.github.kasuganobot.stream.player.HlsStreamTapHub
import io.github.kasuganobot.stream.player.ResolvedUrlProvider
import io.github.kasuganobot.stream.player.StreamPlayerController
import io.github.kasuganobot.stream.player.TeeingHlsDataSource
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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import sun.misc.Unsafe
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.Collections
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class SharedStreamRecorderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun slowDiskKeepsTheGoodPrefixAndAudioButOnlyRestartsVideoOnAnAcceptedKeyframe() {
        for (limitTags in listOf(false, true)) {
            val queue = if (limitTags) FlvTapEventQueue(maxMediaTags = 2)
                else FlvTapEventQueue(maxMediaBytes = 40)
            val scratch = ByteArray(64)
            fun video(t: Long, key: Boolean = false, config: Boolean = false) {
                scratch.fill(t.toByte())
                queue.onFlvTagSlice(9, scratch, 3, 20, FlvConstants.TAG_VIDEO, t, t, key, config, 3)
                // The loader reuses its entire buffer as soon as the callback returns.
                scratch.fill(0)
            }
            fun receive(t: Long): FlvTapEvent.Tag {
                val event = queue.channel.tryReceive().getOrThrow() as FlvTapEvent.Tag
                assertEquals(t, event.timestampMs)
                if (event.type == FlvConstants.TAG_VIDEO) {
                    assertEquals(3, event.segmentIndex)
                    assertArrayEquals(ByteArray(20) { t.toByte() }, event.raw)
                }
                queue.onEventConsumed(event)
                return event
            }
            video(1, key = true)
            video(2)
            video(3)
            video(4, key = true) // Still full. This key cannot anchor subsequent pictures.
            assertTrue(queue.consumeOverflowDropped())
            assertTrue(receive(1).isKeyframe)
            video(5)
            video(6, key = true, config = true)
            video(7)
            queue.onFlvTag(9, ByteArray(16), FlvConstants.TAG_AUDIO, 8, 8, false, false)
            receive(2)
            assertTrue(receive(6).isSequenceHeader)
            assertEquals(FlvConstants.TAG_AUDIO, receive(8).type)
            video(9, key = true)
            video(10)
            queue.onFlvTag(9, ByteArray(16), FlvConstants.TAG_AUDIO, 11, 11, false, false)
            assertTrue(queue.consumeOverflowDropped())
            receive(9)
            video(12) // An audio-only loss must not throw away a healthy GOP.
            receive(10)
            receive(12)
            assertEquals(0L, queue.currentQueuedMediaBytes)
            assertEquals(0, queue.currentQueuedMediaTags)
            assertFalse(queue.channel.tryReceive().isSuccess)
        }
    }

    @Test
    fun midStreamFlvSharedTapRebasesToZeroPatchesHeaderSkipsPreKeyframeAndNeverMutatesRaw() {
        val recorderHttpCalls = AtomicInteger(0)
        val failIfCalledFactory = fakeCallFactory { req ->
            recorderHttpCalls.incrementAndGet()
            errorResponse(req, 500)
        }

        val emittedInputSnapshots = ArrayList<Pair<ByteArray, ByteArray>>()
        val activeTapListener = AtomicReference<FlvStreamTapListener?>(null)
        val splicer = FlvTagSplicer(
            enableAvSync = false,
            onHeaderEmitted = { hdr ->
                activeTapListener.get()?.onFlvHeader(1L, hdr)
            },
            onTagEmitted = { tag ->
                val listener = activeTapListener.get()
                if (listener != null) {
                    emittedInputSnapshots.add(tag.raw to tag.raw.copyOf())
                    listener.onFlvTag(
                        sourceGeneration = 1L,
                        raw = tag.raw,
                        type = tag.type,
                        timestampMs = tag.timestampMs,
                        ptsMs = tag.ptsMs,
                        isKeyframe = tag.isKeyframe,
                        isSequenceHeader = tag.isSequenceHeader
                    )
                }
            }
        )

        // Simulate 5 minutes of prior playback through FlvTagSplicer before user clicks Record
        val sps1 = byteArrayOf(0x67, 0x64, 0x00, 0x1F, 0xAC.toByte())
        val pps1 = byteArrayOf(0x68, 0xEB.toByte(), 0xEF.toByte(), 0x20)
        val prePlayBytes = ByteArrayOutputStream().apply {
            // Upstream misdeclares 0x01 (video-only) despite carrying AAC audio
            write(makeFlvHeader(flags = 0x01))
            write(makeRawFlvTag(FlvConstants.TAG_SCRIPT, 0L, byteArrayOf(0x02, 0x00, 0x0A) + "onMetaData".toByteArray()))
            write(makeAvcSeqHeaderTag(0L, sps1, pps1))
            write(makeAacSeqHeaderTag(0L, byteArrayOf(0x12, 0x10)))
            write(makeAvcNaluTag(timestampMs = 299_900L, isKeyframe = true, nalu = byteArrayOf(0x65, 0x01, 0x02)))
            write(makeAacRawTag(timestampMs = 299_920L, marker = 0x10))
        }.toByteArray()
        splicer.processChunk(prePlayBytes, 0, prePlayBytes.size, ByteArrayOutputStream())

        val tapProvider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(
                room: LiveRoom,
                stream: PlayableStream,
                listener: FlvStreamTapListener
            ): FlvTapAttachment {
                activeTapListener.set(listener)
                val sub = SimpleSubscription { activeTapListener.compareAndSet(listener, null) }
                return FlvTapAttachment(sub, splicer.snapshotBootstrap(sourceGeneration = 1L))
            }

            override fun attachHlsTap(
                room: LiveRoom,
                stream: PlayableStream,
                listener: HlsStreamTapListener
            ): HlsTapAttachment? = null
        }

        var recordedFile: File? = null
        val recorder = LiveStreamRecorder(
            callFactory = failIfCalledFactory,
            sinkFactory = createTempSinkFactory { recordedFile = it },
            tapProvider = tapProvider
        )
        val (room, stream) = sampleFlvRoomAndStream()
        recorder.startRecording(room, stream)

        // Feed pre-keyframe P-frame (299_980ms) + audio (299_990ms) -> MUST be skipped,
        // then IDR keyframe at 300_000ms -> ungates at 0ms!
        val liveChunk = ByteArrayOutputStream().apply {
            write(makeAvcNaluTag(timestampMs = 299_980L, isKeyframe = false, nalu = byteArrayOf(0x41, 0x77)))
            write(makeAacRawTag(timestampMs = 299_990L, marker = 0x78))
            write(makeAvcNaluTag(timestampMs = 300_000L, isKeyframe = true, nalu = byteArrayOf(0x65, 0x21, 0x22)))
            write(makeAacRawTag(timestampMs = 300_020L, marker = 0x23))
            write(makeAvcNaluTag(timestampMs = 300_040L, isKeyframe = false, nalu = byteArrayOf(0x41, 0x24)))
        }.toByteArray()
        splicer.processChunk(liveChunk, 0, liveChunk.size, ByteArrayOutputStream())

        awaitBytesAtLeast(recorder, minBytes = 60L)
        recorder.prepareStop()
        val item = recorder.stopRecording()

        assertNotNull(item)
        assertEquals("Expected 0 extra HTTP connections in shared FLV tap mode", 0, recorderHttpCalls.get())
        assertTrue(emittedInputSnapshots.isNotEmpty())
        for ((originalRef, snapshotCopy) in emittedInputSnapshots) {
            assertArrayEquals("Recorder must NEVER mutate player FlvTag.raw in place", snapshotCopy, originalRef)
        }

        val outBytes = recordedFile!!.readBytes()
        assertEquals(0x05, outBytes[4].toInt() and 0xFF)

        val demux = FlvDemuxer()
        demux.push(outBytes)
        assertTrue(demux.skipHeader())
        val parsedTags = drainAllTags(demux)
        // [0: script@0, 1: videoSeq@0, 2: audioSeq@0, 3: keyframe@0, 4: audio@20, 5: inter@40]
        assertEquals(6, parsedTags.size)
        assertEquals(FlvConstants.TAG_SCRIPT, parsedTags[0].type)
        assertEquals(0L, parsedTags[0].timestampMs)
        assertTrue(parsedTags[1].type == FlvConstants.TAG_VIDEO && parsedTags[1].isSequenceHeader)
        assertEquals(0L, parsedTags[1].timestampMs)
        assertTrue(parsedTags[2].type == FlvConstants.TAG_AUDIO && parsedTags[2].isSequenceHeader)
        assertEquals(0L, parsedTags[2].timestampMs)
        assertTrue(parsedTags[3].type == FlvConstants.TAG_VIDEO && parsedTags[3].isKeyframe && !parsedTags[3].isSequenceHeader)
        assertEquals(0L, parsedTags[3].timestampMs)
        assertEquals(20L, parsedTags[4].timestampMs)
        assertArrayEquals(makeAacRawTag(20, 0x23), parsedTags[4].raw)
        assertEquals(40L, parsedTags[5].timestampMs)
    }

    @Test
    fun recordingFlagsFollowActualTracksAndMissingAacConfigIsReported() {
        val video = makeAvcNaluTag(0L, true, byteArrayOf(0x65, 0x33))
        val config = makeAacSeqHeaderTag(0L, byteArrayOf(0x12, 0x10))
        val audio = makeAacRawTag(30L, 0x45)
        fun save(vararg tags: ByteArray): Pair<Int, String?> {
            val file = tempFolder.newFile()
            val tracks = FlvRecordingTracks()
            val header = makeFlvHeader(5)
            val warning = file.outputStream().use { out ->
                out.write(header)
                tracks.header(header)
                for (tag in tags) {
                    out.write(tag)
                    tracks.tag(tag, 0, tag.size, tag[0].toInt(), 0, tag === config)
                }
                tracks.finish(out)
            }
            return file.readBytes()[4].toInt() to warning
        }
        assertEquals(1 to null, save(video))
        assertEquals(4 to null, save(config, audio))
        assertEquals(5 to null, save(video, config, audio))
        assertTrue(save(video, audio).second.orEmpty().contains("AAC"))
        assertTrue(save(video, audio, config).second.orEmpty().contains("AAC"))

        val tracks = FlvRecordingTracks()
        tracks.header(makeFlvHeader(1))
        tracks.tag(config, 0, config.size, 8, 0, true)
        tracks.tag(video, 0, video.size, 9, 900_000, false)
        val pipe = ByteArrayOutputStream()
        assertEquals(null, tracks.finish(pipe))
        tracks.tag(video, 0, video.size, 9, 902_000, false)
        assertTrue(tracks.finish(pipe).orEmpty().contains("没有收到音频帧"))
        tracks.tag(audio, 0, audio.size, 8, 902_023, false)
        assertTrue(tracks.finish(pipe).orEmpty().contains("标记未能更新"))
        assertEquals(0, pipe.size())
    }

    @Test
    fun reopeningSameFlvDuringRecordingSkipsOnlyReplayedMediaAndKeepsFreshInterFrames() {
        val muxer = FlvRecordingMuxer()
        val out = ByteArrayOutputStream()
        val header = makeFlvHeader(0x05)
        val boot = FlvTapBootstrap(1L, header, null, null, null, true, true)
        fun send(raw: ByteArray) {
            val demux = FlvDemuxer()
            demux.push(header)
            demux.push(raw)
            assertTrue(demux.skipHeader())
            val tag = demux.nextTag()!!
            muxer.onFlvTag(1L, raw, tag.type, tag.timestampMs, tag.ptsMs, tag.isKeyframe, tag.isSequenceHeader, out)
        }
        fun segment() {
            muxer.onBootstrap(boot)
            muxer.onFlvHeader(1L, header)
            send(makeAvcNaluTag(50_000L, true, byteArrayOf(0x65, 0x10)))
            send(makeAacRawTag(50_010L, 0x11))
            send(makeAacRawTag(50_031L, 0x12))
            send(makeAvcNaluTag(50_033L, false, byteArrayOf(0x41, 0x13)))
        }
        segment()
        // Re-enabling video can reopen the very same Media3 source at the previous GOP.
        segment()
        send(makeAacRawTag(50_052L, 0x14))
        send(makeAvcNaluTag(50_067L, false, byteArrayOf(0x41, 0x15)))
        send(makeAvcNaluTag(52_000L, true, byteArrayOf(0x65, 0x16)))
        val demux = FlvDemuxer()
        demux.push(out.toByteArray())
        assertTrue(demux.skipHeader())
        assertEquals(listOf(0L, 10L, 31L, 33L, 52L, 67L, 2_000L), drainAllTags(demux).map { it.timestampMs })

        // Same Media3 generation, new upstream clock. Rebase instead of clamping each tag to +1ms.
        muxer.onBootstrap(boot)
        muxer.onFlvHeader(1L, header)
        send(makeAvcNaluTag(0L, true, byteArrayOf(0x65, 0x20)))
        send(makeAacRawTag(21L, 0x21))
        send(makeAvcNaluTag(33L, false, byteArrayOf(0x41, 0x22)))
        val rebased = FlvDemuxer()
        rebased.push(out.toByteArray())
        assertTrue(rebased.skipHeader())
        assertEquals(listOf(2033L, 2054L, 2066L), drainAllTags(rebased).takeLast(3).map { it.timestampMs })
    }

    @Test
    fun flvBridgeSkipsThreeRepeatedGopsEvenWhenCdnRewritesSeiAndKeepsFreshAudioAndVideo() {
        val header = makeFlvHeader(0x05)
        val seq = makeAvcSeqHeaderTag(0, byteArrayOf(0x67, 0x42, 0, 31), byteArrayOf(0x68, 1))
        val boot = FlvTapBootstrap(1, header, null, seq, null, true, true)
        val gaps = mutableListOf<Long>()
        val muxer = FlvRecordingMuxer { gaps.add(it) }
        val out = ByteArrayOutputStream()
        fun send(gen: Long, raw: ByteArray) {
            val reader = FlvDemuxer()
            reader.push(header)
            reader.push(raw)
            assertTrue(reader.skipHeader())
            val tag = reader.nextTag()!!
            muxer.onFlvTag(gen, raw, tag.type, tag.timestampMs, tag.ptsMs, tag.isKeyframe, tag.isSequenceHeader, out)
        }
        fun key(ts: Long, metadata: Byte, frame: Byte) = makeRawFlvTag(
            FlvConstants.TAG_VIDEO, ts, byteArrayOf(
                0x17, 1, 0, 0, 0,
                0, 0, 0, 2, 0x06, metadata,
                0, 0, 0, 2, 0x65, frame
            )
        )
        fun snapshot(): List<FlvTag> {
            val demux = FlvDemuxer()
            demux.push(out.toByteArray())
            assertTrue(demux.skipHeader())
            return drainAllTags(demux).filterNot { it.isSequenceHeader }
        }
        muxer.onBootstrap(boot)
        send(1, key(11_048_220, 1, 10))
        // The independent pull starts during the previous GOP and can supply its unseen tail.
        send(-1, key(11_048_220, 2, 10))
        send(-1, makeAvcNaluTag(11_048_237, false, byteArrayOf(0x41, 11)))
        send(-1, key(11_050_205, 2, 12))
        send(-1, key(11_052_190, 2, 13))
        send(-1, key(11_054_176, 2, 14))
        send(-1, makeAvcNaluTag(11_056_094, false, byteArrayOf(0x41, 15)))
        send(-1, makeAacRawTag(11_056_100, 16))
        val sizeBefore = out.size()
        // On resume the actual player can deliver both an attachment and an open reset.
        val resumed = FlvTapBootstrap(6, header, null, seq, null, true, true)
        muxer.onBootstrap(resumed)
        muxer.onBootstrap(resumed)
        send(6, key(11_050_205, 3, 12))
        send(6, makeAacRawTag(11_050_226, 17))
        send(6, key(11_052_190, 3, 13))
        send(6, key(11_054_176, 3, 14))
        send(6, makeAvcNaluTag(11_056_094, false, byteArrayOf(0x41, 15)))
        send(6, makeAacRawTag(11_056_100, 16))
        assertEquals("Replayed video and audio must not be recorded twice", sizeBefore, out.size())
        send(6, makeAvcNaluTag(11_056_111, false, byteArrayOf(0x41, 18)))
        send(6, makeAacRawTag(11_056_123, 19))
        send(6, key(11_056_161, 3, 20))
        assertEquals(
            listOf(0L, 17L, 1985L, 3970L, 5956L, 7874L, 7880L, 7891L, 7903L, 7941L),
            snapshot().map { it.timestampMs }
        )
        assertTrue(gaps.isEmpty())
    }

    @Test
    fun renewingFlvInPlaceTrimsAllConfirmedDuplicatesBeforeForwardingToPlaybackAndRecording() {
        verifyInPlaceRenewal(replay = true, gap = false)
    }

    @Test
    fun renewingFlvAfterAnOutageCompactsTheRecordingOnlyAtTheActualSegmentBoundary() {
        verifyInPlaceRenewal(replay = true, gap = true)
        verifyInPlaceRenewal(replay = false, gap = true)
    }

    @Test
    fun playbackGapCompactionPreservesTheRecordingTapClockAndOutageReport() {
        verifyInPlaceRenewal(replay = true, gap = true, compactPlaybackGaps = true)
        verifyInPlaceRenewal(replay = false, gap = true, compactPlaybackGaps = true)
        verifyInPlaceRenewal(replay = true, gap = false, compactPlaybackGaps = true)
    }

    private fun verifyInPlaceRenewal(replay: Boolean, gap: Boolean, compactPlaybackGaps: Boolean = false) {
        val header = makeFlvHeader(0x05)
        val seq = makeAvcSeqHeaderTag(0L, byteArrayOf(0x67, 0x42, 0, 31), byteArrayOf(0x68, 1))
        val audio = makeAacSeqHeaderTag(0L, byteArrayOf(0x12, 0x10))
        fun key(ts: Long, metadata: Byte, frame: Byte) = makeRawFlvTag(
            FlvConstants.TAG_VIDEO, ts, byteArrayOf(
                0x17, 1, 0, 0, 0, 0, 0, 0, 2, 0x06, metadata, 0, 0, 0, 2, 0x65, frame
            )
        )
        fun segment(metadata: Byte) = header + seq + audio +
            key(10_000, metadata, 0x18) + makeAacRawTag(10_012, 0x11) +
            seq + key(12_000, metadata, 0x19) + makeAacRawTag(12_012, 0x12) +
            seq + key(14_000, metadata, 0x20) + makeAacRawTag(14_012, 0x13) +
            makeAvcNaluTag(14_033, false, byteArrayOf(0x41, 0x21))
        val recorded = ByteArrayOutputStream()
        val playback = ByteArrayOutputStream()
        val tapped = mutableListOf<Long>()
        val gaps = mutableListOf<Long>()
        val muxer = FlvRecordingMuxer { gaps.add(it) }
        val queue = FlvTapEventQueue()
        lateinit var splicer: FlvTagSplicer
        splicer = FlvTagSplicer(
            compactPlaybackGaps = compactPlaybackGaps,
            onHeaderEmitted = { muxer.onFlvHeader(1L, it) },
            onTagEmitted = { tag ->
                queue.onFlvTag(
                    1L, tag.raw, tag.type, tag.timestampMs, tag.ptsMs, tag.isKeyframe,
                    tag.isSequenceHeader, splicer.segmentIndex
                )
                val event = queue.channel.tryReceive().getOrThrow() as FlvTapEvent.Tag
                if (!event.isSequenceHeader) tapped += event.timestampMs
                muxer.onFlvTag(
                    event.sourceGeneration, event.raw, event.type, event.timestampMs, event.ptsMs,
                    event.isKeyframe, event.isSequenceHeader, recorded, event.segmentIndex
                )
                queue.onEventConsumed(event)
            }
        )
        splicer.processChunk(segment(1), out = playback)
        splicer.beginContinuationSegment()
        val before = recorded.size()
        splicer.processChunk(if (replay) segment(2) else header + seq + audio, out = playback)
        assertEquals(before, recorded.size())
        val fresh = if (gap) {
            key(25_144, 2, 0x24) + makeAacRawTag(25_156, 0x14) + key(27_144, 2, 0x25)
        } else {
            makeAacRawTag(14_035, 0x14) +
                makeAvcNaluTag(14_066, false, byteArrayOf(0x41, 0x22)) +
                key(16_000, 2, 0x24)
        }
        splicer.processChunk(fresh, out = playback)
        fun times(out: ByteArrayOutputStream): List<Long> {
            val reader = FlvDemuxer()
            reader.push(out.toByteArray())
            assertTrue(reader.skipHeader())
            return drainAllTags(reader).filterNot { it.isSequenceHeader }.map { it.timestampMs }
        }
        val original = listOf(0L, 12L, 2000L, 2012L, 4000L, 4012L, 4033L)
        val smooth = listOf(4035L, 4066L, 6000L)
        val source = original + if (gap) listOf(15144L, 15156L, 17144L) else smooth
        val saved = original + if (gap) listOf(4066L, 4078L, 6066L) else smooth
        assertEquals(source.map { it + 10_000L }, tapped)
        assertEquals(if (compactPlaybackGaps) saved else source, times(playback).map { it - 10_000L })
        assertEquals(saved, times(recorded))
        assertEquals(saved.last(), muxer.outputDurationMs)
        assertEquals(if (gap) listOf(11_111L) else emptyList<Long>(), gaps)
    }

    @Test
    fun flvQuickReopenCanReplayMultipleGopsBeforeAnIndependentConnectionStarts() {
        val muxer = FlvRecordingMuxer()
        val out = ByteArrayOutputStream()
        fun send(gen: Long, ts: Long, frame: Byte, key: Boolean = true) {
            val raw = makeAvcNaluTag(ts, key, byteArrayOf(if (key) 0x65 else 0x41, frame))
            muxer.onFlvTag(gen, raw, FlvConstants.TAG_VIDEO, ts, ts, key, false, out)
        }
        fun replay(gen: Long) {
            send(gen, 10_000, 1)
            send(gen, 14_000, 2)
            send(gen, 18_000, 3)
            send(gen, 20_500, 4, false)
        }
        replay(1)
        replay(2)
        send(2, 20_533, 5, false)
        val reader = FlvDemuxer()
        reader.push(out.toByteArray())
        assertTrue(reader.skipHeader())
        assertEquals(listOf(0L, 4000L, 8000L, 10500L, 10533L), drainAllTags(reader).map { it.timestampMs })
        assertEquals(10533L, muxer.outputDurationMs)
    }

    @Test
    fun flvTrimmedReplayStillChecksForMissingTimeOnceWithEitherTrackFirst() {
        for ((audioFirst, gap) in listOf(false to 11_111L, true to 13_500L, true to -5L)) {
            val gaps = mutableListOf<Long>()
            val muxer = FlvRecordingMuxer { gaps.add(it) }
            val out = ByteArrayOutputStream()
            fun v(gen: Long, ts: Long, key: Boolean) {
                val raw = makeAvcNaluTag(ts, key, byteArrayOf(if (key) 0x65 else 0x41, 0x31))
                muxer.onFlvTag(gen, raw, FlvConstants.TAG_VIDEO, ts, ts, key, false, out)
            }
            fun a(gen: Long, ts: Long) {
                muxer.onFlvTag(gen, makeAacRawTag(ts, 0x12), FlvConstants.TAG_AUDIO, ts, ts, false, false, out)
            }
            v(1, 10_000, true)
            a(1, 10_480)
            v(1, 10_500, false)
            v(-1, 10_000, true)
            a(-1, 10_480)
            v(-1, 10_500, false)
            val start = 10_500L + gap
            if (audioFirst) {
                a(-1, start)
                v(-1, start + 20L, true)
            } else {
                v(-1, start, true)
                a(-1, start + 20L)
            }
            val reader = FlvDemuxer()
            reader.push(out.toByteArray())
            assertTrue(reader.skipHeader())
            val expected = if (gap > 0) listOf(533L, 553L) else listOf(495L, 515L)
            assertEquals(listOf(0L, 480L, 500L) + expected, drainAllTags(reader).map { it.timestampMs })
            assertEquals(if (gap > 0) listOf(gap) else emptyList(), gaps)
        }
    }

    @Test
    fun hevcHandoffRealignsTwoIndependentClockResetsWithoutReplayingSoundOrPictures() {
        val muxer = FlvRecordingMuxer()
        val out = ByteArrayOutputStream()
        fun key(gen: Long, time: Long, n: Byte) {
            val raw = makeRawFlvTag(9, time, byteArrayOf(0x1c, 1, 0, 0, 0) + ByteArray(256) { n })
            muxer.onFlvTag(gen, raw, 9, time, time, true, false, out)
        }
        fun audio(gen: Long, time: Long, n: Byte) {
            val raw = makeRawFlvTag(8, time, byteArrayOf(0xaf.toByte(), 1) + ByteArray(48) { n })
            muxer.onFlvTag(gen, raw, 8, time, time, false, false, out)
        }
        fun segment(gen: Long, time: Long, n: Byte) {
            key(gen, time, n)
            audio(gen, time + 6, n)
        }
        segment(1, 18_000, 1)
        segment(1, 21_000, 2)
        audio(1, 22_016, 3)
        val first = out.size()
        segment(-1, 0, 1)
        segment(-1, 3_000, 2)
        audio(-1, 4_016, 3)
        assertEquals(first, out.size())
        audio(-1, 4_037, 4)
        segment(-1, 6_000, 5)
        segment(-1, 9_000, 6)
        val second = out.size()
        segment(2, 0, 5)
        segment(2, 3_000, 6)
        assertEquals(second, out.size())
        audio(2, 3_027, 7)
        assertEquals(2, muxer.tracks.clockRealignments)
        assertEquals(9_027L, muxer.outputDurationMs)
        val reader = FlvDemuxer()
        reader.push(out.toByteArray())
        assertTrue(reader.skipHeader())
        val tags = drainAllTags(reader)
        assertEquals(listOf(0L, 3000L, 6000L, 9000L), tags.filter { it.type == 9 }.map { it.timestampMs })
        assertEquals((1..7).toList(), tags.filter { it.type == 8 }.map { it.raw[13].toInt() })
    }

    @Test
    fun clockRestartWithRepeatedPictureRetainsNewVoiceOrUnconfirmedLastFrame() {
        for (scenario in listOf("different voice", "different timing", "same inter frame", "stop", "another source")) {
            val muxer = FlvRecordingMuxer()
            val out = ByteArrayOutputStream()
            fun video(gen: Long, time: Long) {
                val raw = makeAvcNaluTag(time, true, ByteArray(256) { 0x65 })
                muxer.onFlvTag(gen, raw, 9, time, time, true, false, out)
            }
            fun audio(gen: Long, time: Long, n: Byte) {
                val raw = makeRawFlvTag(8, time, byteArrayOf(0xaf.toByte(), 1) + ByteArray(48) { n })
                muxer.onFlvTag(gen, raw, 8, time, time, false, false, out)
            }
            fun inter(gen: Long, time: Long) {
                val raw = makeAvcNaluTag(time, false, ByteArray(64) { 0x41 })
                muxer.onFlvTag(gen, raw, 9, time, time, false, false, out)
            }
            video(1, 8_000)
            if (scenario == "same inter frame") inter(1, 8_003)
            audio(1, 8_007, 2)
            video(-1, 0)
            when (scenario) {
                "different voice" -> audio(-1, 7, 3)
                "different timing" -> audio(-1, 17, 2)
                "same inter frame" -> {
                    inter(-1, 3)
                    audio(-1, 7, 3)
                }
                "another source" -> muxer.onFlvHeader(3, makeFlvHeader(5))
                else -> muxer.flushPendingKey()
            }
            assertEquals(scenario, 0, muxer.tracks.clockRealignments)
            val reader = FlvDemuxer()
            reader.push(out.toByteArray())
            assertTrue(reader.skipHeader())
            val tags = drainAllTags(reader)
            assertEquals(scenario, 2, tags.count { it.type == 9 && it.isKeyframe })
            if (scenario == "different voice" || scenario == "same inter frame") {
                assertEquals(listOf(2, 3), tags.filter { it.type == 8 }.map { it.raw[13].toInt() })
            }
        }
    }

    @Test
    fun flvClockRestartDoesNotLoseTheFirstKeyframeWhenOldSourceRanLessThanTenSeconds() {
        val muxer = FlvRecordingMuxer()
        val out = ByteArrayOutputStream()
        for ((gen, ts) in listOf(1L to 8000L, 2L to 0L)) {
            val raw = makeAvcNaluTag(ts, true, byteArrayOf(0x65, 0x11))
            muxer.onFlvTag(gen, raw, FlvConstants.TAG_VIDEO, ts, ts, true, false, out)
        }
        val reader = FlvDemuxer()
        reader.push(out.toByteArray())
        assertTrue(reader.skipHeader())
        assertEquals(listOf(0L, 33L), drainAllTags(reader).map { it.timestampMs })
    }

    @Test
    fun flvConnectionGapIsReportedAndRemovedFromTheOutputTimelineOnlyOnHandover() {
        val gaps = mutableListOf<Long>()
        val muxer = FlvRecordingMuxer { gaps.add(it) }
        val out = ByteArrayOutputStream()
        fun send(gen: Long, ts: Long, frame: Byte) {
            val raw = makeAvcNaluTag(ts, true, byteArrayOf(0x65, frame))
            muxer.onFlvTag(gen, raw, FlvConstants.TAG_VIDEO, ts, ts, true, false, out)
        }
        send(1, 10_000, 1)
        send(1, 12_000, 2)
        send(-1, 23_111, 3)
        send(-1, 25_111, 4)
        send(2, 25_178, 5)
        // Reusing a picture at a new timestamp should not discard a genuinely repeated scene.
        send(2, 25_211, 5)
        val reader = FlvDemuxer()
        reader.push(out.toByteArray())
        assertTrue(reader.skipHeader())
        assertEquals(listOf(0L, 2000L, 2033L, 4033L, 4100L, 4133L), drainAllTags(reader).map { it.timestampMs })
        assertEquals(listOf(11_111L), gaps)
    }

    @Test
    fun flvFingerprintRequiresMatchingDtsAndAllSlicesAndFallsBackOnBadLengths() {
        val window = FlvKeyframeHistory()
        val seq = makeAvcSeqHeaderTag(0L, byteArrayOf(0x67, 0x42, 0, 31), byteArrayOf(0x68, 1))
        fun fingerprint(slice: Byte, size: Byte) = window.fingerprint(
            makeRawFlvTag(FlvConstants.TAG_VIDEO, 80_000L, byteArrayOf(
                0x17, 1, 0, 0, 0,
                0, 0, 0, 2, 0x65, 7,
                0, 0, 0, size, 0x65, slice
            )), seq
        )
        val original = fingerprint(11, 2)
        window.record(80_000, original)
        assertEquals(FlvKeyframeHistory.Match.NONE, window.match(80_001, original))
        assertEquals(FlvKeyframeHistory.Match.NONE, window.match(80_000, fingerprint(12, 2)))
        assertEquals(FlvKeyframeHistory.Match.NONE, window.match(80_000, fingerprint(11, 127)))
        assertEquals(FlvKeyframeHistory.Match.NONE, window.match(80_000, fingerprint(11, 0)))
        repeat(40) { window.record(81_000L + it, original) }
        assertEquals(FlvKeyframeHistory.Match.NONE, window.match(80_000, original))
        assertEquals(FlvKeyframeHistory.Match.EARLIER, window.match(81_037, original))
        assertEquals(FlvKeyframeHistory.Match.LATEST, window.match(81_039, original))
        window.clear()
        assertEquals(FlvKeyframeHistory.Match.NONE, window.match(81_039, original))
    }

    @Test
    fun flvSharedTapHandlesSourceResetTimestampResetAndInjectsChangedInBandAvcSpsPps() {
        val recorderHttpCalls = AtomicInteger(0)
        val listenerRef = AtomicReference<FlvStreamTapListener?>(null)

        val sps1 = byteArrayOf(0x67, 0x42, 0x00, 0x1E, 0x99.toByte())
        val pps1 = byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
        val sps2 = byteArrayOf(0x67, 0x64, 0x00, 0x2A, 0xAD.toByte(), 0x01)
        val pps2 = byteArrayOf(0x68, 0xEE.toByte(), 0x3C, 0xB0.toByte())

        val initialBootstrap = FlvTapBootstrap(
            sourceGeneration = 1L,
            flvHeaderBytes = makeFlvHeader(0x05),
            scriptTagRaw = null,
            videoSeqHeaderTagRaw = makeAvcSeqHeaderTag(0L, sps1, pps1),
            audioSeqHeaderTagRaw = makeAacSeqHeaderTag(0L, byteArrayOf(0x12, 0x10)),
            hasVideoTrack = true,
            hasAudioTrack = true
        )

        val tapProvider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(
                room: LiveRoom,
                stream: PlayableStream,
                listener: FlvStreamTapListener
            ): FlvTapAttachment {
                listenerRef.set(listener)
                return FlvTapAttachment(SimpleSubscription { listenerRef.set(null) }, initialBootstrap)
            }

            override fun attachHlsTap(
                room: LiveRoom,
                stream: PlayableStream,
                listener: HlsStreamTapListener
            ): HlsTapAttachment? = null
        }

        var recordedFile: File? = null
        val recorder = LiveStreamRecorder(
            callFactory = fakeCallFactory { req ->
                recorderHttpCalls.incrementAndGet()
                errorResponse(req, 500)
            },
            sinkFactory = createTempSinkFactory { recordedFile = it },
            tapProvider = tapProvider
        )
        val (room, stream) = sampleFlvRoomAndStream()
        recorder.startRecording(room, stream)

        val listener = listenerRef.get()!!
        emitRawTagToListener(listener, 1L, makeAvcNaluTag(5_000L, isKeyframe = true, nalu = byteArrayOf(0x65, 0x10)))
        emitRawTagToListener(listener, 1L, makeAacRawTag(5_020L, marker = 0x11))
        emitRawTagToListener(listener, 1L, makeAvcNaluTag(5_040L, isKeyframe = false, nalu = byteArrayOf(0x41, 0x12)))

        // Quality switch -> generation 2 resets timestamps to 0 and changes AVC SPS/PPS
        val gen2SeqRaw = makeAvcSeqHeaderTag(0L, sps2, pps2)
        listener.onSourceReset(
            FlvTapBootstrap(
                sourceGeneration = 2L,
                flvHeaderBytes = makeFlvHeader(0x05),
                scriptTagRaw = null,
                videoSeqHeaderTagRaw = gen2SeqRaw,
                audioSeqHeaderTagRaw = makeAacSeqHeaderTag(0L, byteArrayOf(0x12, 0x10)),
                hasVideoTrack = true,
                hasAudioTrack = true
            )
        )
        // Pre-keyframe P-frame in gen 2 must be dropped
        emitRawTagToListener(listener, 2L, makeAvcNaluTag(10L, isKeyframe = false, nalu = byteArrayOf(0x41, 0x55)))
        val gen2KeyRaw = makeAvcNaluTag(20L, isKeyframe = true, nalu = byteArrayOf(0x65, 0x66, 0x67))
        val gen2KeySnapshot = gen2KeyRaw.copyOf()
        emitRawTagToListener(listener, 2L, gen2KeyRaw)
        emitRawTagToListener(listener, 2L, makeAacRawTag(40L, marker = 0x68))

        awaitBytesAtLeast(recorder, minBytes = 120L)
        recorder.prepareStop()
        assertNotNull(recorder.stopRecording())
        assertEquals(0, recorderHttpCalls.get())
        assertArrayEquals("Gen-2 keyframe raw buffer must not be mutated", gen2KeySnapshot, gen2KeyRaw)

        val demux = FlvDemuxer()
        demux.push(recordedFile!!.readBytes())
        assertTrue(demux.skipHeader())
        val tags = drainAllTags(demux)

        // Expected: [vidSeq1@0, audSeq1@0, key1@0, aud1@20, inter1@40, vidSeq2@73, key2(with in-band SPS2/PPS2)@73, aud2@93]
        assertEquals(listOf(0L, 0L, 0L, 20L, 40L, 73L, 73L, 93L), tags.map { it.timestampMs })
        assertTrue(tags[5].type == FlvConstants.TAG_VIDEO && tags[5].isSequenceHeader)
        val switchedKey = tags[6]
        assertTrue(switchedKey.isKeyframe && !switchedKey.isSequenceHeader)

        val expectedInBand = FlvTagSplicer.parseAvcInBandSpsPps(gen2SeqRaw.copyOfRange(11, gen2SeqRaw.size - 4))!!
        val switchedNaluRegion = switchedKey.raw.copyOfRange(16, 16 + expectedInBand.size)
        assertArrayEquals("Switched keyframe must carry in-band SPS2/PPS2 NALUs", expectedInBand, switchedNaluRegion)
    }

    @Test
    fun stalledActiveFlvTapCannotKeepAFailedBridgeAliveByRepeatingOnlyHeaders() {
        val calls = AtomicInteger()
        val listenerRef = AtomicReference<FlvStreamTapListener>()
        fun bootstrap(gen: Long) = FlvTapBootstrap(gen, makeFlvHeader(5), null, null, null, true, true)
        val provider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream) = true
            override fun attachFlvTap(
                room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener
            ): FlvTapAttachment {
                listenerRef.set(listener)
                return FlvTapAttachment(SimpleSubscription {}, bootstrap(1))
            }
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener) = null
        }
        val recorder = LiveStreamRecorder(
            callFactory = fakeCallFactory { calls.incrementAndGet(); errorResponse(it, 503) },
            sinkFactory = createTempSinkFactory {},
            tapProvider = provider
        )
        val (room, stream) = sampleFlvRoomAndStream()
        try {
            assertTrue(recorder.flvTapSilenceTimeoutMs > StreamPlayerController.LOAD_CONTROL_MAX_BUFFER_MS)
            recorder.flvTapSilenceTimeoutMs = 1_500L
            recorder.startRecording(room, stream)
            val listener = listenerRef.get()
            emitRawTagToListener(listener, 1, makeAvcNaluTag(1000, true, byteArrayOf(0x65, 1)))
            emitRawTagToListener(listener, 1, makeAacRawTag(1020, 4))
            awaitBytesAtLeast(recorder, 30)
            assertEquals(0, calls.get())
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            var generation = 1L
            while (recorder.isRecording && System.nanoTime() < deadline) {
                listener.onSourceReset(bootstrap(++generation))
                Thread.sleep(100)
            }
            assertFalse(recorder.isRecording)
            assertEquals(1, calls.get())
            val saved = recorder.state.value as RecordingState.Saved
            assertTrue(saved.isPartial)
            assertTrue(saved.item.sizeBytes >= 30L)
        } finally {
            recorder.release()
        }
    }

    @Test
    fun flvPauseHybridStandaloneBridgeClosesSocketOnResumeAndProducesSingleValidFlv() {
        val standaloneHttpCalls = AtomicInteger(0)
        val request = AtomicReference<Request?>()
        val activeRoute = AtomicReference<PlayableStream?>()
        val standaloneSocketClosed = AtomicBoolean(false)
        val pipedOut = PipedOutputStream()
        val pipedIn = object : PipedInputStream(pipedOut, 64 * 1024) {
            override fun close() {
                standaloneSocketClosed.set(true)
                super.close()
            }
        }

        val sps = byteArrayOf(0x67, 0x64, 0x00, 0x1F, 0xAC.toByte())
        val pps = byteArrayOf(0x68, 0xEB.toByte(), 0xEF.toByte(), 0x20)

        val callFactory = fakeCallFactory { req ->
            request.set(req)
            standaloneHttpCalls.incrementAndGet()
            val body = pipedIn.source().buffer().asResponseBody("video/x-flv".toMediaType(), -1L)
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body)
                .build()
        }

        val activelyStreaming = AtomicBoolean(true)
        val listenerRef = AtomicReference<FlvStreamTapListener?>(null)
        val bootstrap = FlvTapBootstrap(
            sourceGeneration = 1L,
            flvHeaderBytes = makeFlvHeader(0x05),
            scriptTagRaw = null,
            videoSeqHeaderTagRaw = makeAvcSeqHeaderTag(0L, sps, pps),
            audioSeqHeaderTagRaw = makeAacSeqHeaderTag(0L, byteArrayOf(0x12, 0x10)),
            hasVideoTrack = true,
            hasAudioTrack = true
        )

        val tapProvider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean =
                activelyStreaming.get()

            override fun attachFlvTap(
                room: LiveRoom,
                stream: PlayableStream,
                listener: FlvStreamTapListener
            ): FlvTapAttachment {
                listenerRef.set(listener)
                return FlvTapAttachment(SimpleSubscription { listenerRef.compareAndSet(listener, null) }, bootstrap, activeRoute::get)
            }

            override fun attachHlsTap(
                room: LiveRoom,
                stream: PlayableStream,
                listener: HlsStreamTapListener
            ): HlsTapAttachment? = null
        }

        var recordedFile: File? = null
        val recorder = LiveStreamRecorder(
            callFactory = callFactory,
            sinkFactory = createTempSinkFactory { recordedFile = it },
            tapProvider = tapProvider
        )
        val (room, stream) = sampleFlvRoomAndStream()
        recorder.startRecording(room, stream)

        // Phase 1: Shared tap (0 HTTP calls)
        val listener = listenerRef.get()!!
        emitRawTagToListener(listener, 1L, makeAvcNaluTag(10_000L, isKeyframe = true, nalu = byteArrayOf(0x65, 0x01)))
        emitRawTagToListener(listener, 1L, makeAacRawTag(10_020L, marker = 0x02))
        awaitBytesAtLeast(recorder, minBytes = 40L)
        assertEquals(0, standaloneHttpCalls.get())

        // Phase 2: the line changed after recording started. Both URLs can still return 200.
        val alternate = StreamCandidateUrl(
            StreamLine("hs", "HS"), "https://hs.example.org/live.flv", StreamFormat.FLV, mapOf("X-Route" to "B")
        )
        activeRoute.set(stream.copy(
            url = alternate.url, currentLine = alternate.line, candidateUrls = listOf(alternate)
        ))
        activelyStreaming.set(false)
        val connectDeadline = System.currentTimeMillis() + 3_500L
        while (standaloneHttpCalls.get() == 0 && System.currentTimeMillis() < connectDeadline) {
            Thread.sleep(25L)
        }
        assertEquals("Expected standalone fallback connection while paused", 1, standaloneHttpCalls.get())
        assertEquals(alternate.url, request.get()?.url?.toString())
        assertEquals("B", request.get()?.header("X-Route"))

        val bytesBeforeBridge = recorder.activeBytesWritten
        assertTrue(bytesBeforeBridge > 0L)
        pipedOut.write(makeFlvHeader(0x05))
        pipedOut.write(makeAvcSeqHeaderTag(0L, sps, pps))
        pipedOut.write(makeAacSeqHeaderTag(0L, byteArrayOf(0x12, 0x10)))
        pipedOut.write(makeAvcNaluTag(12_000L, isKeyframe = true, nalu = byteArrayOf(0x65, 0x31)))
        pipedOut.write(makeAacRawTag(12_020L, marker = 0x32))
        pipedOut.flush()

        awaitCondition(timeoutMs = 2_000L) {
            recorder.activeBytesWritten > bytesBeforeBridge + 30L
        }
        val bytesAfterBridge = recorder.activeBytesWritten
        assertTrue(bytesAfterBridge > bytesBeforeBridge)

        // READY, sequence headers, audio, and a P-frame are not a safe handoff point.
        activelyStreaming.set(true)
        listener.onSourceReset(FlvTapBootstrap(2, makeFlvHeader(5), null, null, null, true, true))
        emitRawTagToListener(listener, 2L, makeAacRawTag(12_040L, marker = 0x50))
        emitRawTagToListener(listener, 2L, makeAvcNaluTag(12_060L, false, byteArrayOf(0x41, 0x51)))
        val barrier = FlvTapEvent.SyncBarrier()
        assertTrue((listener as FlvTapEventQueue).channel.trySend(barrier).isSuccess)
        awaitCondition { barrier.done.isCompleted }
        assertTrue(barrier.done.isCompleted)
        assertFalse(standaloneSocketClosed.get())
        pipedOut.write(makeAacRawTag(12_080L, marker = 0x33))
        pipedOut.flush()
        awaitCondition { recorder.activeBytesWritten > bytesAfterBridge }
        assertTrue(recorder.activeBytesWritten > bytesAfterBridge)

        // Phase 3: hand back on the first decodable shared picture.
        emitRawTagToListener(listener, 2L, makeAvcNaluTag(15_000L, isKeyframe = true, nalu = byteArrayOf(0x65, 0x41)))
        emitRawTagToListener(listener, 2L, makeAacRawTag(15_020L, marker = 0x42))

        awaitCondition(timeoutMs = 2_000L) { standaloneSocketClosed.get() }
        assertTrue("Standalone HTTP-FLV socket must close on tap resume", standaloneSocketClosed.get())

        awaitCondition(timeoutMs = 2_000L) {
            recorder.activeBytesWritten > bytesAfterBridge + 20L
        }

        recorder.prepareStop()
        val saved = recorder.stopRecording()
        assertNotNull(saved)
        quietlyClose(pipedOut)

        val demux = FlvDemuxer()
        demux.push(recordedFile!!.readBytes())
        assertTrue(demux.skipHeader())
        val allTags = drainAllTags(demux)
        val mediaTags = allTags.filter { !it.isSequenceHeader }
        assertEquals("Expected 7 media tags across Tap -> Standalone -> Tap", 7, mediaTags.size)
        assertEquals(listOf(2, 0x32, 0x33, 0x42), mediaTags.filter { it.type == FlvConstants.TAG_AUDIO }
            .map { it.raw[13].toInt() })

        var prevVideoTs = -1L
        var prevAudioTs = -1L
        for (t in mediaTags) {
            if (t.type == FlvConstants.TAG_VIDEO) {
                assertTrue("Video timestamps must be strictly monotonic", t.timestampMs > prevVideoTs)
                prevVideoTs = t.timestampMs
            } else if (t.type == FlvConstants.TAG_AUDIO) {
                assertTrue("Audio timestamps must be strictly monotonic", t.timestampMs > prevAudioTs)
                prevAudioTs = t.timestampMs
            }
        }
    }

    @Test
    fun originalGopSurvivesSpeculativeHttpWhileAReopenedSourceStillRequiresAKeyframe() {
        for (scenario in listOf("pending-http", "config-only", "reset-and-failure", "reset-and-stop")) {
            val playing = AtomicBoolean(true)
            val blocked = CountDownLatch(1)
            val finish = CountDownLatch(1)
            val ended = CountDownLatch(1)
            val asc = makeAacSeqHeaderTag(0, byteArrayOf(0x12, 0x10))
            val bootstrap = FlvTapBootstrap(1, makeFlvHeader(5), null, null, asc, true, true)
            val source = object : java.io.ByteArrayInputStream(makeFlvHeader(5) + asc + makeAacRawTag(20, 99)) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    val n = super.read(b, off, len)
                    if (n < 0) {
                        blocked.countDown()
                        finish.await(6, TimeUnit.SECONDS)
                    }
                    return n
                }
                override fun close() {
                    finish.countDown()
                    ended.countDown()
                }
            }
            val provider = object : LiveStreamTapProvider {
                lateinit var tap: FlvStreamTapListener
                override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream) = playing.get()
                override fun attachFlvTap(
                    room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener
                ): FlvTapAttachment {
                    tap = listener
                    return FlvTapAttachment(SimpleSubscription {}, bootstrap)
                }
                override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener) = null
            }
            lateinit var output: File
            val recorder = LiveStreamRecorder(
                callFactory = fakeCallFactory { req ->
                    if (scenario == "pending-http") {
                        blocked.countDown()
                        finish.await(6, TimeUnit.SECONDS)
                        errorResponse(req, 503)
                    } else {
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .body(source.source().buffer().asResponseBody("video/x-flv".toMediaType(), -1)).build()
                    }
                },
                sinkFactory = createTempSinkFactory { output = it },
                tapProvider = provider
            )
            try {
                val (room, stream) = sampleFlvRoomAndStream()
                recorder.startRecording(room, stream)
                fun emit(raw: ByteArray) = emitRawTagToListener(provider.tap, 1, raw)
                fun sync() {
                    val barrier = FlvTapEvent.SyncBarrier()
                    assertTrue((provider.tap as FlvTapEventQueue).channel.trySend(barrier).isSuccess)
                    awaitCondition { barrier.done.isCompleted }
                    assertTrue(barrier.done.isCompleted)
                }
                emit(makeAvcNaluTag(1_000, true, byteArrayOf(0x65, 1)))
                emit(makeAacRawTag(1_020, 1))
                playing.set(false)
                assertTrue(blocked.await(4, TimeUnit.SECONDS))
                playing.set(true)
                val reset = scenario.startsWith("reset-")
                if (reset) provider.tap.onSourceReset(bootstrap)
                emit(makeAacRawTag(1_040, 2))
                emit(makeAvcNaluTag(1_060, false, byteArrayOf(0x41, 2)))
                sync()
                if (scenario == "reset-and-failure") {
                    finish.countDown()
                    assertTrue(ended.await(2, TimeUnit.SECONDS))
                    emit(makeAvcNaluTag(1_080, false, byteArrayOf(0x41, 3)))
                    emit(makeAvcNaluTag(1_100, true, byteArrayOf(0x65, 4)))
                    emit(makeAacRawTag(1_120, 4))
                    sync()
                }
                val item = checkNotNull(recorder.stopRecording())
                assertEquals(scenario, reset, item.isPartial)
                val reader = FlvDemuxer()
                reader.push(output.readBytes())
                assertTrue(reader.skipHeader())
                val tags = drainAllTags(reader).filterNot { it.isSequenceHeader }
                val expected = when (scenario) {
                    "reset-and-stop" -> listOf(1)
                    "reset-and-failure" -> listOf(1, 4)
                    else -> listOf(1, 2)
                }
                assertEquals(scenario, expected, tags.filter { it.type == 8 }.map { it.raw[13].toInt() })
                assertEquals(scenario, expected, tags.filter { it.type == 9 }.map { it.raw[it.raw.size - 5].toInt() })
            } finally {
                finish.countDown()
                recorder.release()
            }
        }
    }

    @Test
    fun stoppingDuringSlowStandaloneWriteDrainsQueuedAudioAndResumedVideoInOrder() {
        // The sink stalls on the large bridge keyframe until the trailing audio
        // has already reached the bridge channel and the user presses Stop.
        val writerBlocked = CountDownLatch(1)
        val releaseWriter = CountDownLatch(1)
        val readEnd = CountDownLatch(1)
        val closeInput = CountDownLatch(1)
        val asc = makeAacSeqHeaderTag(0, byteArrayOf(0x12, 0x10))
        val payload = makeFlvHeader(5) + asc +
            makeAvcNaluTag(10_200, true, ByteArray(75_000) { 0x65 }) +
            makeAacRawTag(10_220, 2) + makeAacRawTag(10_240, 3)
        val input = object : java.io.ByteArrayInputStream(payload) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = super.read(b, off, len)
                if (n < 0) {
                    readEnd.countDown()
                    closeInput.await(8, TimeUnit.SECONDS)
                }
                return n
            }
            override fun close() = closeInput.countDown()
        }
        val playing = AtomicBoolean(true)
        val provider = object : LiveStreamTapProvider {
            lateinit var tap: FlvStreamTapListener
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream) = playing.get()
            override fun attachFlvTap(
                room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener
            ): FlvTapAttachment {
                tap = listener
                return FlvTapAttachment(SimpleSubscription {}, FlvTapBootstrap(1, makeFlvHeader(5), null, null, asc, true, true))
            }
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener) = null
        }
        lateinit var output: File
        val factory = createTempSinkFactory { output = it }
        val recorder = LiveStreamRecorder(
            callFactory = fakeCallFactory { req ->
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(input.source().buffer().asResponseBody("video/x-flv".toMediaType(), -1)).build()
            },
            sinkFactory = RecordingOutputSinkFactory { name, mime ->
                val sink = factory.create(name, mime)
                object : RecordingOutputSink by sink {
                    override val outputStream = object : java.io.FilterOutputStream(sink.outputStream) {
                        override fun write(b: ByteArray, off: Int, len: Int) {
                            if (len > 65_536) {
                                writerBlocked.countDown()
                                check(releaseWriter.await(8, TimeUnit.SECONDS))
                            }
                            out.write(b, off, len)
                        }
                    }
                }
            },
            tapProvider = provider
        )
        try {
            val (room, stream) = sampleFlvRoomAndStream()
            recorder.startRecording(room, stream)
            emitRawTagToListener(provider.tap, 1, makeAvcNaluTag(10_000, true, byteArrayOf(0x65, 1)))
            emitRawTagToListener(provider.tap, 1, makeAacRawTag(10_020, 1))
            playing.set(false)
            assertTrue(writerBlocked.await(5, TimeUnit.SECONDS))
            assertTrue(readEnd.await(3, TimeUnit.SECONDS))
            playing.set(true)
            emitRawTagToListener(provider.tap, 2, makeAvcNaluTag(10_300, true, byteArrayOf(0x65, 4)))
            emitRawTagToListener(provider.tap, 2, makeAacRawTag(10_320, 4))
            val id = checkNotNull(recorder.prepareStop())
            releaseWriter.countDown()
            val item = checkNotNull(recorder.stopRecording(id))
            assertFalse(item.warning, item.isPartial)
            val reader = FlvDemuxer()
            reader.push(output.readBytes())
            assertTrue(reader.skipHeader())
            val tags = drainAllTags(reader).filterNot { it.isSequenceHeader }
            assertEquals(listOf(0L, 20L, 200L, 220L, 240L, 300L, 320L), tags.map { it.timestampMs })
            assertEquals(listOf(1, 2, 3, 4), tags.filter { it.type == 8 }.map { it.raw[13].toInt() })
        } finally {
            releaseWriter.countDown()
            closeInput.countDown()
            recorder.release()
        }
    }

    @Test
    fun advertisedCodecCannotOverrideTheBytesAlreadyRecorded() {
        val avc = makeAvcNaluTag(0, true, byteArrayOf(0x65, 0x7f))
        val hevc = makeRawFlvTag(9, 0, byteArrayOf(0x1c, 1, 0, 0, 0, 0x26))
        val enhanced = makeRawFlvTag(9, 0, byteArrayOf(0x91.toByte()) + "hvc1".toByteArray() + byteArrayOf(0, 0, 0))
        for ((first, next) in listOf(avc to hevc, hevc to avc, avc to enhanced, enhanced to avc)) {
            val muxer = FlvRecordingMuxer()
            val output = ByteArrayOutputStream()
            muxer.onFlvHeader(1, makeFlvHeader(1))
            muxer.onFlvTag(1, first, 9, 0, 0, true, false, output)
            val before = output.toByteArray()
            assertThrows(FlvCodecChangedException::class.java) {
                muxer.onFlvTag(2, next, 9, 100, 100, true, true, output)
            }
            assertArrayEquals(before, output.toByteArray())
        }
    }

    @Test
    fun unexpectedCodecSwitchKeepsPlayablePrefixAndNotifiesLibraryOnce() {
        val (room, stream) = sampleFlvRoomAndStream()
        val config = makeAacSeqHeaderTag(0, byteArrayOf(0x12, 0x10))
        val callback = AtomicReference<FlvStreamTapListener>()
        val provider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream) = true
            override fun attachFlvTap(
                room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener
            ): FlvTapAttachment {
                callback.set(listener)
                return FlvTapAttachment(
                    SimpleSubscription {}, FlvTapBootstrap(1, makeFlvHeader(5), null, null, config, true, true)
                )
            }
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener) = null
        }
        val savedCount = AtomicInteger()
        var output: File? = null
        val recorder = LiveStreamRecorder(
            callFactory = fakeCallFactory { error("Tap is attached") },
            sinkFactory = createTempSinkFactory { output = it },
            tapProvider = provider,
            onSaved = { savedCount.incrementAndGet() }
        )
        recorder.startRecording(room, stream)
        val session = checkNotNull(recorder.activeSessionId)
        val tap = checkNotNull(callback.get())
        emitRawTagToListener(tap, 1, makeAvcNaluTag(1000, true, byteArrayOf(0x65, 0x12)))
        emitRawTagToListener(tap, 1, makeAacRawTag(1020, 9))
        emitRawTagToListener(tap, 1, makeRawFlvTag(9, 1040, byteArrayOf(0x1c, 0, 0, 0, 0, 0x26)))
        awaitCondition { !recorder.isRecording }
        assertFalse(recorder.isRecording)
        val saved = recorder.state.value as RecordingState.Saved
        assertTrue(saved.isPartial && saved.item.isPartial)
        assertTrue(saved.warning.orEmpty().contains("编码"))
        assertEquals(saved.item, recorder.stopRecording(expectedSessionId = session))
        assertEquals(1, savedCount.get())
        val demux = FlvDemuxer()
        demux.push(output!!.readBytes())
        assertTrue(demux.skipHeader())
        val frames = drainAllTags(demux)
        assertEquals(0x17, frames.single { it.type == 9 }.raw[11].toInt())
        assertEquals(9, frames.single { it.type == 8 && !it.isSequenceHeader }.raw[13].toInt())
    }

    @Test
    fun secondShortPauseRetriesThePlayersUnchangedRouteAfterAnIndependentFailover() {
        val (room, original) = sampleFlvRoomAndStream()
        val backup = StreamCandidateUrl(original.currentLine, original.url, StreamFormat.FLV)
        val route = original.copy(
            currentLine = StreamLine("b", "B"), url = "https://b.example.org/live.flv", candidateUrls = listOf(backup)
        )
        val playing = AtomicBoolean(true)
        val config = makeAacSeqHeaderTag(0L, byteArrayOf(0x12, 0x10))
        val provider = object : LiveStreamTapProvider {
            val active = AtomicReference<FlvStreamTapListener>()
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream) = playing.get()
            override fun attachFlvTap(
                room: LiveRoom, stream: PlayableStream, listener: FlvStreamTapListener
            ): FlvTapAttachment {
                active.set(listener)
                return FlvTapAttachment(
                    SimpleSubscription {}, FlvTapBootstrap(1, makeFlvHeader(5), null, null, config, true, true)
                ) { route }
            }
            override fun attachHlsTap(room: LiveRoom, stream: PlayableStream, listener: HlsStreamTapListener) = null
        }
        val requests = Collections.synchronizedList(ArrayList<String>())
        val pipes = List(2) { PipedOutputStream() }
        val inputs = pipes.map { PipedInputStream(it, 4_096) }
        val index = AtomicInteger()
        var output: File? = null
        val recorder = LiveStreamRecorder(
            callFactory = fakeCallFactory { req ->
                requests.add(req.url.toString())
                if (requests.size == 1) errorResponse(req, 503) else {
                    val input = inputs[index.getAndIncrement()]
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(input.source().buffer().asResponseBody("video/x-flv".toMediaType(), -1)).build()
                }
            },
            sinkFactory = createTempSinkFactory { output = it },
            tapProvider = provider
        )
        fun frame(ts: Long, marker: Byte) = makeAvcNaluTag(ts, true, byteArrayOf(0x65, marker))
        try {
            recorder.startRecording(room, original)
            val listener = checkNotNull(provider.active.get())
            for (pass in 0..1) {
                val ts = 10_000L + pass * 800
                val before = recorder.activeBytesWritten
                playing.set(true)
                emitRawTagToListener(listener, 1, frame(ts, 1))
                emitRawTagToListener(listener, 1, makeAacRawTag(ts + 20, (10 + pass).toByte()))
                awaitCondition { recorder.activeBytesWritten > before + 30 }
                assertTrue(recorder.activeBytesWritten > before + 30)
                val sharedBytes = recorder.activeBytesWritten
                playing.set(false)
                awaitCondition(timeoutMs = 4_000) { index.get() > pass }
                assertEquals(pass + 1, index.get())
                val pipe = pipes[pass]
                pipe.write(makeFlvHeader(5) + config + frame(ts + 400, 2) + makeAacRawTag(ts + 420, (20 + pass).toByte()))
                pipe.flush()
                awaitCondition { recorder.activeBytesWritten > sharedBytes + 30 }
                assertTrue(recorder.activeBytesWritten > sharedBytes + 30)
            }
            assertNotNull(recorder.stopRecording())
            assertEquals(listOf(route.url, original.url, route.url), requests)
            val demux = FlvDemuxer()
            demux.push(output!!.readBytes())
            assertTrue(demux.skipHeader())
            val audio = drainAllTags(demux).filter { !it.isSequenceHeader && it.type == FlvConstants.TAG_AUDIO }
            assertEquals(listOf(10, 20, 11, 21), audio.map { it.raw[13].toInt() })
        } finally {
            pipes.forEach { quietlyClose(it) }
            recorder.release()
        }
    }

    @Test
    fun hlsSharedTapCoversFmp4MultiSlabLlHlsPartsAndTsPauseStandaloneResumeHandover() {
        // --- Part A: End-to-end CMAF fMP4 + >64KiB multi-slab + LL-HLS #EXT-X-PART via HlsStreamTapHub & TeeingHlsDataSource ---
        val fmp4RecorderHttpCalls = AtomicInteger(0)
        val hub = HlsStreamTapHub()
        val baseUrl = "https://cdn.example.com/live"
        val initBytes = "FTYP_MOOV_INIT|".toByteArray()
        val multiSlabSeg100 = ByteArray(150 * 1024).also { Random(42L).nextBytes(it) }
        val part101_0 = "LL_PART_101_0|".toByteArray()
        val part101_1 = "LL_PART_101_1|".toByteArray()
        val fullSeg101 = "FULL_SEG_101_SHOULD_DEDUP|".toByteArray()
        val seg102Bytes = "FULL_SEG_102|".toByteArray()

        val llFmp4Playlist = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:2.0,
            seg100.m4s
            #EXT-X-PART:DURATION=1.0,URI="seg101.part0.m4s",INDEPENDENT=YES
            #EXT-X-PART:DURATION=1.0,URI="seg101.part1.m4s"
        """.trimIndent()

        val llFmp4RolloverPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:2.0,
            seg100.m4s
            #EXT-X-PART:DURATION=1.0,URI="seg101.part0.m4s",INDEPENDENT=YES
            #EXT-X-PART:DURATION=1.0,URI="seg101.part1.m4s"
            #EXTINF:2.0,
            seg101.m4s
            #EXTINF:2.0,
            seg102.m4s
        """.trimIndent()

        val playerResources = HashMap<String, ByteArray>().apply {
            put("$baseUrl/index.m3u8", llFmp4Playlist.toByteArray())
            put("$baseUrl/init.mp4", initBytes)
            put("$baseUrl/seg100.m4s", multiSlabSeg100)
            put("$baseUrl/seg101.part0.m4s", part101_0)
            put("$baseUrl/seg101.part1.m4s", part101_1)
            put("$baseUrl/seg101.m4s", fullSeg101)
            put("$baseUrl/seg102.m4s", seg102Bytes)
        }
        val teeFactory = TeeingHlsDataSource.Factory(
            delegateFactory = InMemoryHlsDataSourceFactory(playerResources),
            hub = hub,
            sourceGeneration = 1L
        )

        // Player loads playlist and #EXT-X-MAP init segment BEFORE user clicks Record
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/index.m3u8")
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/init.mp4")

        val fmp4Provider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean = true
            override fun attachFlvTap(
                room: LiveRoom,
                stream: PlayableStream,
                listener: FlvStreamTapListener
            ): FlvTapAttachment? = null

            override fun attachHlsTap(
                room: LiveRoom,
                stream: PlayableStream,
                listener: HlsStreamTapListener
            ): HlsTapAttachment {
                val boot = hub.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { hub.detachListener(listener) }, boot)
            }
        }

        var fmp4File: File? = null
        val fmp4Recorder = LiveStreamRecorder(
            callFactory = fakeCallFactory { req ->
                fmp4RecorderHttpCalls.incrementAndGet()
                errorResponse(req, 500)
            },
            sinkFactory = createTempSinkFactory { fmp4File = it },
            tapProvider = fmp4Provider
        )
        val (hlsRoom, hlsStream) = sampleHlsRoomAndStream("$baseUrl/index.m3u8")
        fmp4Recorder.startRecording(hlsRoom, hlsStream)

        // Player reads 150KiB multi-slab seg100 (+ duplicate seg100), LL-HLS parts 0 & 1 of seq 101,
        // reloads playlist proving parts 0..1 cover #EXTINF:2.0 seg101, rolls forward to seg102
        // (committing parts 0 & 1 cleanly), and any late full seg101 must be deduplicated!
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg100.m4s")
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg100.m4s")
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg101.part0.m4s")
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg101.part1.m4s")
        playerResources["$baseUrl/index.m3u8"] = llFmp4RolloverPlaylist.toByteArray()
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/index.m3u8")
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg102.m4s")
        simulatePlayerReadToEof(teeFactory.createDataSource(), "$baseUrl/seg101.m4s")

        val expectedFmp4Bytes = ByteArrayOutputStream().apply {
            write(initBytes)
            write(multiSlabSeg100)
            write(part101_0)
            write(part101_1)
            write(seg102Bytes)
        }.toByteArray()

        awaitBytesAtLeast(fmp4Recorder, minBytes = expectedFmp4Bytes.size.toLong())
        fmp4Recorder.prepareStop()
        val savedFmp4 = fmp4Recorder.stopRecording()
        assertNotNull(savedFmp4)
        assertFalse("Provably complete LL-HLS rollover must save cleanly", savedFmp4!!.isPartial)
        assertTrue("fMP4 shared tap must save as .mp4", savedFmp4.fileName.endsWith(".mp4"))
        assertEquals("Expected 0 recorder HTTP calls for fMP4 + LL-HLS shared tap", 0, fmp4RecorderHttpCalls.get())
        assertArrayEquals(expectedFmp4Bytes, fmp4File!!.readBytes())

        // --- Part B: MPEG-TS (.ts) Shared Tap -> Pause Standalone Fallback -> Resume Tap Handover ---
        val tsHub = HlsStreamTapHub()
        val tsBase = "https://ts.example.com/channel"
        val tsPoll1 = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:10
            #EXTINF:1.0,
            seg10.ts
            #EXTINF:1.0,
            seg11.ts
        """.trimIndent()
        val tsPoll2 = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:11
            #EXTINF:1.0,
            seg11.ts
            #EXTINF:1.0,
            seg12.ts
        """.trimIndent()

        val tsResources = Collections.synchronizedMap(HashMap<String, ByteArray>()).apply {
            put("$tsBase/live.m3u8", tsPoll1.toByteArray())
            put("$tsBase/seg10.ts", "TS10|".toByteArray())
            put("$tsBase/seg11.ts", "TS11|".toByteArray())
            put("$tsBase/seg12.ts", "TS12".toByteArray())
        }
        val tsTeeFactory = TeeingHlsDataSource.Factory(
            delegateFactory = InMemoryHlsDataSourceFactory(tsResources),
            hub = tsHub,
            sourceGeneration = 1L
        )
        simulatePlayerReadToEof(tsTeeFactory.createDataSource(), "$tsBase/live.m3u8")

        val tsActivelyStreaming = AtomicBoolean(true)
        val requestedRecorderPaths = Collections.synchronizedList(ArrayList<String>())
        val tsCallFactory = fakeCallFactory { req ->
            requestedRecorderPaths.add(req.url.encodedPath)
            when (req.url.encodedPath) {
                "/channel/live.m3u8" -> textResponse(req, tsPoll1)
                "/channel/seg10.ts" -> binaryResponse(req, "TS10|".toByteArray())
                "/channel/seg11.ts" -> binaryResponse(req, "TS11|".toByteArray())
                else -> errorResponse(req, 404)
            }
        }

        val tsProvider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean =
                tsActivelyStreaming.get()

            override fun attachFlvTap(
                room: LiveRoom,
                stream: PlayableStream,
                listener: FlvStreamTapListener
            ): FlvTapAttachment? = null

            override fun attachHlsTap(
                room: LiveRoom,
                stream: PlayableStream,
                listener: HlsStreamTapListener
            ): HlsTapAttachment {
                val boot = tsHub.attachListener(listener, fallbackSourceGeneration = 1L)
                return HlsTapAttachment(SimpleSubscription { tsHub.detachListener(listener) }, boot)
            }
        }

        var tsFile: File? = null
        val tsRecorder = LiveStreamRecorder(
            callFactory = tsCallFactory,
            sinkFactory = createTempSinkFactory { tsFile = it },
            tapProvider = tsProvider
        )
        val (tsRoom, tsStream) = sampleHlsRoomAndStream("$tsBase/live.m3u8")
        tsRecorder.startRecording(tsRoom, tsStream)

        // Phase 1: Tap writes seg10.ts with 0 recorder HTTP requests
        simulatePlayerReadToEof(tsTeeFactory.createDataSource(), "$tsBase/seg10.ts")
        awaitBytesAtLeast(tsRecorder, minBytes = 5L)
        assertTrue(requestedRecorderPaths.isEmpty())

        // Phase 2: Pause playback -> after 2.5s idle, standalone poll fetches live.m3u8 and ONLY seg11.ts (deduping seg10.ts!)
        tsActivelyStreaming.set(false)
        awaitBytesAtLeast(tsRecorder, minBytes = 10L, timeoutMs = 4_500L)
        assertFalse("Standalone fallback must not re-download seg10.ts", "/channel/seg10.ts" in requestedRecorderPaths)
        assertTrue("Standalone fallback must download seg11.ts", "/channel/seg11.ts" in requestedRecorderPaths)

        // Phase 3: Playback resumes -> returns to 0-connection tap mode, dedups seg11.ts, writes seg12.ts
        val callsBeforeResume = requestedRecorderPaths.size
        tsActivelyStreaming.set(true)
        tsResources["$tsBase/live.m3u8"] = tsPoll2.toByteArray()
        simulatePlayerReadToEof(tsTeeFactory.createDataSource(), "$tsBase/live.m3u8")
        simulatePlayerReadToEof(tsTeeFactory.createDataSource(), "$tsBase/seg11.ts")
        simulatePlayerReadToEof(tsTeeFactory.createDataSource(), "$tsBase/seg12.ts")

        awaitBytesAtLeast(tsRecorder, minBytes = 14L)
        tsRecorder.prepareStop()
        val savedTs = tsRecorder.stopRecording()
        assertNotNull(savedTs)
        assertTrue(savedTs!!.fileName.endsWith(".ts"))
        assertEquals(callsBeforeResume, requestedRecorderPaths.size)
        assertEquals("TS10|TS11|TS12", tsFile!!.readText())
    }

    @Test
    fun prepareStopBeforePlayerStopPreventsExitFallbackRaceAndReturnsSavedItem() {
        val fallbackHttpCalls = AtomicInteger(0)
        val activelyStreaming = AtomicBoolean(true)
        val listenerRef = AtomicReference<FlvStreamTapListener?>(null)

        val sps = byteArrayOf(0x67, 0x64, 0x00, 0x1F, 0xAC.toByte())
        val pps = byteArrayOf(0x68, 0xEB.toByte(), 0xEF.toByte(), 0x20)
        val bootstrap = FlvTapBootstrap(
            sourceGeneration = 1L,
            flvHeaderBytes = makeFlvHeader(0x05),
            scriptTagRaw = null,
            videoSeqHeaderTagRaw = makeAvcSeqHeaderTag(0L, sps, pps),
            audioSeqHeaderTagRaw = makeAacSeqHeaderTag(0L, byteArrayOf(0x12, 0x10)),
            hasVideoTrack = true,
            hasAudioTrack = true
        )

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

        var recordedFile: File? = null
        val recorder = LiveStreamRecorder(
            callFactory = fakeCallFactory { req ->
                fallbackHttpCalls.incrementAndGet()
                errorResponse(req, 500)
            },
            sinkFactory = createTempSinkFactory { recordedFile = it },
            tapProvider = tapProvider
        )
        val (room, stream) = sampleFlvRoomAndStream()
        recorder.startRecording(room, stream)

        val listener = listenerRef.get()!!
        emitRawTagToListener(listener, 1L, makeAvcNaluTag(5_000L, isKeyframe = true, nalu = byteArrayOf(0x65, 0x0A)))
        emitRawTagToListener(listener, 1L, makeAacRawTag(5_020L, marker = 0x0B))
        awaitBytesAtLeast(recorder, minBytes = 40L)

        // Exact RealStreamUiBridge.closeLiveRoom() sequence:
        // 1. Synchronous prepareStop()
        // 2. Synchronous playerController.stop() (detaching tap & marking player inactive)
        // 3. Asynchronous Dispatchers.IO stopRecording()
        recorder.prepareStop()
        activelyStreaming.set(false)
        listener.onTapDetached("player_stopped")
        Thread.sleep(320L) // Exceeds 200ms detach fallback grace window

        val saved = recorder.stopRecording()
        assertNotNull("stopRecording() must still return saved RecordedVideoItem after prepareStop()", saved)
        assertEquals("prepareStop() must guarantee 0 fallback HTTP calls on room exit", 0, fallbackHttpCalls.get())
        assertEquals(recordedFile!!.length(), saved!!.sizeBytes)
        assertTrue(saved.sizeBytes > 0L)
    }

    @Test
    fun flvStandaloneToTapResume_preservesPostResetFlvHeaderAndChangedSequenceHeadersBeforeFirstKeyframe() {
        val listenerRef = AtomicReference<FlvStreamTapListener?>(null)
        val activelyStreaming = AtomicBoolean(true)

        val sps1 = byteArrayOf(0x67, 0x64, 0x00, 0x1F, 0x11)
        val pps1 = byteArrayOf(0x68, 0xEE.toByte(), 0x3C, 0x80.toByte())
        val sps2 = byteArrayOf(0x67, 0x64, 0x00, 0x28, 0x77)
        val pps2 = byteArrayOf(0x68, 0xEB.toByte(), 0xE3.toByte(), 0xCB.toByte())
        val asc = byteArrayOf(0x12, 0x10)

        val vSeq1 = makeAvcSeqHeaderTag(0L, sps1, pps1)
        val vSeq2 = makeAvcSeqHeaderTag(0L, sps2, pps2)
        val aSeq1 = makeAacSeqHeaderTag(0L, asc)

        val tapProvider = object : LiveStreamTapProvider {
            override fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean =
                activelyStreaming.get()

            override fun attachFlvTap(
                room: LiveRoom,
                stream: PlayableStream,
                listener: FlvStreamTapListener
            ): FlvTapAttachment {
                listenerRef.set(listener)
                return FlvTapAttachment(
                    subscription = SimpleSubscription { listenerRef.compareAndSet(listener, null) },
                    initialBootstrap = FlvTapBootstrap(
                        sourceGeneration = 1L,
                        flvHeaderBytes = makeFlvHeader(0x05),
                        scriptTagRaw = null,
                        videoSeqHeaderTagRaw = vSeq1,
                        audioSeqHeaderTagRaw = aSeq1,
                        hasVideoTrack = true,
                        hasAudioTrack = true
                    )
                )
            }

            override fun attachHlsTap(
                room: LiveRoom,
                stream: PlayableStream,
                listener: HlsStreamTapListener
            ): HlsTapAttachment? = null
        }

        val standalonePayload = ByteArrayOutputStream().apply {
            write(makeFlvHeader(0x05))
            write(vSeq1)
            write(aSeq1)
            write(makeAvcNaluTag(12_000L, isKeyframe = true, nalu = byteArrayOf(0x65, 0x31)))
            write(makeAacRawTag(12_020L, marker = 0x32))
        }.toByteArray()

        val standaloneCalls = AtomicInteger(0)
        var recordedFile: File? = null
        val recorder = LiveStreamRecorder(
            callFactory = fakeCallFactory { req ->
                standaloneCalls.incrementAndGet()
                binaryResponse(req, standalonePayload)
            },
            sinkFactory = createTempSinkFactory { recordedFile = it },
            tapProvider = tapProvider
        )
        val (room, stream) = sampleFlvRoomAndStream()
        recorder.startRecording(room, stream)

        val listener = listenerRef.get()!!
        // 1. Emit gen=1 keyframe via tap
        emitRawTagToListener(listener, 1L, makeAvcNaluTag(1_000L, isKeyframe = true, nalu = byteArrayOf(0x65, 0x01)))
        awaitBytesAtLeast(recorder, minBytes = 40L)

        // 2. Simulate phone-call pause -> triggers standalone bridge
        activelyStreaming.set(false)
        val waitDeadline = System.currentTimeMillis() + 4_000L
        while (standaloneCalls.get() == 0 && System.currentTimeMillis() < waitDeadline) {
            Thread.sleep(25L)
        }
        assertTrue("Expected standalone bridge during pause", standaloneCalls.get() >= 1)

        // 3. Simulate SeamlessFlvRenewalDataSource.open() on resume (gen=2):
        //    First emits empty SourceReset(gen=2, sequenceHeaders=null), THEN FlvHeader + changed vSeq2 + aSeq1,
        //    and finally the first media keyframe!
        activelyStreaming.set(true)
        listener.onSourceReset(
            FlvTapBootstrap(
                sourceGeneration = 2L,
                flvHeaderBytes = null,
                scriptTagRaw = null,
                videoSeqHeaderTagRaw = null,
                audioSeqHeaderTagRaw = null,
                hasVideoTrack = false,
                hasAudioTrack = false
            )
        )
        listener.onFlvHeader(2L, makeFlvHeader(0x05))
        emitRawTagToListener(listener, 2L, vSeq2)
        emitRawTagToListener(listener, 2L, aSeq1)
        emitRawTagToListener(listener, 2L, makeAvcNaluTag(0L, isKeyframe = true, nalu = byteArrayOf(0x65, 0x7F)))

        Thread.sleep(200L)
        val saved = recorder.stopRecording()
        assertNotNull(saved)

        // Parse recorded FLV and verify vSeq2 (SPS2/PPS2) WAS emitted and injected in-band onto the gen=2 keyframe!
        val demux = FlvDemuxer()
        demux.push(recordedFile!!.readBytes())
        assertTrue(demux.skipHeader())
        val tags = drainAllTags(demux)
        val videoSeqTags = tags.filter { it.type == FlvConstants.TAG_VIDEO && it.isSequenceHeader }
        assertEquals("Must emit both initial vSeq1 and post-resume changed vSeq2!", 2, videoSeqTags.size)
        val lastKeyframe = tags.last { it.type == FlvConstants.TAG_VIDEO && it.isKeyframe && !it.isSequenceHeader }
        // In-band SPS2 (0x67, 0x64, 0x00, 0x28, 0x77) must appear inside the resumed keyframe payload!
        val rawStr = lastKeyframe.raw.joinToString(",") { (it.toInt() and 0xFF).toString() }
        assertTrue("Expected in-band SPS2 inside post-resume keyframe", rawStr.contains("103,100,0,40,119"))
    }

    @Test
    fun llHlsPartOnlyTapToStandalonePauseFallback_neverRewindsToOlderDvrFullOrPartSegments() {
        val tracker = HlsSegmentTracker()
        // Simulate LL-HLS live edge where ExoPlayer tap ONLY delivered #EXT-X-PART fragments for seq=105 (parts 0, 1)
        assertTrue(tracker.shouldWritePartSegment(105L, 0, "/live/seg105_p0.ts"))
        tracker.markPartSegmentWritten(105L, 0, "/live/seg105_p0.ts")
        assertTrue(tracker.shouldWritePartSegment(105L, 1, "/live/seg105_p1.ts"))
        tracker.markPartSegmentWritten(105L, 1, "/live/seg105_p1.ts")

        // Playlist max sequence is max(lastFull=104, lastPartParent=105) = 105 -> must NOT reset tracker!
        tracker.handleMediaSequenceResetIfNeeded(maxOf(104L, 105L))
        assertEquals(105L, tracker.lastFullSequence)

        // When standalone fallback polls the DVR sliding window (#EXTINF 99..104 + #EXT-X-PART 103, 104, 105):
        // 1) Older DVR full segments 99..104 (and rolled-up full 105) MUST be rejected!
        for (oldSeq in 99L..105L) {
            assertFalse(
                "Must not rewind to full segment $oldSeq after writing parts of 105",
                tracker.shouldWriteFullSegment(oldSeq, "/live/seg$oldSeq.ts", enforceMonotonicSequence = true)
            )
        }
        // 2) Older retained #EXT-X-PARTs for 103, 104 and already-written parts 0..1 of 105 MUST be rejected!
        assertFalse(tracker.shouldWritePartSegment(104L, 3, "/live/seg104_p3.ts", enforceMonotonicSequence = true))
        assertFalse(tracker.shouldWritePartSegment(105L, 0, "/live/seg105_p0_alt.ts", enforceMonotonicSequence = true))
        assertFalse(tracker.shouldWritePartSegment(105L, 1, "/live/seg105_p1_alt.ts", enforceMonotonicSequence = true))

        // 3) Remaining forward parts 2, 3 of seq=105 and next full segment seq=106 MUST be accepted!
        assertTrue(tracker.shouldWritePartSegment(105L, 2, "/live/seg105_p2.ts", enforceMonotonicSequence = true))
        tracker.markPartSegmentWritten(105L, 2, "/live/seg105_p2.ts")
        assertTrue(tracker.shouldWritePartSegment(105L, 3, "/live/seg105_p3.ts", enforceMonotonicSequence = true))
        tracker.markPartSegmentWritten(105L, 3, "/live/seg105_p3.ts")
        assertTrue(tracker.shouldWriteFullSegment(106L, "/live/seg106.ts", enforceMonotonicSequence = true))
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

    private inner class InMemoryHlsDataSourceFactory(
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
                val url = extractUrlViaFieldOrUri(dataSpec)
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
                val toRead = minOf(length, rem, 16 * 1024)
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
        val scratch = ByteArray(8 * 1024)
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

    @Suppress("USELESS_CAST")
    private fun extractUrlViaFieldOrUri(dataSpec: DataSpec): String {
        val fromUri = (dataSpec.uri as Uri?)?.toString().orEmpty()
        if (fromUri.isNotEmpty()) return fromUri
        return (dataSpec.customData as? String) ?: dataSpec.key.orEmpty()
    }

    private fun emitRawTagToListener(listener: FlvStreamTapListener, gen: Long, rawTag: ByteArray) {
        val demux = FlvDemuxer()
        demux.push(makeFlvHeader(0x05))
        demux.push(rawTag)
        demux.skipHeader()
        val parsed = demux.nextTag()!!
        listener.onFlvTag(
            sourceGeneration = gen,
            raw = rawTag,
            type = parsed.type,
            timestampMs = parsed.timestampMs,
            ptsMs = parsed.ptsMs,
            isKeyframe = parsed.isKeyframe,
            isSequenceHeader = parsed.isSequenceHeader
        )
    }

    private fun drainAllTags(demux: FlvDemuxer): List<FlvTag> {
        val list = ArrayList<FlvTag>()
        while (true) {
            val t = demux.nextTag() ?: break
            list.add(t)
        }
        return list
    }

    private fun awaitBytesAtLeast(recorder: LiveStreamRecorder, minBytes: Long, timeoutMs: Long = 2_500L) {
        awaitCondition(timeoutMs) {
            recorder.activeBytesWritten >= minBytes || recorder.state.value is RecordingState.Saved
        }
    }

    private fun awaitCondition(timeoutMs: Long = 2_500L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            Thread.sleep(20L)
        }
    }

    private fun sampleFlvRoomAndStream(): Pair<LiveRoom, PlayableStream> {
        val room = LiveRoom(
            platform = Platform.HUYA,
            roomId = "88001",
            title = "Shared Tap FLV Test",
            streamerName = "HuyaAnchor",
            status = LiveStatus.LIVE
        )
        val q = StreamQuality("0", "原画")
        val l = StreamLine("tx", "腾讯线路")
        val stream = PlayableStream(
            platform = Platform.HUYA,
            roomId = "88001",
            realRoomId = "88001",
            qualities = listOf(q),
            lines = listOf(l),
            currentQuality = q,
            currentLine = l,
            url = "https://tx.flv.huya.com/src/88001.flv",
            format = StreamFormat.FLV
        )
        return room to stream
    }

    private fun sampleHlsRoomAndStream(url: String): Pair<LiveRoom, PlayableStream> {
        val room = LiveRoom(
            platform = Platform.TWITCH,
            roomId = "shroud",
            title = "Shared Tap HLS Test",
            streamerName = "shroud",
            status = LiveStatus.LIVE
        )
        val q = StreamQuality("chunked", "1080p60")
        val l = StreamLine("usher", "Primary HLS")
        val stream = PlayableStream(
            platform = Platform.TWITCH,
            roomId = "shroud",
            realRoomId = "shroud",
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
                    quietlyClose(fos)
                }

                override fun discardSink() {
                    quietlyClose(fos)
                    file.delete()
                }
            }
        }
    }

    private fun quietlyClose(closeable: AutoCloseable?) {
        try {
            closeable?.close()
        } catch (_: Throwable) {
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

    private fun makeFlvHeader(flags: Int): ByteArray = byteArrayOf(
        'F'.code.toByte(),
        'L'.code.toByte(),
        'V'.code.toByte(),
        0x01,
        flags.toByte(),
        0x00,
        0x00,
        0x00,
        0x09,
        0x00,
        0x00,
        0x00,
        0x00
    )

    private fun makeAvcSeqHeaderTag(ts: Long, sps: ByteArray, pps: ByteArray): ByteArray {
        val body = ByteArrayOutputStream().apply {
            write(0x17) // keyframe (1) | AVC (7)
            write(0x00) // AVCPacketType = 0 (sequence header)
            write(byteArrayOf(0x00, 0x00, 0x00)) // CTS = 0
            // AVCDecoderConfigurationRecord
            write(0x01) // configurationVersion = 1
            write(sps.getOrElse(1) { 0x64 }.toInt())
            write(sps.getOrElse(2) { 0x00 }.toInt())
            write(sps.getOrElse(3) { 0x1F }.toInt())
            write(0xFF) // lengthSizeMinusOne = 3 (4-byte NALU length prefix)
            write(0xE1) // numOfSequenceParameterSets = 1
            write((sps.size ushr 8) and 0xFF)
            write(sps.size and 0xFF)
            write(sps)
            write(0x01) // numOfPictureParameterSets = 1
            write((pps.size ushr 8) and 0xFF)
            write(pps.size and 0xFF)
            write(pps)
        }.toByteArray()
        return makeRawFlvTag(FlvConstants.TAG_VIDEO, ts, body)
    }

    private fun makeAvcNaluTag(timestampMs: Long, isKeyframe: Boolean, nalu: ByteArray): ByteArray {
        val len = nalu.size
        val body = ByteArray(5 + 4 + len)
        body[0] = (if (isKeyframe) 0x17 else 0x27).toByte()
        body[1] = 0x01 // AVCPacketType = 1 (NALU)
        body[5] = ((len ushr 24) and 0xFF).toByte()
        body[6] = ((len ushr 16) and 0xFF).toByte()
        body[7] = ((len ushr 8) and 0xFF).toByte()
        body[8] = (len and 0xFF).toByte()
        System.arraycopy(nalu, 0, body, 9, len)
        return makeRawFlvTag(FlvConstants.TAG_VIDEO, timestampMs, body)
    }

    private fun makeAacSeqHeaderTag(ts: Long, asc: ByteArray): ByteArray =
        makeRawFlvTag(FlvConstants.TAG_AUDIO, ts, byteArrayOf(0xAF.toByte(), 0x00) + asc)

    private fun makeAacRawTag(timestampMs: Long, marker: Byte): ByteArray =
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
