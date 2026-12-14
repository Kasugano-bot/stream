package io.github.kasuganobot.stream.platform.bilibili

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

object BilibiliCookieHelper {
    private val canonicalKeyOrder = listOf(
        "SESSDATA",
        "bili_jct",
        "DedeUserID",
        "DedeUserID__ckMd5",
        "sid",
        "buvid3",
        "buvid4"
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
        "partitioned"
    )

    fun parseCookieMap(rawCookie: String): LinkedHashMap<String, String> {
        val map = LinkedHashMap<String, String>()
        if (rawCookie.isBlank()) return map
        for (segment in rawCookie.split(';')) {
            val trimmed = segment.trim()
            if (trimmed.isEmpty()) continue
            val eqIdx = trimmed.indexOf('=')
            if (eqIdx <= 0) continue
            val key = trimmed.substring(0, eqIdx).trim()
            val value = trimmed.substring(eqIdx + 1).trim()
            if (key.isNotEmpty() && value.isNotEmpty() && key.lowercase() !in setCookieAttributeNames) {
                map[key] = value
            }
        }
        return map
    }

    fun extractCookieValue(rawCookie: String, name: String): String? =
        parseCookieMap(rawCookie)[name]

    fun extractDedeUserId(rawCookie: String): Long =
        extractCookieValue(rawCookie, "DedeUserID")?.toLongOrNull()?.takeIf { it > 0L } ?: 0L

    fun hasLoginSession(rawCookie: String): Boolean {
        val map = parseCookieMap(rawCookie)
        return !map["SESSDATA"].isNullOrBlank()
    }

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
        return formatCookieMap(merged)
    }

    /**
     * Extracts login cookies from Bilibili Web QR poll `Set-Cookie` headers and callback URL query params.
     */
    fun extractQrLoginCookie(
        setCookieHeaders: List<String>,
        callbackUrl: String = "",
        existingBuvid3: String = "",
        existingBuvid4: String = ""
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

        return formatCookieMap(collected)
    }

    fun formatCookieMap(cookies: Map<String, String>): String {
        if (cookies.isEmpty()) return ""
        val parts = ArrayList<String>(cookies.size)
        val seen = HashSet<String>(cookies.size)

        for (key in canonicalKeyOrder) {
            val v = cookies[key]
            if (!v.isNullOrBlank()) {
                parts.add("$key=$v")
                seen.add(key)
            }
        }

        val remainingKeys = cookies.keys.filter { it !in seen }.sorted()
        for (key in remainingKeys) {
            val v = cookies[key]
            if (!v.isNullOrBlank()) {
                parts.add("$key=$v")
            }
        }

        return parts.joinToString("; ")
    }
}
