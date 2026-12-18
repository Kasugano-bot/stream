package io.github.kasuganobot.stream.platform.douyin

import io.github.kasuganobot.stream.core.network.readBytesLimited
import io.github.kasuganobot.stream.core.network.useCancellable
import io.github.kasuganobot.stream.core.text.LiveTextUtils
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * Douyin cookie parsing, sanitization, auth-state detection, and `ttwid` / `__ac_signature`
 * anonymous bootstrap utilities shared by [DouyinExtractor], [DouyinQrLoginClient], and
 * [DouyinDanmakuClient].
 */
object DouyinCookieHelper {

    private val AUTH_SESSION_KEYS = listOf("sessionid", "sessionid_ss", "sid_tt")
    private val INVALID_TOKEN_VALUES = setOf("0", "deleted", "null", "undefined", "\"\"")
    private val TRANSIENT_AC_COOKIE_KEYS = setOf(
        "__ac_nonce",
        "__ac_signature",
        "__ac_referer"
    )
    private const val MIN_VALID_ISSUED_EPOCH_SEC = 1_600_000_000L

    const val URL_TTWID_REGISTER = "https://ttwid.bytedance.com/ttwid/union/register/"
    const val URL_LIVE_HOME = "https://live.douyin.com/"
    const val URL_WWW_HOME = "https://www.douyin.com/"

    internal const val TTWID_TTL_MS = 30 * 60 * 1_000L
    private const val AC_COOKIE_TTL_MS = 20 * 60 * 1_000L
    private const val MIN_AC_NONCE_LENGTH = 16

    private const val TTWID_REGISTER_JSON =
        """{"region":"cn","aid":6383,"needFid":false,"service":"https://live.douyin.com","union":true,"fid":""}"""

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    private val ttwidMutex = Mutex()
    private val acCookieMutex = Mutex()

    @Volatile
    private var cachedTtwid: String = ""

    @Volatile
    private var cachedTtwidAtMs: Long = 0L

    @Volatile
    private var cachedWwwAcNonce: String = ""

    @Volatile
    private var cachedWwwAcSignature: String = ""

    @Volatile
    private var cachedWwwAcAtMs: Long = 0L

    fun clearMemoryCaches() {
        cachedTtwid = ""
        cachedTtwidAtMs = 0L
        cachedWwwAcNonce = ""
        cachedWwwAcSignature = ""
        cachedWwwAcAtMs = 0L
    }

    /**
     * Strips CR/LF control characters and normalizes semicolon-delimited `k=v` cookie pairs.
     */
    fun sanitizeCookieHeader(rawCookie: String?): String {
        if (rawCookie.isNullOrBlank()) return ""
        val parsed = parseCookieMap(rawCookie)
        if (parsed.isEmpty()) return ""
        return formatCookieMap(parsed)
    }

    /**
     * Parses semicolon-separated `k=v` cookie pairs into an insertion-ordered map,
     * stripping CR/LF characters and discarding malformed header tokens.
     */
    fun parseCookieMap(rawCookie: String?): LinkedHashMap<String, String> {
        val map = LinkedHashMap<String, String>()
        if (rawCookie.isNullOrBlank()) return map
        val cleaned = rawCookie.replace("\r", ";").replace("\n", ";")
        for (segment in cleaned.split(';')) {
            val trimmed = segment.trim()
            if (trimmed.isEmpty()) continue
            val eqIdx = trimmed.indexOf('=')
            if (eqIdx <= 0) continue
            val key = trimmed.substring(0, eqIdx).trim()
            val value = trimmed.substring(eqIdx + 1).trim()
            if (key.isNotEmpty() && value.isNotEmpty() && isValidHeaderToken(key) && isValidCookieValue(value)) {
                map[key] = value
            }
        }
        return map
    }

    fun formatCookieMap(cookies: Map<String, String>): String =
        cookies.entries
            .filter { it.key.isNotBlank() && it.value.isNotBlank() && isValidHeaderToken(it.key) && isValidCookieValue(it.value) }
            .joinToString("; ") { "${it.key}=${it.value}" }

