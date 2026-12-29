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
    val targetKbps = when (rank) {
        1 -> 6_000
        2 -> 3_000
        else -> 1_000
    }
    val measured = videos.filter { it.bitrate > 0 }
    val withinBudget = measured.filter { it.bitrate <= targetKbps }.maxByOrNull { it.bitrate }
    if (withinBudget != null) return withinBudget
    val fallback = if (rank >= 3) videos.lastOrNull() else ordinal
    if (fallback?.bitrate == 0) return fallback
    return measured.minByOrNull { it.bitrate } ?: fallback
}
