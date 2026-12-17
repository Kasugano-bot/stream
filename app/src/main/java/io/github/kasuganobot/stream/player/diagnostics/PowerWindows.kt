package io.github.kasuganobot.stream.player.diagnostics

import kotlin.math.abs
import kotlin.math.roundToInt

internal enum class WatchMode { HW, SW, VIDEO_UNKNOWN, AUDIO_ONLY, VIDEO_DISABLED }
internal enum class Visibility { APP, PIP, BACKGROUND }

/** Only scalars. Neither a room ID nor a stream URL is required for a within-session comparison. */
internal data class DeviceReading(
    val atMs: Long,
    val batteryPct: Int? = null,
    val batteryDeciC: Int? = null,
    val voltageMv: Int? = null,
    val chargeUah: Long? = null,
    val energyNwh: Long? = null,
    val discharging: Boolean = false,
    val plugged: Boolean? = null,
    val thermal: Int? = null,
    val interactive: Boolean? = null,
    val keyguard: Boolean? = null,
    val saver: Boolean? = null,
    val idle: Boolean? = null,
    val restricted: Boolean? = null,
    val exempt: Boolean? = null,
    val lowPowerStandby: Boolean? = null,
    val standbyExempt: Boolean? = null,
    val standbyBucket: Int? = null,
    val network: String = "unknown",
    val brightness: String = "-",
    val refreshHz: Int? = null,
    val cpuMs: Long = 0L,
    val heapMiB: Long = 0L,
    val nativeMiB: Long = 0L
) {
    fun status() = "screen=${interactive.flag()} lock=${keyguard.flag()} save=${saver.flag()}" +
        " idle=${idle.flag()} bgRestricted=${restricted.flag()} exempt=${exempt.flag()} net=$network" +
        " lowPowerStandby=${lowPowerStandby.flag()} standbyExempt=${standbyExempt.flag()} standbyBucket=${standbyBucket.value()}"

    fun power() = "pct=${batteryPct.value()} battDc=${batteryDeciC.value()} thermal=${thermal.value()}" +
        " plug=${plugged.flag()} discharging=${discharging.flag()} uAh=${chargeUah.value()}" +
        " nWh=${energyNwh.value()} mV=${voltageMv.value()} brightness=$brightness hz=${refreshHz.value()}"
}

internal fun Number?.value() = this?.toString() ?: "-"
internal fun Boolean?.flag() = when (this) { true -> "1"; false -> "0"; null -> "-" }

private val cadence = Regex("""(?i)\d{3,4}p\s*(\d{2,3})(?!\d)""")

internal fun advertisedFrameRate(quality: String?): Int? =
    quality?.let { cadence.find(it.take(80)) }?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 10..480 }

/** Some HLS variants omit frameRate. Keep advertised cadence distinct from renderer samples. */
internal fun cadenceLabel(formatFps: Float?, quality: String?): String {
    formatFps?.takeIf { it in 1f..480f }?.let { return "fmt${it.roundToInt()}" }
    return advertisedFrameRate(quality)?.let { "label$it" } ?: "?"
}

internal data class Workload(
    val mode: WatchMode,
    val format: String,
    val visibility: Visibility,
    val chat: Boolean,
    val recording: Boolean,
    val muted: Boolean
) {
    fun label() = "mode=$mode view=$visibility fmt=$format chat=${chat.flag()} rec=${recording.flag()} mute=${muted.flag()}"
}

/**
 * Estimate whole-device discharge in consecutive, non-overlapping clean windows only.
 * Do not integrate CURRENT_NOW (an instantaneous value) or extrapolate a one-percent tick.
 * A charge counter can update in steps. Keep flat readings, reject increases and resets.
 */
internal class PowerWindows {
    private data class Conditions(
        val work: Workload,
        val network: String,
        val screen: Boolean?,
        val saver: Boolean?,
        val idle: Boolean?
    )

