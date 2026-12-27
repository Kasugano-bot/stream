package io.github.kasuganobot.stream.recorder

import io.github.kasuganobot.stream.recorder.Fmp4Samples.box
import io.github.kasuganobot.stream.recorder.Fmp4Samples.group
import io.github.kasuganobot.stream.recorder.Fmp4Samples.init
import io.github.kasuganobot.stream.recorder.Fmp4Samples.runBox
import io.github.kasuganobot.stream.recorder.Fmp4Samples.words
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer

internal object Fmp4Samples {
    fun words(vararg values: Int): ByteArray =
        ByteBuffer.allocate(values.size * 4).apply { values.forEach { putInt(it) } }.array()

    fun box(type: String, bytes: ByteArray) = words(8 + bytes.size) + type.toByteArray() + bytes

    private fun track(id: Int, scale: Int, kind: String, wide: Boolean): ByteArray {
        val dates = if (wide) words(1 shl 24, 0, 0, 0, 0) else words(0, 0, 0)
        val mdia = box("mdhd", dates + words(scale, 0)) + box("hdlr", words(0, 0) + kind.toByteArray())
        return box("trak", box("tkhd", dates + words(id, 0)) + box("mdia", mdia))
    }

    val init = box("ftyp", "iso6".toByteArray()) +
        box("moov", track(1, 90_000, "vide", false) + track(2, 48_000, "soun", true))

    fun runBox(
        id: Int, time: Long, key: Boolean, wide: Boolean,
        free: Boolean = false, explicitSync: Boolean = true, relative: Boolean = true
    ): ByteArray {
        val base = if (relative) 0x020022 else 0x23
        val tfhd = box("tfhd", words(base, id, 1, 0x01010000))
        val tfdt = box("tfdt", if (wide) words(1 shl 24, (time ushr 32).toInt(), time.toInt()) else words(0, time.toInt()))
        val trun = if (explicitSync) box("trun", words(5, 8, 300, if (key) 0x02000000 else 0x01010000))
            else box("trun", words(1, 8, 300))
        return box(if (free) "free" else "traf", tfhd + tfdt + trun)
    }

    fun group(
        video: Long, audio: Long, key: Boolean = true, wide: Boolean = true,
        hide: Boolean = false, explicitSync: Boolean = true, relative: Boolean = true
    ): ByteArray {
        val v = runBox(1, video, key, wide, hide, explicitSync, relative)
        val a = runBox(2, audio, true, wide)
        return box("moof", v + a) + box("mdat", ByteArray(403) { (it % 251).toByte() })
    }
}

class Fmp4RecordingTimelineTest {
    private fun rewrite(timeline: Fmp4RecordingTimeline, data: ByteArray, size: Int, first: Boolean): ByteArray {
        val pieces = data.toList().chunked(size).map { it.toByteArray() }
        val lengths = IntArray(pieces.size) { pieces[it].size }
        val padded = pieces.map { it + byteArrayOf(11, 22) }
        val out = ByteArrayOutputStream()
        assertTrue(timeline.write(if (first) init else null, padded, lengths, data.size, out))
        padded.forEachIndexed { i, bytes -> assertArrayEquals(pieces[i] + byteArrayOf(11, 22), bytes) }
        val result = out.toByteArray()
        if (!first) return result
        assertArrayEquals(init, result.copyOfRange(0, init.size))
        return result.copyOfRange(init.size, result.size)
    }

    @Test
    fun bothClockWidthsKeepTheOriginalTrackOffsetAcrossSlabsAndLaterSegments() {
        for (wide in listOf(true, false)) {
            val seconds = if (wide) 200_000L else 5_786L
            val v = seconds * 90_000
            val a = seconds * 48_000 + 384
            for (size in listOf(1, 7, 64, 65_536)) {
                val timeline = Fmp4RecordingTimeline()
                assertArrayEquals(group(0, 384, wide = wide), rewrite(timeline, group(v, a, wide = wide), size, true))
                assertArrayEquals(group(90_000, 48_384, wide = wide),
                    rewrite(timeline, group(v + 90_000, a + 48_000, wide = wide), size, false))
                assertEquals(4L, timeline.normalizedFragments)
            }
        }
    }

    @Test
    fun discardOnlyUndecodableVideoRunsBeforeAConfirmedSyncPointAndKeepAllSpeech() {
        val timeline = Fmp4RecordingTimeline()
        val before = group(900_000, 480_000, key = false)
        val key = group(990_000, 528_000)
        val expected = group(900_000, 0, key = false, hide = true) + group(90_000, 48_000)
        assertArrayEquals(expected, rewrite(timeline, before + key, 43, true))
        assertEquals(1, timeline.skippedLeadingRuns)
        val later = group(1_080_000, 576_000, key = false) + group(1_170_000, 624_000)
        assertArrayEquals(group(180_000, 96_000, false) + group(270_000, 144_000), rewrite(timeline, later, 17, false))
        assertEquals(1, timeline.skippedLeadingRuns)
    }

