package io.github.kasuganobot.stream.platform.kick

import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.RoomInputParser
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import java.util.Base64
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

internal object KickJson {
    const val DEFAULT_WEB_BASE_URL = "https://web.kick.com"
    const val DEFAULT_MAIN_BASE_URL = "https://kick.com"
    const val DEFAULT_SEARCH_BASE_URL = "https://search.kick.com"

    val parser: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private val htmlTagRegex = Regex("""<[^>]+>""")
    private val plainSlugRegex = Regex("""^[A-Za-z0-9_-]{1,64}$""")
    private val avatarKeys = arrayOf("profile_pic", "profile_picture", "profilePic", "profilepic")
    private val kickReservedSlugs = setOf(
        "categories", "category", "browse", "search", "video", "videos", "clip", "clips",
        "following", "leaderboards", "transactions", "dashboard", "settings", "auth", "login",
        "register", "signup", "terms-of-service", "privacy-policy", "dmca-policy",
        "community-guidelines", "help", "about", "api", "sanctum", "cdn-cgi", "popout", "embed"
    )

    fun parseElement(raw: String): JsonElement {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "Empty JSON response body from Kick" }
        return parser.parseToJsonElement(trimmed)
    }

    fun parseObject(raw: String): JsonObject {
        val element = parseElement(raw)
        return element as? JsonObject
            ?: throw IllegalStateException("Expected JSON object from Kick, got ${element::class.simpleName}")
    }

    fun parseObjectOrNull(raw: String): JsonObject? =
        runCatching { parseElement(raw) as? JsonObject }.getOrNull()

    fun cleanText(raw: String): String {
        if (raw.isEmpty()) return ""
        val noTags = if (raw.contains('<')) htmlTagRegex.replace(raw, "") else raw
        return NetworkClientFactory.htmlUnescape(noTags).trim()
    }

    fun firstNonBlank(vararg values: String?): String {
        for (v in values) {
            if (!v.isNullOrBlank()) return v.trim()
        }
        return ""
    }

    /**
     * Computes the unpadded Base64Url cursor `{"o": (page - 1) * limit}` used by
     * `GET https://web.kick.com/api/v1/livestreams?limit=24&sort=viewer_count_desc&after={cursor}`.
     */
    fun encodePopularCursor(page: Int, limit: Int = 24): String {
        val offset = ((page - 1).coerceAtLeast(0)) * limit
        val payload = """{"o":$offset}""".toByteArray(Charsets.UTF_8)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(payload)
    }

    /**
     * Normalizes pasted Kick URLs, `kick:slug` / `kick slug` shorthands, or raw channel names
     * into a lowercase Kick channel slug.
     */
    fun normalizeSlug(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""

        val parsedTarget = RoomInputParser.parseUrlOrPrefixed(trimmed)
        if (parsedTarget != null) {
            return if (parsedTarget.platform == Platform.KICK) {
                parsedTarget.roomId.trim().lowercase(Locale.ROOT)
            } else {
                ""
            }
        }

        if (trimmed.contains("kick.com", ignoreCase = true)) {
            var path = trimmed
            val hostIdx = path.indexOf("kick.com", ignoreCase = true)
            if (hostIdx >= 0) {
                path = path.substring(hostIdx + "kick.com".length)
            }
            val queryIdx = path.indexOfAny(charArrayOf('?', '#'))
            if (queryIdx >= 0) {
                path = path.substring(0, queryIdx)
            }
            path = path.trim('/')
                .removePrefix("api/v2/channels/")
                .removePrefix("api/v1/channels/")
                .removePrefix("popout/")
                .trim('/')
            val firstSegment = path.substringBefore('/').trim().lowercase(Locale.ROOT)
            if (firstSegment.isNotEmpty() && firstSegment !in kickReservedSlugs && plainSlugRegex.matches(firstSegment)) {
                return firstSegment
            }
            return ""
        }

        val lower = trimmed.lowercase(Locale.ROOT)
        if (lower in kickReservedSlugs) return ""
        return if (plainSlugRegex.matches(lower)) lower else ""
    }

    /**
     * Extracts streamer avatar URL supporting all 4 Kick field variants:
     * `profile_pic`, `profile_picture`, `profilePic`, and `profilepic` (including nested `user`).
     */
    fun extractAvatarUrl(vararg objects: JsonObject?): String {
        for (obj in objects) {
            if (obj == null) continue
            val direct = findFirstAvatarField(obj)
            if (direct.isNotEmpty()) return enforceHttpsIfRemote(direct)
            val nestedUser = obj.obj("user")
            if (nestedUser != null) {
                val fromUser = findFirstAvatarField(nestedUser)
                if (fromUser.isNotEmpty()) return enforceHttpsIfRemote(fromUser)
            }
        }
        return ""
    }

    private fun findFirstAvatarField(obj: JsonObject): String {
        for (key in avatarKeys) {
            val candidate = obj.str(key).trim()
            if (candidate.isNotEmpty() && !candidate.equals("null", ignoreCase = true)) {
                return candidate
            }
        }
        return ""
    }

    /**
     * Extracts thumbnail or banner image URL from either a string primitive or `{url/src/srcset/responsive}` object,
     * falling back to Kick's official live channel thumbnail endpoint when live and [channelId] is available.
     */
    fun extractThumbnailUrl(
        element: JsonElement?,
        channelId: String = "",
        isLive: Boolean = false,
        webBaseUrl: String = DEFAULT_WEB_BASE_URL
    ): String {
        val extracted = extractImageFromElement(element)
        if (extracted.isNotEmpty()) {
            return extracted
        }
        val cleanChannelId = channelId.trim()
        if (isLive && cleanChannelId.isNotEmpty() && cleanChannelId != "0") {
            return buildChannelLiveThumbnailUrl(cleanChannelId, webBaseUrl)
        }
        return ""
    }

    fun buildChannelLiveThumbnailUrl(
        channelId: String,
        webBaseUrl: String = DEFAULT_WEB_BASE_URL
    ): String = "${webBaseUrl.trimEnd('/')}/api/v1/channels/${channelId.trim()}/thumbnail.jpeg?height=720"

    fun extractImageFromElement(element: JsonElement?): String {
        if (element == null || element is JsonNull) return ""
        if (element is JsonPrimitive) {
            val raw = element.content.trim()
            return if (raw.isNotEmpty() && !raw.equals("null", ignoreCase = true)) {
                enforceHttpsIfRemote(raw)
            } else {
                ""
            }
        }
        val obj = element as? JsonObject ?: return ""
        val direct = firstNonBlank(obj.str("url"), obj.str("src"))
        if (direct.isNotEmpty() && !direct.equals("null", ignoreCase = true)) {
            return enforceHttpsIfRemote(direct)
        }
        val setCandidate = firstNonBlank(obj.str("srcset"), obj.str("responsive"))
        if (setCandidate.isNotEmpty()) {
            val firstUrl = setCandidate
                .substringBefore(',')
                .trim()
                .substringBefore(' ')
                .trim()
            if (firstUrl.isNotEmpty()) {
                return enforceHttpsIfRemote(firstUrl)
            }
        }
        return ""
    }

    fun enforceHttpsIfRemote(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.startsWith("//")) return "https:$trimmed"
        if (trimmed.startsWith("http://", ignoreCase = true)) {
            val afterScheme = trimmed.substring(7)
            val hostPart = afterScheme.substringBefore('/').substringBefore(':').lowercase(Locale.ROOT)
            val isLocalMock = hostPart == "localhost" ||
                hostPart == "127.0.0.1" ||
                hostPart == "[::1]" ||
                hostPart.endsWith(".test") ||
                hostPart.endsWith(".local")
            return if (isLocalMock) trimmed else "https://$afterScheme"
        }
        return trimmed
    }
}

