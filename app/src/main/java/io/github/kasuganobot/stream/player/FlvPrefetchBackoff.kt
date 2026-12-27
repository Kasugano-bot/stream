package io.github.kasuganobot.stream.player

/** Single reader, monotonic clock. A failed speculative renewal never spends the EOF retry budget. */
internal class FlvPrefetchBackoff {
    private var nextAttempt = Long.MIN_VALUE
    private var delayMs = 2_000L

    fun permits(nowMs: Long): Boolean = nowMs >= nextAttempt

    fun failed(nowMs: Long) {
        nextAttempt = nowMs + delayMs
        delayMs = (delayMs * 2).coerceAtMost(30_000L)
    }

    fun reset() {
        nextAttempt = Long.MIN_VALUE
        delayMs = 2_000L
    }
}