    private data class Window(
        val context: Conditions,
        val first: DeviceReading,
        val last: DeviceReading,
        val source: String,
        val meanMw: Int?,
        val meanMa: Int?,
        val rise: Int?,
        val displayVaries: Boolean,
        val rebufferMs: Long,
        val videoFps: Int?,
        val streamKbps: Long?,
        val steadyVideo: Boolean
    ) {
        val duration get() = last.atMs - first.atMs

        fun describe(): String = "${context.work.label()} windowMs=$duration screen=${context.screen.flag()}" +
            " windowRebufferMs=$rebufferMs net=${context.network} save=${context.saver.flag()} brightness=${first.brightness}" +
            " hz=${first.refreshHz.value()} displayVaries=${displayVaries.flag()} fpsAvg=${videoFps.value()}" +
            " kbpsAvg=${streamKbps.value()} battStartDc=${first.batteryDeciC.value()} battEndDc=${last.batteryDeciC.value()}" +
            " riseDc=${rise.value()} pct=${first.batteryPct.value()}->${last.batteryPct.value()}" +
            " deviceMw=${meanMw.value()} deviceMa=${meanMa.value()} source=$source"
    }

    private var first: DeviceReading? = null
    private var previous: DeviceReading? = null
    private var firstRebufferMs = 0L
    private var conditions: Conditions? = null
    private var validCharge = false
    private var validEnergy = false
    private var displayVaries = false
    private var videoSamples = 0
    private var totalFps = 0
    private var minFps = Int.MAX_VALUE
    private var maxFps = 0
    private var totalKbps = 0L
    private var lastHardware: Window? = null
    private var lastSoftware: Window? = null
    private var windows = 0
    private var hwTempMs = 0L
    private var hwRiseDc = 0L
    private var measuredHwMs = 0L
    private var measuredHwMwMs = 0L
    private var measuredSwMs = 0L
    private var measuredSwMwMs = 0L
    private var lastComparison: String? = null

    fun interrupt() {
        first = null
        previous = null
        conditions = null
    }

    private fun begin(context: Conditions, reading: DeviceReading, rebufferMs: Long) {
        first = reading
        firstRebufferMs = rebufferMs
        previous = reading
        conditions = context
        validCharge = reading.chargeUah != null
        validEnergy = reading.energyNwh != null
        displayVaries = false
        videoSamples = 0
        totalFps = 0
        minFps = Int.MAX_VALUE
        maxFps = 0
        totalKbps = 0L
    }

    fun sample(
        work: Workload?,
        reading: DeviceReading,
        fps: Int? = null,
        kbps: Long? = null,
        totalRebufferMs: Long = 0L
    ): String? {
        if (work == null || !reading.discharging || reading.plugged != false) {
            interrupt()
            return null
        }
        val next = Conditions(work, reading.network, reading.interactive, reading.saver, reading.idle)
        val start = first
        val prev = previous
        val rebufferMs = totalRebufferMs - firstRebufferMs
        if (start == null || prev == null || next != conditions ||
            reading.atMs - prev.atMs !in 0..MAX_SAMPLE_GAP_MS || rebufferMs !in 0..MAX_REBUFFER_MS
        ) {
            begin(next, reading, totalRebufferMs)
            return null
        }
        previous = reading
        // LTPO and adaptive brightness must not eliminate measurements of real daily use.
        // Keep their windows for absolute discharge, but exclude them from matched comparisons.
        if (reading.brightness != start.brightness || reading.refreshHz != start.refreshHz) displayVaries = true
        if (fps != null && kbps != null && fps in 1..480 && kbps in 1L..1_000_000L) {
            videoSamples++
            totalFps += fps
            minFps = minOf(minFps, fps)
            maxFps = maxOf(maxFps, fps)
            totalKbps += kbps
        }
        validCharge = validCharge && reading.chargeUah != null && prev.chargeUah != null &&
            reading.chargeUah <= prev.chargeUah
        validEnergy = validEnergy && reading.energyNwh != null && prev.energyNwh != null &&
            reading.energyNwh <= prev.energyNwh

        val elapsed = reading.atMs - start.atMs
        if (elapsed < WINDOW_MS) return null
        val estimate = deviceDischarge(start, reading, validCharge, validEnergy)
        val rise = if (start.batteryDeciC != null && reading.batteryDeciC != null) {
            reading.batteryDeciC - start.batteryDeciC
        } else null
        val result = Window(
            next, start, reading, estimate.source, estimate.mw, estimate.ma, rise, displayVaries, rebufferMs,
            if (videoSamples >= 3) totalFps / videoSamples else null,
            if (videoSamples >= 3) totalKbps / videoSamples else null,
            videoSamples >= 4 && minFps >= 10 && maxFps - minFps <= 2
        )
        windows++
        if (work.mode == WatchMode.HW && result.rise != null) {
            hwTempMs += elapsed
            hwRiseDc += result.rise
        }
        begin(next, reading, totalRebufferMs)
        if (result.meanMw != null) {
            when (work.mode) {
                WatchMode.HW -> {
                    measuredHwMs += elapsed
                    measuredHwMwMs += result.meanMw * elapsed
                }
                WatchMode.SW -> {
                    measuredSwMs += elapsed
                    measuredSwMwMs += result.meanMw * elapsed
                }
                else -> Unit
            }
        }
        if (rebufferMs == 0L && result.rise != null) {
            if (work.mode == WatchMode.HW) lastHardware = result
            if (work.mode == WatchMode.SW) lastSoftware = result
        }
        val comparison = if (result === lastHardware || result === lastSoftware) compare() else null
        if (comparison != null) lastComparison = comparison
        return result.describe() + (comparison?.let { " $it" } ?: "")
    }

