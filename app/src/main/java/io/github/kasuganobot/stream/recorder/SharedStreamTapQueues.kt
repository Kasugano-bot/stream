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
        val attemptCommittedMediaBytes: AtomicLong? = null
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
        isSequenceHeader: Boolean
    ) {
        val isControlTag = isSequenceHeader || type == FlvConstants.TAG_SCRIPT
        var lateAfterClose = false
        synchronized(closeLock) {
            if (closed.get()) {
                lateAfterClose = !isControlTag
            } else if (isControlTag) {
                channel.trySend(
                    FlvTapEvent.Tag(
                        sourceGeneration = sourceGeneration,
                        raw = raw,
                        type = type,
                        timestampMs = timestampMs,
                        ptsMs = ptsMs,
                        isKeyframe = isKeyframe,
                        isSequenceHeader = isSequenceHeader,
                        accountedBytes = 0
                    )
                )
            } else {
                val byteLen = raw.size.coerceAtLeast(0)
                val afterBytes = queuedMediaBytes.addAndGet(byteLen.toLong())
                val afterTags = queuedMediaTags.incrementAndGet()
                if (afterBytes > maxMediaBytes || afterTags > maxMediaTags) {
                    queuedMediaBytes.addAndGet(-byteLen.toLong())
                    queuedMediaTags.decrementAndGet()
                    overflowDropped.set(true)
                } else {
                    val event = FlvTapEvent.Tag(
                        sourceGeneration = sourceGeneration,
                        raw = raw,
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
        val bytes: ByteArray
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

    private val closeLock = Any()
    private val closed = AtomicBoolean(false)
    private val queuedMediaBytes = AtomicLong(0L)
    private val overflowDropped = AtomicBoolean(false)
    private val undeliveredDropped = AtomicBoolean(false)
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
        bytes: ByteArray
    ) {
        synchronized(closeLock) {
            if (closed.get()) return
            channel.trySend(
                HlsTapEvent.InitSegment(
                    sourceGeneration = sourceGeneration,
                    cacheKey = cacheKey,
                    url = url,
                    byteRange = byteRange,
                    bytes = bytes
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
                val byteLen = segment.totalBytes
                if (byteLen <= 0) {
                    val dedupKey = HlsPlaylistParser.normalizeSegmentDedupKey(
                        rawUrl = segment.url,
                        rangeOffset = segment.byteRange?.offset,
                        rangeLength = segment.byteRange?.length
                    )
                    val recoveryKey = if (dedupKey.isNotEmpty()) {
                        val seq = segment.sequenceNumber
                        val scope = segment.sourceScopeKey
                        if (seq != null && scope.isNotEmpty()) {
                            "seg:$dedupKey|seq:$scope#$seq"
                        } else {
                            "seg:$dedupKey"
                        }
                    } else {
                        null
                    }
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
    val totalBytes: Int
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
 * Unified HLS segment & `#EXT-X-MAP` tracker shared across zero-connection tap mode and
 * pause-fallback standalone `.m3u8` polling.
 *
 * Guarantees exact deduplication and coverage completeness for both standard `#EXTINF` full
 * segments and Apple LL-HLS `#EXT-X-PART` partial segments:
 * - Stages in-progress `#EXT-X-PART` payloads per parent sequence number BEFORE committing to disk.
 * - Allows a full `#EXTINF` segment for `seq` to supersede staged (uncommitted) parts of `seq`.
 * - Never writes full `seq` if any partial segment of `seq` was already committed to disk.
 * - Never writes duplicate partial segments if full `seq` or `(seq, partIndex)` was already staged or committed.
 */
internal class HlsSegmentTracker {

    private val recentSegmentKeys = LiveStreamRecorder.RecentSegmentKeyRing(capacity = RECENT_KEY_CAPACITY)

    var writtenInitMapKey: String? = null

    private val cachedInitMaps = object : LinkedHashMap<String, ByteArray>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?): Boolean =
            size > MAX_CACHED_INIT_MAPS
    }

    private val completedFullSequences = object : LinkedHashMap<Long, Boolean>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Boolean>?): Boolean =
            size > MAX_TRACKED_SEQUENCES
    }

    private val writtenPartsBySequence =
        object : LinkedHashMap<Long, MutableSet<Int>>(64, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<Long, MutableSet<Int>>?
            ): Boolean = size > MAX_TRACKED_SEQUENCES
        }

    private data class ScopedSequenceKey(
        val sourceScopeKey: String,
        val sequenceNumber: Long
    )

    private val stagedPartsBySequence = TreeMap<Long, TreeMap<Int, StagedHlsPart>>()
    private val stagedDedupKeys = HashSet<String>()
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
        get() = lastFullSequence != Long.MIN_VALUE ||
            completedFullSequences.isNotEmpty() ||
            writtenPartsBySequence.isNotEmpty()

    fun cacheInitMap(cacheKey: String?, bytes: ByteArray?) {
        if (!cacheKey.isNullOrEmpty() && bytes != null && bytes.isNotEmpty()) {
            cachedInitMaps[cacheKey] = bytes
        }
    }

    fun getCachedInitMap(cacheKey: String?): ByteArray? =
        if (cacheKey.isNullOrEmpty()) null else cachedInitMaps[cacheKey]

    fun hasCachedInitMap(cacheKey: String?): Boolean =
        getCachedInitMap(cacheKey)?.isNotEmpty() == true

    fun markInitMapWritten(cacheKey: String?) {
        if (!cacheKey.isNullOrEmpty()) {
            writtenInitMapKey = cacheKey
        }
    }

    fun isInitMapCurrentlyAvailable(cacheKey: String?): Boolean {
        if (cacheKey.isNullOrEmpty()) return false
        return hasCachedInitMap(cacheKey) || writtenInitMapKey == cacheKey
    }

    fun isInitMapSatisfied(cacheKey: String?): Boolean = isInitMapCurrentlyAvailable(cacheKey)

    fun rememberSkippedKey(dedupKey: String) {
        if (dedupKey.isNotEmpty()) {
            recentSegmentKeys.add(dedupKey)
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

    fun hasAlreadyCommittedDedupKey(dedupKey: String): Boolean =
        dedupKey.isNotEmpty() && recentSegmentKeys.contains(dedupKey)

    fun handleMediaSequenceResetIfNeeded(playlistLastSequence: Long) {
        if (wouldResetForMediaSequence(playlistLastSequence)) {
            resetSequenceTrackingKeepDedupKeys()
        }
    }

    fun resetSequenceTrackingKeepDedupKeys() {
        lastFullSequence = Long.MIN_VALUE
        completedFullSequences.clear()
        writtenPartsBySequence.clear()
        stagedPartsBySequence.clear()
        stagedDedupKeys.clear()
        publishedSegmentPartSpecs.clear()
        totalStagedBytes = 0L
    }

    /**
     * Resets sequence-number deduplication state and `#EXT-X-MAP` written tracking when switching
     * to a distinct media source scope so independent timelines reusing the same sequence numbers
     * (e.g. `seq 100`) or relative segment paths are never swallowed.
     *
     * When [preserveRecentDedupKeys] is `true` (explicit standalone `streamRenewer` token refresh
     * of the same broadcast), recently written normalized URL keys are retained to deduplicate
     * overlapping boundary segments across reconnect.
     */
    fun resetForNewSourceScope(preserveRecentDedupKeys: Boolean = false) {
        lastFullSequence = Long.MIN_VALUE
        completedFullSequences.clear()
        writtenPartsBySequence.clear()
        writtenInitMapKey = null
        if (!preserveRecentDedupKeys) {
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

    fun hasAnyWrittenPartForSequence(sequenceNumber: Long): Boolean =
        writtenPartsBySequence[sequenceNumber]?.isNotEmpty() == true

    fun hasAnyStagedParts(): Boolean = stagedPartsBySequence.isNotEmpty()

    fun hasStagedPartsForSequence(sequenceNumber: Long): Boolean =
        stagedPartsBySequence[sequenceNumber]?.isNotEmpty() == true

    fun isPartStaged(parentSequenceNumber: Long, partIndex: Int, dedupKey: String): Boolean {
        if (dedupKey.isNotEmpty() && stagedDedupKeys.contains(dedupKey)) return true
        return stagedPartsBySequence[parentSequenceNumber]?.containsKey(partIndex) == true
    }

    fun stagePartSegment(part: StagedHlsPart): Boolean {
        if (completedFullSequences.containsKey(part.parentSequenceNumber)) return false
        if (writtenPartsBySequence[part.parentSequenceNumber]?.contains(part.partIndex) == true) return false
        if (part.dedupKey.isNotEmpty() &&
            (recentSegmentKeys.contains(part.dedupKey) || stagedDedupKeys.contains(part.dedupKey))
        ) {
            return false
        }
        val seqMap = stagedPartsBySequence.getOrPut(part.parentSequenceNumber) { TreeMap() }
        if (seqMap.containsKey(part.partIndex)) return false
        seqMap[part.partIndex] = part
        if (part.dedupKey.isNotEmpty()) {
            stagedDedupKeys.add(part.dedupKey)
        }
        totalStagedBytes += part.totalBytes.toLong()
        return true
    }

    fun discardStagedParts(sequenceNumber: Long) {
        val removed = stagedPartsBySequence.remove(sequenceNumber) ?: return
        for (part in removed.values) {
            totalStagedBytes = (totalStagedBytes - part.totalBytes.toLong()).coerceAtLeast(0L)
            if (part.dedupKey.isNotEmpty()) {
                stagedDedupKeys.remove(part.dedupKey)
            }
        }
    }

    fun takeStagedSequenceForCommit(sequenceNumber: Long): StagedSequenceFlush? {
        val seqMap = stagedPartsBySequence.remove(sequenceNumber) ?: return null
        if (seqMap.isEmpty()) return null
        for (part in seqMap.values) {
            totalStagedBytes = (totalStagedBytes - part.totalBytes.toLong()).coerceAtLeast(0L)
            if (part.dedupKey.isNotEmpty()) {
                stagedDedupKeys.remove(part.dedupKey)
            }
        }

        val alreadyWrittenMax = writtenPartsBySequence[sequenceNumber]?.maxOrNull()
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
        val alreadyWrittenMax = writtenPartsBySequence[sequenceNumber]?.maxOrNull()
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

    fun isFullSegmentAlreadyCovered(sequenceNumber: Long?, dedupKey: String): Boolean {
        if (dedupKey.isNotEmpty() && recentSegmentKeys.contains(dedupKey)) return true
        if (sequenceNumber != null) {
            if (completedFullSequences.containsKey(sequenceNumber)) return true
            if (hasAnyWrittenPartForSequence(sequenceNumber)) return true
        }
        return false
    }

    fun isPartSegmentAlreadyCovered(
        sequenceNumber: Long?,
        partIndex: Int,
        dedupKey: String
    ): Boolean {
        if (dedupKey.isNotEmpty() &&
            (recentSegmentKeys.contains(dedupKey) || stagedDedupKeys.contains(dedupKey))
        ) {
            return true
        }
        if (sequenceNumber != null) {
            if (completedFullSequences.containsKey(sequenceNumber)) return true
            if (writtenPartsBySequence[sequenceNumber]?.contains(partIndex) == true) return true
            if (stagedPartsBySequence[sequenceNumber]?.containsKey(partIndex) == true) return true
        }
        return false
    }

    fun shouldWriteFullSegment(
        sequenceNumber: Long?,
        dedupKey: String,
        enforceMonotonicSequence: Boolean = false
    ): Boolean {
        if (dedupKey.isNotEmpty() && recentSegmentKeys.contains(dedupKey)) {
            if (sequenceNumber != null && sequenceNumber > lastFullSequence) {
                lastFullSequence = sequenceNumber
            }
            return false
        }
        if (sequenceNumber != null) {
            if (completedFullSequences.containsKey(sequenceNumber)) return false
            if (hasAnyWrittenPartForSequence(sequenceNumber)) {
                if (sequenceNumber > lastFullSequence) {
                    lastFullSequence = sequenceNumber
                }
                return false
            }
            if (enforceMonotonicSequence && sequenceNumber <= lastFullSequence) {
                return false
            }
        }
        return true
    }

    fun markFullSegmentWritten(sequenceNumber: Long?, dedupKey: String) {
        if (dedupKey.isNotEmpty()) {
            recentSegmentKeys.add(dedupKey)
        }
        if (sequenceNumber != null) {
            discardStagedParts(sequenceNumber)
            completedFullSequences[sequenceNumber] = true
            if (sequenceNumber > lastFullSequence) {
                lastFullSequence = sequenceNumber
            }
        }
    }

    fun shouldWritePartSegment(
        parentSequenceNumber: Long?,
        partIndex: Int,
        dedupKey: String,
        enforceMonotonicSequence: Boolean = false
    ): Boolean {
        if (dedupKey.isNotEmpty() &&
            (recentSegmentKeys.contains(dedupKey) || stagedDedupKeys.contains(dedupKey))
        ) {
            return false
        }
        if (parentSequenceNumber != null) {
            if (completedFullSequences.containsKey(parentSequenceNumber)) return false
            val existingParts = writtenPartsBySequence[parentSequenceNumber]
            if (existingParts?.contains(partIndex) == true) return false
            if (stagedPartsBySequence[parentSequenceNumber]?.containsKey(partIndex) == true) return false
            if (enforceMonotonicSequence && lastFullSequence != Long.MIN_VALUE) {
                if (parentSequenceNumber < lastFullSequence) return false
                if (parentSequenceNumber == lastFullSequence &&
                    existingParts != null &&
                    existingParts.any { it >= partIndex }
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
        dedupKey: String
    ) {
        if (dedupKey.isNotEmpty()) {
            recentSegmentKeys.add(dedupKey)
        }
        if (parentSequenceNumber != null) {
            writtenPartsBySequence.getOrPut(parentSequenceNumber) { HashSet() }.add(partIndex)
            if (parentSequenceNumber > lastFullSequence) {
                lastFullSequence = parentSequenceNumber
            }
        }
    }

    companion object {
        private const val RECENT_KEY_CAPACITY = 64
        private const val MAX_CACHED_INIT_MAPS = 4
        private const val MAX_TRACKED_SEQUENCES = 32
        private const val COMPLETE_DURATION_EPSILON_SEC = 0.05
    }
}
