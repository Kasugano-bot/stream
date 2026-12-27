package io.github.kasuganobot.stream.recorder

import io.github.kasuganobot.stream.player.FlvConstants
import java.security.MessageDigest

/**
 * Some FLV servers start the clock at zero on every connection and replay several
 * seconds of already recorded packets. A repeated picture alone can also be a new
 * still frame. Require a unique keyframe and its next audio packet, both identical
 * apart from the FLV clock. Only the recorder IO thread accesses this history.
 */
internal class FlvHandoffHistory {
    class Anchor(val time: Long, val key: ByteArray) {
        var next: ByteArray? = null
        var delayMs = 0L
    }

    private val digest = MessageDigest.getInstance("SHA-256")
    private val recent = ArrayDeque<Anchor>()
    private var incomplete: Anchor? = null

    fun clear() {
        recent.clear()
        incomplete = null
    }

    fun endSource() {
        incomplete = null
    }

    fun written(raw: ByteArray, time: Long, key: Boolean) {
        incomplete?.let { anchor ->
            val delta = time - anchor.time
            // Even two identical pictures do not imply that the speech was the same.
            if (!key && (raw[0].toInt() and 31) == FlvConstants.TAG_AUDIO &&
                delta in 0L..150L && raw.size > 24
            ) {
                anchor.delayMs = delta
                anchor.next = signature(raw)
            }
            incomplete = null
        }
        if (!key || raw.size !in KEY_BYTES) return
        while (recent.size >= 16) recent.removeFirst()
        incomplete = Anchor(time, signature(raw)).also { recent.addLast(it) }
    }

    fun candidate(raw: ByteArray, lastTime: Long): Anchor? {
        if (raw.size !in KEY_BYTES || recent.isEmpty()) return null
        val key = signature(raw)
        val anchor = recent.singleOrNull { lastTime - it.time in 0L..12_000L && it.key.contentEquals(key) }
        return anchor?.takeIf { it.next != null }
    }

    fun confirms(anchor: Anchor, raw: ByteArray, delayMs: Long): Boolean =
        anchor.delayMs == delayMs && signature(raw).contentEquals(anchor.next)

    private fun signature(raw: ByteArray): ByteArray {
        digest.update(raw, 0, 4) // type and payload length
        digest.update(raw, 11, raw.size - 15)
        return digest.digest()
    }

    private companion object {
        val KEY_BYTES = 128..1_048_576
    }
}
