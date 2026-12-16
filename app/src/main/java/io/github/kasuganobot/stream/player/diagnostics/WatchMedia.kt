package io.github.kasuganobot.stream.player.diagnostics

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import io.github.kasuganobot.stream.core.log.HlsLoads
import java.io.IOException

/** Sparse renderer and load events. No per-frame listener, media copies or bandwidth probe. */
@OptIn(UnstableApi::class)
internal class WatchMedia(
    private val health: SessionHealth,
    private val codecChanged: (String?) -> Unit
) : AnalyticsListener {
    val loads = HlsLoads()
    var isHls = false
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
    ) { health.underruns++ }

    override fun onAudioSinkError(eventTime: AnalyticsListener.EventTime, audioSinkError: Exception) {
        health.audioErrors++
    }

    override fun onVideoCodecError(eventTime: AnalyticsListener.EventTime, videoCodecError: Exception) {
        health.videoErrors++
    }

    private fun accepts(data: MediaLoadData) =
        isHls && (data.dataType == C.DATA_TYPE_MANIFEST || data.dataType == C.DATA_TYPE_MEDIA)

    override fun onLoadCompleted(
        eventTime: AnalyticsListener.EventTime, loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData
    ) {
        if (!accepts(mediaLoadData)) return
        sawHls = true
        val duration = if (mediaLoadData.mediaStartTimeMs != C.TIME_UNSET && mediaLoadData.mediaEndTimeMs != C.TIME_UNSET) {
            mediaLoadData.mediaEndTimeMs - mediaLoadData.mediaStartTimeMs
        } else 0L
        loads.completed(
            mediaLoadData.dataType == C.DATA_TYPE_MANIFEST, loadEventInfo.loadDurationMs,
            loadEventInfo.bytesLoaded, duration
        )
    }

    override fun onLoadCanceled(
        eventTime: AnalyticsListener.EventTime, loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData
    ) {
        if (accepts(mediaLoadData)) loads.canceled()
    }

    override fun onLoadError(
        eventTime: AnalyticsListener.EventTime, loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData,
        error: IOException, wasCanceled: Boolean
    ) {
        // Media3's wasCanceled also means "not retried". The callback itself is a load error.
        if (!accepts(mediaLoadData)) return
        sawHls = true
        loads.failed(mediaLoadData.dataType == C.DATA_TYPE_MANIFEST)
    }
}
