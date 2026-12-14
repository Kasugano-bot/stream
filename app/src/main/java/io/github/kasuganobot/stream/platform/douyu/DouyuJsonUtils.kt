package io.github.kasuganobot.stream.platform.douyu

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

internal fun JsonElement?.asObjectOrNull(): JsonObject? = this as? JsonObject

internal fun JsonElement?.asArrayOrNull(): JsonArray? = this as? JsonArray

internal fun JsonElement?.asStringOrNull(): String? {
    val prim = this as? JsonPrimitive ?: return null
    if (prim is JsonNull) return null
    return prim.content
}

internal fun JsonObject.stringField(key: String): String =
    this[key].asStringOrNull().orEmpty()

internal fun JsonObject.intField(key: String): Int? {
    val prim = this[key] as? JsonPrimitive ?: return null
    if (prim is JsonNull) return null
    return prim.intOrNull ?: prim.content.trim().toIntOrNull()
        ?: prim.doubleOrNull?.toInt()
}

internal fun JsonObject.longField(key: String): Long? {
    val prim = this[key] as? JsonPrimitive ?: return null
    if (prim is JsonNull) return null
    return prim.longOrNull ?: prim.content.trim().toLongOrNull()
        ?: prim.doubleOrNull?.toLong()
}

internal fun JsonObject.objectField(key: String): JsonObject? =
    this[key] as? JsonObject

internal fun JsonObject.arrayField(key: String): JsonArray? =
    this[key] as? JsonArray
