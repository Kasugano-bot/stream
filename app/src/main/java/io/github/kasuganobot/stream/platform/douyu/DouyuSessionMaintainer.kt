package io.github.kasuganobot.stream.platform.douyu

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
import java.net.URLEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Handles Douyu Web QR-code login, `LTP0` Passport `safeAuth` silent H5 token renewal,
 * `specialHeadList` authoritative session health checks, and inline stream-auth preparation.
 */
internal class DouyuSessionMaintainer(
    private val authStore: PlatformAuthStore?,
    private val httpClient: OkHttpClient,
    private val json: Json,
    private val signer: DouyuEncryptionSigner,
    private val deviceDid: String,
    private val clockMs: () -> Long,
    private val currentSanitizedAuth: () -> SanitizedDouyuAuth,
    private val executeRawText: suspend (Request) -> String
) {

    internal sealed interface SafeAuthOutcome {
        data class Renewed(val updatedCookies: LinkedHashMap<String, String>) : SafeAuthOutcome
        data object Rejected : SafeAuthOutcome
        data class TransientFailure(val reason: String) : SafeAuthOutcome
    }

    private sealed interface SingleSafeAuthEndpointResult {
        data class Ok(val setCookies: List<String>) : SingleSafeAuthEndpointResult
        data class BusinessError(val errorCode: Int) : SingleSafeAuthEndpointResult
        data class TransientFailure(val reason: String) : SingleSafeAuthEndpointResult
    }

    private sealed interface SpecialHeadListOutcome {
        data object Valid : SpecialHeadListOutcome
        data object AuthExpired : SpecialHeadListOutcome
        data class TransientFailure(val reason: String) : SpecialHeadListOutcome
    }

    suspend fun createQrLoginSession(): Result<QrLoginSession> = runCatchingCancellable {
        val auth = currentSanitizedAuth()
        val form = FormBody.Builder()
            .add("client_id", "1")
            .add("isMultiAccount", "0")
            .build()

        val request = Request.Builder()
            .url(QR_GENERATE_URL)
            .post(form)
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.7")
            .header("Origin", "https://passport.douyu.com")
            .header("Referer", QR_LOGIN_REFERER)
            .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
            .header("Cookie", "dy_did=${auth.did}; acf_did=${auth.did}")
            .build()

        val bodyText = executeRawText(request)
        val root = json.parseToJsonElement(bodyText).jsonObject
        val error = root.intField("error") ?: -1
        if (error != 0) {
            throw IOException("Douyu QR generate failed: error=$error msg=${root.stringField("msg")}")
        }
        val data = root.objectField("data")
            ?: throw IOException("Douyu QR generate missing data")
        val code = data.stringField("code").trim()
        val qrUrl = data.stringField("url").trim()
        if (code.isEmpty() || qrUrl.isEmpty()) {
            throw IOException("Douyu QR generate returned empty code or url")
        }

        QrLoginSession(
            platform = Platform.DOUYU,
            qrContentUrl = qrUrl,
            pollKey = "${auth.did}:$code"
        )
    }

    suspend fun pollQrLoginSession(session: QrLoginSession): Result<QrPollStatus> =
        runCatchingCancellable {
            val rawKey = session.pollKey.trim()
            val (sessionDid, scanCode) = if (':' in rawKey) {
                val idx = rawKey.indexOf(':')
                rawKey.substring(0, idx).ifBlank { currentSanitizedAuth().did } to rawKey.substring(idx + 1)
            } else {
                currentSanitizedAuth().did to rawKey
            }
            require(scanCode.isNotBlank()) { "Douyu QR pollKey is empty" }

            val pollUrl = QR_CHECK_URL.toHttpUrl().newBuilder()
                .addQueryParameter("time", clockMs().toString())
                .addQueryParameter("code", scanCode)
                .build()

            val request = Request.Builder()
                .url(pollUrl)
                .get()
                .header("Accept", "application/json, text/plain, */*")
                .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.7")
                .header("Origin", "https://passport.douyu.com")
                .header("Referer", QR_LOGIN_REFERER)
                .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                .header("Cookie", "dy_did=$sessionDid; acf_did=$sessionDid")
                .build()

            val (bodyText, pollSetCookieHeaders) = withContext(Dispatchers.IO) {
                httpClient.newCall(request).useCancellable { resp ->
                    if (!resp.isSuccessful) {
                        throw IOException("Douyu QR poll HTTP ${resp.code}")
                    }
                    val text = resp.body.readUtf8Limited(MAX_AUTH_JSON_BYTES, "Douyu QR poll")
                    val setCookies = PlatformCookieUtils.collectRedirectChainSetCookies(resp)
                    text to setCookies
                }
            }

            val root = json.parseToJsonElement(bodyText).jsonObject
            when (val errCode = root.intField("error") ?: -2) {
                -2 -> QrPollStatus.WaitingScan
                1 -> QrPollStatus.ScannedWaitingConfirm
                -1 -> QrPollStatus.Expired(root.stringField("msg").ifBlank { "二维码已过期" })
                0 -> {
                    val callbackUrl = root.objectField("data")?.stringField("url")?.trim().orEmpty()
                    if (callbackUrl.isEmpty()) {
                        QrPollStatus.Error("斗鱼扫码成功但缺少登录回调地址")
                    } else {
                        completeQrLoginCallback(callbackUrl, sessionDid, pollSetCookieHeaders)
                    }
                }
                else -> QrPollStatus.Error(
                    root.stringField("msg").ifBlank { "斗鱼扫码登录异常 (code=$errCode)" }
                )
            }
        }

    private suspend fun completeQrLoginCallback(
        rawCallbackUrl: String,
        sessionDid: String,
        pollSetCookieHeaders: List<String>
    ): QrPollStatus {
        val merged = LinkedHashMap<String, String>()
        PlatformCookieUtils.applySetCookieHeaders(
            target = merged,
            setCookieHeaders = pollSetCookieHeaders,
            honorDeletions = true,
            protectedKeys = SAFE_AUTH_PROTECTED_KEYS
        )
        merged.putIfAbsent("dy_did", sessionDid)
        merged.putIfAbsent("acf_did", sessionDid)

        val normalizedBase = when {
            rawCallbackUrl.startsWith("//") -> "https:$rawCallbackUrl"
            rawCallbackUrl.startsWith("http://") || rawCallbackUrl.startsWith("https://") -> rawCallbackUrl
            else -> "https://passport.douyu.com/${rawCallbackUrl.trimStart('/')}"
        }
        val sep = if ('?' in normalizedBase) "&" else "?"
        val finalUrl = "${normalizedBase}${sep}callback=appClient_json_callback&_=${clockMs()}"
        val parsedHttpUrl = finalUrl.toHttpUrl()

        val request = Request.Builder()
            .url(parsedHttpUrl)
            .get()
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.7")
            .header("Origin", "https://passport.douyu.com")
            .header("Referer", QR_LOGIN_REFERER)
            .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
            .header("Cookie", PlatformCookieUtils.encodeCookieHeader(merged))
            .build()

        val (bodyText, callbackSetCookieHeaders) = withContext(Dispatchers.IO) {
            httpClient.newCall(request).useCancellable { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("Douyu login callback HTTP ${resp.code}")
                }
                val text = resp.body.readUtf8Limited(MAX_AUTH_JSON_BYTES, "Douyu QR callback")
                text to PlatformCookieUtils.collectRedirectChainSetCookies(resp)
            }
        }

        val startBrace = bodyText.indexOf('{')
        val endBrace = bodyText.lastIndexOf('}')
        if (startBrace < 0 || endBrace <= startBrace) {
            return QrPollStatus.Error("斗鱼登录回调响应格式异常")
        }
        val callbackJson = json.parseToJsonElement(bodyText.substring(startBrace, endBrace + 1)).jsonObject
        val cbError = callbackJson.intField("error") ?: 0
        if (cbError != 0) {
            return QrPollStatus.Error(callbackJson.stringField("msg").ifBlank { "斗鱼登录确认失败" })
        }

        PlatformCookieUtils.applySetCookieHeaders(
            target = merged,
            setCookieHeaders = callbackSetCookieHeaders,
            honorDeletions = true,
            protectedKeys = SAFE_AUTH_PROTECTED_KEYS
        )
        merged.putIfAbsent("dy_did", sessionDid)
        merged.putIfAbsent("acf_did", sessionDid)

        val callbackDataNick = callbackJson.objectField("data")?.let { d ->
            d.stringField("nickname")
                .ifBlank { d.stringField("nickName") }
                .ifBlank { d.stringField("username") }
        }.orEmpty().trim()
        if (merged["acf_nickname"].isNullOrBlank() && callbackDataNick.isNotEmpty()) {
            merged["acf_nickname"] = URLEncoder.encode(callbackDataNick, Charsets.UTF_8.name())
        }
        val callbackDataUid = callbackJson.objectField("data")?.let { d ->
            d.stringField("uid").ifBlank { d.stringField("userid") }
        }.orEmpty().trim()
        if (merged["acf_uid"].isNullOrBlank() && callbackDataUid.isNotEmpty() && callbackDataUid != "0") {
            merged["acf_uid"] = callbackDataUid
        }

        var fullCookie = PlatformCookieUtils.encodeCookieHeader(merged)
        var sanitized = DouyuCookieSanitizer.sanitize(
            rawCookie = fullCookie,
            fallbackDid = sessionDid,
            nowEpochSec = clockMs() / 1000L
        )
        if (!sanitized.hasH5Session && !merged["LTP0"].isNullOrBlank()) {
            val safeAuth = trySafeAuthRenewal(merged, sanitized.did, clockMs())
            if (safeAuth is SafeAuthOutcome.Renewed) {
                merged.clear()
                merged.putAll(safeAuth.updatedCookies)
                fullCookie = PlatformCookieUtils.encodeCookieHeader(merged)
                sanitized = DouyuCookieSanitizer.sanitize(
                    rawCookie = fullCookie,
                    fallbackDid = sessionDid,
                    nowEpochSec = clockMs() / 1000L
                )
            }
        }
        if (!sanitized.hasH5Session) {
            return QrPollStatus.Error("斗鱼登录未返回完整 H5 会话 (acf_auth / acf_jwt_token)")
        }

        merged["dy_did"] = sanitized.did
        merged["acf_did"] = sanitized.did
        fullCookie = PlatformCookieUtils.encodeCookieHeader(merged)

        val decodedNickname = DouyuCookieSanitizer.extractUserSummary(fullCookie)
            .ifBlank { callbackDataNick }

        signer.invalidate(sanitized.did)
        authStore?.setCookie(Platform.DOUYU, fullCookie)
        return QrPollStatus.Success(cookie = fullCookie, userSummary = decodedNickname)
    }

    suspend fun enrichSavedCookie(rawCookie: String): String {
        if (rawCookie.isBlank()) return ""
        val cookieMap = PlatformCookieUtils.parseCookieHeader(rawCookie)
        if (cookieMap.isEmpty()) return ""

        val resolvedDid = cookieMap["dy_did"]?.takeIf(String::isNotBlank)
            ?: cookieMap["acf_did"]?.takeIf(String::isNotBlank)
            ?: deviceDid
        cookieMap.putIfAbsent("dy_did", resolvedDid)
        cookieMap.putIfAbsent("acf_did", resolvedDid)

        val nowMs = clockMs()
        val nowSec = nowMs / 1000L
        val hasLtp0 = !cookieMap["LTP0"].isNullOrBlank()
        val acfAuth = cookieMap["acf_auth"]?.trim().orEmpty()
        val acfJwt = cookieMap["acf_jwt_token"]?.trim().orEmpty()
        val missingOrExpiredH5 = acfAuth.isEmpty() ||
            acfJwt.isEmpty() ||
            DouyuCookieSanitizer.isJwtExpired(acfJwt, nowSec)

        if (hasLtp0 && missingOrExpiredH5) {
            val renewal = trySafeAuthRenewal(cookieMap, resolvedDid, nowMs)
            if (renewal is SafeAuthOutcome.Renewed) {
                return PlatformCookieUtils.encodeCookieHeader(renewal.updatedCookies)
            }
        }

        signer.invalidate(resolvedDid)
        return PlatformCookieUtils.encodeCookieHeader(cookieMap)
    }

    suspend fun inspectAndRenewSession(
        rawCookie: String,
        allowRenewal: Boolean
    ): PlatformSessionCheckResult {
        if (rawCookie.isBlank()) {
            return PlatformSessionCheckResult.NotLoggedIn
        }
        val initialMap = PlatformCookieUtils.parseCookieHeader(rawCookie)
        val hasInitialH5Pair = !initialMap["acf_auth"].isNullOrBlank() &&
            !initialMap["acf_jwt_token"].isNullOrBlank()
        val hasLtp0 = !initialMap["LTP0"].isNullOrBlank()
        if (!hasInitialH5Pair && !hasLtp0) {
            return PlatformSessionCheckResult.InvalidFormat("缺少斗鱼核心登录字段 acf_auth / acf_jwt_token")
        }

        val resolvedDid = initialMap["dy_did"]?.takeIf(String::isNotBlank)
            ?: initialMap["acf_did"]?.takeIf(String::isNotBlank)
            ?: deviceDid

        var workingMap = LinkedHashMap(initialMap)
        val nowMs = clockMs()
        val nowSec = nowMs / 1000L

        val initialAcfAuth = workingMap["acf_auth"]?.trim().orEmpty()
        val initialAcfJwt = workingMap["acf_jwt_token"]?.trim().orEmpty()
        val initialJwtExp = if (initialAcfJwt.isNotEmpty()) {
            DouyuCookieSanitizer.parseJwtExpiryEpochSec(initialAcfJwt)
        } else {
            null
        }
        val missingH5Pair = initialAcfAuth.isEmpty() || initialAcfJwt.isEmpty()
        val jwtExpired = initialAcfJwt.isNotEmpty() && DouyuCookieSanitizer.isJwtExpired(initialAcfJwt, nowSec)
        val jwtExpiringSoon = initialJwtExp != null &&
            (initialJwtExp - nowSec) < DouyuExtractor.SAFE_AUTH_RENEW_WINDOW_SEC

        var attemptedSafeAuth = false
        var wasRenewed = false
        var safeAuthTransientReason: String? = null

        // Step 1: Proactive or missing-H5 silent renewal via Passport LTP0 safeAuth
        if (allowRenewal && hasLtp0 && (missingH5Pair || jwtExpired || jwtExpiringSoon)) {
            attemptedSafeAuth = true
            when (val renewal = trySafeAuthRenewal(workingMap, resolvedDid, nowMs)) {
                is SafeAuthOutcome.Renewed -> {
                    workingMap = renewal.updatedCookies
                    wasRenewed = true
                }
                is SafeAuthOutcome.TransientFailure -> {
                    safeAuthTransientReason = renewal.reason
                }
                SafeAuthOutcome.Rejected -> Unit
            }
        }

        val postStep1CookieStr = PlatformCookieUtils.encodeCookieHeader(workingMap)
        val postStep1Nick = DouyuCookieSanitizer.extractUserSummary(postStep1CookieStr)
        val postStep1Uid = DouyuCookieSanitizer.extractUid(postStep1CookieStr)
        val currentAcfAuth = workingMap["acf_auth"]?.trim().orEmpty()
        val currentAcfJwt = workingMap["acf_jwt_token"]?.trim().orEmpty()
        val checkNowSec = clockMs() / 1000L

        // Step 2: Verify local H5 pair presence and JWT exp after Step 1
        if (
            currentAcfAuth.isEmpty() ||
            currentAcfJwt.isEmpty() ||
            DouyuCookieSanitizer.isJwtExpired(currentAcfJwt, checkNowSec)
        ) {
            if (safeAuthTransientReason != null) {
                return PlatformSessionCheckResult.TransientError(safeAuthTransientReason)
            }
            return PlatformSessionCheckResult.Expired(
                reason = "斗鱼登录令牌已过期，请重新登录",
                previousAccountName = postStep1Nick,
                previousAccountId = postStep1Uid
            )
        }

        // Step 3: Server-side authoritative session validation via specialHeadList
        return when (val headCheck = executeSpecialHeadListCheck(workingMap, resolvedDid)) {
            is SpecialHeadListOutcome.TransientFailure ->
                PlatformSessionCheckResult.TransientError(headCheck.reason)

            SpecialHeadListOutcome.Valid ->
                buildValidDouyuSessionResult(
                    rawCookie = rawCookie,
                    workingMap = workingMap,
                    resolvedDid = resolvedDid,
                    wasRenewed = wasRenewed
                )

            SpecialHeadListOutcome.AuthExpired -> {
                if (!attemptedSafeAuth && allowRenewal && hasLtp0) {
                    val prevAcfAuth = currentAcfAuth
                    when (val retryRenewal = trySafeAuthRenewal(workingMap, resolvedDid, clockMs())) {
                        is SafeAuthOutcome.TransientFailure ->
                            return PlatformSessionCheckResult.TransientError(retryRenewal.reason)

                        is SafeAuthOutcome.Renewed -> {
                            val newAcfAuth = retryRenewal.updatedCookies["acf_auth"]?.trim().orEmpty()
                            val newAcfJwt = retryRenewal.updatedCookies["acf_jwt_token"]?.trim().orEmpty()
                            if (
                                newAcfAuth.isNotEmpty() &&
                                newAcfAuth != prevAcfAuth &&
                                newAcfJwt.isNotEmpty() &&
                                !DouyuCookieSanitizer.isJwtExpired(newAcfJwt, clockMs() / 1000L)
                            ) {
                                workingMap = retryRenewal.updatedCookies
                                wasRenewed = true
                                when (val recheck = executeSpecialHeadListCheck(workingMap, resolvedDid)) {
                                    is SpecialHeadListOutcome.TransientFailure ->
                                        return PlatformSessionCheckResult.TransientError(recheck.reason)

                                    SpecialHeadListOutcome.Valid ->
                                        return buildValidDouyuSessionResult(
                                            rawCookie = rawCookie,
                                            workingMap = workingMap,
                                            resolvedDid = resolvedDid,
                                            wasRenewed = true
                                        )

                                    SpecialHeadListOutcome.AuthExpired -> Unit
                                }
                            }
                        }

                        SafeAuthOutcome.Rejected -> Unit
                    }
                }

                val finalCookieStr = PlatformCookieUtils.encodeCookieHeader(workingMap)
                PlatformSessionCheckResult.Expired(
                    reason = "斗鱼登录态已失效，请重新登录",
                    previousAccountName = DouyuCookieSanitizer.extractUserSummary(finalCookieStr)
                        .ifBlank { postStep1Nick },
                    previousAccountId = DouyuCookieSanitizer.extractUid(finalCookieStr)
                        .ifBlank { postStep1Uid }
                )
            }
        }
    }

    private fun buildValidDouyuSessionResult(
        rawCookie: String,
        workingMap: LinkedHashMap<String, String>,
        resolvedDid: String,
        wasRenewed: Boolean
    ): PlatformSessionCheckResult.Valid {
        val mapWithDid = LinkedHashMap(workingMap)
        mapWithDid.putIfAbsent("dy_did", resolvedDid)
        mapWithDid.putIfAbsent("acf_did", resolvedDid)
        val encoded = PlatformCookieUtils.encodeCookieHeader(mapWithDid)
        val nick = DouyuCookieSanitizer.extractUserSummary(encoded)
        val uid = DouyuCookieSanitizer.extractUid(encoded)
        val updatedJwtExp = mapWithDid["acf_jwt_token"]?.let {
            DouyuCookieSanitizer.parseJwtExpiryEpochSec(it)
        }
        val updatedCookie = if (wasRenewed && encoded != rawCookie.trim()) encoded else null
        return PlatformSessionCheckResult.Valid(
            updatedCookie = updatedCookie,
            autoRenewed = wasRenewed,
            accountName = nick,
            accountId = uid,
            expiresAtEpochSec = updatedJwtExp
        )
    }

    /**
     * Exchanges Douyu Passport `LTP0` for fresh `acf_auth`, `acf_jwt_token`, `acf_stk`, `acf_uid`,
     * and `acf_nickname` via `wgapi/member/passport/safeAuth` (falling back to
     * `/lapi/passport/iframe/safeAuth?client_id=1` when primary returns non-0 and non-16).
     */
    internal suspend fun trySafeAuthRenewal(
        sourceCookies: Map<String, String>,
        resolvedDid: String,
        nowMs: Long
    ): SafeAuthOutcome {
        val reqMap = LinkedHashMap(sourceCookies)
        reqMap.putIfAbsent("dy_did", resolvedDid)
        reqMap.putIfAbsent("acf_did", resolvedDid)
        val fullCookieHeader = PlatformCookieUtils.encodeCookieHeader(reqMap)

        val primaryUrl = SAFE_AUTH_PRIMARY_URL.toHttpUrl().newBuilder()
            .addQueryParameter("client_id", "1")
            .addEncodedQueryParameter("redirect_url", "https%3A%2F%2Fwww.douyu.com%2F")
            .addQueryParameter("did", resolvedDid)
            .addQueryParameter("t", nowMs.toString())
            .build()
            .toString()

        val primaryResult = executeSafeAuthEndpoint(primaryUrl, fullCookieHeader)
        val winningSetCookies: List<String> = when (primaryResult) {
            is SingleSafeAuthEndpointResult.Ok -> primaryResult.setCookies
            is SingleSafeAuthEndpointResult.TransientFailure ->
                return SafeAuthOutcome.TransientFailure(primaryResult.reason)
            is SingleSafeAuthEndpointResult.BusinessError -> {
                if (primaryResult.errorCode == SAFE_AUTH_ERR_NOT_LOGGED_IN) {
                    return SafeAuthOutcome.Rejected
                }
                when (val fallbackResult = executeSafeAuthEndpoint(SAFE_AUTH_FALLBACK_URL, fullCookieHeader)) {
                    is SingleSafeAuthEndpointResult.Ok -> fallbackResult.setCookies
                    is SingleSafeAuthEndpointResult.TransientFailure ->
                        return SafeAuthOutcome.TransientFailure(fallbackResult.reason)
                    is SingleSafeAuthEndpointResult.BusinessError ->
                        return SafeAuthOutcome.Rejected
                }
            }
        }

        val updatedMap = LinkedHashMap(reqMap)
        PlatformCookieUtils.applySetCookieHeaders(
            target = updatedMap,
            setCookieHeaders = winningSetCookies,
            honorDeletions = true,
            protectedKeys = SAFE_AUTH_PROTECTED_KEYS
        )
        updatedMap.putIfAbsent("dy_did", resolvedDid)
        updatedMap.putIfAbsent("acf_did", resolvedDid)

        val newAcfAuth = updatedMap["acf_auth"]?.trim().orEmpty()
        val newAcfJwt = updatedMap["acf_jwt_token"]?.trim().orEmpty()
        if (newAcfAuth.isEmpty() || newAcfJwt.isEmpty()) {
            return SafeAuthOutcome.Rejected
        }

        signer.invalidate(resolvedDid)
        return SafeAuthOutcome.Renewed(updatedMap)
    }

    private suspend fun executeSafeAuthEndpoint(
        url: String,
        fullCookieHeader: String
    ): SingleSafeAuthEndpointResult = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .get()
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.7")
            .header("Referer", "https://www.douyu.com/")
            .header("Origin", "https://www.douyu.com")
            .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
            .header("Cookie", fullCookieHeader)
            .build()

        val (bodyText, setCookies) = try {
            httpClient.newCall(request).useCancellable { resp ->
                if (!resp.isSuccessful) {
                    return@withContext SingleSafeAuthEndpointResult.TransientFailure(
                        "斗鱼 safeAuth 续期服务暂时不可用 (HTTP ${resp.code})"
                    )
                }
                val text = resp.body.readUtf8Limited(MAX_AUTH_JSON_BYTES, "Douyu safeAuth").trim()
                text to PlatformCookieUtils.collectRedirectChainSetCookies(resp)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: IOException) {
            return@withContext SingleSafeAuthEndpointResult.TransientFailure(
                "斗鱼 safeAuth 续期网络异常: ${e.message ?: e::class.simpleName}"
            )
        } catch (e: Exception) {
            return@withContext SingleSafeAuthEndpointResult.TransientFailure(
                "斗鱼 safeAuth 续期异常: ${e.message ?: e::class.simpleName}"
            )
        }

        val startBrace = bodyText.indexOf('{')
        val endBrace = bodyText.lastIndexOf('}')
        if (startBrace < 0 || endBrace <= startBrace || bodyText.startsWith("<")) {
            return@withContext SingleSafeAuthEndpointResult.TransientFailure("斗鱼 safeAuth 返回非 JSON 响应")
        }
        val root = try {
            json.parseToJsonElement(bodyText.substring(startBrace, endBrace + 1)).jsonObject
        } catch (_: Exception) {
            return@withContext SingleSafeAuthEndpointResult.TransientFailure("斗鱼 safeAuth JSON 解析失败")
        }

        val errCode = root.intField("error") ?: root.intField("code")
            ?: return@withContext SingleSafeAuthEndpointResult.TransientFailure("斗鱼 safeAuth 缺少状态码")
        if (errCode == 0) {
            SingleSafeAuthEndpointResult.Ok(setCookies)
        } else {
            SingleSafeAuthEndpointResult.BusinessError(errCode)
        }
    }

    private suspend fun executeSpecialHeadListCheck(
        cookieMap: Map<String, String>,
        resolvedDid: String
    ): SpecialHeadListOutcome = withContext(Dispatchers.IO) {
        val reqCookies = LinkedHashMap(cookieMap)
        reqCookies.putIfAbsent("dy_did", resolvedDid)
        reqCookies.putIfAbsent("acf_did", resolvedDid)

        val request = Request.Builder()
            .url(SPECIAL_HEAD_LIST_URL)
            .get()
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.7")
            .header("Referer", "https://www.douyu.com/")
            .header("X-Requested-With", "XMLHttpRequest")
            .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
            .header("Cookie", PlatformCookieUtils.encodeCookieHeader(reqCookies))
            .build()

        val bodyText = try {
            httpClient.newCall(request).useCancellable { resp ->
                if (resp.code == 401) {
                    return@withContext SpecialHeadListOutcome.AuthExpired
                }
                if (!resp.isSuccessful) {
                    return@withContext SpecialHeadListOutcome.TransientFailure(
                        "斗鱼登录校验服务暂时不可用 (HTTP ${resp.code})"
                    )
                }
                resp.body.readUtf8Limited(MAX_AUTH_JSON_BYTES, "Douyu specialHeadList").trim()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: IOException) {
            return@withContext SpecialHeadListOutcome.TransientFailure(
                "斗鱼登录校验网络异常: ${e.message ?: e::class.simpleName}"
            )
        } catch (e: Exception) {
            return@withContext SpecialHeadListOutcome.TransientFailure(
                "斗鱼登录校验异常: ${e.message ?: e::class.simpleName}"
            )
        }

        if (!bodyText.startsWith("{") || !bodyText.endsWith("}")) {
            return@withContext SpecialHeadListOutcome.TransientFailure("斗鱼登录校验返回非 JSON 响应")
        }
        val root = try {
            json.parseToJsonElement(bodyText).jsonObject
        } catch (_: Exception) {
            return@withContext SpecialHeadListOutcome.TransientFailure("斗鱼登录校验 JSON 解析失败")
        }

        val errCode = root.intField("error") ?: root.intField("code")
            ?: return@withContext SpecialHeadListOutcome.TransientFailure("斗鱼登录校验响应缺少状态码")
        when {
            errCode == 0 -> SpecialHeadListOutcome.Valid
            errCode in SPECIAL_HEAD_LIST_EXPIRED_CODES -> SpecialHeadListOutcome.AuthExpired
            else -> SpecialHeadListOutcome.TransientFailure("斗鱼校验接口返回异常状态 (error=$errCode)")
        }
    }

    suspend fun prepareStreamAuthWithInlineRenewal(): Pair<SanitizedDouyuAuth, String> {
        val rawStoredCookie = authStore?.getCookie(Platform.DOUYU).orEmpty()
        val hasExpiredAlert = authStore?.getAuthHealth(Platform.DOUYU)?.hasExpiredAlert == true
        val nowSec = clockMs() / 1000L

        if (rawStoredCookie.isBlank() || hasExpiredAlert) {
            val fallbackDid = DouyuCookieSanitizer.parseCookieMap(rawStoredCookie).let { map ->
                map["dy_did"]?.takeIf(String::isNotBlank) ?: map["acf_did"]?.takeIf(String::isNotBlank)
            } ?: deviceDid
            return DouyuCookieSanitizer.sanitize(null, fallbackDid = fallbackDid, nowEpochSec = nowSec) to ""
        }

        val parsedMap = PlatformCookieUtils.parseCookieHeader(rawStoredCookie)
        val acfAuth = parsedMap["acf_auth"]?.trim().orEmpty()
        val acfJwt = parsedMap["acf_jwt_token"]?.trim().orEmpty()
        val hasLtp0 = !parsedMap["LTP0"].isNullOrBlank()
        val fallbackDid = parsedMap["dy_did"]?.takeIf(String::isNotBlank)
            ?: parsedMap["acf_did"]?.takeIf(String::isNotBlank)
            ?: deviceDid
        val localJwtExpired = acfJwt.isNotEmpty() && DouyuCookieSanitizer.isJwtExpired(acfJwt, nowSec)
        val missingH5Pair = acfAuth.isEmpty() || acfJwt.isEmpty()

        if ((localJwtExpired || missingH5Pair) && hasLtp0) {
            return when (val renewed = inspectAndRenewSession(rawStoredCookie, allowRenewal = true)) {
                is PlatformSessionCheckResult.Valid -> {
                    val freshCookie = renewed.updatedCookie?.takeIf(String::isNotBlank) ?: rawStoredCookie
                    if (!renewed.updatedCookie.isNullOrBlank()) {
                        authStore?.updateCookieIfMatch(Platform.DOUYU, rawStoredCookie, renewed.updatedCookie)
                    }
                    val sanitized = DouyuCookieSanitizer.sanitize(
                        rawCookie = freshCookie,
                        fallbackDid = fallbackDid,
                        nowEpochSec = clockMs() / 1000L
                    )
                    sanitized to (if (sanitized.hasH5Session) freshCookie else "")
                }
                is PlatformSessionCheckResult.Expired,
                is PlatformSessionCheckResult.InvalidFormat -> {
                    authStore?.notifyAuthAnomaly(Platform.DOUYU, rawStoredCookie, "douyu_auth_expired")
                    DouyuCookieSanitizer.sanitize(null, fallbackDid = fallbackDid, nowEpochSec = nowSec) to ""
                }
                is PlatformSessionCheckResult.TransientError,
                PlatformSessionCheckResult.NotLoggedIn -> {
                    DouyuCookieSanitizer.sanitize(null, fallbackDid = fallbackDid, nowEpochSec = nowSec) to ""
                }
            }
        }

        if (localJwtExpired) {
            authStore?.notifyAuthAnomaly(Platform.DOUYU, rawStoredCookie, "douyu_auth_expired")
            return DouyuCookieSanitizer.sanitize(null, fallbackDid = fallbackDid, nowEpochSec = nowSec) to ""
        }

        val sanitized = DouyuCookieSanitizer.sanitize(
            rawCookie = rawStoredCookie,
            fallbackDid = fallbackDid,
            nowEpochSec = nowSec
        )
        return sanitized to (if (sanitized.hasH5Session) rawStoredCookie else "")
    }

    companion object {
        private const val QR_GENERATE_URL = "https://passport.douyu.com/scan/generateCode"
        private const val QR_CHECK_URL = "https://passport.douyu.com/japi/scan/auth"
        private const val QR_LOGIN_REFERER = "https://passport.douyu.com/index/login?type=login&client_id=1"
        private const val SAFE_AUTH_PRIMARY_URL = "https://passport.douyu.com/wgapi/member/passport/safeAuth"
        private const val SAFE_AUTH_FALLBACK_URL =
            "https://passport.douyu.com/lapi/passport/iframe/safeAuth?client_id=1"
        private const val SPECIAL_HEAD_LIST_URL =
            "https://www.douyu.com/wgapi/livenc/liveweb/follow/specialHeadList"
        private const val SAFE_AUTH_ERR_NOT_LOGGED_IN = 16
        private const val MAX_AUTH_JSON_BYTES = 1024 * 1024

        private val SAFE_AUTH_PROTECTED_KEYS = setOf("LTP0", "dy_did", "acf_did")
        private val SPECIAL_HEAD_LIST_EXPIRED_CODES = setOf(-1, 901, -99, 16)
    }
}