    /** An observed A/B delta, never a claim about another app version or decoder-only watts. */
    private fun compare(): String? {
        val hw = lastHardware ?: return null
        val sw = lastSoftware ?: return null
        val context = hw.context
        if (context.copy(work = context.work.copy(mode = WatchMode.SW)) != sw.context ||
            context.work.visibility != Visibility.APP || context.work.recording ||
            context.screen != true || context.saver == null || context.idle != false ||
            hw.displayVaries || sw.displayVaries || hw.first.brightness != sw.first.brightness ||
            hw.first.brightness == "-" || hw.first.brightness.startsWith("auto") ||
            hw.first.refreshHz == null || hw.first.refreshHz != sw.first.refreshHz ||
            context.network in setOf("unknown", "offline") || "unvalidated" in context.network ||
            '@' !in context.work.format || '?' in context.work.format.substringBefore('@') ||
            // Some 360p Twitch playlists omit cadence. Require stable measured output in both windows.
            (context.work.format.endsWith("@?") && !(hw.steadyVideo && sw.steadyVideo)) ||
            abs((hw.videoFps ?: return null) - (sw.videoFps ?: return null)) > 2 ||
            abs((hw.streamKbps ?: return null) - (sw.streamKbps ?: return null)) > sw.streamKbps / 5 ||
            abs(hw.duration - sw.duration) > 15_000 ||
            abs(hw.first.atMs - sw.first.atMs) > 30 * 60_000 ||
            abs((hw.first.batteryDeciC ?: return null) - (sw.first.batteryDeciC ?: return null)) > 10 ||
            abs((hw.first.batteryPct ?: return null) - (sw.first.batteryPct ?: return null)) > 10
        ) return null
        // Temperature is independently available on devices without an energy/charge counter.
        val hwMw = hw.meanMw
        val swMw = sw.meanMw
        val saved = if (hw.source == sw.source && hwMw != null && swMw != null) {
            (100.0 * (swMw - hwMw) / swMw).roundToInt()
        } else null
        val lessRise = (sw.rise ?: return null) - (hw.rise ?: return null)
        return "hwVsSwDeviceSavingPct=${saved.value()} hwLessRiseDc=$lessRise hwMw=${hwMw.value()} swMw=${swMw.value()}" +
            " pairFmt=${context.work.format} hwWindowMs=${hw.duration} swWindowMs=${sw.duration}" +
            " hwRiseDc=${hw.rise} swRiseDc=${sw.rise} hwFps=${hw.videoFps} swFps=${sw.videoFps}" +
            " hwKbps=${hw.streamKbps} swKbps=${sw.streamKbps}"
    }

    fun summary(): String {
        val hw = if (measuredHwMs > 0) (measuredHwMwMs / measuredHwMs).toString() else "-"
        val sw = if (measuredSwMs > 0) (measuredSwMwMs / measuredSwMs).toString() else "-"
        val risePer5Min = if (hwTempMs > 0) (hwRiseDc * WINDOW_MS.toDouble() / hwTempMs).roundToInt() else null
        return "windows=$windows hwTempMs=$hwTempMs hwRiseDcPer5Min=${risePer5Min.value()}" +
            " hwMeasuredMs=$measuredHwMs hwDeviceMw=$hw swMeasuredMs=$measuredSwMs swDeviceMw=$sw " +
            (lastComparison ?: "hwVsSwDeviceSavingPct=-")
    }