internal fun JsonElement?.asObj(): JsonObject? = this as? JsonObject

internal fun JsonElement?.asArr(): JsonArray? = this as? JsonArray

internal fun JsonElement?.asStr(default: String = ""): String {
    if (this == null || this is JsonNull) return default
    val prim = this as? JsonPrimitive ?: return default
    val content = prim.content
    return if (!prim.isString && content == "null") default else content
}

internal fun JsonElement?.asLong(default: Long = 0L): Long {
    if (this == null || this is JsonNull) return default
    val prim = this as? JsonPrimitive ?: return default
    prim.longOrNull?.let { return it }
    prim.doubleOrNull?.let { return it.toLong() }
    val cleaned = prim.content.trim().replace(",", "")
    if (cleaned.isEmpty()) return default
    return cleaned.toLongOrNull() ?: cleaned.toDoubleOrNull()?.toLong() ?: default
}

internal fun JsonElement?.asInt(default: Int = 0): Int = asLong(default.toLong()).toInt()

internal fun JsonElement?.asBool(default: Boolean = false): Boolean {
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

internal fun JsonObject.obj(key: String): JsonObject? = this[key].asObj()

internal fun JsonObject.arr(key: String): JsonArray? = this[key].asArr()

internal fun JsonObject.str(key: String, default: String = ""): String = this[key].asStr(default)

internal fun JsonObject.long(key: String, default: Long = 0L): Long = this[key].asLong(default)

internal fun JsonObject.int(key: String, default: Int = 0): Int = this[key].asInt(default)

internal fun JsonObject.bool(key: String, default: Boolean = false): Boolean = this[key].asBool(default)
