package io.github.kasuganobot.stream.platform.douyu

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.Base64

data class SanitizedDouyuAuth(
    val did: String,
    val cookieHeader: String,
    val hasH5Session: Boolean,
    val authFingerprint: String
)

/**
 * Enforces strict Douyu H5 cookie hygiene for `getEncryption` and `getH5PlayV1`.
 *
 * Douyu issues both Web (`dy_auth`, `PHPSESSID`) and H5 (`acf_auth`, `acf_jwt_token`) cookies,
 * plus passport renewal cookie `LTP0`. Mixing `dy_auth` / `LTP0` / `PHPSESSID` into H5 stream
 * requests causes Douyu edge servers to reject with HTTP 403. Similarly, sending only one of
 * `acf_auth` or `acf_jwt_token` without its pair causes HTTP 403.
 */
object DouyuCookieSanitizer {
    const val DEFAULT_GUEST_DID = "10000000000000000000000000001501"
    private const val JWT_CLOCK_SKEW_GRACE_SEC = 60L
    private val secureRandom = SecureRandom()
    private val jwtJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun generateRandomDid(): String {
        return try {
            val bytes = ByteArray(16)
            secureRandom.nextBytes(bytes)
            val sb = StringBuilder(32)
            for (b in bytes) {
                sb.append(String.format("%02x", b))
            }
            sb.toString()
        } catch (_: Throwable) {
            DEFAULT_GUEST_DID
        }
    }

    fun parseCookieMap(rawCookie: String?): Map<String, String> {
        if (rawCookie.isNullOrBlank()) return emptyMap()
        var cleaned = rawCookie.trim()
        if (cleaned.startsWith("Cookie:", ignoreCase = true)) {
            cleaned = cleaned.substring("Cookie:".length).trim()
        }
        if (cleaned.isEmpty()) return emptyMap()

        val map = LinkedHashMap<String, String>()
        for (segment in cleaned.split(';')) {
            val trimmed = segment.trim()
            if (trimmed.isEmpty()) continue
            val eqIdx = trimmed.indexOf('=')
            if (eqIdx <= 0) continue
            val key = trimmed.substring(0, eqIdx).trim()
            val value = trimmed.substring(eqIdx + 1).trim()
            if (key.isNotEmpty() && value.isNotEmpty()) {
                map[key] = value
            }
        }
        return map
    }

    /**
     * Strictly retains ONLY `acf_auth` + `acf_jwt_token` (when both exist and any 3-part JWT `exp`
     * has not expired) + `dy_did` + `acf_did`, stripping `dy_auth`, `LTP0`, `PHPSESSID`, and all
     * other fields.
     */
    fun sanitize(
        rawCookie: String?,
        fallbackDid: String = DEFAULT_GUEST_DID,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L
    ): SanitizedDouyuAuth {
        val fields = parseCookieMap(rawCookie)
        val safeFallbackDid = fallbackDid.trim().ifEmpty { DEFAULT_GUEST_DID }
        val resolvedDid = fields["dy_did"]?.takeIf { it.isNotBlank() }
            ?: fields["acf_did"]?.takeIf { it.isNotBlank() }
            ?: safeFallbackDid

        val acfAuth = fields["acf_auth"]?.trim().orEmpty()
        val acfJwtToken = fields["acf_jwt_token"]?.trim().orEmpty()
        val hasH5Pair = acfAuth.isNotEmpty() &&
            acfJwtToken.isNotEmpty() &&
            !isJwtExpired(acfJwtToken, nowEpochSec)

        val cookieHeader = if (hasH5Pair) {
            "acf_auth=$acfAuth; acf_jwt_token=$acfJwtToken; dy_did=$resolvedDid; acf_did=$resolvedDid"
        } else {
            "dy_did=$resolvedDid; acf_did=$resolvedDid"
        }

        val fingerprint = if (hasH5Pair) {
            "$resolvedDid:${acfAuth.hashCode()}:${acfJwtToken.hashCode()}"
        } else {
            "$resolvedDid:guest"
        }

        return SanitizedDouyuAuth(
            did = resolvedDid,
            cookieHeader = cookieHeader,
            hasH5Session = hasH5Pair,
            authFingerprint = fingerprint
        )
    }

    /**
     * Parses numeric `"exp"` (epoch seconds `> 0`) from a 3-part dot-separated JWT payload.
     * Returns `null` for non-3-part tokens or tokens without a positive numeric `"exp"`.
     */
    fun parseJwtExpiryEpochSec(jwt: String): Long? {
        val root = decodeJwtPayloadObject(jwt) ?: return null
        val expPrimitive = root["exp"]?.jsonPrimitive ?: return null
        if (expPrimitive.isString) return null
        val exp = expPrimitive.longOrNull
            ?: expPrimitive.content.toDoubleOrNull()?.toLong()
            ?: return null
        return exp.takeIf { it > 0L }
    }

    internal fun parseJwtUid(jwt: String): String? {
        val root = decodeJwtPayloadObject(jwt) ?: return null
        val prim = (root["uid"] ?: root["userid"])?.jsonPrimitive ?: return null
        return prim.content.trim().takeIf { it.isNotEmpty() && it != "0" }
    }

    private fun decodeJwtPayloadObject(jwt: String): kotlinx.serialization.json.JsonObject? {
        val parts = jwt.trim().split('.')
        if (parts.size != 3) return null
        return try {
            var payloadB64 = parts[1].trim()
                .replace('-', '+')
                .replace('_', '/')
            val rem = payloadB64.length % 4
            if (rem != 0) {
                payloadB64 += "=".repeat(4 - rem)
            }
            val payloadText = String(Base64.getDecoder().decode(payloadB64), Charsets.UTF_8)
            jwtJson.parseToJsonElement(payloadText).jsonObject
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Checks JWT `exp` ONLY when [jwtToken] is a 3-part dot-separated JWT whose JSON payload
     * contains a numeric `"exp" > 0`. Non-3-part tokens (e.g. unit-test placeholders like `"goodJwt"`)
     * or tokens without numeric `"exp"` are treated as non-expired.
     */
    internal fun isJwtExpired(
        jwtToken: String,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L
    ): Boolean {
        val exp = parseJwtExpiryEpochSec(jwtToken) ?: return false
        return exp < (nowEpochSec - JWT_CLOCK_SKEW_GRACE_SEC)
    }

    fun extractUid(rawCookie: String?): String {
        val fields = parseCookieMap(rawCookie)
        fields["acf_uid"]?.trim()?.takeIf { it.isNotEmpty() && it != "0" }?.let { return it }
        val jwt = fields["acf_jwt_token"]?.trim().orEmpty()
        if (jwt.isNotEmpty()) {
            parseJwtUid(jwt)?.let { return it }
        }
        return ""
    }

    fun extractUserSummary(rawCookie: String?): String {
        val fields = parseCookieMap(rawCookie)
        val rawName = fields["acf_nickname"]?.takeIf { it.isNotBlank() }
            ?: fields["acf_username"]?.takeIf { it.isNotBlank() }
            ?: return ""
        return try {
            URLDecoder.decode(rawName.replace("+", "%2B"), Charsets.UTF_8.name()).trim()
        } catch (_: Throwable) {
            rawName.trim()
        }
    }
}
