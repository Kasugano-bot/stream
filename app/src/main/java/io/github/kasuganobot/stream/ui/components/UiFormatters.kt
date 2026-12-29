package io.github.kasuganobot.stream.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import io.github.kasuganobot.stream.core.model.Platform
import java.util.Locale

object UiFormatters {
    fun formatDurationClock(durationSec: Long): String {
        val safe = durationSec.coerceAtLeast(0L)
        val hours = safe / 3600L
        val minutes = (safe % 3600L) / 60L
        val seconds = safe % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    fun formatByteSize(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe >= 1_073_741_824L -> String.format(Locale.US, "%.2f GB", safe / 1_073_741_824.0)
            safe >= 1_048_576L -> String.format(Locale.US, "%.1f MB", safe / 1_048_576.0)
            safe >= 1024L -> String.format(Locale.US, "%.1f KB", safe / 1024.0)
            else -> "$safe B"
        }
    }

    fun formatMediaBitrate(bps: Long): String {
        val safe = bps.coerceAtLeast(0L)
        return when {
            safe >= 1_000_000L -> String.format(Locale.US, "%.1f Mbps", safe / 1_000_000.0)
            safe >= 1_000L -> String.format(Locale.US, "%d kbps", (safe + 500L) / 1_000L)
            else -> "0 kbps"
        }
    }

    fun formatNetworkSpeed(bytesPerSec: Long): String {
        val safe = bytesPerSec.coerceAtLeast(0L)
        return when {
            safe >= 10L * 1_048_576L -> String.format(Locale.US, "%.1f MB/s", safe / 1_048_576.0)
            safe >= 1_048_576L -> String.format(Locale.US, "%.2f MB/s", safe / 1_048_576.0)
            safe >= 1_024L -> String.format(Locale.US, "%d KB/s", (safe + 512L) / 1_024L)
            else -> "$safe B/s"
        }
    }

    fun formatStreamTelemetryLabel(
        mediaBitrateBps: Long,
        networkBytesPerSec: Long
    ): String {
        return "码率 ${formatMediaBitrate(mediaBitrateBps)} · 网速 ${formatNetworkSpeed(networkBytesPerSec)}"
    }

    fun platformRoomShareUrl(platform: Platform, roomId: String): String = when (platform) {
        Platform.BILIBILI -> "https://live.bilibili.com/$roomId"
        Platform.HUYA -> "https://www.huya.com/$roomId"
        Platform.DOUYU -> "https://www.douyu.com/$roomId"
        Platform.DOUYIN -> "https://live.douyin.com/$roomId"
        Platform.KUAISHOU -> "https://live.kuaishou.com/u/$roomId"
        Platform.TWITCH -> "https://www.twitch.tv/$roomId"
        Platform.KICK -> "https://kick.com/$roomId"
    }

    fun platformReferer(platform: Platform?): String = when (platform) {
        Platform.BILIBILI -> "https://live.bilibili.com/"
        Platform.HUYA -> "https://www.huya.com/"
        Platform.DOUYU -> "https://www.douyu.com/"
        Platform.DOUYIN -> "https://live.douyin.com/"
        Platform.KUAISHOU -> "https://live.kuaishou.com/"
        Platform.TWITCH -> "https://www.twitch.tv/"
        Platform.KICK -> "https://kick.com/"
        null -> "https://live.bilibili.com/"
    }

    /**
     * Adjusts danmaku RGB color so dark messages remain readable on dark/AMOLED surfaces
     * and white messages remain readable on light surfaces.
     */
    fun readableDanmakuColor(colorRgb: Int, isDarkSurface: Boolean): Color {
        val raw = Color((0xFF000000L or (colorRgb.toLong() and 0xFFFFFFL)).toInt())
        val lum = raw.luminance()
        return when {
            isDarkSurface && lum < 0.14f -> Color(0xFFE6EAFF)
            !isDarkSurface && lum > 0.85f -> Color(0xFF283048)
            else -> raw
        }
    }
}
