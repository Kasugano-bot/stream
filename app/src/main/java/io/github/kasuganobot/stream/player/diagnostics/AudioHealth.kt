package io.github.kasuganobot.stream.player.diagnostics

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.AudioTrackAudioOutput

/** Closed vocabulary only. Never persist the exception, its message, class name, cause or Format. */
@OptIn(UnstableApi::class)
internal fun describeSinkError(error: Exception): String = when (error) {
    is AudioSink.UnexpectedDiscontinuityException -> {
        val actual = error.actualPresentationTimeUs
        val expected = error.expectedPresentationTimeUs
        val deltaMs = if (actual == C.TIME_UNSET || expected == C.TIME_UNSET) null
        else actual / 1000L - expected / 1000L
        "sinkKind=discontinuity sinkDeltaMs=${deltaMs.value()}"
    }
    is AudioSink.WriteException -> "sinkKind=write sinkCode=${error.errorCode} sinkRecoverable=${error.isRecoverable.flag()}"
    is AudioOutput.WriteException -> "sinkKind=write sinkCode=${error.errorCode} sinkRecoverable=${error.isRecoverable.flag()}"
    is AudioSink.InitializationException ->
        "sinkKind=init sinkCode=${error.audioTrackState} sinkRecoverable=${error.isRecoverable.flag()}"
    is AudioOutputProvider.InitializationException -> "sinkKind=init"
    is AudioSink.ConfigurationException, is AudioOutputProvider.ConfigurationException -> "sinkKind=config"
    is AudioTrackAudioOutput.InvalidAudioTrackTimestampException -> "sinkKind=timestamp"
    else -> "sinkKind=other"
}

/**
 * Each failure type has its own rate limit. Keep the last details and counts even when the
 * immediate event was suppressed. Compare existing output samples on the same decoder only.
 * Progress is an observation, not proof of audible sound or an exact recovery time.
 */
internal class AudioHealth(private val opened: Long) {
    private class Issue {
        var count = 0
        var at = 0L
        var details = ""
        private var loggedAt: Long? = null
        private var baseline: Int? = null
        private var after = "unknown"
        private var checkedAt: Long? = null

        fun update(now: Long, output: Int?): Boolean {
            count++
            at = now
            baseline = output
            after = if (output == null) "unknown" else "pending"
            checkedAt = null
            if (loggedAt?.let { now - it < 30_000L } == true) return false
            loggedAt = now
            return true
        }

        fun observe(now: Long, output: Int?) {
            val start = baseline ?: return
            if (now <= at || output == null) return
            if (output < start || now - at > PowerWindows.MAX_SAMPLE_GAP_MS) {
                resetDecoder()
                return
            }
            if (output == start && now - at < 1_000L) return
            checkedAt = now
            after = if (output > start) "advanced" else "flat"
            if (output > start) baseline = null
        }

        fun resetDecoder() {
            baseline = null
            if (after == "pending") after = "unknown"
        }

        fun describe(key: String, opened: Long): String {
            if (count == 0) return ""
            return " ${key}AtMs=${(at - opened).coerceAtLeast(0L)} $details" +
                " ${key}After=$after ${key}AfterMs=${checkedAt?.minus(at).value()}"
        }
    }

    private val sink = Issue()
    private val underrun = Issue()
    val hasEvents get() = sink.count > 0 || underrun.count > 0

    fun sinkError(now: Long, output: Int?, error: Exception): Boolean {
        sink.details = describeSinkError(error)
        return sink.update(now, output)
    }

    fun underrun(now: Long, output: Int?, bytes: Int, bufferMs: Long, feedMs: Long): Boolean {
        underrun.details = "underrunBytes=${bytes.takeIf { it >= 0 }.value()}" +
            " underrunBufferMs=${bufferMs.takeIf { it >= 0L }.value()}" +
            " underrunFeedMs=${feedMs.takeIf { it >= 0L }.value()}"
        return underrun.update(now, output)
    }

    fun observe(now: Long, output: Int?) {
        sink.observe(now, output)
        underrun.observe(now, output)
    }

    fun resetDecoder() {
        sink.resetDecoder()
        underrun.resetDecoder()
    }

    fun summary() = "underruns=${underrun.count} audioSinkErrors=${sink.count}" +
        sink.describe("sink", opened) + underrun.describe("underrun", opened)
}
