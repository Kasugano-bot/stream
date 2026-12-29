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
    // A 2K keyframe can regularly exceed 256 KiB. Reuse that capacity across
    // GOPs, while still shedding exceptional bursts and trimming on memory pressure.
    internal const val REUSABLE_BUFFER_BYTES = 1024 * 1024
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

/** Standard FLV codec IDs and enhanced RTMP FourCCs used by the live sources. */
internal enum class FlvVideoCodec {
    AVC, HEVC, AV1, VP9;

    companion object {
        fun read(raw: ByteArray, start: Int = 0, length: Int = raw.size - start): FlvVideoCodec? {
            if (length <= 15) return null
            val first = raw[start + 11].toInt() and 0xff
            if (first and 0x80 == 0) return when (first and 15) {
                7 -> AVC
                12 -> HEVC
                else -> null
            }
            if (length < 20) return null
            var code = 0
            for (i in 12..15) code = (code shl 8) or (raw[start + i].toInt() and 0xff)
            return when (code) {
                0x61766331 -> AVC // avc1
                0x68766331, 0x68657631 -> HEVC // hvc1, hev1
                0x61763031 -> AV1 // av01
                0x76703039 -> VP9 // vp09
                else -> null
            }
        }
    }
}

/**
 * Borrowed view of a complete FLV tag inside [FlvDemuxer]'s reusable backing buffer.
 * Valid only during the synchronous [FlvDemuxer.forEachNextTagSlice] callback; callers that need
 * to retain bytes across frames or pass them asynchronously MUST materialize via [toOwnedTag] or [copyRaw].
 */
class FlvTagSlice {
    var buffer: ByteArray = EMPTY_BYTES
        internal set
    var offset: Int = 0
        internal set
    var length: Int = 0
        internal set
    var type: Int = 0
        internal set
    var timestampMs: Long = 0L
        internal set
    var ptsMs: Long = 0L
        internal set
    var isKeyframe: Boolean = false
        internal set
    var isSequenceHeader: Boolean = false
        internal set

    fun toOwnedTag(): FlvTag = FlvTag(
        raw = copyRaw(),
        type = type,
        timestampMs = timestampMs,
        ptsMs = ptsMs,
        isKeyframe = isKeyframe,
        isSequenceHeader = isSequenceHeader
    )

    fun copyRaw(): ByteArray = buffer.copyOfRange(offset, offset + length)

    fun copyPayload(): ByteArray {
        if (length <= 15) return EMPTY_BYTES
        return buffer.copyOfRange(offset + 11, offset + length - 4)
    }

    internal companion object {
        val EMPTY_BYTES = ByteArray(0)
    }
}

/**
 * Synchronous callback receiving a borrowed FLV tag slice `[offset, offset + length)` inside [buffer].
 * Callers MUST NOT retain [buffer] past the return of [onTagSlice]; copy via `buffer.copyOfRange`
 * if the bytes need to outlive the callback.
 */
fun interface FlvTagSliceCallback {
    fun onTagSlice(
        buffer: ByteArray,
        offset: Int,
        length: Int,
        type: Int,
        timestampMs: Long,
        ptsMs: Long,
        isKeyframe: Boolean,
        isSequenceHeader: Boolean
    )
}

/**
 * Incremental FLV demuxer that first consumes the 9+4 byte FLV file header (or gracefully treats
 * headerless streams as raw tag streams) and yields complete `[11-byte header + data + 4-byte prevSize]` tags.
 */
class FlvDemuxer {
    private var buffer = ByteArray(64 * 1024)
    private var readPos = 0
    private var writePos = 0

    @PublishedApi
    internal val reusableSlice = FlvTagSlice()

    var headerDone: Boolean = false
        private set

    var headerBytes: ByteArray = FlvTagSlice.EMPTY_BYTES
        private set

    val pendingBytes: Int
        get() = writePos - readPos

    fun reset() {
        readPos = 0
        writePos = 0
        headerDone = false
        headerBytes = FlvTagSlice.EMPTY_BYTES
        clearSliceBufferRef()
        trimIfPossible()
    }

    fun releaseStorage() {
        buffer = FlvTagSlice.EMPTY_BYTES
        reset()
    }

