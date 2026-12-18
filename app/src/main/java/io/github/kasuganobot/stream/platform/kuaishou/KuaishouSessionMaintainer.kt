package io.github.kasuganobot.stream.platform.kuaishou

import io.github.kasuganobot.stream.core.log.LogSanitizer
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.network.readUtf8Limited
import io.github.kasuganobot.stream.core.network.useCancellable
import io.github.kasuganobot.stream.core.platform.PlatformAuthStore
import io.github.kasuganobot.stream.core.platform.PlatformCookieUtils
import io.github.kasuganobot.stream.core.platform.PlatformSessionCheckResult
import io.github.kasuganobot.stream.core.platform.QrLoginSession
import io.github.kasuganobot.stream.core.platform.QrPollStatus
import io.github.kasuganobot.stream.platform.kuaishou.KuaishouInitialStateParser.intOrNull
import io.github.kasuganobot.stream.platform.kuaishou.KuaishouInitialStateParser.objectOrNull
import io.github.kasuganobot.stream.platform.kuaishou.KuaishouInitialStateParser.stringOrEmpty
import java.io.IOException
import java.net.URLEncoder
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Handles Kuaishou QR login delegation, saved-cookie normalization & WebView补票,
 * `/live_api/baseuser/userinfo` health verification, and zero-HTML 2-hop `passToken -> /rest/infra/sts`
 * silent session renewal.
 */
