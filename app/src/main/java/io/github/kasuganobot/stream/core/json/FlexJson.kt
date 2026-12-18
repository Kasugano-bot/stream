package io.github.kasuganobot.stream.core.json

import io.github.kasuganobot.stream.core.text.LiveTextUtils
import java.math.BigDecimal
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Shared lenient [Json] instance and allocation-frugal [JsonElement] / [JsonObject] accessors
 * used across all platform extractors, eliminating per-platform JSON helper duplication.
 */
object FlexJson {
    val parser: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    fun parseObject(raw: String, sourceLabel: String = "API"): JsonObject {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "Empty JSON response body from $sourceLabel" }
        val element = parser.parseToJsonElement(trimmed)
        return element as? JsonObject
            ?: throw IllegalStateException("Expected JSON object from $sourceLabel, got ${element::class.simpleName}")
    }

    fun parseObjectOrNull(raw: String): JsonObject? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return runCatching { parser.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
    }

    /**
     * Quote-aware balanced `{...}` or `[...]` block extractor for SSR HTML/JS script payloads.
     */
    fun extractBalancedBlock(
        source: String,
        startIndex: Int,
        openChar: Char = '{',
        closeChar: Char = '}'
    ): String? {
        if (startIndex !in source.indices) return null
        val firstIdx = source.indexOf(openChar, startIndex)
        if (firstIdx < 0) return null

        var depth = 0
        var inString = false
        var quoteChar = '"'
        var escaped = false

        for (i in firstIdx until source.length) {
            val ch = source[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == quoteChar) {
                    inString = false
                }
                continue
            }
            when (ch) {
                '"', '\'' -> {
                    inString = true
                    quoteChar = ch
                }
                openChar -> depth++
                closeChar -> {
                    depth--
                    if (depth == 0) {
                        return source.substring(firstIdx, i + 1)
                    }
                }
            }
        }
        return null
    }
}

fun JsonElement?.flexObj(): JsonObject? = this as? JsonObject

fun JsonElement?.flexArr(): JsonArray? = this as? JsonArray

fun JsonElement?.flexStr(default: String = ""): String {
    if (this == null || this is JsonNull) return default
    val prim = this as? JsonPrimitive ?: return default
    return prim.content
}

fun JsonElement?.flexLong(default: Long = 0L): Long {
    if (this == null || this is JsonNull) return default
    if (this is JsonObject) {
        this["value"]?.let { return it.flexLong(default) }
        return default
    }
    val prim = this as? JsonPrimitive ?: return default
    prim.longOrNull?.let { return it }
    val content = prim.content.trim()
    if (content.isEmpty()) return default
    content.toLongOrNull()?.let { return it }
    if (content.contains('e', ignoreCase = true) || content.contains('.')) {
        runCatching { BigDecimal(content).toLong() }.getOrNull()?.let { return it }
    }
    prim.doubleOrNull?.let { return it.toLong() }
    val parsedViewer = LiveTextUtils.parseChineseViewerCount(content)
    return if (parsedViewer > 0L || content == "0") parsedViewer else default
}

fun JsonElement?.flexInt(default: Int = 0): Int = flexLong(default.toLong()).toInt()

fun JsonElement?.flexBool(default: Boolean = false): Boolean {
    if (this == null || this is JsonNull) return default
    val prim = this as? JsonPrimitive ?: return default
    prim.booleanOrNull?.let { return it }
    prim.longOrNull?.let { return it != 0L }
    return when (prim.content.trim().lowercase(Locale.ROOT)) {
        "true", "1", "yes" -> true
        "false", "0", "no" -> false
        else -> default
    }
}

fun JsonObject.flexObj(key: String): JsonObject? = this[key].flexObj()

fun JsonObject.flexArr(key: String): JsonArray? = this[key].flexArr()

fun JsonObject.flexStr(key: String, default: String = ""): String = this[key].flexStr(default)

fun JsonObject.flexLong(key: String, default: Long = 0L): Long = this[key].flexLong(default)

fun JsonObject.flexInt(key: String, default: Int = 0): Int = this[key].flexInt(default)

fun JsonObject.flexBool(key: String, default: Boolean = false): Boolean = this[key].flexBool(default)
