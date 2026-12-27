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
