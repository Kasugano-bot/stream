package io.github.kasuganobot.stream.player

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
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

/** An old FLV can contain AAC despite a video-only track declaration. Only repair the read view. */
internal data class RecordingFlvInfo(val hevc: Boolean, val extraFlags: Int)

internal fun probeRecordedFlv(input: InputStream): RecordingFlvInfo? {
    val demux = FlvDemuxer()
    val scratch = ByteArray(16 * 1024)
    var flags = -1
    var observed = 0
    var hevc = false
    // Never scan the whole recording for a missing stream. Typical files need just the first read.
    for (chunk in 0 until 128) {
        val size = input.read(scratch)
        if (size <= 0) break
        demux.push(scratch, 0, size)
        if (!demux.skipHeader()) continue
        if (demux.headerBytes.isEmpty()) return null
        flags = demux.headerBytes[4].toInt() and 5
        demux.forEachNextTagSlice { tag ->
            if (tag.length > 15) {
                if (tag.type == FlvConstants.TAG_AUDIO) {
                    val format = (tag.buffer[tag.offset + 11].toInt() and 0xff) ushr 4
                    // Raw AAC without an AudioSpecificConfig cannot initialize the
                    // decoder. Do not turn a viewable legacy video into a stalled A/V file.
                    if (format != 10 || (tag.isSequenceHeader && tag.length >= 19)) {
                        observed = observed or 4
                    }
                }
                if (tag.type == FlvConstants.TAG_VIDEO && observed and 1 == 0) {
                    observed = observed or 1
                    val offset = tag.offset + 11
                    val first = tag.buffer[offset].toInt() and 0xff
                    hevc = if (first and 0x80 == 0) first and 15 == 12 else {
                        tag.length >= 20 && when (String(tag.buffer, offset + 1, 4, Charsets.US_ASCII)) {
                            "hvc1", "hev1" -> true
                            else -> false
                        }
                    }
                }
            }
        }
        if (observed and 1 != 0 && (observed or flags) == 5) {
            return RecordingFlvInfo(hevc, observed and flags.inv())
        }
    }
    return if (flags >= 0) RecordingFlvInfo(hevc, observed and flags.inv()) else null
}

@OptIn(UnstableApi::class)
internal class RecordingFlagReader(
    private val source: DataSource,
    private val extraFlags: Int
) : DataSource by source {
    private var position = 0L

    override fun open(dataSpec: DataSpec): Long {
        position = dataSpec.position
        return source.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val count = source.read(buffer, offset, length)
        if (count > 0) {
            if (position <= 4 && position + count > 4) {
                val index = offset + (4 - position).toInt()
                buffer[index] = (buffer[index].toInt() or extraFlags).toByte()
            }
            position += count
        }
        return count
    }
}

@OptIn(UnstableApi::class)
internal fun createRecordingPlayer(
    context: Context,
    info: RecordingFlvInfo?,
    voice: RecordingVoiceProcessor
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
        val flags = info?.extraFlags ?: 0
        if (flags == 0) reader else RecordingFlagReader(reader, flags)
    }
    val media = ProgressiveMediaSource.Factory(content, ExtractorsFactory {
        when {
            info == null -> arrayOf(
                FragmentedMp4Extractor(SubtitleParser.Factory.UNSUPPORTED),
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
