package io.github.kasuganobot.stream.platform.kuaishou

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.roundToLong

/**
 * SSR `window.__INITIAL_STATE__` balanced-brace lexer, double-encoded JSON unwrapper,
 * extensionless screenshot URL normalizer, and Chinese audience count parser for Kuaishou Live.
 */
object KuaishouInitialStateParser {

    val lenientJson: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private val IMAGE_EXTENSIONS = listOf(
        ".jpg",
        ".jpeg",
        ".png",
        ".webp",
        ".gif",
        ".avif"
    )

    private val VIEWER_NUMBER_REGEX = Regex("""(\d+(?:\.\d+)?)""")

    /**
     * Extracts `window.__INITIAL_STATE__` (or [marker]) from SSR HTML using a single-pass
     * balanced-brace lexer:
     * - Tracks quoted strings (`"..."`) and backslash escapes (`\"`, `\\`) so semicolons `;`
     *   or braces `{}` inside broadcast titles/bios never truncate parsing.
     * - Replaces bare JavaScript `undefined` literals with JSON `null` **ONLY outside quoted strings**
     *   with strict identifier-boundary checks (never corrupting `"https://m.gifshow.com/fw/live/undefined"`).
     */
    fun extractInitialStateJson(
        html: String,
        marker: String = "window.__INITIAL_STATE__"
    ): JsonObject? {
        if (html.isEmpty() || marker.isEmpty()) return null
        val markerIdx = html.indexOf(marker)
        if (markerIdx < 0) return null

        val afterMarker = markerIdx + marker.length
        val braceIdx = html.indexOf('{', afterMarker)
        if (braceIdx < 0) return null

        // Guard against jumping across </script> if marker had no object literal assigned
        val closeScriptIdx = html.indexOf("</script>", afterMarker, ignoreCase = true)
        if (closeScriptIdx in afterMarker until braceIdx) return null

        val n = html.length
        val sb = StringBuilder((n - braceIdx).coerceIn(256, 262_144))
        var depth = 0
        var inString = false
        var stringDelimiter = '"'
        var i = braceIdx

        while (i < n) {
            val ch = html[i]
            if (inString) {
                sb.append(ch)
                if (ch == '\\' && i + 1 < n) {
                    i++
                    sb.append(html[i])
                } else if (ch == stringDelimiter) {
                    inString = false
                }
                i++
                continue
            }

            when {
                ch == '"' -> {
                    inString = true
                    stringDelimiter = '"'
                    sb.append(ch)
                }

                ch == '{' -> {
                    depth++
                    sb.append(ch)
                }

                ch == '}' -> {
                    depth--
                    sb.append(ch)
                    if (depth == 0) {
                        val jsonString = sb.toString()
                        return runCatching {
                            lenientJson.parseToJsonElement(jsonString) as? JsonObject
                        }.getOrNull()
                    }
                    if (depth < 0) return null
                }

                ch == 'u' && i + 9 <= n && html.regionMatches(i, "undefined", 0, 9) -> {
                    val prevChar = if (i > braceIdx) html[i - 1] else ' '
                    val nextChar = if (i + 9 < n) html[i + 9] else ' '
                    if (!isJsIdentifierPart(prevChar) && !isJsIdentifierPart(nextChar)) {
                        sb.append("null")
                        i += 9
                        continue
                    } else {
                        sb.append(ch)
                    }
                }

                else -> {
                    sb.append(ch)
                }
            }
            i++
        }
        return null
    }

    /**
     * Unwraps string-encoded JSON payloads up to 3 nesting levels
     * (e.g. `"/wap/live/feed"` returning `"{\"result\":1,...}"`).
     */
    fun unwrapDoubleEncodedJson(
        rawText: String,
        json: Json = lenientJson
    ): JsonElement {
        val cleaned = rawText.trim().removePrefix("\uFEFF").trim()
        require(cleaned.isNotEmpty()) { "Empty JSON payload" }
        var element = json.parseToJsonElement(cleaned)
        repeat(3) {
            if (element is JsonPrimitive && element.isString) {
                val inner = element.content.trim()
                if (inner.isEmpty()) return@repeat
                element = json.parseToJsonElement(inner)
            } else {
                return element
            }
        }
        return element
    }

