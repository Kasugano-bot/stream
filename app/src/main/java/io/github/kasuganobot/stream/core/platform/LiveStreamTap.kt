package io.github.kasuganobot.stream.core.platform

import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.PlayableStream

/**
 * Snapshot of cached FLV container & codec bootstrap headers from the active playback splicer.
 *
 * Allows [io.github.kasuganobot.stream.recorder.LiveStreamRecorder] to attach mid-stream (minutes
 * or hours after playback started) and immediately write a self-contained `.flv` file starting at
 * the next keyframe with **zero extra HTTP stream connections**.
 */
class FlvTapBootstrap(
    val sourceGeneration: Long,
    val flvHeaderBytes: ByteArray?,
    val scriptTagRaw: ByteArray?,
    val videoSeqHeaderTagRaw: ByteArray?,
    val audioSeqHeaderTagRaw: ByteArray?,
    val hasVideoTrack: Boolean,
    val hasAudioTrack: Boolean
)

/**
 * Non-blocking callback invoked on the player's loader thread as tag-aligned FLV headers and tags
 * are emitted by `FlvTagSplicer`.
 *
 * Implementations MUST NEVER block on disk/network I/O or mutate [raw] byte arrays in place.
 */
interface FlvStreamTapListener {
    fun onSourceReset(bootstrap: FlvTapBootstrap)
    fun onFlvHeader(sourceGeneration: Long, headerBytes: ByteArray)
    /** [segmentIndex] advances on in-place renewal, even if the source generation is unchanged. */
    fun onFlvTag(
        sourceGeneration: Long,
        raw: ByteArray,
        type: Int,
        timestampMs: Long,
        ptsMs: Long,
        isKeyframe: Boolean,
        isSequenceHeader: Boolean,
        segmentIndex: Int = 0
    )
    /**
     * The loader owns [buffer] until this call returns. Legacy listeners receive an owned copy.
     * Bounded queues may reject excess data before copying it off the playback thread.
     */
    fun onFlvTagSlice(
        sourceGeneration: Long, buffer: ByteArray, offset: Int, length: Int,
        type: Int, timestampMs: Long, ptsMs: Long, isKeyframe: Boolean,
        isSequenceHeader: Boolean, segmentIndex: Int
    ) {
        onFlvTag(sourceGeneration, buffer.copyOfRange(offset, offset + length), type,
            timestampMs, ptsMs, isKeyframe, isSequenceHeader, segmentIndex)
    }
    fun onTapDetached(reason: String)
}

/**
 * Byte-range specification for `#EXT-X-BYTERANGE` and `#EXT-X-MAP:BYTERANGE` HLS requests.
 */
data class HlsTapByteRange(
    val offset: Long,
    val length: Long
) {
    val cacheKeySuffix: String
        get() = "#$offset:$length"
}

/**
 * Authoritative LL-HLS published `#EXTINF` segment part-coverage specification derived from a
 * Media playlist: proves that full segment [sequenceNumber] (duration [durationSec]) within
 * [sourceScopeKey] was published with [expectedPartCount] contiguous non-preload `#EXT-X-PART`
 * entries (`0..expectedPartCount-1`) whose canonical part dedup keys exactly match
 * [expectedPartKeys] and whose summed duration matches [durationSec].
 */
data class HlsPublishedSegmentPartSpec(
    val sequenceNumber: Long,
    val durationSec: Double,
    val expectedPartCount: Int,
    val sourceScopeKey: String = "",
    val expectedPartKeys: List<String> = emptyList(),
    val sourceScopeRevision: Long = 0L
)

/**
 * Snapshot of cached HLS variant format and `#EXT-X-MAP` initialization segment from the active
 * playback HLS tap hub.
 */
class HlsTapBootstrap(
    val sourceGeneration: Long,
    val playlistKnown: Boolean,
    val usesFmp4InitMap: Boolean,
    val hasIncompatibleExternalAudio: Boolean,
    val initMapCacheKey: String?,
    val initMapUrl: String?,
    val initMapByteRange: HlsTapByteRange?,
    val initMapBytes: ByteArray?,
    val publishedSegmentPartSpecs: List<HlsPublishedSegmentPartSpec> = emptyList(),
    val sourceScopeKey: String = "",
    val sourceScopeRevision: Long = 0L,
    val initMapCommitVersion: Long = 0L
)

/**
 * Complete, clean-EOF HLS media segment (or Apple LL-HLS `#EXT-X-PART` partial segment) teed
 * in-memory from ExoPlayer's `HlsMediaSource`.
 *
 * Partial/aborted HTTP reads that do not reach `C.RESULT_END_OF_INPUT` are never emitted.
 * [chunks] contains immutable byte slabs whose valid byte counts are [chunkLengths] (summing to [totalBytes]).
 */
