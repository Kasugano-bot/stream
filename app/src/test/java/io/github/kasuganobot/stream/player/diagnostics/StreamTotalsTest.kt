package io.github.kasuganobot.stream.player.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StreamTotalsTest {
    private val start = StreamTotals(1234, 1, 0, 0, 0, 0)

    @Test
    fun minuteRatesSeparateRenderedFramesAndCompleteMediaFromDownloadBursts() {
        val end = StreamTotals(61234, 1, 5_100_000, 5_000_000, 62500, 1798)
        assertEquals(StreamRates(60_000, 85_000, 640, 30), end.since(start))
        val playlistOnly = end.copy(atMs = 66_234, networkBytes = 5_115_000, videoFrames = 1948)
        assertEquals(StreamRates(5000, 3000, null, 30), playlistOnly.since(end))
    }

    @Test
    fun noStaleRateAcrossResetOrObservationGap() {
        val end = StreamTotals(61_234, 1, 5_100_000, 5_000_000, 62500, 1798)
        assertNull(end.since(null))
        assertNull(end.since(start.copy(generation = 0)))
        assertNull(end.since(start.copy(mediaBytes = 6_000_000)))
        assertNull(end.since(end))
        assertNull(end.copy(atMs = 120000L).since(start))
    }
}
