package io.github.kasuganobot.stream.recorder

import io.github.kasuganobot.stream.core.media.HlsPlaylistParser
import io.github.kasuganobot.stream.core.platform.FlvStreamTapListener
import io.github.kasuganobot.stream.core.platform.FlvTapBootstrap
import io.github.kasuganobot.stream.core.platform.HlsPublishedSegmentPartSpec
import io.github.kasuganobot.stream.core.platform.HlsStreamTapListener
import io.github.kasuganobot.stream.core.platform.HlsTapByteRange
import io.github.kasuganobot.stream.core.platform.HlsTappedSegment
import io.github.kasuganobot.stream.player.FlvConstants
import io.github.kasuganobot.stream.player.HlsStreamTapHub
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import java.util.TreeMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

private val RECORDER_MONOTONIC_ORIGIN_NS: Long = System.nanoTime()

internal fun recorderMonotonicMs(): Long =
    ((System.nanoTime() - RECORDER_MONOTONIC_ORIGIN_NS) / 1_000_000L) + 1_000L

internal sealed interface FlvTapEvent {
    class SourceReset(val bootstrap: FlvTapBootstrap) : FlvTapEvent
    class FlvHeader(val sourceGeneration: Long, val headerBytes: ByteArray) : FlvTapEvent
    class Tag(
        val sourceGeneration: Long,
        val raw: ByteArray,
        val type: Int,
        val timestampMs: Long,
        val ptsMs: Long,
        val isKeyframe: Boolean,
        val isSequenceHeader: Boolean,
        val accountedBytes: Int,
        val attemptCommittedMediaBytes: AtomicLong? = null,
        val segmentIndex: Int = 0
    ) : FlvTapEvent {
        private val bytesReleased = AtomicBoolean(false)

        fun claimAccountedBytesForRelease(): Long =
            if (accountedBytes > 0 && bytesReleased.compareAndSet(false, true)) {
                accountedBytes.toLong()
            } else {
                0L
            }
    }

    class SyncBarrier(
        val done: CompletableDeferred<Unit> = CompletableDeferred()
    ) : FlvTapEvent

    class TapDetached(val reason: String) : FlvTapEvent
}

/**
 * Non-blocking bounded FLV tap event queue bridging Media3's loader thread to [LiveStreamRecorder]'s
 * disk writer coroutine.
 *
 * Control events ([FlvTapEvent.SourceReset], [FlvTapEvent.FlvHeader], `TAG_SCRIPT`, sequence headers,
 * and [FlvTapEvent.TapDetached]) bypass the media byte cap so codec configuration is NEVER lost, while
 * regular media tags are bounded by [MAX_FLV_TAP_QUEUE_BYTES] (`6 MiB`) and [MAX_FLV_TAP_QUEUE_TAGS]
 * (`512` tags) so a stalled disk can never stall playback or OOM the process.
 */
