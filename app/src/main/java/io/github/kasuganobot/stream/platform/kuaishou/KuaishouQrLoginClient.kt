package io.github.kasuganobot.stream.platform.kuaishou

import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.network.useCancellable
import io.github.kasuganobot.stream.core.platform.PlatformAuthStore
import io.github.kasuganobot.stream.core.platform.QrLoginSession
import io.github.kasuganobot.stream.core.platform.QrPollStatus
import io.github.kasuganobot.stream.platform.kuaishou.KuaishouInitialStateParser.intOrNull
import io.github.kasuganobot.stream.platform.kuaishou.KuaishouInitialStateParser.longOrNull
import io.github.kasuganobot.stream.platform.kuaishou.KuaishouInitialStateParser.stringOrEmpty
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Official Kuaishou Web SSO QR Code Login client (`https://id.kuaishou.com`, `sid=kuaishou.live.web`):
 * 1. `POST /rest/c/infra/ks/qr/start` -> allocates `qrLoginToken`, `qrLoginSignature`, `imageData` / `qrUrl`
 * 2. `POST /rest/c/infra/ks/qr/scanResult` -> 4s long-poll (`Timeout -> WaitingScan`, `1 -> ScannedWaitingConfirm`, `707 -> Expired`)
 * 3. `POST /rest/c/infra/ks/qr/acceptResult` -> 4s long-poll (`Timeout -> ScannedWaitingConfirm`, `1 -> qrToken`, `707/711/712 -> Expired`)
 * 4. `POST /pass/kuaishou/login/qr/callback` + trusted `stsUrl` / 2-hop `passToken -> /rest/infra/sts` + `live.kuaishou.com/`
 *    cookie exchange -> harvests `kuaishou.live.web_st`, `kuaishou.live.web_ph`, `passToken`, `userId`, `did`, `clientid`, `kpn`.
 */