    @Test
    fun preserveAudioThatStartsEarlierAndNeverAssumeUnknownSyncFlags() {
        val timeline = Fmp4RecordingTimeline()
        val input = group(90_900, 48_000, false, explicitSync = false) + group(180_900, 96_000)
        val expected = group(900, 0, false, explicitSync = false) + group(90_900, 48_000)
        assertArrayEquals(expected, rewrite(timeline, input, 19, true))
        assertEquals(0, timeline.skippedLeadingRuns)
    }

    @Test
    fun splitPartsHideOnlyConfirmedLeadingVideoOnASeekableFile() {
        for (withKey in listOf(true, false)) {
            val file = File.createTempFile("first-key", ".mp4")
            try {
                val timeline = Fmp4RecordingTimeline()
                val prefix = group(900_000, 480_000, false)
                val next = group(990_000, 528_000)
                file.outputStream().use { output ->
                    assertTrue(timeline.write(init, listOf(prefix), intArrayOf(prefix.size), prefix.size, output))
                    if (withKey) assertTrue(timeline.write(null, listOf(next), intArrayOf(next.size), next.size, output))
                    val end = output.channel.position()
                    timeline.finish(output)
                    assertEquals(end, output.channel.position())
                    assertEquals(if (withKey) 1 else 0, timeline.skippedLeadingRuns)
                }
                val expected = init + group(0, 0, false, hide = withKey) +
                    if (withKey) group(90_000, 48_000) else byteArrayOf()
                assertArrayEquals(expected, file.readBytes())
            } finally {
                file.delete()
            }
        }
    }

    @Test
    fun firstPictureCoversEarlySpeechButAllLaterSamplesRetainTheirTimeAndPayload() {
        for (wide in listOf(true, false)) for (split in listOf(true, false)) {
            val timeline = Fmp4RecordingTimeline()
            val prefix = group(900_000, 480_384, key = false, wide = wide)
            val key = timedKey(1_080_000, 576_384, wide)
            val later = timedKey(1_170_000, 624_384, wide)
            val file = File.createTempFile("early-speech", ".mp4")
            try {
                file.outputStream().use { out ->
                    val groups = if (split) listOf(prefix, key, later) else listOf(prefix + key + later)
                    for ((i, data) in groups.withIndex()) {
                        val chunks = data.toList().chunked(7).map { it.toByteArray() }
                        val lengths = IntArray(chunks.size) { chunks[it].size }
                        assertTrue(timeline.write(if (i == 0) init else null, chunks, lengths, data.size, out))
                        assertArrayEquals(data, chunks.fold(byteArrayOf()) { bytes, chunk -> bytes + chunk })
                    }
                    val end = out.channel.position()
                    timeline.finish(out)
                    assertEquals(end, out.channel.position())
                }
                assertEquals(2_000L, timeline.openingHoldMs)
                assertEquals(1, timeline.skippedLeadingRuns)
                val first = group(if (split) 0 else 900_000, 384, key = false, wide = wide, hide = true)
                val held = timedKey(0, 96_384, wide, duration = 183_000, cts = 0)
                assertArrayEquals(init + first + held + timedKey(270_000, 144_384, wide), file.readBytes())
            } finally {
                file.delete()
            }
        }
    }

    @Test
    fun keepOriginalSyncTimeIfUnseekableOrNoConfirmedLeadOrRunCannotBeExtendedSafely() {
        val prefix = group(900_000, 480_000, false)
        val key = timedKey(1_080_000, 576_000)
        val noSeek = Fmp4RecordingTimeline()
        val memory = ByteArrayOutputStream()
        assertTrue(noSeek.write(init, listOf(prefix), intArrayOf(prefix.size), prefix.size, memory))
        assertTrue(noSeek.write(null, listOf(key), intArrayOf(key.size), key.size, memory))
        noSeek.finish(memory)
        assertEquals(0L, noSeek.openingHoldMs)
        assertArrayEquals(init + group(0, 0, false) + timedKey(180_000, 96_000), memory.toByteArray())
        for ((delay, cts, duration) in listOf(
            Triple(0L, 12_000, 3_000), Triple(1_080_000L, 12_000, 3_000),
            Triple(90_000L, -1, 3_000), Triple(90_000L, 12_000, Int.MAX_VALUE)
        )) {
            val timeline = Fmp4RecordingTimeline()
            val a = delay * 48 / 90
            val video = timedKey(900_000 + delay, 480_000 + a, duration = duration, cts = cts)
            val data = if (delay == 0L) video else prefix + video
            val expected = (if (delay == 0L) byteArrayOf() else group(900_000, 0, false, hide = true)) +
                timedKey(delay, a, duration = duration, cts = cts)
            val file = File.createTempFile("unchanged-key", ".mp4")
            try {
                file.outputStream().use { out ->
                    assertTrue(timeline.write(init, listOf(data), intArrayOf(data.size), data.size, out))
                    timeline.finish(out)
                }
                assertEquals(0L, timeline.openingHoldMs)
                assertArrayEquals(init + expected, file.readBytes())
            } finally {
                file.delete()
            }
        }
    }

