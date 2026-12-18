package io.github.kasuganobot.stream.platform.bilibili

import io.github.kasuganobot.stream.core.json.FlexJson
import io.github.kasuganobot.stream.core.json.flexArr
import io.github.kasuganobot.stream.core.json.flexBool
import io.github.kasuganobot.stream.core.json.flexInt
import io.github.kasuganobot.stream.core.json.flexLong
import io.github.kasuganobot.stream.core.json.flexObj
import io.github.kasuganobot.stream.core.json.flexStr
import io.github.kasuganobot.stream.core.text.LiveTextUtils
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

internal object BilibiliJson {
    val parser: Json get() = FlexJson.parser

    fun parseObject(raw: String): JsonObject = FlexJson.parseObject(raw, "Bilibili")

    fun cleanText(raw: String): String = LiveTextUtils.stripHtmlAndUnescape(raw)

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

    fun parseViewerCount(raw: String): Long = LiveTextUtils.parseChineseViewerCount(raw)

    fun firstNonBlank(vararg values: String?): String = LiveTextUtils.firstNonBlank(*values)

    fun enforceHttps(raw: String): String = LiveTextUtils.enforceHttps(raw)
}

internal fun JsonElement?.asObj(): JsonObject? = flexObj()

internal fun JsonElement?.asArr(): JsonArray? = flexArr()

internal fun JsonElement?.asStr(default: String = ""): String = flexStr(default)

internal fun JsonElement?.asLong(default: Long = 0L): Long = flexLong(default)

internal fun JsonElement?.asInt(default: Int = 0): Int = flexInt(default)

internal fun JsonElement?.asBool(default: Boolean = false): Boolean = flexBool(default)

internal fun JsonObject.obj(key: String): JsonObject? = flexObj(key)

internal fun JsonObject.arr(key: String): JsonArray? = flexArr(key)

internal fun JsonObject.str(key: String, default: String = ""): String = flexStr(key, default)

internal fun JsonObject.long(key: String, default: Long = 0L): Long = flexLong(key, default)

internal fun JsonObject.int(key: String, default: Int = 0): Int = flexInt(key, default)

internal fun JsonObject.bool(key: String, default: Boolean = false): Boolean = flexBool(key, default)
