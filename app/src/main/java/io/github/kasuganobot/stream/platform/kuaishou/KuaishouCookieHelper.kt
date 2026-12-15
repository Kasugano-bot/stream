package io.github.kasuganobot.stream.platform.kuaishou

import okhttp3.Headers
import okhttp3.Response
import java.net.URLDecoder
import java.security.SecureRandom

/**
 * Unified browser identity constants, cookie sanitization/merging, authentication checks,
 * and synthetic device ID (`did=web_<32hex>`) helpers shared across Kuaishou Live components.
 */
object KuaishouCookieHelper {
    const val KUAISHOU_DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Safari/537.36"

    const val KUAISHOU_MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 17; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Mobile Safari/537.36"

    const val KUAISHOU_SEC_CH_UA =
        "\"Chromium\";v=\"136\", \"Google Chrome\";v=\"136\", \"Not.A/Brand\";v=\"99\""
    const val KUAISHOU_SEC_CH_UA_MOBILE = "?0"
    const val KUAISHOU_SEC_CH_UA_PLATFORM = "\"Windows\""
    const val ACCEPT_LANGUAGE_ZH = "zh-CN,zh;q=0.9,en;q=0.8"

    const val KUAISHOU_LIVE_ORIGIN = "https://live.kuaishou.com"
    const val KUAISHOU_LIVE_REFERER = "https://live.kuaishou.com/"

    private val AUTH_TOKEN_KEYS = listOf(
        "kuaishou.live.web_st",
        "passToken"
    )

    private val USER_ID_KEYS = listOf(
        "userId",
        "bUserId",
        "kuaishou.live.web_uid",
        "uid"
    )

    private val NICKNAME_KEYS = listOf(
        "userName",
        "nickName",
        "nickname",
        "kwaiId"
    )

    private val secureRandom = SecureRandom()

    /**
     * Strips CR/LF control characters and normalizes semicolon-delimited cookie pairs.
     */
    fun sanitizeCookieHeader(rawCookie: String?): String {
        if (rawCookie.isNullOrBlank()) return ""
        val parsed = parseCookieMap(rawCookie)
        if (parsed.isEmpty()) return ""
        return formatCookieMap(parsed)
    }

    /**
     * Parses semicolon-separated `k=v` cookie pairs into an insertion-ordered map,
     * stripping CR/LF and skipping malformed or deleted entries.
     */
    fun parseCookieMap(rawCookie: String?): LinkedHashMap<String, String> {
        val map = LinkedHashMap<String, String>()
        if (rawCookie.isNullOrBlank()) return map
        val cleaned = rawCookie.replace('\r', ';').replace('\n', ';')
        for (segment in cleaned.split(';')) {
            val trimmed = segment.trim()
            if (trimmed.isEmpty()) continue
            val eqIdx = trimmed.indexOf('=')
            if (eqIdx <= 0) continue
            val key = trimmed.substring(0, eqIdx).trim()
            val value = trimmed.substring(eqIdx + 1).trim()
            if (key.isEmpty() || value.isEmpty() || value.equals("deleted", ignoreCase = true)) {
                continue
            }
            if (isValidHeaderToken(key) && isValidCookieValue(value)) {
                map[key] = value
            }
        }
        return map
    }

    fun formatCookieMap(cookies: Map<String, String>): String =
        cookies.entries
            .filter {
                it.key.isNotBlank() &&
                    it.value.isNotBlank() &&
                    isValidHeaderToken(it.key) &&
                    isValidCookieValue(it.value)
            }
            .joinToString("; ") { "${it.key}=${it.value}" }

    /**
     * Merges multiple raw cookie strings in order (later entries override earlier ones)
     * into a single sanitized `Cookie` header string.
     */
    fun mergeCookies(vararg rawCookies: String?): String {
        val merged = LinkedHashMap<String, String>()
        for (raw in rawCookies) {
            if (raw.isNullOrBlank()) continue
            merged.putAll(parseCookieMap(raw))
        }
        return formatCookieMap(merged)
    }

    fun getCookieValue(rawCookie: String?, targetName: String): String? {
        if (rawCookie.isNullOrBlank() || targetName.isBlank()) return null
        val map = parseCookieMap(rawCookie)
        map[targetName]?.let { return it }
        return map.entries.firstOrNull { it.key.equals(targetName, ignoreCase = true) }?.value
    }

    /**
     * Checks whether [rawCookie] carries an authenticated Kuaishou web session token
     * (`kuaishou.live.web_st` or master SSO `passToken`).
     */
    fun hasAuthenticatedToken(rawCookie: String?): Boolean {
        if (rawCookie.isNullOrBlank()) return false
        val map = parseCookieMap(rawCookie)
        if (map.isEmpty()) return false
        return AUTH_TOKEN_KEYS.any { authKey ->
            map.entries.any { (k, v) ->
                val cleaned = v.trim().trim('"').trim()
                k.equals(authKey, ignoreCase = true) &&
                    cleaned.isNotEmpty() &&
                    !cleaned.equals("deleted", ignoreCase = true) &&
                    !cleaned.equals("null", ignoreCase = true)
            }
        }
    }

