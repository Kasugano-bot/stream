package io.github.kasuganobot.stream.core.media

import io.github.kasuganobot.stream.core.model.StreamQuality

internal const val TV_FULL_HD_RANK = 4
internal const val TV_FULL_HD_UNAVAILABLE = "当前线路没有可用的 1080p 或更低画质"

internal fun exceedsFullHd(width: Int, height: Int): Boolean =
    maxOf(width, height) > 1920 || minOf(width, height) > 1080

// Some providers report only a display name. Parse explicit pixel counts, never
// a rate ID, "4M", "4000K" or an opaque SDK key (e.g. Douyin's "uhd").
private val dimensions = Regex("""(?<!\d)([1-9]\d{2,4})\s*[xX×]\s*([1-9]\d{2,4})(?!\d)""")
private val progressive = Regex("""(?<!\d)([1-9]\d{2,4})\s*[pP]""")
private val largerThanHd = Regex("""(?i)(?<![\d.])(?:[248](?:\.\d+)?\s*k(?!b)|uhd|qhd)""")
private val fullHd = Regex("""(?i)(?<![a-z])(?:fhd|full\s*hd)(?![a-z])""")

// Negative = explicitly too large. Zero = no reliable resolution information.
internal fun StreamQuality.tvShortEdge(): Int {
    if (exceedsFullHd(width, height)) return -1
    if (width > 0 && height > 0) return minOf(width, height)
    dimensions.find(name)?.let { match ->
        val w = match.groupValues[1].toInt()
        val h = match.groupValues[2].toInt()
        return if (exceedsFullHd(w, h)) -1 else minOf(w, h)
    }
    if (largerThanHd.containsMatchIn(name)) return -1
    progressive.find(name)?.let { match ->
        val pixels = match.groupValues[1].toInt()
        return if (pixels > 1080) -1 else pixels
    }
    return if (fullHd.containsMatchIn(name)) 1080 else 0
}

internal fun StreamQuality.aboveFullHd(): Boolean = tvShortEdge() < 0

/** Choose a real rendition. The video decoder still reports the actual size after preparation. */
internal fun preferredFullHdQuality(qualities: List<StreamQuality>): StreamQuality? {
    val candidates = qualities.filterNot { it.isAudioOnly }.map { it to it.tvShortEdge() }
    val sized = candidates.filter { it.second > 0 }
    if (sized.isNotEmpty()) {
        return sized.maxWithOrNull(
            compareBy<Pair<StreamQuality, Int>> { it.second }
                .thenBy { it.first.hasAvc() }
                .thenBy { it.first.frameRate in 23.0..31.0 }
                .thenBy { it.first.frameRate in 23.0..61.0 }
                .thenBy { it.first.bitrate }
        )?.first
    }
    // With no sizes, prefer a normal Blu-ray/transcoded tier over the unbounded source.
    // A room offering only a source plus 720p/SD often carries 1080p in that source.
    val unknown = candidates.filter { it.second == 0 }.map { it.first }
    return unknown.filter { it.bitrate in 3_001..6_000 }.maxByOrNull { it.bitrate }
        ?: unknown.firstOrNull { "蓝光" in it.name && "原画" !in it.name && it.bitrate <= 8_000 }
        ?: unknown.firstOrNull { it.bitrate in 6_001..8_000 }
        ?: unknown.firstOrNull { it.bitrate <= 0 }
        ?: unknown.filter { it.bitrate <= 3_000 }.maxByOrNull { it.bitrate }
        ?: unknown.minByOrNull { it.bitrate }
}