class HlsTappedSegment(
    val sourceGeneration: Long,
    val url: String,
    val byteRange: HlsTapByteRange?,
    val sequenceNumber: Long?,
    val partIndex: Int?,
    val usesFmp4InitMap: Boolean,
    val initMapCacheKey: String?,
    val initMapUrl: String?,
    val initMapByteRange: HlsTapByteRange?,
    val chunks: List<ByteArray>,
    val chunkLengths: IntArray,
    val totalBytes: Int,
    val durationSec: Double = 0.0,
    val targetDurationSec: Double = 0.0,
    val sourceScopeKey: String = "",
    val sourceScopeRevision: Long = 0L,
    val minRequiredInitCommitVersion: Long = 0L
)

/**
 * Non-blocking callback invoked when complete HLS playlists, `#EXT-X-MAP` initialization segments,
 * or media segments reach clean `RESULT_END_OF_INPUT` EOF in ExoPlayer.
 *
 * Implementations MUST NEVER perform blocking disk/network I/O on the callback thread.
 */
interface HlsStreamTapListener {
    fun onPlaylistFormatResolved(
        sourceGeneration: Long,
        usesFmp4InitMap: Boolean,
        hasIncompatibleExternalAudio: Boolean,
        sourceScopeRevision: Long = 0L
    )

    /**
     * Notifies the attached listener whenever the active Media playlist source scope changes
     * (new tap generation or media playlist URL change), so previously staged LL-HLS parts from
     * an earlier scope can be settled immediately before new-scope specs/segments arrive.
     */
    fun onSourceScopeChanged(
        sourceGeneration: Long,
        sourceScopeKey: String,
        sourceScopeRevision: Long = 0L
    ) {}

    fun onInitSegment(
        sourceGeneration: Long,
        cacheKey: String,
        url: String,
        byteRange: HlsTapByteRange?,
        bytes: ByteArray,
        sourceScopeRevision: Long = 0L,
        initCommitVersion: Long = 0L
    )

    /**
     * Notifies the attached listener whenever a previously registered `#EXT-X-MAP` initialization
     * segment [cacheKey] is revoked due to a playlist role conflict, alias collision, or direct
     * role flip (`INIT -> MEDIA`), so queues and trackers drop delayed callbacks and evict cached
     * copies at or below [revokedUpToCommitVersion].
     */
    fun onInitSegmentRevoked(
        sourceGeneration: Long,
        cacheKey: String,
        sourceScopeRevision: Long = 0L,
        revokedUpToCommitVersion: Long = 0L
    ) {}

    fun onMediaSegment(segment: HlsTappedSegment)

    /**
     * Notifies the attached listener of authoritative LL-HLS `#EXTINF` segment part-coverage specs
     * observed in a Media playlist so staged `#EXT-X-PART` fragments can only be treated as
     * complete when provably matching the published `#EXTINF` manifest.
     */
    fun onPublishedSegmentPartSpecs(
        sourceGeneration: Long,
        specs: List<HlsPublishedSegmentPartSpec>
    ) {}

    /**
     * Notifies the attached listener when a complete media segment could not be teed
     * (e.g. exceeded the single-segment in-memory cap) so recording can flag a partial gap
     * instead of silently claiming a clean save.
     */
    fun onMediaSegmentDropped(
        sourceGeneration: Long,
        reason: String,
        sourceScopeRevision: Long = 0L
    ) {}

    fun onTapDetached(reason: String)
}

/**
 * Handle returned when attaching a tap listener to [LiveStreamTapProvider].
 */
interface LiveStreamTapSubscription : AutoCloseable {
    val isAttached: Boolean
    override fun close()
}

class FlvTapAttachment(
    val subscription: LiveStreamTapSubscription,
    val initialBootstrap: FlvTapBootstrap,
    /** Last activated request on this tap. Remains readable after the player stops. */
    val latestStream: () -> PlayableStream? = { null }
)

class HlsTapAttachment(
    val subscription: LiveStreamTapSubscription,
    val initialBootstrap: HlsTapBootstrap
)

/**
 * Decoupled stream-multiplexing contract implemented by `StreamPlayerController` so
 * `LiveStreamRecorder` can reuse the active playback connection (`0` duplicate pull connections)
 * while seamlessly falling back to standalone pull if playback is paused or interrupted by a call.
 */
interface LiveStreamTapProvider {
    /**
     * Returns `true` when the player is actively pulling live network data (not stopped, not
     * user-paused, and not suppressed by a phone call / transient audio focus loss) for [room]/[stream].
     */
    fun isActivelyStreamingForTap(room: LiveRoom, stream: PlayableStream): Boolean

    /**
     * Attaches a non-blocking FLV tag tap if the player is currently configured for an HTTP-FLV
     * stream matching [room]/[stream], or returns `null` if no matching FLV session is open.
     */
    fun attachFlvTap(
        room: LiveRoom,
        stream: PlayableStream,
        listener: FlvStreamTapListener
    ): FlvTapAttachment?

    /**
     * Attaches a non-blocking HLS segment tap if the player is currently configured for an HLS
     * stream matching [room]/[stream], or returns `null` if no matching HLS session is open.
     */
    fun attachHlsTap(
        room: LiveRoom,
        stream: PlayableStream,
        listener: HlsStreamTapListener
    ): HlsTapAttachment?
}
