package io.github.kasuganobot.stream.player.diagnostics

import androidx.annotation.OptIn
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsManifest
import io.github.kasuganobot.stream.core.model.StreamLine
import io.github.kasuganobot.stream.core.network.PlaybackEndpoint
import io.github.kasuganobot.stream.player.PlayerStreamTelemetry
import java.util.Locale

/** Short-lived immutable view. The flow producing it exists only while the stats panel is open. */
class PlaybackDetails internal constructor(
    val generation: Long,
    val playback: PlaybackEndpoint,
    val media: PlaybackEndpoint?,
    val line: StreamLine,
    val isHls: Boolean,
    val location: String,
    val network: String,
    val speeds: List<Long>,
    val mediaBitrateBps: Long?,
    val totalBytes: Long,
    val bufferMs: Long,
    val liveOffsetMs: Long?,
    val speed: Float,
    val videoCodec: String,
    val videoProfile: String,
    val width: Int,
    val height: Int,
    val sourceFps: Float?,
    val renderedFps: Float?,
    val rendered: Int?,
    val dropped: Int?,
    val audioCodec: String,
    val sampleRate: Int?,
    val channels: Int?,
    val recoveries: Int
) {
    val transport: PlaybackEndpoint get() = media ?: playback
}

internal class SpeedWindow {
    private var generation: Long? = null
    private var lastMs = 0L
    private var lastBytes = 0L
    private val samples = ArrayDeque<Long>(24)

    fun record(source: Long, nowMs: Long, totalBytes: Long): List<Long> {
        if (source != generation || totalBytes < lastBytes || nowMs < lastMs) {
            samples.clear()
        } else if (nowMs > lastMs) {
            if (samples.size == 24) samples.removeFirst()
            samples.addLast(((totalBytes - lastBytes).toDouble() * 1000 / (nowMs - lastMs)).toLong())
        }
        lastMs = nowMs
        lastBytes = totalBytes
        generation = source
        return samples.toList()
    }
}

internal fun codecLabel(mime: String?, codecs: String?): String {
    val value = mime?.substringAfter('/')?.takeIf { it.isNotBlank() }
        ?: codecs?.substringBefore(',')?.substringBefore('.') ?: return ""
    return when (value.trim().lowercase(Locale.ROOT)) {
        "avc", "avc1", "avc3", "h264" -> "H.264 / AVC"
        "hevc", "hvc1", "hev1", "h265" -> "H.265 / HEVC"
        "av01", "av1" -> "AV1"
        "x-vnd.on2.vp9", "vp09", "vp9" -> "VP9"
        "x-vnd.on2.vp8", "vp8" -> "VP8"
        "dolby-vision", "dvh1", "dvhe" -> "Dolby Vision"
        "mp4a-latm", "mp4a", "aac" -> "AAC"
        "mpeg" -> if (mime == "audio/mpeg") "MP3" else "MPEG"
        else -> value.uppercase(Locale.ROOT)
    }
}

@OptIn(UnstableApi::class)
internal fun readPlayerDetails(
    exo: ExoPlayer,
    routes: PlaybackRoutes,
    active: PlaybackRoutes.Active,
    location: String,
    network: String,
    speeds: List<Long>,
    telemetry: PlayerStreamTelemetry,
    bytes: Long,
    listening: Boolean,
    recoveries: Int
): PlaybackDetails {
    val video = if (listening) null else exo.videoFormat
    val audio = exo.audioFormat
    val counters = if (listening) null else exo.videoDecoderCounters?.also { it.ensureUpdated() }
    val liveOffset = if (routes.isHls) {
        val timeline = exo.currentTimeline
        val index = exo.currentMediaItemIndex
        val window = if (index in 0 until timeline.windowCount) timeline.getWindow(index, Timeline.Window()) else null
        val playlist = (window?.manifest as? HlsManifest)?.mediaPlaylist
        if (playlist != null && playlist.hasProgramDateTime && !playlist.hasEndTag && window.isDynamic) {
            exo.currentLiveOffset.takeIf { it >= 0L }
        } else null
    } else null
    return PlaybackDetails(
        generation = routes.generation,
        playback = active.playback,
        media = active.media,
        line = active.line,
        isHls = routes.isHls,
        location = location,
        network = network,
        speeds = speeds,
        totalBytes = bytes,
        mediaBitrateBps = telemetry.mediaBitrateBps.takeIf { telemetry.hasSample && it > 0L },
        bufferMs = exo.totalBufferedDuration.coerceAtLeast(0L),
        liveOffsetMs = liveOffset,
        speed = exo.playbackParameters.speed,
        videoCodec = codecLabel(video?.sampleMimeType, video?.codecs),
        videoProfile = video?.codecs.orEmpty(),
        width = video?.width ?: 0,
        height = video?.height ?: 0,
        sourceFps = video?.frameRate?.takeIf { it > 0 && it.isFinite() },
        renderedFps = telemetry.renderedFps.takeIf { telemetry.hasSample && !listening && exo.isPlaying },
        rendered = counters?.renderedOutputBufferCount,
        dropped = counters?.droppedBufferCount,
        audioCodec = codecLabel(audio?.sampleMimeType, audio?.codecs),
        sampleRate = audio?.sampleRate?.takeIf { it > 0 },
        channels = audio?.channelCount?.takeIf { it > 0 },
        recoveries = recoveries
    )
}
