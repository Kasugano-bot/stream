package io.github.kasuganobot.stream.platform.douyin

import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.network.useCancellable
import io.github.kasuganobot.stream.core.platform.PlatformAuthStore
import io.github.kasuganobot.stream.core.platform.PlatformCookieUtils
import io.github.kasuganobot.stream.core.platform.PlatformSessionCheckResult
import io.github.kasuganobot.stream.core.platform.QrLoginSession
import io.github.kasuganobot.stream.core.platform.QrPollStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Official Douyin Passport Pure-HTTP QR Code Login client (`https://login.douyin.com`):
 * 1. [createQrLoginSession]: `GET /passport/web/get_qrcode/` signed with `x-tt-passport-aid-sign`
 *    (UTC-noon HMAC-SHA256), SHA-256 `sign`/`qs`/`p_no`, ephemeral NIST P-256 `bd-ticket-guard`
 *    keypair, and [DouyinCrypto.signAbogusV2] (`pageId = 6241, minor = 14`).
 * 2. [pollQrLoginSession]: `POST /passport/web/check_qrconnect/` polling scan status (`new`/`1`,
 *    `scanned`/`2`, `confirmed`/`3`, `expired`/`refused`/`4`/`5`) and harvesting authenticated
 *    `Set-Cookie` headers (`sessionid`, `sessionid_ss`, `sid_tt`, `uid_tt`, `sid_guard`, `odin_tt`)
 *    across trusted `*.douyin.com` / `*.amemv.com` HTTPS redirects.
 */
