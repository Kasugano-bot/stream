package io.github.kasuganobot.stream.player

import java.io.ByteArrayOutputStream
import java.io.OutputStream

/**
 * Incremental, allocation-frugal FLV tag parser, timeline deduplicator, and keyframe-aligned
 * stream splicer ported from `dtv/internal/services/flv_relay.go`.
 *
 * Used by both [SeamlessFlvRenewalDataSource] (in-process Media3 seamless Douyu 290s renewal)
 * and `LiveStreamRecorder` (uninterrupted multi-hour HTTP-FLV recording across CDN cutoffs).
 */
object FlvConstants {
    const val TAG_AUDIO: Int = 8
    const val TAG_VIDEO: Int = 9
    const val TAG_SCRIPT: Int = 18

    const val MAX_PENDING_BYTES: Int = 8 * 1024 * 1024
    const val AV_SYNC_THRESHOLD_MS: Long = 40L
    const val AV_SYNC_MAX_SHIFT_MS: Long = 500L
    const val AV_SYNC_PENDING_MAX_BYTES: Int = 1 * 1024 * 1024
}

class FlvTag(
    val raw: ByteArray,
    val type: Int,
    var timestampMs: Long,
    var ptsMs: Long,
    val isKeyframe: Boolean,
    val isSequenceHeader: Boolean
)

/**
 * Incremental FLV demuxer that first consumes the 9+4 byte FLV file header (or gracefully treats
 * headerless streams as raw tag streams) and yields complete `[11-byte header + data + 4-byte prevSize]` tags.
 */
class FlvDemuxer {
    private var buffer = ByteArray(64 * 1024)
    private var readPos = 0
    private var writePos = 0

    var headerDone: Boolean = false
        private set

    var headerBytes: ByteArray = ByteArray(0)
        private set

    val pendingBytes: Int
        get() = writePos - readPos

    fun reset() {
        readPos = 0
        writePos = 0
        headerDone = false
        headerBytes = ByteArray(0)
    }

    fun push(chunk: ByteArray, offset: Int = 0, length: Int = chunk.size - offset) {
        if (length <= 0) return
        ensureCapacity(length)
        System.arraycopy(chunk, offset, buffer, writePos, length)
        writePos += length
    }

    fun skipHeader(): Boolean {
        if (headerDone) return true
        val avail = pendingBytes
        if (avail < 9) return false

        var totalHeaderLen = 0
        if (buffer[readPos] == 'F'.code.toByte() &&
            buffer[readPos + 1] == 'L'.code.toByte() &&
            buffer[readPos + 2] == 'V'.code.toByte()
        ) {
            val dataOffset = readUint32Be(buffer, readPos + 5).coerceAtLeast(9L).toInt()
            totalHeaderLen = dataOffset + 4 // includes PreviousTagSize0
            if (avail < totalHeaderLen) return false
        }

        headerBytes = if (totalHeaderLen > 0) {
            buffer.copyOfRange(readPos, readPos + totalHeaderLen)
        } else {
            ByteArray(0)
        }
        readPos += totalHeaderLen
        if (readPos == writePos) {
            readPos = 0
            writePos = 0
        }
        headerDone = true
        return true
    }

