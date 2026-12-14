package io.github.kasuganobot.stream.platform.douyu

import java.net.URLDecoder
import java.security.SecureRandom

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
    private val secureRandom = SecureRandom()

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
     * Strictly retains ONLY `acf_auth` + `acf_jwt_token` (when both exist) + `dy_did` + `acf_did`,
     * stripping `dy_auth`, `LTP0`, `PHPSESSID`, and all other fields.
     */
    fun sanitize(rawCookie: String?, fallbackDid: String = DEFAULT_GUEST_DID): SanitizedDouyuAuth {
        val fields = parseCookieMap(rawCookie)
        val safeFallbackDid = fallbackDid.trim().ifEmpty { DEFAULT_GUEST_DID }
        val resolvedDid = fields["dy_did"]?.takeIf { it.isNotBlank() }
            ?: fields["acf_did"]?.takeIf { it.isNotBlank() }
            ?: safeFallbackDid

        val acfAuth = fields["acf_auth"]?.trim().orEmpty()
        val acfJwtToken = fields["acf_jwt_token"]?.trim().orEmpty()
        val hasH5Pair = acfAuth.isNotEmpty() && acfJwtToken.isNotEmpty()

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

    fun extractUserSummary(rawCookie: String?): String {
        val fields = parseCookieMap(rawCookie)
        val rawName = fields["acf_nickname"]?.takeIf { it.isNotBlank() }
            ?: fields["acf_username"]?.takeIf { it.isNotBlank() }
            ?: return ""
        return try {
            URLDecoder.decode(rawName, Charsets.UTF_8.name()).trim()
        } catch (_: Throwable) {
            rawName.trim()
        }
    }
}
