package io.github.kasuganobot.stream.di

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Tracks
import io.github.kasuganobot.stream.core.media.aboveFullHd
import io.github.kasuganobot.stream.core.media.exceedsFullHd
import io.github.kasuganobot.stream.core.media.preferredFullHdQuality
import io.github.kasuganobot.stream.core.media.rankedVideoQuality
import io.github.kasuganobot.stream.core.media.tvShortEdge
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.model.StreamQuality
import io.github.kasuganobot.stream.ui.LiveRoomUiState

/** Keeping the current decoder is safe only while the confirmed tier is still in use.
 * During a retry the UI can retain the old quality after the player has failed. */
internal fun LiveRoomUiState.canPinTvQuality(
    requestedId: String, active: PlayableStream?, playerError: String?
): Boolean = errorMessage == null && playerError == null && (isPlaying || isBuffering) &&
    stream?.currentQuality?.id == requestedId && active == stream

/** A resolution request must not replace a working source after a CDN switch,
 * or if a provider answered with its default rendition instead of the lower one. */
internal class TvSoftwareStep(
    private val source: PlayableStream,
    private val generation: Long,
    private val fromPixels: Int,
    val target: StreamQuality
) {
    fun canApply(active: PlayableStream?, currentGeneration: Long, delivered: StreamQuality?): Boolean =
        active === source && currentGeneration == generation && delivered != null &&
            delivered.id == target.id && delivered.tvShortEdge() in 0..minOf(fromPixels - 1, 720)
}

/** One automatic choice for one room. A manual choice discards this object. */
internal class TvFullHdSession {
    // A URL renewal can run on an IO dispatcher while the UI is switching tiers.
    @Volatile private var rejectedId: String? = null

    // If the provider substituted an unlabelled source for e.g. Bilibili 400,
    // do not spend our only correction asking for the very same missing variant.
    private var requestedId: String? = null
    private data class Frames(
        val generation: Long, val qualityId: String, val pixels: Int,
        val ms: Long, val shown: Int, val dropped: Int
    )
    private var previous: Frames? = null
    private var slowStart: Frames? = null
    private var triedSlowerTier = false

    fun accepts(quality: StreamQuality): Boolean =
        !quality.isAudioOnly && quality.id != rejectedId && !quality.aboveFullHd()

    // A removed HLS rendition can resolve to the first (often 4K) variant instead.
    // Do not ask for the same missing id a second time.
    fun replacement(stream: PlayableStream, requestedId: String?): StreamQuality? =
        preferredFullHdQuality(stream.qualities.filter {
            it.id != requestedId && it.id != stream.currentQuality.id && it.id != rejectedId
        })

    /** A rendition can disappear between reading a master playlist and requesting it.
     * In that case inspect the new list just once, without repeating the missing id. */
    suspend fun resolveInitial(
        initial: PlayableStream,
        preselectedId: String?,
        resolve: suspend (String) -> Result<PlayableStream>
    ): Result<PlayableStream> {
        requestedId = preselectedId
        var current = initial
        if (preselectedId == null) {
            val preferred = preferredFullHdQuality(initial.qualities)
            if (preferred != null && preferred.id != initial.currentQuality.id) {
                val result = resolve(preferred.id)
                val actual = result.getOrNull()
                if (actual == null || !accepts(actual.currentQuality)) {
                    if (accepts(initial.currentQuality)) return Result.success(initial)
                    if (actual == null) return result
                }
                requestedId = preferred.id
                current = actual
            }
        }
        if (accepts(current.currentQuality)) return Result.success(current)
        val lower = replacement(current, requestedId) ?: return Result.success(current)
        requestedId = lower.id
        return resolve(lower.id)
    }

