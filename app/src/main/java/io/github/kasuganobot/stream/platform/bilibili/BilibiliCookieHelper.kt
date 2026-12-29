package io.github.kasuganobot.stream.platform.bilibili

import io.github.kasuganobot.stream.core.text.urlBase64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URLDecoder
import java.util.Locale

object BilibiliCookieHelper {
    const val KEY_AC_TIME_VALUE = "ac_time_value"
    const val KEY_BILI_TICKET = "bili_ticket"
    const val KEY_BILI_TICKET_EXPIRES = "bili_ticket_expires"

    private const val MIN_VALID_EPOCH_SEC = 1_600_000_000L
    private const val MAX_VALID_EPOCH_SEC = 4_102_444_800L

    private val canonicalKeyOrder = listOf(
        "SESSDATA",
        "bili_jct",
        "DedeUserID",
        "DedeUserID__ckMd5",
        "sid",
        "buvid3",
        "buvid4",
        KEY_BILI_TICKET,
        KEY_BILI_TICKET_EXPIRES,
        KEY_AC_TIME_VALUE
    )

    private val qrAllowedUrlKeys = setOf(
        "SESSDATA",
        "bili_jct",
        "DedeUserID",
        "DedeUserID__ckMd5",
        "sid"
    )

    private val setCookieAttributeNames = setOf(
        "path",
        "domain",
        "expires",
        "max-age",
        "secure",
        "httponly",
        "samesite",
        "priority",
        "partitioned",
        "version",
        "comment"
    )

    /**
     * Synthetic persistence-only keys that MUST NEVER be leaked in outbound HTTP `Cookie:` headers.
     * In a real browser, `ac_time_value` lives in `localStorage` and is only sent as the POST form
     * parameter `refresh_token` to `cookie/refresh` and `confirm/refresh`.
     */
    private val internalPersistenceOnlyKeysLower = setOf(
        KEY_AC_TIME_VALUE.lowercase(Locale.ROOT),
        KEY_BILI_TICKET_EXPIRES.lowercase(Locale.ROOT),
        "refresh_token"
    )

    private val jsonKnownCookieKeys = listOf(
        "SESSDATA",
        "bili_jct",
        "DedeUserID",
        "DedeUserID__ckMd5",
        "sid",
        "buvid3",
        "buvid4",
        KEY_BILI_TICKET,
        KEY_BILI_TICKET_EXPIRES,
        KEY_AC_TIME_VALUE
    )

