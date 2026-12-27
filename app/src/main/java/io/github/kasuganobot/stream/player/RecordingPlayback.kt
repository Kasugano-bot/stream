package io.github.kasuganobot.stream.player

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ContentDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.flv.FlvExtractor
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.ts.TsExtractor
import java.io.InputStream
import java.util.BitSet
import java.util.concurrent.atomic.AtomicBoolean

/** Correct only the local read view. Never rewrite an existing recording. */
internal data class RecordingFlvInfo(
    val hevc: Boolean,
    val extraFlags: Int,
    val unconfirmedAudio: Boolean = false,
    val earlyAudio: BitSet = BitSet()
) {
    fun patch(buffer: ByteArray, offset: Int, count: Int, position: Long, videoOnly: Boolean) {
        if (position <= 4 && position + count > 4) {
            val index = offset + (4 - position).toInt()
            val flags = buffer[index].toInt() or extraFlags
            buffer[index] = (if (videoOnly) flags and 4.inv() else flags).toByte()
        }
        if (position >= earlyAudio.length()) return
        // Media3 cannot enqueue an AAC sample before it has a format. Ignore only
        // those incomplete tags, keeping every byte offset and the later ASC intact.
        var i = earlyAudio.nextSetBit(position.toInt())
        while (i >= 0 && i < position + count) {
            val index = offset + (i - position).toInt()
            if ((buffer[index].toInt() and 31) == FlvConstants.TAG_AUDIO) buffer[index] = 0
            i = earlyAudio.nextSetBit(i + 1)
        }
    }
}

internal fun probeRecordedFlv(input: InputStream): RecordingFlvInfo? {
    val demux = FlvDemuxer()
    val scratch = ByteArray(16 * 1024)
    var flags = -1
    var observed = 0
    var hevc = false
    var bytesRead = 0
    // One bit per probed byte bounds even a long run of malformed tiny tags.
    val earlyAudio = BitSet()
    // Never scan the whole recording for a missing stream. Typical files need just the first read.
    for (chunk in 0 until 128) {
        val size = input.read(scratch)
        if (size <= 0) break
        bytesRead += size
        demux.push(scratch, 0, size)
        if (!demux.skipHeader()) continue
        if (demux.headerBytes.isEmpty()) return null
        flags = demux.headerBytes[4].toInt() and 5
        demux.forEachNextTagSlice { tag ->
            if (tag.length > 15) {
                if (tag.type == FlvConstants.TAG_AUDIO && observed and 4 == 0) {
                    val format = (tag.buffer[tag.offset + 11].toInt() and 0xff) ushr 4
                    // Raw AAC without an AudioSpecificConfig cannot initialize the
                    // decoder. Do not turn a viewable legacy video into a stalled A/V file.
                    if (format != 10 || (tag.isSequenceHeader && tag.length >= 19)) {
                        observed = observed or 4
                    } else {
                        earlyAudio.set(bytesRead - demux.pendingBytes)
                    }
                }
                if (tag.type == FlvConstants.TAG_VIDEO && observed and 1 == 0) {
                    observed = observed or 1
                    hevc = FlvVideoCodec.read(tag.buffer, tag.offset, tag.length) == FlvVideoCodec.HEVC
                }
            }
        }
        if (observed == 5) break
    }
    if (flags < 0) return null
    return RecordingFlvInfo(
        hevc, observed and flags.inv(),
        unconfirmedAudio = observed == 1 && flags and 4 != 0,
        earlyAudio = if ((observed or flags) and 4 != 0) earlyAudio else BitSet()
    )
}

@OptIn(UnstableApi::class)
internal class RecordingFlagReader(
    private val source: DataSource,
    private val info: RecordingFlvInfo,
    private val videoOnly: Boolean
) : DataSource by source {
    private var position = 0L

    override fun open(dataSpec: DataSpec): Long {
        position = dataSpec.position
        return source.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val count = source.read(buffer, offset, length)
        if (count > 0) {
            info.patch(buffer, offset, count, position, videoOnly)
            position += count
        }
        return count
    }
}

@OptIn(UnstableApi::class)
internal fun createRecordingPlayer(
    context: Context,
    info: RecordingFlvInfo?,
    voice: RecordingVoiceProcessor,
    videoOnly: AtomicBoolean
): ExoPlayer {
    val app = context.applicationContext
    val renderers = object : StreamRenderersFactory(app) {
        override fun buildAudioSink(
            context: Context,
            enableFloatOutput: Boolean,
            enableAudioOutputPlaybackParameters: Boolean
        ): AudioSink = DefaultAudioSink.Builder(context)
            .setEnableFloatOutput(false)
            .setAudioProcessors(arrayOf(voice))
            .build()
    }.setEnableDecoderFallback(true)
    val content = DataSource.Factory {
        val reader = ContentDataSource(app)
        val fallback = videoOnly.get()
        if (info == null || (!fallback && info.extraFlags == 0 && info.earlyAudio.isEmpty())) reader
        else RecordingFlagReader(reader, info, fallback)
    }
    val media = ProgressiveMediaSource.Factory(content, ExtractorsFactory {
        when {
            info == null -> arrayOf(
                // Legacy HLS recordings can retain the broadcaster's absolute clock.
                FragmentedMp4Extractor(
                    SubtitleParser.Factory.UNSUPPORTED, 0, TimestampAdjuster(0L), null, emptyList(), null
                ),
                TsExtractor(SubtitleParser.Factory.UNSUPPORTED)
            )
            info.hevc -> arrayOf(HevcFlvExtractor())
            else -> arrayOf(FlvExtractor())
        }
    })
    return ExoPlayer.Builder(app, renderers, media)
        .setAudioAttributes(
            AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
            true
        )
        .setHandleAudioBecomingNoisy(true)
        .build()
}
