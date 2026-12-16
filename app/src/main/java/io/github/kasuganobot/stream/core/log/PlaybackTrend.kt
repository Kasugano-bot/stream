package io.github.kasuganobot.stream.core.log

/**
 * Compare two non-overlapping spans of six minute samples in an exported session. Input has
 * already passed PlaybackDigest's field validation. Only hold the rolling tail and the first
 * completed result. No timers or additional writes while watching.
 */
internal class PlaybackTrend {
    private data class Sample(val atMs: Long, val metrics: String) {
        fun field(key: String): String {
            val start = metrics.indexOf(" $key=")
            if (start < 0) return "-"
            val offset = start + key.length + 2
            return metrics.substring(offset, metrics.indexOf(' ', offset).takeIf { it >= 0 } ?: metrics.length)
        }
    }

    private val tail = ArrayDeque<Sample>(6)
    private var early: String? = null
    private var earlyEnd = 0L

    fun observe(metrics: String) {
        val at = metrics.substringAfter(" atMs=", "").substringBefore(' ').toLongOrNull() ?: return
        val previous = tail.lastOrNull()
        if (previous != null) {
            if (at <= previous.atMs) return
            if (at - previous.atMs !in 45_000L..90_000L) tail.clear()
        }
        if (tail.size == 6) tail.removeFirst()
        tail.addLast(Sample(at, metrics))
        // Don't mistake the middle of a rotated log for the start of playback.
        if (early == null && tail.size == 6 && at <= 600_000L) {
            early = describe()
            earlyEnd = at
        }
    }

    fun render(playedMs: Long): String {
        if (playedMs < 12 * 60_000L || tail.size != 6 || tail.first().atMs < earlyEnd) return ""
        val latest = describe() ?: return ""
        return buildString {
            early?.let { appendLine("  WatchTrend period=early $it") }
            appendLine("  WatchTrend period=latest $latest")
        }
    }

    private fun describe(): String? {
        val a = tail.first()
        val b = tail.last()
        if (a.field("gaps") != b.field("gaps")) return null
        val output = StringBuilder("fromMs=${a.atMs} toMs=${b.atMs}")
        for (key in counters) {
            val before = a.field(key).toLongOrNull() ?: return null
            val after = b.field(key).toLongOrNull() ?: return null
            if (before < 0 || after < before) return null
            output.append(" $key=${after - before}")
        }
        for (key in gauges) {
            val before = a.field(key).toLongOrNull() ?: continue
            val after = b.field(key).toLongOrNull() ?: continue
            output.append(" $key=$before->$after")
        }
        for (key in conditions) {
            val value = a.field(key)
            output.append(" $key=").append(if (tail.all { it.field(key) == value }) value else "mixed")
        }
        return output.toString()
    }

    private companion object {
        val counters = listOf("playMs", "rebuffer", "rebufferMs", "videoOut", "dropped", "audioOut")
        val gauges = listOf("heapMiB", "nativeMiB", "battDc")
        val conditions = listOf("mode", "fmt", "screen", "net")
    }
}