    private val validCookieNameRegex = Regex("""^[A-Za-z0-9_.-]+$""")
    private val jsonRefreshTokenRegex =
        Regex(""""(?:refresh_token|ac_time_value)"\s*:\s*"([^"\r\n;]+)"""")

    fun isInternalPersistenceKey(key: String): Boolean =
        key.trim().lowercase(Locale.ROOT) in internalPersistenceOnlyKeysLower

    fun parseCookieMap(rawCookie: String): LinkedHashMap<String, String> {
        val map = LinkedHashMap<String, String>()
        val trimmedInput = rawCookie.trim()
        if (trimmedInput.isEmpty()) return map

        // 1. Support pure JSON object or Cookie-Editor JSON array inputs
        if ((trimmedInput.startsWith("{") && trimmedInput.endsWith("}")) ||
            (trimmedInput.startsWith("[") && trimmedInput.endsWith("]"))
        ) {
            if (tryPopulateFromJson(trimmedInput, map) && map.isNotEmpty()) {
                return map
            }
        }

        // 2. Standard semicolon / multi-line `Cookie:` header parsing
        val normalized = trimmedInput
            .replace("\r", ";")
            .replace("\n", ";")
            .trim()
            .removePrefix("Cookie:")
            .removePrefix("cookie:")
            .trim()

        for (segment in normalized.split(';')) {
            val trimmed = segment.trim()
            if (trimmed.isEmpty()) continue
            val eqIdx = trimmed.indexOf('=')
            if (eqIdx <= 0) continue
            val rawKey = trimmed.substring(0, eqIdx).trim()
            if (rawKey.isEmpty() || !validCookieNameRegex.matches(rawKey)) continue
            if (rawKey.lowercase(Locale.ROOT) in setCookieAttributeNames) continue

            val rawValue = trimmed.substring(eqIdx + 1).trim()
            if (rawValue.isEmpty()) continue

            when {
                rawKey.equals("refresh_token", ignoreCase = true) ||
                    rawKey.equals(KEY_AC_TIME_VALUE, ignoreCase = true) -> {
                    val cleanedToken = rawValue.removeSurrounding("\"").trim()
                    if (cleanedToken.isNotEmpty() &&
                        (rawKey.equals(KEY_AC_TIME_VALUE, ignoreCase = true) || map[KEY_AC_TIME_VALUE].isNullOrBlank())
                    ) {
                        map[KEY_AC_TIME_VALUE] = cleanedToken
                    }
                }
                else -> {
                    map[rawKey] = rawValue
                }
            }
        }

        // 3. Extract embedded JSON `"refresh_token":"..."` or `"ac_time_value":"..."` snippets if pasted alongside cookies
        if (map[KEY_AC_TIME_VALUE].isNullOrBlank() && trimmedInput.contains('"')) {
            val tokenMatch = jsonRefreshTokenRegex.find(trimmedInput)
                ?.groupValues
                ?.getOrNull(1)
                ?.trim()
                .orEmpty()
            if (tokenMatch.isNotEmpty()) {
                map[KEY_AC_TIME_VALUE] = tokenMatch
            }
        }

        return map
    }

    private fun tryPopulateFromJson(rawJson: String, target: MutableMap<String, String>): Boolean {
        return try {
            val element = BilibiliJson.parser.parseToJsonElement(rawJson)
            when (element) {
                is JsonObject -> {
                    populateFromJsonObject(element, target)
                    element.obj("data")?.let { populateFromJsonObject(it, target) }
                    element.obj("cookies")?.let { populateFromJsonObject(it, target) }
                    element.arr("cookies")?.let { populateFromCookieJsonArray(it, target) }
                    true
                }
                is JsonArray -> {
                    populateFromCookieJsonArray(element, target)
                    true
                }
                else -> false
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun populateFromJsonObject(obj: JsonObject, target: MutableMap<String, String>) {
        for (key in jsonKnownCookieKeys) {
            val v = obj.str(key).trim()
            if (v.isNotEmpty()) {
                target[key] = v
            }
        }
        val refreshToken = obj.str("refresh_token").trim()
        if (refreshToken.isNotEmpty() && target[KEY_AC_TIME_VALUE].isNullOrBlank()) {
            target[KEY_AC_TIME_VALUE] = refreshToken
        }
    }

    private fun populateFromCookieJsonArray(arr: JsonArray, target: MutableMap<String, String>) {
        for (el in arr) {
            val item = el as? JsonObject ?: continue
            val name = BilibiliJson.firstNonBlank(item.str("name"), item.str("key"))
            val value = item.str("value").trim()
            if (name.isEmpty() || value.isEmpty() || !validCookieNameRegex.matches(name)) continue
            if (name.equals("refresh_token", ignoreCase = true) ||
                name.equals(KEY_AC_TIME_VALUE, ignoreCase = true)
            ) {
                target[KEY_AC_TIME_VALUE] = value.removeSurrounding("\"").trim()
            } else if (name.lowercase(Locale.ROOT) !in setCookieAttributeNames) {
                target[name] = value
            }
        }
    }

    fun extractCookieValue(rawCookie: String, name: String): String? =
        parseCookieMap(rawCookie)[name]

    fun extractDedeUserId(rawCookie: String): Long =
        extractCookieValue(rawCookie, "DedeUserID")?.toLongOrNull()?.takeIf { it > 0L } ?: 0L

    fun hasLoginSession(rawCookie: String): Boolean {
        val map = parseCookieMap(rawCookie)
        return !map["SESSDATA"].isNullOrBlank()
    }

    /**
     * Parses the embedded Unix expiration timestamp (in seconds) from Bilibili's `SESSDATA` cookie.
     *
     * URL-decoded `SESSDATA` follows `<hex>,<expiresEpochSec>,<rand>` (e.g. `6f4e...%2C1781234567%2C9a8b...`).
     * Validates that the parsed timestamp falls within `1_600_000_000L..4_102_444_800L`.
     */
    fun parseSessdataExpiryEpochSec(rawCookie: String): Long? =
        parseSessdataExpiryFromValue(extractCookieValue(rawCookie, "SESSDATA"))

    fun parseSessdataExpiryEpochSec(cookies: Map<String, String>): Long? =
        parseSessdataExpiryFromValue(cookies["SESSDATA"])

    private fun parseSessdataExpiryFromValue(rawSessdata: String?): Long? {
        val trimmed = rawSessdata?.trim()?.removeSurrounding("\"")?.trim().orEmpty()
        if (trimmed.isEmpty()) return null

        var decoded = trimmed
        for (pass in 0..1) {
            if (decoded.contains(',')) break
            val next = try {
                URLDecoder.decode(decoded, Charsets.UTF_8.name())
            } catch (_: Exception) {
                decoded
                    .replace("%2C", ",", ignoreCase = true)
                    .replace("%2A", "*", ignoreCase = true)
            }
            if (next == decoded) break
            decoded = next
        }

        val parts = decoded.removeSurrounding("\"").split(',')
        if (parts.size < 2 || parts[0].isBlank()) return null
        val epochSec = parts[1].trim().toLongOrNull() ?: return null
        return epochSec.takeIf { it in MIN_VALID_EPOCH_SEC..MAX_VALID_EPOCH_SEC }
    }

    /**
     * Resolves the expiration Unix timestamp (in seconds) of `bili_ticket` from the synthetic
     * `bili_ticket_expires` key, falling back to decoding the JWT `exp` claim if a raw `bili_ticket`
     * was pasted manually without `bili_ticket_expires`.
     */
    fun parseBiliTicketExpiryEpochSec(cookies: Map<String, String>): Long? {
        cookies[KEY_BILI_TICKET_EXPIRES]?.trim()?.toLongOrNull()
            ?.takeIf { it in MIN_VALID_EPOCH_SEC..MAX_VALID_EPOCH_SEC }
            ?.let { return it }

        val ticket = cookies[KEY_BILI_TICKET]?.trim().orEmpty()
        val jwtParts = ticket.split('.')
        if (jwtParts.size == 3) {
            try {
                var payload = jwtParts[1].trim()
                val pad = (4 - (payload.length % 4)) % 4
                if (pad > 0) {
                    payload += "=".repeat(pad)
                }
                val jsonBytes = urlBase64.decode(payload)
                val obj = BilibiliJson.parseObject(String(jsonBytes, Charsets.UTF_8))
                val exp = obj.long("exp", 0L)
                if (exp in MIN_VALID_EPOCH_SEC..MAX_VALID_EPOCH_SEC) {
                    return exp
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    /**
     * Builds an outbound HTTP `Cookie:` header, merging `buvid3`/`buvid4` and strictly stripping
     * internal persistence-only keys (`ac_time_value`, `bili_ticket_expires`).
     */
    fun mergeCookieHeader(
        authCookie: String,
        buvid3: String,
        buvid4: String,
        overrideBuvid3: String? = null
    ): String {
        val merged = parseCookieMap(authCookie)
        if (!overrideBuvid3.isNullOrBlank()) {
            merged["buvid3"] = overrideBuvid3
        } else if (merged["buvid3"].isNullOrBlank()) {
            merged["buvid3"] = buvid3.ifBlank { "i" }
        }
        if (merged["buvid4"].isNullOrBlank() && buvid4.isNotBlank()) {
            merged["buvid4"] = buvid4
        }
        return formatOutboundCookieMap(merged)
    }

    /**
     * Sanitizes a raw cookie string for outbound HTTP/WebSocket `Cookie:` headers by removing
     * synthetic persistence keys (`ac_time_value` and `bili_ticket_expires`).
     */
    fun sanitizeOutboundCookieHeader(rawCookie: String): String {
        if (rawCookie.isBlank()) return ""
        return formatOutboundCookieMap(parseCookieMap(rawCookie))
    }

    /**
     * Extracts login cookies from Bilibili Web QR poll `Set-Cookie` headers, callback URL query params,
     * and the JSON `data.refresh_token` (`ac_time_value`) for persisted storage.
     */
    fun extractQrLoginCookie(
        setCookieHeaders: List<String>,
        callbackUrl: String = "",
        existingBuvid3: String = "",
        existingBuvid4: String = "",
        refreshToken: String = ""
    ): String {
        val collected = LinkedHashMap<String, String>()

        for (header in setCookieHeaders) {
            val parts = header.split(';')
            if (parts.isEmpty()) continue
            val firstPair = parts[0].trim()
            val eqIdx = firstPair.indexOf('=')
            if (eqIdx <= 0) continue
            val name = firstPair.substring(0, eqIdx).trim()
            val value = firstPair.substring(eqIdx + 1).trim()
            if (name.isEmpty() || value.isEmpty() || value.equals("deleted", ignoreCase = true)) continue

            val domainAttr = parts.drop(1)
                .map { it.trim() }
                .firstOrNull { it.startsWith(" domain=", ignoreCase = true) || it.startsWith("domain=", ignoreCase = true) }
                ?.substringAfter('=')
                ?.trim()
            if (!domainAttr.isNullOrBlank() && !domainAttr.contains("bilibili.com", ignoreCase = true)) {
                continue
            }
            collected[name] = value
        }

        if (callbackUrl.isNotBlank()) {
            val httpUrl = callbackUrl.toHttpUrlOrNull()
            if (httpUrl != null) {
                for (name in httpUrl.queryParameterNames) {
                    if (name in qrAllowedUrlKeys && collected[name].isNullOrBlank()) {
                        val value = httpUrl.queryParameter(name)?.trim().orEmpty()
                        if (value.isNotEmpty()) {
                            collected[name] = value
                        }
                    }
                }
            }
        }

        if (collected["SESSDATA"].isNullOrBlank()) {
            return ""
        }

        if (collected["buvid3"].isNullOrBlank() && existingBuvid3.isNotBlank()) {
            collected["buvid3"] = existingBuvid3
        }
        if (collected["buvid4"].isNullOrBlank() && existingBuvid4.isNotBlank()) {
            collected["buvid4"] = existingBuvid4
        }
        val cleanRefreshToken = refreshToken.trim()
        if (cleanRefreshToken.isNotEmpty()) {
            collected[KEY_AC_TIME_VALUE] = cleanRefreshToken
        }

        return formatCookieMap(collected)
    }

    /**
     * Formats [cookies] for persisted storage (including `ac_time_value` and `bili_ticket_expires`).
     */
    fun formatCookieMap(cookies: Map<String, String>): String =
        formatCookieMapInternal(cookies, includeInternalKeys = true)

    /**
     * Formats [cookies] for outbound HTTP `Cookie:` headers, strictly excluding
     * `ac_time_value` and `bili_ticket_expires`.
     */
    fun formatOutboundCookieMap(cookies: Map<String, String>): String =
        formatCookieMapInternal(cookies, includeInternalKeys = false)

    private fun formatCookieMapInternal(
        cookies: Map<String, String>,
        includeInternalKeys: Boolean
    ): String {
        if (cookies.isEmpty()) return ""
        val parts = ArrayList<String>(cookies.size)
        val seen = HashSet<String>(cookies.size)

        for (key in canonicalKeyOrder) {
            if (!includeInternalKeys && isInternalPersistenceKey(key)) continue
            val v = cookies[key]
            if (!v.isNullOrBlank()) {
                parts.add("$key=$v")
                seen.add(key)
            }
        }

        val remainingKeys = cookies.keys
            .filter { it !in seen && (includeInternalKeys || !isInternalPersistenceKey(it)) }
            .sorted()
        for (key in remainingKeys) {
            val v = cookies[key]
            if (!v.isNullOrBlank()) {
                parts.add("$key=$v")
            }
        }

        return parts.joinToString("; ")
    }
}
