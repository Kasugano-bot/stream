package io.github.kasuganobot.stream.player.diagnostics

/** Read the player's existing counters only at sample boundaries. No media path callbacks. */
internal data class StreamTotals(
    val atMs: Long,
    val generation: Long,
    val networkBytes: Long,
    val mediaBytes: Long,
    val mediaDurationMs: Long,
    val videoFrames: Long
) {
    fun since(previous: StreamTotals?): StreamRates? {
        if (previous == null || previous.generation != generation) return null
        val elapsed = atMs - previous.atMs
        if (elapsed !in 1_000L..PowerWindows.MAX_SAMPLE_GAP_MS) return null
        val duration = mediaDurationMs - previous.mediaDurationMs
        val bytes = mediaBytes - previous.mediaBytes
        val received = networkBytes - previous.networkBytes
        val frames = videoFrames - previous.videoFrames
        if (bytes < 0 || received < 0 || duration < 0 || frames < 0) return null

        // Playlists can arrive between media bursts. Do not turn their transfer rate
        // into a video bitrate, or add the durations of parallel audio and video tracks.
        return StreamRates(
            elapsed,
            networkBytesPerSec = received * 1000 / elapsed,
            mediaKbps = if (duration >= 250L && bytes > 0) bytes * 8 / duration else null,
            renderedFps = ((frames * 1000 + elapsed / 2) / elapsed).toInt()
        )
    }
}

internal data class StreamRates(
    val elapsedMs: Long,
    val networkBytesPerSec: Long,
    val mediaKbps: Long?,
    val renderedFps: Int
)
