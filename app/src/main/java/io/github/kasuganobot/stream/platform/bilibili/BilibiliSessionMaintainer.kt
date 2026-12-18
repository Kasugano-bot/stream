package io.github.kasuganobot.stream.platform.bilibili

import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.network.readUtf8Limited
import io.github.kasuganobot.stream.core.network.runCatchingCancellable
import io.github.kasuganobot.stream.core.network.useCancellable
import io.github.kasuganobot.stream.core.platform.PlatformAuthStore
import io.github.kasuganobot.stream.core.platform.PlatformCookieUtils
import io.github.kasuganobot.stream.core.platform.PlatformSessionCheckResult
import io.github.kasuganobot.stream.core.platform.QrLoginSession
import io.github.kasuganobot.stream.core.platform.QrPollStatus
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Handles Bilibili Web QR-code login, `GenWebTicket` (`bili_ticket`) rotation, and the 5-step
 * RSA-OAEP (`SHA-256` + `MGF1ParameterSpec.SHA256`) Web Cookie auto-renewal flow.
 */
internal class BilibiliSessionMaintainer(
    private val authStore: PlatformAuthStore,
    private val httpClient: OkHttpClient,
    private val signer: BilibiliSigner,
    private val clockMs: () -> Long,
    private val correspondPublicKeyProvider: () -> String,
    private val ensureBuvid: suspend () -> Pair<String, String>,
    private val executeGetJson: suspend (
        url: String,
        cookieHeader: String,
        referer: String,
        origin: String
    ) -> JsonObject
) {

    suspend fun createQrLoginSession(): Result<QrLoginSession> = runCatchingCancellable {
        val root = executeGetJson(
            BilibiliExtractor.URL_QR_GENERATE,
            "",
            WWW_BILIBILI_REFERER,
            WWW_BILIBILI_ORIGIN
        )
        val code = root.int("code", -1)
        if (code != 0) {
            throw IllegalStateException("申请 Bilibili 登录二维码失败 code=$code (${root.str("message")})")
        }
        val data = root.obj("data") ?: throw IllegalStateException("二维码响应缺少 data")
        val qrUrl = data.str("url").trim()
        val pollKey = data.str("qrcode_key").trim()
        if (qrUrl.isEmpty() || pollKey.isEmpty()) {
            throw IllegalStateException("Bilibili 未返回有效二维码内容")
        }
        QrLoginSession(
            platform = Platform.BILIBILI,
            qrContentUrl = qrUrl,
            pollKey = pollKey
        )
    }

    suspend fun pollQrLoginSession(session: QrLoginSession): Result<QrPollStatus> = runCatchingCancellable {
        val key = session.pollKey.trim()
        require(key.isNotEmpty()) { "缺少 qrcode_key" }

        val pollUrl = BilibiliExtractor.URL_QR_POLL.toHttpUrl().newBuilder()
            .addQueryParameter("qrcode_key", key)
            .addQueryParameter("source", "main-fe-header")
            .build()
            .toString()

        val (body, setCookies) = withContext(Dispatchers.IO) {
            val req = Request.Builder()
                .url(pollUrl)
                .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                .header("Referer", WWW_BILIBILI_REFERER)
                .header("Origin", WWW_BILIBILI_ORIGIN)
                .build()
            httpClient.newCall(req).useCancellable { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("查询扫码状态失败 HTTP ${resp.code}")
                }
                val text = resp.body.readUtf8Limited(MAX_API_JSON_BYTES, "Bilibili qrcode/poll")
                text to resp.headers("Set-Cookie")
            }
        }

        val root = BilibiliJson.parseObject(body)
        val topCode = root.int("code", -1)
        if (topCode != 0) {
            return@runCatchingCancellable QrPollStatus.Error("查询扫码状态异常 ($topCode): ${root.str("message")}")
        }

        val data = root.obj("data")
            ?: return@runCatchingCancellable QrPollStatus.Error("扫码状态响应缺少 data")
        val statusCode = data.int("code", -1)
        val statusMessage = data.str("message")

        when (statusCode) {
            86101 -> QrPollStatus.WaitingScan
            86090 -> QrPollStatus.ScannedWaitingConfirm
            86038 -> QrPollStatus.Expired(statusMessage.ifBlank { "二维码已过期" })
            0 -> {
                val existingRaw = authStore.getCookie(Platform.BILIBILI)
                val existingB3 = BilibiliCookieHelper.extractCookieValue(existingRaw, "buvid3").orEmpty()
                val existingB4 = BilibiliCookieHelper.extractCookieValue(existingRaw, "buvid4").orEmpty()
                val (ensuredB3, ensuredB4) = if (existingB3.isNotBlank() && existingB4.isNotBlank()) {
                    existingB3 to existingB4
                } else {
                    ensureBuvid()
                }
                val callbackUrl = data.str("url")
                val refreshToken = data.str("refresh_token").trim()
                val cookie = BilibiliCookieHelper.extractQrLoginCookie(
                    setCookieHeaders = setCookies,
                    callbackUrl = callbackUrl,
                    existingBuvid3 = existingB3.ifBlank { ensuredB3.takeIf { it != "i" }.orEmpty() },
                    existingBuvid4 = existingB4.ifBlank { ensuredB4 },
                    refreshToken = refreshToken
                )
                if (cookie.isBlank()) {
                    return@runCatchingCancellable QrPollStatus.Error("扫码确认成功但未能提取登录 Cookie")
                }

                authStore.setCookie(Platform.BILIBILI, cookie)
                signer.invalidateWbiKeys()
                signer.invalidateAccessId()
                signer.invalidateNavCache()

                val userSummary = fetchLoggedInUserSummary(cookie)
                    .ifBlank {
                        val uid = BilibiliCookieHelper.extractDedeUserId(cookie)
                        if (uid > 0L) "UID:$uid" else "B站已登录用户"
                    }
                QrPollStatus.Success(cookie = cookie, userSummary = userSummary)
            }
            else -> QrPollStatus.Error("未知扫码状态 ($statusCode): $statusMessage")
        }
    }

    suspend fun enrichSavedCookie(rawCookie: String): String {
        if (rawCookie.isBlank()) return ""
        val cookies = BilibiliCookieHelper.parseCookieMap(rawCookie)
        if (cookies.isEmpty()) return rawCookie.trim()

        if (cookies["buvid3"].isNullOrBlank() || cookies["buvid4"].isNullOrBlank()) {
            val existingRaw = authStore.getCookie(Platform.BILIBILI)
            val existingB3 = BilibiliCookieHelper.extractCookieValue(existingRaw, "buvid3").orEmpty()
            val existingB4 = BilibiliCookieHelper.extractCookieValue(existingRaw, "buvid4").orEmpty()
            val (ensuredB3, ensuredB4) = if (
                (cookies["buvid3"] ?: existingB3).isNotBlank() &&
                (cookies["buvid4"] ?: existingB4).isNotBlank()
            ) {
                existingB3 to existingB4
            } else {
                ensureBuvid()
            }
            if (cookies["buvid3"].isNullOrBlank()) {
                val resolvedB3 = existingB3.ifBlank { ensuredB3.takeIf { it != "i" }.orEmpty() }
                if (resolvedB3.isNotBlank()) {
                    cookies["buvid3"] = resolvedB3
                }
            }
            if (cookies["buvid4"].isNullOrBlank()) {
                val resolvedB4 = existingB4.ifBlank { ensuredB4 }
                if (resolvedB4.isNotBlank()) {
                    cookies["buvid4"] = resolvedB4
                }
            }
        }

        refreshBiliTicketIfNeeded(cookies)
        return BilibiliCookieHelper.formatCookieMap(cookies)
    }

    suspend fun inspectAndRenewSession(
        rawCookie: String,
        allowRenewal: Boolean
    ): PlatformSessionCheckResult {
        if (rawCookie.isBlank()) {
            return PlatformSessionCheckResult.NotLoggedIn
        }

        val workingCookies = BilibiliCookieHelper.parseCookieMap(rawCookie)
        if (workingCookies["SESSDATA"].isNullOrBlank()) {
            return PlatformSessionCheckResult.InvalidFormat("缺少 B站核心登录凭证 SESSDATA")
        }

        val initialPersistedSnapshot = BilibiliCookieHelper.formatCookieMap(workingCookies)
        val normalizedRefreshKey =
            !workingCookies[BilibiliCookieHelper.KEY_AC_TIME_VALUE].isNullOrBlank() &&
                !rawCookie.contains("${BilibiliCookieHelper.KEY_AC_TIME_VALUE}=")
        val prevUid = workingCookies["DedeUserID"]?.trim().orEmpty()
        val localExpiry = BilibiliCookieHelper.parseSessdataExpiryEpochSec(workingCookies)
        val hasRefreshToken = !workingCookies[BilibiliCookieHelper.KEY_AC_TIME_VALUE].isNullOrBlank()

        fun resolveTransientOrLocallyExpired(reason: String): PlatformSessionCheckResult {
            val nowSec = clockMs() / 1000L
            return if (localExpiry != null &&
                nowSec > localExpiry + BilibiliExtractor.SESSDATA_LOCAL_EXPIRY_GRACE_SEC &&
                !hasRefreshToken
            ) {
                PlatformSessionCheckResult.Expired(
                    reason = "B站 SESSDATA 已超过有效期",
                    previousAccountId = prevUid
                )
            } else {
                PlatformSessionCheckResult.TransientError(reason)
            }
        }

        val outboundNavCookie = BilibiliCookieHelper.formatOutboundCookieMap(workingCookies)
        val navRoot = try {
            signer.fetchNavResponseObject(cookieHeader = outboundNavCookie)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            return resolveTransientOrLocallyExpired(
                "B站登录态校验网络异常: ${e.message ?: e::class.simpleName}"
            )
        }

        val navCode = navRoot.int("code", -1)
        val navData = navRoot.obj("data")

        val explicitNotLoggedIn = navData != null && "isLogin" in navData && !navData.bool("isLogin", false)
        if (navCode == -101 || explicitNotLoggedIn || (navCode == 0 && navData?.bool("isLogin", false) != true)) {
            signer.invalidateNavCache()
            return PlatformSessionCheckResult.Expired(
                reason = "B站登录凭证已失效 (-101)，请重新登录",
                previousAccountId = prevUid
            )
        }
        if (navCode != 0) {
            return resolveTransientOrLocallyExpired(
                "B站登录态校验响应异常 ($navCode): ${navRoot.str("message")}"
            )
        }

        val uname = navData?.str("uname")?.trim().orEmpty()
        val mid = navData?.str("mid")?.trim()?.takeIf { it.isNotEmpty() && it != "0" } ?: prevUid

        var ticketRotated = false
        var cookieRefreshed = false
        if (allowRenewal) {
            ticketRotated = refreshBiliTicketIfNeeded(workingCookies)
            cookieRefreshed = tryFiveStepWebCookieRefresh(workingCookies)
            if (cookieRefreshed) {
                signer.invalidateNavCache()
            }
        }

        val finalPersistedSnapshot = BilibiliCookieHelper.formatCookieMap(workingCookies)
        val updatedCookie = if (
            cookieRefreshed ||
            ticketRotated ||
            normalizedRefreshKey ||
            finalPersistedSnapshot != initialPersistedSnapshot
        ) {
            finalPersistedSnapshot
        } else {
            null
        }

        return PlatformSessionCheckResult.Valid(
            updatedCookie = updatedCookie,
            autoRenewed = cookieRefreshed,
            accountName = uname,
            accountId = mid,
            expiresAtEpochSec = BilibiliCookieHelper.parseSessdataExpiryEpochSec(workingCookies)
        )
    }

    /**
     * Issues or rotates `bili_ticket` via Bilibili's pure-JVM `GenWebTicket` HMAC-SHA256 endpoint
     * whenever `bili_ticket` is missing or has fewer than 12 hours (`43200s`) remaining.
     * Never throws on network/server failure so main session checks are not blocked.
     */
    private suspend fun refreshBiliTicketIfNeeded(cookies: MutableMap<String, String>): Boolean {
        val nowSec = clockMs() / 1000L
        val existingTicket = cookies[BilibiliCookieHelper.KEY_BILI_TICKET]?.trim().orEmpty()
        val existingExpSec = BilibiliCookieHelper.parseBiliTicketExpiryEpochSec(cookies)
        if (existingTicket.isNotEmpty() && existingExpSec != null &&
            (existingExpSec - nowSec) >= BilibiliExtractor.BILI_TICKET_REFRESH_THRESHOLD_SEC
        ) {
            if (cookies[BilibiliCookieHelper.KEY_BILI_TICKET_EXPIRES].isNullOrBlank()) {
                cookies[BilibiliCookieHelper.KEY_BILI_TICKET_EXPIRES] = existingExpSec.toString()
                return true
            }
            return false
        }

        return try {
            val tsSec = clockMs() / 1000L
            val hexSign = BilibiliSigner.computeBiliTicketHexSign(tsSec)
            val csrf = cookies["bili_jct"]?.trim().orEmpty()
            val url = BilibiliExtractor.URL_GEN_WEB_TICKET.toHttpUrl().newBuilder()
                .addQueryParameter("key_id", "ec02")
                .addQueryParameter("hexsign", hexSign)
                .addEncodedQueryParameter("context%5Bts%5D", tsSec.toString())
                .addQueryParameter("csrf", csrf)
                .build()
                .toString()
            val outboundCookie = BilibiliCookieHelper.formatOutboundCookieMap(cookies)

            val root = withContext(Dispatchers.IO) {
                val reqBuilder = Request.Builder()
                    .url(url)
                    .post(ByteArray(0).toRequestBody(null))
                    .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                    .header("Referer", WWW_BILIBILI_REFERER)
                    .header("Origin", WWW_BILIBILI_ORIGIN)
                if (outboundCookie.isNotBlank()) {
                    reqBuilder.header("Cookie", outboundCookie)
                }
                httpClient.newCall(reqBuilder.build()).useCancellable { resp ->
                    val body = resp.body.readUtf8Limited(MAX_API_JSON_BYTES, "Bilibili GenWebTicket")
                    if (!resp.isSuccessful || body.isBlank()) return@useCancellable null
                    BilibiliJson.parseObject(body)
                }
            } ?: return false

            if (root.int("code", -1) != 0) return false
            val data = root.obj("data") ?: return false
            val ticket = data.str("ticket").trim()
            if (ticket.isEmpty()) return false

            val createdAt = data.long("created_at", 0L).takeIf { it > 0L } ?: tsSec
            val ttl = data.long("ttl", 0L).takeIf { it > 0L } ?: BilibiliExtractor.BILI_TICKET_DEFAULT_TTL_SEC
            val expiresAt = createdAt + ttl

            cookies[BilibiliCookieHelper.KEY_BILI_TICKET] = ticket
            cookies[BilibiliCookieHelper.KEY_BILI_TICKET_EXPIRES] = expiresAt.toString()
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Executes Bilibili's official 5-step Web Cookie renewal flow:
     * 1. `GET /x/passport-login/web/cookie/info?csrf=$oldBiliJct`
     * 2. RSA-OAEP (`SHA-256` + `MGF1ParameterSpec.SHA256`) encryption of `"refresh_$timestampMs"`
     * 3. `GET https://www.bilibili.com/correspond/1/$correspondPath` -> `<div id="1-name">` (`refreshCsrf`)
     * 4. `POST /x/passport-login/web/cookie/refresh` -> new `Set-Cookie` (`SESSDATA`, `bili_jct`, ...) + new `refresh_token`
     * 5. `POST /x/passport-login/web/confirm/refresh` with new outbound `Cookie`, `csrf=$newBiliJct`, `refresh_token=$oldAcTimeValue`
     */
    private suspend fun tryFiveStepWebCookieRefresh(cookies: MutableMap<String, String>): Boolean {
        val oldAcTimeValue = cookies[BilibiliCookieHelper.KEY_AC_TIME_VALUE]?.trim().orEmpty()
        val oldBiliJct = cookies["bili_jct"]?.trim().orEmpty()
        if (oldAcTimeValue.isEmpty() || oldBiliJct.isEmpty()) return false

        return try {
            val nowSec = clockMs() / 1000L
            val localExpiry = BilibiliCookieHelper.parseSessdataExpiryEpochSec(cookies)
            val oldOutboundCookie = BilibiliCookieHelper.formatOutboundCookieMap(cookies)

            // Step 1: cookie/info
            val infoUrl = BilibiliExtractor.URL_COOKIE_INFO.toHttpUrl().newBuilder()
                .addQueryParameter("csrf", oldBiliJct)
                .build()
                .toString()
            val infoRoot = executeGetJson(
                infoUrl,
                oldOutboundCookie,
                WWW_BILIBILI_REFERER,
                WWW_BILIBILI_ORIGIN
            )
            if (infoRoot.int("code", -1) != 0) return false
            val infoData = infoRoot.obj("data")
            val serverRequestsRefresh = infoData?.bool("refresh", false) == true
            val withinProactiveWindow =
                localExpiry != null && (localExpiry - nowSec) < BilibiliExtractor.SESSDATA_PROACTIVE_REFRESH_WINDOW_SEC
            if (!serverRequestsRefresh && !withinProactiveWindow) {
                return false
            }

            // Step 2: RSA-OAEP SHA-256 MGF1 correspondPath
            val timestampMs = infoData?.long("timestamp", 0L)?.takeIf { it > 0L } ?: clockMs()
            val correspondPath = BilibiliSigner.generateCorrespondPath(
                timestampMs = timestampMs,
                publicKeyBase64 = correspondPublicKeyProvider()
            )

            // Step 3: correspond/1/{correspondPath} (preserve OkHttp default GZIP decompression by NOT setting Accept-Encoding)
            val correspondUrl = "${BilibiliExtractor.URL_CORRESPOND_PREFIX}$correspondPath"
            val correspondHtml = withContext(Dispatchers.IO) {
                val reqBuilder = Request.Builder()
                    .url(correspondUrl)
                    .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                    .header("Referer", WWW_BILIBILI_REFERER)
                if (oldOutboundCookie.isNotBlank()) {
                    reqBuilder.header("Cookie", oldOutboundCookie)
                }
                httpClient.newCall(reqBuilder.build()).useCancellable { resp ->
                    val html = resp.body.readUtf8Limited(MAX_CORRESPOND_HTML_BYTES, "Bilibili correspond/1")
                    if (!resp.isSuccessful || html.isBlank()) return@useCancellable null
                    html
                }
            } ?: return false

            val refreshCsrf = BilibiliSigner.extractRefreshCsrfFromHtml(correspondHtml) ?: return false

            // Step 4: cookie/refresh
            val (refreshBody, setCookies) = withContext(Dispatchers.IO) {
                val formBody = FormBody.Builder()
                    .add("csrf", oldBiliJct)
                    .add("refresh_csrf", refreshCsrf)
                    .add("source", "main_web")
                    .add("refresh_token", oldAcTimeValue)
                    .build()
                val reqBuilder = Request.Builder()
                    .url(BilibiliExtractor.URL_COOKIE_REFRESH)
                    .post(formBody)
                    .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                    .header("Referer", WWW_BILIBILI_REFERER)
                    .header("Origin", WWW_BILIBILI_ORIGIN)
                if (oldOutboundCookie.isNotBlank()) {
                    reqBuilder.header("Cookie", oldOutboundCookie)
                }
                httpClient.newCall(reqBuilder.build()).useCancellable { resp ->
                    val body = resp.body.readUtf8Limited(MAX_API_JSON_BYTES, "Bilibili cookie/refresh")
                    if (!resp.isSuccessful || body.isBlank()) return@useCancellable null
                    body to PlatformCookieUtils.collectRedirectChainSetCookies(resp)
                }
            } ?: return false

            val refreshRoot = BilibiliJson.parseObject(refreshBody)
            if (refreshRoot.int("code", -1) != 0) return false
            val newRefreshToken = refreshRoot.obj("data")?.str("refresh_token")?.trim().orEmpty()
            if (newRefreshToken.isEmpty()) return false

            val harvestedSetCookies = LinkedHashMap<String, String>()
            PlatformCookieUtils.applySetCookieHeaders(
                target = harvestedSetCookies,
                setCookieHeaders = setCookies,
                honorDeletions = false
            )
            if (harvestedSetCookies["SESSDATA"].isNullOrBlank()) {
                return false
            }

            val candidateCookies = LinkedHashMap(cookies)
            PlatformCookieUtils.applySetCookieHeaders(
                target = candidateCookies,
                setCookieHeaders = setCookies,
                honorDeletions = true,
                protectedKeys = PROTECTED_PERSISTED_COOKIE_KEYS
            )
            candidateCookies[BilibiliCookieHelper.KEY_AC_TIME_VALUE] = newRefreshToken

            cookies.clear()
            cookies.putAll(candidateCookies)
            signer.invalidateAccessId()
            signer.invalidateNavCache()

            // Step 5: confirm/refresh using Step 4's NEW outbound Cookie + NEW bili_jct + OLD refresh_token
            val newBiliJct = cookies["bili_jct"]?.trim().orEmpty()
            val newOutboundCookie = BilibiliCookieHelper.formatOutboundCookieMap(cookies)
            if (newBiliJct.isNotEmpty()) {
                try {
                    withContext(Dispatchers.IO) {
                        val confirmForm = FormBody.Builder()
                            .add("csrf", newBiliJct)
                            .add("refresh_token", oldAcTimeValue)
                            .build()
                        val reqBuilder = Request.Builder()
                            .url(BilibiliExtractor.URL_CONFIRM_REFRESH)
                            .post(confirmForm)
                            .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                            .header("Referer", WWW_BILIBILI_REFERER)
                            .header("Origin", WWW_BILIBILI_ORIGIN)
                        if (newOutboundCookie.isNotBlank()) {
                            reqBuilder.header("Cookie", newOutboundCookie)
                        }
                        httpClient.newCall(reqBuilder.build()).useCancellable { resp ->
                            resp.body.readUtf8Limited(MAX_API_JSON_BYTES, "Bilibili confirm/refresh")
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    // Step 4 already rotated SESSDATA and refresh_token; keep the new credentials
                }
            }

            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun fetchLoggedInUserSummary(cookie: String): String =
        runCatchingCancellable {
            val navRoot = signer.fetchNavResponseObject(
                cookieHeader = BilibiliCookieHelper.sanitizeOutboundCookieHeader(cookie)
            )
            val data = navRoot.obj("data")
            if (data?.bool("isLogin", false) == true) {
                data.str("uname").trim()
            } else {
                ""
            }
        }.getOrDefault("")

    companion object {
        private const val WWW_BILIBILI_REFERER = "https://www.bilibili.com/"
        private const val WWW_BILIBILI_ORIGIN = "https://www.bilibili.com"
        private const val MAX_API_JSON_BYTES = 1024 * 1024
        private const val MAX_CORRESPOND_HTML_BYTES = 512 * 1024

        private val PROTECTED_PERSISTED_COOKIE_KEYS = setOf(
            "SESSDATA",
            "bili_jct",
            "DedeUserID",
            "DedeUserID__ckMd5",
            "sid",
            "buvid3",
            "buvid4",
            BilibiliCookieHelper.KEY_BILI_TICKET,
            BilibiliCookieHelper.KEY_BILI_TICKET_EXPIRES,
            BilibiliCookieHelper.KEY_AC_TIME_VALUE
        )
    }
}
