package io.github.kasuganobot.stream.core.log

import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.player.diagnostics.DeviceReading
import io.github.kasuganobot.stream.player.diagnostics.Phase
import io.github.kasuganobot.stream.player.diagnostics.PowerWindows
import io.github.kasuganobot.stream.player.diagnostics.SessionHealth
import io.github.kasuganobot.stream.player.diagnostics.Visibility
import io.github.kasuganobot.stream.player.diagnostics.WatchMode
import io.github.kasuganobot.stream.player.diagnostics.WatchState
import io.github.kasuganobot.stream.player.diagnostics.Workload
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PlaybackDigestTest {
    @get:Rule val temp = TemporaryFolder()
    private val id = 1797400000000L
    private val intro = "run=$id platform=twitch v=1.3.1 "
    private fun record(tag: String, content: String) =
        "2026-12-16 11:18:09.112 I/Watch$tag [main]: $content\n"

    @Test
    fun integratesTheRealPowerNetworkAndSessionFormatsAndKeepsLastOffSample() {
        val session = SessionHealth(0)
        val active = WatchState(phase = Phase.PLAYING, audio = true, video = true, mode = WatchMode.HW)
        val work = Workload(WatchMode.HW, "HLS-avc-1920x1080@label60", Visibility.APP, true, false, false)
        val r = DeviceReading(
            0, discharging = true, plugged = false, interactive = true, network = "vpn+wifi+metered",
            lowPowerStandby = true, standbyExempt = false, standbyBucket = 10
        )
        session.update(0, active)
        val power = PowerWindows()
        var window: String? = null
        for (i in 0..5) {
            session.update(i * 60_000L, active)
            window = power.sample(work, r.copy(atMs = i * 60_000L))
        }
        val digest = PlaybackDigest()
        digest.collect(
            record("Session", intro + "why=open pid=77") +
                record("Sample", intro + "why=LOW_POWER_STANDBY_ENABLED_CHANGED ${work.label()} ${r.copy(interactive = false).status()} ${r.power()}") +
                record("Sample", intro + "why=SCREEN_ON ${work.label()} ${r.status()} ${r.power()}") +
                record("Net", intro + "why=end net=wifi ${HlsLoads().summary()} ${PlaybackNetwork(Platform.TWITCH).summary()}") +
                record("Power", intro + requireNotNull(window)) +
                record("Session", intro + "why=end pid=77 endReason=close ${session.summary()} ${active.describe()} ${power.summary()}")
        )
        val result = digest.render()
        assertTrue(result, "playMs=300000" in result)
        assertTrue(result, "WatchPower " in result && "source=unavailable" in result)
        assertTrue(result, "WatchNet " in result && "cdn{ok=0" in result)
        assertTrue("screen=0" in result && "screen=1" in result)
        assertTrue("lowPowerStandby=1 standbyExempt=0 standbyBucket=10" in result)
        assertFalse("why=open" in result)
    }

    @Test
    fun keepsMatchedWindowsAndTheirEvidenceWhenTheStreamOmitsCadence() {
        val digest = PlaybackDigest()
        val power = PowerWindows()
        val work = Workload(WatchMode.HW, "FLV-avc-1280x720@?", Visibility.APP, true, false, false)
        val base = DeviceReading(
            0, batteryPct = 78, batteryDeciC = 330, voltageMv = 4000, discharging = true, plugged = false,
            interactive = true, network = "wifi", brightness = "win150", refreshHz = 60, idle = false, saver = false
        )
        for (i in 0..11) {
            val r = base.copy(atMs = i * 60_000L, chargeUah = 4_000_000L - 20_000L * i, batteryDeciC = 330 + i)
            val workload = if (i < 6) work else work.copy(mode = WatchMode.SW)
            power.sample(workload, r, fps = 30, kbps = 1200)?.let {
                digest.collect(record("Power", intro + "atMs=${r.atMs} $it"))
            }
        }
        digest.collect(record("Session", intro + "why=end pid=73 playMs=660000 ${power.summary()}"))
        val summary = digest.render()
        assertTrue(summary, "hwVsSwDeviceSavingPct=0 hwLessRiseDc=0" in summary)
        assertTrue("pairFmt=FLV-avc-1280x720@?" in summary && "hwKbps=1200 swKbps=1200" in summary)
        assertTrue("WatchPower" in summary && "windowRebufferMs=0" in summary)
    }

    private fun minute(minute: Int, drops: Int = minOf(minute, 4) * 10, gaps: Int = 0): String {
        val t = minute * 60_000L
        val buffers = if (minute > 61) 1 else 0
        val mode = if (minute == 2) "SW" else "HW"
        return record("Sample", intro + "why=minute atMs=$t mode=$mode fmt=FLV-avc-1280x720@? screen=1 " +
            "net=wifi heapMiB=${14 + minute % 10} nativeMiB=25 battDc=${300 + minute} " +
            "videoOut=${minute * 1800} dropped=$drops audioOut=${minute * 2500} playMs=${t - 400 - buffers * 250} " +
            "rebuffer=$buffers rebufferMs=${buffers * 250} gaps=$gaps")
    }

    @Test
    fun comparesEarlyAndLatestFiveMinutesWithoutMisattributingStartupDrops() {
        val digest = PlaybackDigest()
        for (i in 1..65) digest.collect(minute(i))
        digest.collect(record("Session", intro + "why=end pid=7 playMs=3899350"))
        val trends = digest.render().lineSequence().filter { "WatchTrend " in it }.toList()
        assertEquals(2, trends.size)
        assertTrue("period=early fromMs=60000 toMs=360000 playMs=300000" in trends[0])
        assertTrue("dropped=30 " in trends[0] && "mode=mixed " in trends[0])
        assertTrue("period=latest fromMs=3600000 toMs=3900000 playMs=299750 rebuffer=1 rebufferMs=250" in trends[1])
        assertTrue("videoOut=9000 dropped=0 audioOut=12500" in trends[1])
        assertTrue("heapMiB=14->19 nativeMiB=25->25 battDc=360->365 mode=HW" in trends[1])
    }

    @Test
    fun omitsShortOverlappingAndUnobservedSpansAndNeverReconstructsRotatedHistory() {
        val digest = PlaybackDigest()
        digest.collect(record("Session", intro + "why=started pid=7 playMs=1"))
        for (i in 1..10) digest.collect(minute(i))
        assertFalse("WatchTrend" in digest.render())
        for (i in 60..63) digest.collect(minute(i))
        assertFalse("WatchTrend" in digest.render())
        for (i in 64..66) digest.collect(minute(i, gaps = 1))
        assertFalse("WatchTrend" in digest.render())
        val rotated = PlaybackDigest()
        rotated.collect(record("Session", intro + "why=end pid=7 playMs=4200000"))
        for (i in 65..70) rotated.collect(minute(i))
        val text = rotated.render()
        assertTrue("WatchTrend period=latest " in text)
        assertFalse("WatchTrend period=early " in text)
        rotated.collect(minute(71, drops = 0))
        assertFalse("WatchTrend" in rotated.render())
    }

    @Test
    fun preservesLongPlaybackExitAndBothPlatformsAcrossShortVisits() {
        val digest = PlaybackDigest()
        digest.collect(record("Session", intro + "why=hour pid=42 playMs=3720000"))
        digest.collect(record("Exit", intro + "previousSession=unfinished osExit=userRequested reasonCode=10"))
        digest.collect(record("Session", "run=${id + 1} platform=kick v=1.3.1 why=end pid=4 playMs=0"))
        digest.collect(record("Net", "run=${id + 1} platform=kick v=1.3.1 why=end net=offline segErr=1"))
        repeat(120) {
            digest.collect(record("Session", "run=${id + 2 + it} platform=douyin v=1.3.1 why=end pid=5 playMs=4000"))
        }
        val result = digest.render()
        assertTrue("playMs=3720000" in result && "osExit=userRequested" in result)
        assertTrue("platform=kick" in result && "segErr=1" in result)
        assertTrue("run=${id + 121}" in result)
        assertFalse("run=${id + 3} " in result)
        assertTrue(result.length < 28_000)
    }

    @Test
    fun ignoresRawLogsUnknownMetricsAndPrivateMultilinePayloads() {
        val digest = PlaybackDigest()
        digest.collect(record("Session", intro + "why=started pid=34 playMs=42"))
        digest.collect(record("Event", intro + "event=private"))
        digest.collect(record("Net", intro + "net=https://private.example/"))
        digest.collect(record("Sample", intro + "why=minute roomId=123456789"))
        digest.collect(record("Power", intro + "deviceMw=4000 URL=private"))
        digest.collect(record("Session", intro + "why=end url=https://private.example/room"))
        digest.collect("http://private.com/test/ I/WatchSession [main]: ${intro}why=end playMs=89\n")
        val result = digest.render()
        assertFalse("private" in result || "123456789" in result || "why=end" in result)
        assertTrue("playMs=42" in result)
    }

    @Test
    fun fileAndClippedPasteKeepDigestAtFrontAndClearingTheLogRemovesIt() {
        RollingFileLogger(temp.newFolder()).use { logger ->
            logger.log(LogLevel.INFO, "WatchSession", intro + "why=end pid=77 playMs=4000")
            logger.log(LogLevel.INFO, "Http", "secret-room-" + "A".repeat(160_000))
            val header = "PureStream\n${AppLog.HEADER_END_MARKER}\n"
            val bytes = ByteArrayOutputStream()
            val size = logger.exportToStream(bytes, header)
            assertEquals(bytes.size().toLong(), size)
            assertTrue(size <= RollingFileLogger.MAX_LOG_BYTES)
            val text = bytes.toString("UTF-8")
            val paste = DebianPasteUploader.truncateToLatestTail(text)
            assertTrue(paste.toByteArray().size <= DebianPasteUploader.MAX_PASTE_BYTES)
            assertTrue("playMs=4000" in paste.substringBefore(AppLog.HEADER_END_MARKER))
            assertTrue("playMs=4000" in logger.playbackDigest())
            assertFalse("secret-room" in logger.playbackDigest())
            logger.clear()
            assertEquals("", logger.playbackDigest())
        }
    }

    @Test
    fun onlyLatestIncompleteSessionInImmediatePredecessorCanTriggerAnExitLookup() {
        fun entry(tag: String, message: String) = LogEntry(0, 0, "", LogLevel.INFO, tag, "main", message)
        val start = entry("WatchSession", intro + "why=open pid=3456")
        val end = entry("WatchSession", intro + "why=end pid=3456")
        val next = entry("AppInit", "new process")
        val pending = PlaybackDigest.unfinished(listOf(next, start, entry("Http", "irrelevant")))!!
        assertEquals(intro, pending.prefix)
        assertEquals(3456, pending.pid)
        assertNull(pending.observedMs)
        assertNull(PlaybackDigest.unfinished(listOf(start, end)))
        assertNull(PlaybackDigest.unfinished(listOf(start, next)))
        assertNull(PlaybackDigest.unfinished(listOf(start.copy(message = intro + "why=open pid=-1"))))
    }

    @Test
    fun exitEvidenceUsesOnlyMatchingSessionAndSafeCategories() {
        fun entry(tag: String, message: String) = LogEntry(0, 0, "", LogLevel.INFO, tag, "main", message)
        val start = entry("WatchSession", intro + "why=background pid=3456 wallMs=5000 fgs=1")
        val pending = PlaybackDigest.unfinished(listOf(
            start,
            entry("WatchEvent", intro + "event=BACKGROUND atMs=5010 fgs=1"),
            entry("WatchEvent", intro + "event=private atMs=5011"),
            entry("WatchSample", intro + "why=minute atMs=5020 fgs=0"),
            entry("WatchEvent", intro.replace(id.toString(), (id + 1).toString()) + "event=mediaStop atMs=8000 fgs=1")
        ))!!
        assertEquals("BACKGROUND", pending.lastEvent)
        assertEquals(5020L, pending.observedMs)
        assertEquals(0L, pending.lastFgs)
        assertEquals("none", PlaybackDigest.classifyDescription(null))
        assertEquals("taskRemoval", PlaybackDigest.classifyDescription("remove task 37: user@private"))
        assertEquals("unclassified", PlaybackDigest.classifyDescription("https://private.example/auth?token=secret"))
        assertEquals("powerPolicy", PlaybackDigest.classifyDescription("POWER_SAVE user@private"))
        val digest = PlaybackDigest()
        digest.collect(record("Session", intro + "why=background pid=3456 wallMs=5000 fgs=1 keptSource=1 " +
            "host=BACKGROUND serviceEvent=serviceStarted trim=20 hlsEdgeSeeks=2 hlsEdgeRetries=1 " +
            "recoveryWaitMs=1800 maxRecoveryWaitMs=1100 offRecoveryWaitMs=420"))
        digest.collect(record("Exit", intro + "previousSession=unfinished osExit=other reasonCode=13 status=0 " +
            "pssKb=4321 rssKb=- exitHint=powerPolicy lastEvent=BACKGROUND lastFgs=0 observedMs=5020 afterObservedMs=579"))
        digest.collect(record("Exit", intro + "previousSession=unfinished osExit=other exitHint=secret"))
        val text = digest.render()
        assertTrue("host=BACKGROUND" in text && "afterObservedMs=579" in text && "exitHint=powerPolicy" in text)
        assertTrue("hlsEdgeSeeks=2 hlsEdgeRetries=1" in text)
        assertTrue("recoveryWaitMs=1800 maxRecoveryWaitMs=1100 offRecoveryWaitMs=420" in text)
        assertFalse("secret" in text)
    }

    @Test
    fun mixedPowerIsGlobalAndRefreshRequestsRemainDistinctFromDeviceReadings() {
        val digest = PlaybackDigest()
        digest.collect(
            record("Session", intro + "why=open pid=10") +
                record("Mixed", intro + "windowMs=300000 runs=3 samples=7 source=energy deviceMw=3000") +
                record("Mixed", intro + "windowMs=420000 runs=5 samples=10 source=charge_voltage usedUah=50000 deviceMw=1600") +
                record("Sample", intro + "why=minute hz=120 refreshPolicy=ADAPTIVE_VIDEO_60HZ movingChat=0 viewIdle=1" +
                    " hlsSegmentTargetMs=6000 hlsTargetMs=9077 hlsOffsetMs=-") +
                record("Sample", intro + "why=minute hz=120 refreshPolicy=untrusted") +
                record("Mixed", intro + "runs=6 url=secret")
        )
        val text = digest.render()
        assertTrue(text, text.contains("WatchMixed 2026-12-16 11:18:09 windowMs=420000 runs=5"))
        assertTrue(text.contains("hz=120 refreshPolicy=ADAPTIVE_VIDEO_60HZ"))
        assertTrue(text.contains("hlsSegmentTargetMs=6000 hlsTargetMs=9077 hlsOffsetMs=-"))
        assertFalse(text.contains("deviceMw=3000"))
        assertFalse(text.contains("untrusted"))
        assertFalse(text.contains("secret"))
    }

    @Test
    fun acceptsResolveErrorAndStreamUnavailableMetrics() {
        val digest = PlaybackDigest()
        val sessionA = "run=$id platform=bilibili v=1.4.5 "
        val sessionB = "run=${id + 1} platform=huya v=1.4.5 "
        digest.collect(
            record(
                "Session",
                sessionA + "why=resolveError pid=77 wallMs=1200 playMs=0 errors=1 lastErrorCode=-1001" +
                    " lastErrorAtMs=1200 recoveryWaitMs=0 maxRecoveryWaitMs=0 offRecoveryWaitMs=0 state=STOPPED"
            ) +
                record(
                    "Session",
                    sessionB + "why=end pid=77 endReason=streamUnavailable wallMs=1500 playMs=0" +
                        " errors=1 lastErrorCode=-1002 lastErrorAtMs=1400 recoveryWaitMs=0 state=STOPPED"
                )
        )
        val result = digest.render()
        assertTrue(result, "why=resolveError" in result)
        assertTrue(result, "lastErrorCode=-1001" in result)
        assertTrue(result, "endReason=streamUnavailable" in result)
        assertTrue(result, "lastErrorCode=-1002" in result)
    }
}
