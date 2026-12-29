package io.github.kasuganobot.stream.di

import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.model.StreamCandidateUrl
import io.github.kasuganobot.stream.core.model.StreamFormat
import io.github.kasuganobot.stream.core.model.StreamLine
import io.github.kasuganobot.stream.core.model.StreamQuality
import io.github.kasuganobot.stream.player.StreamPlayerController
import io.github.kasuganobot.stream.recorder.LiveStreamRecorder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LineExpiryTest {
    private val first = StreamLine("a", "primary", videoCodec = "avc")
    private val second = StreamLine("b", "backup", videoCodec = "avc")
    private val quality = StreamQuality("1", "source")
    private val nowSec = 1_800_000_000L

    private fun stream(backupDeadline: Long): PlayableStream {
        val primary = StreamCandidateUrl(first, "https://a.example/1.flv?expires=${nowSec - 1}", StreamFormat.FLV)
        val backup = StreamCandidateUrl(
            second, "https://b.example/1.flv?expires=$backupDeadline", StreamFormat.FLV,
            headers = mapOf("X-Line" to "backup-only")
        )
        return PlayableStream(
            Platform.BILIBILI, "1", "1", listOf(quality), listOf(first, second), quality, first,
            primary.url, listOf(primary, backup), headers = mapOf("X-Shared" to "both"),
            expiresAtEpochSec = nowSec - 1
        )
    }

    @Test
    fun manualFlvRouteUsesIndependentLifetimeWithoutSpreadingPrivateHeaders() {
        val stream = stream(nowSec + 300L)
        val selected = requireNotNull(stream.cachedLineForPlayback(second, nowSec))
        assertEquals(nowSec + 300L, selected.expiresAtEpochSec)
        assertEquals(second, selected.currentLine)
        assertEquals(stream.headers, selected.headers)
        val sameLineBackup = stream.candidateUrls.last().copy(url = "https://mirror.example/1.flv?expires=${nowSec + 60}")
        val withMirror = stream.copy(candidateUrls = stream.candidateUrls + sameLineBackup)
        assertEquals(
            listOf(stream.candidateUrls.last(), stream.candidateUrls.first(), sameLineBackup),
            withMirror.cachedLineForPlayback(second, nowSec)?.candidateUrls
        )
        // Isolate header propagation from the real-clock expiry filter.
        val routes = StreamPlayerController.buildOrderedCandidates(selected.copy(
            url = selected.url.substringBefore('?'),
            expiresAtEpochSec = null,
            candidateUrls = selected.candidateUrls.map { it.copy(url = it.url.substringBefore('?')) }
        ))
        assertEquals(2, routes.size)
        assertEquals("backup-only", routes.first().headers["X-Line"])
        assertNull(routes.last().headers["X-Line"])
        assertEquals("both", routes.last().headers["X-Shared"])
        assertNull(selected.cachedLineForPlayback(first, nowSec))
        for (deadline in listOf(nowSec - 1, nowSec, nowSec + 5)) {
            assertNull(stream(deadline).cachedLineForPlayback(second, nowSec))
        }
        for (platform in listOf(Platform.HUYA, Platform.DOUYU)) {
            assertNull(stream.copy(platform = platform).cachedLineForPlayback(second, nowSec))
        }
    }

    @Test
    fun independentRecorderSchedulesRenewalUsingTheOpenedRouteDeadline() {
        val stream = stream(nowSec + 300L)
        val backup = LiveStreamRecorder.activeFlvRecordingRoute(stream, stream.candidateUrls.last().url)
        assertEquals(second, backup.currentLine)
        assertEquals(nowSec + 300L, backup.expiresAtEpochSec)
        assertEquals(
            (nowSec + 285L) * 1000L,
            LiveStreamRecorder.computeRecorderProactiveTriggerAtMs(backup, nowSec * 1000L)
        )
    }

    @Test
    fun lineSwitchReadsFutureTimestampsWithoutReusingOldLineLifetime() {
        val now = 1_800_000_000L
        val prior = now + 90L
        val url = "https://live.example/test.flv?"
        for (platform in listOf(Platform.DOUYIN, Platform.KUAISHOU)) {
            for (query in listOf("expire=1800003600000", "wsTime=1800000000&expire=1800003600",
                "wsTime=1800000000&expires=1800003600000#live", "txTime=" + (now + 3600).toString(16))) {
                assertEquals(query, now + 3600, lineExpiryEpochSec(platform, url + query, prior, now))
            }
            assertNull(lineExpiryEpochSec(platform, url + "wsTime=1800000000", prior, now))
        }
        assertEquals(now + 3600, lineExpiryEpochSec(Platform.KUAISHOU, url + "wsTime=1800000000&auth_key=1800003600-test", prior, now))
        assertEquals(prior, lineExpiryEpochSec(Platform.BILIBILI, url + "t=1800003600", prior, now))
    }
}