internal class FlvTapEventQueue(
    private val maxMediaBytes: Long = MAX_FLV_TAP_QUEUE_BYTES,
    private val maxMediaTags: Int = MAX_FLV_TAP_QUEUE_TAGS,
    @Volatile var onLateEventAfterClose: (() -> Unit)? = null,
    @Volatile var onEventUndelivered: ((FlvTapEvent) -> Unit)? = null
) : FlvStreamTapListener {

    private val closeLock = Any()
    private val closed = AtomicBoolean(false)
    private val queuedMediaBytes = AtomicLong(0L)
    private val queuedMediaTags = AtomicInteger(0)
    // Producer order is significant. A consumer-side flag can invalidate good tags
    // still queued before the drop, then unlock on a keyframe *before* the hole.
    private var videoNeedsKeyframe = false
    private val overflowDropped = AtomicBoolean(false)
    private val undeliveredDropped = AtomicBoolean(false)
    val detached = AtomicBoolean(false)
    val lastMediaArrivalAtMs = AtomicLong(0L)

    val channel: Channel<FlvTapEvent> = Channel(
        capacity = Channel.UNLIMITED,
        onUndeliveredElement = { ev -> handleUndeliveredEvent(ev) }
    )

    internal val currentQueuedMediaBytes: Long
        get() = queuedMediaBytes.get()

    internal val currentQueuedMediaTags: Int
        get() = queuedMediaTags.get()

    private fun handleUndeliveredEvent(ev: FlvTapEvent) {
        releaseEventAccounting(ev)
        if (ev is FlvTapEvent.Tag && ev.accountedBytes > 0) {
            undeliveredDropped.set(true)
            onEventUndelivered?.invoke(ev)
        }
    }

    private fun releaseEventAccounting(event: FlvTapEvent) {
        if (event is FlvTapEvent.Tag) {
            val released = event.claimAccountedBytesForRelease()
            if (released > 0L) {
                queuedMediaBytes.addAndGet(-released)
                queuedMediaTags.decrementAndGet()
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun receiveOrTimeout(timeoutMs: Long): FlvTapEvent? {
        if (timeoutMs <= 0L) {
            return channel.tryReceive().getOrNull()
        }
        return select {
            channel.onReceiveCatching { result ->
                result.getOrNull()
            }
            onTimeout(timeoutMs) {
                null
            }
        }
    }

    fun markClosed() {
        synchronized(closeLock) {
            closed.set(true)
        }
    }

    override fun onSourceReset(bootstrap: FlvTapBootstrap) {
        synchronized(closeLock) {
            if (closed.get()) return
            channel.trySend(FlvTapEvent.SourceReset(bootstrap))
        }
    }

    override fun onFlvHeader(sourceGeneration: Long, headerBytes: ByteArray) {
        synchronized(closeLock) {
            if (closed.get()) return
            channel.trySend(FlvTapEvent.FlvHeader(sourceGeneration, headerBytes))
        }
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
    ) = enqueueTag(sourceGeneration, raw.size, type, timestampMs, ptsMs, isKeyframe,
        isSequenceHeader, segmentIndex) { raw }

    override fun onFlvTagSlice(
        sourceGeneration: Long, buffer: ByteArray, offset: Int, length: Int,
        type: Int, timestampMs: Long, ptsMs: Long, isKeyframe: Boolean,
        isSequenceHeader: Boolean, segmentIndex: Int
    ) = enqueueTag(sourceGeneration, length, type, timestampMs, ptsMs, isKeyframe,
        isSequenceHeader, segmentIndex) { buffer.copyOfRange(offset, offset + length) }

    private inline fun enqueueTag(
        sourceGeneration: Long, byteLen: Int, type: Int, timestampMs: Long,
        ptsMs: Long, isKeyframe: Boolean, isSequenceHeader: Boolean, segmentIndex: Int,
        ownedBytes: () -> ByteArray
    ) {
        if (byteLen <= 0) return
        val isControlTag = isSequenceHeader || type == FlvConstants.TAG_SCRIPT
        var lateAfterClose = false
        synchronized(closeLock) {
            if (closed.get()) {
                lateAfterClose = !isControlTag
            } else if (isControlTag) {
                channel.trySend(
                    FlvTapEvent.Tag(
                        sourceGeneration = sourceGeneration,
                        raw = ownedBytes(),
                        segmentIndex = segmentIndex,
                        type = type,
                        timestampMs = timestampMs,
                        ptsMs = ptsMs,
                        isKeyframe = isKeyframe,
                        isSequenceHeader = isSequenceHeader,
                        accountedBytes = 0
                    )
                )
            } else {
                val video = type == FlvConstants.TAG_VIDEO
                if (video && videoNeedsKeyframe && !isKeyframe) return
                val afterBytes = queuedMediaBytes.addAndGet(byteLen.toLong())
                val afterTags = queuedMediaTags.incrementAndGet()
                if (afterBytes > maxMediaBytes || afterTags > maxMediaTags) {
                    queuedMediaBytes.addAndGet(-byteLen.toLong())
                    queuedMediaTags.decrementAndGet()
                    overflowDropped.set(true)
                    if (video) videoNeedsKeyframe = true
                } else {
                    val event = FlvTapEvent.Tag(
                        sourceGeneration = sourceGeneration,
                        raw = ownedBytes(),
                        segmentIndex = segmentIndex,
                        type = type,
                        timestampMs = timestampMs,
                        ptsMs = ptsMs,
                        isKeyframe = isKeyframe,
                        isSequenceHeader = false,
                        accountedBytes = byteLen
                    )
                    if (!channel.trySend(event).isSuccess) {
                        releaseEventAccounting(event)
                    } else {
                        if (video) videoNeedsKeyframe = false
                        lastMediaArrivalAtMs.set(recorderMonotonicMs())
                    }
                }
            }
        }
        if (lateAfterClose) {
            onLateEventAfterClose?.invoke()
        }
    }

    override fun onTapDetached(reason: String) {
        detached.set(true)
        channel.trySend(FlvTapEvent.TapDetached(reason))
    }

    fun onEventConsumed(event: FlvTapEvent) {
        releaseEventAccounting(event)
    }

    fun consumeOverflowDropped(): Boolean = overflowDropped.getAndSet(false)

    fun consumeUndeliveredDropped(): Boolean = undeliveredDropped.getAndSet(false)

    companion object {
        const val MAX_FLV_TAP_QUEUE_BYTES: Long = 6L * 1024L * 1024L
        const val MAX_FLV_TAP_QUEUE_TAGS: Int = 512
    }
}

internal sealed interface HlsTapEvent {
    class PlaylistFormatResolved(
        val sourceGeneration: Long,
        val usesFmp4InitMap: Boolean,
        val hasIncompatibleExternalAudio: Boolean,
        val sourceScopeRevision: Long = 0L
    ) : HlsTapEvent

    class SourceScopeChanged(
        val sourceGeneration: Long,
        val sourceScopeKey: String,
        val sourceScopeRevision: Long = 0L
    ) : HlsTapEvent

    class InitSegment(
        val sourceGeneration: Long,
        val cacheKey: String,
        val url: String,
        val byteRange: HlsTapByteRange?,
        val bytes: ByteArray,
        val sourceScopeRevision: Long = 0L,
        val initCommitVersion: Long = 0L
    ) : HlsTapEvent

    class InitSegmentRevoked(
        val sourceGeneration: Long,
        val cacheKey: String,
        val sourceScopeRevision: Long = 0L,
        val revokedUpToCommitVersion: Long = 0L
    ) : HlsTapEvent

    class MediaSegment(
        val segment: HlsTappedSegment,
        val accountedBytes: Int
    ) : HlsTapEvent {
        private val bytesReleased = AtomicBoolean(false)

        fun claimAccountedBytesForRelease(): Long =
            if (accountedBytes > 0 && bytesReleased.compareAndSet(false, true)) {
                accountedBytes.toLong()
            } else {
                0L
            }
    }

    class PublishedSegmentPartSpecs(
        val sourceGeneration: Long,
        val specs: List<HlsPublishedSegmentPartSpec>,
        val sourceScopeRevision: Long = 0L
    ) : HlsTapEvent

    class MediaSegmentDropped(
        val sourceGeneration: Long,
        val reason: String,
        val sourceScopeRevision: Long = 0L
    ) : HlsTapEvent

    class TapDetached(val reason: String) : HlsTapEvent
}

/**
 * Non-blocking bounded HLS tap event queue (`24 MiB` media byte budget, aligned above
 * `HlsStreamTapHub.MAX_SINGLE_HLS_SEGMENT_BYTES = 16 MiB`) receiving complete playlists,
 * `#EXT-X-MAP` initialization segments, and media/LL-HLS part segments from ExoPlayer.
 */
internal class HlsTapEventQueue(
    private val maxMediaBytes: Long = MAX_HLS_TAP_QUEUE_BYTES,
    @Volatile var onLateEventAfterClose: (() -> Unit)? = null,
    @Volatile var onEventUndelivered: ((HlsTapEvent) -> Unit)? = null
) : HlsStreamTapListener {

    private data class InitVersionKey(
        val sourceGeneration: Long,
        val sourceScopeRevision: Long,
        val cacheKey: String
    )

    private val closeLock = Any()
    private val closed = AtomicBoolean(false)
    private val queuedMediaBytes = AtomicLong(0L)
    private val overflowDropped = AtomicBoolean(false)
    private val undeliveredDropped = AtomicBoolean(false)
    private var highestInitGeneration: Long = 0L
    private var maxEvictedInitCommitVersion: Long = 0L
    private val latestInitCommitVersionByKey =
        object : LinkedHashMap<InitVersionKey, Long>(16, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<InitVersionKey, Long>?
            ): Boolean {
                val shouldEvict = size > MAX_TRACKED_INIT_VERSIONS
                if (shouldEvict && eldest != null && eldest.value > maxEvictedInitCommitVersion) {
                    maxEvictedInitCommitVersion = eldest.value
                }
                return shouldEvict
            }
        }
    val detached = AtomicBoolean(false)
    val lastMediaArrivalAtMs = AtomicLong(0L)

    val channel: Channel<HlsTapEvent> = Channel(
        capacity = Channel.UNLIMITED,
        onUndeliveredElement = { ev -> handleUndeliveredEvent(ev) }
    )

    internal val currentQueuedMediaBytes: Long
        get() = queuedMediaBytes.get()

    private fun handleUndeliveredEvent(ev: HlsTapEvent) {
        releaseEventAccounting(ev)
        if (ev is HlsTapEvent.MediaSegment || ev is HlsTapEvent.MediaSegmentDropped) {
            undeliveredDropped.set(true)
            onEventUndelivered?.invoke(ev)
        }
    }

    private fun releaseEventAccounting(event: HlsTapEvent) {
        if (event is HlsTapEvent.MediaSegment) {
            val released = event.claimAccountedBytesForRelease()
            if (released > 0L) {
                queuedMediaBytes.addAndGet(-released)
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun receiveOrTimeout(timeoutMs: Long): HlsTapEvent? {
        if (timeoutMs <= 0L) {
            return channel.tryReceive().getOrNull()
        }
        return select {
            channel.onReceiveCatching { result ->
                result.getOrNull()
            }
            onTimeout(timeoutMs) {
                null
            }
        }
    }

    fun markClosed() {
        synchronized(closeLock) {
            closed.set(true)
        }
    }

    override fun onPlaylistFormatResolved(
        sourceGeneration: Long,
        usesFmp4InitMap: Boolean,
        hasIncompatibleExternalAudio: Boolean,
        sourceScopeRevision: Long
    ) {
        synchronized(closeLock) {
            if (closed.get()) return
            channel.trySend(
                HlsTapEvent.PlaylistFormatResolved(
                    sourceGeneration = sourceGeneration,
                    usesFmp4InitMap = usesFmp4InitMap,
                    hasIncompatibleExternalAudio = hasIncompatibleExternalAudio,
                    sourceScopeRevision = sourceScopeRevision
                )
            )
        }
    }

    override fun onSourceScopeChanged(
        sourceGeneration: Long,
        sourceScopeKey: String,
        sourceScopeRevision: Long
    ) {
        if (sourceScopeKey.isEmpty()) return
        synchronized(closeLock) {
            if (closed.get()) return
            channel.trySend(
                HlsTapEvent.SourceScopeChanged(
                    sourceGeneration = sourceGeneration,
                    sourceScopeKey = sourceScopeKey,
                    sourceScopeRevision = sourceScopeRevision
                )
            )
        }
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
        synchronized(closeLock) {
            if (closed.get()) return
            if (sourceGeneration > highestInitGeneration) {
                highestInitGeneration = sourceGeneration
                latestInitCommitVersionByKey.clear()
            } else if (sourceGeneration > 0L && sourceGeneration < highestInitGeneration) {
                return
            }
            if (initCommitVersion > 0L && cacheKey.isNotEmpty()) {
                val versionKey = InitVersionKey(sourceGeneration, sourceScopeRevision, cacheKey)
                val existing = latestInitCommitVersionByKey[versionKey]
                if (existing != null) {
                    if (existing >= initCommitVersion) {
                        return
                    }
                } else if (maxEvictedInitCommitVersion >= initCommitVersion) {
                    return
                }
                latestInitCommitVersionByKey[versionKey] = initCommitVersion
            }
            channel.trySend(
                HlsTapEvent.InitSegment(
                    sourceGeneration = sourceGeneration,
                    cacheKey = cacheKey,
                    url = url,
                    byteRange = byteRange,
                    bytes = bytes,
                    sourceScopeRevision = sourceScopeRevision,
                    initCommitVersion = initCommitVersion
                )
            )
        }
    }

    override fun onInitSegmentRevoked(
        sourceGeneration: Long,
        cacheKey: String,
        sourceScopeRevision: Long,
        revokedUpToCommitVersion: Long
    ) {
        if (cacheKey.isEmpty()) return
        synchronized(closeLock) {
            if (closed.get()) return
            if (sourceGeneration > highestInitGeneration) {
                highestInitGeneration = sourceGeneration
                latestInitCommitVersionByKey.clear()
            } else if (sourceGeneration > 0L && sourceGeneration < highestInitGeneration) {
                return
            }
            if (revokedUpToCommitVersion > 0L) {
                val versionKey = InitVersionKey(sourceGeneration, sourceScopeRevision, cacheKey)
                val existing = latestInitCommitVersionByKey[versionKey]
                if (existing != null) {
                    if (revokedUpToCommitVersion > existing) {
                        latestInitCommitVersionByKey[versionKey] = revokedUpToCommitVersion
                    }
                } else if (revokedUpToCommitVersion > maxEvictedInitCommitVersion) {
                    latestInitCommitVersionByKey[versionKey] = revokedUpToCommitVersion
                }
            }
            channel.trySend(
                HlsTapEvent.InitSegmentRevoked(
                    sourceGeneration = sourceGeneration,
                    cacheKey = cacheKey,
                    sourceScopeRevision = sourceScopeRevision,
                    revokedUpToCommitVersion = revokedUpToCommitVersion
                )
            )
        }
    }

    override fun onMediaSegment(segment: HlsTappedSegment) {
        var lateAfterClose = false
        synchronized(closeLock) {
            if (closed.get()) {
                lateAfterClose = true
            } else {
                val initKey = segment.initMapCacheKey
                val minRequiredInitVer = segment.minRequiredInitCommitVersion
                if (minRequiredInitVer > 1L && !initKey.isNullOrEmpty()) {
                    val segGen = segment.sourceGeneration
                    if (segGen > highestInitGeneration) {
                        highestInitGeneration = segGen
                        latestInitCommitVersionByKey.clear()
                    }
                    if (segGen == 0L || segGen >= highestInitGeneration) {
                        val revokedFloor = minRequiredInitVer - 1L
                        val versionKey = InitVersionKey(segGen, segment.sourceScopeRevision, initKey)
                        val existing = latestInitCommitVersionByKey[versionKey]
                        if (existing != null) {
                            if (revokedFloor > existing) {
                                latestInitCommitVersionByKey[versionKey] = revokedFloor
                            }
                        } else if (revokedFloor > maxEvictedInitCommitVersion) {
                            latestInitCommitVersionByKey[versionKey] = revokedFloor
                        }
                    }
                }
                val byteLen = segment.totalBytes
                if (byteLen <= 0) {
                    val dedupKey = HlsPlaylistParser.normalizeSegmentDedupKey(
                        rawUrl = segment.url,
                        rangeOffset = segment.byteRange?.offset,
                        rangeLength = segment.byteRange?.length
                    )
                    val recoveryKey = HlsStreamTapHub.buildSegmentRecoveryKey(
                        dedupKey = dedupKey,
                        sourceScopeKey = segment.sourceScopeKey,
                        sourceScopeRevision = segment.sourceScopeRevision,
                        sequenceNumber = segment.sequenceNumber,
                        partIndex = segment.partIndex
                    )
                    channel.trySend(
                        HlsTapEvent.MediaSegmentDropped(
                            sourceGeneration = segment.sourceGeneration,
                            reason = HlsStreamTapHub.encodeDropReason(
                                displayReason = "HLS 分片返回空响应体（0 字节）",
                                recoveryKey = recoveryKey
                            ),
                            sourceScopeRevision = segment.sourceScopeRevision
                        )
                    )
                } else {
                    val afterBytes = queuedMediaBytes.addAndGet(byteLen.toLong())
                    if (afterBytes > maxMediaBytes) {
                        queuedMediaBytes.addAndGet(-byteLen.toLong())
                        overflowDropped.set(true)
                        channel.trySend(
                            HlsTapEvent.MediaSegmentDropped(
                                sourceGeneration = segment.sourceGeneration,
                                reason = "共享 HLS 录像缓冲队列溢出，已丢弃分片（${byteLen} 字节）",
                                sourceScopeRevision = segment.sourceScopeRevision
                            )
                        )
                    } else {
                        val event = HlsTapEvent.MediaSegment(segment = segment, accountedBytes = byteLen)
                        if (!channel.trySend(event).isSuccess) {
                            releaseEventAccounting(event)
                        } else {
                            lastMediaArrivalAtMs.set(recorderMonotonicMs())
                        }
                    }
                }
            }
        }
        if (lateAfterClose) {
            onLateEventAfterClose?.invoke()
        }
    }

    override fun onPublishedSegmentPartSpecs(
        sourceGeneration: Long,
        specs: List<HlsPublishedSegmentPartSpec>
    ) {
        if (specs.isEmpty()) return
        val maxRev = specs.maxOfOrNull { it.sourceScopeRevision } ?: 0L
        synchronized(closeLock) {
            if (closed.get()) return
            channel.trySend(
                HlsTapEvent.PublishedSegmentPartSpecs(
                    sourceGeneration = sourceGeneration,
                    specs = specs,
                    sourceScopeRevision = maxRev
                )
            )
        }
    }

    override fun onMediaSegmentDropped(
        sourceGeneration: Long,
        reason: String,
        sourceScopeRevision: Long
    ) {
        var lateAfterClose = false
        synchronized(closeLock) {
            if (closed.get()) {
                lateAfterClose = true
            } else {
                channel.trySend(
                    HlsTapEvent.MediaSegmentDropped(
                        sourceGeneration = sourceGeneration,
                        reason = reason,
                        sourceScopeRevision = sourceScopeRevision
                    )
                )
            }
        }
        if (lateAfterClose) {
            onLateEventAfterClose?.invoke()
        }
    }

    override fun onTapDetached(reason: String) {
        detached.set(true)
        channel.trySend(HlsTapEvent.TapDetached(reason))
    }

    fun onEventConsumed(event: HlsTapEvent) {
        releaseEventAccounting(event)
    }

    fun consumeOverflowDropped(): Boolean = overflowDropped.getAndSet(false)

    fun consumeUndeliveredDropped(): Boolean = undeliveredDropped.getAndSet(false)

    companion object {
        const val MAX_HLS_TAP_QUEUE_BYTES: Long = 24L * 1024L * 1024L
        private const val MAX_TRACKED_INIT_VERSIONS: Int = 64
    }
}

internal class StagedHlsPart(
    val parentSequenceNumber: Long,
    val partIndex: Int,
    val dedupKey: String,
    val sourceScopeKey: String,
    val durationSec: Double,
    val targetDurationSec: Double,
    val initMapCacheKey: String?,
    val initMapUrl: String?,
    val initMapByteRange: HlsPlaylistParser.HlsByteRange?,
    val chunks: List<ByteArray>,
    val chunkLengths: IntArray,
    val totalBytes: Int,
    val sourceScopeRevision: Long = 0L,
    val segmentIsFmp4: Boolean = !initMapCacheKey.isNullOrEmpty(),
    val minRequiredInitCommitVersion: Long = 0L
)

internal class StagedSequenceFlush(
    val sequenceNumber: Long,
    val sourceScopeKey: String,
    val partsToCommit: List<StagedHlsPart>,
    val hasInternalGap: Boolean,
    val missingStartFromZero: Boolean,
    val isProvablyCompleteByManifest: Boolean,
    val totalDurationSec: Double
)

/**
 * Compressed closed-interval set (`[start, end]`) tracking committed HLS media sequence numbers
 * across an entire recording session in `O(1)` memory for contiguous live streams (`1` entry for
 * millions of sequential segments) while capping pathological disjoint fragments cleanly.
 */
internal class SequenceIntervalSet(
    private val maxDisjointIntervals: Int = DEFAULT_MAX_DISJOINT_INTERVALS
) {
    private val intervals = TreeMap<Long, Long>()

    val isEmpty: Boolean
        get() = intervals.isEmpty()

    val intervalCount: Int
        get() = intervals.size

    fun contains(seq: Long): Boolean {
        val floor = intervals.floorEntry(seq) ?: return false
        return seq <= floor.value
    }

    fun add(seq: Long) {
        val floor = intervals.floorEntry(seq)
        if (floor != null && seq <= floor.value) {
            return
        }
        val mergeLeft = floor != null && floor.value != Long.MAX_VALUE && floor.value + 1L == seq
        val nextKey = if (seq != Long.MAX_VALUE) seq + 1L else null
        val rightEnd = if (nextKey != null) intervals[nextKey] else null

        when {
            mergeLeft && rightEnd != null -> {
                intervals.remove(nextKey)
                intervals[floor.key] = rightEnd
            }

            mergeLeft -> {
                intervals[floor.key] = seq
            }

            rightEnd != null -> {
                intervals.remove(nextKey)
                intervals[seq] = rightEnd
            }

            else -> {
                intervals[seq] = seq
                while (intervals.size > maxDisjointIntervals) {
                    val eldestKey = intervals.firstKey()
                    if (eldestKey == seq) break
                    intervals.remove(eldestKey)
                }
            }
        }
    }

    fun clear() {
        intervals.clear()
    }

    companion object {
        const val DEFAULT_MAX_DISJOINT_INTERVALS: Int = 4096
    }
}

/**
 * Compact per-sequence committed LL-HLS `#EXT-X-PART` index set backed by a `Long` bitmask for
 * indices `0..63` and coalesced closed intervals for rare `>= 64` part indices.
 */
internal class PartIndexCoverage {
    private var lowMask: Long = 0L
    private var highIntervals: TreeMap<Int, Int>? = null
    var maxPartIndex: Int = -1
        private set

    val isEmpty: Boolean
        get() = lowMask == 0L && (highIntervals == null || highIntervals!!.isEmpty())

    fun add(partIndex: Int) {
        if (partIndex < 0) return
        if (partIndex > maxPartIndex) {
            maxPartIndex = partIndex
        }
        if (partIndex < 64) {
            lowMask = lowMask or (1L shl partIndex)
            return
        }
        val map = highIntervals ?: TreeMap<Int, Int>().also { highIntervals = it }
        val floor = map.floorEntry(partIndex)
        if (floor != null && partIndex <= floor.value) return
        val mergeLeft = floor != null && floor.value != Int.MAX_VALUE && floor.value + 1 == partIndex
        val nextKey = if (partIndex != Int.MAX_VALUE) partIndex + 1 else null
        val rightEnd = if (nextKey != null) map[nextKey] else null
        when {
            mergeLeft && rightEnd != null -> {
                map.remove(nextKey)
                map[floor.key] = rightEnd
            }

            mergeLeft -> map[floor.key] = partIndex

            rightEnd != null -> {
                map.remove(nextKey)
                map[partIndex] = rightEnd
            }

            else -> {
                map[partIndex] = partIndex
                while (map.size > MAX_HIGH_PART_INTERVALS) {
                    val eldestKey = map.firstKey()
                    if (eldestKey == partIndex) break
                    map.remove(eldestKey)
                }
            }
        }
    }

    fun contains(partIndex: Int): Boolean {
        if (partIndex < 0) return false
        if (partIndex < 64) {
            return (lowMask and (1L shl partIndex)) != 0L
        }
        val floor = highIntervals?.floorEntry(partIndex) ?: return false
        return partIndex <= floor.value
    }

    fun hasAnyAtOrAbove(partIndex: Int): Boolean =
        !isEmpty && maxPartIndex >= partIndex

    fun isContiguousPrefixFromZero(): Boolean {
        if (maxPartIndex < 0 || highIntervals != null) return false
        val count = maxPartIndex + 1
        val expectedMask = if (count >= 64) -1L else (1L shl count) - 1L
        return lowMask == expectedMask
    }

    companion object {
        private const val MAX_HIGH_PART_INTERVALS = 64
    }
}

/**
 * Per-scope recording-session committed coverage ledger, kept strictly separate from the bounded
 * recent-URL dedup ring so long recordings never evict earlier committed sequence proof.
 */
internal class ScopeCommittedLedger {
    private data class ArchivedPartRun(
        val endSeq: Long,
        val maxPartIndex: Int
    )

    val fullSequences = SequenceIntervalSet()
    val anyPartSequences = SequenceIntervalSet()

    private val archivedContiguousPartRuns = TreeMap<Long, ArchivedPartRun>()

    private val partCoverageBySeq =
        object : LinkedHashMap<Long, PartIndexCoverage>(64, 0.75f, false) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<Long, PartIndexCoverage>?
            ): Boolean {
                val shouldEvict = size > MAX_DETAILED_PART_SEQUENCES
                if (shouldEvict && eldest != null) {
                    archiveEvictedPartSequence(eldest.key, eldest.value)
                }
                return shouldEvict
            }
        }

    val isEmpty: Boolean
        get() = fullSequences.isEmpty && anyPartSequences.isEmpty

    fun markFullWritten(sequenceNumber: Long) {
        fullSequences.add(sequenceNumber)
    }

    fun markPartWritten(parentSequenceNumber: Long, partIndex: Int) {
        anyPartSequences.add(parentSequenceNumber)
        partCoverageBySeq.getOrPut(parentSequenceNumber) { PartIndexCoverage() }.add(partIndex)
    }

    fun hasCommittedFull(sequenceNumber: Long): Boolean =
        fullSequences.contains(sequenceNumber)

    fun hasCommittedAnyPart(sequenceNumber: Long): Boolean =
        anyPartSequences.contains(sequenceNumber)

    fun hasCommittedPart(parentSequenceNumber: Long, partIndex: Int): Boolean {
        if (fullSequences.contains(parentSequenceNumber)) return true
        partCoverageBySeq[parentSequenceNumber]?.let { return it.contains(partIndex) }
        val floor = archivedContiguousPartRuns.floorEntry(parentSequenceNumber) ?: return false
        return parentSequenceNumber <= floor.value.endSeq &&
            partIndex in 0..floor.value.maxPartIndex
    }

    fun hasCommittedPartAtOrAbove(parentSequenceNumber: Long, partIndex: Int): Boolean {
        partCoverageBySeq[parentSequenceNumber]?.let { return it.hasAnyAtOrAbove(partIndex) }
        val floor = archivedContiguousPartRuns.floorEntry(parentSequenceNumber) ?: return false
        return parentSequenceNumber <= floor.value.endSeq &&
            floor.value.maxPartIndex >= partIndex
    }

    fun maxCommittedPartIndexOrNull(parentSequenceNumber: Long): Int? {
        partCoverageBySeq[parentSequenceNumber]?.let { cov ->
            return if (cov.isEmpty) null else cov.maxPartIndex
        }
        val floor = archivedContiguousPartRuns.floorEntry(parentSequenceNumber) ?: return null
        return if (parentSequenceNumber <= floor.value.endSeq) floor.value.maxPartIndex else null
    }

    fun clear() {
        fullSequences.clear()
        anyPartSequences.clear()
        partCoverageBySeq.clear()
        archivedContiguousPartRuns.clear()
    }

    private fun archiveEvictedPartSequence(seq: Long, coverage: PartIndexCoverage) {
        if (!coverage.isContiguousPrefixFromZero()) return
        val maxPart = coverage.maxPartIndex
        val floor = archivedContiguousPartRuns.floorEntry(seq)
        if (floor != null && seq <= floor.value.endSeq) return
        val mergeLeft = floor != null &&
            floor.value.endSeq != Long.MAX_VALUE &&
            floor.value.endSeq + 1L == seq &&
            floor.value.maxPartIndex == maxPart
        val nextKey = if (seq != Long.MAX_VALUE) seq + 1L else null
        val rightRun = if (nextKey != null) archivedContiguousPartRuns[nextKey] else null
        val mergeRight = rightRun != null && rightRun.maxPartIndex == maxPart
        when {
            mergeLeft && mergeRight -> {
                archivedContiguousPartRuns.remove(nextKey)
                archivedContiguousPartRuns[floor.key] = ArchivedPartRun(rightRun.endSeq, maxPart)
            }

            mergeLeft -> {
                archivedContiguousPartRuns[floor.key] = ArchivedPartRun(seq, maxPart)
            }

            mergeRight -> {
                archivedContiguousPartRuns.remove(nextKey)
                archivedContiguousPartRuns[seq] = ArchivedPartRun(rightRun.endSeq, maxPart)
            }

            else -> {
                archivedContiguousPartRuns[seq] = ArchivedPartRun(seq, maxPart)
                while (archivedContiguousPartRuns.size > MAX_ARCHIVED_PART_RUNS) {
                    val eldestKey = archivedContiguousPartRuns.firstKey()
                    if (eldestKey == seq) break
                    archivedContiguousPartRuns.remove(eldestKey)
                }
            }
        }
    }

    companion object {
        private const val MAX_DETAILED_PART_SEQUENCES = 4096
        private const val MAX_ARCHIVED_PART_RUNS = 4096
    }
}

/**
 * Unified HLS segment & `#EXT-X-MAP` tracker shared across zero-connection tap mode and
 * pause-fallback standalone `.m3u8` polling.
 *
 * Guarantees exact deduplication and coverage completeness for both standard `#EXTINF` full
 * segments and Apple LL-HLS `#EXT-X-PART` partial segments:
 * - Stages in-progress `#EXT-X-PART` payloads per parent sequence number BEFORE committing to disk.
 * - Allows a full `#EXTINF` segment for `seq` to supersede staged (uncommitted) parts of `seq`.
 * - Never writes full `seq` if any partial segment of `seq` was already committed to disk.
 * - Never writes duplicate partial segments if full `seq` or `(seq, partIndex)` was already staged or committed.
 * - Maintains a session-long compressed per-scope committed coverage ledger separate from the
 *   bounded recent-URL dedup ring so long recordings never misclassify replayed duplicates as gaps.
 */
internal class HlsSegmentTracker {

    private val recentSegmentKeys = LiveStreamRecorder.RecentSegmentKeyRing(capacity = RECENT_KEY_CAPACITY)

    private class CachedInitEntry(
        val bytes: ByteArray,
        val commitVersion: Long,
        val satisfiedMinVersion: Long = commitVersion
    ) {
        val effectiveVersion: Long
            get() = maxOf(commitVersion, satisfiedMinVersion)
    }

    var writtenInitMapKey: String? = null
    private var writtenInitMapCommitVersion: Long = 0L
    private var writtenInitMapSatisfiedMinVersion: Long = 0L
    private var maxEvictedInitCommitVersion: Long = 0L

    private val writtenInitMapEffectiveVersion: Long
        get() = maxOf(writtenInitMapCommitVersion, writtenInitMapSatisfiedMinVersion)

    private val cachedInitMaps = object : LinkedHashMap<String, CachedInitEntry>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedInitEntry>?): Boolean =
            size > MAX_CACHED_INIT_MAPS
    }

    private val cachedInitMapVersions = object : LinkedHashMap<String, Long>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean {
            val shouldEvict = size > MAX_TRACKED_INIT_MAP_VERSIONS
            if (shouldEvict && eldest != null && eldest.value > maxEvictedInitCommitVersion) {
                maxEvictedInitCommitVersion = eldest.value
            }
            return shouldEvict
        }
    }

    private var activeScopeKey: String = ""
    private var activeScopeLedger = ScopeCommittedLedger()
    private val archivedScopeLedgers =
        object : LinkedHashMap<String, ScopeCommittedLedger>(16, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, ScopeCommittedLedger>?
            ): Boolean = size > MAX_ARCHIVED_SCOPES
        }

    private data class ScopedSequenceKey(
        val sourceScopeKey: String,
        val sequenceNumber: Long
    )

    private val stagedPartsBySequence = TreeMap<Long, TreeMap<Int, StagedHlsPart>>()
    private val publishedSegmentPartSpecs =
        object : LinkedHashMap<ScopedSequenceKey, HlsPublishedSegmentPartSpec>(64, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<ScopedSequenceKey, HlsPublishedSegmentPartSpec>?
            ): Boolean = size > MAX_TRACKED_SEQUENCES
        }

    var totalStagedBytes: Long = 0L
        private set

    var lastFullSequence: Long = Long.MIN_VALUE
        private set

    val hasCommittedAnySequence: Boolean
        get() = lastFullSequence != Long.MIN_VALUE || !activeScopeLedger.isEmpty

    private fun ledgerForQuery(sourceScopeKey: String): ScopeCommittedLedger? {
        if (sourceScopeKey.isEmpty() || sourceScopeKey == activeScopeKey) {
            return activeScopeLedger
        }
        return archivedScopeLedgers[sourceScopeKey]
    }

    private fun ledgerForWrite(sourceScopeKey: String): ScopeCommittedLedger {
        if (sourceScopeKey.isNotEmpty() && activeScopeKey.isEmpty()) {
            activeScopeKey = sourceScopeKey
        }
        return if (sourceScopeKey.isEmpty() || sourceScopeKey == activeScopeKey) {
            activeScopeLedger
        } else {
            archivedScopeLedgers.getOrPut(sourceScopeKey) { ScopeCommittedLedger() }
        }
    }

    fun setActiveScopeKeyIfUnset(scopeKey: String) {
        if (scopeKey.isNotEmpty() && activeScopeKey.isEmpty()) {
            activeScopeKey = scopeKey
        }
    }

    fun updateActiveScopeKey(scopeKey: String) {
        if (scopeKey.isNotEmpty()) {
            activeScopeKey = scopeKey
        }
    }

    fun clearPublishedSpecs() {
        publishedSegmentPartSpecs.clear()
    }

    fun isInitCommitVersionStale(
        cacheKey: String?,
        initCommitVersion: Long
    ): Boolean {
        if (cacheKey.isNullOrEmpty() || initCommitVersion <= 0L) return false
        val existingVersion = cachedInitMapVersions[cacheKey]
        return if (existingVersion != null) {
            existingVersion >= initCommitVersion
        } else {
            maxEvictedInitCommitVersion >= initCommitVersion
        }
    }

    fun cacheInitMap(
        cacheKey: String?,
        bytes: ByteArray?,
        initCommitVersion: Long = 0L
    ): Boolean {
        if (cacheKey.isNullOrEmpty() || bytes == null || bytes.isEmpty()) return false
        if (initCommitVersion > 0L) {
            if (isInitCommitVersionStale(cacheKey, initCommitVersion)) {
                return false
            }
            cachedInitMapVersions[cacheKey] = initCommitVersion
        }
        cachedInitMaps[cacheKey] = CachedInitEntry(bytes = bytes, commitVersion = initCommitVersion)
        return true
    }

    fun cacheNetworkFetchedInitMap(
        cacheKey: String?,
        bytes: ByteArray?,
        satisfiedMinVersion: Long = 0L
    ): Boolean {
        if (cacheKey.isNullOrEmpty() || bytes == null || bytes.isEmpty()) return false
        cachedInitMaps[cacheKey] = CachedInitEntry(
            bytes = bytes,
            commitVersion = 0L,
            satisfiedMinVersion = satisfiedMinVersion.coerceAtLeast(0L)
        )
        return true
    }

    fun enforceMinimumInitCommitVersion(
        cacheKey: String?,
        minRequiredCommitVersion: Long
    ) {
        if (cacheKey.isNullOrEmpty() || minRequiredCommitVersion <= 0L) return
        val revokedFloor = minRequiredCommitVersion - 1L
        if (revokedFloor > 0L) {
            val existingVersion = cachedInitMapVersions[cacheKey]
            if (existingVersion != null) {
                if (revokedFloor > existingVersion) {
                    cachedInitMapVersions[cacheKey] = revokedFloor
                }
            } else if (revokedFloor > maxEvictedInitCommitVersion) {
                cachedInitMapVersions[cacheKey] = revokedFloor
            }
        }
        val cached = cachedInitMaps[cacheKey]
        if (cached != null && cached.effectiveVersion < minRequiredCommitVersion) {
            cachedInitMaps.remove(cacheKey)
        }
        if (writtenInitMapKey == cacheKey && writtenInitMapEffectiveVersion < minRequiredCommitVersion) {
            writtenInitMapKey = null
            writtenInitMapCommitVersion = 0L
            writtenInitMapSatisfiedMinVersion = 0L
        }
    }

    fun revokeInitMap(
        cacheKey: String?,
        revokedUpToCommitVersion: Long = 0L
    ) {
        if (cacheKey.isNullOrEmpty()) return
        if (revokedUpToCommitVersion > 0L) {
            val existingVersion = cachedInitMapVersions[cacheKey]
            if (existingVersion != null) {
                if (revokedUpToCommitVersion > existingVersion) {
                    cachedInitMapVersions[cacheKey] = revokedUpToCommitVersion
                }
            } else if (revokedUpToCommitVersion > maxEvictedInitCommitVersion) {
                cachedInitMapVersions[cacheKey] = revokedUpToCommitVersion
            }
            val cached = cachedInitMaps[cacheKey]
            if (cached != null &&
                (cached.effectiveVersion == 0L || cached.effectiveVersion <= revokedUpToCommitVersion)
            ) {
                cachedInitMaps.remove(cacheKey)
            }
            if (writtenInitMapKey == cacheKey &&
                (writtenInitMapEffectiveVersion == 0L || writtenInitMapEffectiveVersion <= revokedUpToCommitVersion)
            ) {
                writtenInitMapKey = null
                writtenInitMapCommitVersion = 0L
                writtenInitMapSatisfiedMinVersion = 0L
            }
        } else {
            cachedInitMaps.remove(cacheKey)
            if (writtenInitMapKey == cacheKey) {
                writtenInitMapKey = null
                writtenInitMapCommitVersion = 0L
                writtenInitMapSatisfiedMinVersion = 0L
            }
        }
    }

    fun getCachedInitMap(cacheKey: String?): ByteArray? =
        if (cacheKey.isNullOrEmpty()) null else cachedInitMaps[cacheKey]?.bytes

    fun getCachedInitMapAtLeastVersion(
        cacheKey: String?,
        minRequiredCommitVersion: Long
    ): ByteArray? {
        if (cacheKey.isNullOrEmpty()) return null
        val entry = cachedInitMaps[cacheKey] ?: return null
        if (minRequiredCommitVersion > 0L && entry.effectiveVersion < minRequiredCommitVersion) {
            return null
        }
        return entry.bytes
    }

    fun hasCachedInitMap(cacheKey: String?): Boolean =
        getCachedInitMap(cacheKey)?.isNotEmpty() == true

    fun markInitMapWritten(cacheKey: String?) {
        if (!cacheKey.isNullOrEmpty()) {
            writtenInitMapKey = cacheKey
            val cached = cachedInitMaps[cacheKey]
            writtenInitMapCommitVersion = cached?.commitVersion
                ?: cachedInitMapVersions[cacheKey]
                ?: 0L
            writtenInitMapSatisfiedMinVersion = cached?.effectiveVersion
                ?: writtenInitMapCommitVersion
        }
    }

    fun isInitMapCurrentlyAvailable(cacheKey: String?): Boolean {
        if (cacheKey.isNullOrEmpty()) return false
        return hasCachedInitMap(cacheKey) || writtenInitMapKey == cacheKey
    }

    fun isInitMapSatisfied(cacheKey: String?): Boolean = isInitMapCurrentlyAvailable(cacheKey)

    fun rememberSkippedKey(dedupKey: String, sequence: Long) {
        if (dedupKey.isNotEmpty()) {
            recentSegmentKeys.add(dedupKey, sequence)
        }
    }

    fun maxTrackedSequence(): Long {
        val stagedMax = if (stagedPartsBySequence.isEmpty()) Long.MIN_VALUE else stagedPartsBySequence.lastKey()
        return maxOf(lastFullSequence, stagedMax)
    }

    fun wouldResetForMediaSequence(playlistLastSequence: Long): Boolean {
        if (lastFullSequence != Long.MIN_VALUE) {
            return playlistLastSequence < lastFullSequence
        }
        val oldestStaged = oldestStagedSequence()
        return oldestStaged != null && playlistLastSequence < oldestStaged
    }

    fun hasAlreadyCommittedDedupKey(dedupKey: String, sequence: Long?, part: Int?): Boolean =
        dedupKey.isNotEmpty() && recentSegmentKeys.contains(dedupKey, sequence, part)

    fun handleMediaSequenceResetIfNeeded(playlistLastSequence: Long) {
        if (wouldResetForMediaSequence(playlistLastSequence)) {
            resetSequenceTrackingKeepDedupKeys()
        }
    }

    fun resetSequenceTrackingKeepDedupKeys() {
        lastFullSequence = Long.MIN_VALUE
        activeScopeLedger.clear()
        stagedPartsBySequence.clear()
        recentSegmentKeys.forgetPositions()
        publishedSegmentPartSpecs.clear()
        totalStagedBytes = 0L
    }

    /**
     * Resets sequence-number deduplication state and `#EXT-X-MAP` written tracking when switching
     * to a distinct media source scope so independent timelines reusing the same sequence numbers
     * (e.g. `seq 100`) or relative segment paths are never swallowed.
     *
     * Archives the prior scope's compressed committed coverage ledger under its scope key so
     * cross-scope queries can still verify prior-scope coverage without ever letting Scope A's
     * committed sequences falsely claim Scope B's sequences were written.
     *
     * When [preserveRecentDedupKeys] is `true` (explicit standalone `streamRenewer` token refresh
     * of the same broadcast), recently written normalized URL keys are retained to deduplicate
     * overlapping boundary segments across reconnect.
     */
    fun resetForNewSourceScope(
        preserveRecentDedupKeys: Boolean = false,
        newSourceScopeKey: String = "",
        retainExactPositions: Boolean = false
    ) {
        if (!activeScopeLedger.isEmpty && activeScopeKey.isNotEmpty()) {
            archivedScopeLedgers[activeScopeKey] = activeScopeLedger
        }
        activeScopeKey = newSourceScopeKey
        activeScopeLedger = ScopeCommittedLedger()
        lastFullSequence = Long.MIN_VALUE
        writtenInitMapKey = null
        writtenInitMapCommitVersion = 0L
        writtenInitMapSatisfiedMinVersion = 0L
        if (retainExactPositions) {
            recentSegmentKeys.retainKnownPositions()
        } else if (preserveRecentDedupKeys) {
            recentSegmentKeys.forgetPositions()
        } else {
            recentSegmentKeys.clear()
        }
    }

    fun recordPublishedSegmentPartSpec(spec: HlsPublishedSegmentPartSpec) {
        if (spec.sourceScopeKey.isNotEmpty() &&
            spec.expectedPartCount > 0 &&
            spec.durationSec > 0.0 &&
            spec.expectedPartKeys.size == spec.expectedPartCount
        ) {
            publishedSegmentPartSpecs[ScopedSequenceKey(spec.sourceScopeKey, spec.sequenceNumber)] = spec
        }
    }

    fun recordPublishedSegmentPartSpecs(specs: List<HlsPublishedSegmentPartSpec>) {
        for (spec in specs) {
            recordPublishedSegmentPartSpec(spec)
        }
    }

    fun stagedSequencesNotMatchingScope(activeScopeKey: String): List<Long> {
        if (stagedPartsBySequence.isEmpty()) return emptyList()
        val result = ArrayList<Long>()
        for ((seq, parts) in stagedPartsBySequence) {
            if (parts.values.any { it.sourceScopeKey != activeScopeKey }) {
                result.add(seq)
            }
        }
        return result
    }

    fun evictPublishedSpecsNotMatchingScope(activeScopeKey: String) {
        if (publishedSegmentPartSpecs.isEmpty()) return
        val iter = publishedSegmentPartSpecs.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.key.sourceScopeKey != activeScopeKey) {
                iter.remove()
            }
        }
    }

    fun hasAnyWrittenPartForSequence(
        sequenceNumber: Long,
        sourceScopeKey: String = ""
    ): Boolean = ledgerForQuery(sourceScopeKey)?.hasCommittedAnyPart(sequenceNumber) == true

    fun hasAnyStagedParts(): Boolean = stagedPartsBySequence.isNotEmpty()

    fun hasStagedPartsForSequence(sequenceNumber: Long): Boolean =
        stagedPartsBySequence[sequenceNumber]?.isNotEmpty() == true

    private fun stagedWithoutSequenceMatch(sequence: Long?, key: String): Boolean =
        sequence == null && key.isNotEmpty() &&
            stagedPartsBySequence.values.any { parts -> parts.values.any { it.dedupKey == key } }

    fun stagePartSegment(part: StagedHlsPart): Boolean {
        if (activeScopeLedger.hasCommittedFull(part.parentSequenceNumber)) return false
        if (activeScopeLedger.hasCommittedPart(part.parentSequenceNumber, part.partIndex)) return false
        if (recentSegmentKeys.contains(part.dedupKey, part.parentSequenceNumber, part.partIndex)) {
            return false
        }
        val seqMap = stagedPartsBySequence.getOrPut(part.parentSequenceNumber) { TreeMap() }
        if (seqMap.containsKey(part.partIndex)) return false
        seqMap[part.partIndex] = part
        totalStagedBytes += part.totalBytes.toLong()
        return true
    }

    fun discardStagedParts(sequenceNumber: Long) {
        val removed = stagedPartsBySequence.remove(sequenceNumber) ?: return
        for (part in removed.values) {
            totalStagedBytes = (totalStagedBytes - part.totalBytes.toLong()).coerceAtLeast(0L)
        }
    }

    fun takeStagedSequenceForCommit(sequenceNumber: Long): StagedSequenceFlush? {
        val seqMap = stagedPartsBySequence.remove(sequenceNumber) ?: return null
        if (seqMap.isEmpty()) return null
        for (part in seqMap.values) {
            totalStagedBytes = (totalStagedBytes - part.totalBytes.toLong()).coerceAtLeast(0L)
        }

        val alreadyWrittenMax = activeScopeLedger.maxCommittedPartIndexOrNull(sequenceNumber)
        val expectedStart = if (alreadyWrittenMax != null) alreadyWrittenMax + 1 else 0
        val startIndex = if (seqMap.containsKey(expectedStart)) expectedStart else seqMap.firstKey()
        val missingStartFromZero = (expectedStart == 0 && startIndex > 0)

        val contiguous = ArrayList<StagedHlsPart>(seqMap.size)
        var cursor = startIndex
        while (true) {
            val part = seqMap[cursor] ?: break
            contiguous.add(part)
            cursor += 1
        }
        val hasInternalGap = contiguous.size < seqMap.size
        var sumDuration = 0.0
        for (part in contiguous) {
            sumDuration += part.durationSec.coerceAtLeast(0.0)
        }
        val firstScopeKey = contiguous.firstOrNull()?.sourceScopeKey.orEmpty()
        val uniformScope = firstScopeKey.isNotEmpty() && contiguous.all { it.sourceScopeKey == firstScopeKey }
        val publishedSpec = if (uniformScope) {
            publishedSegmentPartSpecs[ScopedSequenceKey(firstScopeKey, sequenceNumber)]
        } else {
            null
        }
        val isProvablyCompleteByManifest = isStagedSequenceProvablyComplete(
            spec = publishedSpec,
            stagedScopeKey = if (uniformScope) firstScopeKey else "",
            contiguousParts = contiguous,
            alreadyWrittenMax = alreadyWrittenMax,
            missingStartFromZero = missingStartFromZero,
            hasInternalGap = hasInternalGap,
            sumDurationSec = sumDuration
        )

        return StagedSequenceFlush(
            sequenceNumber = sequenceNumber,
            sourceScopeKey = firstScopeKey,
            partsToCommit = contiguous,
            hasInternalGap = hasInternalGap,
            missingStartFromZero = missingStartFromZero,
            isProvablyCompleteByManifest = isProvablyCompleteByManifest,
            totalDurationSec = sumDuration
        )
    }

    internal fun isStagedSequenceProvablyComplete(
        spec: HlsPublishedSegmentPartSpec?,
        stagedScopeKey: String,
        contiguousParts: List<StagedHlsPart>,
        alreadyWrittenMax: Int?,
        missingStartFromZero: Boolean,
        hasInternalGap: Boolean,
        sumDurationSec: Double
    ): Boolean {
        if (spec == null) return false
        if (stagedScopeKey.isEmpty() || spec.sourceScopeKey != stagedScopeKey) return false
        if (alreadyWrittenMax != null || missingStartFromZero || hasInternalGap) return false
        if (spec.expectedPartCount <= 0 || contiguousParts.size != spec.expectedPartCount) return false
        if (spec.expectedPartKeys.size != spec.expectedPartCount) return false
        for (i in 0 until spec.expectedPartCount) {
            val part = contiguousParts[i]
            val expectedKey = spec.expectedPartKeys[i]
            if (part.sourceScopeKey != stagedScopeKey) return false
            if (part.partIndex != i) return false
            if (expectedKey.isEmpty() || part.dedupKey != expectedKey) return false
        }
        return abs(sumDurationSec - spec.durationSec) <= COMPLETE_DURATION_EPSILON_SEC
    }

    fun isStagedSequenceProvablyComplete(sequenceNumber: Long): Boolean {
        val seqMap = stagedPartsBySequence[sequenceNumber] ?: return false
        if (seqMap.isEmpty()) return false
        val alreadyWrittenMax = activeScopeLedger.maxCommittedPartIndexOrNull(sequenceNumber)
        val expectedStart = if (alreadyWrittenMax != null) alreadyWrittenMax + 1 else 0
        val startIndex = if (seqMap.containsKey(expectedStart)) expectedStart else seqMap.firstKey()
        val missingStartFromZero = (expectedStart == 0 && startIndex > 0)
        val contiguous = ArrayList<StagedHlsPart>(seqMap.size)
        var cursor = startIndex
        while (true) {
            val part = seqMap[cursor] ?: break
            contiguous.add(part)
            cursor += 1
        }
        val hasInternalGap = contiguous.size < seqMap.size
        var sumDuration = 0.0
        for (part in contiguous) {
            sumDuration += part.durationSec.coerceAtLeast(0.0)
        }
        val firstScopeKey = contiguous.firstOrNull()?.sourceScopeKey.orEmpty()
        val uniformScope = firstScopeKey.isNotEmpty() && contiguous.all { it.sourceScopeKey == firstScopeKey }
        val publishedSpec = if (uniformScope) {
            publishedSegmentPartSpecs[ScopedSequenceKey(firstScopeKey, sequenceNumber)]
        } else {
            null
        }
        return isStagedSequenceProvablyComplete(
            spec = publishedSpec,
            stagedScopeKey = if (uniformScope) firstScopeKey else "",
            contiguousParts = contiguous,
            alreadyWrittenMax = alreadyWrittenMax,
            missingStartFromZero = missingStartFromZero,
            hasInternalGap = hasInternalGap,
            sumDurationSec = sumDuration
        )
    }

    fun oldestStagedSequence(): Long? =
        if (stagedPartsBySequence.isEmpty()) null else stagedPartsBySequence.firstKey()

    fun maxStagedSequence(): Long? =
        if (stagedPartsBySequence.isEmpty()) null else stagedPartsBySequence.lastKey()

    fun stagedSequencesBefore(sequenceNumber: Long): List<Long> =
        if (stagedPartsBySequence.isEmpty()) emptyList()
        else ArrayList(stagedPartsBySequence.headMap(sequenceNumber, false).keys)

    fun allStagedSequencesAscending(): List<Long> =
        if (stagedPartsBySequence.isEmpty()) emptyList()
        else ArrayList(stagedPartsBySequence.keys)

    fun isFullSegmentAlreadyCovered(
        sequenceNumber: Long?,
        dedupKey: String,
        sourceScopeKey: String = ""
    ): Boolean {
        val matchesActiveScope = sourceScopeKey.isEmpty() || sourceScopeKey == activeScopeKey
        if (matchesActiveScope && (recentSegmentKeys.contains(dedupKey, sequenceNumber) ||
                stagedWithoutSequenceMatch(sequenceNumber, dedupKey))
        ) return true
        if (sequenceNumber != null) {
            val ledger = ledgerForQuery(sourceScopeKey) ?: return false
            if (ledger.hasCommittedFull(sequenceNumber)) return true
            if (ledger.hasCommittedAnyPart(sequenceNumber)) return true
        }
        return false
    }

    fun isPartSegmentAlreadyCovered(
        sequenceNumber: Long?,
        partIndex: Int,
        dedupKey: String,
        sourceScopeKey: String = ""
    ): Boolean {
        val matchesActiveScope = sourceScopeKey.isEmpty() || sourceScopeKey == activeScopeKey
        if (matchesActiveScope &&
            dedupKey.isNotEmpty() &&
            (recentSegmentKeys.contains(dedupKey, sequenceNumber, partIndex) ||
                stagedWithoutSequenceMatch(sequenceNumber, dedupKey))
        ) {
            return true
        }
        if (sequenceNumber != null) {
            val ledger = ledgerForQuery(sourceScopeKey)
            if (ledger != null) {
                if (ledger.hasCommittedFull(sequenceNumber)) return true
                if (ledger.hasCommittedPart(sequenceNumber, partIndex)) return true
            }
            if (matchesActiveScope &&
                stagedPartsBySequence[sequenceNumber]?.containsKey(partIndex) == true
            ) {
                return true
            }
        }
        return false
    }

    fun shouldWriteFullSegment(
        sequenceNumber: Long?,
        dedupKey: String,
        enforceMonotonicSequence: Boolean = false,
        sourceScopeKey: String = ""
    ): Boolean {
        if ((sourceScopeKey.isEmpty() || sourceScopeKey == activeScopeKey) &&
            stagedWithoutSequenceMatch(sequenceNumber, dedupKey)
        ) return false
        if (recentSegmentKeys.contains(dedupKey, sequenceNumber)) {
            // Bind a reconnect overlap to its new number, so later reuse is allowed.
            if (sequenceNumber != null) recentSegmentKeys.add(dedupKey, sequenceNumber)
            if (sequenceNumber != null && sequenceNumber > lastFullSequence) {
                lastFullSequence = sequenceNumber
            }
            return false
        }
        if (sequenceNumber != null) {
            val ledger = ledgerForQuery(sourceScopeKey)
            if (ledger != null) {
                if (ledger.hasCommittedFull(sequenceNumber)) return false
                if (ledger.hasCommittedAnyPart(sequenceNumber)) {
                    if (sequenceNumber > lastFullSequence) {
                        lastFullSequence = sequenceNumber
                    }
                    return false
                }
            }
            if (enforceMonotonicSequence && sequenceNumber <= lastFullSequence) {
                return false
            }
        }
        return true
    }

    fun markFullSegmentWritten(
        sequenceNumber: Long?,
        dedupKey: String,
        sourceScopeKey: String = ""
    ) {
        if (dedupKey.isNotEmpty()) {
            recentSegmentKeys.add(dedupKey, sequenceNumber)
        }
        if (sequenceNumber != null) {
            discardStagedParts(sequenceNumber)
            ledgerForWrite(sourceScopeKey).markFullWritten(sequenceNumber)
            if ((sourceScopeKey.isEmpty() || sourceScopeKey == activeScopeKey) &&
                sequenceNumber > lastFullSequence
            ) {
                lastFullSequence = sequenceNumber
            }
        }
    }

    fun shouldWritePartSegment(
        parentSequenceNumber: Long?,
        partIndex: Int,
        dedupKey: String,
        enforceMonotonicSequence: Boolean = false,
        sourceScopeKey: String = ""
    ): Boolean {
        if (recentSegmentKeys.contains(dedupKey, parentSequenceNumber, partIndex)) {
            if (parentSequenceNumber != null) recentSegmentKeys.add(dedupKey, parentSequenceNumber, partIndex)
            return false
        }
        if (stagedWithoutSequenceMatch(parentSequenceNumber, dedupKey)) return false
        if (parentSequenceNumber != null) {
            val ledger = ledgerForQuery(sourceScopeKey)
            if (ledger != null) {
                if (ledger.hasCommittedFull(parentSequenceNumber)) return false
                if (ledger.hasCommittedPart(parentSequenceNumber, partIndex)) return false
            }
            if ((sourceScopeKey.isEmpty() || sourceScopeKey == activeScopeKey) &&
                stagedPartsBySequence[parentSequenceNumber]?.containsKey(partIndex) == true
            ) {
                return false
            }
            if (enforceMonotonicSequence && lastFullSequence != Long.MIN_VALUE) {
                if (parentSequenceNumber < lastFullSequence) return false
                if (parentSequenceNumber == lastFullSequence &&
                    ledger != null &&
                    ledger.hasCommittedPartAtOrAbove(parentSequenceNumber, partIndex)
                ) {
                    return false
                }
            }
        }
        return true
    }

    fun markPartSegmentWritten(
        parentSequenceNumber: Long?,
        partIndex: Int,
        dedupKey: String,
        sourceScopeKey: String = ""
    ) {
        if (dedupKey.isNotEmpty()) {
            recentSegmentKeys.add(dedupKey, parentSequenceNumber, partIndex)
        }
        if (parentSequenceNumber != null) {
            ledgerForWrite(sourceScopeKey).markPartWritten(parentSequenceNumber, partIndex)
            if ((sourceScopeKey.isEmpty() || sourceScopeKey == activeScopeKey) &&
                parentSequenceNumber > lastFullSequence
            ) {
                lastFullSequence = parentSequenceNumber
            }
        }
    }

    companion object {
        private const val RECENT_KEY_CAPACITY = 64
        private const val MAX_CACHED_INIT_MAPS = 4
        private const val MAX_TRACKED_INIT_MAP_VERSIONS = 32
        private const val MAX_TRACKED_SEQUENCES = 32
        private const val MAX_ARCHIVED_SCOPES = 32
        private const val COMPLETE_DURATION_EPSILON_SEC = 0.05
    }
}
