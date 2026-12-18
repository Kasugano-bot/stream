package io.github.kasuganobot.stream.recorder

import io.github.kasuganobot.stream.core.platform.FlvStreamTapListener
import io.github.kasuganobot.stream.core.platform.FlvTapBootstrap
import io.github.kasuganobot.stream.core.platform.HlsStreamTapListener
import io.github.kasuganobot.stream.core.platform.HlsTapByteRange
import io.github.kasuganobot.stream.core.platform.HlsTappedSegment
import io.github.kasuganobot.stream.player.FlvConstants
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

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
        val accountedBytes: Int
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
    private val maxMediaTags: Int = MAX_FLV_TAP_QUEUE_TAGS
) : FlvStreamTapListener {

    val channel = Channel<FlvTapEvent>(Channel.UNLIMITED)

    private val queuedMediaBytes = AtomicLong(0L)
    private val queuedMediaTags = AtomicInteger(0)
    private val overflowDropped = AtomicBoolean(false)
    val detached = AtomicBoolean(false)
    val lastMediaArrivalAtMs = AtomicLong(0L)

    override fun onSourceReset(bootstrap: FlvTapBootstrap) {
        channel.trySend(FlvTapEvent.SourceReset(bootstrap))
    }

    override fun onFlvHeader(sourceGeneration: Long, headerBytes: ByteArray) {
        channel.trySend(FlvTapEvent.FlvHeader(sourceGeneration, headerBytes))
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
        if (isControlTag) {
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
            return
        }

        lastMediaArrivalAtMs.set(recorderMonotonicMs())
        val byteLen = raw.size.coerceAtLeast(0)
        val afterBytes = queuedMediaBytes.addAndGet(byteLen.toLong())
        val afterTags = queuedMediaTags.incrementAndGet()
        if (afterBytes > maxMediaBytes || afterTags > maxMediaTags) {
            queuedMediaBytes.addAndGet(-byteLen.toLong())
            queuedMediaTags.decrementAndGet()
            overflowDropped.set(true)
            return
        }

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
            queuedMediaBytes.addAndGet(-byteLen.toLong())
            queuedMediaTags.decrementAndGet()
        }
    }

    override fun onTapDetached(reason: String) {
        detached.set(true)
        channel.trySend(FlvTapEvent.TapDetached(reason))
    }

    fun onEventConsumed(event: FlvTapEvent) {
        if (event is FlvTapEvent.Tag && event.accountedBytes > 0) {
            queuedMediaBytes.addAndGet(-event.accountedBytes.toLong())
            queuedMediaTags.decrementAndGet()
        }
    }

    fun consumeOverflowDropped(): Boolean = overflowDropped.getAndSet(false)

    companion object {
        const val MAX_FLV_TAP_QUEUE_BYTES: Long = 6L * 1024L * 1024L
        const val MAX_FLV_TAP_QUEUE_TAGS: Int = 512
    }
}

internal sealed interface HlsTapEvent {
    class PlaylistFormatResolved(
        val sourceGeneration: Long,
        val usesFmp4InitMap: Boolean,
        val hasIncompatibleExternalAudio: Boolean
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
    ) : HlsTapEvent

    class TapDetached(val reason: String) : HlsTapEvent
}

/**
 * Non-blocking bounded HLS tap event queue (`8 MiB` media byte budget) receiving complete
 * playlists, `#EXT-X-MAP` initialization segments, and media/LL-HLS part segments from ExoPlayer.
 */