    /**
     * Normalizes Kuaishou cover, avatar, and emoji URLs:
     * - Upgrades `//...` -> `https://...` and `http://...` -> `https://...`
     * - Appends `.jpg` **ONLY** when the URL path's last segment lacks an image extension
     *   (`.jpg`, `.jpeg`, `.png`, `.webp`, `.gif`, `.avif`) AND the URL has no query (`?`) or fragment (`#`).
     */
    fun normalizeKuaishouImageUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""

        val httpsUrl = when {
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("http://", ignoreCase = true) -> "https://" + trimmed.substring(7)
            else -> trimmed
        }

        if (!httpsUrl.startsWith("https://", ignoreCase = true)) {
            return httpsUrl
        }

        if (httpsUrl.contains('?') || httpsUrl.contains('#')) {
            return httpsUrl
        }

        val schemeEnd = httpsUrl.indexOf("://")
        val authorityStart = if (schemeEnd >= 0) schemeEnd + 3 else 0
        val pathStart = httpsUrl.indexOf('/', authorityStart)
        if (pathStart < 0 || pathStart >= httpsUrl.length - 1) {
            return httpsUrl
        }

        val lastSlash = httpsUrl.lastIndexOf('/')
        val lastSegment = httpsUrl.substring(lastSlash + 1)
        if (lastSegment.isEmpty()) {
            return httpsUrl
        }

        val hasImageExt = IMAGE_EXTENSIONS.any { ext ->
            lastSegment.endsWith(ext, ignoreCase = true)
        }
        return if (hasImageExt) httpsUrl else "$httpsUrl.jpg"
    }

    /**
     * Parses Kuaishou numeric and Chinese viewer/fan count strings
     * (`"2456"`, `"2.5万"`, `"2.5w"`, `"1.2亿"`, `"1万+"`, `"999+"`) into a non-negative [Long].
     */
    fun parseViewerCount(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        val cleaned = raw.trim()
            .replace(",", "")
            .replace("，", "")
            .replace("+", "")
            .replace(" ", "")

        if (cleaned.isEmpty()) return 0L

        val multiplier = when {
            cleaned.contains('亿') -> 100_000_000.0
            cleaned.contains('万') || cleaned.contains('w', ignoreCase = true) -> 10_000.0
            cleaned.contains('千') || cleaned.contains('k', ignoreCase = true) -> 1_000.0
            else -> 1.0
        }

        if (multiplier == 1.0) {
            cleaned.toLongOrNull()?.let { return it.coerceAtLeast(0L) }
        }

        val match = VIEWER_NUMBER_REGEX.find(cleaned) ?: return 0L
        val numStr = match.groupValues[1]
        if (multiplier == 1.0 && !numStr.contains('.')) {
            return numStr.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        }
        val num = numStr.toDoubleOrNull() ?: return 0L
        if (!num.isFinite() || num <= 0.0) return 0L
        return (num * multiplier).roundToLong().coerceAtLeast(0L)
    }

    private fun isJsIdentifierPart(ch: Char): Boolean =
        ch.isLetterOrDigit() || ch == '_' || ch == '$'

    internal fun JsonObject.stringOrEmpty(key: String): String {
        val elem = this[key] ?: return ""
        if (elem is JsonNull) return ""
        return (elem as? JsonPrimitive)?.content ?: ""
    }

    internal fun JsonObject.intOrNull(key: String): Int? {
        val elem = this[key] ?: return null
        if (elem is JsonNull) return null
        return (elem as? JsonPrimitive)?.content?.trim()?.toIntOrNull()
    }

    internal fun JsonObject.longOrNull(key: String): Long? {
        val elem = this[key] ?: return null
        if (elem is JsonNull) return null
        return (elem as? JsonPrimitive)?.content?.trim()?.toLongOrNull()
    }

    internal fun JsonObject.boolOrFalse(key: String): Boolean {
        val elem = this[key] ?: return false
        if (elem is JsonNull) return false
        val raw = (elem as? JsonPrimitive)?.content?.trim().orEmpty()
        return raw.equals("true", ignoreCase = true) || raw == "1"
    }

    internal fun JsonObject.objectOrNull(key: String): JsonObject? =
        this[key] as? JsonObject

    internal fun JsonObject.arrayOrNull(key: String): JsonArray? =
        this[key] as? JsonArray
}
