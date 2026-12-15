package io.github.kasuganobot.stream.platform.bilibili

import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.network.awaitCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.security.KeyFactory
import java.security.spec.MGF1ParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec

data class WbiKeys(
    val imgKey: String,
    val subKey: String,
    val fetchedAtMs: Long
) {
    val mixinKey: String = BilibiliSigner.computeMixinKey(imgKey, subKey)
}

data class AccessIdTicket(
    val accessId: String,
    val boundBuvid3: String?,
    val fetchedAtMs: Long
)

class BilibiliSigner(
    private val httpClient: OkHttpClient = NetworkClientFactory.apiClient,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val wbiMutex = Mutex()
    private val accessIdMutex = Mutex()

    @Volatile
    private var cachedWbiKeys: WbiKeys? = null

    @Volatile
    private var cachedAccessId: AccessIdTicket? = null

    fun invalidateWbiKeys() {
        cachedWbiKeys = null
    }

    fun invalidateAccessId() {
        cachedAccessId = null
    }

    fun invalidateNavCache() {
        invalidateSharedNavCache(httpClient)
    }

    internal suspend fun fetchNavResponseObject(
        cookieHeader: String,
        forceRefresh: Boolean = false
    ): JsonObject {
        val entry = fetchNavResponseEntry(
            httpClient = httpClient,
            cookie = cookieHeader,
            forceRefresh = forceRefresh,
            clockMs = clockMs
        )
        seedWbiKeysFromNavData(entry.parsedRoot.obj("data"))
        return entry.parsedRoot
    }

    internal fun seedWbiKeysFromNavData(navData: JsonObject?) {
        val wbiImg = navData?.obj("wbi_img") ?: return
        val imgKey = extractWbiKeyFromUrl(wbiImg.str("img_url"))
        val subKey = extractWbiKeyFromUrl(wbiImg.str("sub_url"))
        if (imgKey.length >= 32 && subKey.length >= 32) {
            cachedWbiKeys = WbiKeys(
                imgKey = imgKey,
                subKey = subKey,
                fetchedAtMs = clockMs()
            )
        }
    }

    suspend fun getWbiKeys(cookieHeader: String, forceRefresh: Boolean = false): WbiKeys {
        val now = clockMs()
        val current = cachedWbiKeys
        if (!forceRefresh && current != null && (now - current.fetchedAtMs) < CACHE_TTL_MS) {
            return current
        }

        return wbiMutex.withLock {
            val recheckNow = clockMs()
            val existing = cachedWbiKeys
            if (!forceRefresh && existing != null && (recheckNow - existing.fetchedAtMs) < CACHE_TTL_MS) {
                return@withLock existing
            }

            val fetched = fetchWbiKeysSuspend(cookieHeader = cookieHeader, forceRefresh = forceRefresh)
            if (fetched != null) {
                cachedWbiKeys = fetched
                fetched
            } else if (existing != null) {
                existing
            } else {
                WbiKeys(
                    imgKey = FALLBACK_IMG_KEY,
                    subKey = FALLBACK_SUB_KEY,
                    fetchedAtMs = recheckNow
                )
            }
        }
    }

    suspend fun signUrl(
        baseUrl: String,
        params: Map<String, String>,
        cookieHeader: String,
        forceRefreshKeys: Boolean = false
    ): String {
        val keys = getWbiKeys(cookieHeader = cookieHeader, forceRefresh = forceRefreshKeys)
        val wts = clockMs() / 1000L
        val signedQuery = buildWbiSignedQuery(
            params = params,
            imgKey = keys.imgKey,
            subKey = keys.subKey,
            wtsEpochSec = wts
        )
        return "$baseUrl?$signedQuery"
    }

    suspend fun getAccessIdTicket(cookieHeader: String, forceRefresh: Boolean = false): AccessIdTicket? {
        val now = clockMs()
        val current = cachedAccessId
        if (!forceRefresh && current != null && (now - current.fetchedAtMs) < CACHE_TTL_MS) {
            return current
        }

        return accessIdMutex.withLock {
            val recheckNow = clockMs()
            val existing = cachedAccessId
            if (!forceRefresh && existing != null && (recheckNow - existing.fetchedAtMs) < CACHE_TTL_MS) {
                return@withLock existing
            }

            val fetched = withContext(Dispatchers.IO) {
                fetchAccessIdSuspend(cookieHeader)
            }
            if (fetched != null) {
                cachedAccessId = fetched
                fetched
            } else {
                existing
            }
        }
    }

    private suspend fun fetchWbiKeysSuspend(cookieHeader: String, forceRefresh: Boolean): WbiKeys? {
        return try {
            val root = fetchNavResponseObject(cookieHeader = cookieHeader, forceRefresh = forceRefresh)
            val wbiImg = root.obj("data")?.obj("wbi_img") ?: return null
            val imgKey = extractWbiKeyFromUrl(wbiImg.str("img_url"))
            val subKey = extractWbiKeyFromUrl(wbiImg.str("sub_url"))
            if (imgKey.length >= 32 && subKey.length >= 32) {
                WbiKeys(
                    imgKey = imgKey,
                    subKey = subKey,
                    fetchedAtMs = clockMs()
                )
            } else {
                null
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun fetchAccessIdSuspend(cookieHeader: String): AccessIdTicket? {
        val outboundCookie = BilibiliCookieHelper.sanitizeOutboundCookieHeader(cookieHeader)
        for (pageUrl in ACCESS_ID_PAGES) {
            try {
                val reqBuilder = Request.Builder()
                    .url(pageUrl)
                    .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                    .header("Referer", "https://live.bilibili.com/")
                if (outboundCookie.isNotBlank()) {
                    reqBuilder.header("Cookie", outboundCookie)
                }

                httpClient.newCall(reqBuilder.build()).awaitCancellable().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val html = resp.body.string()
                    val accessId = extractAccessIdFromHtml(html)
                    if (!accessId.isNullOrBlank()) {
                        val jwtBuvid = extractBuvidFromAccessIdJwt(accessId)
                        val setCookieBuvid = resp.headers("Set-Cookie")
                            .asSequence()
                            .map { it.substringBefore(';').trim() }
                            .firstOrNull { it.startsWith("buvid3=") }
                            ?.substringAfter('=')
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() }
                        return AccessIdTicket(
                            accessId = accessId,
                            boundBuvid3 = jwtBuvid ?: setCookieBuvid,
                            fetchedAtMs = clockMs()
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                // Try next SSR entry page
            }
        }
        return null
    }

    companion object {
        const val URL_WBI_NAV = "https://api.bilibili.com/x/web-interface/nav"
        const val CACHE_TTL_MS = 30 * 60 * 1000L
        internal const val NAV_RESPONSE_CACHE_TTL_MS = 20_000L
        internal const val MAX_NAV_CACHE_ENTRIES = 8
        private const val NAV_REFERER = "https://www.bilibili.com/"
        private const val NAV_ORIGIN = "https://www.bilibili.com"

        private data class NavCacheKey(
            val clientIdentity: Int,
            val sanitizedCookie: String
        )

        internal data class CachedNavResponse(
            val rawBody: String,
            val parsedRoot: JsonObject,
            val fetchedAtMs: Long
        )

        private val navCacheMutex = Mutex()
        private val navResponseCache = object : LinkedHashMap<NavCacheKey, CachedNavResponse>(12, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<NavCacheKey, CachedNavResponse>?): Boolean =
                size > MAX_NAV_CACHE_ENTRIES
        }

        internal fun invalidateSharedNavCache(httpClient: OkHttpClient? = null) {
            synchronized(navResponseCache) {
                if (httpClient == null) {
                    navResponseCache.clear()
                } else {
                    val targetId = System.identityHashCode(httpClient)
                    val iterator = navResponseCache.keys.iterator()
                    while (iterator.hasNext()) {
                        if (iterator.next().clientIdentity == targetId) {
                            iterator.remove()
                        }
                    }
                }
            }
        }

        internal fun sharedNavCacheSizeForTest(): Int = synchronized(navResponseCache) {
            navResponseCache.size
        }

        suspend fun fetchNavResponseJson(
            httpClient: OkHttpClient,
            cookie: String,
            forceRefresh: Boolean = false,
            clockMs: () -> Long = { System.currentTimeMillis() }
        ): String = fetchNavResponseEntry(
            httpClient = httpClient,
            cookie = cookie,
            forceRefresh = forceRefresh,
            clockMs = clockMs
        ).rawBody

        internal suspend fun fetchNavResponseEntry(
            httpClient: OkHttpClient,
            cookie: String,
            forceRefresh: Boolean = false,
            clockMs: () -> Long = { System.currentTimeMillis() }
        ): CachedNavResponse = withContext(Dispatchers.IO) {
            val outboundCookie = BilibiliCookieHelper.sanitizeOutboundCookieHeader(cookie).trim()
            val cacheKey = NavCacheKey(
                clientIdentity = System.identityHashCode(httpClient),
                sanitizedCookie = outboundCookie
            )

            if (!forceRefresh) {
                val nowBefore = clockMs()
                val fastHit = synchronized(navResponseCache) {
                    navResponseCache[cacheKey]?.takeIf {
                        (nowBefore - it.fetchedAtMs) in 0L until NAV_RESPONSE_CACHE_TTL_MS
                    }
                }
                if (fastHit != null) {
                    return@withContext fastHit
                }
            }

            navCacheMutex.withLock {
                if (!forceRefresh) {
                    val nowLocked = clockMs()
                    val lockedHit = synchronized(navResponseCache) {
                        navResponseCache[cacheKey]?.takeIf {
                            (nowLocked - it.fetchedAtMs) in 0L until NAV_RESPONSE_CACHE_TTL_MS
                        }
                    }
                    if (lockedHit != null) {
                        return@withLock lockedHit
                    }
                }

                var lastException: Exception? = null
                for (attempt in 0..1) {
                    try {
                        val reqBuilder = Request.Builder()
                            .url(URL_WBI_NAV)
                            .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                            .header("Referer", NAV_REFERER)
                            .header("Origin", NAV_ORIGIN)
                        if (outboundCookie.isNotBlank()) {
                            reqBuilder.header("Cookie", outboundCookie)
                        }

                        httpClient.newCall(reqBuilder.build()).awaitCancellable().use { resp ->
                            val body = resp.body.string()
                            if (!resp.isSuccessful || body.isBlank()) {
                                throw IOException("HTTP ${resp.code} from $URL_WBI_NAV")
                            }
                            val parsedRoot = BilibiliJson.parseObject(body)
                            val fetchedAt = clockMs()
                            val entry = CachedNavResponse(
                                rawBody = body,
                                parsedRoot = parsedRoot,
                                fetchedAtMs = fetchedAt
                            )
                            val navCode = parsedRoot.int("code", -1)
                            val hasWbiImg = parsedRoot.obj("data")?.obj("wbi_img") != null
                            if (navCode == 0 || (navCode == -101 && hasWbiImg)) {
                                synchronized(navResponseCache) {
                                    navResponseCache[cacheKey] = entry
                                }
                            }
                            return@withLock entry
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: IOException) {
                        lastException = e
                        if (attempt == 0) {
                            delay(150L)
                        }
                    } catch (e: Exception) {
                        throw e
                    }
                }
                throw (lastException ?: IOException("Bilibili 请求失败: $URL_WBI_NAV"))
            }
        }

        const val FALLBACK_IMG_KEY = "7cd084941338484aae1ad9425b84077c"
        const val FALLBACK_SUB_KEY = "4932caff0ff746eab6f01bf08b70ac45"
        const val FALLBACK_LIST_SIGN_SECRET = "ea1db124af3c7062474693fa704f4ff8"

        private val ACCESS_ID_PAGES = listOf(
            "https://live.bilibili.com/lol",
            "https://live.bilibili.com/",
            "https://live.bilibili.com/p/eden/area-tags"
        )

        val MIXIN_KEY_ENC_TAB: IntArray = intArrayOf(
            46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35,
            27, 43, 5, 49, 33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13,
            37, 48, 7, 16, 24, 55, 40, 61, 26, 17, 0, 1, 60, 51, 30, 4,
            22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11, 36, 20, 34, 44, 52
        )

        private const val BANNED_WBI_CHARS = "!'()*"
        private const val HEX_UPPER = "0123456789ABCDEF"
        private const val HEX_LOWER = "0123456789abcdef"

        const val BILI_TICKET_HMAC_KEY = "XgwSnGZ1p"
        const val BILIBILI_CORRESPOND_PUBLIC_KEY_B64 =
            "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQDLgd2OAkcGVtoE3ThUREbio0EgUc/prcajMKXvkCKFCWhJYJcLkcM2DKKcSeFpD/j6Boy538YXnR6VhcuUJOhH2x71nzPjfdTcqMz7djHum0qSZA0AyCBDABUqCrfNgCiJ00Ra7GmRj+YCK1NJEuewlb40JNrRuoEUXpabUzGB8QIDAQAB"

        private val accessIdRegex = Regex(""""access_id"\s*:\s*"([^"]+)"""")
        private val correspondRefreshCsrfRegex =
            Regex("""<div\s+id=["']1-name["'][^>]*>([^<]+)</div>""", RegexOption.IGNORE_CASE)

        /**
         * Computes the `hexsign` query parameter for Bilibili's `GenWebTicket` endpoint:
         * lowercase HMAC-SHA256 of `"ts$tsSec"` keyed with `"XgwSnGZ1p"`.
         */
        fun computeBiliTicketHexSign(tsSec: Long): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(BILI_TICKET_HMAC_KEY.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            val digest = mac.doFinal("ts$tsSec".toByteArray(Charsets.UTF_8))
            return bytesToLowerHex(digest)
        }

        /**
         * Generates Bilibili's Web Cookie refresh `correspondPath` by encrypting `"refresh_$timestampMs"`
         * with RSA-OAEP using **SHA-256 for both main digest and MGF1** (`MGF1ParameterSpec.SHA256`),
         * encoded as lowercase hexadecimal.
         */
        fun generateCorrespondPath(
            timestampMs: Long,
            publicKeyBase64: String = BILIBILI_CORRESPOND_PUBLIC_KEY_B64
        ): String {
            val cleanBase64 = publicKeyBase64
                .replace("-----BEGIN PUBLIC KEY-----", "")
                .replace("-----END PUBLIC KEY-----", "")
                .replace(Regex("\\s+"), "")
            val keyBytes = Base64.getDecoder().decode(cleanBase64)
            val publicKey = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(keyBytes))
            val oaepSpec = OAEPParameterSpec(
                "SHA-256",
                "MGF1",
                MGF1ParameterSpec.SHA256,
                PSource.PSpecified.DEFAULT
            )
            val cipher = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding")
            cipher.init(Cipher.ENCRYPT_MODE, publicKey, oaepSpec)
            val encrypted = cipher.doFinal("refresh_$timestampMs".toByteArray(Charsets.UTF_8))
            return bytesToLowerHex(encrypted)
        }

        /**
         * Extracts `refresh_csrf` from `<div id="1-name">...</div>` returned by `/correspond/1/{correspondPath}`.
         */
        fun extractRefreshCsrfFromHtml(html: String): String? {
            if (html.isBlank()) return null
            return correspondRefreshCsrfRegex.find(html)
                ?.groupValues
                ?.getOrNull(1)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        }

        internal fun bytesToLowerHex(bytes: ByteArray): String {
            val chars = CharArray(bytes.size * 2)
            for (i in bytes.indices) {
                val u = bytes[i].toInt() and 0xFF
                chars[i * 2] = HEX_LOWER[u ushr 4]
                chars[i * 2 + 1] = HEX_LOWER[u and 0x0F]
            }
            return String(chars)
        }

        fun extractWbiKeyFromUrl(url: String): String {
            val trimmed = url.trim().substringBefore('?')
            val slashIdx = trimmed.lastIndexOf('/')
            val fileName = if (slashIdx >= 0) trimmed.substring(slashIdx + 1) else trimmed
            return fileName.substringBefore('.').trim()
        }

        fun computeMixinKey(imgKey: String, subKey: String): String {
            val raw = imgKey + subKey
            val sb = StringBuilder(32)
            for (idx in MIXIN_KEY_ENC_TAB) {
                if (idx < raw.length) {
                    sb.append(raw[idx])
                    if (sb.length == 32) break
                }
            }
            return sb.toString()
        }

        /**
         * Strips `!'()*` characters and applies uppercase RFC-3986 percent-encoding (` ` -> `%20`).
         */
        fun wbiEncode(input: String): String {
            if (input.isEmpty()) return ""
            val filtered = buildString(input.length) {
                for (ch in input) {
                    if (BANNED_WBI_CHARS.indexOf(ch) < 0) {
                        append(ch)
                    }
                }
            }
            val bytes = filtered.toByteArray(Charsets.UTF_8)
            val sb = StringBuilder(bytes.size + 16)
            for (b in bytes) {
                val u = b.toInt() and 0xFF
                val isUnreserved = (u in 'a'.code..'z'.code) ||
                    (u in 'A'.code..'Z'.code) ||
                    (u in '0'.code..'9'.code) ||
                    u == '-'.code || u == '_'.code || u == '.'.code || u == '~'.code
                if (isUnreserved) {
                    sb.append(u.toChar())
                } else {
                    sb.append('%')
                    sb.append(HEX_UPPER[u ushr 4])
                    sb.append(HEX_UPPER[u and 0x0F])
                }
            }
            return sb.toString()
        }

        fun signWbiParams(
            params: Map<String, String>,
            imgKey: String,
            subKey: String,
            wtsEpochSec: Long
        ): LinkedHashMap<String, String> {
            val mixinKey = computeMixinKey(imgKey, subKey)
            val withWts = LinkedHashMap<String, String>(params.size + 2)
            for ((k, v) in params) {
                if (k != "w_rid" && k != "wts") {
                    withWts[k] = v
                }
            }
            withWts["wts"] = wtsEpochSec.toString()

            val sortedKeys = withWts.keys.sorted()
            val queryToSign = sortedKeys.joinToString("&") { key ->
                val rawVal = withWts[key].orEmpty()
                "${wbiEncode(key)}=${wbiEncode(rawVal)}"
            }
            val wRid = NetworkClientFactory.md5Hex(queryToSign + mixinKey)

            val out = LinkedHashMap<String, String>(sortedKeys.size + 1)
            for (key in sortedKeys) {
                val cleanedValue = withWts[key].orEmpty().filterNot { BANNED_WBI_CHARS.indexOf(it) >= 0 }
                out[key] = cleanedValue
            }
            out["w_rid"] = wRid
            return out
        }

        fun buildWbiSignedQuery(
            params: Map<String, String>,
            imgKey: String,
            subKey: String,
            wtsEpochSec: Long
        ): String {
            val mixinKey = computeMixinKey(imgKey, subKey)
            val withWts = HashMap<String, String>(params.size + 1)
            for ((k, v) in params) {
                if (k != "w_rid" && k != "wts") {
                    withWts[k] = v
                }
            }
            withWts["wts"] = wtsEpochSec.toString()

            val sortedKeys = withWts.keys.sorted()
            val query = sortedKeys.joinToString("&") { key ->
                "${wbiEncode(key)}=${wbiEncode(withWts[key].orEmpty())}"
            }
            val wRid = NetworkClientFactory.md5Hex(query + mixinKey)
            return "$query&w_rid=$wRid"
        }

        /**
         * Static list signing (`second/getList`) preserving ordered parameters + `wts` + fixed list secret.
         */
        fun buildStaticListSignedQuery(
            orderedParams: List<Pair<String, String>>,
            wtsEpochSec: Long,
            secret: String = FALLBACK_LIST_SIGN_SECRET
        ): String {
            val allPairs = ArrayList<Pair<String, String>>(orderedParams.size + 1)
            allPairs.addAll(orderedParams)
            allPairs.add("wts" to wtsEpochSec.toString())
            val rawQuery = allPairs.joinToString("&") { (k, v) -> "$k=$v" }
            val wRid = NetworkClientFactory.md5Hex(rawQuery + secret)
            return "$rawQuery&w_rid=$wRid"
        }

        fun extractAccessIdFromHtml(html: String): String? {
            if (html.isBlank()) return null
            val match = accessIdRegex.find(html) ?: return null
            val value = match.groupValues.getOrNull(1)?.replace("\\", "")?.trim().orEmpty()
            return value.ifEmpty { null }
        }

        /**
         * Decodes the `buvid` claim embedded inside Bilibili's `w_webid` (`access_id`) JWT payload so
         * `second/getList` sends the exact `buvid3` cookie bound to the signed token (preventing `-352`).
         */
        fun extractBuvidFromAccessIdJwt(accessId: String): String? {
            val parts = accessId.split('.')
            if (parts.size < 2) return null
            return try {
                var payloadPart = parts[1].trim()
                val pad = (4 - (payloadPart.length % 4)) % 4
                if (pad > 0) {
                    payloadPart += "=".repeat(pad)
                }
                val jsonBytes = Base64.getUrlDecoder().decode(payloadPart)
                val obj = BilibiliJson.parseObject(String(jsonBytes, Charsets.UTF_8))
                obj.str("buvid").trim().ifEmpty { null }
            } catch (_: Exception) {
                null
            }
        }
    }
}