class DouyinQrLoginClient(
    private val httpClient: OkHttpClient = NetworkClientFactory.apiClient,
    private val authStore: PlatformAuthStore? = null,
    private val loginBaseUrl: String = DEFAULT_LOGIN_BASE_URL,
    private val userMeUrl: String = DEFAULT_USER_ME_URL,
    private val accountInfoUrl: String = DEFAULT_ACCOUNT_INFO_URL,
    private val tokenBeatUrl: String = DEFAULT_TOKEN_BEAT_URL,
    private val ttwidRegisterUrl: String = DouyinCookieHelper.URL_TTWID_REGISTER,
    private val ttwidFallbackHomeUrl: String = DouyinCookieHelper.URL_LIVE_HOME,
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    private val sessionLock = Any()
    private val sessions = LinkedHashMap<String, QrSessionState>()

    private val noRedirectClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    internal class QrSessionState(
        val pollKey: String,
        val qrToken: String,
        val verifyFp: String,
        val traceId: String,
        val portrait: String,
        val msToken: String,
        val rawPubKeyBase64: String,
        val sourceInfoEncoded: String,
        val createdAtMs: Long,
        val expireAtMs: Long,
        initialCookies: Map<String, String>
    ) {
        @Volatile
        var hasScanned: Boolean = false

        private val cookieMap = LinkedHashMap<String, String>(initialCookies)

        @Synchronized
        fun absorbResponseCookies(response: Response) {
            DouyinCookieHelper.absorbResponseChainIntoMap(response, cookieMap)
        }

        @Synchronized
        fun putCookie(name: String, value: String, overwrite: Boolean = true) {
            if (name.isBlank() || value.isBlank()) return
            if (overwrite || !cookieMap.containsKey(name)) {
                cookieMap[name] = value
            }
        }

        @Synchronized
        fun getCookie(name: String): String? =
            cookieMap[name] ?: cookieMap.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

        @Synchronized
        fun buildCookieHeader(): String = DouyinCookieHelper.formatCookieMap(cookieMap)
    }

    suspend fun createQrLoginSession(): Result<QrLoginSession> = runCatchingSuspend {
        val now = clockMs()
        evictStaleSessions(now)

        val fp = DouyinCrypto.generateVerifyFp(now)
        val trace = DouyinCrypto.generateRandomHex(8)
        val portrait = "${java.util.UUID.randomUUID()}.login"
        val msToken = DouyinCrypto.generateMsToken(184)
        val rawPubB64 = generateEphemeralP256PublicKeyBase64()
        val pollKey = DouyinCrypto.generateRandomHex(32)

        val guardClientJson = buildJsonObject {
            put("bd-ticket-guard-version", 2)
            put("bd-ticket-guard-iteration-version", 1)
            put("bd-ticket-guard-ree-public-key", rawPubB64)
            put("bd-ticket-guard-web-version", 2)
        }.toString()
        val guardClientB64 = Base64.getEncoder().encodeToString(guardClientJson.toByteArray(Charsets.UTF_8))
        val guardClientCookieVal = encodeTicketGuardCookieValue(guardClientB64)

        val seedCookies = LinkedHashMap<String, String>()
        seedCookies["s_v_web_id"] = fp
        seedCookies["biz_trace_id"] = trace
        seedCookies["bd_ticket_guard_client_data"] = guardClientCookieVal
        seedCookies["bd_ticket_guard_client_web_domain"] = "2"
        seedCookies["enter_pc_once"] = "1"
        seedCookies["passport_auth_mix_state"] = DouyinCrypto.generateRandomHex(48)
        seedCookies["msToken"] = msToken

        // Merge ttwid if readily available (best-effort, non-fatal if offline in unit tests)
        val ttwid = runCatching {
            DouyinCookieHelper.getOrFetchTtwid(httpClient = httpClient, clockMs = clockMs)
        }.getOrDefault("")
        if (ttwid.isNotEmpty()) {
            seedCookies["ttwid"] = ttwid
        }

        val sourceInfo = encodePassport(buildMinimalSourceInfoJson(now))
        val tempState = QrSessionState(
            pollKey = pollKey,
            qrToken = "",
            verifyFp = fp,
            traceId = trace,
            portrait = portrait,
            msToken = msToken,
            rawPubKeyBase64 = rawPubB64,
            sourceInfoEncoded = sourceInfo,
            createdAtMs = now,
            expireAtMs = now + DEFAULT_QR_CODE_TTL_MS,
            initialCookies = seedCookies
        )

        val extraParams = linkedMapOf(
            "next" to WWW_ORIGIN,
            "need_short_url" to "true",
            "need_logo" to "false",
            "is_new_login" to "1",
            "is_from_iesaccountsaas" to "1"
        )
        val queryParams = buildSignedPassportQueryParams(
            state = tempState,
            extra = extraParams,
            bodyParams = emptyMap(),
            includeFingerprint = false,
            nowMs = now
        )
        val signedUrl = DouyinCrypto.buildSignedUrl(
            baseUrl = "${loginBaseUrl.trimEnd('/')}$PATH_GET_QRCODE",
            params = queryParams,
            profile = DouyinCrypto.AbogusHostProfile.LIVE_DEFAULT,
            encodedBody = "",
            userAgent = DouyinCrypto.DOUYIN_USER_AGENT,
            nowMs = now
        )
        val (aidSignHeader, _) = passportAidSignature(PATH_GET_QRCODE, AID_DOUYIN_WEB, now)

        val request = buildPassportRequest(
            url = signedUrl,
            state = tempState,
            aidSignHeader = aidSignHeader,
            encodedFormBody = null,
            includeTicketGuardHeaders = false
        )

        val bodyText = withContext(Dispatchers.IO) {
            noRedirectClient.newCall(request).useCancellable { resp ->
                tempState.absorbResponseCookies(resp)
                if (!resp.isSuccessful) {
                    throw IOException("抖音获取登录二维码失败 (HTTP ${resp.code})")
                }
                readBoundedUtf8(resp, "get_qrcode")
            }
        }

        val root = jsonParser.parseToJsonElement(bodyText).jsonObject
        val dataObj = root["data"] as? JsonObject
            ?: throw IOException("抖音二维码响应缺少 data 字段")
        val errorCode = parseJsonLong(dataObj["error_code"], 0L)
        val message = parseJsonString(root["message"])
        if (errorCode != 0L || (message.isNotEmpty() && !message.equals("success", ignoreCase = true))) {
            val desc = parseJsonString(dataObj["description"]).ifBlank { "抖音二维码接口返回错误 ($errorCode)" }
            throw IOException(desc)
        }

        val token = parseJsonString(dataObj["token"]).trim()
        if (token.isEmpty() || token.length > MAX_TOKEN_LENGTH) {
            throw IOException("抖音二维码接口未返回有效 token")
        }

        val rawQrBase64 = parseJsonString(dataObj["qrcode"]).trim()
        val qrIndexUrl = parseJsonString(dataObj["qrcode_index_url"])
            .ifBlank { parseJsonString(dataObj["qrcode_url"]) }
            .trim()

        val qrContentUrl = decodeValidBase64PngDataUri(rawQrBase64)
            ?: qrIndexUrl.takeIf { it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true) }
            ?: throw IOException("抖音二维码接口未返回有效的 PNG 图片或扫码链接")

        val rawExpire = parseJsonLong(dataObj["expire_time"], 0L)
        val expireAtMs = resolveQrExpireAtMs(rawExpire = rawExpire, createdAtMs = now)

        val finalState = QrSessionState(
            pollKey = pollKey,
            qrToken = token,
            verifyFp = fp,
            traceId = trace,
            portrait = portrait,
            msToken = msToken,
            rawPubKeyBase64 = rawPubB64,
            sourceInfoEncoded = sourceInfo,
            createdAtMs = now,
            expireAtMs = expireAtMs,
            initialCookies = DouyinCookieHelper.parseCookieMap(tempState.buildCookieHeader())
        )
        storeSession(finalState, now)

        QrLoginSession(
            platform = Platform.DOUYIN,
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
        if (!state.hasScanned && now >= state.expireAtMs) {
            removeSession(pollKey)
            return@runCatchingSuspend QrPollStatus.Expired(EXPIRED_MESSAGE)
        }

        val bodyParams = linkedMapOf(
            "need_logo" to "false",
            "is_frontier" to "true",
            "token" to state.qrToken,
            "is_new_login" to "1",
            "next" to WWW_ORIGIN,
            "need_short_url" to "true"
        )
        val extraParams = linkedMapOf(
            "is_from_iesaccountsaas" to "1"
        )
        val queryParams = buildSignedPassportQueryParams(
            state = state,
            extra = extraParams,
            bodyParams = bodyParams,
            includeFingerprint = true,
            nowMs = now
        )
        val encodedBody = DouyinCrypto.encodeQueryParams(bodyParams)
        val signedUrl = DouyinCrypto.buildSignedUrl(
            baseUrl = "${loginBaseUrl.trimEnd('/')}$PATH_CHECK_QRCONNECT",
            params = queryParams,
            profile = DouyinCrypto.AbogusHostProfile.LIVE_DEFAULT,
            encodedBody = encodedBody,
            userAgent = DouyinCrypto.DOUYIN_USER_AGENT,
            nowMs = now
        )
        val (aidSignHeader, _) = passportAidSignature(PATH_CHECK_QRCONNECT, AID_DOUYIN_WEB, now)

        val request = buildPassportRequest(
            url = signedUrl,
            state = state,
            aidSignHeader = aidSignHeader,
            encodedFormBody = encodedBody,
            includeTicketGuardHeaders = true
        )

        val bodyText = withContext(Dispatchers.IO) {
            noRedirectClient.newCall(request).useCancellable { resp ->
                state.absorbResponseCookies(resp)
                if (!resp.isSuccessful && resp.code !in 300..399) {
                    throw IOException("抖音轮询扫码状态失败 (HTTP ${resp.code})")
                }
                readBoundedUtf8(resp, "check_qrconnect")
            }
        }

        if (bodyText.isBlank()) {
            return@runCatchingSuspend if (state.hasScanned) {
                QrPollStatus.ScannedWaitingConfirm
            } else {
                QrPollStatus.WaitingScan
            }
        }

        val root = jsonParser.parseToJsonElement(bodyText).jsonObject
        val dataObj = root["data"] as? JsonObject
            ?: return@runCatchingSuspend QrPollStatus.Error("抖音扫码状态响应缺少 data 字段")

        val errorCode = parseJsonLong(dataObj["error_code"], 0L)
        if (errorCode == 7L) {
            // Rate-limited ("访问太频繁"): keep QR session alive without killing poll loop
            return@runCatchingSuspend if (state.hasScanned) {
                QrPollStatus.ScannedWaitingConfirm
            } else {
                QrPollStatus.WaitingScan
            }
        }
        if (
            errorCode == 2046L ||
            hasNonEmptyDecisionConf(dataObj["verify_center_decision_conf"]) ||
            hasNonEmptyDecisionConf(dataObj["shark_decision_conf"])
        ) {
            // App secondary security verification prompt while user is confirming in Douyin App
            state.hasScanned = true
            return@runCatchingSuspend QrPollStatus.ScannedWaitingConfirm
        }

        val status = parseJsonString(dataObj["status"]).trim().lowercase(Locale.US)
        val redirectUrl = parseJsonString(dataObj["redirect_url"]).trim()

        if (status == "confirmed" || status == "3" || redirectUrl.isNotEmpty()) {
            state.hasScanned = true
            return@runCatchingSuspend completeConfirmedLogin(pollKey, state, dataObj, redirectUrl)
        }

        when (status) {
            "new", "1" -> QrPollStatus.WaitingScan
            "scanned", "2" -> {
                state.hasScanned = true
                QrPollStatus.ScannedWaitingConfirm
            }
            "expired", "refused", "canceled", "cancelled", "4", "5" -> {
                removeSession(pollKey)
                QrPollStatus.Expired(EXPIRED_MESSAGE)
            }
            else -> {
                if (errorCode != 0L) {
                    val desc = parseJsonString(dataObj["description"])
                    if (desc.contains("过期") || desc.contains("失效")) {
                        removeSession(pollKey)
                        QrPollStatus.Expired(EXPIRED_MESSAGE)
                    } else {
                        QrPollStatus.Error(desc.ifBlank { "抖音扫码登录异常 ($errorCode)" })
                    }
                } else {
                    if (state.hasScanned) QrPollStatus.ScannedWaitingConfirm else QrPollStatus.WaitingScan
                }
            }
        }
    }

    /**
     * Sanitizes and enriches an authenticated Douyin Cookie header (from H5/WebView login,
     * manual Cookie import, or QR login) with `ttwid` and `douyin_nick` on a best-effort basis,
     * stripping short-lived `__ac_nonce` / `__ac_signature` / `__ac_referer` challenge cookies.
     */
    suspend fun enrichAuthenticatedCookie(rawCookie: String): String {
        val sanitized = DouyinCookieHelper.stripTransientAcCookies(rawCookie)
        if (sanitized.isEmpty() || !DouyinCookieHelper.hasAuthenticatedToken(sanitized)) {
            return sanitized
        }

        val withTtwid = if (DouyinCookieHelper.getCookieValue(sanitized, "ttwid").isNullOrBlank()) {
            val ttwid = try {
                DouyinCookieHelper.getOrFetchTtwid(
                    httpClient = httpClient,
                    clockMs = clockMs,
                    registerUrl = ttwidRegisterUrl,
                    fallbackHomeUrl = ttwidFallbackHomeUrl
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                ""
            }
            if (ttwid.isNotEmpty()) {
                DouyinCookieHelper.mergeCookieStrings(sanitized, "ttwid=$ttwid", overwriteExisting = false)
            } else {
                sanitized
            }
        } else {
            sanitized
        }

        val hasExistingNick = !DouyinCookieHelper.getCookieValue(withTtwid, "douyin_nick").isNullOrBlank() ||
            !DouyinCookieHelper.getCookieValue(withTtwid, "nickname").isNullOrBlank() ||
            !DouyinCookieHelper.getCookieValue(withTtwid, "screen_name").isNullOrBlank()
        if (hasExistingNick) {
            return DouyinCookieHelper.stripTransientAcCookies(withTtwid)
        }

        val nick = fetchLoggedInNickname(withTtwid)
        val enriched = if (nick.isNotEmpty()) {
            DouyinCookieHelper.mergeCookieStrings(
                withTtwid,
                "douyin_nick=${DouyinCrypto.percentEncode(nick)}",
                overwriteExisting = true
            )
        } else {
            withTtwid
        }
        return DouyinCookieHelper.stripTransientAcCookies(enriched)
    }

    /**
     * Verifies Douyin login session health and performs official ByteDance Passport heartbeat
     * renewal (`POST /passport/token/beat/v2/`) + 7-day `ttwid` rotation without false-positive
     * logouts under transient rate limits (`7`, `16`, `2156`) or 5xx edge errors.
     */
    suspend fun inspectAndRenewSession(
        rawCookie: String,
        allowRenewal: Boolean = true
    ): PlatformSessionCheckResult {
        if (rawCookie.isBlank()) {
            return PlatformSessionCheckResult.NotLoggedIn
        }
        if (!DouyinCookieHelper.hasAuthenticatedToken(rawCookie)) {
            return PlatformSessionCheckResult.InvalidFormat("缺少抖音核心会话凭证 sessionid / sid_tt")
        }

        val prevNick = DouyinCookieHelper.extractSavedNickname(rawCookie)
        val nowMs = clockMs()
        val nowSec = nowMs.floorDiv(1_000L)
        val sidGuardExpiry = DouyinCookieHelper.parseSidGuardExpiryEpochSec(rawCookie)
        if (sidGuardExpiry != null && nowSec > sidGuardExpiry + SID_GUARD_CLOCK_SKEW_GRACE_SEC) {
            return PlatformSessionCheckResult.Expired(
                reason = "抖音登录会话已超过有效期，请重新登录",
                previousAccountName = prevNick
            )
        }

        val workingCookies = DouyinCookieHelper.parseCookieMap(rawCookie)
        val probeCookies = LinkedHashMap(workingCookies)
        var bootstrappedTtwid = ""
        if (DouyinCookieHelper.getCookieFromMapIgnoreCase(probeCookies, "ttwid").isNullOrBlank()) {
            bootstrappedTtwid = try {
                DouyinCookieHelper.getOrFetchTtwid(
                    httpClient = httpClient,
                    clockMs = clockMs,
                    registerUrl = ttwidRegisterUrl,
                    fallbackHomeUrl = ttwidFallbackHomeUrl
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                ""
            }
            if (bootstrappedTtwid.isNotEmpty()) {
                probeCookies["ttwid"] = bootstrappedTtwid
            }
        }
        val probeCookieHeader = DouyinCookieHelper.formatCookieMap(probeCookies)

        val probeOutcome = withContext(Dispatchers.IO) {
            try {
                val req = Request.Builder()
                    .url(userMeUrl)
                    .get()
                    .header("User-Agent", DouyinCrypto.DOUYIN_USER_AGENT)
                    .header("Referer", DouyinCookieHelper.URL_LIVE_HOME)
                    .header("Accept", "application/json, text/plain, */*")
                    .header("Cookie", probeCookieHeader)
                    .build()
                httpClient.newCall(req).useCancellable { resp ->
                    if (!resp.isSuccessful) {
                        return@withContext ProbeHttpOutcome.TransientFailure(
                            "抖音会话探活接口异常 (HTTP ${resp.code})"
                        )
                    }
                    val body = readBoundedUtf8(resp, "webcast/user/me")
                    if (body.isBlank()) {
                        return@withContext ProbeHttpOutcome.TransientFailure("抖音会话探活返回空响应")
                    }
                    ProbeHttpOutcome.SuccessBody(body)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                ProbeHttpOutcome.TransientFailure(
                    "抖音会话探活网络异常: ${t.message ?: t::class.java.simpleName}"
                )
            }
        }

        val userMeBody = when (probeOutcome) {
            is ProbeHttpOutcome.TransientFailure -> {
                return PlatformSessionCheckResult.TransientError(probeOutcome.reason)
            }
            is ProbeHttpOutcome.SuccessBody -> probeOutcome.body
        }

        val userMeRoot = try {
            jsonParser.parseToJsonElement(userMeBody).jsonObject
        } catch (_: Throwable) {
            return PlatformSessionCheckResult.TransientError("抖音会话探活响应格式异常")
        }

        return when (val statusCode = parseJsonLong(userMeRoot["status_code"], -1L)) {
            0L -> {
                val dataObj = userMeRoot["data"] as? JsonObject
                val userObj = dataObj?.get("user") as? JsonObject
                val idStr = firstNonBlank(
                    parseJsonString(dataObj?.get("id_str")).takeIf { it != "0" }.orEmpty(),
                    parseJsonString(userObj?.get("id_str")).takeIf { it != "0" }.orEmpty(),
                    parseJsonString(dataObj?.get("id")).takeIf { it != "0" }.orEmpty(),
                    parseJsonString(userObj?.get("id")).takeIf { it != "0" }.orEmpty()
                )
                val secUid = firstNonBlank(
                    parseJsonString(dataObj?.get("sec_uid")),
                    parseJsonString(userObj?.get("sec_uid"))
                )
                val fetchedNickname = firstNonBlank(
                    parseJsonString(dataObj?.get("nickname")),
                    parseJsonString(dataObj?.get("screen_name")),
                    parseJsonString(userObj?.get("nickname")),
                    parseJsonString(userObj?.get("screen_name"))
                )
                val displayId = firstNonBlank(
                    parseJsonString(dataObj?.get("display_id")),
                    parseJsonString(userObj?.get("display_id"))
                )

                val hasValidIdentity = idStr.isNotEmpty() || secUid.isNotEmpty() || fetchedNickname.isNotEmpty()
                if (!hasValidIdentity) {
                    return confirmExpiredViaPassport(
                        probeCookieHeader = probeCookieHeader,
                        cookiesForCsrf = workingCookies,
                        prevNick = prevNick
                    )
                }

                val effectiveNickname = fetchedNickname.ifBlank { prevNick }
                val accountId = displayId.ifBlank { idStr }
                if (fetchedNickname.isNotEmpty()) {
                    DouyinCookieHelper.putCookieIgnoreCase(
                        workingCookies,
                        "douyin_nick",
                        DouyinCrypto.percentEncode(fetchedNickname)
                    )
                }

                var authRotated = false
                if (allowRenewal) {
                    authRotated = performPassportTokenBeatRenewal(
                        workingCookies = workingCookies,
                        bootstrappedTtwid = bootstrappedTtwid
                    )

                    val currentTtwid = DouyinCookieHelper.getCookieFromMapIgnoreCase(workingCookies, "ttwid")
                    val currentTtwidIssuedSec = DouyinCookieHelper.parseTtwidIssuedAtEpochSec(currentTtwid)
                    val isMissingTtwid = currentTtwid.isNullOrBlank()
                    val isAgedTtwid = !isMissingTtwid &&
                        currentTtwidIssuedSec != null &&
                        (nowSec - currentTtwidIssuedSec) > TTWID_MAX_AGE_SEC

                    if (isMissingTtwid || isAgedTtwid) {
                        val bootIssuedSec = DouyinCookieHelper.parseTtwidIssuedAtEpochSec(bootstrappedTtwid)
                        val reusableBoot = bootstrappedTtwid.takeIf {
                            isMissingTtwid &&
                                it.isNotEmpty() &&
                                (bootIssuedSec == null || (nowSec - bootIssuedSec) <= TTWID_MAX_AGE_SEC)
                        }
                        val refreshedTtwid = reusableBoot ?: try {
                            DouyinCookieHelper.getOrFetchTtwid(
                                httpClient = httpClient,
                                forceRefresh = true,
                                clockMs = clockMs,
                                registerUrl = ttwidRegisterUrl,
                                fallbackHomeUrl = ttwidFallbackHomeUrl
                            )
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            ""
                        }
                        if (refreshedTtwid.isNotEmpty()) {
                            DouyinCookieHelper.putCookieIgnoreCase(workingCookies, "ttwid", refreshedTtwid)
                        }
                    }
                }

                DouyinCookieHelper.removeTransientAcCookies(workingCookies)
                val finalCookie = DouyinCookieHelper.formatCookieMap(workingCookies)
                val updatedCookie = finalCookie.takeIf { it.isNotEmpty() && it != rawCookie.trim() }
                val updatedSidGuardExpiry = DouyinCookieHelper.parseSidGuardExpiryEpochSec(finalCookie)

                PlatformSessionCheckResult.Valid(
                    updatedCookie = updatedCookie,
                    autoRenewed = authRotated,
                    accountName = effectiveNickname,
                    accountId = accountId,
                    expiresAtEpochSec = updatedSidGuardExpiry
                )
            }
            20003L -> {
                confirmExpiredViaPassport(
                    probeCookieHeader = probeCookieHeader,
                    cookiesForCsrf = workingCookies,
                    prevNick = prevNick
                )
            }
            else -> {
                PlatformSessionCheckResult.TransientError(
                    "抖音会话探活返回非常规状态 (status_code=$statusCode)"
                )
            }
        }
    }

    private sealed interface ProbeHttpOutcome {
        data class SuccessBody(val body: String) : ProbeHttpOutcome
        data class TransientFailure(val reason: String) : ProbeHttpOutcome
    }

    private suspend fun performPassportTokenBeatRenewal(
        workingCookies: MutableMap<String, String>,
        bootstrappedTtwid: String
    ): Boolean = withContext(Dispatchers.IO) {
        val outboundCookies = LinkedHashMap(workingCookies)
        if (DouyinCookieHelper.getCookieFromMapIgnoreCase(outboundCookies, "ttwid").isNullOrBlank() &&
            bootstrappedTtwid.isNotEmpty()
        ) {
            outboundCookies["ttwid"] = bootstrappedTtwid
        }
        val req = buildTokenBeatRequest(
            cookieHeader = DouyinCookieHelper.formatCookieMap(outboundCookies),
            cookiesForCsrf = outboundCookies
        )
        try {
            httpClient.newCall(req).useCancellable { resp ->
                val rawSetCookies = if (resp.isSuccessful) {
                    PlatformCookieUtils.collectRedirectChainSetCookies(resp)
                } else {
                    emptyList()
                }
                val _ = runCatching { resp.body.bytes() }
                if (rawSetCookies.isEmpty()) return@withContext false

                val safeSetCookies = rawSetCookies.filter { hdr ->
                    val parsed = PlatformCookieUtils.parseSetCookieHeader(hdr)
                    parsed == null ||
                        parsed.name.lowercase() !in TRACKED_ROTATION_AUTH_KEYS ||
                        parsed.value.trim().trim('"').lowercase() !in INVALID_ROTATION_AUTH_VALUES
                }
                val beforeAuth = TRACKED_ROTATION_AUTH_KEYS.associateWith { key ->
                    DouyinCookieHelper.getCookieFromMapIgnoreCase(workingCookies, key)
                }
                PlatformCookieUtils.applySetCookieHeaders(
                    target = workingCookies,
                    setCookieHeaders = safeSetCookies,
                    honorDeletions = false
                )
                TRACKED_ROTATION_AUTH_KEYS.any { key ->
                    DouyinCookieHelper.getCookieFromMapIgnoreCase(workingCookies, key) != beforeAuth[key]
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        }
    }

    private suspend fun confirmExpiredViaPassport(
        probeCookieHeader: String,
        cookiesForCsrf: Map<String, String>,
        prevNick: String
    ): PlatformSessionCheckResult = withContext(Dispatchers.IO) {
        val beatReq = buildTokenBeatRequest(
            cookieHeader = probeCookieHeader,
            cookiesForCsrf = cookiesForCsrf
        )
        try {
            httpClient.newCall(beatReq).useCancellable { resp ->
                if (!resp.isSuccessful) {
                    return@withContext PlatformSessionCheckResult.TransientError(
                        "抖音 Passport 心跳确认服务异常 (HTTP ${resp.code})"
                    )
                }
                val body = readBoundedUtf8(resp, "passport/token/beat/v2")
                if (body.isBlank()) {
                    return@withContext PlatformSessionCheckResult.TransientError(
                        "抖音 Passport 心跳确认返回空响应"
                    )
                }
                val beatRoot = try {
                    jsonParser.parseToJsonElement(body).jsonObject
                } catch (_: Throwable) {
                    return@withContext PlatformSessionCheckResult.TransientError(
                        "抖音 Passport 心跳确认响应格式异常"
                    )
                }
                val msg = parseJsonString(beatRoot["message"])
                val dataObj = beatRoot["data"] as? JsonObject
                val errorCode = parseJsonLong(dataObj?.get("error_code"), -1L)
                if (msg.equals("error", ignoreCase = true) && errorCode == 401L) {
                    return@withContext PlatformSessionCheckResult.Expired(
                        reason = "抖音登录凭证已过期，请重新登录",
                        previousAccountName = prevNick
                    )
                }
                return@withContext PlatformSessionCheckResult.TransientError(
                    "抖音 Passport 心跳未确认会话失效 (message=$msg, error_code=$errorCode)"
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (beatNetworkErr: Throwable) {
            // Network exception on live.douyin.com/passport/token/beat/v2 -> fallback to www account/info/v2
            // (Never query login.douyin.com/passport/account/info/v2 which permanently returns error_code=16!)
            val fallbackHttpUrl = accountInfoUrl.toHttpUrlOrNull()
            if (fallbackHttpUrl == null || fallbackHttpUrl.host.equals("login.douyin.com", ignoreCase = true)) {
                return@withContext PlatformSessionCheckResult.TransientError(
                    "抖音 Passport 校验网络异常: ${beatNetworkErr.message ?: beatNetworkErr::class.java.simpleName}"
                )
            }
            try {
                val infoReq = Request.Builder()
                    .url(fallbackHttpUrl)
                    .get()
                    .header("User-Agent", DouyinCrypto.DOUYIN_USER_AGENT)
                    .header("Referer", WWW_REFERER)
                    .header("Accept", "application/json, text/plain, */*")
                    .header("Cookie", probeCookieHeader)
                    .build()
                httpClient.newCall(infoReq).useCancellable { resp ->
                    if (!resp.isSuccessful) {
                        return@withContext PlatformSessionCheckResult.TransientError(
                            "抖音账号信息回退校验异常 (HTTP ${resp.code})"
                        )
                    }
                    val body = readBoundedUtf8(resp, "passport/account/info/v2")
                    if (body.isBlank()) {
                        return@withContext PlatformSessionCheckResult.TransientError(
                            "抖音账号信息回退校验返回空响应"
                        )
                    }
                    val infoRoot = try {
                        jsonParser.parseToJsonElement(body).jsonObject
                    } catch (_: Throwable) {
                        return@withContext PlatformSessionCheckResult.TransientError(
                            "抖音账号信息回退校验响应格式异常"
                        )
                    }
                    val infoMsg = parseJsonString(infoRoot["message"])
                    val infoData = infoRoot["data"] as? JsonObject
                    val infoErrorCode = parseJsonLong(infoData?.get("error_code"), -1L)
                    if ((infoMsg.isEmpty() || infoMsg.equals("error", ignoreCase = true)) && infoErrorCode == 13L) {
                        return@withContext PlatformSessionCheckResult.Expired(
                            reason = "抖音登录凭证已过期，请重新登录",
                            previousAccountName = prevNick
                        )
                    }
                    return@withContext PlatformSessionCheckResult.TransientError(
                        "抖音账号信息回退校验未确认会话失效 (error_code=$infoErrorCode)"
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (fallbackErr: Throwable) {
                return@withContext PlatformSessionCheckResult.TransientError(
                    "抖音登录态双接口校验网络异常: ${fallbackErr.message ?: fallbackErr::class.java.simpleName}"
                )
            }
        }
    }

    private fun buildTokenBeatRequest(
        cookieHeader: String,
        cookiesForCsrf: Map<String, String>
    ): Request {
        val csrf = DouyinCookieHelper.getCookieFromMapIgnoreCase(cookiesForCsrf, "passport_csrf_token")
            ?.takeIf { it.isNotBlank() }
            ?: DouyinCookieHelper.getCookieFromMapIgnoreCase(cookiesForCsrf, "passport_csrf_token_default")
                ?.takeIf { it.isNotBlank() }

        val builder = Request.Builder()
            .url(tokenBeatUrl)
            .post("".toRequestBody(FORM_URLENCODED_MEDIA_TYPE))
            .header("User-Agent", DouyinCrypto.DOUYIN_USER_AGENT)
            .header("Referer", DouyinCookieHelper.URL_LIVE_HOME)
            .header("Origin", LIVE_ORIGIN)
            .header("Accept", "application/json, text/plain, */*")
            .header("Cookie", cookieHeader)

        if (!csrf.isNullOrBlank()) {
            builder.header("x-tt-passport-csrf-token", csrf)
        }
        return builder.build()
    }

    internal fun activeSessionCountForTest(): Int = synchronized(sessionLock) { sessions.size }

    private suspend fun completeConfirmedLogin(
        pollKey: String,
        state: QrSessionState,
        dataObj: JsonObject,
        rawRedirectUrl: String
    ): QrPollStatus {
        if (rawRedirectUrl.isNotEmpty()) {
            followTrustedRedirectChain(state, rawRedirectUrl)
        }

        // Ensure ttwid is merged into final authenticated cookie header
        if (state.getCookie("ttwid").isNullOrBlank()) {
            val ttwid = runCatching {
                DouyinCookieHelper.getOrFetchTtwid(httpClient = httpClient, clockMs = clockMs)
            }.getOrDefault("")
            if (ttwid.isNotEmpty()) {
                state.putCookie("ttwid", ttwid, overwrite = false)
            }
        }

        val mergedCookie = state.buildCookieHeader()
        if (!DouyinCookieHelper.hasAuthenticatedToken(mergedCookie)) {
            removeSession(pollKey)
            return QrPollStatus.Error("抖音已确认扫码，但未获取到有效登录会话 Cookie，请刷新二维码重试")
        }

        val directNick = firstNonBlank(
            parseJsonString(dataObj["screen_name"]),
            parseJsonString(dataObj["nickname"]),
            parseJsonString(dataObj["name"])
        )
        val fetchedNick = if (directNick.isNotEmpty()) {
            directNick
        } else {
            fetchLoggedInNickname(mergedCookie)
        }
        val rawFinalCookie = if (fetchedNick.isNotEmpty()) {
            DouyinCookieHelper.mergeCookieStrings(
                mergedCookie,
                "douyin_nick=${DouyinCrypto.percentEncode(fetchedNick)}",
                overwriteExisting = true
            )
        } else {
            mergedCookie
        }
        val finalCookie = DouyinCookieHelper.stripTransientAcCookies(rawFinalCookie)
        val userSummary = fetchedNick.ifBlank { DouyinCookieHelper.extractUserSummary(finalCookie) }

        removeSession(pollKey)
        authStore?.setCookie(Platform.DOUYIN, finalCookie)
        return QrPollStatus.Success(cookie = finalCookie, userSummary = userSummary)
    }

    private suspend fun followTrustedRedirectChain(state: QrSessionState, initialUrl: String) {
        val baseHttpUrl = loginBaseUrl.toHttpUrlOrNull()
        var currentUrl: HttpUrl? = resolveCandidateUrl(initialUrl, baseHttpUrl)
        var hops = 0
        withContext(Dispatchers.IO) {
            while (currentUrl != null && hops < MAX_REDIRECT_HOPS) {
                val target = currentUrl
                if (!isTrustedDouyinHttpsUrl(target)) break
                val reqBuilder = Request.Builder()
                    .url(target)
                    .get()
                    .header("User-Agent", DouyinCrypto.DOUYIN_USER_AGENT)
                    .header("Referer", WWW_REFERER)
                    .header("Accept", "text/html,application/xhtml+xml,application/json,*/*;q=0.8")
                    .header("Accept-Language", ACCEPT_LANGUAGE_ZH)

                val ck = state.buildCookieHeader()
                if (ck.isNotEmpty()) {
                    reqBuilder.header("Cookie", ck)
                }

                val nextLocation: String? = try {
                    noRedirectClient.newCall(reqBuilder.build()).useCancellable { resp ->
                        state.absorbResponseCookies(resp)
                        val _ = runCatching { resp.body.bytes() }
                        if (resp.code in 300..399) resp.header("Location") else null
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }

                if (nextLocation.isNullOrBlank()) break
                currentUrl = resolveCandidateUrl(nextLocation.trim(), target)
                hops++
            }
        }
    }

    private suspend fun fetchLoggedInNickname(cookieHeader: String): String = withContext(Dispatchers.IO) {
        val primaryNick = try {
            val req = Request.Builder()
                .url(userMeUrl)
                .get()
                .header("User-Agent", DouyinCrypto.DOUYIN_USER_AGENT)
                .header("Referer", DouyinCookieHelper.URL_LIVE_HOME)
                .header("Accept", "application/json, text/plain, */*")
                .header("Cookie", cookieHeader)
                .build()
            val text = httpClient.newCall(req).useCancellable { resp ->
                if (!resp.isSuccessful) "" else readBoundedUtf8(resp, "webcast/user/me")
            }
            if (text.isBlank()) {
                ""
            } else {
                val root = jsonParser.parseToJsonElement(text).jsonObject
                val data = root["data"] as? JsonObject
                if (data == null) {
                    ""
                } else {
                    firstNonBlank(
                        parseJsonString(data["nickname"]),
                        parseJsonString(data["screen_name"]),
                        parseJsonString((data["user"] as? JsonObject)?.get("nickname"))
                    )
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            ""
        }

        if (primaryNick.isNotEmpty()) return@withContext primaryNick

        try {
            val req = Request.Builder()
                .url(accountInfoUrl)
                .get()
                .header("User-Agent", DouyinCrypto.DOUYIN_USER_AGENT)
                .header("Referer", WWW_REFERER)
                .header("Accept", "application/json, text/plain, */*")
                .header("Cookie", cookieHeader)
                .build()
            val text = httpClient.newCall(req).useCancellable { resp ->
                if (!resp.isSuccessful) return@withContext ""
                readBoundedUtf8(resp, "passport/account/info/v2")
            }
            if (text.isBlank()) return@withContext ""
            val root = jsonParser.parseToJsonElement(text).jsonObject
            val data = root["data"] as? JsonObject ?: return@withContext ""
            firstNonBlank(
                parseJsonString(data["screen_name"]),
                parseJsonString(data["nickname"]),
                parseJsonString(data["name"]),
                parseJsonString(data["username"])
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            ""
        }
    }

    private fun buildPassportRequest(
        url: String,
        state: QrSessionState,
        aidSignHeader: String,
        encodedFormBody: String?,
        includeTicketGuardHeaders: Boolean
    ): Request {
        val csrf = state.getCookie("passport_csrf_token")
            ?: state.getCookie("passport_csrf_token_default")
            ?: ""

        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", DouyinCrypto.DOUYIN_USER_AGENT)
            .header("Referer", WWW_REFERER)
            .header("Origin", WWW_ORIGIN)
            .header("Accept", "application/json, text/javascript")
            .header("Accept-Language", ACCEPT_LANGUAGE_ZH)
            .header("x-tt-argus", "1")
            .header("web-sdk-version", "1")
            .header("x-tt-passport-aid-sign", aidSignHeader)
            .header("x-tt-passport-csrf-token", csrf)
            .header("x-tt-passport-trace-id", state.traceId)
            .header("x-tt-passport-verify-portrait", state.portrait)

        if (includeTicketGuardHeaders) {
            builder
                .header("bd-ticket-guard-ree-public-key", state.rawPubKeyBase64)
                .header("bd-ticket-guard-web-version", "2")
                .header("bd-ticket-guard-web-sign-type", "0")
                .header("bd-ticket-guard-version", "2")
        }

        val cookieHeader = state.buildCookieHeader()
        if (cookieHeader.isNotEmpty()) {
            builder.header("Cookie", cookieHeader)
        }

        if (encodedFormBody != null) {
            builder.post(encodedFormBody.toRequestBody(FORM_URLENCODED_MEDIA_TYPE))
        } else {
            builder.get()
        }
        return builder.build()
    }

    private fun buildSignedPassportQueryParams(
        state: QrSessionState,
        extra: Map<String, String>,
        bodyParams: Map<String, String>,
        includeFingerprint: Boolean,
        nowMs: Long
    ): LinkedHashMap<String, String> {
        val (_, aidTs) = passportAidSignature(PATH_GET_QRCODE, AID_DOUYIN_WEB, nowMs)
        val p = LinkedHashMap<String, String>(32)
        p["passport_jssdk_version"] = "3.4.9"
        p["passport_jssdk_type"] = "normal"
        p["is_from_ttaccountsdk"] = "1"
        p["aid"] = AID_DOUYIN_WEB.toString()
        p["language"] = "zh"
        p["account_app_language"] = "zh-CN"
        p["ts"] = aidTs
        for ((k, v) in extra) {
            p[k] = v
        }
        p["p_ui"] = "2.4.10"
        if (includeFingerprint) {
            p["p_ca"] = "4.0.26"
            p["p_ca_real"] = "1.0.0.938"
            p["fp"] = state.verifyFp
            p["verifyFp"] = state.verifyFp
        }
        p["account_sdk_source"] = "web"
        p["account_sdk_source_info"] = state.sourceInfoEncoded
        p["p_js_v"] = "3.4.9"
        p["p_js_t"] = "pro"
        p["p_zt"] = "3.3.30"
        p["p_ver"] = "1.1.4-beta.5"
        p["p_ver_real"] = "0"
        p["request_host"] = DouyinCrypto.percentEncode(WWW_ORIGIN)
        p["p_bd"] = "1.0.1.19-fix.01"
        p["p_ts"] = nowMs.toString()
        p["biz_trace_id"] = state.traceId
        p["device_platform"] = "web_app"

        val pnoKeys = P_NO_CANDIDATE_KEYS.filter { p.containsKey(it) }.sorted()
        val pnoRaw = pnoKeys.joinToString("&") { key -> "$key=${p[key]}" }
        p["p_no"] = sha256Hex(pnoRaw)

        val (sign, qs) = signPassportParams(p, bodyParams)
        p["sign"] = sign
        p["qs"] = qs
        if (state.msToken.isNotEmpty()) {
            p["msToken"] = state.msToken
        }
        return p
    }

    private fun storeSession(state: QrSessionState, nowMs: Long) {
        synchronized(sessionLock) {
            evictStaleSessionsLocked(nowMs)
            sessions[state.pollKey] = state
            while (sessions.size > MAX_ACTIVE_SESSIONS) {
                val eldest = sessions.keys.firstOrNull() ?: break
                sessions.remove(eldest)
            }
        }
    }

    private fun getSession(pollKey: String): QrSessionState? {
        if (pollKey.isEmpty()) return null
        return synchronized(sessionLock) { sessions[pollKey] }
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
        val iter = sessions.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (nowMs - entry.value.createdAtMs > SESSION_TTL_MS) {
                iter.remove()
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
        const val DEFAULT_LOGIN_BASE_URL = "https://login.douyin.com"
        const val DEFAULT_USER_ME_URL = "https://live.douyin.com/webcast/user/me/?aid=6383"
        const val DEFAULT_ACCOUNT_INFO_URL =
            "https://www.douyin.com/passport/account/info/v2/?aid=6383&account_sdk_source=web"
        const val DEFAULT_TOKEN_BEAT_URL =
            "https://live.douyin.com/passport/token/beat/v2/?aid=6383&account_sdk_source=web"
        const val LIVE_ORIGIN = "https://live.douyin.com"
        const val WWW_ORIGIN = "https://www.douyin.com"
        const val WWW_REFERER = "https://www.douyin.com/"
        const val PATH_GET_QRCODE = "/passport/web/get_qrcode/"
        const val PATH_CHECK_QRCONNECT = "/passport/web/check_qrconnect/"
        const val DATA_URI_PNG_PREFIX = "data:image/png;base64,"
        const val EXPIRED_MESSAGE = "抖音二维码已过期或已取消，请点击刷新"

        internal const val APP_KEY = "163e7ce78d58971a41f5b969996d85c2"
        private const val AID_DOUYIN_WEB = 6383
        internal const val DEFAULT_QR_CODE_TTL_MS = 60_000L
        internal const val SESSION_TTL_MS = 15 * 60 * 1_000L
        internal const val SID_GUARD_CLOCK_SKEW_GRACE_SEC = 60L
        internal const val TTWID_MAX_AGE_SEC = 7 * 86_400L
        private const val MAX_ACTIVE_SESSIONS = 32
        private const val MAX_TOKEN_LENGTH = 256
        private const val MAX_REDIRECT_HOPS = 6
        private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
        private const val ACCEPT_LANGUAGE_ZH = "zh-CN,zh;q=0.9"

        private val TRACKED_ROTATION_AUTH_KEYS = listOf("sessionid", "sessionid_ss", "sid_tt", "sid_guard")
        private val INVALID_ROTATION_AUTH_VALUES = setOf("0", "deleted", "null", "undefined", "\"\"")

        private val P_NO_CANDIDATE_KEYS = listOf(
            "passport_jssdk_version", "p_bd", "p_ca", "p_ts", "p_ver", "p_zt"
        )
        private val EXCLUDED_SIGN_KEYS = setOf("sign", "qs", "msToken", "a_bogus")
        private val TRUSTED_DOMAIN_SUFFIXES = listOf("douyin.com", "amemv.com", "iesdouyin.com")
        private val FORM_URLENCODED_MEDIA_TYPE = "application/x-www-form-urlencoded".toMediaType()
        private val secureRandom = SecureRandom()

        private val jsonParser = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        /**
         * XOR-5 variable-width lowercase hex encoding (`"".join(f"{(b ^ 5):x}" for b in utf8)`).
         */
        internal fun encodePassport(value: String): String {
            val bytes = value.toByteArray(Charsets.UTF_8)
            val sb = StringBuilder(bytes.size * 2)
            for (b in bytes) {
                sb.append(Integer.toHexString((b.toInt() and 0xFF) xor 5))
            }
            return sb.toString()
        }

        /**
         * Computes `x-tt-passport-aid-sign` header and UTC-noon `ts` string for [path].
         */
        internal fun passportAidSignature(path: String, aid: Int = AID_DOUYIN_WEB, nowMs: Long): Pair<String, String> {
            val nowSec = nowMs.floorDiv(1_000L)
            val utcNoonSec = nowSec.floorDiv(86_400L) * 86_400L + 43_200L
            val ts = utcNoonSec.toString()

            val prk = hmacSha256(key = ts.toByteArray(Charsets.UTF_8), data = APP_KEY.toByteArray(Charsets.UTF_8))
            val derivedKey = hmacSha256(key = prk, data = byteArrayOf(0x01))
            val msg = "aid=$aid&path=$path&ts=$ts".toByteArray(Charsets.UTF_8)
            val headerHex = DouyinCrypto.bytesToLowerHex(hmacSha256(key = derivedKey, data = msg))
            return headerHex to ts
        }

        /**
         * Computes Passport `sign` (SHA-256 over first 10 sorted query params + sorted body params + `app_key`)
         * and `qs` ([encodePassport] of the 10 sorted query param keys).
         */
        internal fun signPassportParams(
            query: Map<String, String>,
            body: Map<String, String>
        ): Pair<String, String> {
            val top10Query = query.entries
                .filter { it.key !in EXCLUDED_SIGN_KEYS }
                .sortedBy { it.key }
                .take(10)
            val sortedBody = body.entries.sortedBy { it.key }

            val qStr = top10Query.joinToString("&") { "${it.key}=${it.value}" }
            val bStr = sortedBody.joinToString("&") { "${it.key}=${it.value}" }
            // Exact format preserves double '&' when body is empty: "$qStr&$bStr&app_key=$APP_KEY"
            val signHex = sha256Hex("$qStr&$bStr&app_key=$APP_KEY")
            val qs = encodePassport(top10Query.joinToString(",") { it.key })
            return signHex to qs
        }

        /**
         * Generates an ephemeral NIST P-256 (`secp256r1`) keypair and exports the uncompressed
         * 65-byte SEC1 EC public point (`0x04 || X(32B) || Y(32B)`) as standard Base64.
         */
        internal fun generateEphemeralP256PublicKeyBase64(): String {
            val kpg = KeyPairGenerator.getInstance("EC")
            kpg.initialize(ECGenParameterSpec("secp256r1"), secureRandom)
            val kp = kpg.generateKeyPair()
            val ecPub = kp.public as ECPublicKey
            val point = ecPub.w
            val raw65 = ByteArray(65)
            raw65[0] = 0x04
            copyBigIntegerUnsigned32(point.affineX, raw65, 1)
            copyBigIntegerUnsigned32(point.affineY, raw65, 33)
            return Base64.getEncoder().encodeToString(raw65)
        }

        internal fun copyBigIntegerUnsigned32(value: BigInteger, dest: ByteArray, destOffset: Int) {
            val raw = value.toByteArray()
            when {
                raw.size == 32 -> System.arraycopy(raw, 0, dest, destOffset, 32)
                raw.size == 33 && raw[0] == 0.toByte() -> System.arraycopy(raw, 1, dest, destOffset, 32)
                raw.size < 32 -> {
                    val pad = 32 - raw.size
                    for (i in 0 until pad) dest[destOffset + i] = 0
                    System.arraycopy(raw, 0, dest, destOffset + pad, raw.size)
                }
                else -> System.arraycopy(raw, raw.size - 32, dest, destOffset, 32)
            }
        }

        internal fun decodeValidBase64PngDataUri(rawBase64: String): String? {
            if (rawBase64.isBlank()) return null
            val cleaned = rawBase64
                .removePrefix(DATA_URI_PNG_PREFIX)
                .replace("\r", "")
                .replace("\n", "")
                .trim()
            if (cleaned.isEmpty()) return null
            val bytes = runCatching { Base64.getDecoder().decode(cleaned) }.getOrNull() ?: return null
            if (!hasPngSignature(bytes)) return null
            return "$DATA_URI_PNG_PREFIX$cleaned"
        }

        internal fun hasPngSignature(bytes: ByteArray): Boolean =
            bytes.size >= 8 &&
                bytes[0] == 0x89.toByte() &&
                bytes[1] == 0x50.toByte() &&
                bytes[2] == 0x4E.toByte() &&
                bytes[3] == 0x47.toByte()

        internal fun isTrustedDouyinHttpsUrl(url: HttpUrl): Boolean {
            if (!url.scheme.equals("https", ignoreCase = true)) return false
            val host = url.host.lowercase(Locale.US)
            return TRUSTED_DOMAIN_SUFFIXES.any { suffix ->
                host == suffix || host.endsWith(".$suffix")
            }
        }

        private fun resolveCandidateUrl(raw: String, baseHttpUrl: HttpUrl?): HttpUrl? {
            if (raw.startsWith("//")) return "https:$raw".toHttpUrlOrNull()
            if (raw.startsWith("https://", ignoreCase = true) || raw.startsWith("http://", ignoreCase = true)) {
                return raw.toHttpUrlOrNull()
            }
            if (raw.startsWith("/")) return baseHttpUrl?.resolve(raw)
            return null
        }

        private fun buildMinimalSourceInfoJson(nowMs: Long): String = buildJsonObject {
            put("hardwareConcurrency", 12)
            put("webdriver", false)
            put("chromedriver", false)
            put("shelldriver", false)
            put("plugins", 5)
            put("innerHeight", 742)
            put("innerWidth", 1536)
            put("outerHeight", 864)
            put("outerWidth", 1536)
            put(
                "automation",
                buildJsonObject {
                    put("s", "00000000")
                    put("c", "0000")
                    put("p", "0000000")
                    put("s1", "00000000")
                    put("c1", "0000")
                    put("p1", "0")
                }
            )
            put(
                "performance",
                buildJsonObject {
                    put("timeOrigin", nowMs)
                    put(
                        "navigationTiming",
                        buildJsonObject {
                            put("entryType", "navigation")
                            put("name", WWW_REFERER)
                        }
                    )
                }
            )
            put(
                "browser",
                buildJsonObject {
                    put("t", nowMs.toString())
                    put("bit_protocol", "false")
                    put("bit_helper", false)
                }
            )
        }.toString()

        private fun sha256Hex(text: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            return DouyinCrypto.bytesToLowerHex(digest)
        }

        private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            return mac.doFinal(data)
        }

        private fun readBoundedUtf8(resp: Response, tag: String): String {
            val bytes = resp.body.bytes()
            if (bytes.size > MAX_RESPONSE_BYTES) {
                throw IOException("抖音 $tag 响应体积超限 (${bytes.size} bytes)")
            }
            return String(bytes, Charsets.UTF_8)
        }

        internal fun encodeTicketGuardCookieValue(guardClientB64: String): String =
            DouyinCrypto.percentEncode(guardClientB64)

        internal fun resolveQrExpireAtMs(rawExpire: Long, createdAtMs: Long): Long {
            if (rawExpire <= 0L) return createdAtMs + DEFAULT_QR_CODE_TTL_MS
            val expireMs = if (rawExpire < 10_000_000_000L) {
                rawExpire * 1_000L
            } else {
                rawExpire
            }
            return if (expireMs > createdAtMs) {
                expireMs
            } else {
                createdAtMs + DEFAULT_QR_CODE_TTL_MS
            }
        }

        private fun hasNonEmptyDecisionConf(elem: JsonElement?): Boolean = when (elem) {
            null, JsonNull -> false
            is JsonPrimitive -> elem.content.isNotBlank()
            is JsonObject -> elem.isNotEmpty()
            else -> true
        }

        private fun parseJsonString(elem: JsonElement?): String =
            (elem as? JsonPrimitive)?.content?.trim().orEmpty()

        private fun parseJsonLong(elem: JsonElement?, defaultValue: Long): Long =
            (elem as? JsonPrimitive)?.content?.trim()?.toLongOrNull() ?: defaultValue

        private fun firstNonBlank(vararg values: String): String =
            values.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    }
}
