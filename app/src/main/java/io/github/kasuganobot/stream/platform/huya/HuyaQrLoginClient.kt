package io.github.kasuganobot.stream.platform.huya

import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.network.useCancellable
import io.github.kasuganobot.stream.core.platform.PlatformAuthStore
import io.github.kasuganobot.stream.core.platform.QrLoginSession
import io.github.kasuganobot.stream.core.platform.QrPollStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.Base64

/**
 * Huya cookie parsing, sanitization, and authentication validation utilities shared across
 * [HuyaQrLoginClient], [HuyaExtractor], and [HuyaAntiCodeSigner].
 */
object HuyaCookieHelper {
    private val UID_KEYS = listOf("yyuid", "udb_uid")
    internal val AUTH_PROOF_KEYS = listOf("udb_biztoken", "udb_cred", "udb_l", "udb_oar", "udb_c")
    private val COOKIE_ATTR_NAMES = setOf(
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
     * Strips CR/LF control characters and normalizes semicolon-delimited cookie pairs.
     */
    fun sanitizeCookieHeader(rawCookie: String?): String {
        if (rawCookie.isNullOrBlank()) return ""
        val parsed = parseCookieMap(rawCookie)
        if (parsed.isEmpty()) return ""
        return formatCookieMap(parsed)
    }

    /**
     * Parses semicolon-separated `k=v` cookie pairs into an insertion-ordered map.
     */
    fun parseCookieMap(rawCookie: String?): LinkedHashMap<String, String> {
        val map = LinkedHashMap<String, String>()
        if (rawCookie.isNullOrBlank()) return map
        val cleaned = rawCookie
            .replace("\r", ";")
            .replace("\n", ";")
            .trim()
            .removePrefix("Cookie:")
            .removePrefix("cookie:")
            .trim()
        for (segment in cleaned.split(';')) {
            val trimmed = segment.trim()
            if (trimmed.isEmpty()) continue
            val eqIdx = trimmed.indexOf('=')
            if (eqIdx <= 0) continue
            val key = trimmed.substring(0, eqIdx).trim()
            if (key.lowercase() in COOKIE_ATTR_NAMES) continue
            val value = trimmed.substring(eqIdx + 1).trim()
            if (key.isNotEmpty() && value.isNotEmpty() && isValidHeaderToken(key) && isValidCookieValue(value)) {
                map[key] = value
            }
        }
        return map
    }

    fun formatCookieMap(cookies: Map<String, String>): String =
        cookies.entries
            .filter { it.key.isNotBlank() && it.value.isNotBlank() }
            .joinToString("; ") { "${it.key}=${it.value}" }

    fun getCookieValue(rawCookie: String?, targetName: String): String? {
        if (rawCookie.isNullOrBlank()) return null
        val map = parseCookieMap(rawCookie)
        map[targetName]?.let { return it }
        return map.entries.firstOrNull { it.key.equals(targetName, ignoreCase = true) }?.value
    }

    /**
     * Extracts 64-bit logged-in Huya UID from `yyuid` or `udb_uid` (`0L` when absent/unauthenticated).
     */
    fun extractLoginUid(rawCookie: String?): Long {
        if (rawCookie.isNullOrBlank()) return 0L
        val map = parseCookieMap(rawCookie)
        for (uidKey in UID_KEYS) {
            val rawVal = map.entries.firstOrNull { it.key.equals(uidKey, ignoreCase = true) }?.value
            val parsed = HuyaTarsCodec.parseFlexLong(rawVal)
            if (parsed > 0L) return parsed
        }
        return 0L
    }

    /**
     * Extracts device `guid` / `udb_guiddata` from cookie string if present.
     */
    fun extractGuid(rawCookie: String?): String {
        if (rawCookie.isNullOrBlank()) return ""
        return getCookieValue(rawCookie, "guid")
            ?: getCookieValue(rawCookie, "udb_guiddata")
            ?: ""
    }

    /**
     * Verifies `(yyuid || udb_uid)` AND `(udb_biztoken || udb_cred || udb_l || udb_oar || udb_c)`.
     * Pure display nickname `udb_n` is intentionally excluded to avoid false-positive login states
     * after business tokens expire or get cleared.
     */
    fun hasAuthenticatedToken(rawCookie: String?): Boolean {
        if (rawCookie.isNullOrBlank()) return false
        val map = parseCookieMap(rawCookie)
        if (map.isEmpty()) return false
        val hasUid = UID_KEYS.any { req ->
            map.entries.any { (k, v) -> k.equals(req, ignoreCase = true) && v.isNotBlank() && v != "0" }
        }
        val hasProof = AUTH_PROOF_KEYS.any { req ->
            map.entries.any { (k, v) -> k.equals(req, ignoreCase = true) && v.isNotBlank() }
        }
        return hasUid && hasProof
    }

    /**
     * Extracts URL-decoded `udb_n` (or `username`) nickname from cookie, or `""` when absent.
     */
    fun extractDecodedNickname(rawCookie: String?): String {
        if (rawCookie.isNullOrBlank()) return ""
        val rawNick = getCookieValue(rawCookie, "udb_n")
            ?: getCookieValue(rawCookie, "username")
            ?: return ""
        return runCatching {
            URLDecoder.decode(rawNick.replace("+", "%2B"), Charsets.UTF_8.name()).trim()
        }.getOrDefault(rawNick.trim())
    }

    /**
     * Extracts a human-readable user summary (decoded `udb_n` nickname or `UID: <uid>`) from cookie.
     */
    fun extractUserSummary(rawCookie: String?): String {
        val decodedNick = extractDecodedNickname(rawCookie)
        if (decodedNick.isNotEmpty()) return decodedNick
        val uid = extractLoginUid(rawCookie)
        return if (uid > 0L) "UID: $uid" else ""
    }

    private fun isValidHeaderToken(token: String): Boolean =
        token.none { it <= ' ' || it >= '\u007f' || it == ';' || it == '=' }

    private fun isValidCookieValue(value: String): Boolean =
        value.none { it < ' ' && it != '\t' }
}

/**
 * Huya 2026 Official Web UDB QR Code Login protocol client (`https://udblgn.huya.com`, `appId = "5002"`):
 * 1. `POST /qrLgn/getQrId` (`uri = "70001"`) -> allocates `qrId`
 * 2. `GET /qrLgn/getQrImg?k=<urlEncodedQrId>&appId=5002` -> downloads official QR PNG bytes -> `data:image/png;base64,...`
 * 3. `POST /qrLgn/tryQrLogin` (`uri = "70003"`) -> polls scan stage (`0/4` waiting, `1` scanned, `2/3` confirmed, `5..7` expired)
 *    and harvests cross-domain `Set-Cookie` headers across trusted `*.huya.com` / `*.yy.com` seed URLs in `data.domainUrlList`.
 */
class HuyaQrLoginClient(
    private val httpClient: OkHttpClient = NetworkClientFactory.apiClient,
    private val authStore: PlatformAuthStore? = null,
    private val baseUrl: String = DEFAULT_UDB_BASE_URL,
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    private val sessionLock = Any()
    private val sessions = LinkedHashMap<String, QrSessionState>()

    internal class QrSessionState(
        val pollKey: String,
        val qrId: String,
        val guid: String,
        val createdAtMs: Long,
        initialCookies: Map<String, String>
    ) {
        private val cookieMap = LinkedHashMap<String, String>(initialCookies)

        @Synchronized
        fun absorbSetCookieHeaders(headers: Headers) {
            for (rawHeader in headers.values("Set-Cookie")) {
                absorbSingleSetCookie(rawHeader, cookieMap)
            }
        }

        @Synchronized
        fun absorbResponseChainCookies(response: Response) {
            val chain = generateSequence(response) { it.priorResponse }.toList().asReversed()
            for (hop in chain) {
                for (rawHeader in hop.headers.values("Set-Cookie")) {
                    absorbSingleSetCookie(rawHeader, cookieMap)
                }
            }
        }

        @Synchronized
        fun putCookieIfAbsentOrOverwrite(name: String, value: String, overwrite: Boolean = true) {
            if (name.isBlank() || value.isBlank()) return
            if (overwrite || !cookieMap.containsKey(name)) {
                cookieMap[name] = value
            }
        }

        @Synchronized
        fun getCookie(name: String): String? =
            cookieMap[name] ?: cookieMap.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

        @Synchronized
        fun buildCookieHeader(): String = HuyaCookieHelper.formatCookieMap(cookieMap)

        @Synchronized
        fun snapshotCookies(): Map<String, String> = LinkedHashMap(cookieMap)
    }

    suspend fun createQrLoginSession(): Result<QrLoginSession> = runCatchingSuspend {
        val now = clockMs()
        evictStaleSessions(now)

        val guid = generateRandomHex(32)
        val pollKey = generateRandomHex(32)
        val tempCookies = LinkedHashMap<String, String>()

        // Step 1: POST /qrLgn/getQrId (uri = 70001)
        val getQrIdPayload = buildUdbEnvelopeJson(
            uri = URI_GET_QR_ID,
            guid = guid,
            sdid = "",
            requestIdMs = now,
            data = buildJsonObject {
                put("behavior", "")
                put("page", HUYA_WEB_PAGE)
            }
        )

        val getQrIdUrl = "${baseUrl.trimEnd('/')}/qrLgn/getQrId"
        val getQrIdReq = buildUdbPostRequest(
            url = getQrIdUrl,
            jsonBody = getQrIdPayload,
            cookieHeader = HuyaCookieHelper.formatCookieMap(tempCookies)
        )

        val getQrIdBodyText = withContext(Dispatchers.IO) {
            httpClient.newCall(getQrIdReq).useCancellable { resp ->
                absorbResponseChainIntoMap(resp, tempCookies)
                if (!resp.isSuccessful) {
                    throw IOException("虎牙获取二维码 ID 失败 (HTTP ${resp.code})")
                }
                readBoundedUtf8(resp, "getQrId")
            }
        }

        val qrIdRoot = jsonParser.parseToJsonElement(getQrIdBodyText).jsonObject
        val returnCode = parseReturnCode(qrIdRoot)
        if (returnCode != 0L) {
            val errMsg = parseErrorMessage(qrIdRoot, "虎牙二维码服务返回错误 ($returnCode)")
            throw IOException(errMsg)
        }
        val qrDataObj = qrIdRoot["data"] as? JsonObject
            ?: throw IOException("虎牙二维码接口缺少 data 字段")
        val qrId = HuyaTarsCodec.parseFlexString(qrDataObj["qrId"])
            .ifBlank { HuyaTarsCodec.parseFlexString(qrDataObj["qr_id"]) }
            .trim()
        if (qrId.isEmpty() || qrId.length > MAX_QR_ID_LENGTH) {
            throw IOException("虎牙二维码接口返回的 qrId 无效")
        }

        // Step 2: GET /qrLgn/getQrImg?k=<urlEncodedQrId>&appId=5002
        val encodedQrId = URLEncoder.encode(qrId, Charsets.UTF_8.name())
        val getQrImgUrl = "${baseUrl.trimEnd('/')}/qrLgn/getQrImg?k=$encodedQrId&appId=$UDB_APP_ID"
        val getQrImgReqBuilder = Request.Builder()
            .url(getQrImgUrl)
            .get()
            .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
            .header("Origin", HUYA_WEB_ORIGIN)
            .header("Referer", HUYA_WEB_PAGE)
            .header("Accept", "image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8")
            .header("Accept-Language", ACCEPT_LANGUAGE_ZH)

        val preImgCookie = HuyaCookieHelper.formatCookieMap(tempCookies)
        if (preImgCookie.isNotEmpty()) {
            getQrImgReqBuilder.header("Cookie", preImgCookie)
        }

        val pngBytes = withContext(Dispatchers.IO) {
            httpClient.newCall(getQrImgReqBuilder.build()).useCancellable { resp ->
                absorbResponseChainIntoMap(resp, tempCookies)
                if (!resp.isSuccessful) {
                    throw IOException("虎牙下载二维码图片失败 (HTTP ${resp.code})")
                }
                val bytes = resp.body.bytes()
                if (bytes.size > MAX_RESPONSE_BYTES) {
                    throw IOException("虎牙二维码图片体积异常 (${bytes.size} bytes)")
                }
                bytes
            }
        }

        if (!hasPngSignature(pngBytes)) {
            throw IOException("虎牙二维码图片不是有效 PNG 格式")
        }

        val base64Png = Base64.getEncoder().encodeToString(pngBytes)
        val dataUri = "$DATA_URI_PNG_PREFIX$base64Png"

        val sessionState = QrSessionState(
            pollKey = pollKey,
            qrId = qrId,
            guid = guid,
            createdAtMs = now,
            initialCookies = tempCookies
        )
        storeSession(sessionState, now)

        QrLoginSession(
            platform = Platform.HUYA,
            qrContentUrl = dataUri,
            pollKey = pollKey
        )
    }

    suspend fun pollQrLoginSession(session: QrLoginSession): Result<QrPollStatus> = runCatchingSuspend {
        val now = clockMs()
        evictStaleSessions(now)

        val pollKey = session.pollKey.trim()
        val state = getSession(pollKey)
            ?: return@runCatchingSuspend QrPollStatus.Expired(EXPIRED_MESSAGE)

        val sdid = state.getCookie("sdid").orEmpty()
        val tryPayload = buildUdbEnvelopeJson(
            uri = URI_TRY_QR_LOGIN,
            guid = state.guid,
            sdid = sdid,
            requestIdMs = now,
            data = buildJsonObject {
                put("qrId", state.qrId)
                put("remember", "1")
                put("behavior", "")
                put("page", HUYA_WEB_PAGE)
            }
        )

        val tryUrl = "${baseUrl.trimEnd('/')}/qrLgn/tryQrLogin"
        val tryReq = buildUdbPostRequest(
            url = tryUrl,
            jsonBody = tryPayload,
            cookieHeader = state.buildCookieHeader()
        )

        val tryBodyText = withContext(Dispatchers.IO) {
            httpClient.newCall(tryReq).useCancellable { resp ->
                state.absorbResponseChainCookies(resp)
                if (!resp.isSuccessful) {
                    throw IOException("虎牙轮询扫码状态失败 (HTTP ${resp.code})")
                }
                readBoundedUtf8(resp, "tryQrLogin")
            }
        }

        val root = jsonParser.parseToJsonElement(tryBodyText).jsonObject
        val returnCode = parseReturnCode(root)
        if (returnCode != 0L) {
            removeSession(pollKey)
            return@runCatchingSuspend QrPollStatus.Expired(EXPIRED_MESSAGE)
        }

        val dataObj = root["data"] as? JsonObject
            ?: return@runCatchingSuspend QrPollStatus.Error("虎牙扫码状态响应缺少 data 字段")
        val stage = parseStage(dataObj["stage"])

        when (stage) {
            0, 4 -> QrPollStatus.WaitingScan
            1, 10 -> QrPollStatus.ScannedWaitingConfirm
            2, 3 -> completeConfirmedLogin(pollKey, state, dataObj)
            in 5..7 -> {
                removeSession(pollKey)
                QrPollStatus.Expired(EXPIRED_MESSAGE)
            }
            8 -> {
                removeSession(pollKey)
                QrPollStatus.Error("扫码账号状态异常，请更换账号后重试")
            }
            else -> QrPollStatus.Error("虎牙扫码状态异常 (stage=$stage)，请点击刷新重试")
        }
    }

    internal fun activeSessionCountForTest(): Int {
        synchronized(sessionLock) {
            return sessions.size
        }
    }

    private suspend fun completeConfirmedLogin(
        pollKey: String,
        state: QrSessionState,
        dataObj: JsonObject
    ): QrPollStatus {
        val domainUrls = extractTrustedDomainUrls(
            rawList = dataObj["domainUrlList"],
            fallbackOrigin = baseUrl
        )

        // Visit each trusted *.huya.com / *.yy.com seed URL to harvest Set-Cookie headers
        withContext(Dispatchers.IO) {
            for (seedUrl in domainUrls) {
                val _ = runCatching {
                    val reqBuilder = Request.Builder()
                        .url(seedUrl)
                        .get()
                        .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                        .header("Referer", HUYA_WEB_PAGE)
                        .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                        .header("Accept-Language", ACCEPT_LANGUAGE_ZH)

                    val currentCookie = state.buildCookieHeader()
                    if (currentCookie.isNotEmpty()) {
                        reqBuilder.header("Cookie", currentCookie)
                    }

                    httpClient.newCall(reqBuilder.build()).useCancellable { resp ->
                        state.absorbResponseChainCookies(resp)
                    }
                }
            }
        }

        // Fallback A: UDB web callback when loginTime + sign are provided and auth cookies not yet seeded
        if (!HuyaCookieHelper.hasAuthenticatedToken(state.buildCookieHeader())) {
            val loginTime = HuyaTarsCodec.parseFlexString(dataObj["loginTime"]).trim()
            val sign = HuyaTarsCodec.parseFlexString(dataObj["sign"]).trim()
            if (loginTime.isNotEmpty() && sign.isNotEmpty()) {
                val callbackUrl = URL_HUYA_CALLBACK.toHttpUrl().newBuilder()
                    .addQueryParameter("loginTime", loginTime)
                    .addQueryParameter("sign", sign)
                    .addQueryParameter("callback", "cb")
                    .build()
                withContext(Dispatchers.IO) {
                    val _ = runCatching {
                        val reqBuilder = Request.Builder()
                            .url(callbackUrl)
                            .get()
                            .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                            .header("Referer", HUYA_WEB_PAGE)
                            .header("Origin", HUYA_WEB_ORIGIN)
                        val ck = state.buildCookieHeader()
                        if (ck.isNotEmpty()) reqBuilder.header("Cookie", ck)
                        httpClient.newCall(reqBuilder.build()).useCancellable { resp ->
                            state.absorbResponseChainCookies(resp)
                        }
                    }
                }
            }
        }

        // Fallback B: Mobile App quick-login ticket fields (uid + biztoken directly in data)
        val quickUid = HuyaTarsCodec.parseFlexString(dataObj["uid"]).trim()
        val quickBizToken = HuyaTarsCodec.parseFlexString(dataObj["biztoken"])
            .ifBlank { HuyaTarsCodec.parseFlexString(dataObj["udb_biztoken"]) }
            .trim()
        if (quickUid.isNotEmpty() && quickUid != "0" && quickBizToken.isNotEmpty()) {
            state.putCookieIfAbsentOrOverwrite("udb_uid", quickUid, overwrite = false)
            state.putCookieIfAbsentOrOverwrite("yyuid", quickUid, overwrite = false)
            state.putCookieIfAbsentOrOverwrite("udb_biztoken", quickBizToken, overwrite = false)
            val passport = HuyaTarsCodec.parseFlexString(dataObj["passport"]).trim()
            if (passport.isNotEmpty()) {
                state.putCookieIfAbsentOrOverwrite("udb_passport", passport, overwrite = false)
            }
        }

        val mergedCookie = state.buildCookieHeader()
        if (!HuyaCookieHelper.hasAuthenticatedToken(mergedCookie)) {
            removeSession(pollKey)
            return QrPollStatus.Error("虎牙登录已确认，但未获取到有效 Cookie，请刷新二维码重试")
        }

        val userSummary = firstNonBlank(
            HuyaTarsCodec.parseFlexString(dataObj["userNick"]),
            HuyaTarsCodec.parseFlexString(dataObj["nick"]),
            HuyaTarsCodec.parseFlexString(dataObj["userName"]),
            HuyaCookieHelper.extractUserSummary(mergedCookie)
        )

        removeSession(pollKey)
        authStore?.setCookie(Platform.HUYA, mergedCookie)
        return QrPollStatus.Success(cookie = mergedCookie, userSummary = userSummary)
    }

    private fun storeSession(state: QrSessionState, nowMs: Long) {
        synchronized(sessionLock) {
            evictStaleSessionsLocked(nowMs)
            sessions[state.pollKey] = state
            while (sessions.size > MAX_ACTIVE_SESSIONS) {
                val eldestKey = sessions.keys.firstOrNull() ?: break
                sessions.remove(eldestKey)
            }
        }
    }

    private fun getSession(pollKey: String): QrSessionState? {
        if (pollKey.isEmpty()) return null
        synchronized(sessionLock) {
            return sessions[pollKey]
        }
    }

    private fun removeSession(pollKey: String) {
        synchronized(sessionLock) {
            sessions.remove(pollKey)
        }
    }

    private fun evictStaleSessions(nowMs: Long) {
        synchronized(sessionLock) {
            evictStaleSessionsLocked(nowMs)
        }
    }

    private fun evictStaleSessionsLocked(nowMs: Long) {
        val iterator = sessions.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (nowMs - entry.value.createdAtMs > SESSION_TTL_MS) {
                iterator.remove()
            }
        }
    }

