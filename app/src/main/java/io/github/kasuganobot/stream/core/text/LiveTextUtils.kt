package io.github.kasuganobot.stream.core.text

import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale

/**
 * Shared text, viewer-count, hex-color, URL encoding, and CDN stream-expiry parsing helpers
 * used across all 7 live platform protocols.
 */
object LiveTextUtils {
    private val HTML_TAG_REGEX = Regex("""<[^>]+>""")
    private val CDN_EXPIRY_QUERY_REGEX = Regex(
        """(?:^|[?&])(?:wsTime|txTime|expire|expires|wsSecretTime|t)=([0-9a-fA-F]{8,12})(?:&|$)""",
        RegexOption.IGNORE_CASE
    )
    private const val MIN_VALID_EXPIRY_LEAD_SEC = 60L
    private const val MAX_VALID_EXPIRY_HORIZON_SEC = 30L * 86_400L

    fun stripHtmlAndUnescape(raw: String): String {
        if (raw.isEmpty()) return ""
        val noTags = if (raw.contains('<')) HTML_TAG_REGEX.replace(raw, "") else raw
        return NetworkClientFactory.htmlUnescape(noTags).trim()
    }

    fun enforceHttps(raw: String): String {
        val trimmed = raw.trim()
        return when {
            trimmed.isEmpty() -> ""
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("http://", ignoreCase = true) -> "https://" + trimmed.substring(7)
            else -> trimmed
        }
    }

    fun firstNonBlank(vararg values: String?): String {
        for (v in values) {
            if (!v.isNullOrBlank()) return v.trim()
        }
        return ""
    }

    /**
     * Parses Chinese and shorthand viewer counts (`1.2万`, `3.4亿`, `5.6w`, `12,345`, `8.9k`).
     */
    fun parseChineseViewerCount(raw: String?): Long {
        var s = raw?.trim().orEmpty().removeSuffix("+")
        if (s.isEmpty()) return 0L
        s = s.replace(",", "")
            .replace("人", "")
            .replace("次", "")
            .replace("观看", "")
            .replace("在线", "")
            .replace("人气", "")
            .replace("热度", "")
            .trim()
        if (s.isEmpty()) return 0L

        var multiplier = 1.0
        when {
            s.endsWith("亿") -> {
                multiplier = 100_000_000.0
                s = s.removeSuffix("亿").trim()
            }
            s.endsWith("万") -> {
                multiplier = 10_000.0
                s = s.removeSuffix("万").trim()
            }
            s.endsWith("w", ignoreCase = true) -> {
                multiplier = 10_000.0
                s = s.dropLast(1).trim()
            }
            s.endsWith("k", ignoreCase = true) -> {
                multiplier = 1_000.0
                s = s.dropLast(1).trim()
            }
        }
        val value = s.toDoubleOrNull() ?: return 0L
        return (value * multiplier).toLong().coerceAtLeast(0L)
    }

    /**
     * Parses 24-bit RGB color strings (`#RRGGBB`, `RRGGBB`, `#RGB`, `#AARRGGBB`, or decimal integer).
     */
    fun parseHexColorRgb(raw: String?, defaultColor: Int = 0xFFFFFF): Int {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return defaultColor
        if (trimmed.startsWith("#") || trimmed.startsWith("0x", ignoreCase = true)) {
            val hex = trimmed.removePrefix("#").removePrefix("0x").removePrefix("0X")
            return when (hex.length) {
                3 -> {
                    val r = hex[0].digitToIntOrNull(16) ?: return defaultColor
                    val g = hex[1].digitToIntOrNull(16) ?: return defaultColor
                    val b = hex[2].digitToIntOrNull(16) ?: return defaultColor
                    ((r * 17) shl 16) or ((g * 17) shl 8) or (b * 17)
                }
                6 -> hex.toIntOrNull(16) ?: defaultColor
                8 -> (hex.toLongOrNull(16)?.toInt() ?: return defaultColor) and 0xFFFFFF
                else -> defaultColor
            }
        }
        if (trimmed.length == 6 && trimmed.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            return trimmed.toIntOrNull(16) ?: defaultColor
        }
        trimmed.toLongOrNull()?.let { num ->
            if (num > 0L) return (num.toInt() and 0xFFFFFF)
        }
        return defaultColor
    }

    /**
     * Decodes percent-encoded strings while preserving literal `+` characters (unlike `application/x-www-form-urlencoded`).
     */
    fun urlDecodePreservingPlus(raw: String): String =
        runCatching { URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8") }.getOrDefault(raw)

    /**
     * RFC-3986 percent-encoding (` ` -> `%20`, `*` -> `%2A`, `%7E` -> `~`).
     */
    fun rfc3986Encode(raw: String): String =
        URLEncoder.encode(raw, "UTF-8")
            .replace("+", "%20")
            .replace("*", "%2A")
            .replace("%7E", "~")

    /**
     * Extracts a genuine future CDN stream expiration epoch second from query parameters (`wsTime`,
     * `txTime`, `expire`, `expires`), rejecting Wangsu/WS CDN issuance timestamps (`<= now + 60s`)
     * so proactive renewal is never falsely triggered immediately.
     */
    fun parseCdnExpiryEpochSec(
        url: String,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L
    ): Long? {
        if (url.isBlank()) return null
        val minValid = nowEpochSec + MIN_VALID_EXPIRY_LEAD_SEC
        val maxValid = nowEpochSec + MAX_VALID_EXPIRY_HORIZON_SEC
        for (match in CDN_EXPIRY_QUERY_REGEX.findAll(url)) {
            val token = match.groupValues[1]
            val candidate = if (token.length == 8 && token.any { it in 'a'..'f' || it in 'A'..'F' }) {
                token.toLongOrNull(16)
            } else {
                token.toLongOrNull(10)?.takeIf { it in minValid..maxValid }
                    ?: if (token.length == 8) token.toLongOrNull(16) else null
            }
            if (candidate != null && candidate in minValid..maxValid) {
                return candidate
            }
        }
        return null
    }
}
