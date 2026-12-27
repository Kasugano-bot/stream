package io.github.kasuganobot.stream.recorder

import java.security.MessageDigest

/**
 * A newly attached player can start several segments behind the independent recorder.
 * Playlist sequence numbers, signatures and even CDN paths can all have changed by then.
 * Keep only short fingerprints of successfully written full segments on the recorder IO
 * thread. No slabs, URLs or playback callbacks are retained.
 */
internal class HlsHandoffHistory {
    sealed interface Writer {
        data object Standalone : Writer
        data class Player(val generation: Long) : Writer
    }

    class Segment(
        val writer: Writer,
        val init: ByteArray?,
        val media: ByteArray
    )

    private val recent = ArrayDeque<Segment>()
    private val digest = MessageDigest.getInstance("SHA-256")
    private var incoming: Writer? = null
    private var nextCandidate = 0

    fun identify(
        writer: Writer,
        init: ByteArray?,
        chunks: List<ByteArray>,
        lengths: IntArray
    ): Segment {
        val initId = init?.let { digest.digest(it) }
        for (i in chunks.indices) {
            val length = lengths[i]
            if (length > 0) digest.update(chunks[i], 0, length)
        }
        return Segment(writer, initId, digest.digest())
    }

    fun consumeReplayedPrefix(segment: Segment): Boolean {
        val previous = recent.lastOrNull() ?: return false
        // Once any fresh segment lands, normal same-writer sequence rules apply again.
        if (previous.writer == segment.writer || !previous.init.contentEquals(segment.init)) return false
        if (incoming != segment.writer) {
            incoming = segment.writer
            nextCandidate = 0
        }
        // Each occurrence on disk can account for at most one incoming segment, in order.
        while (nextCandidate < recent.size) {
            val old = recent[nextCandidate++]
            if (old.media.contentEquals(segment.media) && old.init.contentEquals(segment.init)) return true
        }
        return false
    }

    fun committed(segment: Segment?) {
        incoming = null
        if (segment == null) {
            // A committed low-latency PART breaks proof of a full-segment overlap.
            recent.clear()
            return
        }
        if (recent.size == 12) recent.removeFirst()
        recent.addLast(segment)
    }
}
