package io.github.kasuganobot.stream.recorder

import java.io.OutputStream

/**
 * A live fMP4 fragment can start hours into the broadcaster's clock. For plain,
 * self-contained fragments move tfdt values to a common origin in each track's
 * own timescale. Never edit shared slabs, move media payloads or change offsets.
 */
internal class Fmp4RecordingTimeline {
    private data class Track(val scale: Long, val video: Boolean)
    private data class Clock(val ticks: Long, val scale: Long) {
        fun at(target: Long): Long = (ticks / scale) * target + (ticks % scale) * target / scale
    }
    private data class Patch(val pos: Int, val width: Int, val value: Long)
    private data class Fragment(
        val traf: Int, val clock: Clock, val timePos: Int, val width: Int,
        val video: Boolean, val firstSync: Boolean?
    )

    private var tracks: Map<Int, Track>? = null
    private var origin: Clock? = null
    private var passthrough = false
    var normalizedFragments = 0L
        private set
    var skippedLeadingRuns = 0
        private set

    /** False means the caller should write the original segment as-is. */
    fun write(
        init: ByteArray?, chunks: List<ByteArray>, lengths: IntArray, total: Int, out: OutputStream
    ): Boolean {
        if (passthrough) return false
        val media: Boxes
        val patches: List<Patch>
        try {
            if (init != null) {
                val parsed = readTracks(Boxes(listOf(init), intArrayOf(init.size), init.size))
                require(tracks == null || tracks == parsed)
                tracks = parsed
            }
            val layout = requireNotNull(tracks)
            media = Boxes(chunks, lengths, total)
            patches = plan(media, layout)
        } catch (_: IllegalArgumentException) {
            // Unknown or indexed layouts may have additional clocks. Do not
            // partially edit a segment or start adjusting halfway into a file.
            passthrough = true
            return false
        }
        var position = 0
        val bytes = ByteArray(8)
        for (patch in patches) {
            media.writeRange(position, patch.pos, out)
            for (i in 0 until patch.width) {
                bytes[patch.width - i - 1] = (patch.value ushr (8 * i)).toByte()
            }
            out.write(bytes, 0, patch.width)
            position = patch.pos + patch.width
        }
        media.writeRange(position, total, out)
        return true
    }

    private fun readTracks(init: Boxes): Map<Int, Track> {
        val movie = init.children(0, init.total).singleBox("moov")
        val tracks = linkedMapOf<Int, Track>()
        for (box in init.children(movie).filter { it.type == "trak" }) {
            val children = init.children(box)
            require(children.none { it.type == "edts" })
            val header = children.singleBox("tkhd")
            val id = init.clockField(header)
            val media = init.children(children.singleBox("mdia"))
            val scale = init.clockField(media.singleBox("mdhd")).toLong()
            val type = init.fourcc(media.singleBox("hdlr"), 16)
            require(id > 0 && scale in 1..1_000_000_000L && (type == "vide" || type == "soun"))
            require(tracks.put(id, Track(scale, type == "vide")) == null)
        }
        require(tracks.size in 1..2 && tracks.values.count { it.video } == 1)
        return tracks
    }