    fun nextTag(): FlvTag? {
        if (!skipHeader()) return null
        while (true) {
            val avail = pendingBytes
            if (avail < 3) return null

            val p = readPos
            // Guard against mid-stream resent 9+4 byte FLV file headers
            if (buffer[p] == 'F'.code.toByte() &&
                buffer[p + 1] == 'L'.code.toByte() &&
                buffer[p + 2] == 'V'.code.toByte()
            ) {
                if (avail < 9) return null
                val dataOffset = readUint32Be(buffer, p + 5).coerceIn(9L, 65_536L).toInt()
                val headerTotal = dataOffset + 4
                if (avail < headerTotal) return null
                readPos += headerTotal
                if (readPos == writePos) {
                    readPos = 0
                    writePos = 0
                }
                continue
            }

            if (avail < 11) return null
            val dataSize = ((buffer[p + 1].toInt() and 0xFF) shl 16) or
                ((buffer[p + 2].toInt() and 0xFF) shl 8) or
                (buffer[p + 3].toInt() and 0xFF)
            val total = 11 + dataSize + 4
            if (avail < total) return null

            val type = buffer[p].toInt() and 0x1F
            val ts = (((buffer[p + 7].toLong() and 0xFF) shl 24) or
                ((buffer[p + 4].toLong() and 0xFF) shl 16) or
                ((buffer[p + 5].toLong() and 0xFF) shl 8) or
                (buffer[p + 6].toLong() and 0xFF)) and 0xFFFFFFFFL

            var keyframe = false
            var sequenceHeader = false
            var cts = 0L

            if (dataSize >= 2) {
                val first = buffer[p + 11].toInt() and 0xFF
                val second = buffer[p + 12].toInt() and 0xFF
                when (type) {
                    FlvConstants.TAG_VIDEO -> {
                        val isExHeader = (first and 0x80) != 0
                        if (!isExHeader) {
                            keyframe = (first ushr 4) == 1
                            sequenceHeader = second == 0
                            if (second == 1 && dataSize >= 5) {
                                cts = readSigned24Be(buffer, p + 13).toLong()
                            }
                        } else {
                            // Enhanced RTMP/FLV (e.g. HEVC / AV1 FourCC header)
                            val frameType = (first ushr 4) and 0x07
                            val packetType = first and 0x0F
                            keyframe = frameType == 1
                            sequenceHeader = packetType == 0
                            if (packetType == 1 && dataSize >= 8) {
                                // 1 byte exHeader + 4 byte FourCC + 3 byte composition time offset
                                cts = readSigned24Be(buffer, p + 16).toLong()
                            }
                        }
                    }

                    FlvConstants.TAG_AUDIO -> {
                        val soundFormat = first ushr 4
                        // AAC (10) or Enhanced audio (9): second == 0 denotes sequence header
                        sequenceHeader = if (soundFormat == 9) {
                            (first and 0x0F) == 0
                        } else {
                            second == 0
                        }
                    }
                }
            }

            val raw = buffer.copyOfRange(p, p + total)
            readPos += total
            if (readPos == writePos) {
                readPos = 0
                writePos = 0
            } else if (readPos >= 64 * 1024 && readPos >= writePos / 2) {
                compact()
            }

            return FlvTag(
                raw = raw,
                type = type,
                timestampMs = ts,
                ptsMs = ts + cts,
                isKeyframe = keyframe,
                isSequenceHeader = sequenceHeader
            )
        }
    }

    private fun ensureCapacity(extra: Int) {
        val availableAtTail = buffer.size - writePos
        if (availableAtTail >= extra) return

        val unread = pendingBytes
        if (readPos > 0 && buffer.size - unread >= extra) {
            compact()
            return
        }

        var newCap = buffer.size.coerceAtLeast(1024)
        while (newCap - unread < extra) {
            newCap = newCap shl 1
        }
        val next = ByteArray(newCap)
        if (unread > 0) {
            System.arraycopy(buffer, readPos, next, 0, unread)
        }
        buffer = next
        readPos = 0
        writePos = unread
    }

    private fun compact() {
        val unread = pendingBytes
        if (unread > 0 && readPos > 0) {
            System.arraycopy(buffer, readPos, buffer, 0, unread)
        }
        readPos = 0
        writePos = unread
    }

    companion object {
        private fun readUint32Be(b: ByteArray, off: Int): Long {
            return (((b[off].toLong() and 0xFF) shl 24) or
                ((b[off + 1].toLong() and 0xFF) shl 16) or
                ((b[off + 2].toLong() and 0xFF) shl 8) or
                (b[off + 3].toLong() and 0xFF)) and 0xFFFFFFFFL
        }

        private fun readSigned24Be(b: ByteArray, off: Int): Int {
            var raw = ((b[off].toInt() and 0xFF) shl 16) or
                ((b[off + 1].toInt() and 0xFF) shl 8) or
                (b[off + 2].toInt() and 0xFF)
            if ((raw and 0x800000) != 0) {
                raw = raw or -0x1000000
            }
            return raw
        }
    }
}

/**
 * Tracks forwarded video & audio timestamps independently so replayed GOP frames
 * from a renewed CDN connection are dropped cleanly without cross-dropping interleaved audio.
 */
class FlvTimeline {
    var lastVideoTs: Long = 0L
        private set
    var hasVideo: Boolean = false
        private set

    var lastAudioTs: Long = 0L
        private set
    var hasAudio: Boolean = false
        private set

    fun observe(tag: FlvTag) {
        when (tag.type) {
            FlvConstants.TAG_VIDEO -> {
                lastVideoTs = tag.timestampMs
                hasVideo = true
            }

            FlvConstants.TAG_AUDIO -> {
                lastAudioTs = tag.timestampMs
                hasAudio = true
            }
        }
    }

