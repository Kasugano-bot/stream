package io.github.kasuganobot.stream.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.ParserException
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.AacUtil
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.HevcConfig
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput

/**
 * Live HEVC/AAC only. Media3's stock FLV reader handles AVC. Our upstream
 * splicer has already aligned tags, fixed the track flags and rebased DTS.
 * Recording taps stay upstream, so they still see the original FLV payload.
 */
@OptIn(UnstableApi::class)
internal class HevcFlvExtractor : Extractor {
    private val header = ParsableByteArray(11)
    private val payload = ParsableByteArray()
    private val startCode = ParsableByteArray(byteArrayOf(0, 0, 0, 1))
    private lateinit var output: ExtractorOutput
    private lateinit var video: TrackOutput
    private var audio: TrackOutput? = null
    private var readHeader = false
    private var nalLengthBytes = 0
    private var waitForKeyframe = true
    private var audioConfigured = false
    private var originMs = C.TIME_UNSET

    override fun sniff(input: ExtractorInput): Boolean =
        input.peekFully(header.data, 0, 4, true) && isFlv()

    private fun isFlv() = header.data[0] == 0x46.toByte() && header.data[1] == 0x4c.toByte() &&
        header.data[2] == 0x56.toByte() && header.data[3] == 1.toByte()

    override fun init(output: ExtractorOutput) {
        this.output = output
    }

    override fun seek(position: Long, timeUs: Long) {
        if (position == 0L) {
            readHeader = false
            waitForKeyframe = true
            originMs = C.TIME_UNSET
        }
    }

    override fun release() {
        payload.reset(ByteArray(0))
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        if (!readHeader) {
            input.readFully(header.data, 0, 9)
            header.position = 4
            val flags = header.readUnsignedByte()
            val offset = header.readUnsignedInt()
            if (!isFlv() || flags and 1 == 0 || offset !in 9L..65_536L) malformed("file header")
            input.skipFully(offset.toInt() - 9 + 4)
            video = output.track(FlvConstants.TAG_VIDEO, C.TRACK_TYPE_VIDEO)
            if (flags and 4 != 0) audio = output.track(FlvConstants.TAG_AUDIO, C.TRACK_TYPE_AUDIO)
            output.seekMap(SeekMap.Unseekable(C.TIME_UNSET))
            output.endTracks()
            readHeader = true
        }
        if (!input.readFully(header.data, 0, 11, true)) return Extractor.RESULT_END_OF_INPUT
        header.position = 0
        val type = header.readUnsignedByte() and 31
        val size = header.readUnsignedInt24()
        val dtsMs = header.readUnsignedInt24().toLong() or (header.readUnsignedByte().toLong() shl 24)
        if (size > FlvConstants.MAX_PENDING_BYTES) malformed("oversized tag")
        if (type == FlvConstants.TAG_VIDEO || (type == FlvConstants.TAG_AUDIO && audio != null)) {
            payload.reset(size)
            input.readFully(payload.data, 0, size)
            if (type == FlvConstants.TAG_VIDEO) readVideo(dtsMs) else readAudio(dtsMs)
            if (payload.capacity() > PAYLOAD_SHRINK_THRESHOLD_BYTES) {
                payload.reset(ByteArray(PAYLOAD_SHRUNK_CAPACITY_BYTES), 0)
            }
        } else {
            input.skipFully(size)
        }
        input.skipFully(4) // PreviousTagSize
        return Extractor.RESULT_CONTINUE
    }

    private fun timeUs(dtsMs: Long, ctsMs: Int = 0): Long {
        if (originMs == C.TIME_UNSET) originMs = dtsMs
        return (dtsMs - originMs + ctsMs) * 1_000L
    }

