package io.github.kasuganobot.stream.platform.bilibili

import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

internal object BilibiliJson {
    val parser: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private val htmlTagRegex = Regex("""<[^>]+>""")

    fun parseObject(raw: String): JsonObject {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "Empty JSON response body from Bilibili" }
        val element = parser.parseToJsonElement(trimmed)
        return element as? JsonObject
            ?: throw IllegalStateException("Expected JSON object from Bilibili, got ${element::class.simpleName}")
    }

    fun cleanText(raw: String): String {
        if (raw.isEmpty()) return ""
        val noTags = if (raw.contains('<')) htmlTagRegex.replace(raw, "") else raw
        return NetworkClientFactory.htmlUnescape(noTags).trim()
    }

    fun normalizeRoomId(raw: String): String {
        var text = raw.trim()
        if (text.isEmpty()) return ""
        val schemeIdx = text.indexOf("//")
        if (schemeIdx >= 0) {
            text = text.substring(schemeIdx + 2)
        }
        val queryIdx = text.indexOfAny(charArrayOf('?', '#'))
        if (queryIdx >= 0) {
            text = text.substring(0, queryIdx)
        }
        text = text.trimEnd('/')
        val slashIdx = text.lastIndexOf('/')
        if (slashIdx >= 0) {
            text = text.substring(slashIdx + 1)
        }
        val sb = StringBuilder()
        for (ch in text) {
            if (ch in '0'..'9') {
                sb.append(ch)
            } else if (sb.isNotEmpty()) {
                break
            }
        }
        return sb.toString()
    }

    fun parseViewerCount(raw: String): Long {
        var s = raw.trim().removeSuffix("+")
        if (s.isEmpty()) return 0L

        var multiplier = 1.0
        when {
            s.endsWith("亿") -> {
                multiplier = 100_000_000.0
                s = s.removeSuffix("亿")
            }
            s.endsWith("万") -> {
                multiplier = 10_000.0
                s = s.removeSuffix("万")
            }
            s.endsWith("w", ignoreCase = true) -> {
                multiplier = 10_000.0
                s = s.dropLast(1)
            }
        }

        val cleaned = s
            .replace(",", "")
            .replace("人", "")
            .replace("次", "")
            .replace("观看", "")
            .replace("人气", "")
            .trim()
        val value = cleaned.toDoubleOrNull() ?: return 0L
        return (value * multiplier).toLong().coerceAtLeast(0L)
    }

    fun firstNonBlank(vararg values: String?): String {
        for (v in values) {
            if (!v.isNullOrBlank()) return v.trim()
        }
        return ""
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
}

internal fun JsonElement?.asObj(): JsonObject? = this as? JsonObject

internal fun JsonElement?.asArr(): JsonArray? = this as? JsonArray

internal fun JsonElement?.asStr(default: String = ""): String {
    if (this == null || this is JsonNull) return default
    val prim = this as? JsonPrimitive ?: return default
    return prim.content
}

internal fun JsonElement?.asLong(default: Long = 0L): Long {
    if (this == null || this is JsonNull) return default
    val prim = this as? JsonPrimitive ?: return default
    prim.longOrNull?.let { return it }
    prim.doubleOrNull?.let { return it.toLong() }
    val content = prim.content.trim()
    if (content.isEmpty()) return default
    return content.toLongOrNull() ?: BilibiliJson.parseViewerCount(content)
}

internal fun JsonElement?.asInt(default: Int = 0): Int = asLong(default.toLong()).toInt()

internal fun JsonElement?.asBool(default: Boolean = false): Boolean {
    if (this == null || this is JsonNull) return default
    val prim = this as? JsonPrimitive ?: return default
    prim.booleanOrNull?.let { return it }
    prim.longOrNull?.let { return it != 0L }
    return when (prim.content.trim().lowercase()) {
        "true", "1", "yes" -> true
        "false", "0", "no" -> false
        else -> default
    }
}

internal fun JsonObject.obj(key: String): JsonObject? = this[key].asObj()

internal fun JsonObject.arr(key: String): JsonArray? = this[key].asArr()

internal fun JsonObject.str(key: String, default: String = ""): String = this[key].asStr(default)

internal fun JsonObject.long(key: String, default: Long = 0L): Long = this[key].asLong(default)

internal fun JsonObject.int(key: String, default: Int = 0): Int = this[key].asInt(default)

internal fun JsonObject.bool(key: String, default: Boolean = false): Boolean = this[key].asBool(default)