    // The real input format can disagree with the platform's label. Only one
    // corrective request per playback, even on subsequent track and size events.
    fun rejectOversize(stream: PlayableStream): StreamQuality? {
        if (rejectedId != null) return null
        val current = stream.currentQuality
        rejectedId = current.id
        val index = stream.qualities.indexOfFirst { it.id == current.id }
        val lower = stream.qualities.filterIndexed { i, other ->
            other.id != current.id && other.id != requestedId && (i > index ||
                (other.bitrate > 0 && other.bitrate < current.bitrate) ||
                (other.width > 0 && other.height > 0))
        }
        return preferredFullHdQuality(lower)
    }

    fun resetFrameWindow() {
        previous = null
        slowStart = null
    }

    // Called from the existing five-second telemetry sample for software video only.
    // Require two consecutive slow intervals. Some decoders report drops in a single
    // batch when skipping to a keyframe, so also check the total over both intervals.
    fun onSoftwareFrames(
        stream: PlayableStream, generation: Long, nowMs: Long, shortEdge: Int, shown: Int, dropped: Int
    ): TvSoftwareStep? {
        if (triedSlowerTier) return null
        val prior = previous
        previous = Frames(generation, stream.currentQuality.id, shortEdge, nowMs, shown, dropped)
        if (prior == null) return null
        val elapsed = nowMs - prior.ms
        val displayed = shown.toLong() - prior.shown
        val missed = dropped.toLong() - prior.dropped
        if (prior.generation != generation || prior.qualityId != stream.currentQuality.id ||
            prior.pixels != shortEdge || elapsed !in 4_000L..12_000L || shortEdge !in 481..1080 ||
            displayed < 0 || displayed * 1_000 > elapsed * 12 || missed < 0
        ) {
            slowStart = null
            return null
        }
        val start = slowStart
        slowStart = prior
        if (start == null || nowMs - start.ms !in 9_000L..20_000L) return null
        val totalShown = shown.toLong() - start.shown
        val totalMissed = dropped.toLong() - start.dropped
        val previousMissed = prior.dropped.toLong() - start.dropped
        val repeated = elapsed <= 8_000L && prior.ms - start.ms <= 8_000L &&
            missed >= 40 && missed >= 2 * displayed &&
            previousMissed >= 40 && previousMissed >= 2 * (totalShown - displayed)
        val batched = totalMissed >= 180 && totalMissed >= 4 * totalShown
        if (!repeated && !batched) return null
        val current = stream.currentQuality
        val index = stream.qualities.indexOfFirst { it.id == current.id }
        val lower = stream.qualities.filterIndexed { i, q ->
            val pixels = q.tvShortEdge()
            q.id != current.id && q.id != rejectedId && q.id != requestedId && !q.isAudioOnly &&
                (pixels in 1..minOf(shortEdge - 1, 720) ||
                    (pixels == 0 && q.bitrate in 1..3_000 &&
                        (if (current.bitrate > 0) q.bitrate < current.bitrate else i > index)))
        }
        val rank = if (shortEdge <= 720 || totalMissed >= 4 * totalShown) 3 else 2
        val target = rankedVideoQuality(lower, rank, isTv = true) ?: return null
        triedSlowerTier = true
        return TvSoftwareStep(stream, generation, shortEdge, target)
    }
}

// Prefer decoded pixels over the aspect-ratio-corrected UI dimensions. A device
// may reject all video tracks before producing any video-size notification.
internal fun Tracks.aboveFullHd(input: Format?): Boolean {
    val selected = isTypeSelected(C.TRACK_TYPE_VIDEO)
    if (selected && input != null && input.width > 0 && input.height > 0) {
        return exceedsFullHd(input.width, input.height)
    }
    var hasVideo = false
    for (group in groups) {
        if (group.type != C.TRACK_TYPE_VIDEO) continue
        for (i in 0 until group.length) {
            if (selected && !group.isTrackSelected(i)) continue
            val format = group.getTrackFormat(i)
            if (format.width <= 0 || format.height <= 0 || !exceedsFullHd(format.width, format.height)) {
                return false
            }
            hasVideo = true
        }
    }
    return hasVideo
}
