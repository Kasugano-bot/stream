package io.github.kasuganobot.stream.core.media

import io.github.kasuganobot.stream.core.model.StreamQuality

/**
 * TV presets are soft targets, not claims about decoder capability or actual bandwidth.
 * Prefer the best advertised video at or below the target. The source tier often has
 * bitrate 0 (unknown), and audio-only tracks can be interleaved anywhere in the list.
 * A subsequent explicit quality choice bypasses this initial selection.
 */
internal fun rankedVideoQuality(qualities: List<StreamQuality>, rank: Int, isTv: Boolean): StreamQuality? {
    val videos = qualities.filterNot { it.isAudioOnly }
    val options = if (!isTv && videos.isEmpty()) qualities else videos
    val ordinal = options.getOrNull(rank.coerceAtMost(options.lastIndex))
    if (!isTv || rank <= 0) return ordinal
    if (rank == TV_FULL_HD_RANK) return preferredFullHdQuality(videos)
    val targetKbps = when (rank) {
        1 -> 6_000
        2 -> 3_000
        else -> 1_000
    }
    val measured = videos.filter { it.bitrate > 0 }
    val withinBudget = measured.filter { it.bitrate <= targetKbps }
    if (withinBudget.isNotEmpty()) {
        val preferred = when (rank) {
            2 -> withinBudget.preferredTvVariant(shortEdge = 720, longEdge = 1280)
            3 -> withinBudget.preferredTvVariant(shortEdge = 480, longEdge = 854)
            else -> null
        }
        return preferred ?: withinBudget.maxByOrNull { it.bitrate }
    }
    val fallback = if (rank >= 3) videos.lastOrNull() else ordinal
    if (fallback?.bitrate == 0) return fallback
    return measured.minByOrNull { it.bitrate } ?: fallback
}

private fun List<StreamQuality>.preferredTvVariant(shortEdge: Int, longEdge: Int): StreamQuality? {
    // Compare both dimensions so portrait streams fit the same decoder budget.
    val candidates = filter {
        minOf(it.width, it.height) in 1..shortEdge && maxOf(it.width, it.height) <= longEdge
    }.ifEmpty {
        // When every stream exceeds the target, avoid jumping straight to e.g. 4K.
        // With incomplete sizes the original bitrate fallback is more reliable.
        if (any { it.width <= 0 || it.height <= 0 }) return null
        val smallest = minOf { it.width.toLong() * it.height }
        filter { it.width.toLong() * it.height == smallest }
    }
    // Prefer easier decoding within a tier. A 160p30 track should never displace 720p60
    // just because it has a lower frame rate.
    return candidates.maxWithOrNull(
        compareBy<StreamQuality> { minOf(it.width, it.height) }
            .thenBy { it.width >= it.height }
            .thenBy { it.hasAvc() }
            .thenBy { it.frameRate in 23.0..31.0 }
            .thenBy { it.frameRate in 23.0..61.0 }
            .thenBy { it.bitrate }
    )
}

internal fun StreamQuality.hasAvc(): Boolean = codecs?.split(',')?.any {
    when (it.trim().substringBefore('.').lowercase()) {
        "avc", "avc1", "avc3", "h264" -> true
        else -> false
    }
} == true