    /**
     * Extracts the logged-in Kuaishou numeric/string `userId` from [rawCookie], or `""` when absent.
     */
    fun extractUserId(rawCookie: String?): String {
        if (rawCookie.isNullOrBlank()) return ""
        val map = parseCookieMap(rawCookie)
        for (uidKey in USER_ID_KEYS) {
            val value = map.entries
                .firstOrNull { it.key.equals(uidKey, ignoreCase = true) }
                ?.value
                ?.trim()
                .orEmpty()
            if (value.isNotEmpty() && value != "0" && !value.equals("null", ignoreCase = true)) {
                return value
            }
        }
        return ""
    }

    /**
     * Extracts a human-readable user summary (decoded nickname or `UID: <userId>`) from [rawCookie].
     */
    fun extractUserSummary(rawCookie: String?): String {
        if (rawCookie.isNullOrBlank()) return ""
        for (nickKey in NICKNAME_KEYS) {
            val rawNick = getCookieValue(rawCookie, nickKey)
            if (!rawNick.isNullOrBlank()) {
                val decoded = runCatching {
                    URLDecoder.decode(rawNick.replace("+", "%2B"), Charsets.UTF_8.name()).trim()
                }.getOrDefault(rawNick.trim())
                if (decoded.isNotEmpty()) return decoded
            }
        }
        val uid = extractUserId(rawCookie)
        if (uid.isNotEmpty()) return "UID: $uid"
        return if (hasAuthenticatedToken(rawCookie)) "快手已登录用户" else ""
    }

    /**
     * Generates a Kuaishou web device ID in official `"web_" + <32 lowercase hex chars>` format.
     */
    fun generateSyntheticDid(): String = "web_${generateRandomHex(32)}"

    /**
     * Generates a synthetic `(did, didv)` pair (`did = "web_<32hex>"`, `didv = "<epochMs>"`).
     */
    fun generateSyntheticDidPair(nowMs: Long = System.currentTimeMillis()): Pair<String, String> =
        generateSyntheticDid() to nowMs.toString()

    /**
     * Generates a formatted `"did=web_<32hex>; didv=<epochMs>"` cookie string.
     */
    fun generateSyntheticDidCookieHeader(nowMs: Long = System.currentTimeMillis()): String {
        val (did, didv) = generateSyntheticDidPair(nowMs)
        return "did=$did; didv=$didv"
    }

    fun generateRandomHex(length: Int): String {
        require(length > 0) { "length must be > 0" }
        val byteCount = (length + 1) / 2
        val bytes = ByteArray(byteCount)
        secureRandom.nextBytes(bytes)
        val sb = StringBuilder(byteCount * 2)
        for (b in bytes) {
            sb.append(String.format("%02x", b))
        }
        return sb.substring(0, length)
    }

    fun generateRandomAlphanumeric(length: Int): String {
        val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        val sb = StringBuilder(length)
        repeat(length) {
            sb.append(alphabet[secureRandom.nextInt(alphabet.length)])
        }
        return sb.toString()
    }

    fun absorbSetCookieHeaders(headers: Headers, targetMap: MutableMap<String, String>) {
        for (rawHeader in headers.values("Set-Cookie")) {
            absorbSingleSetCookie(rawHeader, targetMap)
        }
    }

    fun absorbResponseChainCookies(response: Response, targetMap: MutableMap<String, String>) {
        val chain = generateSequence(response) { it.priorResponse }.toList().asReversed()
        for (hop in chain) {
            absorbSetCookieHeaders(hop.headers, targetMap)
        }
    }

    fun absorbSingleSetCookie(rawSetCookie: String, targetMap: MutableMap<String, String>) {
        val cleaned = rawSetCookie.replace("\r", "").replace("\n", "")
        val segments = cleaned.split(';')
        val nameValue = segments.firstOrNull()?.trim().orEmpty()
        val eqIdx = nameValue.indexOf('=')
        if (eqIdx <= 0) return

        val name = nameValue.substring(0, eqIdx).trim()
        val value = nameValue.substring(eqIdx + 1).trim()
        if (name.isEmpty() || !isValidHeaderToken(name)) return

        var expiredByAttr = false
        for (i in 1 until segments.size) {
            val attr = segments[i].trim()
            val attrEq = attr.indexOf('=')
            if (attrEq > 0) {
                val attrName = attr.substring(0, attrEq).trim()
                val attrVal = attr.substring(attrEq + 1).trim()
                if (attrName.equals("Max-Age", ignoreCase = true)) {
                    val maxAge = attrVal.toLongOrNull()
                    if (maxAge != null && maxAge <= 0L) {
                        expiredByAttr = true
                        break
                    }
                }
            }
        }

        if (expiredByAttr || value.isEmpty() || value.equals("deleted", ignoreCase = true)) {
            targetMap.remove(name)
        } else if (isValidCookieValue(value)) {
            targetMap[name] = value
        }
    }

    private fun isValidHeaderToken(token: String): Boolean =
        token.none { it <= ' ' || it >= '\u007f' || it == ';' || it == '=' || it == ',' }

    private fun isValidCookieValue(value: String): Boolean =
        value.none { (it < ' ' && it != '\t') || it == '\u007f' || it == ';' }
}