    fun isAhead(tag: FlvTag): Boolean = when (tag.type) {
        FlvConstants.TAG_VIDEO -> !hasVideo || tag.timestampMs > lastVideoTs
        FlvConstants.TAG_AUDIO -> !hasAudio || tag.timestampMs > lastAudioTs
        else -> true
    }
}

/**
 * Optional fixed-offset audio timestamp normalizer for mobile/companion encoders whose B-frame
 * video PTS = DTS + CTS lags audio by 40..500ms.
 */
class FlvAvSyncNormalizer {
    var decided: Boolean = false
        private set
    var shiftMs: Long = 0L
        private set

    private var hasAudio = false
    private var firstAudioTs = 0L
    private var hasVideo = false
    private var firstVideoPts = 0L

    val pendingTags = ArrayList<FlvTag>()
    var pendingBytes: Int = 0

    fun observe(tag: FlvTag): Boolean {
        if (tag.isSequenceHeader || tag.type == FlvConstants.TAG_SCRIPT) return false
        when (tag.type) {
            FlvConstants.TAG_AUDIO -> if (!hasAudio) {
                firstAudioTs = tag.timestampMs
                hasAudio = true
            }

            FlvConstants.TAG_VIDEO -> if (!hasVideo) {
                firstVideoPts = tag.ptsMs
                hasVideo = true
            }
        }
        if (decided || !hasAudio || !hasVideo) return false
        decided = true
        val delta = firstVideoPts - firstAudioTs
        if ((delta in FlvConstants.AV_SYNC_THRESHOLD_MS..FlvConstants.AV_SYNC_MAX_SHIFT_MS) ||
            (delta in -FlvConstants.AV_SYNC_MAX_SHIFT_MS..-FlvConstants.AV_SYNC_THRESHOLD_MS)
        ) {
            shiftMs = delta
        }
        return true
    }

    fun forceDecide() {
        if (!decided) {
            decided = true
            shiftMs = 0L
        }
    }

    fun apply(tag: FlvTag) {
        if (!decided || shiftMs == 0L || tag.type != FlvConstants.TAG_AUDIO || tag.isSequenceHeader) {
            return
        }
        val shifted = (tag.timestampMs + shiftMs).coerceIn(0L, 0xFFFFFFFFL)
        tag.timestampMs = shifted
        tag.ptsMs = shifted
        if (tag.raw.size >= 8) {
            tag.raw[4] = ((shifted ushr 16) and 0xFF).toByte()
            tag.raw[5] = ((shifted ushr 8) and 0xFF).toByte()
            tag.raw[6] = (shifted and 0xFF).toByte()
            tag.raw[7] = ((shifted ushr 24) and 0xFF).toByte()
        }
    }
}

/**
 * Stateful multi-segment FLV splicer.
 *
 * - Segment 0 (`continuation = false`): passes raw bytes directly for zero first-frame latency while
 *   tracking [timeline] in parallel (or normalizes A/V timestamps if [enableAvSync] is true).
 * - Segment N (`beginContinuationSegment()`): discards the duplicate FLV file header, `onMetaData`
 *   script tags, and codec sequence headers, drops replayed GOP frames `<= timeline`, and splices
 *   cleanly starting from the first keyframe strictly ahead of [timeline].
 */
