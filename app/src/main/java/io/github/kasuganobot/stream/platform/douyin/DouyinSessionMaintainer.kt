package io.github.kasuganobot.stream.platform.douyin

import io.github.kasuganobot.stream.core.json.FlexJson
import io.github.kasuganobot.stream.core.network.readBytesLimited
import io.github.kasuganobot.stream.core.network.readUtf8Limited
import io.github.kasuganobot.stream.core.network.useCancellable
import io.github.kasuganobot.stream.core.platform.PlatformCookieUtils
import io.github.kasuganobot.stream.core.platform.PlatformSessionCheckResult
import io.github.kasuganobot.stream.core.text.LiveTextUtils
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Douyin authenticated session enrichment, health inspection, ByteDance Passport
 * `POST /passport/token/beat/v2/` rolling cookie rotation, and 7-day `ttwid` refresh maintainer.
 */
internal class DouyinSessionMaintainer(
    private val httpClient: OkHttpClient,
    private val userMeUrl: String,
    private val accountInfoUrl: String,
    private val tokenBeatUrl: String,
    private val ttwidRegisterUrl: String,
    private val ttwidFallbackHomeUrl: String,
    private val clockMs: () -> Long
) {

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
        if (sidGuardExpiry != null && nowSec > sidGuardExpiry + DouyinQrLoginClient.SID_GUARD_CLOCK_SKEW_GRACE_SEC) {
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
                    val body = resp.body.readUtf8Limited(MAX_RESPONSE_BYTES, "Douyin webcast/user/me")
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
            FlexJson.parser.parseToJsonElement(userMeBody).jsonObject
        } catch (_: Throwable) {
            return PlatformSessionCheckResult.TransientError("抖音会话探活响应格式异常")
        }

        return when (val statusCode = parseJsonLong(userMeRoot["status_code"], -1L)) {
            0L -> {
                val dataObj = userMeRoot["data"] as? JsonObject
                val userObj = dataObj?.get("user") as? JsonObject
                val idStr = LiveTextUtils.firstNonBlank(
                    parseJsonString(dataObj?.get("id_str")).takeIf { it != "0" },
                    parseJsonString(userObj?.get("id_str")).takeIf { it != "0" },
                    parseJsonString(dataObj?.get("id")).takeIf { it != "0" },
                    parseJsonString(userObj?.get("id")).takeIf { it != "0" }
                )
                val secUid = LiveTextUtils.firstNonBlank(
                    parseJsonString(dataObj?.get("sec_uid")),
                    parseJsonString(userObj?.get("sec_uid"))
                )
                val fetchedNickname = LiveTextUtils.firstNonBlank(
                    parseJsonString(dataObj?.get("nickname")),
                    parseJsonString(dataObj?.get("screen_name")),
                    parseJsonString(userObj?.get("nickname")),
                    parseJsonString(userObj?.get("screen_name"))
                )
                val displayId = LiveTextUtils.firstNonBlank(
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
                        (nowSec - currentTtwidIssuedSec) > DouyinQrLoginClient.TTWID_MAX_AGE_SEC

                    if (isMissingTtwid || isAgedTtwid) {
                        val bootIssuedSec = DouyinCookieHelper.parseTtwidIssuedAtEpochSec(bootstrappedTtwid)
                        val reusableBoot = bootstrappedTtwid.takeIf {
                            isMissingTtwid &&
                                it.isNotEmpty() &&
                                (bootIssuedSec == null || (nowSec - bootIssuedSec) <= DouyinQrLoginClient.TTWID_MAX_AGE_SEC)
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

    internal suspend fun fetchLoggedInNickname(cookieHeader: String): String = withContext(Dispatchers.IO) {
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
                if (!resp.isSuccessful) "" else resp.body.readUtf8Limited(MAX_RESPONSE_BYTES, "Douyin webcast/user/me")
            }
            if (text.isBlank()) {
                ""
            } else {
                val root = FlexJson.parser.parseToJsonElement(text).jsonObject
                val data = root["data"] as? JsonObject
                if (data == null) {
                    ""
                } else {
                    LiveTextUtils.firstNonBlank(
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
                .header("Referer", DouyinQrLoginClient.WWW_REFERER)
                .header("Accept", "application/json, text/plain, */*")
                .header("Cookie", cookieHeader)
                .build()
            val text = httpClient.newCall(req).useCancellable { resp ->
                if (!resp.isSuccessful) return@withContext ""
                resp.body.readUtf8Limited(MAX_RESPONSE_BYTES, "Douyin passport/account/info/v2")
            }
            if (text.isBlank()) return@withContext ""
            val root = FlexJson.parser.parseToJsonElement(text).jsonObject
            val data = root["data"] as? JsonObject ?: return@withContext ""
            LiveTextUtils.firstNonBlank(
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
                val _ = runCatching { resp.body.readBytesLimited(MAX_DRAIN_BYTES, "Douyin token beat") }
                if (rawSetCookies.isEmpty()) return@withContext false

                val safeSetCookies = rawSetCookies.filter { hdr ->
                    val parsed = PlatformCookieUtils.parseSetCookieHeader(hdr)
                    parsed == null ||
                        parsed.name.lowercase(Locale.ROOT) !in TRACKED_ROTATION_AUTH_KEYS ||
                        parsed.value.trim().trim('"').lowercase(Locale.ROOT) !in INVALID_ROTATION_AUTH_VALUES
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
                val body = resp.body.readUtf8Limited(MAX_RESPONSE_BYTES, "Douyin passport/token/beat/v2")
                if (body.isBlank()) {
                    return@withContext PlatformSessionCheckResult.TransientError(
                        "抖音 Passport 心跳确认返回空响应"
                    )
                }
                val beatRoot = try {
                    FlexJson.parser.parseToJsonElement(body).jsonObject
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
                    .header("Referer", DouyinQrLoginClient.WWW_REFERER)
                    .header("Accept", "application/json, text/plain, */*")
                    .header("Cookie", probeCookieHeader)
                    .build()
                httpClient.newCall(infoReq).useCancellable { resp ->
                    if (!resp.isSuccessful) {
                        return@withContext PlatformSessionCheckResult.TransientError(
                            "抖音账号信息回退校验异常 (HTTP ${resp.code})"
                        )
                    }
                    val body = resp.body.readUtf8Limited(MAX_RESPONSE_BYTES, "Douyin passport/account/info/v2")
                    if (body.isBlank()) {
                        return@withContext PlatformSessionCheckResult.TransientError(
                            "抖音账号信息回退校验返回空响应"
                        )
                    }
                    val infoRoot = try {
                        FlexJson.parser.parseToJsonElement(body).jsonObject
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
            .header("Origin", DouyinQrLoginClient.LIVE_ORIGIN)
            .header("Accept", "application/json, text/plain, */*")
            .header("Cookie", cookieHeader)

        if (!csrf.isNullOrBlank()) {
            builder.header("x-tt-passport-csrf-token", csrf)
        }
        return builder.build()
    }

    companion object {
        private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
        private const val MAX_DRAIN_BYTES = 64 * 1024
        private val TRACKED_ROTATION_AUTH_KEYS = listOf("sessionid", "sessionid_ss", "sid_tt", "sid_guard")
        private val INVALID_ROTATION_AUTH_VALUES = setOf("0", "deleted", "null", "undefined", "\"\"")
        private val FORM_URLENCODED_MEDIA_TYPE = "application/x-www-form-urlencoded".toMediaType()

        private fun parseJsonString(elem: JsonElement?): String =
            (elem as? JsonPrimitive)?.content?.trim().orEmpty()

        private fun parseJsonLong(elem: JsonElement?, defaultValue: Long): Long =
            (elem as? JsonPrimitive)?.content?.trim()?.toLongOrNull() ?: defaultValue
    }
}