    private fun readAudio(dtsMs: Long) {
        val track = audio ?: return
        if (payload.bytesLeft() < 2 || payload.readUnsignedByte() ushr 4 != 10) malformed("expected AAC")
        when (payload.readUnsignedByte()) {
            0 -> {
                val bytes = configBytes()
                val config = parseConfig { AacUtil.parseAudioSpecificConfig(bytes) }
                track.format(
                    Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC)
                        .setChannelCount(config.channelCount).setSampleRate(config.sampleRateHz)
                        .setCodecs(config.codecs).setInitializationData(listOf(bytes)).build()
                )
                audioConfigured = true
            }
            1 -> if (audioConfigured && payload.bytesLeft() > 0) {
                val size = payload.bytesLeft()
                track.sampleData(payload, size)
                track.sampleMetadata(timeUs(dtsMs), C.BUFFER_FLAG_KEY_FRAME, size, 0, null)
            }
        }
    }

    private fun readVideo(dtsMs: Long) {
        if (payload.bytesLeft() < 5) malformed("short video tag")
        val first = payload.readUnsignedByte()
        val key = (first ushr 4) and 7 == 1
        val enhanced = first and 0x80 != 0
        val packetType = if (enhanced) {
            val fourCc = payload.readInt()
            if (fourCc != 0x68766331 && fourCc != 0x68657631) malformed("expected hvc1 or hev1")
            first and 15
        } else {
            if (first and 15 != 12) malformed("expected HEVC codec ID")
            payload.readUnsignedByte()
        }
        if (packetType == 0) {
            if (!enhanced) payload.skipBytes(3)
            val config = parseConfig { HevcConfig.parse(ParsableByteArray(configBytes())) }
            if (config.width <= 0 || config.height <= 0 || config.initializationData.isEmpty()) {
                malformed("missing HEVC configuration")
            }
            nalLengthBytes = config.nalUnitLengthFieldLength
            video.format(
                Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H265)
                    .setCodecs(config.codecs).setWidth(config.width).setHeight(config.height)
                    .setPixelWidthHeightRatio(config.pixelWidthHeightRatio)
                    .setColorInfo(
                        ColorInfo.Builder().setColorSpace(config.colorSpace).setColorRange(config.colorRange)
                            .setColorTransfer(config.colorTransfer).setLumaBitdepth(config.bitdepthLuma)
                            .setChromaBitdepth(config.bitdepthChroma).build()
                    )
                    .setInitializationData(config.initializationData).build()
            )
            waitForKeyframe = true
            return
        }
        if (nalLengthBytes == 0 || (waitForKeyframe && !key)) return
        val cts = when {
            packetType == 1 && payload.bytesLeft() >= 3 -> payload.readInt24()
            enhanced && packetType == 3 -> 0 // CodedFramesX omits composition time
            packetType == 1 -> malformed("short composition time")
            else -> return // sequence end or metadata
        }
        if (payload.bytesLeft() == 0) return
        val size = writeAnnexB()
        video.sampleMetadata(timeUs(dtsMs, cts), if (key) C.BUFFER_FLAG_KEY_FRAME else 0, size, 0, null)
        waitForKeyframe = false
    }

    private fun writeAnnexB(): Int {
        val begin = payload.position
        var size = 0
        while (payload.bytesLeft() > 0) {
            if (payload.bytesLeft() < nalLengthBytes) malformed("short NAL length")
            val lengthPos = payload.position
            var length = 0
            repeat(nalLengthBytes) { length = (length shl 8) or payload.readUnsignedByte() }
            if (length !in 1..payload.bytesLeft()) malformed("invalid NAL length")
            if (nalLengthBytes == 4) {
                // The usual case replaces lengths in place and writes the entire frame once.
                startCode.data.copyInto(payload.data, lengthPos)
                payload.skipBytes(length)
            } else {
                startCode.position = 0
                video.sampleData(startCode, 4)
                video.sampleData(payload, length)
            }
            size += length + 4
        }
        if (nalLengthBytes == 4) {
            payload.position = begin
            video.sampleData(payload, size)
        }
        return size
    }

    private fun configBytes(): ByteArray {
        if (payload.bytesLeft() !in 1..65_536) malformed("invalid configuration size")
        return payload.data.copyOfRange(payload.position, payload.limit())
    }

    private inline fun <T> parseConfig(block: () -> T): T = try {
        block()
    } catch (e: RuntimeException) {
        throw ParserException.createForMalformedContainer("Invalid FLV configuration", e)
    }

    private fun malformed(reason: String): Nothing =
        throw ParserException.createForMalformedContainer("HEVC FLV: $reason", null)

    companion object {
        private const val PAYLOAD_SHRINK_THRESHOLD_BYTES = 256 * 1024
        private const val PAYLOAD_SHRUNK_CAPACITY_BYTES = 64 * 1024
    }
}
