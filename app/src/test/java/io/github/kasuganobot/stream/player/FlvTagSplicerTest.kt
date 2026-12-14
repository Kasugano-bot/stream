package io.github.kasuganobot.stream.player

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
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
}