    internal fun trimIfPossible(): Boolean {
        if (buffer.size <= INITIAL_BUFFER_BYTES) return true
        if (pendingBytes > INITIAL_BUFFER_BYTES) return false
        val next = ByteArray(INITIAL_BUFFER_BYTES)
        val unread = pendingBytes
        System.arraycopy(buffer, readPos, next, 0, unread)
        buffer = next
        readPos = 0
        writePos = unread
        return true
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
            FlvTagSlice.EMPTY_BYTES
        }
        readPos += totalHeaderLen
        if (readPos == writePos) {
            readPos = 0
            writePos = 0
        }
        headerDone = true
        return true
    }

    @PublishedApi
    internal fun parseNextTagIntoSlice(): Boolean {
        if (!skipHeader()) return false
        while (true) {
            val avail = pendingBytes
            if (avail < 3) return false

            val p = readPos
            // Guard against mid-stream resent 9+4 byte FLV file headers
            if (buffer[p] == 'F'.code.toByte() &&
                buffer[p + 1] == 'L'.code.toByte() &&
                buffer[p + 2] == 'V'.code.toByte()
            ) {
                if (avail < 9) return false
                val dataOffset = readUint32Be(buffer, p + 5).coerceIn(9L, 65_536L).toInt()
                val headerTotal = dataOffset + 4
                if (avail < headerTotal) return false
                readPos += headerTotal
                if (readPos == writePos) {
                    readPos = 0
                    writePos = 0
                }
                continue
            }

            if (avail < 11) return false
            val dataSize = ((buffer[p + 1].toInt() and 0xFF) shl 16) or
                ((buffer[p + 2].toInt() and 0xFF) shl 8) or
                (buffer[p + 3].toInt() and 0xFF)
            val total = 11 + dataSize + 4
            if (avail < total) return false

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

            reusableSlice.buffer = buffer
            reusableSlice.offset = p
            reusableSlice.length = total
            reusableSlice.type = type
            reusableSlice.timestampMs = ts
            reusableSlice.ptsMs = ts + cts
            reusableSlice.isKeyframe = keyframe
            reusableSlice.isSequenceHeader = sequenceHeader
            return true
        }
    }

    @PublishedApi
    internal fun consumeParsedTag(expectedStart: Int, total: Int) {
        if (readPos == expectedStart && writePos >= expectedStart + total) {
            readPos += total
            if (readPos == writePos) {
                readPos = 0
                writePos = 0
                shrinkIfOversized()
            } else if (buffer.size > FlvConstants.REUSABLE_BUFFER_BYTES && pendingBytes <= INITIAL_BUFFER_BYTES) {
                // A giant keyframe often shares a read with the next partial tag.
                // Such a stream need never reach zero pending bytes.
                trimIfPossible()
            } else if (readPos >= INITIAL_BUFFER_BYTES && readPos >= writePos / 2) {
                compact()
            }
        }
    }

    @PublishedApi
    internal fun clearSliceBufferRef() {
        reusableSlice.buffer = FlvTagSlice.EMPTY_BYTES
        reusableSlice.offset = 0
        reusableSlice.length = 0
    }

    /**
     * Zero-allocation iteration over all complete FLV tags currently buffered.
     * Advances [readPos] and compacts only AFTER [consumer] finishes reading the slice.
     */
    internal inline fun forEachNextTagSlice(consumer: (FlvTagSlice) -> Unit) {
        try {
            while (parseNextTagIntoSlice()) {
                val slice = reusableSlice
                val start = slice.offset
                val total = slice.length
                try {
                    consumer(slice)
                } finally {
                    consumeParsedTag(start, total)
                }
            }
        } finally {
            clearSliceBufferRef()
        }
    }

    fun nextTag(): FlvTag? {
        if (!parseNextTagIntoSlice()) return null
        val slice = reusableSlice
        val start = slice.offset
        val total = slice.length
        val owned = slice.toOwnedTag()
        consumeParsedTag(start, total)
        clearSliceBufferRef()
        return owned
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
        if (unread == 0) {
            shrinkIfOversized()
        }
    }

    private fun shrinkIfOversized() {
        if (readPos == 0 && writePos == 0 && buffer.size > FlvConstants.REUSABLE_BUFFER_BYTES) {
            buffer = ByteArray(INITIAL_BUFFER_BYTES)
        }
    }

    companion object {
        private const val INITIAL_BUFFER_BYTES = 64 * 1024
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

    fun observe(tag: FlvTag) = observe(tag.type, tag.timestampMs, tag.isSequenceHeader)

    fun observe(type: Int, timestampMs: Long, isSequenceHeader: Boolean) {
        if (isSequenceHeader) return
        when (type) {
            FlvConstants.TAG_VIDEO -> {
                lastVideoTs = timestampMs
                hasVideo = true
            }

            FlvConstants.TAG_AUDIO -> {
                lastAudioTs = timestampMs
                hasAudio = true
            }
        }
    }

    fun isAhead(tag: FlvTag): Boolean = isAhead(tag.type, tag.timestampMs)

    fun isAhead(type: Int, timestampMs: Long): Boolean = when (type) {
        FlvConstants.TAG_VIDEO -> !hasVideo || timestampMs > lastVideoTs
        FlvConstants.TAG_AUDIO -> !hasAudio || timestampMs > lastAudioTs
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

    fun apply(slice: FlvTagSlice) {
        if (!decided || shiftMs == 0L || slice.type != FlvConstants.TAG_AUDIO || slice.isSequenceHeader) {
            return
        }
        val shifted = (slice.timestampMs + shiftMs).coerceIn(0L, 0xFFFFFFFFL)
        slice.timestampMs = shifted
        slice.ptsMs = shifted
        if (slice.length >= 8) {
            val base = slice.offset
            slice.buffer[base + 4] = ((shifted ushr 16) and 0xFF).toByte()
            slice.buffer[base + 5] = ((shifted ushr 8) and 0xFF).toByte()
            slice.buffer[base + 6] = (shifted and 0xFF).toByte()
            slice.buffer[base + 7] = ((shifted ushr 24) and 0xFF).toByte()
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

    fun onMediaTagEmitted(tag: FlvTag) =
        onMediaTagEmitted(tag.type, tag.raw.size, tag.timestampMs, tag.isSequenceHeader)

    fun onMediaTagEmitted(type: Int, rawLength: Int, timestampMs: Long, isSequenceHeader: Boolean) {
        if (type != FlvConstants.TAG_VIDEO && type != FlvConstants.TAG_AUDIO) return
        val payloadBytes = (rawLength - 15).coerceAtLeast(0)
        if (payloadBytes > 0) {
            demuxedMediaBytes.addAndGet(payloadBytes.toLong())
        }
        if (isSequenceHeader) return

        when (type) {
            FlvConstants.TAG_VIDEO -> {
                hasObservedVideoTrack.set(true)
                demuxedVideoFrames.incrementAndGet()
                val prev = lastObservedVideoTsMs.getAndSet(timestampMs)
                if (prev >= 0L) {
                    val delta = timestampMs - prev
                    if (delta in 1L..1_000L) {
                        demuxedMediaDurationMs.addAndGet(delta)
                    }
                }
            }

            FlvConstants.TAG_AUDIO -> {
                val prev = lastObservedAudioTsMs.getAndSet(timestampMs)
                if (!hasObservedVideoTrack.get() && prev >= 0L) {
                    val delta = timestampMs - prev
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
    private val onTagEmitted: ((FlvTag) -> Unit)? = null,
    private val onTagSliceEmitted: FlvTagSliceCallback? = null,
    private val compactPlaybackGaps: Boolean = false
) {
    private class FlvBootstrapState(
        val flvHeaderBytes: ByteArray? = null,
        val scriptTagRaw: ByteArray? = null,
        val videoSeqHeaderTagRaw: ByteArray? = null,
        val audioSeqHeaderTagRaw: ByteArray? = null,
        val hasVideoTrack: Boolean = false,
        val hasAudioTrack: Boolean = false
    )

    val timeline = FlvTimeline()

    @Volatile
    private var bootstrapSnapshot: FlvBootstrapState = FlvBootstrapState()

    private var lastEmittedHeaderBytes: ByteArray? = null
    private var latestScriptTagRaw: ByteArray? = null
    private var latestVideoSeqHeaderTagRaw: ByteArray? = null
    private var latestAudioSeqHeaderTagRaw: ByteArray? = null
    private var bootstrapDirty: Boolean = false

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

    // Only the loader reads this counter. Headers, metadata and discarded interframes
    // must not reset the upstream renewal budget.
    internal var emittedMediaTags = 0L
        private set
    private var segmentTsOffsetMs: Long = 0L
    private var skippedOverlapKeyframes: Int = 0
    private val keyframes = FlvKeyframeHistory()
    private var lastKeyOffsetMs = 0L
    private var continuingMatchedGop = false

    // Keep the splice clock intact for replay matching and the recording tap. Only the
    // bytes sent to the playback extractor skip time for which there were no samples.
    private var checkPlaybackGap = false
    private var removedPlaybackMs = 0L
    private var lastPlaybackVideoMs = -1L
    private var lastPlaybackAudioMs = -1L
    private val playbackPrefix = ByteArray(8)

    private var lastVideoSeqHeaderConfig: ByteArray? = null
    private var lastAudioSeqHeaderConfig: ByteArray? = null
    private var pendingVideoSeqHeaderTag: FlvTag? = null
    private var pendingAudioSeqHeaderTag: FlvTag? = null
    private var pendingInBandAvcSpsPps: ByteArray? = null

    var waitingKeyframe: Boolean = false
        private set

    var segmentIndex: Int = 0
        private set

    @Volatile private var trimRequested = false

    internal fun requestBufferTrim() {
        trimRequested = true
    }

    /** Only the loader may move a partial tag, and only between reads. */
    internal fun trimBuffersIfRequested(): Boolean {
        if (!trimRequested) return false
        trimRequested = !demuxer.trimIfPossible()
        return true
    }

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
        val snap = bootstrapSnapshot
        return FlvTapBootstrap(
            sourceGeneration = sourceGeneration,
            flvHeaderBytes = snap.flvHeaderBytes,
            scriptTagRaw = snap.scriptTagRaw,
            videoSeqHeaderTagRaw = snap.videoSeqHeaderTagRaw,
            audioSeqHeaderTagRaw = snap.audioSeqHeaderTagRaw,
            hasVideoTrack = snap.hasVideoTrack,
            hasAudioTrack = snap.hasAudioTrack
        )
    }

    private fun publishBootstrapSnapshotIfDirty() {
        if (!bootstrapDirty) return
        bootstrapDirty = false
        val header = lastEmittedHeaderBytes
        val script = latestScriptTagRaw
        val videoSeq = latestVideoSeqHeaderTagRaw
        val audioSeq = latestAudioSeqHeaderTagRaw
        val headerFlags = header?.getOrNull(4)?.toInt() ?: 0
        bootstrapSnapshot = FlvBootstrapState(
            flvHeaderBytes = header,
            scriptTagRaw = script,
            videoSeqHeaderTagRaw = videoSeq,
            audioSeqHeaderTagRaw = audioSeq,
            hasVideoTrack = timeline.hasVideo || videoSeq != null || (headerFlags and FLV_HEADER_FLAG_VIDEO) != 0,
            hasAudioTrack = timeline.hasAudio || audioSeq != null || (headerFlags and FLV_HEADER_FLAG_AUDIO) != 0
        )
    }

    private fun publishHeader(header: ByteArray) {
        val snapshot = header.copyOf()
        lastEmittedHeaderBytes = snapshot
        bootstrapDirty = true
        publishBootstrapSnapshotIfDirty()
        onHeaderEmitted?.invoke(snapshot)
    }

    private fun observeTimelineTag(tag: FlvTag) {
        observeTimelineTag(tag.type, tag.timestampMs, tag.isSequenceHeader)
    }

    private fun observeTimelineTag(type: Int, timestampMs: Long, isSequenceHeader: Boolean) {
        val prevHasVideo = timeline.hasVideo
        val prevHasAudio = timeline.hasAudio
        timeline.observe(type, timestampMs, isSequenceHeader)
        if (timeline.hasVideo != prevHasVideo || timeline.hasAudio != prevHasAudio) {
            bootstrapDirty = true
        }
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
        continuingMatchedGop = false
        segmentTsOffsetMs = 0L
        pendingVideoSeqHeaderTag = null
        pendingAudioSeqHeaderTag = null
        pendingInBandAvcSpsPps = null
        checkPlaybackGap = compactPlaybackGaps && emittedMediaTags > 0L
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
        try {
            drainDeferredFlushBuffer(out)
            if (!headerWritten && pendingHeaderBytes != null) {
                commitProbedHeaderAndTags(out)
            }
            val norm = normalizer
            if (norm != null && !norm.decided && norm.pendingTags.isNotEmpty()) {
                norm.forceDecide()
                flushNormalizedPending(norm, out)
            }
        } finally {
            publishBootstrapSnapshotIfDirty()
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
        try {
            drainDeferredFlushBuffer(out)
            if (length <= 0) return

            if (!continuation) {
                processFirstSegmentInternal(chunk, offset, length, out, normalizer)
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

            demuxer.forEachNextTagSlice { slice ->
                normalizer?.apply(slice)

                if (slice.type == FlvConstants.TAG_SCRIPT) {
                    latestScriptTagRaw = slice.copyRaw()
                    bootstrapDirty = true
                    return@forEachNextTagSlice
                }

            if (slice.isSequenceHeader) {
                handleContinuationSequenceHeader(slice)
                return@forEachNextTagSlice
            }

            val hasMediaHistory = timeline.hasVideo || timeline.hasAudio
            if (waitingKeyframe) {
                if (!hasMediaHistory) {
                    val expectsVideo = lastVideoSeqHeaderConfig != null || pendingVideoSeqHeaderTag != null
                    val firstFrameReady = (slice.type == FlvConstants.TAG_VIDEO && slice.isKeyframe) ||
                        (slice.type == FlvConstants.TAG_AUDIO && !expectsVideo)
                    if (!firstFrameReady) return@forEachNextTagSlice
                    segmentTsOffsetMs = 0L
                    waitingKeyframe = false
                } else {
                    val isCandidateUngate = if (timeline.hasVideo) {
                        slice.type == FlvConstants.TAG_VIDEO && slice.isKeyframe
                    } else {
                        (slice.type == FlvConstants.TAG_VIDEO && slice.isKeyframe) ||
                            slice.type == FlvConstants.TAG_AUDIO
                    }
                    if (!isCandidateUngate) return@forEachNextTagSlice

                    val refLastTs = if (timeline.hasVideo) timeline.lastVideoTs else timeline.lastAudioTs
                    val rawTs = slice.timestampMs
                    val isTimestampResetToZero = rawTs == 0L ||
                        (refLastTs > RESET_TO_ZERO_MAX_RAW_TS_MS && rawTs <= RESET_TO_ZERO_MAX_RAW_TS_MS)

                    // The renewed connection may replay several GOPs, not just the last one.
                    // Match before rewriting timestamps or forwarding anything to the recording tap.
                    if (slice.type == FlvConstants.TAG_VIDEO && rawTs > RESET_TO_ZERO_MAX_RAW_TS_MS &&
                        pendingVideoSeqHeaderTag == null && rawTs + lastKeyOffsetMs <= refLastTs
                    ) {
                        val signature = keyframes.fingerprint(
                            slice.buffer, latestVideoSeqHeaderTagRaw, slice.offset, slice.length
                        )
                        when (keyframes.match(rawTs, signature)) {
                            FlvKeyframeHistory.Match.EARLIER -> return@forEachNextTagSlice
                            FlvKeyframeHistory.Match.LATEST -> {
                                segmentTsOffsetMs = lastKeyOffsetMs
                                continuingMatchedGop = true
                                waitingKeyframe = false
                                return@forEachNextTagSlice
                            }
                            FlvKeyframeHistory.Match.NONE -> Unit
                        }
                    }

                    when {
                        // Case A — Ahead within normal continuous window: same CDN epoch, strictly ahead!
                        rawTs > refLastTs && rawTs <= refLastTs + CONTINUOUS_AHEAD_WINDOW_MS -> {
                            segmentTsOffsetMs = 0L
                            waitingKeyframe = false
                        }

                        // Case B — Small same-epoch GOP overlap (distinguished from reset-to-0 stream):
                        // skip at most 1 overlapping keyframe so if the next burst keyframe is > refLastTs, 0 shift is needed.
                        !isTimestampResetToZero && pendingVideoSeqHeaderTag == null &&
                            rawTs in (refLastTs - OVERLAP_WINDOW_MS)..refLastTs &&
                            skippedOverlapKeyframes < 1 -> {
                            skippedOverlapKeyframes += 1
                            return@forEachNextTagSlice
                        }

                        // Case C — Timestamp reset to 0, cross-CDN clock lag/jump, or 2nd keyframe after overlap:
                        // ungate immediately and rebase onto continuous monotonic timeline anchored to max(video, audio)!
                        else -> {
                            val maxTimelineTs = maxOf(timeline.lastVideoTs, timeline.lastAudioTs)
                            segmentTsOffsetMs = (maxTimelineTs + REBASE_STEP_MS) - rawTs
                            keyframes.clear()
                            waitingKeyframe = false
                        }
                    }
                }
            } else {
                if (slice.type == FlvConstants.TAG_VIDEO && !timeline.hasVideo && !slice.isKeyframe) {
                    return@forEachNextTagSlice
                }
                val projected = slice.timestampMs + segmentTsOffsetMs
                if ((segmentTsOffsetMs == 0L || continuingMatchedGop) && !timeline.isAhead(slice.type, projected)) {
                    val trackLastTs = when (slice.type) {
                        FlvConstants.TAG_VIDEO -> timeline.lastVideoTs
                        FlvConstants.TAG_AUDIO -> timeline.lastAudioTs
                        else -> 0L
                    }
                    if (projected >= trackLastTs - OVERLAP_WINDOW_MS) {
                        // Drop residual overlapping pre-keyframe audio/video tag from same epoch
                        return@forEachNextTagSlice
                    }
                }
            }

            val hasTrack = when (slice.type) {
                FlvConstants.TAG_VIDEO -> timeline.hasVideo
                FlvConstants.TAG_AUDIO -> timeline.hasAudio
                else -> false
            }
            val trackLastTs = when (slice.type) {
                FlvConstants.TAG_VIDEO -> timeline.lastVideoTs
                FlvConstants.TAG_AUDIO -> timeline.lastAudioTs
                else -> 0L
            }

            var projectedTs = slice.timestampMs + segmentTsOffsetMs
            if (hasTrack && projectedTs < trackLastTs - OVERLAP_WINDOW_MS) {
                // Mid-segment upstream reset timestamps backward by > 10s relative to track's last timestamp
                val maxTimelineTs = maxOf(timeline.lastVideoTs, timeline.lastAudioTs)
                segmentTsOffsetMs = (maxTimelineTs + REBASE_STEP_MS) - slice.timestampMs
                keyframes.clear()
                continuingMatchedGop = false
                projectedTs = slice.timestampMs + segmentTsOffsetMs
            }

            var outTs = projectedTs.coerceIn(0L, 0xFFFFFFFFL)
            if (slice.type == FlvConstants.TAG_VIDEO && timeline.hasVideo && outTs <= timeline.lastVideoTs) {
                outTs = (timeline.lastVideoTs + 1L).coerceAtMost(0xFFFFFFFFL)
            } else if (slice.type == FlvConstants.TAG_AUDIO && timeline.hasAudio && outTs <= timeline.lastAudioTs) {
                outTs = (timeline.lastAudioTs + 1L).coerceAtMost(0xFFFFFFFFL)
            }

            if (outTs != slice.timestampMs) {
                rewriteTagTimestamp(slice, outTs)
            }

            // A matched GOP can open the gate on a replayed keyframe. Wait for the first
            // retained media tag, then apply its adjustment to any preceding codec config too.
            if (checkPlaybackGap && slice.length > 15 &&
                (slice.type == FlvConstants.TAG_VIDEO || slice.type == FlvConstants.TAG_AUDIO)
            ) {
                checkPlaybackGap = false
                val step = outTs - removedPlaybackMs - maxOf(lastPlaybackVideoMs, lastPlaybackAudioMs)
                if (step > MAX_PLAYBACK_HANDOVER_STEP_MS) removedPlaybackMs += step - REBASE_STEP_MS
            }
            emitPendingSequenceHeaderBeforeMediaTagIfNeeded(slice.type, outTs, out)

            val inBandPrefix = pendingInBandAvcSpsPps
            if (inBandPrefix != null && slice.type == FlvConstants.TAG_VIDEO && slice.isKeyframe) {
                pendingInBandAvcSpsPps = null
                if (isStandardAvcNaluPacket(slice.buffer, slice.offset, slice.length)) {
                    val rewritten = prependAvcInBandNalUnits(slice.toOwnedTag(), inBandPrefix)
                    observeTimelineTag(rewritten)
                    writeEmittedTag(rewritten, out)
                    return@forEachNextTagSlice
                }
            }

            observeTimelineTag(slice.type, slice.timestampMs, slice.isSequenceHeader)
            writeEmittedTagSlice(slice, out)
        }

        if (demuxer.pendingBytes > FlvConstants.MAX_PENDING_BYTES) {
            demuxer.reset()
        }
        } finally {
            publishBootstrapSnapshotIfDirty()
        }
    }

    fun processChunkToBytes(chunk: ByteArray, offset: Int = 0, length: Int = chunk.size - offset): ByteArray {
        val baos = ByteArrayOutputStream(length.coerceAtLeast(64))
        processChunk(chunk, offset, length, baos)
        return baos.toByteArray()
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
                    publishHeader(hdr)
                } else {
                    // Track-discovery probe path (e.g. Huya TX/HS flags = 0x01, 0x04, or 0x00)
                    pendingHeaderBytes = hdr.copyOf()
                }
            } else {
                headerWritten = true
                out.write(hdr)
                hasEmittedOutput = true
                publishHeader(hdr)
            }
        }

        demuxer.forEachNextTagSlice { slice ->
            if (!headerWritten) {
                bufferTagForHeaderProbe(slice.toOwnedTag(), out)
                return@forEachNextTagSlice
            }
            emitFirstSegmentSliceAfterHeader(slice, out, norm)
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
        publishHeader(patchedHeader)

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

    private fun emitFirstSegmentSliceAfterHeader(
        slice: FlvTagSlice,
        out: OutputStream,
        norm: FlvAvSyncNormalizer?
    ) {
        if (norm == null) {
            recordEmittedSequenceHeaderIfPresent(slice)
            observeTimelineTag(slice.type, slice.timestampMs, slice.isSequenceHeader)
            writeEmittedTagSlice(slice, out)
            return
        }
        if (!norm.decided) {
            val owned = slice.toOwnedTag()
            norm.pendingTags.add(owned)
            norm.pendingBytes += owned.raw.size
            if (norm.observe(owned)) {
                flushNormalizedPending(norm, out)
                return
            }
            if (norm.pendingBytes > FlvConstants.AV_SYNC_PENDING_MAX_BYTES) {
                norm.forceDecide()
                flushNormalizedPending(norm, out)
            }
            return
        }
        norm.apply(slice)
        recordEmittedSequenceHeaderIfPresent(slice)
        observeTimelineTag(slice.type, slice.timestampMs, slice.isSequenceHeader)
        writeEmittedTagSlice(slice, out)
    }

    private fun emitFirstSegmentTagAfterHeader(
        tag: FlvTag,
        out: OutputStream,
        norm: FlvAvSyncNormalizer?
    ) {
        if (norm == null) {
            recordEmittedSequenceHeaderIfPresent(tag)
            observeTimelineTag(tag)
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
        observeTimelineTag(tag)
        writeEmittedTag(tag, out)
    }

    private fun flushNormalizedPending(norm: FlvAvSyncNormalizer, out: OutputStream) {
        for (pending in norm.pendingTags) {
            norm.apply(pending)
            recordEmittedSequenceHeaderIfPresent(pending)
            observeTimelineTag(pending)
            writeEmittedTag(pending, out)
        }
        norm.pendingTags.clear()
        norm.pendingBytes = 0
    }

    private fun writeEmittedTag(tag: FlvTag, out: OutputStream) {
        writeEmittedTagBytes(
            buffer = tag.raw,
            offset = 0,
            length = tag.raw.size,
            type = tag.type,
            timestampMs = tag.timestampMs,
            ptsMs = tag.ptsMs,
            isKeyframe = tag.isKeyframe,
            isSequenceHeader = tag.isSequenceHeader,
            ownedTag = tag,
            out = out
        )
    }

    private fun writeEmittedTagSlice(slice: FlvTagSlice, out: OutputStream) {
        writeEmittedTagBytes(
            buffer = slice.buffer,
            offset = slice.offset,
            length = slice.length,
            type = slice.type,
            timestampMs = slice.timestampMs,
            ptsMs = slice.ptsMs,
            isKeyframe = slice.isKeyframe,
            isSequenceHeader = slice.isSequenceHeader,
            ownedTag = null,
            out = out
        )
    }

    private fun writeEmittedTagBytes(
        buffer: ByteArray,
        offset: Int,
        length: Int,
        type: Int,
        timestampMs: Long,
        ptsMs: Long,
        isKeyframe: Boolean,
        isSequenceHeader: Boolean,
        ownedTag: FlvTag?,
        out: OutputStream
    ) {
        if (type == FlvConstants.TAG_SCRIPT) {
            latestScriptTagRaw = buffer.copyOfRange(offset, offset + length)
            bootstrapDirty = true
        }
        telemetryCounters?.onMediaTagEmitted(type, length, timestampMs, isSequenceHeader)
        val mediaTrack = length > 15 && (type == FlvConstants.TAG_AUDIO || type == FlvConstants.TAG_VIDEO)
        if (compactPlaybackGaps && mediaTrack) {
            writePlaybackTag(buffer, offset, length, type, timestampMs, isSequenceHeader, out)
        } else {
            out.write(buffer, offset, length)
        }
        if (type == FlvConstants.TAG_VIDEO && !isSequenceHeader && isKeyframe && length > 15) {
            lastKeyOffsetMs = segmentTsOffsetMs
            keyframes.record(
                timestampMs - segmentTsOffsetMs,
                keyframes.fingerprint(buffer, latestVideoSeqHeaderTagRaw, offset, length)
            )
        }
        if (!isSequenceHeader && mediaTrack) {
            emittedMediaTags++
        }
        hasEmittedOutput = true
        // attachFlvTap publishes its listener before reading our snapshot. Publish the
        // config before reading that listener so a mid-chunk attach cannot miss both.
        publishBootstrapSnapshotIfDirty()
        onTagSliceEmitted?.onTagSlice(
            buffer = buffer,
            offset = offset,
            length = length,
            type = type,
            timestampMs = timestampMs,
            ptsMs = ptsMs,
            isKeyframe = isKeyframe,
            isSequenceHeader = isSequenceHeader
        )
        onTagEmitted?.let { cb ->
            cb(
                ownedTag ?: FlvTag(
                    raw = buffer.copyOfRange(offset, offset + length),
                    type = type,
                    timestampMs = timestampMs,
                    ptsMs = ptsMs,
                    isKeyframe = isKeyframe,
                    isSequenceHeader = isSequenceHeader
                )
            )
        }
    }

    private fun writePlaybackTag(
        buffer: ByteArray, offset: Int, length: Int, type: Int, timestampMs: Long,
        isSequenceHeader: Boolean, out: OutputStream
    ) {
        val video = type == FlvConstants.TAG_VIDEO
        val playbackMs = if (removedPlaybackMs == 0L) {
            out.write(buffer, offset, length)
            timestampMs
        } else {
            // Interleaved audio may predate the first retained video DTS. Clamp just
            // that track until it catches up, without changing the common offset or CTS.
            val last = if (video) lastPlaybackVideoMs else lastPlaybackAudioMs
            val dts = maxOf(timestampMs - removedPlaybackMs, last + 1L).coerceAtMost(0xFFFFFFFFL)
            System.arraycopy(buffer, offset, playbackPrefix, 0, 4)
            writeTimestamp(playbackPrefix, 0, dts)
            out.write(playbackPrefix, 0, playbackPrefix.size)
            out.write(buffer, offset + playbackPrefix.size, length - playbackPrefix.size)
            dts
        }
        if (!isSequenceHeader) {
            if (video) lastPlaybackVideoMs = playbackMs else lastPlaybackAudioMs = playbackMs
        }
    }

    private fun updateVideoConfig(config: ByteArray) {
        // Some CDNs repeat an identical decoder configuration before every keyframe.
        if (!config.contentEquals(lastVideoSeqHeaderConfig)) keyframes.clear()
        lastVideoSeqHeaderConfig = config
    }

    private fun recordEmittedSequenceHeaderIfPresent(tag: FlvTag) {
        if (!tag.isSequenceHeader) return
        val config = extractTagPayload(tag)
        val rawCopy = tag.raw.copyOf()
        when (tag.type) {
            FlvConstants.TAG_VIDEO -> {
                updateVideoConfig(config)
                latestVideoSeqHeaderTagRaw = rawCopy
                bootstrapDirty = true
            }

            FlvConstants.TAG_AUDIO -> {
                lastAudioSeqHeaderConfig = config
                latestAudioSeqHeaderTagRaw = rawCopy
                bootstrapDirty = true
            }
        }
    }

    private fun recordEmittedSequenceHeaderIfPresent(slice: FlvTagSlice) {
        if (!slice.isSequenceHeader) return
        val config = slice.copyPayload()
        val rawCopy = slice.copyRaw()
        when (slice.type) {
            FlvConstants.TAG_VIDEO -> {
                updateVideoConfig(config)
                latestVideoSeqHeaderTagRaw = rawCopy
                bootstrapDirty = true
            }

            FlvConstants.TAG_AUDIO -> {
                lastAudioSeqHeaderConfig = config
                latestAudioSeqHeaderTagRaw = rawCopy
                bootstrapDirty = true
            }
        }
    }

    private fun handleContinuationSequenceHeader(slice: FlvTagSlice) {
        val config = slice.copyPayload()
        when (slice.type) {
            FlvConstants.TAG_VIDEO -> {
                val prev = lastVideoSeqHeaderConfig
                if (prev == null) {
                    latestVideoSeqHeaderTagRaw = slice.copyRaw()
                    bootstrapDirty = true
                    pendingVideoSeqHeaderTag = slice.toOwnedTag()
                    pendingInBandAvcSpsPps = null
                } else if (!config.contentEquals(prev)) {
                    pendingVideoSeqHeaderTag = slice.toOwnedTag()
                    pendingInBandAvcSpsPps = parseAvcInBandSpsPps(config)
                } else {
                    pendingVideoSeqHeaderTag = null
                    pendingInBandAvcSpsPps = null
                }
            }

            FlvConstants.TAG_AUDIO -> {
                val prev = lastAudioSeqHeaderConfig
                if (prev == null) {
                    latestAudioSeqHeaderTagRaw = slice.copyRaw()
                    bootstrapDirty = true
                    pendingAudioSeqHeaderTag = slice.toOwnedTag()
                } else if (!config.contentEquals(prev)) {
                    pendingAudioSeqHeaderTag = slice.toOwnedTag()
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
                updateVideoConfig(extractTagPayload(seqTag))
                latestVideoSeqHeaderTagRaw = seqTag.raw.copyOf()
                bootstrapDirty = true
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
                bootstrapDirty = true
                writeEmittedTag(seqTag, out)
            }
        }
    }

    private fun rewriteTagTimestamp(tag: FlvTag, outTs: Long) {
        val ctsDelta = tag.ptsMs - tag.timestampMs
        tag.timestampMs = outTs
        tag.ptsMs = outTs + ctsDelta
        if (tag.raw.size >= 8) writeTimestamp(tag.raw, 0, outTs)
    }

    private fun rewriteTagTimestamp(slice: FlvTagSlice, outTs: Long) {
        val ctsDelta = slice.ptsMs - slice.timestampMs
        slice.timestampMs = outTs
        slice.ptsMs = outTs + ctsDelta
        if (slice.length >= 8) writeTimestamp(slice.buffer, slice.offset, outTs)
    }

    private fun writeTimestamp(buffer: ByteArray, base: Int, outTs: Long) {
        buffer[base + 4] = ((outTs ushr 16) and 0xFF).toByte()
        buffer[base + 5] = ((outTs ushr 8) and 0xFF).toByte()
        buffer[base + 6] = (outTs and 0xFF).toByte()
        buffer[base + 7] = ((outTs ushr 24) and 0xFF).toByte()
    }

    companion object {
        private const val FLV_HEADER_FLAG_VIDEO = 0x01
        private const val FLV_HEADER_FLAG_AUDIO = 0x04
        private const val FLV_HEADER_FLAGS_AV = FLV_HEADER_FLAG_VIDEO or FLV_HEADER_FLAG_AUDIO
        private const val HEADER_PROBE_MAX_SINGLE_TRACK_FRAMES = 8
        private const val HEADER_PROBE_MAX_SPAN_MS = 250L
        private const val HEADER_PROBE_MAX_BYTES = 2 * 1024 * 1024

        private const val CONTINUOUS_AHEAD_WINDOW_MS = 12_000L
        private const val MAX_PLAYBACK_HANDOVER_STEP_MS = 500L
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

        internal fun isStandardAvcNaluPacket(tag: FlvTag): Boolean =
            isStandardAvcNaluPacket(tag.raw, 0, tag.raw.size)

        internal fun isStandardAvcNaluPacket(buffer: ByteArray, offset: Int, length: Int): Boolean {
            if (length < 11 + 5 + 4) return false
            val first = buffer[offset + 11].toInt() and 0xFF
            val packetType = buffer[offset + 12].toInt() and 0xFF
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
