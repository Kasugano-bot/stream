package io.github.kasuganobot.stream.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.ParserException
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.flv.FlvExtractor
import io.github.kasuganobot.stream.recorder.FlvRecordingMuxer
import android.os.Build
import org.junit.Assert.assertArrayEquals
import sun.misc.Unsafe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer

class FlvTagSplicerTest {

    private fun flvHeader(): ByteArray {
        val buf = ByteBuffer.allocate(13)
        buf.put('F'.code.toByte())
        buf.put('L'.code.toByte())
        buf.put('V'.code.toByte())
        buf.put(1) // version
        buf.put(5) // audio + video flags
        buf.putInt(9) // header size
        buf.putInt(0) // PreviousTagSize0
        return buf.array()
    }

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
        // out[8..10] = streamId 0
        System.arraycopy(data, 0, out, 11, size)
        val prevSize = 11 + size
        out[11 + size] = ((prevSize ushr 24) and 0xFF).toByte()
        out[11 + size + 1] = ((prevSize ushr 16) and 0xFF).toByte()
        out[11 + size + 2] = ((prevSize ushr 8) and 0xFF).toByte()
        out[11 + size + 3] = (prevSize and 0xFF).toByte()
        return out
    }

    private fun makeAvcTag(timestampMs: Long, ctsMs: Int, keyframe: Boolean, seqHeader: Boolean = false): ByteArray {
        val frameByte = if (keyframe) 0x17.toByte() else 0x27.toByte()
        if (seqHeader) {
            return makeFlvTag(FlvConstants.TAG_VIDEO, timestampMs, byteArrayOf(frameByte, 0x00, 0x01, 0x64))
        }
        val data = byteArrayOf(
            frameByte,
            0x01,
            ((ctsMs ushr 16) and 0xFF).toByte(),
            ((ctsMs ushr 8) and 0xFF).toByte(),
            (ctsMs and 0xFF).toByte(),
            0x65
        )
        return makeFlvTag(FlvConstants.TAG_VIDEO, timestampMs, data)
    }

    private fun parseAllTagsFromValidFlv(bytes: ByteArray): List<FlvTag> {
        val demux = FlvDemuxer()
        demux.push(bytes)
        assertTrue("Output must start with valid FLV header", demux.skipHeader())
        assertEquals(13, demux.headerBytes.size)
        val list = ArrayList<FlvTag>()
        while (true) {
            val tag = demux.nextTag() ?: break
            list.add(tag)
        }
        assertEquals(0, demux.pendingBytes)
        return list
    }

    @Test
    fun demuxerParsesSplitByteByByteChunksAndUnsigned32BitTimestamps() {
        val highTimestamp = 0x9000_04D2L // > Int.MAX_VALUE to verify unsigned 32-bit handling
        val payload = ByteArrayOutputStream().apply {
            write(flvHeader())
            write(makeAvcTag(timestampMs = highTimestamp, ctsMs = 40, keyframe = true))
            write(makeFlvTag(FlvConstants.TAG_AUDIO, highTimestamp + 5L, byteArrayOf(0xAF.toByte(), 0x01, 0x55)))
        }.toByteArray()

        val demux = FlvDemuxer()
        val parsed = ArrayList<FlvTag>()
        for (b in payload) {
            demux.push(byteArrayOf(b))
            while (true) {
                val t = demux.nextTag() ?: break
                parsed.add(t)
            }
        }

        assertEquals(2, parsed.size)
        assertEquals(FlvConstants.TAG_VIDEO, parsed[0].type)
        assertEquals(highTimestamp, parsed[0].timestampMs)
        assertEquals(highTimestamp + 40L, parsed[0].ptsMs)
        assertTrue(parsed[0].isKeyframe)
        assertFalse(parsed[0].isSequenceHeader)

        assertEquals(FlvConstants.TAG_AUDIO, parsed[1].type)
        assertEquals(highTimestamp + 5L, parsed[1].timestampMs)
        assertNull(demux.nextTag())
    }

    @Test
    fun demuxerRecognizesEnhancedFlvHevcFourCcKeyframesAndSequenceHeaders() {
        // Enhanced FLV video: isExHeader(0x80) | frameType=1(0x10) | packetType=0(seqStart) -> 0x90
        val hevcSeq = makeFlvTag(
            FlvConstants.TAG_VIDEO,
            0L,
            byteArrayOf(0x90.toByte(), 'h'.code.toByte(), 'v'.code.toByte(), 'c'.code.toByte(), '1'.code.toByte())
        )
        // Enhanced FLV video: isExHeader(0x80) | frameType=1(0x10) | packetType=1(codedFrames) -> 0x91 + 'hvc1' + 3-byte CTS (60ms)
        val hevcKey = makeFlvTag(
            FlvConstants.TAG_VIDEO,
            2000L,
            byteArrayOf(
                0x91.toByte(),
                'h'.code.toByte(), 'v'.code.toByte(), 'c'.code.toByte(), '1'.code.toByte(),
                0x00, 0x00, 60
            )
        )

        val demux = FlvDemuxer()
        demux.push(flvHeader() + hevcSeq + hevcKey)

        val first = demux.nextTag()
        assertNotNull(first)
        assertTrue(first!!.isSequenceHeader)
        assertTrue(first.isKeyframe)

        val second = demux.nextTag()
        assertNotNull(second)
        assertFalse(second!!.isSequenceHeader)
        assertTrue(second.isKeyframe)
        assertEquals(2060L, second.ptsMs)
    }

    @Test
    fun continuationSplicerStripsDuplicateHeaderAndAlignsOnFirstAheadKeyframe() {
        val splicer = FlvTagSplicer(enableAvSync = false)
        val combinedOut = ByteArrayOutputStream()

        // Segment 0: Douyu initial 290s stream up to t = 1000ms
        val seg0 = ByteArrayOutputStream().apply {
            write(flvHeader())
            write(makeFlvTag(FlvConstants.TAG_SCRIPT, 0L, byteArrayOf(0x02, 0x00)))
            write(makeAvcTag(0L, ctsMs = 0, keyframe = true, seqHeader = true))
            write(makeFlvTag(FlvConstants.TAG_AUDIO, 0L, byteArrayOf(0xAF.toByte(), 0x00, 0x12, 0x10)))
            write(makeAvcTag(900L, ctsMs = 0, keyframe = true))
            write(makeFlvTag(FlvConstants.TAG_AUDIO, 950L, byteArrayOf(0xAF.toByte(), 0x01, 0x11)))
            write(makeAvcTag(1000L, ctsMs = 0, keyframe = false))
        }.toByteArray()

        splicer.processChunk(seg0, out = combinedOut)
        assertEquals(1000L, splicer.timeline.lastVideoTs)
        assertEquals(950L, splicer.timeline.lastAudioTs)

        // Segment 1: Renewed Douyu stream with duplicate FLV header, metadata, seq headers,
        // replayed GOP keyframe (900ms), ahead P-frame (1200ms), and ahead keyframe (1500ms)!
        splicer.beginContinuationSegment()
        assertTrue(splicer.waitingKeyframe)

        val seg1 = ByteArrayOutputStream().apply {
            write(flvHeader())
            write(makeFlvTag(FlvConstants.TAG_SCRIPT, 0L, byteArrayOf(0x02, 0x00)))
            write(makeAvcTag(0L, ctsMs = 0, keyframe = true, seqHeader = true))
            write(makeFlvTag(FlvConstants.TAG_AUDIO, 0L, byteArrayOf(0xAF.toByte(), 0x00, 0x12, 0x10)))
            write(makeAvcTag(900L, ctsMs = 0, keyframe = true)) // replayed old GOP -> must drop
            write(makeFlvTag(FlvConstants.TAG_AUDIO, 1100L, byteArrayOf(0xAF.toByte(), 0x01, 0x22))) // before keyframe -> must wait
            write(makeAvcTag(1200L, ctsMs = 0, keyframe = false)) // non-keyframe -> must drop
            write(makeAvcTag(1500L, ctsMs = 0, keyframe = true)) // FIRST ahead keyframe -> splice here!
            write(makeFlvTag(FlvConstants.TAG_AUDIO, 920L, byteArrayOf(0xAF.toByte(), 0x01, 0x33))) // stale audio <= 950 -> drop
            write(makeFlvTag(FlvConstants.TAG_AUDIO, 1520L, byteArrayOf(0xAF.toByte(), 0x01, 0x44))) // ahead audio -> keep
            write(makeAvcTag(1540L, ctsMs = 0, keyframe = false)) // subsequent P-frame -> keep
        }.toByteArray()

        splicer.processChunk(seg1, out = combinedOut)
        assertFalse(splicer.waitingKeyframe)
        assertEquals(1540L, splicer.timeline.lastVideoTs)
        assertEquals(1520L, splicer.timeline.lastAudioTs)

        val splicedBytes = combinedOut.toByteArray()
        // Ensure "FLV" magic bytes appear ONLY at index 0, never inside the spliced body!
        assertArrayEquals(byteArrayOf('F'.code.toByte(), 'L'.code.toByte(), 'V'.code.toByte()), splicedBytes.copyOfRange(0, 3))
        for (idx in 3..(splicedBytes.size - 3)) {
            val isDuplicateHeader = splicedBytes[idx] == 'F'.code.toByte() &&
                splicedBytes[idx + 1] == 'L'.code.toByte() &&
                splicedBytes[idx + 2] == 'V'.code.toByte()
            assertFalse("Duplicate FLV header leaked at byte $idx", isDuplicateHeader)
        }

        val finalTags = parseAllTagsFromValidFlv(splicedBytes)
        // Segment 0 contributed 6 tags; Segment 1 must contribute ONLY [1500 video key, 1520 audio, 1540 video P] = 3 tags
        assertEquals(9, finalTags.size)
        assertEquals(1500L, finalTags[6].timestampMs)
        assertTrue(finalTags[6].isKeyframe)
        assertEquals(1520L, finalTags[7].timestampMs)
        assertEquals(FlvConstants.TAG_AUDIO, finalTags[7].type)
        assertEquals(1540L, finalTags[8].timestampMs)
    }

    @Test
    fun avSyncNormalizerShiftsDelayedBFrameAudioConsistentlyAcrossContinuation() {
        val splicer = FlvTagSplicer(enableAvSync = true)
        val out = ByteArrayOutputStream()

        // Video DTS=1000, CTS=+80 -> PTS=1080; Audio TS=1000 -> delta = +80ms (within 40..500ms)
        val seg0 = flvHeader() +
            makeAvcTag(timestampMs = 1000L, ctsMs = 80, keyframe = true) +
            makeFlvTag(FlvConstants.TAG_AUDIO, 1000L, byteArrayOf(0xAF.toByte(), 0x01, 0x01))
        splicer.processChunk(seg0, out = out)

        splicer.beginContinuationSegment()
        val seg1 = flvHeader() +
            makeAvcTag(timestampMs = 2000L, ctsMs = 80, keyframe = true) +
            makeFlvTag(FlvConstants.TAG_AUDIO, 2000L, byteArrayOf(0xAF.toByte(), 0x01, 0x02))
        splicer.processChunk(seg1, out = out)

        val tags = parseAllTagsFromValidFlv(out.toByteArray())
        assertEquals(4, tags.size)
        assertEquals(1000L, tags[0].timestampMs)
        assertEquals(1080L, tags[1].timestampMs) // shifted +80ms in segment 0
        assertEquals(2000L, tags[2].timestampMs)
        assertEquals(2080L, tags[3].timestampMs) // shifted +80ms in segment 1 too
    }

    @Test
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun seamlessFlvCandidatesMergePerStreamAndPerLineHeadersWithoutDuplicates() {
        val q = io.github.kasuganobot.stream.core.model.StreamQuality("10000", "原画")
        val l1 = io.github.kasuganobot.stream.core.model.StreamLine("tx", "线路 1")
        val l2 = io.github.kasuganobot.stream.core.model.StreamLine("al", "线路 2")
        val stream = io.github.kasuganobot.stream.core.model.PlayableStream(
            platform = io.github.kasuganobot.stream.core.model.Platform.BILIBILI,
            roomId = "6",
            realRoomId = "6",
            qualities = listOf(q),
            lines = listOf(l1, l2),
            currentQuality = q,
            currentLine = l1,
            url = "https://d1--cn-gotcha04.bilivideo.com/live/stream1.flv",
            headers = mapOf(
                "Referer" to "https://live.bilibili.com/6",
                "Origin" to "https://live.bilibili.com"
            ),
            candidateUrls = listOf(
                io.github.kasuganobot.stream.core.model.StreamCandidateUrl(
                    line = l1,
                    url = "https://d1--cn-gotcha04.bilivideo.com/live/stream1.flv",
                    format = io.github.kasuganobot.stream.core.model.StreamFormat.FLV
                ),
                io.github.kasuganobot.stream.core.model.StreamCandidateUrl(
                    line = l2,
                    url = "https://d1--cn-gotcha05.bilivideo.com/live/stream2.flv",
                    format = io.github.kasuganobot.stream.core.model.StreamFormat.FLV,
                    headers = mapOf("User-Agent" to "CustomHuyaUA/1.0")
                )
            )
        )

        val candidates = SeamlessFlvRenewalDataSource.buildFlvCandidates(stream)
        assertEquals(2, candidates.size)
        assertEquals("https://live.bilibili.com/6", candidates[0].headers["Referer"])
        assertEquals("https://live.bilibili.com", candidates[0].headers["Origin"])
        assertEquals("CustomHuyaUA/1.0", candidates[1].headers["User-Agent"])
        assertEquals("https://live.bilibili.com/6", candidates[1].headers["Referer"])
    }

    @Test
    fun continuationStreamResettingTimestampsToZeroAfter285sUngatesOnFirstKeyframeWithoutDeadlock() {
        val splicer = FlvTagSplicer(enableAvSync = false)
        val combinedOut = ByteArrayOutputStream()

        // Segment 0: Stream played up to 285,000 ms (reproducing Huya tx.flv.huya.com at +285s)
        val seg0 = ByteArrayOutputStream().apply {
            write(flvHeader())
            write(makeFlvTag(FlvConstants.TAG_SCRIPT, 0L, byteArrayOf(0x02, 0x00)))
            write(makeAvcTag(0L, ctsMs = 0, keyframe = true, seqHeader = true))
            write(makeFlvTag(FlvConstants.TAG_AUDIO, 0L, byteArrayOf(0xAF.toByte(), 0x00, 0x12, 0x10)))
            write(makeAvcTag(284_000L, ctsMs = 40, keyframe = true))
            write(makeFlvTag(FlvConstants.TAG_AUDIO, 284_980L, byteArrayOf(0xAF.toByte(), 0x01, 0x10)))
            write(makeAvcTag(285_000L, ctsMs = 40, keyframe = false))
        }.toByteArray()

        splicer.processChunk(seg0, out = combinedOut)
        assertEquals(285_000L, splicer.timeline.lastVideoTs)
        assertEquals(284_980L, splicer.timeline.lastAudioTs)

        // Segment 1: New HTTP-FLV connection resets tag timestamps back to 0 ms!
        splicer.beginContinuationSegment()
        assertTrue(splicer.waitingKeyframe)

        val seg1 = ByteArrayOutputStream().apply {
            write(flvHeader())
            write(makeFlvTag(FlvConstants.TAG_SCRIPT, 0L, byteArrayOf(0x02, 0x00)))
            write(makeAvcTag(0L, ctsMs = 0, keyframe = true, seqHeader = true))
            write(makeFlvTag(FlvConstants.TAG_AUDIO, 0L, byteArrayOf(0xAF.toByte(), 0x00, 0x12, 0x10)))
            write(makeAvcTag(0L, ctsMs = 40, keyframe = true)) // VERY FIRST keyframe at 0 ms -> must ungate immediately!
            write(makeFlvTag(FlvConstants.TAG_AUDIO, 0L, byteArrayOf(0xAF.toByte(), 0x01, 0x21)))
            write(makeAvcTag(33L, ctsMs = 40, keyframe = false))
            write(makeFlvTag(FlvConstants.TAG_AUDIO, 21L, byteArrayOf(0xAF.toByte(), 0x01, 0x22)))
            write(makeAvcTag(66L, ctsMs = 0, keyframe = false))
        }.toByteArray()

        splicer.processChunk(seg1, out = combinedOut)
        assertFalse("Splicer must ungate immediately on the very first 0ms keyframe", splicer.waitingKeyframe)

        val allTags = parseAllTagsFromValidFlv(combinedOut.toByteArray())
        // seg0 emitted 6 tags; seg1 must emit all 5 media tags (script & seq headers stripped)
        assertEquals(11, allTags.size)

        val splicedSeg1Tags = allTags.drop(6)
        assertEquals(FlvConstants.TAG_VIDEO, splicedSeg1Tags[0].type)
        assertTrue(splicedSeg1Tags[0].isKeyframe)
        assertEquals(285_033L, splicedSeg1Tags[0].timestampMs)
        assertEquals(285_073L, splicedSeg1Tags[0].ptsMs) // +40ms CTS preserved

        assertEquals(FlvConstants.TAG_AUDIO, splicedSeg1Tags[1].type)
        assertEquals(285_033L, splicedSeg1Tags[1].timestampMs)

        assertEquals(FlvConstants.TAG_VIDEO, splicedSeg1Tags[2].type)
        assertEquals(285_066L, splicedSeg1Tags[2].timestampMs)
        assertEquals(285_106L, splicedSeg1Tags[2].ptsMs)

        assertEquals(FlvConstants.TAG_AUDIO, splicedSeg1Tags[3].type)
        assertEquals(285_054L, splicedSeg1Tags[3].timestampMs)

        assertEquals(FlvConstants.TAG_VIDEO, splicedSeg1Tags[4].type)
        assertEquals(285_099L, splicedSeg1Tags[4].timestampMs)
    }

    @Test
    fun continuationStreamFromLaggingCdnOrOverlappingGopUngatesWithinOneToTwoKeyframes() {
        // Case 1: Overlapping GOP from same epoch (284,000 ms -> 286,000 ms vs lastVideoTs = 285,000 ms)
        run {
            val splicer = FlvTagSplicer()
            val out = ByteArrayOutputStream()
            val seg0 = flvHeader() +
                makeAvcTag(0L, ctsMs = 0, keyframe = true, seqHeader = true) +
                makeAvcTag(285_000L, ctsMs = 0, keyframe = true)
            splicer.processChunk(seg0, out = out)

            splicer.beginContinuationSegment()
            val seg1 = flvHeader() +
                makeAvcTag(0L, ctsMs = 0, keyframe = true, seqHeader = true) +
                makeAvcTag(284_000L, ctsMs = 0, keyframe = true) + // keyframe #1 overlaps -> skipped
                makeAvcTag(284_500L, ctsMs = 0, keyframe = false) +
                makeAvcTag(286_000L, ctsMs = 0, keyframe = true) + // keyframe #2 ahead -> ungates cleanly with 0 offset
                makeAvcTag(286_033L, ctsMs = 0, keyframe = false)
            splicer.processChunk(seg1, out = out)

            assertFalse(splicer.waitingKeyframe)
            val tags = parseAllTagsFromValidFlv(out.toByteArray())
            assertEquals(listOf(0L, 285_000L, 286_000L, 286_033L), tags.map { it.timestampMs })
        }

        // Case 2: Persistent 1,000+ ms lagging backup CDN (283,500 ms -> 284,500 ms vs lastVideoTs = 285,000 ms)
        // Keyframe #1 (283,500 ms) skipped as potential overlap; Keyframe #2 (284,500 ms) immediately rebases to 285,033 ms!
        run {
            val splicer = FlvTagSplicer()
            val out = ByteArrayOutputStream()
            val seg0 = flvHeader() +
                makeAvcTag(0L, ctsMs = 0, keyframe = true, seqHeader = true) +
                makeAvcTag(285_000L, ctsMs = 0, keyframe = true)
            splicer.processChunk(seg0, out = out)

            splicer.beginContinuationSegment()
            val seg1Key1 = flvHeader() +
                makeAvcTag(0L, ctsMs = 0, keyframe = true, seqHeader = true) +
                makeAvcTag(283_500L, ctsMs = 0, keyframe = true)
            splicer.processChunk(seg1Key1, out = out)
            assertTrue("First overlapping keyframe is skipped once", splicer.waitingKeyframe)

            val seg1Key2 = makeAvcTag(284_500L, ctsMs = 0, keyframe = true) +
                makeAvcTag(284_533L, ctsMs = 0, keyframe = false)
            splicer.processChunk(seg1Key2, out = out)
            assertFalse("Second lagging keyframe must immediately ungate and rebase", splicer.waitingKeyframe)

            val tags = parseAllTagsFromValidFlv(out.toByteArray())
            assertEquals(listOf(0L, 285_000L, 285_033L, 285_066L), tags.map { it.timestampMs })
        }
    }

    @Test
    fun replayAfterAnEarlierClockResetKeepsTheOffsetOnlyForTheMatchingSource() {
        val splicer = FlvTagSplicer()
        val out = ByteArrayOutputStream()
        fun key(time: Long) = makeAvcTag(time, 0, true)
        fun inter(time: Long) = makeAvcTag(time, 0, false)
        val seq = makeAvcTag(0, 0, true, true)
        splicer.processChunk(flvHeader() + seq + key(100_000), out = out)
        splicer.beginContinuationSegment()
        splicer.processChunk(flvHeader() + seq + key(0) + key(5000) + inter(5033), out = out)
        assertEquals(105_066L, splicer.timeline.lastVideoTs)
        splicer.beginContinuationSegment()
        splicer.processChunk(flvHeader() + seq + key(5000) + inter(5033) + inter(5066), out = out)
        assertEquals(105_099L, splicer.timeline.lastVideoTs)
        assertEquals(
            listOf(100_000L, 100_033L, 105_033L, 105_066L, 105_099L),
            parseAllTagsFromValidFlv(out.toByteArray()).filterNot { it.isSequenceHeader }.map { it.timestampMs }
        )
    }

    @Test
    fun playbackCompactsOnlyContinuationGapsOver500msFromTheLaterTrack() {
        fun play(splicer: FlvTagSplicer, gap: Long): List<Long> {
            val out = ByteArrayOutputStream()
            splicer.processChunk(flvHeader() + makeAvcTag(10_000, 0, true) + makeSimpleAudioTag(10_250), out = out)
            splicer.beginContinuationSegment()
            // Pre-keyframe media must not consume the one boundary check.
            splicer.processChunk(flvHeader() + makeSimpleAudioTag(10_300) + makeAvcTag(10_333, 0, false), out = out)
            val key = 10_250L + gap
            splicer.processChunk(
                makeAvcTag(key, 0, true) + makeSimpleAudioTag(key) + makeSimpleAudioTag(key + 21) +
                    makeAvcTag(key + 33, 0, false) + makeAvcTag(key + 2_033, 0, true),
                out = out
            )
            return assertStrictFlvBinaryFraming(out.toByteArray()).map { it.timestampMs }
        }

        fun expected(key: Long) = listOf(10_000L, 10_250L, key, key, key + 21, key + 33, key + 2_033)
        assertEquals(expected(10_751), play(FlvTagSplicer(), 501))
        assertEquals(expected(10_750), play(FlvTagSplicer(compactPlaybackGaps = true), 500))
        assertEquals(expected(10_283), play(FlvTagSplicer(compactPlaybackGaps = true), 501))
    }

    @Test
    fun playbackAlignsChangedCodecHeadersAndClampsEarlyAudioWithoutMovingLaterFrames() {
        val splicer = FlvTagSplicer(compactPlaybackGaps = true)
        val out = ByteArrayOutputStream()
        fun headers(level: Byte, aac: Byte) = flvHeader() +
            buildAvcSequenceHeaderTag(0, byteArrayOf(0x67, 0x64, 0, level), byteArrayOf(0x68, 1)) +
            makeFlvTag(FlvConstants.TAG_AUDIO, 0, byteArrayOf(0xAF.toByte(), 0, aac, 0x10))
        splicer.processChunk(headers(31, 0x12) + makeAvcTag(10_000, 0, true) + makeSimpleAudioTag(10_020), out = out)
        splicer.beginContinuationSegment()
        splicer.processChunk(
            headers(40, 0x11) + buildAvcNaluTag(19_000, -12, true, byteArrayOf(0x65, 1)) +
                makeSimpleAudioTag(18_960) + makeSimpleAudioTag(19_000) + makeAvcTag(19_033, 0, false),
            out = out
        )
        val tags = assertStrictFlvBinaryFraming(out.toByteArray()).drop(4)
        assertEquals(listOf(true, false, true, false, false, false), tags.map { it.isSequenceHeader })
        assertEquals(listOf(10_053L, 10_053L, 10_021L, 10_021L, 10_053L, 10_086L), tags.map { it.timestampMs })
        assertEquals(10_041L, tags[1].ptsMs)
    }

    @Test
    fun playbackMatchesReplayedKeyframesInSourceTimeAcrossConsecutiveGaps() {
        val splicer = FlvTagSplicer(compactPlaybackGaps = true)
        val out = ByteArrayOutputStream()
        fun key(time: Long) = makeAvcTag(time, 0, true)
        fun inter(time: Long) = makeAvcTag(time, 0, false)
        splicer.processChunk(flvHeader() + key(10_000) + makeSimpleAudioTag(10_010), out = out)
        val replay = key(14_000) + makeSimpleAudioTag(14_012) + inter(14_033)
        splicer.beginContinuationSegment()
        splicer.processChunk(flvHeader() + replay, out = out)
        splicer.beginContinuationSegment()
        splicer.processChunk(flvHeader() + replay, out = out)
        // Audio is the first unseen tag. The later 2 s GOP interval belongs to this segment.
        splicer.processChunk(makeSimpleAudioTag(16_012) + inter(16_033) + key(18_000), out = out)
        splicer.beginContinuationSegment()
        splicer.processChunk(flvHeader() + key(18_000) + makeSimpleAudioTag(18_012) + key(20_000), out = out)
        assertEquals(
            listOf(10_000L, 10_010L, 10_043L, 10_055L, 10_076L, 10_109L, 10_130L, 12_097L, 12_109L, 14_097L),
            assertStrictFlvBinaryFraming(out.toByteArray()).map { it.timestampMs }
        )
    }

    @Test
    fun demuxerSkipsMidStreamResent13ByteFlvHeaderWithoutCorruptingDemuxing() {
        val streamWithMidStreamHeader = ByteArrayOutputStream().apply {
            write(flvHeader())
            write(makeAvcTag(100L, ctsMs = 0, keyframe = true))
            write(makeFlvTag(FlvConstants.TAG_AUDIO, 120L, byteArrayOf(0xAF.toByte(), 0x01, 0x01)))
            // Upstream CDN/proxy unexpectedly resends 13-byte FLV file header mid-stream!
            write(flvHeader())
            write(makeAvcTag(160L, ctsMs = 20, keyframe = true))
            write(makeFlvTag(FlvConstants.TAG_AUDIO, 180L, byteArrayOf(0xAF.toByte(), 0x01, 0x02)))
        }.toByteArray()

        val demux = FlvDemuxer()
        val parsed = ArrayList<FlvTag>()
        // Feed 1 byte at a time to exercise partial header boundaries (< 3, < 9, < 13 bytes)
        for (b in streamWithMidStreamHeader) {
            demux.push(byteArrayOf(b))
            while (true) {
                val tag = demux.nextTag() ?: break
                parsed.add(tag)
            }
        }

        assertEquals(4, parsed.size)
        assertEquals(listOf(100L, 120L, 160L, 180L), parsed.map { it.timestampMs })
        assertEquals(180L, parsed[2].ptsMs)
        assertEquals(0, demux.pendingBytes)
    }

    @Test
    fun midSegmentBackwardTimestampResetDynamicallyRebasesMonotonically() {
        val splicer = FlvTagSplicer()
        val out = ByteArrayOutputStream()

        val seg0 = flvHeader() +
            makeAvcTag(0L, ctsMs = 0, keyframe = true, seqHeader = true) +
            makeAvcTag(100_000L, ctsMs = 0, keyframe = true)
        splicer.processChunk(seg0, out = out)

        splicer.beginContinuationSegment()
        val seg1WithMidReset = flvHeader() +
            makeAvcTag(101_000L, ctsMs = 0, keyframe = true) +
            makeAvcTag(101_033L, ctsMs = 0, keyframe = false) +
            // Upstream encoder reconnects mid-connection and resets timestamps back to 0 ms
            makeAvcTag(0L, ctsMs = 0, keyframe = true) +
            makeAvcTag(33L, ctsMs = 0, keyframe = false)
        splicer.processChunk(seg1WithMidReset, out = out)

        val tags = parseAllTagsFromValidFlv(out.toByteArray())
        assertEquals(listOf(0L, 100_000L, 101_000L, 101_033L, 101_066L, 101_099L), tags.map { it.timestampMs })
    }

    private fun buildAvcSequenceHeaderTag(
        timestampMs: Long,
        sps: ByteArray,
        pps: ByteArray
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x17) // keyframe (1) | AVC (7)
        out.write(0x00) // AVCPacketType = 0 (sequence header)
        out.write(byteArrayOf(0x00, 0x00, 0x00)) // CompositionTime = 0
        // AVCDecoderConfigurationRecord
        out.write(0x01) // configurationVersion = 1
        out.write(sps.getOrElse(1) { 0x64 }.toInt() and 0xFF) // AVCProfileIndication
        out.write(sps.getOrElse(2) { 0x00 }.toInt() and 0xFF) // profile_compatibility
        out.write(sps.getOrElse(3) { 0x1F }.toInt() and 0xFF) // AVCLevelIndication
        out.write(0xFF) // 6 bits reserved (111111) | lengthSizeMinusOne (3 -> 4 bytes)
        out.write(0xE1) // 3 bits reserved (111) | numOfSps = 1
        out.write((sps.size ushr 8) and 0xFF)
        out.write(sps.size and 0xFF)
        out.write(sps)
        out.write(0x01) // numOfPps = 1
        out.write((pps.size ushr 8) and 0xFF)
        out.write(pps.size and 0xFF)
        out.write(pps)
        return makeFlvTag(FlvConstants.TAG_VIDEO, timestampMs, out.toByteArray())
    }

    private fun buildAvcNaluTag(
        timestampMs: Long,
        ctsMs: Int,
        keyframe: Boolean,
        nalu: ByteArray
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(if (keyframe) 0x17 else 0x27)
        out.write(0x01) // AVCPacketType = 1 (AVC NALU)
        out.write((ctsMs ushr 16) and 0xFF)
        out.write((ctsMs ushr 8) and 0xFF)
        out.write(ctsMs and 0xFF)
        out.write((nalu.size ushr 24) and 0xFF)
        out.write((nalu.size ushr 16) and 0xFF)
        out.write((nalu.size ushr 8) and 0xFF)
        out.write(nalu.size and 0xFF)
        out.write(nalu)
        return makeFlvTag(FlvConstants.TAG_VIDEO, timestampMs, out.toByteArray())
    }

    private fun assertStrictFlvBinaryFraming(bytes: ByteArray): List<FlvTag> {
        assertTrue("FLV stream must be >= 13 bytes", bytes.size >= 13)
        assertEquals('F'.code.toByte(), bytes[0])
        assertEquals('L'.code.toByte(), bytes[1])
        assertEquals('V'.code.toByte(), bytes[2])
        val headerOffset = ByteBuffer.wrap(bytes, 5, 4).int
        assertEquals(9, headerOffset)
        assertEquals(0, ByteBuffer.wrap(bytes, 9, 4).int)

        var pos = 13
        while (pos < bytes.size) {
            assertTrue("Truncated tag header at $pos / ${bytes.size}", pos + 11 <= bytes.size)
            val tagType = bytes[pos].toInt() and 0x1F
            assertTrue(
                "Invalid FLV tag type $tagType at byte $pos",
                tagType == FlvConstants.TAG_VIDEO ||
                    tagType == FlvConstants.TAG_AUDIO ||
                    tagType == FlvConstants.TAG_SCRIPT
            )
            val dataSize = ((bytes[pos + 1].toInt() and 0xFF) shl 16) or
                ((bytes[pos + 2].toInt() and 0xFF) shl 8) or
                (bytes[pos + 3].toInt() and 0xFF)
            val tagEnd = pos + 11 + dataSize
            assertTrue("Truncated tag body/prevSize at $pos (need ${tagEnd + 4}, have ${bytes.size})", tagEnd + 4 <= bytes.size)
            val prevTagSize = ByteBuffer.wrap(bytes, tagEnd, 4).int
            assertEquals("PreviousTagSize mismatch at byte $tagEnd", 11 + dataSize, prevTagSize)
            pos = tagEnd + 4
        }
        assertEquals("Stream must end cleanly on exact FLV tag boundary", bytes.size, pos)
        return parseAllTagsFromValidFlv(bytes)
    }

    @Test
    fun segment0NeverEmitsPartialTagBytesOnMidTagTruncationBeforeContinuationSplice() {
        val splicer = FlvTagSplicer(enableAvSync = false)
        val combinedOut = ByteArrayOutputStream()

        val largeKeyframePayload = ByteArray(256) { (it and 0xFF).toByte() }
        val truncatedMidStreamTag = buildAvcNaluTag(
            timestampMs = 1040L,
            ctsMs = 0,
            keyframe = false,
            nalu = ByteArray(300) { 0x41 }
        )

        val seg0CompletePrefix = ByteArrayOutputStream().apply {
            write(flvHeader())
            write(makeFlvTag(FlvConstants.TAG_SCRIPT, 0L, byteArrayOf(0x02, 0x00, 0x0A)))
            write(makeAvcTag(0L, ctsMs = 0, keyframe = true, seqHeader = true))
            write(makeFlvTag(FlvConstants.TAG_AUDIO, 0L, byteArrayOf(0xAF.toByte(), 0x00, 0x12, 0x10)))
            write(buildAvcNaluTag(1000L, ctsMs = 0, keyframe = true, nalu = largeKeyframePayload))
            write(makeFlvTag(FlvConstants.TAG_AUDIO, 1020L, byteArrayOf(0xAF.toByte(), 0x01, 0x77)))
        }.toByteArray()

        // Append ONLY the first 87 bytes of the 324-byte `truncatedMidStreamTag` to simulate mid-tag socket EOF!
        val seg0TruncatedBytes = seg0CompletePrefix + truncatedMidStreamTag.copyOfRange(0, 87)

        // Feed Segment 0 in irregular prime-sized socket chunks (7 and 19 bytes)
        var cursor = 0
        var toggle = false
        while (cursor < seg0TruncatedBytes.size) {
            val step = minOf(if (toggle) 19 else 7, seg0TruncatedBytes.size - cursor)
            toggle = !toggle
            splicer.processChunk(seg0TruncatedBytes, cursor, step, combinedOut)
            cursor += step
        }

        // Before continuation starts, output MUST exactly match seg0CompletePrefix (0 bytes of unfinished tag leaked!)
        assertArrayEquals(
            "Segment 0 must withhold incomplete trailing FLV tag bytes",
            seg0CompletePrefix,
            combinedOut.toByteArray()
        )
        assertEquals(1000L, splicer.timeline.lastVideoTs)
        assertEquals(1020L, splicer.timeline.lastAudioTs)

        // Switch to Segment 1 mid-tag and feed in 11-byte chunks
        splicer.beginContinuationSegment()
        val seg1Bytes = ByteArrayOutputStream().apply {
            write(flvHeader())
            write(makeAvcTag(0L, ctsMs = 0, keyframe = true, seqHeader = true))
            write(makeFlvTag(FlvConstants.TAG_AUDIO, 0L, byteArrayOf(0xAF.toByte(), 0x00, 0x12, 0x10)))
            write(buildAvcNaluTag(1500L, ctsMs = 20, keyframe = true, nalu = byteArrayOf(0x65, 0x11, 0x22)))
            write(makeFlvTag(FlvConstants.TAG_AUDIO, 1520L, byteArrayOf(0xAF.toByte(), 0x01, 0x78)))
        }.toByteArray()

        var c1 = 0
        while (c1 < seg1Bytes.size) {
            val step = minOf(11, seg1Bytes.size - c1)
            splicer.processChunk(seg1Bytes, c1, step, combinedOut)
            c1 += step
        }

        // Verify 100% strict FLV binary framing and PreviousTagSize integrity across the mid-tag splice!
        val tags = assertStrictFlvBinaryFraming(combinedOut.toByteArray())
        assertEquals(7, tags.size)
        assertEquals(listOf(0L, 0L, 0L, 1000L, 1020L, 1500L, 1520L), tags.map { it.timestampMs })
    }

    @Test
    fun demuxerSkipHeaderClampsUnsigned32BitDataOffsetWithoutSignedOverflow() {
        // Craft FLV header with dataOffset = 0xFFFF_FFFF (unsigned 4,294,967,295 -> signed -1 if unclamped!)
        val malformedHeader = ByteBuffer.allocate(13).apply {
            put('F'.code.toByte())
            put('L'.code.toByte())
            put('V'.code.toByte())
            put(1)
            put(5)
            putInt(-1) // 0xFFFFFFFF unsigned
            putInt(0)
        }.array()

        val demux = FlvDemuxer()
        demux.push(malformedHeader)
        // Must NOT overflow `totalHeaderLen = -1 + 4 = 3` and falsely mark headerDone with only 13 bytes!
        assertFalse(demux.skipHeader())
        assertFalse(demux.headerDone)
    }

    @Test
    fun nonAacMp3AndPcmAudioTagsWithZeroSecondByteAreNeverMisclassifiedAsSequenceHeaders() {
        // MP3 (soundFormat = 2 -> 0x2F) with second byte == 0x00 (valid MP3 frame byte, NOT a sequence header!)
        val mp3TagZeroSecond = makeFlvTag(FlvConstants.TAG_AUDIO, 500L, byteArrayOf(0x2F, 0x00, 0x55, 0x66))
        // Linear PCM little-endian (soundFormat = 3 -> 0x3F) with second byte == 0x00
        val pcmTagZeroSecond = makeFlvTag(FlvConstants.TAG_AUDIO, 520L, byteArrayOf(0x3F, 0x00, 0x11, 0x22))
        // AAC (soundFormat = 10 -> 0xAF) with second byte == 0x00 -> IS sequence header
        val aacSeqTag = makeFlvTag(FlvConstants.TAG_AUDIO, 0L, byteArrayOf(0xAF.toByte(), 0x00, 0x12, 0x10))
        // Enhanced Audio (soundFormat = 9 -> 0x90, packetType = 0) -> IS sequence header
        val exAudioSeqTag = makeFlvTag(
            FlvConstants.TAG_AUDIO,
            0L,
            byteArrayOf(0x90.toByte(), 'O'.code.toByte(), 'p'.code.toByte(), 'u'.code.toByte(), 's'.code.toByte())
        )
        // Enhanced Audio coded frame (soundFormat = 9 -> 0x91, packetType = 1) with second byte == 0x00 -> NOT sequence header
        val exAudioCodedZeroSecond = makeFlvTag(FlvConstants.TAG_AUDIO, 540L, byteArrayOf(0x91.toByte(), 0x00, 0x77))

        val splicer = FlvTagSplicer()
        val out = ByteArrayOutputStream()
        val seg0 = flvHeader() +
            makeAvcTag(0L, ctsMs = 0, keyframe = true, seqHeader = true) +
            makeAvcTag(480L, ctsMs = 0, keyframe = true) +
            mp3TagZeroSecond
        splicer.processChunk(seg0, out = out)

        // On continuation segment, MP3 and PCM frames with second == 0x00 must NOT be dropped as sequence headers!
        splicer.beginContinuationSegment()
        val seg1 = flvHeader() +
            makeAvcTag(0L, ctsMs = 0, keyframe = true, seqHeader = true) +
            makeAvcTag(1000L, ctsMs = 0, keyframe = true) +
            makeFlvTag(FlvConstants.TAG_AUDIO, 1010L, byteArrayOf(0x2F, 0x00, 0x77, 0x88.toByte())) +
            makeFlvTag(FlvConstants.TAG_AUDIO, 1030L, byteArrayOf(0x3F, 0x00, 0x99.toByte(), 0xAA.toByte()))
        splicer.processChunk(seg1, out = out)

        val demux = FlvDemuxer()
        demux.push(flvHeader() + mp3TagZeroSecond + pcmTagZeroSecond + aacSeqTag + exAudioSeqTag + exAudioCodedZeroSecond)
        assertFalse(demux.nextTag()!!.isSequenceHeader)
        assertFalse(demux.nextTag()!!.isSequenceHeader)
        assertTrue(demux.nextTag()!!.isSequenceHeader)
        assertTrue(demux.nextTag()!!.isSequenceHeader)
        assertFalse(demux.nextTag()!!.isSequenceHeader)

        val splicedTags = assertStrictFlvBinaryFraming(out.toByteArray())
        assertEquals(listOf(0L, 480L, 500L, 1000L, 1010L, 1030L), splicedTags.map { it.timestampMs })
    }

    @Test
    fun perTrackSequenceHeadersNeverDropInitialAudioSeqHeaderWhenOnlyVideoHadHistoryAndViceVersa() {
        // 1. Video-only Segment 0 -> Audio track starts in Segment 1
        run {
            val splicer = FlvTagSplicer()
            val out = ByteArrayOutputStream()
            val seg0VideoOnly = flvHeader() +
                makeAvcTag(0L, ctsMs = 0, keyframe = true, seqHeader = true) +
                makeAvcTag(1000L, ctsMs = 0, keyframe = true)
            splicer.processChunk(seg0VideoOnly, out = out)

            splicer.beginContinuationSegment()
            val seg1WithNewAudio = flvHeader() +
                makeAvcTag(0L, ctsMs = 0, keyframe = true, seqHeader = true) + // unchanged video config -> drop
                makeFlvTag(FlvConstants.TAG_AUDIO, 0L, byteArrayOf(0xAF.toByte(), 0x00, 0x12, 0x10)) + // FIRST audio config -> MUST KEEP!
                makeFlvTag(FlvConstants.TAG_AUDIO, 1200L, byteArrayOf(0xAF.toByte(), 0x01, 0x01)) + // gated before video keyframe
                makeAvcTag(1500L, ctsMs = 0, keyframe = true) + // ungates here
                makeFlvTag(FlvConstants.TAG_AUDIO, 1520L, byteArrayOf(0xAF.toByte(), 0x01, 0x02)) // first ungated audio frame
            splicer.processChunk(seg1WithNewAudio, out = out)

            val tags = assertStrictFlvBinaryFraming(out.toByteArray())
            // Expected: [VideoSeq(0), VideoKey(1000), VideoKey(1500), AudioSeq(1520), AudioFrame(1520)]
            assertEquals(5, tags.size)
            assertTrue(tags[0].type == FlvConstants.TAG_VIDEO && tags[0].isSequenceHeader)
            assertTrue(tags[2].type == FlvConstants.TAG_VIDEO && tags[2].isKeyframe && tags[2].timestampMs == 1500L)
            assertTrue(tags[3].type == FlvConstants.TAG_AUDIO && tags[3].isSequenceHeader && tags[3].timestampMs == 1520L)
            assertTrue(tags[4].type == FlvConstants.TAG_AUDIO && !tags[4].isSequenceHeader && tags[4].timestampMs == 1520L)
        }

        // 2. Audio-only Segment 0 -> Video track starts in Segment 1
        run {
            val splicer = FlvTagSplicer()
            val out = ByteArrayOutputStream()
            val seg0AudioOnly = flvHeader() +
                makeFlvTag(FlvConstants.TAG_AUDIO, 0L, byteArrayOf(0xAF.toByte(), 0x00, 0x12, 0x10)) +
                makeFlvTag(FlvConstants.TAG_AUDIO, 1000L, byteArrayOf(0xAF.toByte(), 0x01, 0x11))
            splicer.processChunk(seg0AudioOnly, out = out)

            splicer.beginContinuationSegment()
            val seg1WithNewVideo = flvHeader() +
                makeAvcTag(0L, ctsMs = 0, keyframe = true, seqHeader = true) + // FIRST video config -> MUST KEEP!
                makeFlvTag(FlvConstants.TAG_AUDIO, 0L, byteArrayOf(0xAF.toByte(), 0x00, 0x12, 0x10)) + // unchanged audio -> drop
                makeFlvTag(FlvConstants.TAG_AUDIO, 1050L, byteArrayOf(0xAF.toByte(), 0x01, 0x12)) +
                makeAvcTag(1060L, ctsMs = 0, keyframe = false) + // P-frame before first video keyframe -> must drop
                makeAvcTag(1100L, ctsMs = 0, keyframe = true)
            splicer.processChunk(seg1WithNewVideo, out = out)

            val tags = assertStrictFlvBinaryFraming(out.toByteArray())
            // Expected: [AudioSeq(0), Audio(1000), Audio(1050), VideoSeq(1100), VideoKey(1100)]
            assertEquals(5, tags.size)
            assertTrue(tags[3].type == FlvConstants.TAG_VIDEO && tags[3].isSequenceHeader && tags[3].timestampMs == 1100L)
            assertTrue(tags[4].type == FlvConstants.TAG_VIDEO && tags[4].isKeyframe && tags[4].timestampMs == 1100L)
        }
    }

    @Test
    fun changedSequenceHeadersEmitUpdatedTagsAndPrependInBandAvcSpsPpsOnFirstUngatedKeyframe() {
        val sps1 = byteArrayOf(0x67, 0x64, 0x00, 0x1F, 0xAC.toByte())
        val pps1 = byteArrayOf(0x68, 0xEB.toByte(), 0xE3.toByte(), 0xCB.toByte())

        val sps2 = byteArrayOf(0x67, 0x64, 0x00, 0x28, 0xAD.toByte(), 0x84.toByte(), 0x01)
        val pps2 = byteArrayOf(0x68, 0xEE.toByte(), 0x3C, 0x80.toByte(), 0x11)
        val idrNalu = byteArrayOf(0x65, 0x88.toByte(), 0x84.toByte(), 0x21)
        val pNalu = byteArrayOf(0x41, 0x9A.toByte(), 0x01)

        val splicer = FlvTagSplicer()
        val out = ByteArrayOutputStream()

        // Segment 0 with 1080p SPS1/PPS1 and 48kHz AAC [0x12, 0x10]
        val seg0 = ByteArrayOutputStream().apply {
            write(flvHeader())
            write(buildAvcSequenceHeaderTag(0L, sps1, pps1))
            write(makeFlvTag(FlvConstants.TAG_AUDIO, 0L, byteArrayOf(0xAF.toByte(), 0x00, 0x12, 0x10)))
            write(buildAvcNaluTag(10_000L, ctsMs = 40, keyframe = true, nalu = byteArrayOf(0x65, 0x01)))
            write(makeFlvTag(FlvConstants.TAG_AUDIO, 10_020L, byteArrayOf(0xAF.toByte(), 0x01, 0xAA.toByte())))
        }.toByteArray()
        splicer.processChunk(seg0, out = out)

        // Segment 1 switches encoder parameters to SPS2/PPS2 and 44.1kHz AAC [0x11, 0x90] and resets ts to 0
        splicer.beginContinuationSegment()
        val seg1 = ByteArrayOutputStream().apply {
            write(flvHeader())
            write(buildAvcSequenceHeaderTag(0L, sps2, pps2))
            write(makeFlvTag(FlvConstants.TAG_AUDIO, 0L, byteArrayOf(0xAF.toByte(), 0x00, 0x11, 0x90.toByte())))
            write(buildAvcNaluTag(0L, ctsMs = 40, keyframe = true, nalu = idrNalu))
            write(buildAvcNaluTag(33L, ctsMs = 0, keyframe = false, nalu = pNalu))
            write(makeFlvTag(FlvConstants.TAG_AUDIO, 10L, byteArrayOf(0xAF.toByte(), 0x01, 0xBB.toByte())))
        }.toByteArray()
        splicer.processChunk(seg1, out = out)

        val allTags = assertStrictFlvBinaryFraming(out.toByteArray())
        // seg0 = 4 tags; seg1 = [UpdatedVideoSeq, KeyframeWithInBandSpsPps, PFrame, UpdatedAudioSeq, AudioFrame] = 5 tags
        assertEquals(9, allTags.size)

        val rebasedAnchor = 10_020L + 33L // anchored to max(10_000, 10_020) + 33 = 10_053L
        val updatedVideoSeq = allTags[4]
        assertEquals(FlvConstants.TAG_VIDEO, updatedVideoSeq.type)
        assertTrue(updatedVideoSeq.isSequenceHeader)
        assertEquals(rebasedAnchor, updatedVideoSeq.timestampMs)

        val splicedKeyframe = allTags[5]
        assertEquals(FlvConstants.TAG_VIDEO, splicedKeyframe.type)
        assertTrue(splicedKeyframe.isKeyframe)
        assertFalse(splicedKeyframe.isSequenceHeader)
        assertEquals(rebasedAnchor, splicedKeyframe.timestampMs)
        assertEquals(rebasedAnchor + 40L, splicedKeyframe.ptsMs)

        // Verify in-band payload inside splicedKeyframe:
        // bytes 11..15 = [0x17, 0x01, 0x00, 0x00, 0x28(40ms)]
        // bytes 16..(raw.size - 5) = [4B len][sps2][4B len][pps2][4B len][idrNalu]
        val expectedNaluPayload = ByteBuffer.allocate(4 + sps2.size + 4 + pps2.size + 4 + idrNalu.size).apply {
            putInt(sps2.size)
            put(sps2)
            putInt(pps2.size)
            put(pps2)
            putInt(idrNalu.size)
            put(idrNalu)
        }.array()
        val actualNaluPayload = splicedKeyframe.raw.copyOfRange(16, splicedKeyframe.raw.size - 4)
        assertArrayEquals(expectedNaluPayload, actualNaluPayload)

        // Subsequent P-frame must NOT have SPS/PPS prepended
        val subsequentP = allTags[6]
        val actualPNaluPayload = subsequentP.raw.copyOfRange(16, subsequentP.raw.size - 4)
        assertEquals(4 + pNalu.size, actualPNaluPayload.size)

        // Updated Audio Sequence Header emitted right before first ungated Audio frame at rebased timestamp
        val updatedAudioSeq = allTags[7]
        val splicedAudioFrame = allTags[8]
        assertTrue(updatedAudioSeq.type == FlvConstants.TAG_AUDIO && updatedAudioSeq.isSequenceHeader)
        assertEquals(rebasedAnchor + 10L, updatedAudioSeq.timestampMs)
        assertEquals(rebasedAnchor + 10L, splicedAudioFrame.timestampMs)

        // Bounds-check verification on truncated/malformed AVCDecoderConfigurationRecord payloads
        assertNull(FlvTagSplicer.parseAvcInBandSpsPps(byteArrayOf(0x17, 0x00, 0x00)))
        assertNull(
            FlvTagSplicer.parseAvcInBandSpsPps(
                byteArrayOf(0x17, 0x00, 0, 0, 0, 0x01, 0x64, 0x00, 0x1F, 0xFF.toByte(), 0xE1.toByte(), 0x00, 0x50, 0x67)
            )
        )
    }

    @Test
    fun caseCRebaseAnchorsToMaxOfVideoAndAudioSoAheadAudioIsNeverSquashedInto1msSteps() {
        val splicer = FlvTagSplicer()
        val out = ByteArrayOutputStream()

        // Segment 0 ends with Audio 250ms AHEAD of Video (lastVideoTs = 285_000, lastAudioTs = 285_250)
        val seg0 = ByteArrayOutputStream().apply {
            write(flvHeader())
            write(makeAvcTag(0L, ctsMs = 0, keyframe = true, seqHeader = true))
            write(makeFlvTag(FlvConstants.TAG_AUDIO, 0L, byteArrayOf(0xAF.toByte(), 0x00, 0x12, 0x10)))
            write(makeAvcTag(285_000L, ctsMs = 0, keyframe = true))
            write(makeFlvTag(FlvConstants.TAG_AUDIO, 285_250L, byteArrayOf(0xAF.toByte(), 0x01, 0x01)))
        }.toByteArray()
        splicer.processChunk(seg0, out = out)

        // Segment 1 resets timestamps to 0 ms
        splicer.beginContinuationSegment()
        val seg1 = ByteArrayOutputStream().apply {
            write(flvHeader())
            write(makeAvcTag(0L, ctsMs = 0, keyframe = true, seqHeader = true))
            write(makeFlvTag(FlvConstants.TAG_AUDIO, 0L, byteArrayOf(0xAF.toByte(), 0x00, 0x12, 0x10)))
            write(makeAvcTag(0L, ctsMs = 0, keyframe = true))
            write(makeFlvTag(FlvConstants.TAG_AUDIO, 0L, byteArrayOf(0xAF.toByte(), 0x01, 0x02)))
            write(makeFlvTag(FlvConstants.TAG_AUDIO, 21L, byteArrayOf(0xAF.toByte(), 0x01, 0x03)))
            write(makeAvcTag(33L, ctsMs = 0, keyframe = false))
            write(makeFlvTag(FlvConstants.TAG_AUDIO, 42L, byteArrayOf(0xAF.toByte(), 0x01, 0x04)))
        }.toByteArray()
        splicer.processChunk(seg1, out = out)

        val seg1Tags = assertStrictFlvBinaryFraming(out.toByteArray()).drop(4)
        // Anchor must be max(285_000, 285_250) + 33 = 285_283 ms, preserving exact 21ms audio cadence!
        assertEquals(285_283L, seg1Tags[0].timestampMs) // Video 0 -> 285_283
        assertEquals(285_283L, seg1Tags[1].timestampMs) // Audio 0 -> 285_283
        assertEquals(285_304L, seg1Tags[2].timestampMs) // Audio 21 -> 285_304 (+21ms, NOT squashed!)
        assertEquals(285_316L, seg1Tags[3].timestampMs) // Video 33 -> 285_316 (+33ms)
        assertEquals(285_325L, seg1Tags[4].timestampMs) // Audio 42 -> 285_325 (+21ms)
    }

    private fun flvHeaderWithFlags(flags: Int): ByteArray = ByteBuffer.allocate(13).apply {
        put('F'.code.toByte())
        put('L'.code.toByte())
        put('V'.code.toByte())
        put(1)
        put((flags and 0xFF).toByte())
        putInt(9)
        putInt(0)
    }.array()

    private fun buildValidOnMetaDataScriptTag(): ByteArray {
        // Minimal valid AMF0: String("onMetaData") + ECMAArray(count=0) + ObjectEnd(0x00, 0x00, 0x09)
        val nameBytes = "onMetaData".toByteArray(Charsets.UTF_8)
        val payload = ByteArrayOutputStream().apply {
            write(0x02) // AMF_DATA_TYPE_STRING
            write((nameBytes.size ushr 8) and 0xFF)
            write(nameBytes.size and 0xFF)
            write(nameBytes)
            write(0x08) // AMF_DATA_TYPE_MIXEDARRAY
            write(byteArrayOf(0x00, 0x00, 0x00, 0x00)) // 0 entries
            write(byteArrayOf(0x00, 0x00, 0x09)) // ObjectEnd
        }.toByteArray()
        return makeFlvTag(FlvConstants.TAG_SCRIPT, 0L, payload)
    }

    @OptIn(UnstableApi::class)
    private class CapturingTrackOutput(
        val id: Int,
        val type: Int
    ) : TrackOutput {
        var format: Format? = null
        var sampleCount: Int = 0
        var totalSampleBytes: Int = 0
        val timestamps = mutableListOf<Long>()
        val samples = ByteArrayOutputStream()

        override fun format(format: Format) {
            this.format = format
        }

        override fun sampleData(
            input: DataReader,
            length: Int,
            allowEndOfInput: Boolean,
            sampleDataPart: Int
        ): Int {
            val buf = ByteArray(length)
            val read = input.read(buf, 0, length)
            if (read == C.RESULT_END_OF_INPUT) {
                if (allowEndOfInput) return C.RESULT_END_OF_INPUT
                throw java.io.EOFException()
            }
            return read
        }

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            samples.write(data.data, data.position, length)
            data.skipBytes(length)
        }

        override fun sampleMetadata(
            timeUs: Long,
            flags: Int,
            size: Int,
            offset: Int,
            cryptoData: TrackOutput.CryptoData?
        ) {
            sampleCount += 1
            timestamps.add(timeUs)
            totalSampleBytes += size
        }
    }

    @OptIn(UnstableApi::class)
    private class CapturingExtractorOutput : ExtractorOutput {
        val tracks = LinkedHashMap<Int, CapturingTrackOutput>()
        var tracksEnded: Boolean = false

        override fun track(id: Int, type: Int): TrackOutput =
            tracks.getOrPut(id) { CapturingTrackOutput(id, type) }

        override fun endTracks() {
            tracksEnded = true
        }

        override fun seekMap(seekMap: SeekMap) = Unit
    }

    @OptIn(UnstableApi::class)
    @Suppress("DEPRECATION")
    private fun ensureJvmAndroidBuildFieldsInitialized() {
        val unsafeField = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = unsafeField.get(null) as Unsafe
        for (fieldName in listOf("FINGERPRINT", "MANUFACTURER", "MODEL", "DEVICE", "HARDWARE")) {
            val field = runCatching { Build::class.java.getDeclaredField(fieldName) }.getOrNull() ?: continue
            val base = unsafe.staticFieldBase(field)
            val offset = unsafe.staticFieldOffset(field)
            if (unsafe.getObject(base, offset) == null) {
                unsafe.putObject(base, offset, "jvm-unit-test")
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun extractWithRealMedia3FlvExtractor(
        flvBytes: ByteArray,
        extractor: Extractor = FlvExtractor()
    ): CapturingExtractorOutput {
        ensureJvmAndroidBuildFieldsInitialized()
        var pos = 0
        val reader = DataReader { buffer, offset, length ->
            if (pos >= flvBytes.size) {
                C.RESULT_END_OF_INPUT
            } else {
                val toCopy = minOf(length, flvBytes.size - pos)
                System.arraycopy(flvBytes, pos, buffer, offset, toCopy)
                pos += toCopy
                toCopy
            }
        }
        val input = DefaultExtractorInput(reader, 0L, flvBytes.size.toLong())
        val output = CapturingExtractorOutput()
        assertTrue("Extractor must recognize FLV", extractor.sniff(input))
        input.resetPeekPosition()
        extractor.init(output)
        val positionHolder = PositionHolder()
        while (true) {
            val res = extractor.read(input, positionHolder)
            if (res == Extractor.RESULT_END_OF_INPUT) break
            assertEquals(Extractor.RESULT_CONTINUE, res)
        }
        extractor.release()
        return output
    }

    // hvcC generated locally from a 128x72 test pattern with x265, no live media.
    private val hvcc = ("0101600000009000000000001ef000fcfdf8f800000f03a00001001840010c01ffff016000000300900000" +
        "03000003001e928090a10001002942010101600000030090000003000003001ea01020496592a4932bc05a020000" +
        "030002000003000a10a2000100074401c172b42240").hexToByteArray()

    @Test
    @OptIn(UnstableApi::class)
    fun hevcFlvLegacyAndEnhancedYieldAnnexBWithAacAndSignedCompositionTimes() {
        for (enhanced in listOf(false, true)) {
            val prefix = if (enhanced) "9068766331" else "1c00000000"
            val keyFrame = if (enhanced) "916876633100000a" else "1c0100000a"
            val delta = if (enhanced) "a168766331fffffb" else "2c01fffffb"
            val nals = "000000032601a0000000020201"
            val bytes = ByteArrayOutputStream().apply {
                write(flvHeader())
                write(makeFlvTag(9, 0, prefix.hexToByteArray() + hvcc))
                write(makeFlvTag(8, 0, "af001210".hexToByteArray()))
                write(makeFlvTag(9, 10, (delta + nals).hexToByteArray())) // skipped before keyframe
                write(makeFlvTag(8, 100, "af01214060".hexToByteArray()))
                write(makeFlvTag(9, 100, (keyFrame + nals).hexToByteArray()))
                write(makeFlvTag(9, 140, (delta + nals).hexToByteArray()))
                if (enhanced) write(makeFlvTag(9, 180, ("a368766331" + nals).hexToByteArray()))
            }.toByteArray()
            assertEquals(RecordingFlvInfo(true, 0), probeRecordedFlv(bytes.inputStream()))
            assertThrows(ParserException::class.java) { extractWithRealMedia3FlvExtractor(bytes) }
            val result = extractWithRealMedia3FlvExtractor(bytes, HevcFlvExtractor())
            val video = result.tracks.getValue(9)
            val audio = result.tracks.getValue(8)
            assertTrue(result.tracksEnded)
            assertEquals(MimeTypes.VIDEO_H265, video.format?.sampleMimeType)
            assertEquals(128, video.format?.width)
            assertEquals(72, video.format?.height)
            assertEquals(if (enhanced) listOf(10_000L, 35_000L, 80_000L) else listOf(10_000L, 35_000L), video.timestamps)
            assertArrayEquals("000000012601a0000000010201".repeat(video.sampleCount).hexToByteArray(), video.samples.toByteArray())
            assertEquals(MimeTypes.AUDIO_AAC, audio.format?.sampleMimeType)
            assertEquals(44_100, audio.format?.sampleRate)
            assertEquals(listOf(0L), audio.timestamps)
            assertEquals(3, audio.totalSampleBytes)
            val spliced = FlvTagSplicer().processChunkToBytes(bytes)
            val output = extractWithRealMedia3FlvExtractor(spliced, HevcFlvExtractor())
            assertEquals(video.sampleCount, output.tracks.getValue(9).sampleCount)
        }
    }

    @Test
    @OptIn(UnstableApi::class)
    fun hevcFlvRejectsMalformedConfigAndTruncatedNalBeforeReadingBeyondTag() {
        val config = "1c00000000".hexToByteArray()
        val malformed = flvHeader() + makeFlvTag(9, 0, config + byteArrayOf(0))
        assertThrows(ParserException::class.java) { extractWithRealMedia3FlvExtractor(malformed, HevcFlvExtractor()) }
        val data = flvHeader() + makeFlvTag(9, 0, config + hvcc) +
            makeFlvTag(9, 0, "1c010000007fffffff26".hexToByteArray())
        assertThrows(ParserException::class.java) { extractWithRealMedia3FlvExtractor(data, HevcFlvExtractor()) }
    }

    @Test
    @OptIn(UnstableApi::class)
    fun legacyFlvTriesAdvertisedAudioBeforeFallingBackAndSkipsOnlyUndecodableEarlyTags() {
        val video = flvHeaderWithFlags(5) + makeAvcTag(0, 0, true)
        val early = makeFlvTag(8, 20, byteArrayOf(0xaf.toByte(), 1, 0x11))
        val config = makeFlvTag(8, 43, byteArrayOf(0xaf.toByte(), 0, 0x12, 0x10))
        val speech = makeFlvTag(8, 66, byteArrayOf(0xaf.toByte(), 1, 0x21, 0x40, 0x60))
        for (input in listOf(video, video + early)) {
            val info = checkNotNull(probeRecordedFlv(input.inputStream()))
            assertTrue(info.unconfirmedAudio)
            val view = input.copyOf()
            info.patch(view, 0, view.size, 0, videoOnly = false)
            assertEquals(5, view[4].toInt())
            if (input.size > video.size) {
                assertEquals(8, input[video.size].toInt())
                assertEquals(0, view[video.size].toInt())
            }
            info.patch(view, 0, view.size, 0, videoOnly = true)
            assertEquals(1, view[4].toInt())
            assertEquals(5, input[4].toInt())
            assertNull(extractWithRealMedia3FlvExtractor(view).tracks[8])
        }
        val input = ByteArrayOutputStream().apply {
            write(video)
            repeat(513) { write(early) }
            write(config)
            write(speech)
        }.toByteArray()
        val info = checkNotNull(probeRecordedFlv(input.inputStream()))
        assertFalse(info.unconfirmedAudio)
        assertEquals(513, info.earlyAudio.cardinality())
        assertTrue(info.earlyAudio[video.size + 512 * early.size])
        for (chunkSize in listOf(1, 7, 16_384)) {
            val view = byteArrayOf(11, 22) + input
            for (i in input.indices step chunkSize) {
                info.patch(view, 2 + i, minOf(input.size - i, chunkSize), i.toLong(), videoOnly = false)
            }
            val result = extractWithRealMedia3FlvExtractor(view.copyOfRange(2, view.size))
            val audio = result.tracks.getValue(8)
            assertEquals(44_100, audio.format?.sampleRate)
            assertArrayEquals(byteArrayOf(0x21, 0x40, 0x60), audio.samples.toByteArray())
        }
    }

    @Test
    fun oldVideoWithoutAacConfigRemainsPlayableAndNonFlvIsNotRewritten() {
        val video = flvHeaderWithFlags(1) + makeAvcTag(0L, 0, true)
        val raw = makeFlvTag(8, 20L, byteArrayOf(0xaf.toByte(), 1, 0x11))
        val truncated = makeFlvTag(8, 10L, byteArrayOf(0xaf.toByte(), 0, 0x12))
        assertEquals(RecordingFlvInfo(false, 0), probeRecordedFlv((video + raw).inputStream()))
        assertEquals(RecordingFlvInfo(false, 0), probeRecordedFlv((video + truncated + raw).inputStream()))
        assertNull(probeRecordedFlv(ByteArray(188) { 0x47 }.inputStream()))
        assertNull(probeRecordedFlv(byteArrayOf(70, 76, 86).inputStream()))
    }

    @Test
    fun aTapAttachedInsideTheCodecCallbackCanAlreadySeedItsDecoder() {
        val aac = makeFlvTag(8, 0L, byteArrayOf(0xaf.toByte(), 0, 0x12, 0x10))
        for (flags in listOf(1, 5)) {
            val header = flvHeaderWithFlags(flags)
            var received = 0
            lateinit var splicer: FlvTagSplicer
            splicer = FlvTagSplicer(
                enableAvSync = false,
                onHeaderEmitted = {
                    assertArrayEquals(it, splicer.snapshotBootstrap(1).flvHeaderBytes)
                    received++
                },
                onTagSliceEmitted = { _, _, _, type, _, _, _, config ->
                    if (type == 8 && config) {
                        assertArrayEquals(aac, splicer.snapshotBootstrap(1).audioSeqHeaderTagRaw)
                        received++
                    }
                }
            )
            splicer.processChunkToBytes(header + aac + makeSimpleAudioTag(24L))
            assertEquals(2, received)
        }
    }

    @Test
    @OptIn(UnstableApi::class)
    fun lateAacInVideoOnlyHeaderSurvivesRecordingAndExtractsTheExactStereoSamples() {
        val header = flvHeaderWithFlags(1)
        val config = makeFlvTag(8, 280L, byteArrayOf(0xaf.toByte(), 0, 0x12, 0x10))
        val samples = listOf(byteArrayOf(0x21, 0x40, 0x60), byteArrayOf(0x22, 0x41, 0x61), byteArrayOf(0x23, 0x42, 0x62))
        val input = ByteArrayOutputStream().apply {
            write(header)
            write(makeAvcTag(0L, 0, true))
            write(config)
            samples.forEachIndexed { i, aac ->
                write(makeFlvTag(8, 280L + i * 23L, byteArrayOf(0xaf.toByte(), 1) + aac))
            }
        }.toByteArray()
        val file = File.createTempFile("late-audio", ".flv")
        try {
            assertEquals(RecordingFlvInfo(false, 4), probeRecordedFlv(input.inputStream()))
            val muxer = FlvRecordingMuxer()
            muxer.onFlvHeader(1, header)
            file.outputStream().use { output ->
                for (tag in parseAllTagsFromValidFlv(input)) {
                    muxer.onFlvTag(1, tag.raw, tag.type, tag.timestampMs, tag.ptsMs, tag.isKeyframe, tag.isSequenceHeader, output)
                }
                assertNull(muxer.tracks.finish(output))
                assertEquals(input.size.toLong(), output.channel.position())
            }
            val recorded = file.readBytes()
            assertEquals(RecordingFlvInfo(false, 0), probeRecordedFlv(recorded.inputStream()))
            assertArrayEquals(input.copyOf().also { it[4] = 5 }, recorded)
            val audio = checkNotNull(extractWithRealMedia3FlvExtractor(recorded).tracks[8])
            assertEquals(44_100, audio.format?.sampleRate)
            assertEquals(2, audio.format?.channelCount)
            assertEquals(3, audio.sampleCount)
            assertArrayEquals(samples.reduce { a, b -> a + b }, audio.samples.toByteArray())
        } finally {
            file.delete()
        }
    }

    @Test
    @OptIn(UnstableApi::class)
    fun huyaTencentCloudFlags0x01OriginFlvPatchesHeaderTo0x05AndRealMedia3FlvExtractorExtractsAacAndAvcTracks() {
        // Real 1920x1080 High Profile H.264 SPS & PPS so Media3 NalUnitUtil.parseSpsNalUnit parses full dimensions
        val real1080pSps = byteArrayOf(
            0x67, 0x64, 0x00, 0x2A, 0xAC.toByte(), 0xD9.toByte(), 0x40, 0x78,
            0x02, 0x27, 0xE5.toByte(), 0xC0.toByte(), 0x44, 0x00, 0x00, 0x03,
            0x00, 0x04, 0x00, 0x00, 0x03, 0x01, 0xE0.toByte(), 0x3C, 0x60, 0xC6.toByte(), 0x58
        )
        val real1080pPps = byteArrayOf(0x68, 0xEB.toByte(), 0xEF.toByte(), 0x2C)

        // Exact reproduction of Huya tx.flv.huya.com / hs.flv.huya.com 20M origin:
        // 9-byte FLV header has byte 4 flags = 0x01 (hasAudio=false, hasVideo=true),
        // followed immediately by onMetaData SCRIPT, AVC seqHeader, AAC-LC 44.1kHz stereo seqHeader (0xAF 0x00 0x12 0x10),
        // video frames, and AAC audio frames!
        val huyaTxFlags01Stream = ByteArrayOutputStream().apply {
            write(flvHeaderWithFlags(0x01))
            write(buildValidOnMetaDataScriptTag())
            write(buildAvcSequenceHeaderTag(0L, real1080pSps, real1080pPps))
            write(makeFlvTag(FlvConstants.TAG_AUDIO, 0L, byteArrayOf(0xAF.toByte(), 0x00, 0x12, 0x10)))
            write(buildAvcNaluTag(0L, ctsMs = 33, keyframe = true, nalu = byteArrayOf(0x65, 0x11, 0x22, 0x33)))
            write(makeFlvTag(FlvConstants.TAG_AUDIO, 0L, byteArrayOf(0xAF.toByte(), 0x01, 0x21, 0x40, 0x60)))
            write(buildAvcNaluTag(16L, ctsMs = 16, keyframe = false, nalu = byteArrayOf(0x41, 0x44, 0x55)))
            write(makeFlvTag(FlvConstants.TAG_AUDIO, 23L, byteArrayOf(0xAF.toByte(), 0x01, 0x22, 0x41, 0x61)))
            write(buildAvcNaluTag(33L, ctsMs = 0, keyframe = false, nalu = byteArrayOf(0x41, 0x66, 0x77)))
            write(makeFlvTag(FlvConstants.TAG_AUDIO, 46L, byteArrayOf(0xAF.toByte(), 0x01, 0x23, 0x42, 0x62)))
        }.toByteArray()

        // 1. Empirical baseline WITHOUT FlvTagSplicer: Media3 FlvExtractor skips ALL audio tags when flags == 0x01!
        val unpatchedExtraction = extractWithRealMedia3FlvExtractor(huyaTxFlags01Stream)
        assertNull(
            "Baseline confirm: raw flags=0x01 causes Media3 FlvExtractor to create NULL audio track",
            unpatchedExtraction.tracks[FlvConstants.TAG_AUDIO]
        )

        // 2. Pass through FlvTagSplicer (with telemetry counters): patches header[4] -> 0x05 in the very first chunk!
        val telemetry = FlvTelemetryCounters()
        val splicer = FlvTagSplicer(enableAvSync = false, telemetryCounters = telemetry)
        val splicedBytes = splicer.processChunkToBytes(huyaTxFlags01Stream)
        assertStrictFlvBinaryFraming(splicedBytes)
        assertEquals("Patched FLV header byte 4 must declare both audio(0x04) and video(0x01) = 0x05", 0x05, splicedBytes[4].toInt() and 0xFF)
        assertEquals(3L, telemetry.demuxedVideoFrames.get())
        assertEquals(33L, telemetry.demuxedMediaDurationMs.get())
        assertTrue(telemetry.demuxedMediaBytes.get() > 0L)

        // 3. Feed spliced output into real Media3 FlvExtractor: BOTH audio (track 8) and video (track 9) are extracted!
        val patchedExtraction = extractWithRealMedia3FlvExtractor(splicedBytes)
        assertTrue(patchedExtraction.tracksEnded)

        val audioTrack = patchedExtraction.tracks[FlvConstants.TAG_AUDIO]
        assertNotNull("Media3 FlvExtractor MUST create audio track 8 after FlvTagSplicer patches flags to 0x05", audioTrack)
        assertEquals(C.TRACK_TYPE_AUDIO, audioTrack!!.type)
        assertEquals(MimeTypes.AUDIO_AAC, audioTrack.format?.sampleMimeType)
        assertEquals(44_100, audioTrack.format?.sampleRate)
        assertEquals(2, audioTrack.format?.channelCount)
        assertEquals(3, audioTrack.sampleCount)
        assertTrue(audioTrack.totalSampleBytes > 0)

        val videoTrack = patchedExtraction.tracks[FlvConstants.TAG_VIDEO]
        assertNotNull("Media3 FlvExtractor MUST create video track 9", videoTrack)
        assertEquals(C.TRACK_TYPE_VIDEO, videoTrack!!.type)
        assertEquals(MimeTypes.VIDEO_H264, videoTrack.format?.sampleMimeType)
        assertEquals(1920, videoTrack.format?.width)
        assertEquals(1080, videoTrack.format?.height)
        assertEquals(3, videoTrack.sampleCount)
        assertTrue(videoTrack.totalSampleBytes > 0)

        // 4. Also verify enableAvSync = true path and flags = 0x00 / 0x04 probe paths
        val normSplicer = FlvTagSplicer(enableAvSync = true)
        val normOut = ByteArrayOutputStream()
        val flags00Stream = huyaTxFlags01Stream.copyOf().also { it[4] = 0x00 }
        normSplicer.processChunk(flags00Stream, out = normOut)
        normSplicer.flushPendingHeader(normOut)
        val normBytes = normOut.toByteArray()
        assertEquals(0x05, normBytes[4].toInt() and 0xFF)
        val normExtraction = extractWithRealMedia3FlvExtractor(normBytes)
        assertEquals(3, normExtraction.tracks[FlvConstants.TAG_AUDIO]?.sampleCount)
        assertEquals(3, normExtraction.tracks[FlvConstants.TAG_VIDEO]?.sampleCount)
    }

    @Test
    @OptIn(UnstableApi::class)
    fun genuineVideoOnlyFlags0x01StreamFlushesAfter8FramesAndShortEofClipsFlushViaFlushPendingHeader() {
        val sps = byteArrayOf(
            0x67, 0x64, 0x00, 0x2A, 0xAC.toByte(), 0xD9.toByte(), 0x40, 0x78,
            0x02, 0x27, 0xE5.toByte(), 0xC0.toByte(), 0x44, 0x00, 0x00, 0x03,
            0x00, 0x04, 0x00, 0x00, 0x03, 0x01, 0xE0.toByte(), 0x3C, 0x60, 0xC6.toByte(), 0x58
        )
        val pps = byteArrayOf(0x68, 0xEB.toByte(), 0xEF.toByte(), 0x2C)

        // 1. Genuine video-only stream (>= 8 video frames within < 250ms, 0 audio tags):
        //    must flush automatically on frame #8 with flags preserved as 0x01 so Media3 never hangs waiting for audio!
        run {
            val splicer = FlvTagSplicer()
            val out = ByteArrayOutputStream()
            val headerAndSeq = flvHeaderWithFlags(0x01) + buildAvcSequenceHeaderTag(0L, sps, pps)
            splicer.processChunk(headerAndSeq, out = out)
            assertEquals("Must probe while < 8 frames and audio not yet seen", 0, out.size())

            for (i in 0 until 7) {
                splicer.processChunk(
                    buildAvcNaluTag(i * 16L, ctsMs = 0, keyframe = i == 0, nalu = byteArrayOf(0x65, i.toByte())),
                    out = out
                )
            }
            assertEquals("7 video frames (< 8 and < 250ms) stay in probe queue", 0, out.size())

            // Frame #8 triggers single-track flush!
            splicer.processChunk(
                buildAvcNaluTag(7 * 16L, ctsMs = 0, keyframe = false, nalu = byteArrayOf(0x41, 0x07)),
                out = out
            )
            val flushed = out.toByteArray()
            assertTrue("Frame #8 must flush video-only stream immediately", flushed.isNotEmpty())
            assertEquals("Genuine video-only stream must keep flags = 0x01", 0x01, flushed[4].toInt() and 0xFF)
            val extracted = extractWithRealMedia3FlvExtractor(flushed)
            assertTrue(extracted.tracksEnded)
            assertNull(extracted.tracks[FlvConstants.TAG_AUDIO])
            assertEquals(8, extracted.tracks[FlvConstants.TAG_VIDEO]?.sampleCount)
        }

        // 2. Short 1-frame flags = 0x01 clip reaching EOF -> flushPendingHeader(out) emits everything cleanly!
        run {
            val splicer = FlvTagSplicer()
            val out = ByteArrayOutputStream()
            val tinyClip = flvHeaderWithFlags(0x01) +
                buildAvcSequenceHeaderTag(0L, sps, pps) +
                buildAvcNaluTag(0L, ctsMs = 0, keyframe = true, nalu = byteArrayOf(0x65, 0x7F))
            splicer.processChunk(tinyClip, out = out)
            assertEquals(0, out.size())

            splicer.flushPendingHeader(out)
            val flushed = out.toByteArray()
            val tags = assertStrictFlvBinaryFraming(flushed)
            assertEquals(0x01, flushed[4].toInt() and 0xFF)
            assertEquals(2, tags.size)

            // Idempotent second call writes 0 extra bytes
            val sizeBeforeSecondFlush = out.size()
            splicer.flushPendingHeader(out)
            assertEquals(sizeBeforeSecondFlush, out.size())
        }

        // 3. Early continuation splice while Segment-0 probe tags are still pending preserves Segment-0 tags
        run {
            val splicer = FlvTagSplicer()
            val out = ByteArrayOutputStream()
            val shortSeg0 = flvHeaderWithFlags(0x01) +
                buildAvcSequenceHeaderTag(0L, sps, pps) +
                buildAvcNaluTag(100L, ctsMs = 0, keyframe = true, nalu = byteArrayOf(0x65, 0x01))
            splicer.processChunk(shortSeg0, out = out)
            splicer.beginContinuationSegment()

            val seg1 = flvHeaderWithFlags(0x01) +
                buildAvcSequenceHeaderTag(0L, sps, pps) +
                buildAvcNaluTag(500L, ctsMs = 0, keyframe = true, nalu = byteArrayOf(0x65, 0x02))
            splicer.processChunk(seg1, out = out)

            val tags = assertStrictFlvBinaryFraming(out.toByteArray())
            assertEquals(listOf(0L, 100L, 500L), tags.map { it.timestampMs })
        }
    }

    private fun makeLargeVideoTag(timestampMs: Long, keyframe: Boolean, ctsMs: Int = 0, payload: ByteArray): ByteArray {
        val data = ByteArray(5 + payload.size)
        data[0] = if (keyframe) 0x17.toByte() else 0x27.toByte()
        data[1] = 0x01
        data[2] = ((ctsMs ushr 16) and 0xFF).toByte()
        data[3] = ((ctsMs ushr 8) and 0xFF).toByte()
        data[4] = (ctsMs and 0xFF).toByte()
        System.arraycopy(payload, 0, data, 5, payload.size)
        return makeFlvTag(FlvConstants.TAG_VIDEO, timestampMs, data)
    }

    private fun makeSimpleAudioTag(timestampMs: Long): ByteArray =
        makeFlvTag(FlvConstants.TAG_AUDIO, timestampMs, byteArrayOf(0xAF.toByte(), 0x01, 0x21, 0x10))

    @Test
    fun `FlvDemuxer forEachNextTagSlice reuses single slice across compact cycles and matches nextTag byte-for-byte`() {
        val stream = ByteArrayOutputStream()
        stream.write(flvHeader())
        // Produce > 256 KB of large video frames (each ~48 KB) interleaved with audio so demuxer triggers multiple compact() calls
        for (i in 0 until 8) {
            val payload = ByteArray(48 * 1024) { idx -> ((i * 31 + idx) and 0xFF).toByte() }
            stream.write(makeLargeVideoTag(timestampMs = i * 33L, keyframe = i == 0, payload = payload))
            stream.write(makeSimpleAudioTag(timestampMs = i * 33L + 5L))
        }
        val fullBytes = stream.toByteArray()

        // Reference parse via legacy nextTag()
        val refDemux = FlvDemuxer()
        refDemux.push(fullBytes)
        val refTags = ArrayList<FlvTag>()
        while (true) {
            refTags.add(refDemux.nextTag() ?: break)
        }

        // Zero-copy slice parse fed in uneven 13 KB chunks to exercise buffer growth & compact()
        val sliceDemux = FlvDemuxer()
        val captured = ArrayList<Pair<FlvTagSlice, ByteArray>>()
        var firstSliceInstance: FlvTagSlice? = null
        var pos = 0
        while (pos < fullBytes.size) {
            val len = minOf(13 * 1024, fullBytes.size - pos)
            sliceDemux.push(fullBytes, pos, len)
            pos += len
            sliceDemux.forEachNextTagSlice { slice ->
                if (firstSliceInstance == null) {
                    firstSliceInstance = slice
                } else {
                    assertSame("FlvDemuxer must reuse a single FlvTagSlice instance", firstSliceInstance, slice)
                }
                captured.add(slice to slice.copyRaw())
            }
        }

        assertEquals(refTags.size, captured.size)
        for (i in refTags.indices) {
            assertArrayEquals("Tag #$i bytes must match nextTag() exactly", refTags[i].raw, captured[i].second)
        }
        // After loop exits, reusableSlice must not retain reference to large backing buffer
        assertEquals(0, firstSliceInstance!!.buffer.size)
        assertEquals(0, sliceDemux.pendingBytes)

        // Single large push (> 128 KB) directly exercises mid-loop consumeParsedTag() -> compact()
        val bulkDemux = FlvDemuxer()
        val bulkCaptured = ArrayList<ByteArray>()
        bulkDemux.push(fullBytes)
        bulkDemux.forEachNextTagSlice { slice ->
            bulkCaptured.add(slice.copyRaw())
        }
        assertEquals(refTags.size, bulkCaptured.size)
        for (i in refTags.indices) {
            assertArrayEquals("Bulk tag #$i must survive mid-loop compact()", refTags[i].raw, bulkCaptured[i])
        }
        assertEquals(0, bulkDemux.pendingBytes)
    }

    @Test
    fun `FlvDemuxer forEachNextTagSlice advances readPos and clears buffer ref even if consumer throws`() {
        val demux = FlvDemuxer()
        val tag0 = makeLargeVideoTag(timestampMs = 10L, keyframe = true, payload = ByteArray(64) { 0x11 })
        val tag1 = makeLargeVideoTag(timestampMs = 43L, keyframe = false, payload = ByteArray(64) { 0x22 })
        demux.push(flvHeader() + tag0 + tag1)

        var seenSlice: FlvTagSlice? = null
        val thrown = assertThrows(IllegalStateException::class.java) {
            demux.forEachNextTagSlice { slice ->
                seenSlice = slice
                throw IllegalStateException("boom")
            }
        }
        assertEquals("boom", thrown.message)

        assertEquals("Buffer reference must be cleared on exception", 0, seenSlice!!.buffer.size)
        // Tag 0 was consumed in finally; Tag 1 remains readable cleanly
        val remaining = demux.nextTag()
        assertNotNull(remaining)
        assertArrayEquals(tag1, remaining!!.raw)
        assertNull(demux.nextTag())
    }

    @Test
    fun `FlvTagSplicer onTagSliceEmitted handles large compacting streams, avSync shifts, and continuation rebase cleanly`() {
        val telemetry = FlvTelemetryCounters()
        val tappedSnapshots = ArrayList<Pair<Long, ByteArray>>()
        val splicer = FlvTagSplicer(
            enableAvSync = true,
            telemetryCounters = telemetry,
            onTagSliceEmitted = { buf, off, len, _, tsMs, _, _, _ ->
                tappedSnapshots.add(tsMs to buf.copyOfRange(off, off + len))
            }
        )

        val out = ByteArrayOutputStream()
        // Segment 0: audio=0ms, video PTS=150ms -> normalizer shifts audio by +150ms, then large 48KB frames trigger compact()
        val seg0 = ByteArrayOutputStream().apply {
            write(flvHeader())
            write(makeSimpleAudioTag(timestampMs = 0L))
            write(makeLargeVideoTag(timestampMs = 50L, keyframe = true, ctsMs = 100, payload = ByteArray(48 * 1024) { 0x3A }))
            for (i in 1..6) {
                write(makeLargeVideoTag(timestampMs = 50L + i * 33L, keyframe = false, payload = ByteArray(48 * 1024) { (0x40 + i).toByte() }))
                write(makeSimpleAudioTag(timestampMs = i * 33L))
            }
        }.toByteArray()

        // Feed in 17 KB slices
        var pos = 0
        while (pos < seg0.size) {
            val len = minOf(17 * 1024, seg0.size - pos)
            splicer.processChunk(seg0, pos, len, out)
            pos += len
        }

        // Continuation segment with timestamp reset to 0 and large keyframe
        splicer.beginContinuationSegment()
        val seg1 = flvHeader() +
            makeLargeVideoTag(timestampMs = 0L, keyframe = true, payload = ByteArray(48 * 1024) { 0x7B }) +
            makeSimpleAudioTag(timestampMs = 10L)
        splicer.processChunk(seg1, out = out)

        val parsedOut = assertStrictFlvBinaryFraming(out.toByteArray())
        assertEquals(parsedOut.size, tappedSnapshots.size)
        for (i in parsedOut.indices) {
            assertEquals("Tag #$i timestamp mismatch", parsedOut[i].timestampMs, tappedSnapshots[i].first)
            assertArrayEquals("Tag #$i bytes must be immutable after subsequent compact/rewrite", parsedOut[i].raw, tappedSnapshots[i].second)
        }
        // Verify first audio tag was shifted by +150ms (0 -> 150)
        assertEquals(150L, tappedSnapshots[0].first)
        // Verify continuation keyframe was rebased ahead of Segment-0 timeline
        assertTrue(tappedSnapshots[tappedSnapshots.size - 2].first > 248L)
        // Verify zero-allocation telemetry counters recorded all 8 video frames
        assertEquals(8L, telemetry.demuxedVideoFrames.get())
        assertTrue(telemetry.demuxedMediaBytes.get() >= 8L * 48L * 1024L)
    }
}
