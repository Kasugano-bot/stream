package io.github.kasuganobot.stream.player.diagnostics

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(UnstableApi::class)
class AudioHealthTest {
    private val sensitive = "https://private.example/stream?token=do-not-log"

    @Test
    fun classifiesMedia3TypesWithoutUsingExceptionMessagesOrRuntimeNames() {
        val format = Format.Builder().setLabel(sensitive).build()
        assertEquals("sinkKind=write sinkCode=-6 sinkRecoverable=1",
            describeSinkError(AudioSink.WriteException(-6, format, true)))
        assertEquals("sinkKind=write sinkCode=-3 sinkRecoverable=0",
            describeSinkError(AudioOutput.WriteException(-3, false)))
        assertEquals("sinkKind=init sinkCode=0 sinkRecoverable=1",
            describeSinkError(AudioSink.InitializationException(sensitive, 0, format, true, SecurityException(sensitive))))
        assertEquals("sinkKind=config", describeSinkError(AudioOutputProvider.ConfigurationException(sensitive)))
        assertEquals("sinkKind=config", describeSinkError(AudioSink.ConfigurationException(sensitive, format)))
        assertEquals("sinkKind=other", describeSinkError(IllegalStateException(sensitive)))
        assertEquals("sinkKind=discontinuity sinkDeltaMs=-302",
            describeSinkError(AudioSink.UnexpectedDiscontinuityException(1_004_000, 1_306_000)))
        assertEquals("sinkKind=discontinuity sinkDeltaMs=-",
            describeSinkError(AudioSink.UnexpectedDiscontinuityException(C.TIME_UNSET, 1_306_000)))
    }

    @Test
    fun callbacksRateLimitEachTypeButKeepLatestTimeDetailsAndAllCounts() {
        val health = SessionHealth(1_000L)
        val events = mutableListOf<String>()
        val media = WatchMedia(health, {}) { now, kind -> events += "$now $kind" }
        fun time(at: Long) = AnalyticsListener.EventTime(at, Timeline.EMPTY, 0, null, 0L, Timeline.EMPTY, 0, null, 0L, 0L)
        val counters = DecoderCounters().apply { renderedOutputBufferCount = 42 }
        media.onAudioEnabled(time(1_000), counters)
        media.onAudioSinkError(time(1_100), IllegalStateException(sensitive))
        media.onAudioUnderrun(time(1_101), 50_000, C.TIME_UNSET, -1L)
        assertTrue("underrunBytes=50000 underrunBufferMs=- underrunFeedMs=-" in health.summary())
        media.onAudioSinkError(time(31_099), IllegalStateException(sensitive))
        media.onAudioUnderrun(time(31_100), 48_000, 250, 300)
        media.onAudioSinkError(time(31_100), AudioOutput.WriteException(-6, true))
        assertEquals(listOf("1100 sink", "1101 underrun", "31100 sink"), events)
        assertTrue("underruns=2 audioSinkErrors=3" in health.summary())
        assertTrue("sinkAtMs=30100 sinkKind=write sinkCode=-6 sinkRecoverable=1" in health.checkpoint())
        assertTrue("underrunAtMs=30100 underrunBytes=48000 underrunBufferMs=250 underrunFeedMs=300" in health.summary())
        assertFalse("private" in health.summary())
        health.audioPulse(31_500L, media.audioOutput())
        assertTrue("sinkAfter=pending" in health.summary())
        health.audioPulse(33_000L, media.audioOutput())
        assertTrue("sinkAfter=flat sinkAfterMs=1900" in health.summary())
        counters.renderedOutputBufferCount++
        health.audioPulse(33_050L, media.audioOutput())
        assertTrue("sinkAfter=advanced sinkAfterMs=1950" in health.summary())
        assertTrue("underrunAfter=advanced underrunAfterMs=1950" in health.checkpoint())
        media.detach()
        assertTrue("sinkAfter=advanced sinkAfterMs=1950" in health.summary())
    }

    @Test
    fun decoderChangesAndLongGapsNeverClaimAudioRecovery() {
        val audio = AudioHealth(0L)
        audio.sinkError(100, 32, IllegalArgumentException(sensitive))
        audio.resetDecoder()
        audio.observe(4_000, 90)
        assertTrue("sinkAfter=unknown sinkAfterMs=-" in audio.summary())
        audio.sinkError(5_000, 120, IllegalArgumentException(sensitive))
        audio.observe(10_000, 3)
        assertTrue("sinkAfter=unknown" in audio.summary())
        audio.underrun(10_100, 42, 12_000, 50, 80)
        audio.observe(10_101 + PowerWindows.MAX_SAMPLE_GAP_MS, 1_000)
        assertTrue("underrunAfter=unknown" in audio.summary())
        audio.sinkError(11_000, null, IllegalArgumentException(sensitive))
        audio.observe(11_001, 500)
        assertTrue("sinkAfter=unknown" in audio.summary())
    }
}
