package io.github.kasuganobot.stream.player.diagnostics

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MediaSourceEventListener
import io.github.kasuganobot.stream.core.log.HlsLoads
import java.io.IOException

/** Sparse renderer and load events. No per-frame listener, media copies or bandwidth probe. */
@OptIn(UnstableApi::class)
internal class WatchMedia(
    private val health: SessionHealth,
    private val codecChanged: (String?) -> Unit,
    private val onAudioIssue: (Long, String) -> Unit
) : AnalyticsListener {
    val loads = HlsLoads()
    var isHls = false
        set(value) {
            field = value
            if (value) sawHls = true
        }
    var sawHls = false
        private set
    private var video: DecoderCounters? = null
    private var audio: DecoderCounters? = null
    private var priorRendered = 0L
    private var priorDropped = 0L
    private var priorAudio = 0L

    override fun onVideoDecoderInitialized(
        eventTime: AnalyticsListener.EventTime, decoderName: String,
        initializedTimestampMs: Long, initializationDurationMs: Long
    ) { codecChanged(decoderName) }

    override fun onVideoDecoderReleased(eventTime: AnalyticsListener.EventTime, decoderName: String) {
        codecChanged(null)
    }

    override fun onVideoEnabled(eventTime: AnalyticsListener.EventTime, decoderCounters: DecoderCounters) {
        video = decoderCounters
    }

    override fun onVideoDisabled(eventTime: AnalyticsListener.EventTime, decoderCounters: DecoderCounters) {
        if (video === decoderCounters) finishVideo()
    }

    override fun onAudioEnabled(eventTime: AnalyticsListener.EventTime, decoderCounters: DecoderCounters) {
        audio = decoderCounters
        health.resetAudio()
    }

    override fun onAudioDisabled(eventTime: AnalyticsListener.EventTime, decoderCounters: DecoderCounters) {
        if (audio === decoderCounters) finishAudio()
    }

    private fun finishAudio() {
        priorAudio += audioOutput() ?: 0
        audio = null
        health.resetAudio()
    }

    private fun finishVideo() {
        video?.let {
            it.ensureUpdated()
            priorRendered += it.renderedOutputBufferCount
            priorDropped += it.droppedBufferCount
        }
        video = null
    }

    fun detach() {
        finishVideo()
        finishAudio()
    }

    fun audioOutput(): Int? = audio?.run { ensureUpdated(); renderedOutputBufferCount }

    fun summary(): String {
        video?.ensureUpdated()
        return "videoOut=${priorRendered + (video?.renderedOutputBufferCount ?: 0)}" +
            " dropped=${priorDropped + (video?.droppedBufferCount ?: 0)} audioOut=${priorAudio + (audioOutput() ?: 0)}"
    }

    override fun onAudioUnderrun(
        eventTime: AnalyticsListener.EventTime, bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long
    ) {
        if (health.audio.underrun(eventTime.realtimeMs, audioOutput(), bufferSize, bufferSizeMs, elapsedSinceLastFeedMs)) {
            onAudioIssue(eventTime.realtimeMs, "underrun")
        }
    }

    override fun onAudioSinkError(eventTime: AnalyticsListener.EventTime, audioSinkError: Exception) {
        if (health.audio.sinkError(eventTime.realtimeMs, audioOutput(), audioSinkError)) {
            onAudioIssue(eventTime.realtimeMs, "sink")
        }
    }

    override fun onVideoCodecError(eventTime: AnalyticsListener.EventTime, videoCodecError: Exception) {
        health.videoErrors++
    }
}

/**
 * Registered only on the HLS source that initiated these loads. A progressive FLV request may
 * finish after a switch to HLS, making the player's current protocol unreliable here. Keep the
 * corresponding room counters bound to this source even if the next room has already opened.
 */
@OptIn(UnstableApi::class)
internal class HlsLoadListener(
    private val loads: HlsLoads?,
    private val onDiscard: (LoadEventInfo) -> Unit,
    private val onCompleted: (LoadEventInfo, MediaLoadData) -> Unit
) : MediaSourceEventListener {
    private fun accepts(data: MediaLoadData) =
        data.dataType == C.DATA_TYPE_MANIFEST || data.dataType == C.DATA_TYPE_MEDIA

    override fun onLoadCompleted(
        windowIndex: Int, mediaPeriodId: MediaSource.MediaPeriodId?,
        loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData
    ) {
        if (!accepts(mediaLoadData)) {
            onDiscard(loadEventInfo)
            return
        }
        val duration = if (mediaLoadData.mediaStartTimeMs != C.TIME_UNSET && mediaLoadData.mediaEndTimeMs != C.TIME_UNSET) {
            mediaLoadData.mediaEndTimeMs - mediaLoadData.mediaStartTimeMs
        } else 0L
        loads?.completed(
            mediaLoadData.dataType == C.DATA_TYPE_MANIFEST, loadEventInfo.loadDurationMs,
            loadEventInfo.bytesLoaded, duration
        )
        onCompleted(loadEventInfo, mediaLoadData)
    }

    override fun onLoadCanceled(
        windowIndex: Int, mediaPeriodId: MediaSource.MediaPeriodId?,
        loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData
    ) {
        onDiscard(loadEventInfo)
        if (accepts(mediaLoadData)) loads?.canceled()
    }

    override fun onLoadError(
        windowIndex: Int, mediaPeriodId: MediaSource.MediaPeriodId?,
        loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData,
        error: IOException, wasCanceled: Boolean
    ) {
        onDiscard(loadEventInfo)
        // Media3's wasCanceled also means "not retried". The callback itself is a load error.
        if (accepts(mediaLoadData)) loads?.failed(mediaLoadData.dataType == C.DATA_TYPE_MANIFEST)
    }
}