internal class KuaishouSessionMaintainer(
    private val authStore: PlatformAuthStore?,
    private val noRedirectClient: OkHttpClient,
    private val qrLoginClient: KuaishouQrLoginClient,
    private val liveBaseUrl: String,
    private val idBaseUrl: String,
    private val userinfoUrl: String,
    private val passTokenLoginUrl: String,
    private val clockMs: () -> Long,
    private val onSessionRenewed: () -> Unit
) {
    private val inlineRenewalMutex = Mutex()

    suspend fun createQrLoginSession(): Result<QrLoginSession> =
        qrLoginClient.createQrLoginSession()

    suspend fun pollQrLoginSession(session: QrLoginSession): Result<QrPollStatus> =
        qrLoginClient.pollQrLoginSession(session)

    suspend fun enrichSavedCookie(rawCookie: String): String {
        if (rawCookie.isBlank()) return ""
        val cookieMap = KuaishouCookieHelper.parseCookieMap(rawCookie)
        if (cookieMap.isEmpty()) return ""

        KuaishouCookieHelper.ensureBaseEnvironmentCookies(cookieMap, clockMs())
        val normalized = KuaishouCookieHelper.formatCookieMap(cookieMap)
        if (!KuaishouCookieHelper.hasAuthenticatedToken(normalized)) {
            return normalized
        }
        val hasCompleteLiveTokens = KuaishouCookieHelper.hasLiveWebSt(normalized) &&
            !cookieMap["kuaishou.live.web_ph"].isNullOrBlank()
        if (hasCompleteLiveTokens) {
            return normalized
        }

        val checkResult = try {
            inspectAndRenewSession(normalized, allowRenewal = true)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }

        return when (checkResult) {
            is PlatformSessionCheckResult.Valid ->
                checkResult.updatedCookie?.takeIf { it.isNotBlank() } ?: normalized
            else -> normalized
        }
    }

    suspend fun inspectAndRenewSession(
        rawCookie: String,
        allowRenewal: Boolean
    ): PlatformSessionCheckResult {
        if (rawCookie.isBlank()) return PlatformSessionCheckResult.NotLoggedIn

        val baseCookieMap = KuaishouCookieHelper.parseCookieMap(rawCookie)
        val normalizedCookie = KuaishouCookieHelper.formatCookieMap(baseCookieMap)
        if (!KuaishouCookieHelper.hasAuthenticatedToken(normalizedCookie)) {
            return PlatformSessionCheckResult.InvalidFormat(
                "缺少快手核心登录凭证 passToken / kuaishou.live.web_st"
            )
        }

        val prevNick = KuaishouCookieHelper.extractDecodedNickname(normalizedCookie)
        val prevUid = KuaishouCookieHelper.extractUserId(normalizedCookie)

        // Step 1: Verify short-lived `kuaishou.live.web_st` via lightweight JSON POST /live_api/baseuser/userinfo
        if (KuaishouCookieHelper.hasLiveWebSt(normalizedCookie)) {
            when (val step1 = checkLiveUserInfoSession(baseCookieMap)) {
                is UserInfoCheckOutcome.Active -> {
                    val updatedMap = LinkedHashMap<String, String>(baseCookieMap)
                    PlatformCookieUtils.applySetCookieHeaders(
                        target = updatedMap,
                        setCookieHeaders = step1.setCookies,
                        honorDeletions = false,
                        protectedKeys = PROTECTED_RENEWAL_COOKIE_KEYS
                    )
                    if (step1.ownerId.isNotBlank() && prevUid.isEmpty()) {
                        updatedMap["userId"] = step1.ownerId
                    }
                    if (step1.ownerName.isNotBlank()) {
                        updatedMap["userName"] = KuaishouCookieHelper.encodeCookieComponent(step1.ownerName)
                    }
                    val candidateCookie = KuaishouCookieHelper.formatCookieMap(updatedMap)
                    val ifChanged = if (candidateCookie != rawCookie.trim()) candidateCookie else null
                    return PlatformSessionCheckResult.Valid(
                        updatedCookie = ifChanged,
                        autoRenewed = false,
                        accountName = step1.ownerName.ifBlank { prevNick },
                        accountId = step1.ownerId.ifBlank { prevUid }
                    )
                }

                is UserInfoCheckOutcome.TransientFailure ->
                    return PlatformSessionCheckResult.TransientError(step1.reason)

                is UserInfoCheckOutcome.AuthExpired -> {
                    // Proceed to Step 2 silent passToken STS renewal
                }
            }
        }

        // Step 2: Silent renewal via `passToken` 2-hop STS exchange (zero HTML SSR, zero sig4)
        if (!allowRenewal || !KuaishouCookieHelper.hasPassToken(normalizedCookie)) {
            return PlatformSessionCheckResult.Expired(
                reason = "快手直播会话已过期，请重新登录",
                previousAccountName = prevNick,
                previousAccountId = prevUid
            )
        }

        // Work strictly on an isolated temporary cookie map so server `Max-Age=0` deletions never pollute rawCookie
        val tempCookieMap = LinkedHashMap<String, String>(baseCookieMap)
        KuaishouCookieHelper.ensureBaseEnvironmentCookies(tempCookieMap, clockMs())

        // Step 2.1: POST id.kuaishou.com/pass/kuaishou/login/passToken
        val passTokenReq = Request.Builder()
            .url(passTokenLoginUrl)
            .post(PASSTOKEN_LOGIN_FORM_BODY.toRequestBody(FORM_URLENCODED_MEDIA_TYPE))
            .header("User-Agent", KuaishouCookieHelper.KUAISHOU_DESKTOP_UA)
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", KuaishouCookieHelper.ACCEPT_LANGUAGE_ZH)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("Origin", KuaishouCookieHelper.KUAISHOU_LIVE_ORIGIN)
            .header("Referer", KuaishouCookieHelper.KUAISHOU_LIVE_REFERER)
            .header("Cookie", KuaishouCookieHelper.formatCookieMap(tempCookieMap))
            .build()

        val (passTokenCode, passTokenBody, passTokenSetCookies) = try {
            withContext(Dispatchers.IO) {
                noRedirectClient.newCall(passTokenReq).useCancellable { resp ->
                    val setCookies = resp.headers("Set-Cookie")
                    val text = resp.body.readUtf8Limited(MAX_API_JSON_BYTES, "快手换票响应")
                    Triple(resp.code, text, setCookies)
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val safeReason = LogSanitizer.sanitize(t.message ?: t::class.simpleName ?: "network error")
            return PlatformSessionCheckResult.TransientError("快手换票请求异常: $safeReason")
        }

        if (passTokenCode !in 200..299) {
            return PlatformSessionCheckResult.TransientError("快手换票服务异常 (HTTP $passTokenCode)")
        }

        val passTokenJson = runCatching {
            KuaishouInitialStateParser.lenientJson.parseToJsonElement(passTokenBody) as? JsonObject
        }.getOrNull() ?: return PlatformSessionCheckResult.TransientError("快手换票响应格式异常")

        val passResult = passTokenJson.intOrNull("result") ?: -1
        if (passResult == PASSTOKEN_EXPIRED_RESULT_CODE) {
            return PlatformSessionCheckResult.Expired(
                reason = "快手登录凭证已过期，请重新登录",
                previousAccountName = prevNick,
                previousAccountId = prevUid
            )
        }
        if (passResult != 1) {
            return PlatformSessionCheckResult.TransientError("快手换票暂不可用 (result=$passResult)")
        }

        PlatformCookieUtils.applySetCookieHeaders(
            target = tempCookieMap,
            setCookieHeaders = passTokenSetCookies,
            honorDeletions = false,
            protectedKeys = PROTECTED_RENEWAL_COOKIE_KEYS
        )
        absorbPassTokenJsonFields(passTokenJson, tempCookieMap)

        // Step 2.2: 2-hop STS cookie exchange using noRedirectClient (STRICTLY never visiting `/` HTML homepage!)
        val stsUrl = passTokenJson.stringOrEmpty("stsUrl").trim()
        try {
            if (stsUrl.isNotEmpty() && isTrustedStsUrl(stsUrl)) {
                executeTwoHopStsExchange(stsUrl, tempCookieMap)
            } else {
                val effectiveLiveOrigin = resolveEffectiveLiveOrigin()
                val liveRoot = "$effectiveLiveOrigin/"
                val stsCallbackTarget = "$effectiveLiveOrigin/rest/infra/sts" +
                    "?followUrl=${urlEncode(liveRoot)}&setRootDomain=false"
                val separator = if (passTokenLoginUrl.contains('?')) '&' else '?'
                val hop1Url = "$passTokenLoginUrl${separator}callback=${urlEncode(stsCallbackTarget)}" +
                    "&sid=${KuaishouQrLoginClient.SID_KUAISHOU_LIVE_WEB}"
                executeTwoHopStsExchange(hop1Url, tempCookieMap)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val safeReason = LogSanitizer.sanitize(t.message ?: t::class.simpleName ?: "STS error")
            return PlatformSessionCheckResult.TransientError("快手 STS 换票异常: $safeReason")
        }

        // Step 2.3: Re-verify newly minted `kuaishou.live.web_st` via POST /live_api/baseuser/userinfo
        return when (val recheck = checkLiveUserInfoSession(tempCookieMap)) {
            is UserInfoCheckOutcome.Active -> {
                PlatformCookieUtils.applySetCookieHeaders(
                    target = tempCookieMap,
                    setCookieHeaders = recheck.setCookies,
                    honorDeletions = false,
                    protectedKeys = PROTECTED_RENEWAL_COOKIE_KEYS
                )
                val existingUid = KuaishouCookieHelper.extractUserId(
                    KuaishouCookieHelper.formatCookieMap(tempCookieMap)
                )
                if (recheck.ownerId.isNotBlank() && existingUid.isEmpty()) {
                    tempCookieMap["userId"] = recheck.ownerId
                }
                if (recheck.ownerName.isNotBlank()) {
                    tempCookieMap["userName"] = KuaishouCookieHelper.encodeCookieComponent(recheck.ownerName)
                }
                val mergedCookie = KuaishouCookieHelper.formatCookieMap(tempCookieMap)
                onSessionRenewed()
                PlatformSessionCheckResult.Valid(
                    updatedCookie = mergedCookie,
                    autoRenewed = true,
                    accountName = recheck.ownerName.ifBlank { prevNick },
                    accountId = recheck.ownerId.ifBlank {
                        KuaishouCookieHelper.extractUserId(mergedCookie).ifBlank { prevUid }
                    }
                )
            }

            else -> PlatformSessionCheckResult.TransientError("快手换票复验未通过")
        }
    }

    suspend fun resolveEffectiveUserAuth(): KuaishouExtractor.ResolvedUserAuth? {
        if (authStore?.getAuthHealth(Platform.KUAISHOU)?.hasExpiredAlert == true) {
            return null
        }
        val rawStored = authStore?.getCookie(Platform.KUAISHOU).orEmpty()
        if (rawStored.isBlank()) return null
        val sanitized = KuaishouCookieHelper.sanitizeCookieHeader(rawStored)
        if (!KuaishouCookieHelper.hasAuthenticatedToken(sanitized)) return null
        if (KuaishouCookieHelper.hasLiveWebSt(sanitized)) {
            return KuaishouExtractor.ResolvedUserAuth(
                rawStoredCookie = rawStored,
                sanitizedCookie = sanitized
            )
        }

        return inlineRenewalMutex.withLock {
            if (authStore?.getAuthHealth(Platform.KUAISHOU)?.hasExpiredAlert == true) {
                return@withLock null
            }
            val latestRaw = authStore?.getCookie(Platform.KUAISHOU).orEmpty()
            if (latestRaw.isBlank()) return@withLock null
            val latestSanitized = KuaishouCookieHelper.sanitizeCookieHeader(latestRaw)
            if (!KuaishouCookieHelper.hasAuthenticatedToken(latestSanitized)) return@withLock null
            if (KuaishouCookieHelper.hasLiveWebSt(latestSanitized)) {
                return@withLock KuaishouExtractor.ResolvedUserAuth(
                    rawStoredCookie = latestRaw,
                    sanitizedCookie = latestSanitized
                )
            }
            if (!KuaishouCookieHelper.hasPassToken(latestSanitized)) {
                return@withLock null
            }

            when (val renewal = inspectAndRenewSession(latestSanitized, allowRenewal = true)) {
                is PlatformSessionCheckResult.Valid -> {
                    val renewedCookie = renewal.updatedCookie?.takeIf { it.isNotBlank() } ?: latestSanitized
                    val updated = authStore?.updateCookieIfMatch(
                        Platform.KUAISHOU,
                        latestRaw,
                        renewedCookie
                    ) ?: false
                    val effectiveRaw = if (updated) {
                        renewedCookie
                    } else {
                        authStore?.getCookie(Platform.KUAISHOU)?.takeIf { it.isNotBlank() } ?: renewedCookie
                    }
                    val effectiveSanitized = KuaishouCookieHelper.sanitizeCookieHeader(effectiveRaw)
                    if (KuaishouCookieHelper.hasAuthenticatedToken(effectiveSanitized)) {
                        KuaishouExtractor.ResolvedUserAuth(
                            rawStoredCookie = effectiveRaw,
                            sanitizedCookie = effectiveSanitized
                        )
                    } else {
                        null
                    }
                }

                is PlatformSessionCheckResult.Expired -> {
                    authStore?.notifyAuthAnomaly(
                        Platform.KUAISHOU,
                        latestRaw,
                        KuaishouExtractor.AUTH_ANOMALY_REASON_DEGRADED
                    )
                    null
                }

                else -> null
            }
        }
    }

    private sealed interface UserInfoCheckOutcome {
        data class Active(
            val ownerId: String,
            val ownerName: String,
            val setCookies: List<String>
        ) : UserInfoCheckOutcome

        data class AuthExpired(val code: Int) : UserInfoCheckOutcome
        data class TransientFailure(val reason: String) : UserInfoCheckOutcome
    }

    private suspend fun checkLiveUserInfoSession(
        cookieMap: Map<String, String>
    ): UserInfoCheckOutcome {
        val cookieHeader = KuaishouCookieHelper.formatCookieMap(cookieMap)
        val reqBuilder = Request.Builder()
            .url(userinfoUrl)
            .post("{}".toRequestBody(JSON_MEDIA_TYPE))
            .header("Content-Type", "application/json;charset=UTF-8")
            .header("Origin", KuaishouCookieHelper.KUAISHOU_LIVE_ORIGIN)
            .header("Referer", KuaishouCookieHelper.KUAISHOU_LIVE_REFERER)
            .header("User-Agent", KuaishouCookieHelper.KUAISHOU_DESKTOP_UA)
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", KuaishouCookieHelper.ACCEPT_LANGUAGE_ZH)
        if (cookieHeader.isNotEmpty()) {
            reqBuilder.header("Cookie", cookieHeader)
        }

        val (statusCode, bodyText, setCookies) = try {
            withContext(Dispatchers.IO) {
                noRedirectClient.newCall(reqBuilder.build()).useCancellable { resp ->
                    val respSetCookies = resp.headers("Set-Cookie")
                    val text = resp.body.readUtf8Limited(MAX_API_JSON_BYTES, "快手会话校验响应")
                    Triple(resp.code, text, respSetCookies)
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val safeMsg = LogSanitizer.sanitize(t.message ?: t::class.simpleName ?: "network error")
            return UserInfoCheckOutcome.TransientFailure("快手会话校验网络异常: $safeMsg")
        }

        if (statusCode !in 200..299) {
            return UserInfoCheckOutcome.TransientFailure("快手会话校验服务异常 (HTTP $statusCode)")
        }

        val root = runCatching {
            KuaishouInitialStateParser.lenientJson.parseToJsonElement(bodyText) as? JsonObject
        }.getOrNull() ?: return UserInfoCheckOutcome.TransientFailure("快手会话校验响应非预期 JSON")

        val topResult = root.intOrNull("result")
        val dataObj = root.objectOrNull("data") ?: root
        val dataResult = dataObj.intOrNull("result")
        val kshellResult = dataObj.objectOrNull("kshellBalance")?.intOrNull("result")

        if (kshellResult == USERINFO_EXPIRED_KSHELL_CODE ||
            topResult == USERINFO_UNAUTHENTICATED_CODE ||
            dataResult == USERINFO_UNAUTHENTICATED_CODE ||
            topResult == USERINFO_EXPIRED_KSHELL_CODE ||
            dataResult == USERINFO_EXPIRED_KSHELL_CODE
        ) {
            val code = kshellResult ?: dataResult ?: topResult ?: USERINFO_EXPIRED_KSHELL_CODE
            return UserInfoCheckOutcome.AuthExpired(code)
        }

        val ownerInfo = dataObj.objectOrNull("ownerInfo")
        val rawOwnerId = ownerInfo?.stringOrEmpty("id")?.trim().orEmpty()
            .ifEmpty { ownerInfo?.stringOrEmpty("userId")?.trim().orEmpty() }
            .ifEmpty { ownerInfo?.stringOrEmpty("principalId")?.trim().orEmpty() }
        val ownerId = rawOwnerId.takeIf {
            it.isNotEmpty() &&
                it != "0" &&
                !it.equals("null", ignoreCase = true) &&
                !it.equals("undefined", ignoreCase = true)
        }.orEmpty()

        if (ownerId.isNotEmpty()) {
            val rawName = ownerInfo?.stringOrEmpty("name")?.trim().orEmpty()
                .ifEmpty { ownerInfo?.stringOrEmpty("userName")?.trim().orEmpty() }
            val cleanName = rawName.takeIf {
                it.isNotEmpty() &&
                    !it.equals("null", ignoreCase = true) &&
                    !it.equals("undefined", ignoreCase = true)
            }.orEmpty()
            return UserInfoCheckOutcome.Active(
                ownerId = ownerId,
                ownerName = cleanName,
                setCookies = setCookies
            )
        }

        return UserInfoCheckOutcome.TransientFailure("快手会话校验响应缺少用户信息")
    }

    private fun absorbPassTokenJsonFields(
        json: JsonObject,
        targetMap: MutableMap<String, String>
    ) {
        for (field in PASSTOKEN_JSON_COOKIE_FIELDS) {
            val value = json.stringOrEmpty(field).trim()
            if (value.isNotEmpty() &&
                value != "0" &&
                !value.equals("null", ignoreCase = true) &&
                !value.equals("deleted", ignoreCase = true)
            ) {
                targetMap[field] = value
            }
        }
        for ((key, elem) in json) {
            if (elem is JsonPrimitive && elem.isString) {
                val value = elem.content.trim()
                if (value.isNotEmpty() &&
                    !value.equals("deleted", ignoreCase = true) &&
                    (key.endsWith("_st") || key.endsWith("_ph") || key.endsWith(".at"))
                ) {
                    targetMap[key] = value
                }
            }
        }
    }

    private suspend fun executeTwoHopStsExchange(
        initialUrl: String,
        targetCookieMap: MutableMap<String, String>
    ) {
        withContext(Dispatchers.IO) {
            var currentUrl = initialUrl.toHttpUrlOrNull()
                ?: throw IOException("无效的快手 STS 换票地址")

            for (hop in 0 until 2) {
                if (!isTrustedStsHttpUrl(currentUrl) || isDisallowedHtmlExchangePath(currentUrl)) {
                    break
                }

                val cookieHeader = KuaishouCookieHelper.formatCookieMap(targetCookieMap)
                val reqBuilder = Request.Builder()
                    .url(currentUrl)
                    .get()
                    .header("User-Agent", KuaishouCookieHelper.KUAISHOU_DESKTOP_UA)
                    .header("Accept", "application/json, text/plain, */*")
                    .header("Accept-Language", KuaishouCookieHelper.ACCEPT_LANGUAGE_ZH)
                    .header("Referer", KuaishouCookieHelper.KUAISHOU_LIVE_REFERER)
                if (cookieHeader.isNotEmpty()) {
                    reqBuilder.header("Cookie", cookieHeader)
                }

                val nextUrl: HttpUrl? = noRedirectClient.newCall(reqBuilder.build()).useCancellable { resp ->
                    PlatformCookieUtils.applySetCookieHeaders(
                        target = targetCookieMap,
                        setCookieHeaders = resp.headers("Set-Cookie"),
                        honorDeletions = false,
                        protectedKeys = PROTECTED_RENEWAL_COOKIE_KEYS
                    )
                    if (currentUrl.encodedPath.contains("/infra/sts")) {
                        null
                    } else if (resp.code in 300..399) {
                        val location = resp.header("Location")?.trim().orEmpty()
                        if (location.isNotEmpty()) currentUrl.resolve(location) else null
                    } else {
                        null
                    }
                }

                if (nextUrl == null || !isTrustedStsHttpUrl(nextUrl) || isDisallowedHtmlExchangePath(nextUrl)) {
                    break
                }
                currentUrl = nextUrl
            }
        }
    }

    private fun resolveEffectiveLiveOrigin(): String {
        if (liveBaseUrl != KuaishouExtractor.DEFAULT_LIVE_BASE_URL) {
            return liveBaseUrl.trimEnd('/')
        }
        val parsedUserinfo = userinfoUrl.toHttpUrlOrNull() ?: return KuaishouExtractor.DEFAULT_LIVE_BASE_URL
        val isDefaultPort = (parsedUserinfo.scheme == "https" && parsedUserinfo.port == 443) ||
            (parsedUserinfo.scheme == "http" && parsedUserinfo.port == 80)
        return if (isDefaultPort) {
            "${parsedUserinfo.scheme}://${parsedUserinfo.host}"
        } else {
            "${parsedUserinfo.scheme}://${parsedUserinfo.host}:${parsedUserinfo.port}"
        }
    }

    private fun isTrustedStsUrl(rawUrl: String): Boolean {
        val parsed = rawUrl.toHttpUrlOrNull() ?: return false
        return isTrustedStsHttpUrl(parsed)
    }

    private fun isTrustedStsHttpUrl(url: HttpUrl): Boolean {
        val host = url.host.lowercase(Locale.ROOT)
        val configuredHosts = setOfNotNull(
            liveBaseUrl.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT),
            idBaseUrl.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT),
            userinfoUrl.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT),
            passTokenLoginUrl.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT)
        )
        if (host in configuredHosts) {
            return url.scheme.equals("https", ignoreCase = true) ||
                url.scheme.equals("http", ignoreCase = true)
        }
        if (!url.scheme.equals("https", ignoreCase = true)) return false
        return TRUSTED_STS_DOMAIN_SUFFIXES.any { suffix ->
            host == suffix || host.endsWith(".$suffix")
        }
    }

    private fun isDisallowedHtmlExchangePath(url: HttpUrl): Boolean {
        val path = url.encodedPath
        return path.isEmpty() ||
            path == "/" ||
            path.startsWith("/u/") ||
            path.startsWith("/cate") ||
            path.startsWith("/profile")
    }

    companion object {
        private const val USERINFO_EXPIRED_KSHELL_CODE = 6001
        private const val USERINFO_UNAUTHENTICATED_CODE = 109
        private const val PASSTOKEN_EXPIRED_RESULT_CODE = 100110000
        private const val PASSTOKEN_LOGIN_FORM_BODY =
            "sid=kuaishou.live.web&channelType=UNKNOWN&encryptHeaders="
        private const val MAX_API_JSON_BYTES = 4 * 1024 * 1024

        private val JSON_MEDIA_TYPE = "application/json;charset=UTF-8".toMediaType()
        private val FORM_URLENCODED_MEDIA_TYPE = "application/x-www-form-urlencoded".toMediaType()

        private val PROTECTED_RENEWAL_COOKIE_KEYS = setOf(
            "passToken",
            "did",
            "didv"
        )

        private val TRUSTED_STS_DOMAIN_SUFFIXES = listOf(
            "kuaishou.com",
            "gifshow.com"
        )

        private val PASSTOKEN_JSON_COOKIE_FIELDS = listOf(
            "userId",
            "bUserId",
            "passToken",
            "ssecurity",
            "kuaishou.live.web_st",
            "kuaishou.live.web_ph",
            "kuaishou.live.web.at"
        )

        private fun urlEncode(value: String): String =
            URLEncoder.encode(value, Charsets.UTF_8.name())
    }
}