    private fun timedKey(
        video: Long, audio: Long, wide: Boolean = true, duration: Int = 3_000, cts: Int = 12_000
    ): ByteArray {
        val header = box("tfhd", words(0x020022, 1, 1, 0x01010000))
        val clock = box("tfdt", if (wide) words(1 shl 24, 0, video.toInt()) else words(0, video.toInt()))
        val samples = if (wide) words(duration, 4, cts, 3_000, 4, 27_000) else words(duration, 4, 3_000, 4)
        val run = box("trun", words(if (wide) 0x01000b05 else 0x305, 2, 300, 0x02000000) + samples)
        val tracks = box("traf", header + clock + run) + runBox(2, audio, true, wide)
        return box("moof", tracks) + box("mdat", ByteArray(403) { (it % 251).toByte() })
    }

    @Test
    fun positionalShortWritesAdvanceAndRestoreTheWholeHeaderIfInterrupted() {
        val timeline = Fmp4RecordingTimeline()
        val original = ByteArray(44) { (it + 1).toByte() }
        val held = ByteArray(44) { (it + 50).toByte() }
        val offset = 4_500_000_000L
        for (failure in listOf("none", "unsupported", "zero", "interrupted", "permanent")) {
            val saved = original.copyOf()
            var calls = 0
            fun replace() = timeline.replaceHeader(offset, original, held) { input, position ->
                assertEquals(offset + input.position(), position)
                calls++
                if (failure == "unsupported" || (failure == "interrupted" && calls == 3) ||
                    (failure == "permanent" && calls >= 3)
                ) throw IOException("test write failure")
                if (failure == "zero" && calls == 3) return@replaceHeader 0
                val count = minOf(7, input.remaining())
                input.get(saved, (position - offset).toInt(), count)
                count
            }
            if (failure == "permanent") {
                assertThrows(IOException::class.java) { replace() }
            } else {
                assertEquals(failure == "none", replace())
                assertArrayEquals(if (failure == "none") held else original, saved)
            }
        }
    }

    @Test
    fun eventMessagesAndSeparateAudioMoofsKeepTheOriginalClockAndInvalidNewInitIsNeverAppended() {
        val timeline = Fmp4RecordingTimeline()
        rewrite(timeline, group(900_000, 480_000), 43, true)
        val event = box("emsg", words(0, 0, 0))
        fun separate(video: Long, audio: Long): ByteArray = event +
            box("moof", runBox(1, video, true, true)) + box("mdat", words(123)) +
            box("moof", runBox(2, audio, true, true)) + box("mdat", words(456))
        assertArrayEquals(separate(90_000, 48_000), rewrite(timeline, separate(990_000, 528_000), 13, false))
        val incompatible = box("sidx", words(0)) + group(1_080_000, 576_000)
        val out = ByteArrayOutputStream()
        assertThrows(Fmp4TimelineChangedException::class.java) {
            timeline.write(init, listOf(incompatible), intArrayOf(incompatible.size), incompatible.size, out)
        }
        val regression = group(900_000, 576_000)
        assertThrows(Fmp4TimelineChangedException::class.java) {
            timeline.write(init, listOf(regression), intArrayOf(regression.size), regression.size, out)
        }
        assertEquals(0, out.size())
        assertArrayEquals(group(270_000, 144_000), rewrite(timeline, group(1_170_000, 624_000), 40, false))
    }

    @Test
    fun unknownOrTruncatedLayoutsFallBackBeforeAnyWriteAndIoFailuresPropagate() {
        val valid = group(90_000, 48_000)
        for (broken in listOf(
            valid.copyOf(valid.size - 1), words(Int.MAX_VALUE, 0), valid + words(8, 0),
            group(90_000, 48_000, relative = false), box("sidx", words(0)) + valid
        )) {
            val timeline = Fmp4RecordingTimeline()
            val out = ByteArrayOutputStream()
            assertFalse(timeline.write(init, listOf(broken), intArrayOf(broken.size), broken.size, out))
            assertFalse(timeline.write(null, listOf(valid), intArrayOf(valid.size), valid.size, out))
            assertEquals(0, out.size())
        }
        assertThrows(IOException::class.java) {
            Fmp4RecordingTimeline().write(init, listOf(valid), intArrayOf(valid.size), valid.size,
                object : OutputStream() {
                    override fun write(b: Int) { throw IOException("full") }
                })
        }
    }
}
