package io.github.kasuganobot.stream.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.StreamMetadata
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(UnstableApi::class)
class RecordingVoiceProcessorTest {
    private fun processor(channels: Int = 2, rate: Int = 44_100) = RecordingVoiceProcessor().apply {
        val format = AudioFormat(rate, channels, C.ENCODING_PCM_16BIT)
        assertEquals(format, configure(format))
        flush(StreamMetadata.DEFAULT)
    }

    private fun RecordingVoiceProcessor.process(input: ShortArray): ShortArray {
        val buffer = ByteBuffer.allocateDirect(input.size * 2 + 4).order(ByteOrder.nativeOrder())
        buffer.position(4)
        buffer.asShortBuffer().put(input)
        queueInput(buffer)
        assertFalse(buffer.hasRemaining())
        val pcm = output.asShortBuffer()
        assertEquals(input.size, pcm.remaining())
        return ShortArray(input.size).also { pcm.get(it) }
    }

    @Test
    fun preservesOriginalAndCanListenToEitherChannelWithoutSubtractionOrSwapping() {
        val audio = processor()
        val samples = shortArrayOf(Short.MIN_VALUE, Short.MAX_VALUE, 1234, -2100, 20, 20)
        audio.mode = ReplayAudioMode.ORIGINAL
        assertArrayEquals(samples, audio.process(samples))
        audio.mode = ReplayAudioMode.LEFT
        assertArrayEquals(shortArrayOf(-32768, -32768, 1234, 1234, 20, 20), audio.process(samples))
        audio.mode = ReplayAudioMode.RIGHT
        assertArrayEquals(shortArrayOf(32767, 32767, -2100, -2100, 20, 20), audio.process(samples))
        audio.mode = ReplayAudioMode.VOICE
        assertArrayEquals(shortArrayOf(2000, -2000), audio.process(shortArrayOf(4000, -4000)))
        audio.mode = ReplayAudioMode.ORIGINAL
        assertArrayEquals(samples, audio.process(samples))
    }

    @Test
    fun speechBandGainsOverBassAndSideOnlySignalsAndDoesNotOverflow() {
        for (rate in listOf(44_100, 48_000)) {
            fun gain(hz: Int, inverted: Boolean): Double {
                val samples = ShortArray(rate / 5 * 2) {
                    val value = 3_000 * sin(2 * PI * hz * (it / 2) / rate)
                    (if (inverted && it % 2 == 1) -value else value).toInt().toShort()
                }
                val result = processor(rate = rate).process(samples)
                fun rms(x: ShortArray) = sqrt(x.sumOf { it.toDouble() * it } / x.size)
                return rms(result) / rms(samples)
            }
            assertTrue(gain(1000, false) > 1.7)
            assertTrue(gain(45, false) < 1.0)
            assertEquals(0.5, gain(1000, true), 0.01)
            val extreme = processor(rate = rate).process(shortArrayOf(32767, 32767, -32768, -32768))
            assertTrue(extreme[0] > 0 && extreme[2] < 0)
            assertTrue(extreme.all { abs(it.toInt()) < 32_767 })
        }
    }

    @Test
    fun splitBuffersAndFlushAreStableAndUnsupportedFormatsPassThroughTheSink() {
        val samples = ShortArray(800) { (it % 13 * 1_337).toShort() }
        val mono = processor(channels = 1)
        val result = mono.process(samples.sliceArray(0..332)) + mono.process(samples.sliceArray(333..799))
        assertArrayEquals(processor(1).process(samples), result)
        mono.flush(StreamMetadata.DEFAULT)
        assertArrayEquals(ShortArray(16), mono.process(ShortArray(16)))
        mono.mode = ReplayAudioMode.RIGHT
        assertArrayEquals(samples, mono.process(samples))
        assertEquals(AudioFormat.NOT_SET, mono.configure(AudioFormat(48_000, 6, C.ENCODING_PCM_16BIT)))
        assertEquals(AudioFormat.NOT_SET, mono.configure(AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT)))
    }
}
