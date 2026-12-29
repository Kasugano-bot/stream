package io.github.kasuganobot.stream.recorder

import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer

internal class Fmp4TimelineChangedException : IOException("直播分片的时间格式发生变化，已保留此前可播放的录像")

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
        val video: Boolean, val firstSync: Boolean?, val run: Box
    )
    private data class OpeningFrame(val position: Long, val original: ByteArray, val held: ByteArray, val leadMs: Long)

    private var tracks: Map<Int, Track>? = null
    private var origin: Clock? = null
    private var lastClockByTrack = emptyMap<Int, Long>()
    private var passthrough = false
    private var writtenBytes = 0L
    private val pendingVideoRuns = ArrayList<Long>()
    private var inspectingPrefix = true
    private var confirmedFirstSync = false
    private var openingFrame: OpeningFrame? = null
    var openingHoldMs = 0L
        private set
    var normalizedFragments = 0L
        private set
    var skippedLeadingRuns = 0
        private set

    /** On success writes both the pending init and the media. False selects passthrough for the whole file. */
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
            patches = plan(media, layout, writtenBytes + (init?.size ?: 0))
        } catch (_: IllegalArgumentException) {
            // Never mix an absolute broadcaster clock with an already rebased
            // file. In particular, don't write a new init before validating media.
            if (origin != null) throw Fmp4TimelineChangedException()
            passthrough = true
            return false
        }
        if (init != null) out.write(init)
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
        writtenBytes += total.toLong() + (init?.size ?: 0)
        return true
    }

    /** Short LL-HLS parts may not contain a keyframe until a later write. Retain
     * only box offsets. Keep the original if we never confirmed a playable picture
     * or the output is not seekable. Called after flushing, before publication. */
    fun finish(output: OutputStream) {
        if (!confirmedFirstSync || output !is FileOutputStream) return
        if (pendingVideoRuns.isEmpty() && openingFrame == null) return
        val channel = output.channel
        try {
            if (channel.size() != writtenBytes || channel.position() != writtenBytes) return
        } catch (_: IOException) {
            return
        }
        val traf = "traf".toByteArray()
        val free = "free".toByteArray()
        for (offset in pendingVideoRuns) {
            if (!replaceHeader(offset, traf, free, channel::write)) return
            skippedLeadingRuns++
        }
        // Moving the sync point is safe only after ALL earlier video runs are hidden.
        openingFrame?.let {
            if (replaceHeader(it.position, it.original, it.held, channel::write)) openingHoldMs = it.leadMs
        }
    }

    /** Unsupported positional writes leave the file alone. Restore a short write
     * before publication, propagating a failed restore as a real storage error. */
    internal fun replaceHeader(
        position: Long, original: ByteArray, replacement: ByteArray, write: (ByteBuffer, Long) -> Int
    ): Boolean {
        require(original.size == replacement.size)
        fun writeAt(buffer: ByteBuffer) {
            while (buffer.hasRemaining()) {
                if (write(buffer, position + buffer.position()) <= 0) throw IOException("Short fMP4 header write")
            }
        }
        val buffer = ByteBuffer.wrap(replacement)
        return try {
            writeAt(buffer)
            true
        } catch (_: IOException) {
            if (buffer.position() != 0) writeAt(ByteBuffer.wrap(original))
            false
        }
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

    private fun plan(media: Boxes, tracks: Map<Int, Track>, base: Long): List<Patch> {
        val fragments = ArrayList<Fragment>()
        val firstTimes = HashMap<Int, Clock>()
        val lastTimes = lastClockByTrack.toMutableMap()
        var canHideVideo = true
        var awaitingData = false
        for (box in media.children(0, media.total)) {
            when (box.type) {
                "styp", "free", "skip", "emsg", "prft" -> Unit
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
                        // An absolute base-data-offset cannot be relocated reliably.
                        require(flags and 1 == 0)
                        if (flags and 0x020000 == 0) canHideVideo = false
                        val time = children.singleBox("tfdt")
                        val width = if (media.version(time) == 1) 8 else 4
                        require(time.size == 12 + width)
                        val ticks = media.unsigned(time, 12, width)
                        require(ticks >= 0 && ticks / track.scale <= 1_000_000_000L)
                        require(ticks > (lastTimes[id] ?: -1L))
                        lastTimes[id] = ticks
                        val runs = children.filter { it.type == "trun" }
                        require(runs.isNotEmpty())
                        if (runs.size != 1 || runs.any { media.int(it, 8) and 1 == 0 }) canHideVideo = false
                        val sync = if (canHideVideo && track.video && media.int(runs.first(), 12) > 0) {
                            media.firstSync(header, flags, runs.first(), media.int(runs.first(), 8))
                        } else null
                        val clock = Clock(ticks, track.scale)
                        if (id !in firstTimes) firstTimes[id] = clock
                        fragments.add(Fragment(traf.start, clock, time.start + 12,
                            width, track.video, sync, runs.first()))
                    }
                    require(seen.isNotEmpty())
                    if (seen != tracks.keys) canHideVideo = false
                    awaitingData = true
                }
                else -> throw IllegalArgumentException()
            }
        }
        require(!awaitingData && firstTimes.isNotEmpty())
        require(origin != null || firstTimes.keys == tracks.keys)
        val start = origin ?: firstTimes.values.minBy { it.at(1_000_000_000) }
        // Hide only complete video runs known to contain no sync sample before
        // a confirmed random-access point. Keep all AAC,
        // including speech that precedes the first independently decodable picture.
        val inspect = inspectingPrefix && tracks.size == 2 && canHideVideo
        val first = if (inspect) fragments.firstOrNull { it.video && it.firstSync != false } else null
        val firstKey = first?.takeIf { it.firstSync == true }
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
        if (inspectingPrefix) {
            when {
                firstKey != null -> {
                    if (skipped > 0 || pendingVideoRuns.isNotEmpty()) {
                        val lead = firstKey.clock.ticks - start.at(firstKey.clock.scale)
                        openingFrame = media.openingFrame(firstKey, lead, base)
                    }
                    inspectingPrefix = false
                    confirmedFirstSync = true
                }
                !inspect || first != null || pendingVideoRuns.size + fragments.size / 2 > 128 -> {
                    inspectingPrefix = false
                    pendingVideoRuns.clear()
                }
                else -> fragments.filter { it.video }.forEach { pendingVideoRuns.add(base + it.traf + 4) }
            }
        }
        origin = start
        lastClockByTrack = lastTimes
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

        /**
         * mpv may trim audio until the first displayed picture. For a confirmed
         * independent frame with its own duration, display it over the missing
         * prefix. Moving its decode time back by exactly the duration increase
         * preserves every subsequent DTS and PTS. No media samples are rewritten.
         */
        fun openingFrame(frame: Fragment, lead: Long, base: Long): OpeningFrame? {
            val run = frame.run
            val scale = frame.clock.scale
            if (lead !in 1..(10 * scale) || frame.timePos + frame.width != run.start) return null
            // data offset, first-sample flags, per-sample duration and size, optional CTS.
            val flags = int(run, 8)
            if (flags ushr 24 > 1) return null
            val stride = when (flags and 0xffffff) {
                0x305 -> 8
                0xb05 -> 12
                else -> return null
            }
            val count = int(run, 12)
            if (count <= 0 || run.size.toLong() != 24L + stride.toLong() * count) return null
            if (int(run, 20) and 0x03010000 != 0x02000000 || int(run, 28) <= 0) return null
            val duration = int(run, 24)
            if (duration <= 0 || duration + lead > Int.MAX_VALUE) return null
            if (stride == 12 && int(run, 32).toLong() !in 0..scale) return null
            // Keep just the adjacent tfdt value and trun prefix (at most 44 bytes).
            val original = ByteArray(frame.width + 24 + stride) { byte(frame.timePos + it).toByte() }
            val clock = ByteBuffer.wrap(original)
            if (frame.width == 8) clock.putLong(lead) else clock.putInt(lead.toInt())
            val held = original.copyOf()
            held.fill(0, 0, frame.width)
            val edit = ByteBuffer.wrap(held)
            edit.putInt(frame.width + 24, (duration + lead).toInt())
            if (stride == 12) edit.putInt(frame.width + 32, 0)
            return OpeningFrame(base + frame.timePos, original, held, lead * 1_000L / scale)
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