    companion object {
        // A few short buffers otherwise make daily power estimates disappear entirely.
        // Even a single millisecond of rebuffering excludes the window from A/B comparisons.
        private const val MAX_REBUFFER_MS = 2_000L
        const val WINDOW_MS = 300_000L
        const val MAX_SAMPLE_GAP_MS = 90_000L
    }
}

private data class Discharge(val source: String, val mw: Int?, val ma: Int?, val usedUah: Long?)

private fun deviceDischarge(
    start: DeviceReading, reading: DeviceReading, validCharge: Boolean, validEnergy: Boolean
): Discharge {
    fun difference(start: Long?, end: Long?): Long? =
        if (start != null && end != null && start > end && end > 0L) start - end else null

    val elapsed = reading.atMs - start.atMs
    val usedUah = difference(start.chargeUah, reading.chargeUah)?.takeIf { validCharge }
    val usedNwh = difference(start.energyNwh, reading.energyNwh)?.takeIf { validEnergy }
    val meanMv = if (start.voltageMv != null && reading.voltageMv != null) {
        (start.voltageMv + reading.voltageMv) / 2.0
    } else null
    val ma = usedUah?.let { it * 3600.0 / elapsed }?.takeIf { it in 1.0..20_000.0 }
    val byEnergy = usedNwh?.let { it * 3.6 / elapsed }?.takeIf { it in 1.0..80_000.0 }
    val mw = byEnergy ?: if (ma != null && meanMv != null) {
        (ma * meanMv / 1000).takeIf { it in 1.0..80_000.0 }
    } else null
    val source = when {
        mw == null -> "unavailable"
        byEnergy != null -> "energy"
        else -> "charge_voltage"
    }
    return Discharge(source, mw?.roundToInt(), ma?.roundToInt(), usedUah.takeIf { ma != null })
}

/**
 * Session changes and short browsing periods are part of ordinary use. Keep a single pair of
 * readings in memory, never assign this estimate to a specific platform or decoder. Only the
 * main thread feeds this accumulator. No extra polling, identifiers or persistence.
 */
internal class MixedPower {
    private var first: DeviceReading? = null
    private var last: DeviceReading? = null
    private var generation = 0L
    private var lastSession = 0L
    private var sessions = 0
    private var samples = 0
    private var lastReportAt: Long? = null

    fun reset() {
        first = null
        last = null
        lastReportAt = null
        sessions = 0
        samples = 0
    }

    fun sample(session: Long, history: Long, reading: DeviceReading): String? {
        if (generation != history) {
            reset()
            generation = history
        }
        if (reading.plugged != false || !reading.discharging ||
            (reading.chargeUah == null && reading.energyNwh == null)
        ) {
            reset()
            return null
        }
        val prev = last
        if (prev != null && (reading.atMs - prev.atMs !in 0..PowerWindows.MAX_SAMPLE_GAP_MS ||
                !continues(prev.chargeUah, reading.chargeUah) || !continues(prev.energyNwh, reading.energyNwh))
        ) reset()
        if (first == null) first = reading
        if (sessions == 0 || session != lastSession) sessions++
        lastSession = session
        last = reading
        samples++
        val priorReport = lastReportAt
        if (priorReport != null && reading.atMs - priorReport < 60_000L) return null
        return report(history)
    }

    // Also include a last partial minute when the room closes without re-reading the battery.
    fun report(history: Long): String? {
        val start = first ?: return null
        val end = last ?: return null
        val elapsed = end.atMs - start.atMs
        if (generation != history || sessions < 2 || samples < 6 || elapsed < PowerWindows.WINDOW_MS ||
            end.atMs == lastReportAt) return null
        val estimate = deviceDischarge(start, end, validCharge = true, validEnergy = true)
        val mw = estimate.mw ?: return null
        lastReportAt = end.atMs
        return "windowMs=$elapsed runs=$sessions samples=$samples source=${estimate.source}" +
            " usedUah=${estimate.usedUah.value()} deviceMa=${estimate.ma.value()} deviceMw=$mw" +
            " pct=${start.batteryPct.value()}->${end.batteryPct.value()}" +
            " battStartDc=${start.batteryDeciC.value()} battEndDc=${end.batteryDeciC.value()}"
    }

    private fun continues(before: Long?, after: Long?) =
        if (before == null) after == null else after != null && after in 1L..before
}
