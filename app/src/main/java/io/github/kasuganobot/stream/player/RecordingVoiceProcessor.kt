package io.github.kasuganobot.stream.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.StreamMetadata
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp

internal enum class ReplayAudioMode(val title: String) {
    VOICE("人声增强"), ORIGINAL("原声"), LEFT("左声道"), RIGHT("右声道")
}

/**
 * Local replay only. Preserve some of each original channel and lift the speech band of
 * the common signal. Never subtract the center or feed this signal back into the recorder.
 */
@OptIn(UnstableApi::class)
internal class RecordingVoiceProcessor : BaseAudioProcessor() {
    @Volatile var mode = ReplayAudioMode.VOICE
    private var previousMode = mode
    private var bass = 0f
    private var speech = 0f
    private var bassWeight = 0f
    private var speechWeight = 0f

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat =
        if (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT &&
            inputAudioFormat.channelCount in 1..2 && inputAudioFormat.sampleRate > 0
        ) inputAudioFormat else AudioFormat.NOT_SET

    override fun onFlush(streamMetadata: StreamMetadata) {
        bass = 0f
        speech = 0f
        val rate = inputAudioFormat.sampleRate.coerceAtLeast(1)
        bassWeight = (1 - exp(-2 * PI * 150 / rate)).toFloat()
        speechWeight = (1 - exp(-2 * PI * 3_800 / rate)).toFloat()
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val size = inputBuffer.remaining()
        if (size == 0) return
        val current = mode
        val stereo = inputAudioFormat.channelCount == 2
        val output = replaceOutputBuffer(size)
        if (previousMode != current) {
            bass = 0f
            speech = 0f
            previousMode = current
        }
        if (current == ReplayAudioMode.ORIGINAL || (!stereo && current != ReplayAudioMode.VOICE)) {
            output.put(inputBuffer)
        } else {
            val frameSize = if (stereo) 4 else 2
            while (inputBuffer.remaining() >= frameSize) {
                val left = inputBuffer.short
                val right = if (stereo) inputBuffer.short else left
                if (current == ReplayAudioMode.VOICE) {
                    val mid = (left.toInt() + right.toInt()) * 0.5f
                    bass += bassWeight * (mid - bass)
                    speech += speechWeight * (mid - bass - speech)
                    val emphasis = 1.6f * speech
                    output.putShort(limit(0.5f * left + emphasis))
                    if (stereo) output.putShort(limit(0.5f * right + emphasis))
                } else {
                    val selected = if (current == ReplayAudioMode.LEFT) left else right
                    output.putShort(selected).putShort(selected)
                }
            }
            // Media3 supplies complete PCM frames. Keep any malformed short tail intact.
            if (inputBuffer.hasRemaining()) output.put(inputBuffer)
        }
        output.flip()
    }

    private fun limit(sample: Float): Short {
        val magnitude = abs(sample)
        if (magnitude <= 20_000f) return sample.toInt().toShort()
        val excess = magnitude - 20_000f
        val limited = 20_000f + 12_767f * excess / (12_767f + excess)
        return (if (sample < 0f) -limited else limited).toInt().toShort()
    }
}
