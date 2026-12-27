package io.github.kasuganobot.stream.platform

/** Called under the client's connection lock. A handshake alone does not mean a stable stream. */
internal class DanmakuReconnectBackoff(
    private val baseMs: Long,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    private var openedAt: Long? = null
    var attempts: Int = 0
        private set

    fun reset() {
        openedAt = null
        attempts = 0
    }

    fun opened() {
        openedAt = nowMs()
    }

    fun nextDelayMs(fastFailoverMs: Long? = null): Long {
        if (openedAt?.let { nowMs() - it >= 15_000L } == true) attempts = 0
        openedAt = null
        val shift = attempts.coerceAtMost(4)
        if (attempts < Int.MAX_VALUE) attempts++
        return fastFailoverMs ?: (baseMs.coerceIn(0L, 30_000L) shl shift).coerceAtMost(30_000L)
    }
}
