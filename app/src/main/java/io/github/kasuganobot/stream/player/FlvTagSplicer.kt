package io.github.kasuganobot.stream.player

import io.github.kasuganobot.stream.core.platform.FlvTapBootstrap
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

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

    fun releaseStorage() {
        buffer = ByteArray(0)
        reset()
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
            val dataOffset = readUint32Be(buffer, readPos + 5).coerceIn(9L, 65_536L).toInt()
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
                        // Only AAC (10) and Enhanced Audio (9) carry codec sequence headers;
                        // non-AAC formats (e.g. MP3 = 2, PCM = 0/3) store raw audio data in `second`.
                        sequenceHeader = when (soundFormat) {
                            10 -> second == 0
                            9 -> (first and 0x0F) == 0
                            else -> false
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
    @Volatile
    var hasVideo: Boolean = false
        private set

    var lastAudioTs: Long = 0L
        private set
    @Volatile
    var hasAudio: Boolean = false
        private set

    fun observe(tag: FlvTag) {
        if (tag.isSequenceHeader) return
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
 * Lock-free, zero-allocation atomic counters updated by [FlvTagSplicer] whenever an output
 * media tag (`TAG_VIDEO` or `TAG_AUDIO`) is emitted to the downstream player stream.
 */
class FlvTelemetryCounters {
    val demuxedMediaBytes = AtomicLong(0L)
    val demuxedVideoFrames = AtomicLong(0L)
    val demuxedMediaDurationMs = AtomicLong(0L)

    private val hasObservedVideoTrack = AtomicBoolean(false)
    private val lastObservedVideoTsMs = AtomicLong(-1L)
    private val lastObservedAudioTsMs = AtomicLong(-1L)

    fun reset() {
        demuxedMediaBytes.set(0L)
        demuxedVideoFrames.set(0L)
        demuxedMediaDurationMs.set(0L)
        hasObservedVideoTrack.set(false)
        lastObservedVideoTsMs.set(-1L)
        lastObservedAudioTsMs.set(-1L)
    }

    fun onMediaTagEmitted(tag: FlvTag) {
        if (tag.type != FlvConstants.TAG_VIDEO && tag.type != FlvConstants.TAG_AUDIO) return
        val payloadBytes = (tag.raw.size - 15).coerceAtLeast(0)
        if (payloadBytes > 0) {
            demuxedMediaBytes.addAndGet(payloadBytes.toLong())
        }
        if (tag.isSequenceHeader) return

        when (tag.type) {
            FlvConstants.TAG_VIDEO -> {
                hasObservedVideoTrack.set(true)
                demuxedVideoFrames.incrementAndGet()
                val prev = lastObservedVideoTsMs.getAndSet(tag.timestampMs)
                if (prev >= 0L) {
                    val delta = tag.timestampMs - prev
                    if (delta in 1L..1_000L) {
                        demuxedMediaDurationMs.addAndGet(delta)
                    }
                }
            }

            FlvConstants.TAG_AUDIO -> {
                val prev = lastObservedAudioTsMs.getAndSet(tag.timestampMs)
                if (!hasObservedVideoTrack.get() && prev >= 0L) {
                    val delta = tag.timestampMs - prev
                    if (delta in 1L..1_000L) {
                        demuxedMediaDurationMs.addAndGet(delta)
                    }
                }
            }
        }
    }
}

/**
 * Stateful multi-segment FLV splicer.
 *
 * - Segment 0 (`continuation = false`): emits 100% complete, tag-boundary-aligned FLV header and tags
 *   so mid-tag segment truncation can never corrupt downstream `FlvExtractor` framing or `.flv` recordings.
 *   When upstream CDNs (e.g. Huya `tx.flv.huya.com` / `hs.flv.huya.com`) misdeclare FLV header byte 4
 *   as `0x01` (`hasAudio = false`) despite sending AAC audio tags, dynamically probes initial Segment-0
 *   tags and patches header flags to `0x05` before emitting so Media3 `FlvExtractor` never drops audio.
 * - Segment N (`beginContinuationSegment()`): discards duplicate FLV file headers and `onMetaData`
 *   script tags, tracks per-track codec sequence headers (emitting initial or changed configs and
 *   prepending changed AVC `SPS/PPS` NALUs in-band on the first ungated keyframe), drops replayed
 *   GOP frames `<= timeline`, and splices monotonically onto [timeline].
 */
class FlvTagSplicer(
    private val enableAvSync: Boolean = false,
    private val telemetryCounters: FlvTelemetryCounters? = null,
    private val onHeaderEmitted: ((ByteArray) -> Unit)? = null,
    private val onTagEmitted: ((FlvTag) -> Unit)? = null
) {
    val timeline = FlvTimeline()

    @Volatile
    private var lastEmittedHeaderBytes: ByteArray? = null

    @Volatile
    private var latestScriptTagRaw: ByteArray? = null

    @Volatile
    private var latestVideoSeqHeaderTagRaw: ByteArray? = null

    @Volatile
    private var latestAudioSeqHeaderTagRaw: ByteArray? = null

    private val demuxer = FlvDemuxer()
    private val normalizer: FlvAvSyncNormalizer? = if (enableAvSync) FlvAvSyncNormalizer() else null

    private var continuation: Boolean = false
    private var headerWritten: Boolean = false
    private var pendingHeaderBytes: ByteArray? = null
    private val headerProbeTags = ArrayList<FlvTag>()
    private var discoveredTrackFlags: Int = 0
    private var probeNonSeqMediaTagCount: Int = 0
    private var probeFirstMediaTs: Long = -1L
    private var probeLastMediaTs: Long = -1L
    private var probeBufferedBytes: Int = 0
    private var deferredFlushBuffer: ByteArrayOutputStream? = null

    private var hasEmittedOutput: Boolean = false
    private var segmentTsOffsetMs: Long = 0L
    private var skippedOverlapKeyframes: Int = 0

    private var lastVideoSeqHeaderConfig: ByteArray? = null
    private var lastAudioSeqHeaderConfig: ByteArray? = null
    private var pendingVideoSeqHeaderTag: FlvTag? = null
    private var pendingAudioSeqHeaderTag: FlvTag? = null
    private var pendingInBandAvcSpsPps: ByteArray? = null

    var waitingKeyframe: Boolean = false
        private set

    var segmentIndex: Int = 0
        private set

    /**
     * Releases transient multi-MiB demux / probe buffers when a `DataSource` closes while preserving
     * lightweight `@Volatile` bootstrap header snapshots (`lastEmittedHeaderBytes`, sequence headers).
     */
    fun releaseTransientBuffers() {
        demuxer.releaseStorage()
        resetHeaderProbeState()
        deferredFlushBuffer = null
        normalizer?.let { norm ->
            norm.pendingTags.clear()
            norm.pendingBytes = 0
        }
    }

    fun snapshotBootstrap(sourceGeneration: Long): FlvTapBootstrap {
        val header = lastEmittedHeaderBytes
        val script = latestScriptTagRaw
        val videoSeq = latestVideoSeqHeaderTagRaw
        val audioSeq = latestAudioSeqHeaderTagRaw
        val headerFlags = header?.getOrNull(4)?.toInt() ?: 0
        return FlvTapBootstrap(
            sourceGeneration = sourceGeneration,
            flvHeaderBytes = header,
            scriptTagRaw = script,
            videoSeqHeaderTagRaw = videoSeq,
            audioSeqHeaderTagRaw = audioSeq,
            hasVideoTrack = timeline.hasVideo || videoSeq != null || (headerFlags and FLV_HEADER_FLAG_VIDEO) != 0,
            hasAudioTrack = timeline.hasAudio || audioSeq != null || (headerFlags and FLV_HEADER_FLAG_AUDIO) != 0
        )
    }

    fun beginContinuationSegment() {
        if (!headerWritten && pendingHeaderBytes != null) {
            if (probeNonSeqMediaTagCount > 0) {
                val deferred = deferredFlushBuffer ?: ByteArrayOutputStream()
                deferredFlushBuffer = null
                flushPendingHeader(deferred)
                if (deferred.size() > 0) {
                    deferredFlushBuffer = deferred
                }
            } else {
                resetHeaderProbeState()
            }
        } else if (headerWritten && normalizer != null && !normalizer.decided && normalizer.pendingTags.isNotEmpty()) {
            val deferred = deferredFlushBuffer ?: ByteArrayOutputStream()
            deferredFlushBuffer = null
            flushPendingHeader(deferred)
            if (deferred.size() > 0) {
                deferredFlushBuffer = deferred
            }
        }
        demuxer.reset()
        skippedOverlapKeyframes = 0
        segmentTsOffsetMs = 0L
        pendingVideoSeqHeaderTag = null
        pendingAudioSeqHeaderTag = null
        pendingInBandAvcSpsPps = null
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
     * Flushes any buffered Segment-0 FLV header and track-discovery probe tags (plus any undecided
     * A/V sync normalizer queue) into [out]. Safe and idempotent to call on upstream EOF or close.
     */
    fun flushPendingHeader(out: OutputStream) {
        drainDeferredFlushBuffer(out)
        if (!headerWritten && pendingHeaderBytes != null) {
            commitProbedHeaderAndTags(out)
        }
        val norm = normalizer
        if (norm != null && !norm.decided && norm.pendingTags.isNotEmpty()) {
            norm.forceDecide()
            flushNormalizedPending(norm, out)
        }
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
        drainDeferredFlushBuffer(out)
        if (length <= 0) return

        if (!continuation) {
            if (normalizer == null) {
                processFirstSegmentTagAligned(chunk, offset, length, out)
            } else {
                processFirstSegmentNormalized(chunk, offset, length, out, normalizer)
            }
            return
        }

        // Continuation segment: strip header, wait for keyframe (with timestamp-reset / cross-CDN rebasing),
        // handle per-track sequence header initialization/changes, drop replayed GOP tags, and maintain monotonic timestamps.
        demuxer.push(chunk, offset, length)
        if (!demuxer.headerDone && !demuxer.skipHeader()) {
            if (demuxer.pendingBytes > FlvConstants.MAX_PENDING_BYTES) {
                demuxer.reset()
            }
            return
        }

        while (true) {
            var tag = demuxer.nextTag() ?: break
            normalizer?.apply(tag)

            if (tag.type == FlvConstants.TAG_SCRIPT) {
                latestScriptTagRaw = tag.raw.copyOf()
                continue
            }

            if (tag.isSequenceHeader) {
                handleContinuationSequenceHeader(tag)
                continue
            }

            val hasMediaHistory = timeline.hasVideo || timeline.hasAudio
            if (waitingKeyframe) {
                if (!hasMediaHistory) {
                    val expectsVideo = lastVideoSeqHeaderConfig != null || pendingVideoSeqHeaderTag != null
                    val firstFrameReady = (tag.type == FlvConstants.TAG_VIDEO && tag.isKeyframe) ||
                        (tag.type == FlvConstants.TAG_AUDIO && !expectsVideo)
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
                    val isTimestampResetToZero = rawTs == 0L ||
                        (refLastTs > RESET_TO_ZERO_MAX_RAW_TS_MS && rawTs <= RESET_TO_ZERO_MAX_RAW_TS_MS)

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
                        // ungate immediately and rebase onto continuous monotonic timeline anchored to max(video, audio)!
                        else -> {
                            val maxTimelineTs = maxOf(timeline.lastVideoTs, timeline.lastAudioTs)
                            segmentTsOffsetMs = (maxTimelineTs + REBASE_STEP_MS) - rawTs
                            waitingKeyframe = false
                        }
                    }
                }
            } else {
                if (tag.type == FlvConstants.TAG_VIDEO && !timeline.hasVideo && !tag.isKeyframe) {
                    continue
                }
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
                val maxTimelineTs = maxOf(timeline.lastVideoTs, timeline.lastAudioTs)
                segmentTsOffsetMs = (maxTimelineTs + REBASE_STEP_MS) - tag.timestampMs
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

            emitPendingSequenceHeaderBeforeMediaTagIfNeeded(tag.type, outTs, out)

            val inBandPrefix = pendingInBandAvcSpsPps
            if (inBandPrefix != null && tag.type == FlvConstants.TAG_VIDEO && tag.isKeyframe) {
                if (isStandardAvcNaluPacket(tag)) {
                    tag = prependAvcInBandNalUnits(tag, inBandPrefix)
                }
                pendingInBandAvcSpsPps = null
            }

            timeline.observe(tag)
            writeEmittedTag(tag, out)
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

    private fun processFirstSegmentTagAligned(
        chunk: ByteArray,
        offset: Int,
        length: Int,
        out: OutputStream
    ) {
        processFirstSegmentInternal(chunk, offset, length, out, norm = null)
    }

    private fun processFirstSegmentNormalized(
        chunk: ByteArray,
        offset: Int,
        length: Int,
        out: OutputStream,
        norm: FlvAvSyncNormalizer
    ) {
        processFirstSegmentInternal(chunk, offset, length, out, norm = norm)
    }

    private fun processFirstSegmentInternal(
        chunk: ByteArray,
        offset: Int,
        length: Int,
        out: OutputStream,
        norm: FlvAvSyncNormalizer?
    ) {
        demuxer.push(chunk, offset, length)
        if (!demuxer.headerDone && !demuxer.skipHeader()) {
            if (demuxer.pendingBytes > FlvConstants.MAX_PENDING_BYTES) {
                demuxer.reset()
            }
            return
        }

        if (!headerWritten && pendingHeaderBytes == null) {
            val hdr = demuxer.headerBytes
            if (hdr.isEmpty()) {
                headerWritten = true
            } else if (isStandardFlvHeader(hdr)) {
                val origFlags = hdr[4].toInt() and 0xFF
                if ((origFlags and FLV_HEADER_FLAGS_AV) == FLV_HEADER_FLAGS_AV) {
                    // Fast path: both audio (0x04) and video (0x01) already declared; write immediately!
                    headerWritten = true
                    out.write(hdr)
                    hasEmittedOutput = true
                    val headerCopy = hdr.copyOf()
                    lastEmittedHeaderBytes = headerCopy
                    onHeaderEmitted?.invoke(headerCopy)
                } else {
                    // Track-discovery probe path (e.g. Huya TX/HS flags = 0x01, 0x04, or 0x00)
                    pendingHeaderBytes = hdr.copyOf()
                }
            } else {
                headerWritten = true
                out.write(hdr)
                hasEmittedOutput = true
                val headerCopy = hdr.copyOf()
                lastEmittedHeaderBytes = headerCopy
                onHeaderEmitted?.invoke(headerCopy)
            }
        }

        while (true) {
            val tag = demuxer.nextTag() ?: break
            if (!headerWritten) {
                bufferTagForHeaderProbe(tag, out)
                continue
            }
            emitFirstSegmentTagAfterHeader(tag, out, norm)
        }

        if (demuxer.pendingBytes > FlvConstants.MAX_PENDING_BYTES) {
            demuxer.reset()
        }
    }

    private fun bufferTagForHeaderProbe(tag: FlvTag, out: OutputStream) {
        val hdr = pendingHeaderBytes
        if (hdr == null) {
            headerWritten = true
            emitFirstSegmentTagAfterHeader(tag, out, normalizer)
            return
        }

        headerProbeTags.add(tag)
        probeBufferedBytes += tag.raw.size

        when (tag.type) {
            FlvConstants.TAG_VIDEO -> {
                discoveredTrackFlags = discoveredTrackFlags or FLV_HEADER_FLAG_VIDEO
                if (!tag.isSequenceHeader) {
                    probeNonSeqMediaTagCount += 1
                    observeProbeMediaTimestamp(tag.timestampMs)
                }
            }

            FlvConstants.TAG_AUDIO -> {
                discoveredTrackFlags = discoveredTrackFlags or FLV_HEADER_FLAG_AUDIO
                if (!tag.isSequenceHeader) {
                    probeNonSeqMediaTagCount += 1
                    observeProbeMediaTimestamp(tag.timestampMs)
                }
            }
        }

        val origFlags = hdr[4].toInt() and 0xFF
        val effectiveFlags = origFlags or discoveredTrackFlags
        val bothTracksConfirmed = (effectiveFlags and FLV_HEADER_FLAGS_AV) == FLV_HEADER_FLAGS_AV
        val singleTrackFrameThresholdReached = probeNonSeqMediaTagCount >= HEADER_PROBE_MAX_SINGLE_TRACK_FRAMES
        val mediaSpanReached = probeNonSeqMediaTagCount >= 2 &&
            probeFirstMediaTs >= 0L &&
            (probeLastMediaTs - probeFirstMediaTs) >= HEADER_PROBE_MAX_SPAN_MS
        val byteCapReached = probeBufferedBytes >= HEADER_PROBE_MAX_BYTES

        if (bothTracksConfirmed || singleTrackFrameThresholdReached || mediaSpanReached || byteCapReached) {
            commitProbedHeaderAndTags(out)
        }
    }

    private fun observeProbeMediaTimestamp(tsMs: Long) {
        if (probeFirstMediaTs < 0L || tsMs < probeFirstMediaTs) {
            probeFirstMediaTs = tsMs
        }
        if (tsMs > probeLastMediaTs) {
            probeLastMediaTs = tsMs
        }
    }

    private fun commitProbedHeaderAndTags(out: OutputStream) {
        val hdr = pendingHeaderBytes ?: return
        val patchedHeader = hdr.copyOf()
        if (isStandardFlvHeader(patchedHeader)) {
            val origFlags = patchedHeader[4].toInt() and 0xFF
            patchedHeader[4] = (origFlags or discoveredTrackFlags).toByte()
        }
        headerWritten = true
        out.write(patchedHeader)
        hasEmittedOutput = true
        val headerCopy = patchedHeader.copyOf()
        lastEmittedHeaderBytes = headerCopy
        onHeaderEmitted?.invoke(headerCopy)

        val buffered = ArrayList(headerProbeTags)
        resetHeaderProbeState()

        val norm = normalizer
        for (probeTag in buffered) {
            emitFirstSegmentTagAfterHeader(probeTag, out, norm)
        }
    }

    private fun resetHeaderProbeState() {
        pendingHeaderBytes = null
        headerProbeTags.clear()
        discoveredTrackFlags = 0
        probeNonSeqMediaTagCount = 0
        probeFirstMediaTs = -1L
        probeLastMediaTs = -1L
        probeBufferedBytes = 0
    }

    private fun drainDeferredFlushBuffer(out: OutputStream) {
        val deferred = deferredFlushBuffer ?: return
        deferredFlushBuffer = null
        if (deferred.size() > 0) {
            deferred.writeTo(out)
        }
    }

    private fun emitFirstSegmentTagAfterHeader(
        tag: FlvTag,
        out: OutputStream,
        norm: FlvAvSyncNormalizer?
    ) {
        if (norm == null) {
            recordEmittedSequenceHeaderIfPresent(tag)
            timeline.observe(tag)
            writeEmittedTag(tag, out)
            return
        }
        if (!norm.decided) {
            norm.pendingTags.add(tag)
            norm.pendingBytes += tag.raw.size
            if (norm.observe(tag)) {
                flushNormalizedPending(norm, out)
                return
            }
            if (norm.pendingBytes > FlvConstants.AV_SYNC_PENDING_MAX_BYTES) {
                norm.forceDecide()
                flushNormalizedPending(norm, out)
            }
            return
        }
        norm.apply(tag)
        recordEmittedSequenceHeaderIfPresent(tag)
        timeline.observe(tag)
        writeEmittedTag(tag, out)
    }

    private fun flushNormalizedPending(norm: FlvAvSyncNormalizer, out: OutputStream) {
        for (pending in norm.pendingTags) {
            norm.apply(pending)
            recordEmittedSequenceHeaderIfPresent(pending)
            timeline.observe(pending)
            writeEmittedTag(pending, out)
        }
        norm.pendingTags.clear()
        norm.pendingBytes = 0
    }

    private fun writeEmittedTag(tag: FlvTag, out: OutputStream) {
        if (tag.type == FlvConstants.TAG_SCRIPT) {
            latestScriptTagRaw = tag.raw.copyOf()
        }
        telemetryCounters?.onMediaTagEmitted(tag)
        out.write(tag.raw)
        hasEmittedOutput = true
        onTagEmitted?.invoke(tag)
    }

    private fun recordEmittedSequenceHeaderIfPresent(tag: FlvTag) {
        if (!tag.isSequenceHeader) return
        val config = extractTagPayload(tag)
        val rawCopy = tag.raw.copyOf()
        when (tag.type) {
            FlvConstants.TAG_VIDEO -> {
                lastVideoSeqHeaderConfig = config
                latestVideoSeqHeaderTagRaw = rawCopy
            }

            FlvConstants.TAG_AUDIO -> {
                lastAudioSeqHeaderConfig = config
                latestAudioSeqHeaderTagRaw = rawCopy
            }
        }
    }

    private fun handleContinuationSequenceHeader(tag: FlvTag) {
        val config = extractTagPayload(tag)
        when (tag.type) {
            FlvConstants.TAG_VIDEO -> {
                val prev = lastVideoSeqHeaderConfig
                if (prev == null) {
                    latestVideoSeqHeaderTagRaw = tag.raw.copyOf()
                    pendingVideoSeqHeaderTag = tag
                    pendingInBandAvcSpsPps = null
                } else if (!config.contentEquals(prev)) {
                    pendingVideoSeqHeaderTag = tag
                    pendingInBandAvcSpsPps = parseAvcInBandSpsPps(config)
                } else {
                    pendingVideoSeqHeaderTag = null
                    pendingInBandAvcSpsPps = null
                }
            }

            FlvConstants.TAG_AUDIO -> {
                val prev = lastAudioSeqHeaderConfig
                if (prev == null) {
                    latestAudioSeqHeaderTagRaw = tag.raw.copyOf()
                    pendingAudioSeqHeaderTag = tag
                } else if (!config.contentEquals(prev)) {
                    pendingAudioSeqHeaderTag = tag
                } else {
                    pendingAudioSeqHeaderTag = null
                }
            }
        }
    }

    private fun emitPendingSequenceHeaderBeforeMediaTagIfNeeded(
        trackType: Int,
        rebasedTs: Long,
        out: OutputStream
    ) {
        when (trackType) {
            FlvConstants.TAG_VIDEO -> {
                val seqTag = pendingVideoSeqHeaderTag ?: return
                pendingVideoSeqHeaderTag = null
                if (seqTag.timestampMs != rebasedTs) {
                    rewriteTagTimestamp(seqTag, rebasedTs)
                }
                lastVideoSeqHeaderConfig = extractTagPayload(seqTag)
                latestVideoSeqHeaderTagRaw = seqTag.raw.copyOf()
                writeEmittedTag(seqTag, out)
            }

            FlvConstants.TAG_AUDIO -> {
                val seqTag = pendingAudioSeqHeaderTag ?: return
                pendingAudioSeqHeaderTag = null
                if (seqTag.timestampMs != rebasedTs) {
                    rewriteTagTimestamp(seqTag, rebasedTs)
                }
                lastAudioSeqHeaderConfig = extractTagPayload(seqTag)
                latestAudioSeqHeaderTagRaw = seqTag.raw.copyOf()
                writeEmittedTag(seqTag, out)
            }
        }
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
        private const val FLV_HEADER_FLAG_VIDEO = 0x01
        private const val FLV_HEADER_FLAG_AUDIO = 0x04
        private const val FLV_HEADER_FLAGS_AV = FLV_HEADER_FLAG_VIDEO or FLV_HEADER_FLAG_AUDIO
        private const val HEADER_PROBE_MAX_SINGLE_TRACK_FRAMES = 8
        private const val HEADER_PROBE_MAX_SPAN_MS = 250L
        private const val HEADER_PROBE_MAX_BYTES = 2 * 1024 * 1024

        private const val CONTINUOUS_AHEAD_WINDOW_MS = 12_000L
        private const val OVERLAP_WINDOW_MS = 10_000L
        private const val RESET_TO_ZERO_MAX_RAW_TS_MS = 2_500L
        private const val REBASE_STEP_MS = 33L
        private const val AVC_CODEC_ID = 7
        private const val MAX_FLV_TAG_DATA_SIZE = 0xFFFFFF

        private fun isStandardFlvHeader(hdr: ByteArray): Boolean =
            hdr.size >= 9 &&
                hdr[0] == 'F'.code.toByte() &&
                hdr[1] == 'L'.code.toByte() &&
                hdr[2] == 'V'.code.toByte()

        private fun extractTagPayload(tag: FlvTag): ByteArray {
            if (tag.raw.size <= 15) return ByteArray(0)
            return tag.raw.copyOfRange(11, tag.raw.size - 4)
        }

        internal fun isStandardAvcNaluPacket(tag: FlvTag): Boolean {
            if (tag.raw.size < 11 + 5 + 4) return false
            val first = tag.raw[11].toInt() and 0xFF
            val packetType = tag.raw[12].toInt() and 0xFF
            val isExHeader = (first and 0x80) != 0
            val codecId = first and 0x0F
            return !isExHeader && codecId == AVC_CODEC_ID && packetType == 1
        }

        /**
         * Safely parses SPS & PPS NALUs from an FLV AVC sequence header payload:
         * `[frameType|codecId(7), AVCPacketType(0), CTS(3 bytes), AVCDecoderConfigurationRecord...]`
         * and formats `[4-byte big-endian len][SPS]...[4-byte big-endian len][PPS]...` for in-band injection.
         */
        internal fun parseAvcInBandSpsPps(videoTagPayload: ByteArray): ByteArray? {
            // Minimum: 5-byte FLV AVC header + 7-byte minimal AVCDecoderConfigurationRecord = 12 bytes
            if (videoTagPayload.size < 12) return null
            val first = videoTagPayload[0].toInt() and 0xFF
            val packetType = videoTagPayload[1].toInt() and 0xFF
            if ((first and 0x80) != 0 || (first and 0x0F) != AVC_CODEC_ID || packetType != 0) {
                return null
            }

            // AVCDecoderConfigurationRecord starts at offset 5
            val configVersion = videoTagPayload[5].toInt() and 0xFF
            if (configVersion != 1) return null
            // Require standard 4-byte NALU lengthSizeMinusOne == 3 (0x03) before writing 4-byte prefixes
            if ((videoTagPayload[9].toInt() and 0x03) != 3) return null

            var pos = 10 // offset 5 + 5 (version, profile, compat, level, lengthSizeMinusOne)
            if (pos >= videoTagPayload.size) return null

            val numSps = videoTagPayload[pos].toInt() and 0x1F
            pos += 1
            val nalus = ArrayList<ByteArray>(numSps + 2)
            var hasSps = false
            for (i in 0 until numSps) {
                if (pos + 2 > videoTagPayload.size) return null
                val spsLen = ((videoTagPayload[pos].toInt() and 0xFF) shl 8) or
                    (videoTagPayload[pos + 1].toInt() and 0xFF)
                pos += 2
                if (spsLen < 0 || pos + spsLen > videoTagPayload.size) return null
                if (spsLen > 0) {
                    nalus.add(videoTagPayload.copyOfRange(pos, pos + spsLen))
                    hasSps = true
                }
                pos += spsLen
            }

            if (pos >= videoTagPayload.size) return null
            val numPps = videoTagPayload[pos].toInt() and 0xFF
            pos += 1
            var hasPps = false
            for (i in 0 until numPps) {
                if (pos + 2 > videoTagPayload.size) return null
                val ppsLen = ((videoTagPayload[pos].toInt() and 0xFF) shl 8) or
                    (videoTagPayload[pos + 1].toInt() and 0xFF)
                pos += 2
                if (ppsLen < 0 || pos + ppsLen > videoTagPayload.size) return null
                if (ppsLen > 0) {
                    nalus.add(videoTagPayload.copyOfRange(pos, pos + ppsLen))
                    hasPps = true
                }
                pos += ppsLen
            }

            if (!hasSps || !hasPps) return null

            var totalBytes = 0
            for (nalu in nalus) {
                totalBytes += 4 + nalu.size
            }
            val out = ByteArray(totalBytes)
            var writeIdx = 0
            for (nalu in nalus) {
                val len = nalu.size
                out[writeIdx] = ((len ushr 24) and 0xFF).toByte()
                out[writeIdx + 1] = ((len ushr 16) and 0xFF).toByte()
                out[writeIdx + 2] = ((len ushr 8) and 0xFF).toByte()
                out[writeIdx + 3] = (len and 0xFF).toByte()
                System.arraycopy(nalu, 0, out, writeIdx + 4, len)
                writeIdx += 4 + len
            }
            return out
        }

        internal fun prependAvcInBandNalUnits(tag: FlvTag, inBandPrefix: ByteArray): FlvTag {
            if (inBandPrefix.isEmpty() || tag.raw.size < 11 + 5 + 4) return tag
            val oldDataSize = tag.raw.size - 15
            val newDataSize = oldDataSize + inBandPrefix.size
            if (newDataSize > MAX_FLV_TAG_DATA_SIZE) return tag

            val newRaw = ByteArray(11 + newDataSize + 4)
            // Copy 11-byte FLV tag header + 5-byte [frameType|codecId, packetType=1, compositionTime(3)]
            System.arraycopy(tag.raw, 0, newRaw, 0, 16)

            // Update 24-bit big-endian FLV tag dataSize
            newRaw[1] = ((newDataSize ushr 16) and 0xFF).toByte()
            newRaw[2] = ((newDataSize ushr 8) and 0xFF).toByte()
            newRaw[3] = (newDataSize and 0xFF).toByte()

            // Insert [4-byte len][SPS][4-byte len][PPS] immediately before keyframe NALUs
            System.arraycopy(inBandPrefix, 0, newRaw, 16, inBandPrefix.size)

            // Copy original keyframe NALU payload bytes
            val existingNaluBytes = oldDataSize - 5
            if (existingNaluBytes > 0) {
                System.arraycopy(tag.raw, 16, newRaw, 16 + inBandPrefix.size, existingNaluBytes)
            }

            // Update trailing 32-bit big-endian PreviousTagSize (= 11 + newDataSize)
            val prevTagSize = 11 + newDataSize
            val trailerOffset = 11 + newDataSize
            newRaw[trailerOffset] = ((prevTagSize ushr 24) and 0xFF).toByte()
            newRaw[trailerOffset + 1] = ((prevTagSize ushr 16) and 0xFF).toByte()
            newRaw[trailerOffset + 2] = ((prevTagSize ushr 8) and 0xFF).toByte()
            newRaw[trailerOffset + 3] = (prevTagSize and 0xFF).toByte()

            return FlvTag(
                raw = newRaw,
                type = tag.type,
                timestampMs = tag.timestampMs,
                ptsMs = tag.ptsMs,
                isKeyframe = tag.isKeyframe,
                isSequenceHeader = tag.isSequenceHeader
            )
        }
    }
}
