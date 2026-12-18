package io.github.kasuganobot.stream.platform.huya

import io.github.kasuganobot.stream.core.json.FlexJson
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.network.readUtf8Limited
import io.github.kasuganobot.stream.core.network.runCatchingCancellable
import io.github.kasuganobot.stream.core.network.useCancellable
import io.github.kasuganobot.stream.core.platform.PlatformCookieUtils
import io.github.kasuganobot.stream.core.platform.PlatformSessionCheckResult
import io.github.kasuganobot.stream.core.platform.QrLoginSession
import io.github.kasuganobot.stream.core.platform.QrPollStatus
import io.github.kasuganobot.stream.core.text.LiveTextUtils
import java.io.IOException
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Handles Huya UDB QR login delegation, saved-cookie normalization, `checkLogin` validation,
 * rolling `cookieExchange` (`uri = 70015`), and silent `credLogin` (`uri = 70017`) resurrection.
 */
internal class HuyaSessionMaintainer(
    private val httpClient: OkHttpClient,
    private val qrLoginClient: HuyaQrLoginClient
) {
    suspend fun createQrLoginSession(): Result<QrLoginSession> =
        qrLoginClient.createQrLoginSession()

    suspend fun pollQrLoginSession(session: QrLoginSession): Result<QrPollStatus> =
        qrLoginClient.pollQrLoginSession(session)

    fun enrichSavedCookie(rawCookie: String): String =
        HuyaCookieHelper.sanitizeCookieHeader(rawCookie)

    suspend fun inspectAndRenewSession(
        rawCookie: String,
        allowRenewal: Boolean
    ): PlatformSessionCheckResult {
        if (rawCookie.isBlank()) {
            return PlatformSessionCheckResult.NotLoggedIn
        }
        if (!HuyaCookieHelper.hasAuthenticatedToken(rawCookie)) {
            return PlatformSessionCheckResult.InvalidFormat("缺少虎牙核心 UDB 登录凭证")
        }

        val cookieMap = HuyaCookieHelper.parseCookieMap(rawCookie)
        val sanitizedCookie = HuyaCookieHelper.formatCookieMap(cookieMap)
        val prevNick = HuyaCookieHelper.extractDecodedNickname(sanitizedCookie)
        val prevUid = HuyaCookieHelper.extractLoginUid(sanitizedCookie)
            .takeIf { it > 0L }
            ?.toString()
            .orEmpty()

        val initialCheck = executeHuyaCheckLogin(sanitizedCookie)
        return when (initialCheck) {
            is HuyaCheckLoginOutcome.TransientFailure ->
                PlatformSessionCheckResult.TransientError(initialCheck.reason)

            is HuyaCheckLoginOutcome.Parsed -> {
                val resolvedPrevName = initialCheck.userNick
                    .ifBlank { initialCheck.userName }
                    .ifBlank { prevNick }
                val resolvedPrevId = if (initialCheck.uid > 0L) {
                    initialCheck.uid.toString()
                } else {
                    prevUid
                }

                if (initialCheck.isChanged) {
                    return PlatformSessionCheckResult.Expired(
                        reason = "虎牙账号密码已变更或已在其他设备下线",
                        previousAccountName = resolvedPrevName,
                        previousAccountId = resolvedPrevId
                    )
                }

                if (initialCheck.isLogined && initialCheck.uid > 0L) {
                    val accountName = initialCheck.userNick
                        .ifBlank { initialCheck.userName }
                        .ifBlank { prevNick }
                    val accountId = initialCheck.uid.toString()

                    var updatedCookie: String? = null
                    var autoRenewed = false
                    if (allowRenewal) {
                        val exchangeCookie = tryHuyaCookieExchange(cookieMap)
                        if (exchangeCookie != null) {
                            autoRenewed = true
                            updatedCookie = exchangeCookie.takeIf { it != rawCookie.trim() }
                        }
                    }
                    return PlatformSessionCheckResult.Valid(
                        updatedCookie = updatedCookie,
                        autoRenewed = autoRenewed,
                        accountName = accountName,
                        accountId = accountId
                    )
                }

                // isLogined == false (and !isChanged): attempt silent credLogin resurrection if udb_cred exists
                val udbCred = lookupCookieIgnoreCase(cookieMap, "udb_cred")
                if (allowRenewal && udbCred.isNotBlank()) {
                    when (val resurrection = tryHuyaCredLoginResurrection(cookieMap)) {
                        is HuyaCredResurrectionOutcome.TransientFailure ->
                            return PlatformSessionCheckResult.TransientError(resurrection.reason)

                        is HuyaCredResurrectionOutcome.Resurrected -> {
                            val recheck = executeHuyaCheckLogin(resurrection.updatedCookie)
                            when (recheck) {
                                is HuyaCheckLoginOutcome.TransientFailure ->
                                    return PlatformSessionCheckResult.TransientError(recheck.reason)

                                is HuyaCheckLoginOutcome.Parsed -> {
                                    if (recheck.isChanged) {
                                        return PlatformSessionCheckResult.Expired(
                                            reason = "虎牙账号密码已变更或已在其他设备下线",
                                            previousAccountName = resolvedPrevName,
                                            previousAccountId = resolvedPrevId
                                        )
                                    }
                                    if (recheck.isLogined && recheck.uid > 0L) {
                                        val finalName = recheck.userNick
                                            .ifBlank { recheck.userName }
                                            .ifBlank { HuyaCookieHelper.extractDecodedNickname(resurrection.updatedCookie) }
                                            .ifBlank { resolvedPrevName }
                                        return PlatformSessionCheckResult.Valid(
                                            updatedCookie = resurrection.updatedCookie,
                                            autoRenewed = true,
                                            accountName = finalName,
                                            accountId = recheck.uid.toString()
                                        )
                                    }
                                }
                            }
                        }

                        is HuyaCredResurrectionOutcome.Rejected -> Unit
                    }
                }

                PlatformSessionCheckResult.Expired(
                    reason = "虎牙登录凭证已过期，请重新登录",
                    previousAccountName = resolvedPrevName,
                    previousAccountId = resolvedPrevId
                )
            }
        }
    }

    private sealed interface HuyaCheckLoginOutcome {
        data class Parsed(
            val isLogined: Boolean,
            val isChanged: Boolean,
            val uid: Long,
            val userNick: String,
            val userName: String
        ) : HuyaCheckLoginOutcome

        data class TransientFailure(val reason: String) : HuyaCheckLoginOutcome
    }

    private sealed interface HuyaCredResurrectionOutcome {
        data class Resurrected(val updatedCookie: String) : HuyaCredResurrectionOutcome
        data object Rejected : HuyaCredResurrectionOutcome
        data class TransientFailure(val reason: String) : HuyaCredResurrectionOutcome
    }

    private suspend fun executeHuyaCheckLogin(cookieHeader: String): HuyaCheckLoginOutcome =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url(URL_UDB_CHECK_LOGIN)
                .get()
                .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                .header("Referer", HuyaAntiCodeSigner.HUYA_WEB_REFERER)
                .header("Origin", HuyaAntiCodeSigner.HUYA_WEB_ORIGIN)
                .header("Accept", "application/json, text/plain, */*")
                .header("Cookie", cookieHeader)
                .build()

            val bodyText = try {
                httpClient.newCall(request).useCancellable { resp ->
                    if (!resp.isSuccessful) {
                        return@withContext HuyaCheckLoginOutcome.TransientFailure(
                            "虎牙登录校验服务暂时不可用 (HTTP ${resp.code})"
                        )
                    }
                    resp.body.readUtf8Limited(MAX_AUTH_RESPONSE_BYTES, "Huya checkLogin").trim()
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: IOException) {
                return@withContext HuyaCheckLoginOutcome.TransientFailure(
                    "虎牙登录校验网络异常: ${e.message ?: e::class.simpleName}"
                )
            } catch (e: Exception) {
                return@withContext HuyaCheckLoginOutcome.TransientFailure(
                    "虎牙登录校验异常: ${e.message ?: e::class.simpleName}"
                )
            }

            if (!bodyText.startsWith("{") || !bodyText.endsWith("}")) {
                return@withContext HuyaCheckLoginOutcome.TransientFailure("虎牙登录校验返回非 JSON 响应")
            }

            val root = try {
                FlexJson.parser.parseToJsonElement(bodyText).jsonObject
            } catch (_: Throwable) {
                return@withContext HuyaCheckLoginOutcome.TransientFailure("虎牙登录校验 JSON 解析失败")
            }

            val payload = if ("isLogined" in root || "isChanged" in root) {
                root
            } else {
                (root["data"] as? JsonObject) ?: root
            }

            if ("isLogined" !in payload && "isChanged" !in payload) {
                return@withContext HuyaCheckLoginOutcome.TransientFailure("虎牙登录校验响应缺少状态字段")
            }

            val isLogined = HuyaTarsCodec.parseFlexBoolean(payload["isLogined"])
            val isChanged = HuyaTarsCodec.parseFlexBoolean(payload["isChanged"])
            val uid = firstNonZero(
                HuyaTarsCodec.parseFlexLong(payload["uid"]),
                HuyaTarsCodec.parseFlexLong(payload["yyuid"])
            )
            val userNick = LiveTextUtils.firstNonBlank(
                HuyaTarsCodec.parseFlexString(payload["userNick"]),
                HuyaTarsCodec.parseFlexString(payload["nick"])
            )
            val userName = LiveTextUtils.firstNonBlank(
                HuyaTarsCodec.parseFlexString(payload["userName"]),
                HuyaTarsCodec.parseFlexString(payload["username"])
            )
            HuyaCheckLoginOutcome.Parsed(
                isLogined = isLogined,
                isChanged = isChanged,
                uid = uid,
                userNick = userNick,
                userName = userName
            )
        }

    private suspend fun tryHuyaCookieExchange(cookieMap: Map<String, String>): String? =
        withContext(Dispatchers.IO) {
            try {
                val sdid = lookupCookieIgnoreCase(cookieMap, "sdid")
                val bodyJson = buildUdbRenewalBodyJson(uri = UDB_URI_COOKIE_EXCHANGE, sdid = sdid)
                val request = Request.Builder()
                    .url(URL_UDB_COOKIE_EXCHANGE)
                    .post(bodyJson.toRequestBody(JSON_UTF8_MEDIA_TYPE))
                    .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                    .header("Origin", UDB_LGN_ORIGIN)
                    .header("Referer", UDB_LGN_PROXY_REFERER)
                    .header("Accept", "application/json, text/plain, */*")
                    .header("Content-Type", "application/json;charset=UTF-8")
                    .header("Cookie", HuyaCookieHelper.formatCookieMap(cookieMap))
                    .build()

                httpClient.newCall(request).useCancellable { resp ->
                    if (!resp.isSuccessful) return@withContext null
                    val text = resp.body.readUtf8Limited(MAX_AUTH_RESPONSE_BYTES, "Huya cookieExchange").trim()
                    if (!text.startsWith("{")) return@withContext null
                    val root = FlexJson.parser.parseToJsonElement(text).jsonObject
                    if (root["returnCode"] != null && parseUdbReturnCode(root) != 0L) {
                        return@withContext null
                    }
                    val dataObj = root["data"] as? JsonObject ?: return@withContext null
                    val writeCookieFlag = HuyaTarsCodec.parseFlexBoolean(dataObj["writeCookieFlag"])
                    if (!writeCookieFlag) return@withContext null

                    val setCookies = PlatformCookieUtils.collectRedirectChainSetCookies(resp)
                    val hasNonDeletion = setCookies.any {
                        PlatformCookieUtils.parseSetCookieHeader(it)?.isDeletion == false
                    }
                    if (!hasNonDeletion) return@withContext null

                    val tempCopy = LinkedHashMap(cookieMap)
                    PlatformCookieUtils.applySetCookieHeaders(
                        target = tempCopy,
                        setCookieHeaders = setCookies,
                        honorDeletions = false
                    )
                    HuyaCookieHelper.formatCookieMap(tempCopy)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                null
            }
        }

    private suspend fun tryHuyaCredLoginResurrection(
        cookieMap: Map<String, String>
    ): HuyaCredResurrectionOutcome = withContext(Dispatchers.IO) {
        val tempCopy = LinkedHashMap(cookieMap)
        val sdid = lookupCookieIgnoreCase(tempCopy, "sdid")
        val bodyJson = buildUdbRenewalBodyJson(uri = UDB_URI_CRED_LOGIN, sdid = sdid)
        val request = Request.Builder()
            .url(URL_UDB_CRED_LOGIN)
            .post(bodyJson.toRequestBody(JSON_UTF8_MEDIA_TYPE))
            .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
            .header("Origin", UDB_LGN_ORIGIN)
            .header("Referer", UDB_LGN_PROXY_REFERER)
            .header("Accept", "application/json, text/plain, */*")
            .header("Content-Type", "application/json;charset=UTF-8")
            .header("Cookie", HuyaCookieHelper.formatCookieMap(tempCopy))
            .build()

        val (bodyText, setCookies) = try {
            httpClient.newCall(request).useCancellable { resp ->
                if (!resp.isSuccessful) {
                    return@withContext HuyaCredResurrectionOutcome.TransientFailure(
                        "虎牙凭证续期服务暂时不可用 (HTTP ${resp.code})"
                    )
                }
                val text = resp.body.readUtf8Limited(MAX_AUTH_RESPONSE_BYTES, "Huya credLogin").trim()
                text to PlatformCookieUtils.collectRedirectChainSetCookies(resp)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: IOException) {
            return@withContext HuyaCredResurrectionOutcome.TransientFailure(
                "虎牙凭证续期网络异常: ${e.message ?: e::class.simpleName}"
            )
        } catch (e: Exception) {
            return@withContext HuyaCredResurrectionOutcome.TransientFailure(
                "虎牙凭证续期异常: ${e.message ?: e::class.simpleName}"
            )
        }

        if (!bodyText.startsWith("{") || !bodyText.endsWith("}")) {
            return@withContext HuyaCredResurrectionOutcome.TransientFailure("虎牙凭证续期返回非 JSON 响应")
        }

        val root = try {
            FlexJson.parser.parseToJsonElement(bodyText).jsonObject
        } catch (_: Throwable) {
            return@withContext HuyaCredResurrectionOutcome.TransientFailure("虎牙凭证续期 JSON 解析失败")
        }

        if (parseUdbReturnCode(root) != 0L) {
            return@withContext HuyaCredResurrectionOutcome.Rejected
        }

        val freshAuthKeys = setOf("udb_biztoken", "udb_l", "yyuid", "udb_uid", "udb_oar", "udb_c")
        var issuedFreshAuth = setCookies.any { hdr ->
            val parsed = PlatformCookieUtils.parseSetCookieHeader(hdr)
            parsed != null && !parsed.isDeletion && parsed.name.lowercase(Locale.ROOT) in freshAuthKeys
        }
        PlatformCookieUtils.applySetCookieHeaders(
            target = tempCopy,
            setCookieHeaders = setCookies,
            honorDeletions = false
        )

        if (!issuedFreshAuth) {
            val dataObj = root["data"] as? JsonObject
            val domainUrls = HuyaQrLoginClient.extractTrustedDomainUrls(dataObj?.get("domainUrlList"))
            for (seedUrl in domainUrls) {
                val _ = runCatchingCancellable {
                    val seedReq = Request.Builder()
                        .url(seedUrl)
                        .get()
                        .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                        .header("Referer", HuyaAntiCodeSigner.HUYA_WEB_REFERER)
                        .header("Cookie", HuyaCookieHelper.formatCookieMap(tempCopy))
                        .build()
                    httpClient.newCall(seedReq).useCancellable { seedResp ->
                        val seedSetCookies = PlatformCookieUtils.collectRedirectChainSetCookies(seedResp)
                        if (seedSetCookies.any { hdr ->
                                val parsed = PlatformCookieUtils.parseSetCookieHeader(hdr)
                                parsed != null && !parsed.isDeletion && parsed.name.lowercase(Locale.ROOT) in freshAuthKeys
                            }
                        ) {
                            issuedFreshAuth = true
                        }
                        PlatformCookieUtils.applySetCookieHeaders(
                            target = tempCopy,
                            setCookieHeaders = seedSetCookies,
                            honorDeletions = false
                        )
                    }
                }
            }
        }

        if (!issuedFreshAuth) {
            return@withContext HuyaCredResurrectionOutcome.Rejected
        }

        val resurrectedCookie = HuyaCookieHelper.formatCookieMap(tempCopy)
        if (!HuyaCookieHelper.hasAuthenticatedToken(resurrectedCookie)) {
            return@withContext HuyaCredResurrectionOutcome.Rejected
        }
        HuyaCredResurrectionOutcome.Resurrected(resurrectedCookie)
    }

    companion object {
        private const val URL_UDB_CHECK_LOGIN =
            "https://l.huya.com/udb_web/udbport2.php?m=HuyaLogin&do=checkLogin"
        private const val URL_UDB_COOKIE_EXCHANGE = "https://udblgn.huya.com/web/cookieExchange"
        private const val URL_UDB_CRED_LOGIN = "https://udblgn.huya.com/web/credLogin"
        private const val UDB_LGN_ORIGIN = "https://udblgn.huya.com"
        private const val UDB_LGN_PROXY_REFERER = "https://udblgn.huya.com/proxy.html"
        private const val UDB_URI_COOKIE_EXCHANGE = "70015"
        private const val UDB_URI_CRED_LOGIN = "70017"
        private const val UDB_WEB_APP_ID = "5002"
        private const val UDB_WEB_APP_SIGN = "1ce3bf682483d03f146f58232ec10635"
        private const val UDB_WEB_VERSION = "2.6"
        private const val UDB_WEB_LCID = "2052"
        private const val UDB_ENCODED_HOME_PAGE = "https%3A%2F%2Fwww.huya.com%2F"
        private const val MAX_AUTH_RESPONSE_BYTES = 1024 * 1024

        private val JSON_UTF8_MEDIA_TYPE = "application/json;charset=UTF-8".toMediaType()

        private fun buildUdbRenewalBodyJson(uri: String, sdid: String): String =
            buildJsonObject {
                put("uri", uri)
                put("version", UDB_WEB_VERSION)
                put("context", "1")
                put("appId", UDB_WEB_APP_ID)
                put("appSign", UDB_WEB_APP_SIGN)
                put("lcid", UDB_WEB_LCID)
                put("traceid", UUID.randomUUID().toString())
                put("sdid", sdid)
                put("data", buildJsonObject {
                    put("page", UDB_ENCODED_HOME_PAGE)
                })
            }.toString()

        private fun parseUdbReturnCode(root: JsonObject): Long {
            val raw = root["returnCode"] ?: root["return_code"] ?: return -1L
            return when (raw) {
                is JsonPrimitive -> raw.content.trim().toLongOrNull() ?: -1L
                else -> -1L
            }
        }

        private fun lookupCookieIgnoreCase(cookies: Map<String, String>, name: String): String =
            cookies[name]
                ?: cookies.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
                ?: ""

        private fun firstNonZero(vararg values: Long): Long =
            values.firstOrNull { it != 0L } ?: 0L
    }
}
