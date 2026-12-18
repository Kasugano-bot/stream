package io.github.kasuganobot.stream.core.platform

import okhttp3.Response

/**
 * Shared zero-dependency HTTP `Cookie` / `Set-Cookie` parsing, redirect-chain harvesting,
 * and safe credential rotation utilities across all login-capable live platforms.
 */
object PlatformCookieUtils {

    private val cookieAttrNames = setOf(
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
     * Parses a standard `Cookie:` header string (`k1=v1; k2=v2`) into an insertion-ordered map,
     * stripping accidental `Cookie:` prefix, CR/LF characters, and HTTP `Set-Cookie` attributes.
     */
    fun parseCookieHeader(rawCookie: String): LinkedHashMap<String, String> {
        val map = LinkedHashMap<String, String>()
        val normalized = rawCookie
            .replace("\r", ";")
            .replace("\n", ";")
            .trim()
            .removePrefix("Cookie:")
            .removePrefix("cookie:")
            .trim()
        if (normalized.isEmpty()) return map

        for (segment in normalized.split(';')) {
            val part = segment.trim()
            if (part.isEmpty()) continue
            val eqIdx = part.indexOf('=')
            if (eqIdx <= 0) continue
            val key = part.substring(0, eqIdx).trim()
            if (key.isEmpty() || key.lowercase( java.util.Locale.ROOT ) in cookieAttrNames) continue
            val value = part.substring(eqIdx + 1).trim()
            if (value.isNotEmpty()) {
                map[key] = value
            }
        }
        return map
    }

    /**
     * Serializes [cookies] back into a standard single-line `k1=v1; k2=v2` header string.
     */
    fun encodeCookieHeader(cookies: Map<String, String>): String {
        if (cookies.isEmpty()) return ""
        return cookies.entries
            .asSequence()
            .filter { it.key.isNotBlank() && it.value.isNotBlank() }
            .joinToString("; ") { "${it.key.trim()}=${it.value.trim()}" }
    }

    /**
     * Collects all `Set-Cookie` headers across an entire OkHttp redirect chain (`priorResponse`)
     * in strict chronological order (oldest redirect hop first, final response last) so newer
     * cookies deterministically override intermediate hops.
     */
    fun collectRedirectChainSetCookies(response: Response): List<String> {
        val hops = ArrayList<Response>(4)
        var cursor: Response? = response
        while (cursor != null) {
            hops.add(cursor)
            cursor = cursor.priorResponse
        }
        val result = ArrayList<String>()
        for (i in hops.indices.reversed()) {
            result.addAll(hops[i].headers("Set-Cookie"))
        }
        return result
    }

    data class ParsedSetCookie(
        val name: String,
        val value: String,
        val isDeletion: Boolean
    )

    /**
     * Parses a single `Set-Cookie` header value independent of domain restrictions
     * (essential for SSO hops across `.douyu.com` / `.huya.com` / `.yy.com` / `.douyin.com` / `.amemv.com` / `.kuaishou.com`).
     */
    fun parseSetCookieHeader(setCookieHeader: String): ParsedSetCookie? {
        val trimmed = setCookieHeader.trim()
        if (trimmed.isEmpty()) return null
        val segments = trimmed.split(';')
        val firstPair = segments.firstOrNull()?.trim() ?: return null
        val eqIdx = firstPair.indexOf('=')
        if (eqIdx <= 0) return null

        val name = firstPair.substring(0, eqIdx).trim()
        if (name.isEmpty() || name.lowercase(java.util.Locale.ROOT) in cookieAttrNames) return null
        val value = firstPair.substring(eqIdx + 1).trim()

        var maxAgeZeroOrNegative = false
        for (i in 1 until segments.size) {
            val attr = segments[i].trim()
            val attrEq = attr.indexOf('=')
            if (attrEq > 0) {
                val attrName = attr.substring(0, attrEq).trim()
                val attrVal = attr.substring(attrEq + 1).trim()
                if (attrName.equals("Max-Age", ignoreCase = true)) {
                    val maxAge = attrVal.toLongOrNull()
                    if (maxAge != null && maxAge <= 0L) {
                        maxAgeZeroOrNegative = true
                    }
                }
            }
        }

        val isDeletedValue = value.isEmpty() ||
            value.equals("deleted", ignoreCase = true) ||
            value.equals("null", ignoreCase = true)
        return ParsedSetCookie(
            name = name,
            value = value,
            isDeletion = isDeletedValue || maxAgeZeroOrNegative
        )
    }

    /**
     * Applies [setCookieHeaders] in order onto [target].
     *
     * @param honorDeletions When `true`, `Max-Age<=0` / `deleted` / empty values remove non-protected keys.
     * @param protectedKeys Keys that must never be deleted by an unexpected `Set-Cookie: key=deleted`
     *   header (they can still be overwritten by a non-empty fresh value).
     * @return `true` if [target] was modified.
     */
    fun applySetCookieHeaders(
        target: MutableMap<String, String>,
        setCookieHeaders: Iterable<String>,
        honorDeletions: Boolean = true,
        protectedKeys: Set<String> = emptySet()
    ): Boolean {
        var changed = false
        for (header in setCookieHeaders) {
            val parsed = parseSetCookieHeader(header) ?: continue
            if (parsed.isDeletion) {
                if (honorDeletions && parsed.name !in protectedKeys) {
                    if (target.remove(parsed.name) != null) {
                        changed = true
                    }
                }
            } else {
                val prev = target.put(parsed.name, parsed.value)
                if (prev != parsed.value) {
                    changed = true
                }
            }
        }
        return changed
    }

    /**
     * Harvests all `Set-Cookie` headers across [response]'s full redirect chain in chronological order
     * and merges them into [target].
     */
    fun absorbResponseChainSetCookies(
        response: Response,
        target: MutableMap<String, String>,
        honorDeletions: Boolean = true,
        protectedKeys: Set<String> = emptySet()
    ): Boolean = applySetCookieHeaders(
        target = target,
        setCookieHeaders = collectRedirectChainSetCookies(response),
        honorDeletions = honorDeletions,
        protectedKeys = protectedKeys
    )
}