    /**
     * Merges multiple raw cookie strings in order (later entries override earlier keys, unless
     * [overwriteExisting] is `false`).
     */
    fun mergeCookieStrings(
        primaryCookie: String?,
        secondaryCookie: String?,
        overwriteExisting: Boolean = false
    ): String {
        val merged = parseCookieMap(primaryCookie)
        for ((k, v) in parseCookieMap(secondaryCookie)) {
            if (overwriteExisting || !merged.containsKey(k)) {
                merged[k] = v
            }
        }
        return formatCookieMap(merged)
    }

    fun getCookieValue(rawCookie: String?, targetName: String): String? {
        if (rawCookie.isNullOrBlank()) return null
        val map = parseCookieMap(rawCookie)
        map[targetName]?.let { return it }
        return map.entries.firstOrNull { it.key.equals(targetName, ignoreCase = true) }?.value
    }

    /**
     * Returns `true` when [rawCookie] contains a non-empty authenticated Douyin Passport session
     * cookie (`sessionid`, `sessionid_ss`, or `sid_tt`).
     */
    fun hasAuthenticatedToken(rawCookie: String?): Boolean {
        if (rawCookie.isNullOrBlank()) return false
        val map = parseCookieMap(rawCookie)
        if (map.isEmpty()) return false
        fun hasValidKey(key: String): Boolean {
            val value = map.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }
                ?.value
                ?.trim()
                ?.trim('"')
                ?.trim()
            return !value.isNullOrEmpty() && value.lowercase(Locale.ROOT) !in INVALID_TOKEN_VALUES
        }
        return AUTH_SESSION_KEYS.any(::hasValidKey) ||
            (hasValidKey("uid_tt") && hasValidKey("sid_guard"))
    }

    /**
     * Strips short-lived (~30 min) anti-crawler challenge cookies (`__ac_nonce`, `__ac_signature`,
     * `__ac_referer`) before persisting user credentials, while keeping [buildWwwSearchCookieHeader]
     * compatible with real-time explicit `__ac_nonce` inputs.
     */
    fun stripTransientAcCookies(rawCookie: String?): String {
        if (rawCookie.isNullOrBlank()) return ""
        val map = parseCookieMap(rawCookie)
        if (map.isEmpty()) return ""
        removeTransientAcCookies(map)
        return formatCookieMap(map)
    }

    fun removeTransientAcCookies(cookies: MutableMap<String, String>): Boolean {
        var removed = false
        val iter = cookies.keys.iterator()
        while (iter.hasNext()) {
            if (iter.next().lowercase(Locale.ROOT) in TRANSIENT_AC_COOKIE_KEYS) {
                iter.remove()
                removed = true
            }
        }
        return removed
    }

    internal fun getCookieFromMapIgnoreCase(cookies: Map<String, String>, targetName: String): String? {
        cookies[targetName]?.let { return it }
        return cookies.entries.firstOrNull { it.key.equals(targetName, ignoreCase = true) }?.value
    }

    internal fun putCookieIgnoreCase(
        cookies: MutableMap<String, String>,
        targetName: String,
        value: String
    ) {
        val existingKey = cookies.keys.firstOrNull { it.equals(targetName, ignoreCase = true) }
        if (existingKey != null && existingKey != targetName) {
            cookies.remove(existingKey)
        }
        cookies[targetName] = value
    }

    /**
     * Extracts and URL-decodes any persisted Douyin display nickname (`douyin_nick` / `nickname` /
     * `screen_name`), preserving literal `+` characters.
     */
    fun extractSavedNickname(rawCookie: String?): String {
        if (rawCookie.isNullOrBlank()) return ""
        val map = parseCookieMap(rawCookie)
        if (map.isEmpty()) return ""
        val rawNick = getCookieFromMapIgnoreCase(map, "douyin_nick")
            ?: getCookieFromMapIgnoreCase(map, "nickname")
            ?: getCookieFromMapIgnoreCase(map, "screen_name")
            ?: return ""
        return decodeUrlComponentPreservingPlus(rawNick).trim()
    }

    /**
     * Parses the exact expiration epoch seconds (`issuedAt + ttl`) from ByteDance Passport `sid_guard`
     * (`<32-hex-sid>|<issuedAtEpochSec>|<ttlSec>|<expiresGmt>`, often URL-encoded with `%7C` and `+`).
     */
    fun parseSidGuardExpiryEpochSec(rawCookie: String?): Long? {
        if (rawCookie.isNullOrBlank()) return null
        val rawSidGuard = getCookieValue(rawCookie, "sid_guard")
            ?: extractDirectPipeTokenCandidate(rawCookie)
            ?: return null
        val decoded = decodeUrlComponentPreservingPlus(rawSidGuard.trim().trim('"'))
        val parts = decoded.split('|')
        if (parts.size < 3) return null
        val issuedAt = parts[1].trim().toLongOrNull() ?: return null
        val ttl = parts[2].trim().toLongOrNull() ?: return null
        if (issuedAt < MIN_VALID_ISSUED_EPOCH_SEC || ttl <= 0L || issuedAt > Long.MAX_VALUE - ttl) {
            return null
        }
        return issuedAt + ttl
    }

    /**
     * Parses the issue timestamp (epoch seconds) from `ttwid` (`1|<deviceToken>|<issuedAtEpochSec>|<hmacHex>`),
     * accepting either a full `Cookie:` header string or a bare `ttwid` value.
     */
    fun parseTtwidIssuedAtEpochSec(rawCookie: String?): Long? {
        if (rawCookie.isNullOrBlank()) return null
        val rawTtwid = getCookieValue(rawCookie, "ttwid")
            ?: extractDirectPipeTokenCandidate(rawCookie)
            ?: return null
        val decoded = decodeUrlComponentPreservingPlus(rawTtwid.trim().trim('"'))
        val issuedAt = decoded.split('|').getOrNull(2)?.trim()?.toLongOrNull() ?: return null
        return issuedAt.takeIf { it > 0L }
    }

    /**
     * Extracts a human-readable user summary from [rawCookie] (`douyin_nick` / `uid_tt`).
     *
     * Note: Production `sid_guard` segment 0 is a 32-char hex session token (`sid`), never a numeric
     * Douyin user ID, so `sid_guard` must never be misinterpreted or displayed as a UID.
     */
    fun extractUserSummary(rawCookie: String?): String {
        if (rawCookie.isNullOrBlank()) return ""
        val map = parseCookieMap(rawCookie)
        if (map.isEmpty()) return ""

        val decodedNick = extractSavedNickname(rawCookie)
        if (decodedNick.isNotEmpty()) return decodedNick

        val uid = getCookieFromMapIgnoreCase(map, "uid_tt")
            ?.trim()
            ?.trim('"')
            ?.takeIf { it.isNotBlank() && it.lowercase(Locale.ROOT) !in INVALID_TOKEN_VALUES }
        if (!uid.isNullOrBlank()) {
            val shortUid = if (uid.length > 12) "${uid.take(6)}...${uid.takeLast(4)}" else uid
            return "UID: $shortUid"
        }

        return if (hasAuthenticatedToken(rawCookie)) "已登录抖音账号" else ""
    }

    private fun extractDirectPipeTokenCandidate(rawInput: String): String? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty() || ';' in trimmed) return null
        val decoded = decodeUrlComponentPreservingPlus(trimmed.trim('"'))
        if ('|' !in decoded) return null
        if ('=' in decoded.substringBefore('|')) return null
        return trimmed
    }

    internal fun decodeUrlComponentPreservingPlus(raw: String): String =
        LiveTextUtils.urlDecodePreservingPlus(raw)

    /**
     * Absorbs `Set-Cookie` headers across an entire OkHttp redirect chain into [targetMap],
     * removing cookies marked `deleted` or `Max-Age <= 0`.
     */
    fun absorbResponseChainIntoMap(response: Response, targetMap: MutableMap<String, String>) {
        val chain = generateSequence(response) { it.priorResponse }.toList().asReversed()
        for (hop in chain) {
            absorbSetCookieHeaders(hop.headers, targetMap)
        }
    }

    fun absorbSetCookieHeaders(headers: Headers, targetMap: MutableMap<String, String>) {
        for (rawHeader in headers.values("Set-Cookie")) {
            absorbSingleSetCookie(rawHeader, targetMap)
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

    /**
     * Resolves an anonymous `ttwid` token via `POST https://ttwid.bytedance.com/ttwid/union/register/`
     * (with fallback to `GET https://live.douyin.com/` `Set-Cookie` extraction), cached in memory
     * for 30 minutes under [ttwidMutex].
     */
    suspend fun getOrFetchTtwid(
        httpClient: OkHttpClient,
        forceRefresh: Boolean = false,
        clockMs: () -> Long = System::currentTimeMillis,
        registerUrl: String = URL_TTWID_REGISTER,
        fallbackHomeUrl: String = URL_LIVE_HOME
    ): String {
        val now = clockMs()
        val fastCached = cachedTtwid
        if (!forceRefresh && fastCached.isNotEmpty() && (now - cachedTtwidAtMs) in 0L..TTWID_TTL_MS) {
            return fastCached
        }

        return ttwidMutex.withLock {
            val nowLocked = clockMs()
            val lockedCached = cachedTtwid
            if (!forceRefresh && lockedCached.isNotEmpty() && (nowLocked - cachedTtwidAtMs) in 0L..TTWID_TTL_MS) {
                return@withLock lockedCached
            }

            val fresh = fetchTtwidFromNetwork(
                httpClient = httpClient,
                registerUrl = registerUrl,
                fallbackHomeUrl = fallbackHomeUrl
            )
            if (fresh.isNotEmpty()) {
                cachedTtwid = fresh
                cachedTtwidAtMs = clockMs()
                return@withLock fresh
            }
            // If transient offline error occurred, return stale cached ttwid if available
            lockedCached
        }
    }

    /**
     * Builds an outgoing `Cookie` header that preserves all sanitized cookies from [rawUserCookie]
     * and guarantees `ttwid` is present (fetching/caching an anonymous `ttwid` if [rawUserCookie]
     * lacks one).
     */
    suspend fun buildEffectiveCookieHeader(
        httpClient: OkHttpClient,
        rawUserCookie: String?,
        clockMs: () -> Long = System::currentTimeMillis
    ): String {
        val map = parseCookieMap(rawUserCookie)
        val existingTtwid = map.entries.firstOrNull { it.key.equals("ttwid", ignoreCase = true) }?.value
        if (existingTtwid.isNullOrBlank()) {
            val ttwid = getOrFetchTtwid(httpClient = httpClient, clockMs = clockMs)
            if (ttwid.isNotEmpty()) {
                map["ttwid"] = ttwid
            }
        }
        if (map.none { it.key.equals("msToken", ignoreCase = true) }) {
            map["msToken"] = DouyinCrypto.generateMsToken()
        }
        return formatCookieMap(map)
    }

    /**
     * Ensures `www.douyin.com` `__ac_nonce` + `__ac_signature` cookies are present and freshly
     * signed against [DouyinCrypto.DOUYIN_USER_AGENT] for endpoints on `www.douyin.com`
     * (such as `/aweme/v1/web/live/search/`).
     *
     * When [rawUserCookie] originates from a Mobile WebView login or another browser, any existing
     * `__ac_signature` is bound to a different User-Agent or expired timestamp; when `__ac_nonce`
     * is valid (`length >= 16`), we always recompute `__ac_signature` locally without extra network IO.
     */
    suspend fun buildWwwSearchCookieHeader(
        httpClient: OkHttpClient,
        rawUserCookie: String?,
        clockMs: () -> Long = System::currentTimeMillis,
        wwwHomeUrl: String = URL_WWW_HOME
    ): String {
        val baseHeader = buildEffectiveCookieHeader(httpClient, rawUserCookie, clockMs)
        val map = parseCookieMap(baseHeader)
        val existingNonce = map["__ac_nonce"]?.trim().orEmpty()
        if (existingNonce.length >= MIN_AC_NONCE_LENGTH) {
            map["__ac_nonce"] = existingNonce
            map["__ac_signature"] = DouyinCrypto.generateAcSignature(
                siteHost = "www.douyin.com",
                acNonce = existingNonce,
                ua = DouyinCrypto.DOUYIN_USER_AGENT,
                epochSec = clockMs() / 1_000L
            )
            map["__ac_referer"] = "__ac_blank"
        } else {
            val (nonce, sig) = getOrFetchWwwAcPair(httpClient, baseHeader, clockMs, wwwHomeUrl)
            if (nonce.isNotEmpty() && sig.isNotEmpty()) {
                map["__ac_nonce"] = nonce
                map["__ac_signature"] = sig
                map["__ac_referer"] = "__ac_blank"
            }
        }
        if (!map.containsKey("s_v_web_id")) {
            map["s_v_web_id"] = DouyinCrypto.generateVerifyFp(clockMs())
        }
        return formatCookieMap(map)
    }

    private suspend fun getOrFetchWwwAcPair(
        httpClient: OkHttpClient,
        cookieHeader: String,
        clockMs: () -> Long,
        wwwHomeUrl: String
    ): Pair<String, String> {
        val now = clockMs()
        if (cachedWwwAcNonce.isNotEmpty() && cachedWwwAcSignature.isNotEmpty() && (now - cachedWwwAcAtMs) in 0L..AC_COOKIE_TTL_MS) {
            return cachedWwwAcNonce to cachedWwwAcSignature
        }
        return acCookieMutex.withLock {
            val nowLocked = clockMs()
            if (cachedWwwAcNonce.isNotEmpty() && cachedWwwAcSignature.isNotEmpty() && (nowLocked - cachedWwwAcAtMs) in 0L..AC_COOKIE_TTL_MS) {
                return@withLock cachedWwwAcNonce to cachedWwwAcSignature
            }
            val fetchedNonce = withContext(Dispatchers.IO) {
                try {
                    val reqBuilder = Request.Builder()
                        .url(wwwHomeUrl)
                        .get()
                        .header("User-Agent", DouyinCrypto.DOUYIN_USER_AGENT)
                        .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    if (cookieHeader.isNotEmpty()) {
                        reqBuilder.header("Cookie", cookieHeader)
                    }
                    val jar = LinkedHashMap<String, String>()
                    httpClient.newCall(reqBuilder.build()).useCancellable { resp ->
                        absorbResponseChainIntoMap(resp, jar)
                    }
                    jar["__ac_nonce"].orEmpty()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    ""
                }
            }
            if (fetchedNonce.isNotEmpty()) {
                val epochSec = clockMs() / 1_000L
                val sig = DouyinCrypto.generateAcSignature(
                    siteHost = "www.douyin.com",
                    acNonce = fetchedNonce,
                    ua = DouyinCrypto.DOUYIN_USER_AGENT,
                    epochSec = epochSec
                )
                cachedWwwAcNonce = fetchedNonce
                cachedWwwAcSignature = sig
                cachedWwwAcAtMs = clockMs()
                return@withLock fetchedNonce to sig
            }
            "" to ""
        }
    }

    internal suspend fun fetchTtwidFromNetwork(
        httpClient: OkHttpClient,
        registerUrl: String = URL_TTWID_REGISTER,
        fallbackHomeUrl: String = URL_LIVE_HOME
    ): String = withContext(Dispatchers.IO) {
        // 1. Primary fast JSON register endpoint (~80ms, HTTP 200)
        val primary = try {
            val req = Request.Builder()
                .url(registerUrl)
                .post(TTWID_REGISTER_JSON.toRequestBody(JSON_MEDIA_TYPE))
                .header("User-Agent", DouyinCrypto.DOUYIN_USER_AGENT)
                .header("Referer", URL_LIVE_HOME)
                .header("Origin", "https://live.douyin.com")
                .header("Accept", "application/json, text/plain, */*")
                .build()
            val jar = LinkedHashMap<String, String>()
            httpClient.newCall(req).useCancellable { resp ->
                absorbResponseChainIntoMap(resp, jar)
                // Consume small response body cleanly to return connection to pool
                val _ = runCatching { resp.body.readBytesLimited(64 * 1024, "Douyin ttwid register") }
            }
            jar["ttwid"].orEmpty()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            ""
        }

        if (primary.isNotEmpty()) return@withContext primary

        // 2. Fallback: GET https://live.douyin.com/ Set-Cookie extraction
        try {
            val req = Request.Builder()
                .url(fallbackHomeUrl)
                .get()
                .header("User-Agent", DouyinCrypto.DOUYIN_USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .build()
            val jar = LinkedHashMap<String, String>()
            httpClient.newCall(req).useCancellable { resp ->
                absorbResponseChainIntoMap(resp, jar)
            }
            jar["ttwid"].orEmpty()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            ""
        }
    }

    private fun isValidHeaderToken(token: String): Boolean =
        token.none { it <= ' ' || it >= '\u007f' || it == ';' || it == '=' }

    private fun isValidCookieValue(value: String): Boolean =
        value.none { it < ' ' && it != '\t' }
}
