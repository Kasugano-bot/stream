package io.github.kasuganobot.stream.player.diagnostics

import android.app.ActivityManager
import android.app.KeyguardManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import androidx.annotation.WorkerThread
import kotlin.math.roundToInt

/** No polling outside a live room, no wakeups, permissions or hardware identifier lookups. */
internal class DeviceSampler(private val context: Context) {
    @WorkerThread
    fun sample(windowBrightness: Float?): DeviceReading {
        val pm = context.service<PowerManager>()
        val bm = context.service<BatteryManager>()
        val battery = read { context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }
        fun extra(key: String): Int? = battery?.getIntExtra(key, Int.MIN_VALUE)?.takeUnless { it == Int.MIN_VALUE }
        val scale = extra(BatteryManager.EXTRA_SCALE)?.takeIf { it > 0 }
        val level = extra(BatteryManager.EXTRA_LEVEL)
        val plugged = extra(BatteryManager.EXTRA_PLUGGED)?.let { it != 0 }
        val discharging = extra(BatteryManager.EXTRA_STATUS) == BatteryManager.BATTERY_STATUS_DISCHARGING
        val interactive = read { pm?.isInteractive }
        val lowPowerStandby = if (Build.VERSION.SDK_INT >= 33) read { pm?.isLowPowerStandbyEnabled } else null
        val runtime = Runtime.getRuntime()

        return DeviceReading(
            atMs = SystemClock.elapsedRealtime(),
            batteryPct = if (scale != null && level != null && level in 0..scale) (100f * level / scale).roundToInt() else null,
            batteryDeciC = extra(BatteryManager.EXTRA_TEMPERATURE)?.takeIf { it in -400..850 },
            voltageMv = extra(BatteryManager.EXTRA_VOLTAGE)?.takeIf { it in 2000..20_000 },
            chargeUah = read { bm?.getLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER) }
                ?.takeIf { it in 1L..100_000_000L },
            energyNwh = read { bm?.getLongProperty(BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER) }
                ?.takeIf { it in 1L..1_000_000_000_000L },
            discharging = discharging,
            plugged = plugged,
            thermal = if (Build.VERSION.SDK_INT >= 29) read { pm?.currentThermalStatus }?.takeIf { it in 0..6 } else null,
            interactive = interactive,
            keyguard = read { context.service<KeyguardManager>()?.isKeyguardLocked },
            saver = read { pm?.isPowerSaveMode },
            idle = read { pm?.isDeviceIdleMode },
            restricted = if (Build.VERSION.SDK_INT >= 28) {
                read { context.service<ActivityManager>()?.isBackgroundRestricted }
            } else null,
            exempt = read { pm?.isIgnoringBatteryOptimizations(context.packageName) },
            // Distinct from power saver and Doze. Enabled does not imply enforcement right now.
            lowPowerStandby = lowPowerStandby,
            standbyExempt = if (Build.VERSION.SDK_INT >= 34 && lowPowerStandby == true) {
                read { pm?.isExemptFromLowPowerStandby }
            } else null,
            standbyBucket = if (Build.VERSION.SDK_INT >= 28) {
                read { context.service<UsageStatsManager>()?.appStandbyBucket }?.takeIf { it in 0..100 }
            } else null,
            network = read { networkLabel(context.service<ConnectivityManager>()) } ?: "unknown",
            brightness = if (interactive == true) read { brightness(windowBrightness) } ?: "-" else "-",
            refreshHz = if (interactive == true) read {
                context.service<DisplayManager>()?.getDisplay(Display.DEFAULT_DISPLAY)?.refreshRate?.roundToInt()
            } else null,
            cpuMs = Process.getElapsedCpuTime(),
            heapMiB = (runtime.totalMemory() - runtime.freeMemory()) / MIB,
            nativeMiB = Debug.getNativeHeapAllocatedSize() / MIB
        )
    }

    // The window setting wins over the system slider. Neither is a measurement of panel nits.
    private fun brightness(window: Float?): String {
        if (window != null && window in 0f..1f) return "win${(255 * window).roundToInt()}"
        val resolver = context.contentResolver
        val setting = Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS)
        val mode = Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE)
        return if (mode == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC) "auto$setting" else "sys$setting"
    }

    private fun networkLabel(cm: ConnectivityManager?): String {
        if (cm == null) return "unknown"
        val network = cm.activeNetwork ?: return "offline"
        val caps = cm.getNetworkCapabilities(network) ?: return "unknown"
        return buildString {
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) append("vpn+")
            append(when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                else -> "other"
            })
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) append("+unvalidated")
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) append("+metered")
        }
    }

    private inline fun <reified T> Context.service(): T? = read { getSystemService(T::class.java) }
    private inline fun <T> read(block: () -> T): T? = try { block() } catch (_: Exception) { null }
    private companion object { const val MIB = 1024L * 1024L }
}