class KuaishouQrLoginClient(
    private val httpClient: OkHttpClient = NetworkClientFactory.apiClient,
    private val authStore: PlatformAuthStore? = null,
    private val idBaseUrl: String = DEFAULT_ID_BASE_URL,
    private val liveBaseUrl: String = DEFAULT_LIVE_BASE_URL,
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    private val longPollClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .callTimeout(LONG_POLL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(LONG_POLL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    private val noRedirectClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private val sessionLock = Any()
    private val sessions = LinkedHashMap<String, QrSessionState>()

    internal class QrSessionState(
        val pollKey: String,
        val qrLoginToken: String,
        val qrLoginSignature: String,
        val createdAtMs: Long,
        val expireTimeMs: Long,
        initialCookies: Map<String, String>
    ) {
        @Volatile
        var isScanned: Boolean = false

        private val cookieMap = LinkedHashMap<String, String>(initialCookies)

        @Synchronized
        fun absorbSetCookieHeaders(headers: Headers) {
            KuaishouCookieHelper.absorbSetCookieHeaders(headers, cookieMap)
        }

        @Synchronized
        fun absorbResponseChainCookies(response: Response) {
            KuaishouCookieHelper.absorbResponseChainCookies(response, cookieMap)
        }

        @Synchronized
        fun putCookie(name: String, value: String, overwrite: Boolean = true) {
            val cleanName = name.trim()
            val cleanVal = value.trim()
            if (cleanName.isEmpty() || cleanVal.isEmpty()) return
            if (overwrite || !cookieMap.containsKey(cleanName)) {
                cookieMap[cleanName] = cleanVal
            }
        }

        @Synchronized
        fun getCookie(name: String): String? =
            cookieMap[name] ?: cookieMap.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

        @Synchronized
        fun buildCookieHeader(): String = KuaishouCookieHelper.formatCookieMap(cookieMap)

        @Synchronized
        fun snapshotCookies(): Map<String, String> = LinkedHashMap(cookieMap)
    }

    suspend fun createQrLoginSession(): Result<QrLoginSession> = runCatchingSuspend {
        val now = clockMs()
        evictStaleSessions(now)

        val (did, didv) = KuaishouCookieHelper.generateSyntheticDidPair(now)
        val pollKey = KuaishouCookieHelper.generateRandomHex(32)
        val initialCookies = LinkedHashMap<String, String>().apply {
            put("did", did)
            put("didv", didv)
        }

        val startUrl = "${idBaseUrl.trimEnd('/')}/rest/c/infra/ks/qr/start"
        val startReq = buildFormPostRequest(
            url = startUrl,
            formBody = "sid=$SID_KUAISHOU_LIVE_WEB",
            cookieHeader = KuaishouCookieHelper.formatCookieMap(initialCookies)
        )

        val startBodyText = withContext(Dispatchers.IO) {
            httpClient.newCall(startReq).useCancellable { resp ->
                KuaishouCookieHelper.absorbResponseChainCookies(resp, initialCookies)
                if (!resp.isSuccessful) {
                    throw IOException("快手获取登录二维码失败 (HTTP ${resp.code})")
                }
                readBoundedUtf8(resp, "qr/start")
            }
        }

        val root = KuaishouInitialStateParser.lenientJson.parseToJsonElement(startBodyText).jsonObject
        val result = root.intOrNull("result") ?: -1
        if (result != 1) {
            val errMsg = root.stringOrEmpty("error_msg")
                .ifBlank { root.stringOrEmpty("message") }
                .ifBlank { "快手二维码服务返回错误 (result=$result)" }
            throw IOException(errMsg)
        }

        val qrLoginToken = root.stringOrEmpty("qrLoginToken").trim()
        val qrLoginSignature = root.stringOrEmpty("qrLoginSignature").trim()
        if (qrLoginToken.isEmpty() || qrLoginSignature.isEmpty()) {
            throw IOException("快手二维码接口缺少 qrLoginToken 或 qrLoginSignature")
        }

        val rawExpire = root.longOrNull("expireTime") ?: 0L
        val expireTimeMs = when {
            rawExpire <= 0L -> now + DEFAULT_QR_VALIDITY_MS
            rawExpire < 10_000_000_000L -> rawExpire * 1000L
            else -> rawExpire
        }

        val imageDataRaw = root.stringOrEmpty("imageData").trim()
        val qrUrlRaw = root.stringOrEmpty("qrUrl").trim()
        val qrContentUrl = buildQrContentUrl(imageDataRaw, qrUrlRaw)

        val state = QrSessionState(
            pollKey = pollKey,
            qrLoginToken = qrLoginToken,
            qrLoginSignature = qrLoginSignature,
            createdAtMs = now,
            expireTimeMs = expireTimeMs,
            initialCookies = initialCookies
        )
        storeSession(state, now)

        QrLoginSession(
            platform = Platform.KUAISHOU,
            qrContentUrl = qrContentUrl,
            pollKey = pollKey
        )
    }

    suspend fun pollQrLoginSession(session: QrLoginSession): Result<QrPollStatus> = runCatchingSuspend {
        val now = clockMs()
        evictStaleSessions(now)

        val pollKey = session.pollKey.trim()
        val state = getSession(pollKey)
            ?: return@runCatchingSuspend QrPollStatus.Expired(EXPIRED_MESSAGE)

        if (now >= state.expireTimeMs) {
            removeSession(pollKey)
            return@runCatchingSuspend QrPollStatus.Expired(EXPIRED_MESSAGE)
        }

        if (!state.isScanned) {
            pollScanStage(pollKey, state)
        } else {
            pollAcceptStage(pollKey, state)
        }
    }

    internal fun activeSessionCountForTest(): Int {
        synchronized(sessionLock) {
            return sessions.size
        }
    }

    private suspend fun pollScanStage(pollKey: String, state: QrSessionState): QrPollStatus {
        val scanUrl = "${idBaseUrl.trimEnd('/')}/rest/c/infra/ks/qr/scanResult"
        val formBody = buildString {
            append("qrLoginToken=").append(urlEncode(state.qrLoginToken))
            append("&qrLoginSignature=").append(urlEncode(state.qrLoginSignature))
        }
        val req = buildFormPostRequest(
            url = scanUrl,
            formBody = formBody,
            cookieHeader = state.buildCookieHeader()
        )

        val bodyText = try {
            withContext(Dispatchers.IO) {
                longPollClient.newCall(req).useCancellable { resp ->
                    state.absorbResponseChainCookies(resp)
                    if (!resp.isSuccessful) {
                        throw IOException("快手扫码状态查询失败 (HTTP ${resp.code})")
                    }
                    readBoundedUtf8(resp, "qr/scanResult")
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (timeout: Throwable) {
            currentCoroutineContext().ensureActive()
            if (isLongPollTimeout(timeout)) {
                return QrPollStatus.WaitingScan
            }
            throw timeout
        }

        val root = KuaishouInitialStateParser.lenientJson.parseToJsonElement(bodyText).jsonObject
        val result = root.intOrNull("result") ?: -1
        return when (result) {
            1 -> {
                state.isScanned = true
                QrPollStatus.ScannedWaitingConfirm
            }
            0, 706 -> QrPollStatus.WaitingScan
            707, 711, 712 -> {
                removeSession(pollKey)
                val msg = root.stringOrEmpty("error_msg").ifBlank { EXPIRED_MESSAGE }
                QrPollStatus.Expired(msg)
            }
            else -> {
                val msg = root.stringOrEmpty("error_msg")
                    .ifBlank { "快手扫码状态异常 (result=$result)" }
                QrPollStatus.Error(msg)
            }
        }
    }

    private suspend fun pollAcceptStage(pollKey: String, state: QrSessionState): QrPollStatus {
        val acceptUrl = "${idBaseUrl.trimEnd('/')}/rest/c/infra/ks/qr/acceptResult"
        val formBody = buildString {
            append("qrLoginToken=").append(urlEncode(state.qrLoginToken))
            append("&qrLoginSignature=").append(urlEncode(state.qrLoginSignature))
            append("&sid=").append(SID_KUAISHOU_LIVE_WEB)
        }
        val req = buildFormPostRequest(
            url = acceptUrl,
            formBody = formBody,
            cookieHeader = state.buildCookieHeader()
        )

        val bodyText = try {
            withContext(Dispatchers.IO) {
                longPollClient.newCall(req).useCancellable { resp ->
                    state.absorbResponseChainCookies(resp)
                    if (!resp.isSuccessful) {
                        throw IOException("快手确认状态查询失败 (HTTP ${resp.code})")
                    }
                    readBoundedUtf8(resp, "qr/acceptResult")
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (timeout: Throwable) {
            currentCoroutineContext().ensureActive()
            if (isLongPollTimeout(timeout)) {
                return QrPollStatus.ScannedWaitingConfirm
            }
            throw timeout
        }

        val root = KuaishouInitialStateParser.lenientJson.parseToJsonElement(bodyText).jsonObject
        val result = root.intOrNull("result") ?: -1
        return when (result) {
            1 -> {
                val qrToken = root.stringOrEmpty("qrToken").trim()
                if (qrToken.isEmpty()) {
                    removeSession(pollKey)
                    QrPollStatus.Error("快手扫码确认成功但缺少 qrToken")
                } else {
                    completeLogin(pollKey, state, qrToken)
                }
            }
            0, 706 -> QrPollStatus.ScannedWaitingConfirm
            707 -> {
                removeSession(pollKey)
                QrPollStatus.Expired(root.stringOrEmpty("error_msg").ifBlank { EXPIRED_MESSAGE })
            }
            711, 712 -> {
                removeSession(pollKey)
                QrPollStatus.Expired(root.stringOrEmpty("error_msg").ifBlank { "已在手机端取消登录" })
            }
            else -> {
                val msg = root.stringOrEmpty("error_msg")
                    .ifBlank { "快手扫码确认失败 (result=$result)" }
                QrPollStatus.Error(msg)
            }
        }
    }

    private suspend fun completeLogin(
        pollKey: String,
        state: QrSessionState,
        qrToken: String
    ): QrPollStatus {
        val callbackUrl = "${idBaseUrl.trimEnd('/')}/pass/kuaishou/login/qr/callback"
        val callbackBody = "qrToken=${urlEncode(qrToken)}&sid=$SID_KUAISHOU_LIVE_WEB"
        val callbackReq = buildFormPostRequest(
            url = callbackUrl,
            formBody = callbackBody,
            cookieHeader = state.buildCookieHeader()
        )

        val callbackText = withContext(Dispatchers.IO) {
            httpClient.newCall(callbackReq).useCancellable { resp ->
                state.absorbResponseChainCookies(resp)
                if (!resp.isSuccessful) {
                    throw IOException("快手登录回调失败 (HTTP ${resp.code})")
                }
                readBoundedUtf8(resp, "qr/callback")
            }
        }

        val callbackJson = KuaishouInitialStateParser.lenientJson
            .parseToJsonElement(callbackText).jsonObject
        val cbResult = callbackJson.intOrNull("result") ?: -1
        if (cbResult != 1) {
            removeSession(pollKey)
            val errMsg = callbackJson.stringOrEmpty("error_msg")
                .ifBlank { "快手登录票据交换失败 (result=$cbResult)" }
            return QrPollStatus.Error(errMsg)
        }

        absorbCallbackJsonTokens(callbackJson, state)

        // Step 4a: Follow trusted stsUrl if returned by qr/callback
        val stsUrl = callbackJson.stringOrEmpty("stsUrl").trim()
        if (stsUrl.isNotEmpty() && isTrustedStsUrl(stsUrl)) {
            followTrustedCookieRedirectChain(stsUrl, state)
        }

        // Step 4b: 2-hop passToken -> live.kuaishou.com/rest/infra/sts exchange to mint kuaishou.live.web_st & _ph
        val hasLivePh = !state.getCookie("kuaishou.live.web_ph").isNullOrBlank()
        val hasLiveSt = !state.getCookie("kuaishou.live.web_st").isNullOrBlank()
        val hasPassToken = !state.getCookie("passToken").isNullOrBlank()
        if ((!hasLivePh || !hasLiveSt) && hasPassToken) {
            val liveRoot = "${liveBaseUrl.trimEnd('/')}/"
            val stsTarget = "${liveBaseUrl.trimEnd('/')}/rest/infra/sts" +
                "?followUrl=${urlEncode(liveRoot)}&setRootDomain=false"
            val passTokenExchangeUrl = "${idBaseUrl.trimEnd('/')}/pass/kuaishou/login/passToken" +
                "?callback=${urlEncode(stsTarget)}&sid=$SID_KUAISHOU_LIVE_WEB"
            followTrustedCookieRedirectChain(passTokenExchangeUrl, state)
        }

        // Step 4c: Visit live.kuaishou.com/ to ensure live-domain cookies (did, clientid, client_key, kpn, bfb1s)
        followTrustedCookieRedirectChain("${liveBaseUrl.trimEnd('/')}/", state, maxHops = 2)

        val mergedCookie = state.buildCookieHeader()
        if (!KuaishouCookieHelper.hasAuthenticatedToken(mergedCookie)) {
            removeSession(pollKey)
            return QrPollStatus.Error("快手扫码已确认，但未获取到有效会话 Cookie，请重试")
        }

        val jsonNick = callbackJson.stringOrEmpty("userName")
            .ifBlank { callbackJson.stringOrEmpty("nickName") }
            .trim()
        val userSummary = jsonNick.ifBlank {
            KuaishouCookieHelper.extractUserSummary(mergedCookie)
        }

        removeSession(pollKey)
        authStore?.setCookie(Platform.KUAISHOU, mergedCookie)
        return QrPollStatus.Success(cookie = mergedCookie, userSummary = userSummary)
    }

    private fun absorbCallbackJsonTokens(callbackJson: JsonObject, state: QrSessionState) {
        for (explicitKey in CALLBACK_COOKIE_FIELDS) {
            val value = callbackJson.stringOrEmpty(explicitKey).trim()
            if (value.isNotEmpty() && value != "0" && !value.equals("null", ignoreCase = true)) {
                state.putCookie(explicitKey, value)
            }
        }
        for ((key, elem) in callbackJson) {
            if (elem is JsonPrimitive && elem.isString) {
                val value = elem.content.trim()
                if (value.isNotEmpty() && (key.endsWith("_st") || key.endsWith("_ph") || key.endsWith(".at"))) {
                    state.putCookie(key, value)
                }
            }
        }
    }

    private suspend fun followTrustedCookieRedirectChain(
        initialUrl: String,
        state: QrSessionState,
        maxHops: Int = MAX_STS_REDIRECT_HOPS
    ) {
        withContext(Dispatchers.IO) {
            var currentUrl = initialUrl.toHttpUrlOrNull() ?: return@withContext
            var hops = 0
            while (hops <= maxHops && isTrustedHttpUrl(currentUrl)) {
                val reqBuilder = Request.Builder()
                    .url(currentUrl)
                    .get()
                    .header("User-Agent", KuaishouCookieHelper.KUAISHOU_DESKTOP_UA)
                    .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    .header("Accept-Language", KuaishouCookieHelper.ACCEPT_LANGUAGE_ZH)
                    .header("Referer", KuaishouCookieHelper.KUAISHOU_LIVE_REFERER)

                val cookieHeader = state.buildCookieHeader()
                if (cookieHeader.isNotEmpty()) {
                    reqBuilder.header("Cookie", cookieHeader)
                }

                val nextUrl: HttpUrl? = runCatching {
                    noRedirectClient.newCall(reqBuilder.build()).useCancellable { resp ->
                        state.absorbResponseChainCookies(resp)
                        if (resp.code in 300..399) {
                            val loc = resp.header("Location")?.trim().orEmpty()
                            if (loc.isNotEmpty()) currentUrl.resolve(loc) else null
                        } else {
                            null
                        }
                    }
                }.getOrNull()

                if (nextUrl == null) break
                currentUrl = nextUrl
                hops++
            }
        }
    }

    private fun isTrustedStsUrl(rawUrl: String): Boolean {
        val parsed = rawUrl.toHttpUrlOrNull() ?: return false
        return isTrustedHttpUrl(parsed)
    }

    private fun isTrustedHttpUrl(url: HttpUrl): Boolean {
        val host = url.host.lowercase()
        val customIdHost = idBaseUrl.toHttpUrlOrNull()?.host?.lowercase()
        val customLiveHost = liveBaseUrl.toHttpUrlOrNull()?.host?.lowercase()
        if (host == customIdHost || host == customLiveHost) {
            return url.scheme.equals("https", ignoreCase = true) ||
                url.scheme.equals("http", ignoreCase = true)
        }
        if (!url.scheme.equals("https", ignoreCase = true)) return false
        return TRUSTED_KUAISHOU_DOMAIN_SUFFIXES.any { suffix ->
            host == suffix || host.endsWith(".$suffix")
        }
    }

    private fun buildFormPostRequest(
        url: String,
        formBody: String,
        cookieHeader: String
    ): Request {
        val builder = Request.Builder()
            .url(url)
            .post(formBody.toRequestBody(FORM_URLENCODED_MEDIA_TYPE))
            .header("User-Agent", KuaishouCookieHelper.KUAISHOU_DESKTOP_UA)
            .header("Accept", "*/*")
            .header("Accept-Language", KuaishouCookieHelper.ACCEPT_LANGUAGE_ZH)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("Origin", KuaishouCookieHelper.KUAISHOU_LIVE_ORIGIN)
            .header("Referer", KuaishouCookieHelper.KUAISHOU_LIVE_REFERER)
            .header("sec-ch-ua", KuaishouCookieHelper.KUAISHOU_SEC_CH_UA)
            .header("sec-ch-ua-mobile", KuaishouCookieHelper.KUAISHOU_SEC_CH_UA_MOBILE)
            .header("sec-ch-ua-platform", KuaishouCookieHelper.KUAISHOU_SEC_CH_UA_PLATFORM)

        if (cookieHeader.isNotEmpty()) {
            builder.header("Cookie", cookieHeader)
        }
        return builder.build()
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
            val st = entry.value
            if (nowMs - st.createdAtMs > SESSION_TTL_MS || nowMs >= st.expireTimeMs + SESSION_TTL_MS) {
                iterator.remove()
            }
        }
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
        const val DEFAULT_ID_BASE_URL = "https://id.kuaishou.com"
        const val DEFAULT_LIVE_BASE_URL = "https://live.kuaishou.com"
        const val SID_KUAISHOU_LIVE_WEB = "kuaishou.live.web"
        const val DATA_URI_PNG_PREFIX = "data:image/png;base64,"
        const val EXPIRED_MESSAGE = "快手登录二维码已过期，请刷新重试"

        internal const val SESSION_TTL_MS = 15 * 60 * 1000L
        private const val DEFAULT_QR_VALIDITY_MS = 5 * 60 * 1000L
        private const val MAX_ACTIVE_SESSIONS = 32
        private const val MAX_STS_REDIRECT_HOPS = 4
        private const val LONG_POLL_TIMEOUT_SECONDS = 4L
        private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024

        private val FORM_URLENCODED_MEDIA_TYPE =
            "application/x-www-form-urlencoded".toMediaType()

        private val TRUSTED_KUAISHOU_DOMAIN_SUFFIXES = listOf(
            "kuaishou.com",
            "gifshow.com"
        )

        private val CALLBACK_COOKIE_FIELDS = listOf(
            "userId",
            "bUserId",
            "passToken",
            "ssecurity",
            "kuaishou.live.web_st",
            "kuaishou.live.web_ph",
            "kuaishou.live.web.at"
        )

        private val PNG_MAGIC_BYTES = byteArrayOf(
            0x89.toByte(),
            0x50,
            0x4E,
            0x47,
            0x0D,
            0x0A,
            0x1A,
            0x0A
        )

        internal fun buildQrContentUrl(imageDataRaw: String, qrUrlRaw: String): String {
            if (imageDataRaw.isNotEmpty()) {
                val stripped = imageDataRaw
                    .removePrefix(DATA_URI_PNG_PREFIX)
                    .filterNot { it.isWhitespace() }
                if (stripped.isNotEmpty()) {
                    val decoded = runCatching { Base64.getDecoder().decode(stripped) }.getOrNull()
                    if (decoded != null && hasValidPngHeader(decoded)) {
                        return "$DATA_URI_PNG_PREFIX$stripped"
                    }
                }
            }
            if (qrUrlRaw.isNotEmpty()) {
                return qrUrlRaw
            }
            throw IOException("快手二维码接口未返回有效的二维码图片或链接")
        }

        internal fun hasValidPngHeader(bytes: ByteArray): Boolean {
            if (bytes.size < PNG_MAGIC_BYTES.size) return false
            for (i in PNG_MAGIC_BYTES.indices) {
                if (bytes[i] != PNG_MAGIC_BYTES[i]) return false
            }
            return true
        }

        internal fun isLongPollTimeout(t: Throwable): Boolean {
            var curr: Throwable? = t
            var depth = 0
            while (curr != null && depth < 6) {
                if (curr is SocketTimeoutException || curr is InterruptedIOException) {
                    return true
                }
                curr = curr.cause
                depth++
            }
            return false
        }

        private fun readBoundedUtf8(resp: Response, tag: String): String {
            val bytes = resp.body.bytes()
            if (bytes.size > MAX_RESPONSE_BYTES) {
                throw IOException("快手 $tag 响应体积超限 (${bytes.size} bytes)")
            }
            return String(bytes, Charsets.UTF_8)
        }

        private fun urlEncode(value: String): String =
            URLEncoder.encode(value, Charsets.UTF_8.name())
    }
}
