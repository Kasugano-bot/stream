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
        data class Standalone(val epoch: Long) : Writer
        data class Player(val generation: Long, val revision: Long) : Writer
    }

    class Segment(
        val writer: Writer,
        val timeline: Long,
        val sequence: Long?,
        val init: ByteArray?,
        val media: ByteArray
    )

    private val recent = ArrayDeque<Segment>()
    private val digest = MessageDigest.getInstance("SHA-256")
    private var incoming: Writer? = null
    private var nextCandidate = 0
    private var timeline = 0L

    fun newTimeline() {
        timeline++
        incoming = null
    }

    fun identify(
        writer: Writer,
        init: ByteArray?,
        chunks: List<ByteArray>,
        lengths: IntArray,
        sequence: Long?
    ): Segment {
        val initId = init?.let { digest.digest(it) }
        for (i in chunks.indices) {
            val length = lengths[i]
            if (length > 0) digest.update(chunks[i], 0, length)
        }
        return Segment(writer, timeline, sequence, initId, digest.digest())
    }

    fun consumeReplayedPrefix(segment: Segment): Boolean {
        val previous = recent.lastOrNull() ?: return false
        // Once any fresh segment lands, normal same-writer sequence rules apply again.
        if (previous.timeline == segment.timeline) {
            if (previous.writer == segment.writer) return false
            // A numbered advance on the same playlist is fresh, even for a reused slate.
            if (previous.sequence != null && segment.sequence != null && segment.sequence > previous.sequence) {
                return false
            }
        }
        if (!previous.init.contentEquals(segment.init)) return false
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
