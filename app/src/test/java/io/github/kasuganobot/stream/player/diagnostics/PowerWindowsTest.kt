package io.github.kasuganobot.stream.player.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerWindowsTest {
    private val hw = Workload(WatchMode.HW, "HLS-avc-1920x1080@label60", Visibility.APP, true, false, false)
    private val sw = hw.copy(mode = WatchMode.SW)
    private val start = DeviceReading(
        atMs = 0, batteryPct = 75, batteryDeciC = 320, voltageMv = 4000,
        chargeUah = 4_500_000L, discharging = true, plugged = false, interactive = true,
        idle = false, saver = false, network = "wifi", brightness = "sys125", refreshHz = 60
    )

    private fun collect(
        monitor: PowerWindows, mode: Workload = hw, base: DeviceReading = start,
        perMinute: Long = 20_000L, fps: Int = 60, kbps: Long = 6000L,
        vary: (Int, DeviceReading) -> DeviceReading = { _, sample -> sample }
    ): String? {
        var result: String? = null
        for (i in 0..5) {
            val sample = base.copy(
                atMs = base.atMs + 60_000L * i, chargeUah = base.chargeUah?.minus(i * perMinute),
                batteryDeciC = base.batteryDeciC?.plus(i), batteryPct = base.batteryPct?.minus(i / 2)
            )
            result = monitor.sample(mode, vary(i, sample), fps, kbps)
            if (i < 5) assertNull(result)
        }
        return result
    }

    @Test
    fun cadenceDoesNotPretendLabelFpsWasMeasured() {
        assertEquals("fmt60", cadenceLabel(59.94f, "720p30"))
        assertEquals("label30", cadenceLabel(-1f, "原画720P30"))
        assertEquals("label60", cadenceLabel(null, "原画 (1080p60)"))
        assertEquals("?", cadenceLabel(Float.NaN, "1080p"))
        assertEquals("?", cadenceLabel(null, "蓝光50M"))
        assertEquals("?", cadenceLabel(null, "1080p6000"))
    }

    @Test
    fun usesRealElapsedTimeAndCorrectChargeAndEnergyUnits() {
        val monitor = PowerWindows()
        val label = requireNotNull(collect(monitor))
        assertTrue(label, "deviceMw=4800 deviceMa=1200 source=charge_voltage" in label)
        assertTrue("riseDc=5 pct=75->73" in label)
        assertTrue("hwMeasuredMs=300000 hwDeviceMw=4800" in monitor.summary())
        assertTrue("hwTempMs=300000 hwRiseDcPer5Min=5" in monitor.summary())
        assertTrue("hwVsSwDeviceSavingPct=-" in monitor.summary())
        val energyLabel = requireNotNull(collect(PowerWindows()) { minute, sample ->
            sample.copy(energyNwh = 16_000_000_000L - 20_000_000L * minute)
        })
        assertTrue(energyLabel, "deviceMw=1200 deviceMa=1200 source=energy" in energyLabel)
    }

    @Test
    fun skipsChargingCounterGlitchesAndUnsupportedValues() {
        assertNull(collect(PowerWindows(), base = start.copy(plugged = true)))
        assertNull(collect(PowerWindows(), base = start.copy(discharging = false)))
        assertNull(collect(PowerWindows()) { n, d -> if (n == 3) d.copy(plugged = true) else d })
        val reset = collect(PowerWindows()) { n, d -> if (n == 3) d.copy(chargeUah = 5_000_000) else d }
        assertTrue("deviceMw=-" in requireNotNull(reset))
        assertTrue("deviceMw=-" in requireNotNull(collect(PowerWindows(), perMinute = 0)))
        assertTrue("source=unavailable" in requireNotNull(collect(PowerWindows(), base = start.copy(chargeUah = null))))
    }

    @Test
    fun anInterruptedMinuteOrNetworkChangeCannotContributeToTheNextWindow() {
        val monitor = PowerWindows()
        assertNull(collect(monitor) { i, sample -> if (i == 2) sample.copy(network = "cell") else sample })
        monitor.interrupt()
        assertNull(collect(monitor) { i, sample -> if (i > 2) sample.copy(atMs = sample.atMs + 120000) else sample })
        monitor.interrupt()
        assertNull(collect(monitor) { i, sample ->
            if (i == 3) monitor.sample(null, sample)
            sample
        })
        assertTrue("windows=0 " in monitor.summary())
    }

    @Test
    fun briefBuffersAreTaggedInDailyReadingsButNeverCountAsMatchedSamples() {
        val monitor = PowerWindows()
        collect(monitor, sw)
        var result: String? = null
        for (i in 0..5) {
            val sample = start.copy(atMs = 360_000L + i * 60_000L, chargeUah = 4_400_000L - i * 20_000L)
            result = monitor.sample(hw, sample, 60, 6000, totalRebufferMs = if (i < 2) 500L else 1_955L)
        }
        assertTrue("windowRebufferMs=1455" in requireNotNull(result))
        assertTrue("hwMeasuredMs=300000 hwDeviceMw=4800" in monitor.summary())
        assertTrue("hwVsSwDeviceSavingPct=-" in monitor.summary())
        for (i in 1..5) {
            val sample = start.copy(atMs = 660_000L + i * 60_000L, chargeUah = 4_300_000L - i * 20_000L)
            assertNull(monitor.sample(hw, sample, 60, 6000, totalRebufferMs = 3_956L))
        }
        assertTrue("windows=2 " in monitor.summary())
    }

    @Test
    fun pairedOnlyForCloselyMatchedVerifiedVideoInTheSameMonitor() {
        val monitor = PowerWindows()
        collect(monitor)
        val later = start.copy(atMs = 360_000, batteryDeciC = 325, chargeUah = 4_400_000)
        val comparison = collect(monitor, sw, later, 25_000) { minute, sample ->
            sample.copy(batteryDeciC = 325 + 2 * minute)
        }
        assertTrue("hwVsSwDeviceSavingPct=20 hwLessRiseDc=5 hwMw=4800 swMw=6000" in requireNotNull(comparison))
        assertTrue("hwVsSwDeviceSavingPct=20" in monitor.summary())
        val other = PowerWindows()
        collect(other, sw, later, 25_000)
        assertTrue("hwVsSwDeviceSavingPct=-" in other.summary())
    }

    @Test
    fun comparesTemperatureWhenBatteryFuelGaugeIsUnavailableButNeverInfersWatts() {
        val monitor = PowerWindows()
        val base = start.copy(chargeUah = null)
        collect(monitor, hw, base)
        val result = collect(monitor, sw, base.copy(atMs = 360_000L)) { minute, r ->
            r.copy(batteryDeciC = 320 + minute * 3)
        }
        assertTrue("hwVsSwDeviceSavingPct=- hwLessRiseDc=10 hwMw=- swMw=-" in requireNotNull(result))
        assertTrue("hwRiseDc=5 swRiseDc=15" in monitor.summary())
        assertTrue("hwMeasuredMs=0 hwDeviceMw=-" in monitor.summary())
    }

    @Test
    fun missingDeclaredFpsNeedsStableMeasuredFpsAndKnownCodecAndDimensions() {
        val video = hw.copy(format = "HLS-avc-640x360@?")
        val monitor = PowerWindows()
        collect(monitor, video, fps = 30, kbps = 705)
        val swVideo = video.copy(mode = WatchMode.SW)
        val result = collect(monitor, swVideo, start.copy(atMs = 360_000L), 25_000, 30, 710)
        assertTrue("hwVsSwDeviceSavingPct=20" in requireNotNull(result))
        assertTrue("pairFmt=HLS-avc-640x360@?" in result && "hwFps=30 swFps=30" in result)
        for (noDimensions in listOf(true, false)) {
            val other = PowerWindows()
            val format = if (noDimensions) "HLS-avc-?x?@?" else video.format
            collect(other, video.copy(format = format), fps = 30, kbps = 705)
            for (i in 0..5) {
                val r = start.copy(atMs = 360_000L + i * 60_000L, chargeUah = 4_400_000L - i * 25_000L)
                val fps = if (noDimensions || i != 3) 30 else 25
                other.sample(swVideo.copy(format = format), r, fps, 710L)
            }
            assertTrue("hwVsSwDeviceSavingPct=-" in other.summary())
        }
    }

    @Test
    fun excludesVariableDisplaysAndDifferentVideoLoadsButKeepsAbsoluteReadings() {
        val later = start.copy(atMs = 360_000)
        for (variant in 1..11) {
            val monitor = PowerWindows()
            val baseline = if (variant == 1) start.copy(brightness = "auto100") else start
            val first = requireNotNull(collect(monitor, base = baseline) { i, d ->
                if (variant == 2 && i == 1) d.copy(refreshHz = 120) else d
            })
            assertTrue("deviceMw=4800" in first)
            if (variant == 2) assertTrue("displayVaries=1" in first)
            val line = when (variant) {
                1 -> collect(monitor, sw, later.copy(brightness = "auto100"))
                2 -> collect(monitor, sw, later)
                3 -> collect(monitor, sw, later.copy(batteryDeciC = 340))
                4 -> collect(monitor, sw, later.copy(network = "cell"))
                5 -> collect(monitor, sw.copy(recording = true), later)
                6 -> collect(monitor, sw.copy(format = "FLV-avc-720x480@?"), later)
                7 -> collect(monitor, sw, later, fps = 48)
                8 -> collect(monitor, sw, later, kbps = 8500)
                9 -> collect(monitor, sw, later.copy(atMs = 2_000_000))
                10 -> collect(monitor, sw, later.copy(brightness = "win90"))
                else -> collect(monitor, sw, later.copy(batteryPct = 55))
            }
            assertFalse("variant $variant", "hwVsSwDeviceSavingPct" in requireNotNull(line))
        }
    }
}