internal class HlsTapEventQueue(
    private val maxMediaBytes: Long = MAX_HLS_TAP_QUEUE_BYTES
) : HlsStreamTapListener {

    val channel = Channel<HlsTapEvent>(Channel.UNLIMITED)

    private val queuedMediaBytes = AtomicLong(0L)
    private val overflowDropped = AtomicBoolean(false)
    val detached = AtomicBoolean(false)
    val incompatibleExternalAudio = AtomicBoolean(false)
    val lastMediaArrivalAtMs = AtomicLong(0L)

    override fun onPlaylistFormatResolved(
        sourceGeneration: Long,
        usesFmp4InitMap: Boolean,
        hasIncompatibleExternalAudio: Boolean
    ) {
        if (hasIncompatibleExternalAudio) {
            incompatibleExternalAudio.set(true)
        }
        channel.trySend(
            HlsTapEvent.PlaylistFormatResolved(
                sourceGeneration = sourceGeneration,
                usesFmp4InitMap = usesFmp4InitMap,
                hasIncompatibleExternalAudio = hasIncompatibleExternalAudio
            )
        )
    }

    override fun onInitSegment(
        sourceGeneration: Long,
        cacheKey: String,
        url: String,
        byteRange: HlsTapByteRange?,
        bytes: ByteArray
    ) {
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

    override fun onMediaSegment(segment: HlsTappedSegment) {
        lastMediaArrivalAtMs.set(recorderMonotonicMs())
        val byteLen = segment.totalBytes.coerceAtLeast(0)
        val afterBytes = queuedMediaBytes.addAndGet(byteLen.toLong())
        if (afterBytes > maxMediaBytes) {
            queuedMediaBytes.addAndGet(-byteLen.toLong())
            overflowDropped.set(true)
            return
        }
        val event = HlsTapEvent.MediaSegment(segment = segment, accountedBytes = byteLen)
        if (!channel.trySend(event).isSuccess) {
            queuedMediaBytes.addAndGet(-byteLen.toLong())
        }
    }

    override fun onTapDetached(reason: String) {
        detached.set(true)
        channel.trySend(HlsTapEvent.TapDetached(reason))
    }

    fun onEventConsumed(event: HlsTapEvent) {
        if (event is HlsTapEvent.MediaSegment && event.accountedBytes > 0) {
            queuedMediaBytes.addAndGet(-event.accountedBytes.toLong())
        }
    }

    fun consumeOverflowDropped(): Boolean = overflowDropped.getAndSet(false)

    companion object {
        const val MAX_HLS_TAP_QUEUE_BYTES: Long = 8L * 1024L * 1024L
    }
}

/**
 * Unified HLS segment & `#EXT-X-MAP` tracker shared across zero-connection tap mode and
 * pause-fallback standalone `.m3u8` polling.
 *
 * Guarantees exact deduplication for both standard `#EXTINF` full segments and Apple LL-HLS
 * `#EXT-X-PART` partial segments:
 * - Never writes full `seq` if any partial segment of `seq` was already written.
 * - Never writes duplicate partial segments if full `seq` (or that `(seq, partIndex)`) was already written.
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

    var lastFullSequence: Long = Long.MIN_VALUE
        private set

    fun cacheInitMap(cacheKey: String?, bytes: ByteArray?) {
        if (!cacheKey.isNullOrEmpty() && bytes != null && bytes.isNotEmpty()) {
            cachedInitMaps[cacheKey] = bytes
        }
    }

    fun getCachedInitMap(cacheKey: String?): ByteArray? =
        if (cacheKey.isNullOrEmpty()) null else cachedInitMaps[cacheKey]

    fun rememberSkippedKey(dedupKey: String) {
        if (dedupKey.isNotEmpty()) {
            recentSegmentKeys.add(dedupKey)
        }
    }

    fun handleMediaSequenceResetIfNeeded(playlistLastSequence: Long) {
        if (lastFullSequence != Long.MIN_VALUE && playlistLastSequence < lastFullSequence) {
            resetSequenceTrackingKeepDedupKeys()
        }
    }

    fun resetSequenceTrackingKeepDedupKeys() {
        lastFullSequence = Long.MIN_VALUE
        completedFullSequences.clear()
        writtenPartsBySequence.clear()
    }

    fun hasAnyWrittenPartForSequence(sequenceNumber: Long): Boolean =
        writtenPartsBySequence[sequenceNumber]?.isNotEmpty() == true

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
        if (dedupKey.isNotEmpty() && recentSegmentKeys.contains(dedupKey)) return false
        if (parentSequenceNumber != null) {
            if (completedFullSequences.containsKey(parentSequenceNumber)) return false
            val existingParts = writtenPartsBySequence[parentSequenceNumber]
            if (existingParts?.contains(partIndex) == true) return false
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
    }
}