    private fun plan(media: Boxes, tracks: Map<Int, Track>): List<Patch> {
        val fragments = ArrayList<Fragment>()
        var firstCount = 0
        var awaitingData = false
        for (box in media.children(0, media.total)) {
            when (box.type) {
                "styp", "free", "skip" -> Unit
                "mdat" -> {
                    require(awaitingData)
                    awaitingData = false
                }
                "moof" -> {
                    require(!awaitingData)
                    val seen = HashSet<Int>()
                    for (traf in media.children(box).filter { it.type == "traf" }) {
                        val children = media.children(traf)
                        val header = children.singleBox("tfhd")
                        val id = media.int(header, 12)
                        require(seen.add(id))
                        val track = requireNotNull(tracks[id])
                        val flags = media.int(header, 8)
                        // Independent offsets are essential when ignoring a leading video traf.
                        require(flags and 0x020001 == 0x020000)
                        val time = children.singleBox("tfdt")
                        val width = if (media.version(time) == 1) 8 else 4
                        require(time.size == 12 + width)
                        val ticks = media.unsigned(time, 12, width)
                        require(ticks >= 0 && ticks / track.scale <= 1_000_000_000L)
                        val run = children.singleBox("trun")
                        val runFlags = media.int(run, 8)
                        require(runFlags and 1 != 0 && media.int(run, 12) > 0)
                        val sync = if (track.video) media.firstSync(header, flags, run, runFlags) else null
                        fragments.add(Fragment(traf.start, Clock(ticks, track.scale), time.start + 12,
                            width, track.video, sync))
                    }
                    require(seen == tracks.keys)
                    if (firstCount == 0) firstCount = fragments.size
                    awaitingData = true
                }
                else -> throw IllegalArgumentException()
            }
        }
        require(!awaitingData && firstCount > 0)
        val start = origin ?: fragments.take(firstCount).minBy { it.clock.at(1_000_000_000) }.clock
        // Hide only complete video runs known to contain no sync sample before
        // a confirmed random-access point in this same segment. Keep all AAC,
        // including speech that precedes the first independently decodable picture.
        val firstKey = if (origin == null && tracks.size == 2) {
            fragments.firstOrNull { it.video && it.firstSync != false }?.takeIf { it.firstSync == true }
        } else null
        var skipped = 0
        val patches = ArrayList<Patch>(fragments.size)
        for (f in fragments) {
            val ticks = f.clock.ticks - start.at(f.clock.scale)
            require(ticks >= 0)
            if (firstKey != null && f.video && f.traf < firstKey.traf) {
                patches.add(Patch(f.traf + 4, 4, 0x66726565L)) // 'free', same box size
                skipped++
            } else {
                patches.add(Patch(f.timePos, f.width, ticks))
            }
        }
        origin = start
        normalizedFragments += fragments.size
        skippedLeadingRuns += skipped
        return patches
    }

    private data class Box(val type: String, val start: Int, val size: Int)
    private fun List<Box>.singleBox(type: String) = requireNotNull(singleOrNull { it.type == type })

    /** Bounded metadata reads, even if a box header straddles two network slabs. */
    private class Boxes(
        val chunks: List<ByteArray>, val lengths: IntArray, val total: Int
    ) {
        private val starts: IntArray
        private var budget = 8192
        init {
            require(chunks.size in 1..4096 && lengths.size >= chunks.size && total > 0)
            starts = IntArray(chunks.size)
            var size = 0
            for (i in chunks.indices) {
                require(lengths[i] in 1..chunks[i].size && lengths[i] <= total - size)
                starts[i] = size
                size += lengths[i]
            }
            require(size == total)
        }

        private fun slab(pos: Int) = starts.binarySearch(pos).let { if (it >= 0) it else -it - 2 }
        private fun byte(pos: Int): Int {
            val index = slab(pos)
            return chunks[index][pos - starts[index]].toInt() and 255
        }

        fun unsigned(box: Box, offset: Int, width: Int): Long {
            require(offset >= 0 && width <= box.size - offset)
            var result = 0L
            for (i in 0 until width) result = (result shl 8) or byte(box.start + offset + i).toLong()
            return result
        }
        fun int(box: Box, offset: Int) = unsigned(box, offset, 4).toInt()
        fun version(box: Box) = (int(box, 8) ushr 24).also { require(it <= 1) }
        fun clockField(box: Box) = int(box, if (version(box) == 0) 20 else 28)
        fun fourcc(box: Box, offset: Int): String {
            require(offset >= 0 && offset <= box.size - 4)
            return String(CharArray(4) { byte(box.start + offset + it).toChar() })
        }

        fun children(box: Box) = children(box.start + 8, box.start + box.size)
        fun children(start: Int, end: Int): List<Box> {
            val list = ArrayList<Box>()
            var pos = start
            while (pos < end) {
                require(end - pos >= 8 && --budget >= 0)
                val head = Box("", pos, 8)
                val size = int(head, 0)
                require(size in 8..(end - pos))
                list.add(Box(fourcc(head, 4), pos, size))
                pos += size
            }
            return list
        }

        fun firstSync(header: Box, flags: Int, run: Box, runFlags: Int): Boolean? {
            if (runFlags and 0x404 != 4) return null
            val first = int(run, 20)
            if (first and 0x10000 == 0) return true
            if (int(run, 12) == 1) return false
            if (flags and 0x20 == 0) return null
            var offset = 16
            for (mask in intArrayOf(2, 8, 16)) if (flags and mask != 0) offset += 4
            return if (int(header, offset) and 0x10000 != 0) false else null
        }

        fun writeRange(start: Int, end: Int, out: OutputStream) {
            var pos = start
            while (pos < end) {
                val i = slab(pos)
                val local = pos - starts[i]
                val n = minOf(end - pos, lengths[i] - local)
                out.write(chunks[i], local, n)
                pos += n
            }
        }
    }
}
