package io.github.kasuganobot.stream.recorder

import io.github.kasuganobot.stream.player.FlvConstants
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer

/** Evidence from tags actually written, shared by the tap muxer and the independent FLV writer. */
internal class FlvRecordingTracks {
    var clockRealignments = 0
    private var headerFlags = -1
    private var videoFrames = 0L
    private var firstVideoMs = -1L
    private var lastVideoMs = -1L
    private var audioFrames = 0L
    private var firstAudioMs = -1L
    private var lastAudioMs = -1L
    private var aacConfig = false
    private var missingConfig = false

    fun header(bytes: ByteArray) {
        if (bytes.size >= 9 && bytes[0] == 'F'.code.toByte() &&
            bytes[1] == 'L'.code.toByte() && bytes[2] == 'V'.code.toByte()
        ) headerFlags = bytes[4].toInt() and 0xff
    }

    fun tag(bytes: ByteArray, offset: Int, length: Int, type: Int, timestampMs: Long, config: Boolean) {
        if (length <= 15) return
        if (type == FlvConstants.TAG_VIDEO && !config) {
            if (videoFrames++ == 0L) firstVideoMs = timestampMs
            lastVideoMs = timestampMs
        }
        if (type != FlvConstants.TAG_AUDIO) return
        val aac = (bytes[offset + 11].toInt() and 0xf0) == 0xa0
        if (config) {
            if (aac) aacConfig = length >= 19 // FLV tag overhead + AAC prefix + two ASC bytes
            return
        }
        if (aac && !aacConfig) missingConfig = true
        if (audioFrames++ == 0L) firstAudioMs = timestampMs
        lastAudioMs = timestampMs
    }

    private val actualFlags: Int
        get() = (if (audioFrames > 0) 4 else 0) or (if (videoFrames > 0) 1 else 0)

    /**
     * Some lines declare video only, then add AAC after the first GOP. Readers such as Media3
     * choose tracks from byte 4. Patch only that byte after flushing and before publishing.
     * A non-seekable provider must never cause the original recording to be discarded.
     */
    fun finish(output: OutputStream): String? {
        val flags = actualFlags
        if (headerFlags >= 0 && flags != 0 && (headerFlags and 5) != flags) {
            val fixed = ((headerFlags and 5.inv()) or flags).toByte()
            val patched = try {
                (output as? FileOutputStream)?.channel?.write(ByteBuffer.wrap(byteArrayOf(fixed)), 4L) == 1
            } catch (_: Exception) {
                // Some content providers have no seekable channel, even when "rw" opens.
                false
            }
            if (!patched && (flags and headerFlags) != flags) return "录像轨道标记未能更新，部分播放器可能无法识别声音或画面"
        }
        return when {
            missingConfig -> "录像缺少 AAC 音频配置，部分声音可能无法播放"
            audioFrames == 0L && aacConfig && lastVideoMs - firstVideoMs >= 2_000 -> "直播提供了音频配置，但录像没有收到音频帧"
            else -> null
        }
    }

    fun summary(): String = "flags=$headerFlags->$actualFlags videoFrames=$videoFrames audioFrames=$audioFrames " +
        "audioMs=$firstAudioMs..$lastAudioMs aacConfig=$aacConfig missingConfig=$missingConfig realigned=$clockRealignments"
}