    private fun buildUdbPostRequest(
        url: String,
        jsonBody: String,
        cookieHeader: String
    ): Request {
        val builder = Request.Builder()
            .url(url)
            .post(jsonBody.toRequestBody(JSON_UTF8_MEDIA_TYPE))
            .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
            .header("Origin", HUYA_WEB_ORIGIN)
            .header("Referer", HUYA_WEB_PAGE)
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", ACCEPT_LANGUAGE_ZH)
            .header("Content-Type", "application/json;charset=UTF-8")

        if (cookieHeader.isNotEmpty()) {
            builder.header("Cookie", cookieHeader)
        }
        return builder.build()
    }

    private suspend inline fun <T> runCatchingSuspend(crossinline block: suspend () -> T): Result<T> {
        return try {
            Result.success(block())
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    companion object {
        const val DEFAULT_UDB_BASE_URL = "https://udblgn.huya.com"
        const val HUYA_WEB_ORIGIN = "https://www.huya.com"
        const val HUYA_WEB_PAGE = "https://www.huya.com/"
        const val UDB_APP_ID = "5002"
        const val UDB_VERSION = "2.6"
        const val UDB_LCID = "2052"
        const val UDB_BY_PASS = "3"
        const val URI_GET_QR_ID = "70001"
        const val URI_TRY_QR_LOGIN = "70003"
        const val DATA_URI_PNG_PREFIX = "data:image/png;base64,"
        const val EXPIRED_MESSAGE = "虎牙二维码已过期，请点击刷新"

        internal const val SESSION_TTL_MS = 15 * 60 * 1000L
        private const val MAX_ACTIVE_SESSIONS = 32
        private const val MAX_QR_ID_LENGTH = 128
        private const val MAX_DOMAIN_URLS = 16
        private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
        private const val ACCEPT_LANGUAGE_ZH = "zh-CN,zh;q=0.9,en;q=0.8"
        private const val URL_HUYA_CALLBACK =
            "https://l.huya.com/udb_web/udbport2.php?m=HuyaLogin&do=huyaCallback"

        private val JSON_UTF8_MEDIA_TYPE = "application/json;charset=UTF-8".toMediaType()
        private val TRUSTED_DOMAIN_SUFFIXES = listOf("huya.com", "yy.com")
        private val secureRandom = SecureRandom()

        private val jsonParser = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        internal fun buildUdbEnvelopeJson(
            uri: String,
            guid: String,
            sdid: String,
            requestIdMs: Long,
            data: JsonObject
        ): String = buildJsonObject {
            put("uri", uri)
            put("version", UDB_VERSION)
            put("context", "WB-$guid--")
            put("appId", UDB_APP_ID)
            put("sdid", sdid)
            put("smid", "")
            put("lcid", UDB_LCID)
            put("byPass", UDB_BY_PASS)
            put("requestId", requestIdMs.toString())
            put("authId", "")
            put("data", data)
        }.toString()

        internal fun hasPngSignature(bytes: ByteArray): Boolean {
            return bytes.size >= 4 &&
                bytes[0] == 0x89.toByte() &&
                bytes[1] == 0x50.toByte() && // 'P'
                bytes[2] == 0x4E.toByte() && // 'N'
                bytes[3] == 0x47.toByte() // 'G'
        }

        internal fun absorbResponseChainIntoMap(
            response: Response,
            targetMap: MutableMap<String, String>
        ) {
            val chain = generateSequence(response) { it.priorResponse }.toList().asReversed()
            for (hop in chain) {
                for (rawHeader in hop.headers.values("Set-Cookie")) {
                    absorbSingleSetCookie(rawHeader, targetMap)
                }
            }
        }

        internal fun absorbSingleSetCookie(
            rawSetCookie: String,
            targetMap: MutableMap<String, String>
        ) {
            val segments = rawSetCookie.split(';')
            val nameValue = segments.firstOrNull()?.trim().orEmpty()
            val eqIdx = nameValue.indexOf('=')
            if (eqIdx <= 0) return

            val name = nameValue.substring(0, eqIdx).trim()
            val value = nameValue.substring(eqIdx + 1).trim()
            if (name.isEmpty() || name.any { it <= ' ' || it >= '\u007f' }) return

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
            } else if (value.none { it == '\r' || it == '\n' }) {
                targetMap[name] = value
            }
        }

        /**
         * Extracts up to [MAX_DOMAIN_URLS] trusted HTTPS `*.huya.com` / `*.yy.com` URLs from
         * `data.domainUrlList`, supporting both JSON string arrays and JSON object arrays.
         */
        internal fun extractTrustedDomainUrls(
            rawList: JsonElement?,
            fallbackOrigin: String = DEFAULT_UDB_BASE_URL
        ): List<String> {
            val array = rawList as? JsonArray ?: return emptyList()
            val baseHttpUrl = fallbackOrigin.toHttpUrlOrNull()
            val resolved = LinkedHashSet<String>()

            for (elem in array) {
                if (resolved.size >= MAX_DOMAIN_URLS) break
                val candidates: List<String> = when (elem) {
                    is JsonPrimitive -> listOf(elem.content.trim())
                    is JsonObject -> {
                        val preferred = listOfNotNull(
                            (elem["url"] as? JsonPrimitive)?.content,
                            (elem["domainUrl"] as? JsonPrimitive)?.content,
                            (elem["href"] as? JsonPrimitive)?.content
                        )
                        val allStrings = elem.values.mapNotNull { v ->
                            (v as? JsonPrimitive)?.takeIf { it.isString }?.content
                        }
                        (preferred + allStrings).map { it.trim() }
                    }
                    else -> emptyList()
                }

                for (rawCandidate in candidates) {
                    if (rawCandidate.isEmpty() || rawCandidate.length > 2048) continue
                    val parsedUrl = resolveCandidateHttpUrl(rawCandidate, baseHttpUrl) ?: continue
                    if (isTrustedHuyaOrYyHttpsUrl(parsedUrl)) {
                        resolved.add(parsedUrl.toString())
                        break
                    }
                }
            }
            return resolved.toList()
        }

        internal fun isTrustedHuyaOrYyHttpsUrl(url: HttpUrl): Boolean {
            if (!url.scheme.equals("https", ignoreCase = true)) return false
            val host = url.host.lowercase()
            return TRUSTED_DOMAIN_SUFFIXES.any { suffix ->
                host == suffix || host.endsWith(".$suffix")
            }
        }

        private fun resolveCandidateHttpUrl(raw: String, baseHttpUrl: HttpUrl?): HttpUrl? {
            if (raw.startsWith("//")) {
                return "https:$raw".toHttpUrlOrNull()
            }
            if (raw.startsWith("https://", ignoreCase = true) || raw.startsWith("http://", ignoreCase = true)) {
                return raw.toHttpUrlOrNull()
            }
            if (raw.startsWith("/")) {
                return baseHttpUrl?.resolve(raw)
            }
            return null
        }

        private fun parseReturnCode(root: JsonObject): Long {
            val raw = root["returnCode"] ?: root["return_code"] ?: return -1L
            return when (raw) {
                is JsonPrimitive -> raw.content.trim().toLongOrNull() ?: -1L
                else -> -1L
            }
        }

        private fun parseStage(element: JsonElement?): Int {
            val prim = element as? JsonPrimitive ?: return -1
            return prim.content.trim().toIntOrNull() ?: -1
        }

        private fun parseErrorMessage(root: JsonObject, fallback: String): String {
            return firstNonBlank(
                HuyaTarsCodec.parseFlexString(root["description"]),
                HuyaTarsCodec.parseFlexString(root["message"]),
                fallback
            )
        }

        private fun readBoundedUtf8(resp: Response, tag: String): String {
            val bytes = resp.body.bytes()
            if (bytes.size > MAX_RESPONSE_BYTES) {
                throw IOException("虎牙 $tag 响应体积超限 (${bytes.size} bytes)")
            }
            return String(bytes, Charsets.UTF_8)
        }

        private fun generateRandomHex(length: Int): String {
            val byteCount = (length + 1) / 2
            val bytes = ByteArray(byteCount)
            secureRandom.nextBytes(bytes)
            val sb = StringBuilder(byteCount * 2)
            for (b in bytes) {
                sb.append(String.format("%02x", b))
            }
            return sb.substring(0, length)
        }

        private fun firstNonBlank(vararg values: String): String =
            values.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    }
}