class FlvTagSplicer(
    private val enableAvSync: Boolean = false
) {
    val timeline = FlvTimeline()

    private val demuxer = FlvDemuxer()
    private val normalizer: FlvAvSyncNormalizer? = if (enableAvSync) FlvAvSyncNormalizer() else null

    private var trackTimeline: Boolean = true
    private var continuation: Boolean = false
    private var headerWritten: Boolean = false
    private var hasEmittedOutput: Boolean = false
    private var segmentTsOffsetMs: Long = 0L
    private var skippedOverlapKeyframes: Int = 0

    var waitingKeyframe: Boolean = false
        private set

    var segmentIndex: Int = 0
        private set

    fun beginContinuationSegment() {
        demuxer.reset()
        skippedOverlapKeyframes = 0
        segmentTsOffsetMs = 0L
        segmentIndex += 1
        if (!hasEmittedOutput && !timeline.hasVideo && !timeline.hasAudio) {
            continuation = false
            waitingKeyframe = false
            return
        }
        continuation = true
        waitingKeyframe = true
    }

    /**
     * Processes an incoming upstream byte chunk and writes the spliced FLV byte stream into [out].
     */
    fun processChunk(
        chunk: ByteArray,
        offset: Int = 0,
        length: Int = chunk.size - offset,
        out: OutputStream
    ) {
        if (length <= 0) return

        if (!continuation) {
            if (normalizer == null) {
                out.write(chunk, offset, length)
                hasEmittedOutput = true
                if (!trackTimeline) return

                demuxer.push(chunk, offset, length)
                demuxer.skipHeader()
                while (true) {
                    val tag = demuxer.nextTag() ?: break
                    timeline.observe(tag)
                }
                if (demuxer.pendingBytes > FlvConstants.MAX_PENDING_BYTES) {
                    trackTimeline = false
                    demuxer.reset()
                }
                return
            }
            processFirstSegmentNormalized(chunk, offset, length, out, normalizer)
            return
        }

        // Continuation segment: strip header, wait for keyframe (with timestamp-reset / cross-CDN rebasing),
        // drop replayed GOP tags, and maintain monotonic output timestamps.
        demuxer.push(chunk, offset, length)
        demuxer.skipHeader()

        while (true) {
            val tag = demuxer.nextTag() ?: break
            normalizer?.apply(tag)

            val hasMediaHistory = timeline.hasVideo || timeline.hasAudio
            if (tag.type == FlvConstants.TAG_SCRIPT || (hasMediaHistory && tag.isSequenceHeader)) {
                continue
            }

            if (waitingKeyframe) {
                if (!hasMediaHistory) {
                    if (tag.isSequenceHeader) {
                        timeline.observe(tag)
                        out.write(tag.raw)
                        hasEmittedOutput = true
                        continue
                    }
                    val firstFrameReady = (tag.type == FlvConstants.TAG_VIDEO && tag.isKeyframe) ||
                        tag.type == FlvConstants.TAG_AUDIO
                    if (!firstFrameReady) continue
                    segmentTsOffsetMs = 0L
                    waitingKeyframe = false
                } else {
                    val isCandidateUngate = if (timeline.hasVideo) {
                        tag.type == FlvConstants.TAG_VIDEO && tag.isKeyframe
                    } else {
                        (tag.type == FlvConstants.TAG_VIDEO && tag.isKeyframe) ||
                            tag.type == FlvConstants.TAG_AUDIO
                    }
                    if (!isCandidateUngate) continue

                    val refLastTs = if (timeline.hasVideo) timeline.lastVideoTs else timeline.lastAudioTs
                    val rawTs = tag.timestampMs
                    val isTimestampResetToZero = rawTs == 0L || (refLastTs > RESET_TO_ZERO_MAX_RAW_TS_MS && rawTs <= RESET_TO_ZERO_MAX_RAW_TS_MS)

                    when {
                        // Case A — Ahead within normal continuous window: same CDN epoch, strictly ahead!
                        rawTs > refLastTs && rawTs <= refLastTs + CONTINUOUS_AHEAD_WINDOW_MS -> {
                            segmentTsOffsetMs = 0L
                            waitingKeyframe = false
                        }

                        // Case B — Small same-epoch GOP overlap (distinguished from reset-to-0 stream):
                        // skip at most 1 overlapping keyframe so if the next burst keyframe is > refLastTs, 0 shift is needed.
                        !isTimestampResetToZero &&
                            rawTs in (refLastTs - OVERLAP_WINDOW_MS)..refLastTs &&
                            skippedOverlapKeyframes < 1 -> {
                            skippedOverlapKeyframes += 1
                            continue
                        }

                        // Case C — Timestamp reset to 0, cross-CDN clock lag/jump, or 2nd keyframe after overlap:
                        // ungate immediately and rebase onto continuous monotonic timeline!
                        else -> {
                            segmentTsOffsetMs = (refLastTs + REBASE_STEP_MS) - rawTs
                            waitingKeyframe = false
                        }
                    }
                }
            } else {
                if (segmentTsOffsetMs == 0L && !timeline.isAhead(tag)) {
                    val trackLastTs = when (tag.type) {
                        FlvConstants.TAG_VIDEO -> timeline.lastVideoTs
                        FlvConstants.TAG_AUDIO -> timeline.lastAudioTs
                        else -> 0L
                    }
                    if (tag.timestampMs >= trackLastTs - OVERLAP_WINDOW_MS) {
                        // Drop residual overlapping pre-keyframe audio/video tag from same epoch
                        continue
                    }
                }
            }

            val hasTrack = when (tag.type) {
                FlvConstants.TAG_VIDEO -> timeline.hasVideo
                FlvConstants.TAG_AUDIO -> timeline.hasAudio
                else -> false
            }
            val trackLastTs = when (tag.type) {
                FlvConstants.TAG_VIDEO -> timeline.lastVideoTs
                FlvConstants.TAG_AUDIO -> timeline.lastAudioTs
                else -> 0L
            }

            var projectedTs = tag.timestampMs + segmentTsOffsetMs
            if (hasTrack && projectedTs < trackLastTs - OVERLAP_WINDOW_MS) {
                // Mid-segment upstream reset timestamps backward by > 10s relative to track's last timestamp
                segmentTsOffsetMs = (trackLastTs + REBASE_STEP_MS) - tag.timestampMs
                projectedTs = tag.timestampMs + segmentTsOffsetMs
            }

            var outTs = projectedTs.coerceIn(0L, 0xFFFFFFFFL)
            if (tag.type == FlvConstants.TAG_VIDEO && timeline.hasVideo && outTs <= timeline.lastVideoTs) {
                outTs = (timeline.lastVideoTs + 1L).coerceAtMost(0xFFFFFFFFL)
            } else if (tag.type == FlvConstants.TAG_AUDIO && timeline.hasAudio && outTs <= timeline.lastAudioTs) {
                outTs = (timeline.lastAudioTs + 1L).coerceAtMost(0xFFFFFFFFL)
            }

            if (outTs != tag.timestampMs) {
                rewriteTagTimestamp(tag, outTs)
            }

            timeline.observe(tag)
            out.write(tag.raw)
            hasEmittedOutput = true
        }

        if (demuxer.pendingBytes > FlvConstants.MAX_PENDING_BYTES) {
            demuxer.reset()
        }
    }

    fun processChunkToBytes(chunk: ByteArray, offset: Int = 0, length: Int = chunk.size - offset): ByteArray {
        val baos = ByteArrayOutputStream(length.coerceAtLeast(64))
        processChunk(chunk, offset, length, baos)
        return baos.toByteArray()
    }

    private fun processFirstSegmentNormalized(
        chunk: ByteArray,
        offset: Int,
        length: Int,
        out: OutputStream,
        norm: FlvAvSyncNormalizer
    ) {
        demuxer.push(chunk, offset, length)
        if (!demuxer.headerDone && !demuxer.skipHeader()) {
            return
        }
        if (!headerWritten) {
            headerWritten = true
            if (demuxer.headerBytes.isNotEmpty()) {
                out.write(demuxer.headerBytes)
                hasEmittedOutput = true
            }
        }

        while (true) {
            val tag = demuxer.nextTag() ?: break
            if (!norm.decided) {
                norm.pendingTags.add(tag)
                norm.pendingBytes += tag.raw.size
                if (norm.observe(tag)) {
                    flushNormalizedPending(norm, out)
                    continue
                }
                if (norm.pendingBytes > FlvConstants.AV_SYNC_PENDING_MAX_BYTES) {
                    norm.forceDecide()
                    flushNormalizedPending(norm, out)
                }
                continue
            }
            norm.apply(tag)
            timeline.observe(tag)
            out.write(tag.raw)
            hasEmittedOutput = true
        }

        if (demuxer.pendingBytes > FlvConstants.MAX_PENDING_BYTES) {
            demuxer.reset()
        }
    }

    private fun flushNormalizedPending(norm: FlvAvSyncNormalizer, out: OutputStream) {
        for (pending in norm.pendingTags) {
            norm.apply(pending)
            timeline.observe(pending)
            out.write(pending.raw)
            hasEmittedOutput = true
        }
        norm.pendingTags.clear()
        norm.pendingBytes = 0
    }

    private fun rewriteTagTimestamp(tag: FlvTag, outTs: Long) {
        val ctsDelta = tag.ptsMs - tag.timestampMs
        tag.timestampMs = outTs
        tag.ptsMs = outTs + ctsDelta
        if (tag.raw.size >= 8) {
            tag.raw[4] = ((outTs ushr 16) and 0xFF).toByte()
            tag.raw[5] = ((outTs ushr 8) and 0xFF).toByte()
            tag.raw[6] = (outTs and 0xFF).toByte()
            tag.raw[7] = ((outTs ushr 24) and 0xFF).toByte()
        }
    }

    companion object {
        private const val CONTINUOUS_AHEAD_WINDOW_MS = 12_000L
        private const val OVERLAP_WINDOW_MS = 10_000L
        private const val RESET_TO_ZERO_MAX_RAW_TS_MS = 2_500L
        private const val REBASE_STEP_MS = 33L
    }
}
