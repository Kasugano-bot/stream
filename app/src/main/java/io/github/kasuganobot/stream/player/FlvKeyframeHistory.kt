package io.github.kasuganobot.stream.player

import java.util.zip.CRC32

/**
 * A resumed FLV pull can replay several GOPs. Retain only recent decode times and picture
 * fingerprints, never the frame buffers. Only the newest key can anchor fresh inter frames.
 */
internal class FlvKeyframeHistory {
    private val times = LongArray(32) { -1L }
    private val fingerprints = LongArray(times.size)
    private val crc = CRC32()
    private var latest = -1

    enum class Match { NONE, EARLIER, LATEST }

    fun clear() {
        times.fill(-1L)
        latest = -1
    }

    fun record(timestamp: Long, fingerprint: Long) {
        latest = (latest + 1) % times.size
        times[latest] = timestamp
        fingerprints[latest] = fingerprint
    }

    fun match(timestamp: Long, fingerprint: Long): Match {
        if (latest < 0 || timestamp < 0) return Match.NONE
        for (step in times.indices) {
            val i = (latest + times.size - step) % times.size
            if (times[i] == timestamp && fingerprints[i] == fingerprint) {
                return if (step == 0) Match.LATEST else Match.EARLIER
            }
        }
        return Match.NONE
    }

    /**
     * Some CDNs rewrite AVC SEI (per-connection metadata) even on an identical keyframe.
     * Keep the composition offset, every slice and in-band parameter set in the comparison.
     * For other codecs, malformed lengths or no IDR, compare the entire FLV payload.
     * The enclosing FLV timestamp is matched separately, before any output time adjustment.
     */
    fun fingerprint(
        raw: ByteArray, sequence: ByteArray?, offset: Int = 0, length: Int = raw.size - offset
    ): Long {
        if (FlvTagSplicer.isStandardAvcNaluPacket(raw, offset, length) &&
            sequence != null && sequence.size >= 25 &&
            (sequence[11].toInt() and 0x8F) == 7 && sequence[12].toInt() == 0 &&
            sequence[16].toInt() == 1 && (sequence[20].toInt() and 3) == 3
        ) {
            val end = offset + length - 4
            var pos = offset + 16 // 11-byte FLV header and 5-byte AVC packet header
            var idr = false
            crc.reset()
            crc.update(raw, offset + 11, 5)
            while (pos + 4 < end) {
                val length = (raw[pos].toInt() shl 24) or
                    ((raw[pos + 1].toInt() and 255) shl 16) or
                    ((raw[pos + 2].toInt() and 255) shl 8) or (raw[pos + 3].toInt() and 255)
                if (length <= 0 || length > end - pos - 4) break
                val type = raw[pos + 4].toInt() and 31
                if (type == 5) idr = true
                if (type != 6) crc.update(raw, pos, 4 + length)
                pos += 4 + length
            }
            if (pos == end && idr) return crc.value or (1L shl 32)
        }
        crc.reset()
        if (length > 15) crc.update(raw, offset + 11, length - 15)
        return crc.value
    }
}
