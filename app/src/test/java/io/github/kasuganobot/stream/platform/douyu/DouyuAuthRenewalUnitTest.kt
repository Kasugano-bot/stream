package io.github.kasuganobot.stream.platform.douyu

import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlatformAuthHealth
import io.github.kasuganobot.stream.core.model.PlatformAuthStatus
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.platform.PlatformAuthAnomaly
import io.github.kasuganobot.stream.core.platform.PlatformAuthStore
import io.github.kasuganobot.stream.core.platform.PlatformCookieUtils
import io.github.kasuganobot.stream.core.platform.PlatformSessionCheckResult
import io.github.kasuganobot.stream.core.platform.QrLoginSession
import io.github.kasuganobot.stream.core.platform.QrPollStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException
import java.util.Base64
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class DouyuAuthRenewalUnitTest {

    private class RecordingDouyuAuthStore(
        initialCookie: String = "",
        initialStatus: PlatformAuthStatus = if (initialCookie.isBlank()) {
            PlatformAuthStatus.NOT_LOGGED_IN
        } else {
            PlatformAuthStatus.UNVERIFIED
        }
    ) : PlatformAuthStore {
        private val cookiesState = MutableStateFlow(
            if (initialCookie.isNotEmpty()) mapOf(Platform.DOUYU to initialCookie) else emptyMap()
        )
        private val healthState = MutableStateFlow(
            mapOf(Platform.DOUYU to PlatformAuthHealth(platform = Platform.DOUYU, status = initialStatus))
        )
        val anomalies = Collections.synchronizedList(ArrayList<PlatformAuthAnomaly>())
        val atomicUpdates = Collections.synchronizedList(ArrayList<Pair<String, String>>())

        override val cookiesFlow: StateFlow<Map<Platform, String>> = cookiesState
        override val authHealthFlow: StateFlow<Map<Platform, PlatformAuthHealth>> = healthState

        override fun getCookie(platform: Platform): String = cookiesState.value[platform].orEmpty()

        override suspend fun setCookie(platform: Platform, cookie: String) {
            cookiesState.value = cookiesState.value + (platform to cookie)
        }

        override suspend fun clearCookie(platform: Platform) {
            cookiesState.value = cookiesState.value - platform
        }

        override suspend fun updateCookieIfMatch(
            platform: Platform,
            expectedCookie: String,
            newCookie: String
        ): Boolean {
            val matched = super.updateCookieIfMatch(platform, expectedCookie, newCookie)
            if (matched) {
                atomicUpdates.add(expectedCookie to newCookie)
            }
            return matched
        }

        override fun notifyAuthAnomaly(platform: Platform, failedCookie: String, reason: String) {
            anomalies.add(PlatformAuthAnomaly(platform, failedCookie, reason))
        }
    }

    private fun buildJwt(expEpochSec: Long, uid: Long = 99887766L): String {
        val header = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray(Charsets.UTF_8))
        val payload = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("""{"userid":$uid,"exp":$expEpochSec}""".toByteArray(Charsets.UTF_8))
        return "$header.$payload.signature2026"
    }

    @Test
    fun parseJwtExpiryEpochSec_extractsNumericExp_andRejectsPlaceholdersOrMalformedTokens() {
        val exp = 1_797_300_000L
        val jwt = buildJwt(exp)
        assertEquals(exp, DouyuCookieSanitizer.parseJwtExpiryEpochSec(jwt))

        assertNull(DouyuCookieSanitizer.parseJwtExpiryEpochSec("goodJwt"))
        assertNull(DouyuCookieSanitizer.parseJwtExpiryEpochSec("a.b"))
        assertNull(DouyuCookieSanitizer.parseJwtExpiryEpochSec("a.not_base64!.c"))

        val strExpPayload = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("""{"exp":"1797300000"}""".toByteArray(Charsets.UTF_8))
        assertNull(DouyuCookieSanitizer.parseJwtExpiryEpochSec("hdr.$strExpPayload.sig"))

        val zeroExpPayload = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("""{"exp":0}""".toByteArray(Charsets.UTF_8))
        assertNull(DouyuCookieSanitizer.parseJwtExpiryEpochSec("hdr.$zeroExpPayload.sig"))
    }

    @Test
    fun qrLoginCallback_preservesFullSsoLtp0AndUserCookiesAcrossRedirectChain_whileH5StreamSanitizesTo4Keys() =
        runBlocking {
            val fixedNowMs = 1_797_250_000_000L
            val nowSec = fixedNowMs / 1000L
            val validJwt = buildJwt(nowSec + 86_400L, uid = 66554433L)
            val store = RecordingDouyuAuthStore()
            val outboundH5Cookies = Collections.synchronizedList(ArrayList<String>())

            val mockClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    val path = req.url.encodedPath
                    when {
                        path == "/japi/scan/auth" -> jsonResponse(
                            req,
                            """{"error":0,"data":{"url":"//passport.douyu.com/member/login/qrCallback?ticket=tk1"}}""",
                            setCookies = listOf(
                                "LTP0=sso_long_term_ltp0_secret; Domain=passport.douyu.com; Path=/; HttpOnly"
                            )
                        )

                        path == "/member/login/qrCallback" -> {
                            // Simulate a 302 redirect hop setting cross-domain cookies before final JSONP response
                            val hopReq = Request.Builder()
                                .url("https://passport.douyu.com/member/login/hop1")
                                .build()
                            val priorRedirectHop = Response.Builder()
                                .request(hopReq)
                                .protocol(Protocol.HTTP_1_1)
                                .code(302)
                                .message("Found")
                                .addHeader("Set-Cookie", "wan_auth37wan=wan_sso_tok; Domain=.douyu.com; Path=/")
                                .addHeader("Set-Cookie", "dy_auth=web_dy_auth_tok; Domain=.douyu.com; Path=/")
                                .build()

                            Response.Builder()
                                .request(req)
                                .priorResponse(priorRedirectHop)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .addHeader("Set-Cookie", "acf_auth=h5_acf_tok; Domain=.douyu.com; Path=/")
                                .addHeader("Set-Cookie", "acf_jwt_token=$validJwt; Domain=.douyu.com; Path=/")
                                .addHeader("Set-Cookie", "acf_stk=stk_999; Domain=.douyu.com; Path=/")
                                .addHeader("Set-Cookie", "acf_ltkid=ltk_888; Domain=.douyu.com; Path=/")
                                .addHeader("Set-Cookie", "acf_uid=66554433; Domain=.douyu.com; Path=/")
                                .addHeader(
                                    "Set-Cookie",
                                    "acf_nickname=%E6%96%97%E9%B1%BC%E6%B5%81%E5%85%89%E5%93%A5; Domain=.douyu.com; Path=/"
                                )
                                .body(
                                    """appClient_json_callback({"error":0,"data":{"uid":"66554433"}})"""
                                        .toResponseBody("application/javascript".toMediaType())
                                )
                                .build()
                        }

                        path.contains("getEncryption") -> {
                            outboundH5Cookies.add(req.header("Cookie").orEmpty())
                            jsonResponse(
                                req,
                                """
                                {
                                  "error": 0,
                                  "data": {
                                    "key": "k1",
                                    "rand_str": "r1",
                                    "enc_time": 1,
                                    "enc_data": "ed1",
                                    "is_special": 0,
                                    "expire_at": ${nowSec + 3600}
                                  }
                                }
                                """.trimIndent()
                            )
                        }

                        path.contains("getH5PlayV1") -> {
                            outboundH5Cookies.add(req.header("Cookie").orEmpty())
                            jsonResponse(
                                req,
                                """
                                {
                                  "error": 0,
                                  "data": {
                                    "room_id": 9999,
                                    "rtmp_live": "https://hw.douyucdn2.cn/live/9999r_origin.flv?wsAuth=ok",
                                    "rtmp_cdn": "hw-h5",
                                    "rate": 0,
                                    "cdnsWithName": [{"name": "华为", "cdn": "hw-h5"}],
                                    "multirates": [{"name": "原画1080P60", "rate": 0, "bit": 10000}]
                                  }
                                }
                                """.trimIndent()
                            )
                        }

                        else -> throw AssertionError("Unexpected URL: ${req.url}")
                    }
                })
                .build()

            val extractor = DouyuExtractor(
                authStore = store,
                httpClient = mockClient,
                clockMs = { fixedNowMs }
            )
            val qrSession = QrLoginSession(
                platform = Platform.DOUYU,
                qrContentUrl = "https://passport.douyu.com/qr/1",
                pollKey = "did_qr_session_01:scan_code_abc"
            )

            val pollResult = extractor.pollQrLoginSession(qrSession).getOrThrow()
            assertTrue("Expected QrPollStatus.Success, got $pollResult", pollResult is QrPollStatus.Success)
            pollResult as QrPollStatus.Success

            assertEquals("斗鱼流光哥", pollResult.userSummary)
            val savedMap = PlatformCookieUtils.parseCookieHeader(store.getCookie(Platform.DOUYU))
            assertEquals(pollResult.cookie, store.getCookie(Platform.DOUYU))
            assertEquals("sso_long_term_ltp0_secret", savedMap["LTP0"])
            assertEquals("wan_sso_tok", savedMap["wan_auth37wan"])
            assertEquals("web_dy_auth_tok", savedMap["dy_auth"])
            assertEquals("h5_acf_tok", savedMap["acf_auth"])
            assertEquals(validJwt, savedMap["acf_jwt_token"])
            assertEquals("stk_999", savedMap["acf_stk"])
            assertEquals("ltk_888", savedMap["acf_ltkid"])
            assertEquals("66554433", savedMap["acf_uid"])
            assertEquals("%E6%96%97%E9%B1%BC%E6%B5%81%E5%85%89%E5%93%A5", savedMap["acf_nickname"])
            assertEquals("did_qr_session_01", savedMap["dy_did"])
            assertEquals("did_qr_session_01", savedMap["acf_did"])

            // Verify H5 stream endpoints strictly strip LTP0 / dy_auth / acf_nickname down to the clean 4-key header
            val stream = extractor.resolvePlayableStream("9999").getOrThrow()
            val expectedH5Header =
                "acf_auth=h5_acf_tok; acf_jwt_token=$validJwt; dy_did=did_qr_session_01; acf_did=did_qr_session_01"
            assertEquals(listOf(expectedH5Header, expectedH5Header), outboundH5Cookies)
            assertEquals(expectedH5Header, stream.headers["Cookie"])
        }

    @Test
    fun safeAuth_renewsExpiringOrMissingH5Tokens_protectsLtp0_invalidatesSigner_andFallsBackToIframeSafeAuth() =
        runBlocking {
            val nowClock = AtomicLong(1_797_250_000_000L)
            val nowSec = nowClock.get() / 1000L
            val freshExp = nowSec + 14 * 86_400L
            val freshJwt = buildJwt(freshExp, uid = 11223344L)
            val safeAuthPrimaryCalls = AtomicInteger(0)
            val safeAuthIframeCalls = AtomicInteger(0)
            val getEncCalls = AtomicInteger(0)
            var primaryErrorCode = 0

            val mockClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    val path = req.url.encodedPath
                    when {
                        path == "/wgapi/member/passport/safeAuth" -> {
                            safeAuthPrimaryCalls.incrementAndGet()
                            assertEquals("1", req.url.queryParameter("client_id"))
                            assertEquals("https://www.douyu.com/", req.url.queryParameter("redirect_url"))
                            assertTrue(req.url.encodedQuery.orEmpty().contains("redirect_url=https%3A%2F%2Fwww.douyu.com%2F"))
                            assertEquals("https://www.douyu.com/", req.header("Referer"))
                            assertEquals(NetworkClientFactory.DESKTOP_CHROME_UA, req.header("User-Agent"))
                            assertTrue(
                                "safeAuth MUST carry full unsanitized Cookie including LTP0",
                                req.header("Cookie").orEmpty().contains("LTP0=")
                            )

                            if (primaryErrorCode == 0) {
                                jsonResponse(
                                    req,
                                    """{"error":0,"msg":"ok"}""",
                                    setCookies = listOf(
                                        // Attempt accidental deletion of LTP0 to verify protectedKeys safeguards it!
                                        "LTP0=deleted; Max-Age=0; Domain=passport.douyu.com; Path=/",
                                        "acf_auth=renewed_acf_2026; Domain=.douyu.com; Path=/",
                                        "acf_jwt_token=$freshJwt; Domain=.douyu.com; Path=/",
                                        "acf_stk=renewed_stk; Domain=.douyu.com; Path=/",
                                        "acf_uid=11223344; Domain=.douyu.com; Path=/",
                                        "acf_nickname=%E9%9D%99%E9%BB%98%E7%BB%AD%E6%9C%9F%E5%90%9B; Domain=.douyu.com; Path=/"
                                    )
                                )
                            } else {
                                jsonResponse(req, """{"error":$primaryErrorCode,"msg":"err"}""")
                            }
                        }

                        path == "/lapi/passport/iframe/safeAuth" -> {
                            safeAuthIframeCalls.incrementAndGet()
                            assertEquals("1", req.url.queryParameter("client_id"))
                            jsonResponse(
                                req,
                                """{"error":0,"msg":"ok"}""",
                                setCookies = listOf(
                                    "acf_auth=iframe_acf_2026; Domain=.douyu.com; Path=/",
                                    "acf_jwt_token=$freshJwt; Domain=.douyu.com; Path=/",
                                    "acf_uid=11223344; Domain=.douyu.com; Path=/",
                                    "acf_nickname=IframeRenewed; Domain=.douyu.com; Path=/"
                                )
                            )
                        }

                        path == "/wgapi/livenc/liveweb/follow/specialHeadList" -> {
                            assertEquals("XMLHttpRequest", req.header("X-Requested-With"))
                            assertEquals("https://www.douyu.com/", req.header("Referer"))
                            val ck = req.header("Cookie").orEmpty()
                            if (ck.contains("acf_auth=renewed_acf_2026") || ck.contains("acf_auth=iframe_acf_2026")) {
                                jsonResponse(req, """{"error":0,"data":{"list":[]}}""")
                            } else {
                                jsonResponse(req, """{"error":-1,"msg":"unauthenticated"}""")
                            }
                        }

                        path.contains("getEncryption") -> {
                            getEncCalls.incrementAndGet()
                            jsonResponse(
                                req,
                                """
                                {
                                  "error": 0,
                                  "data": {
                                    "key": "k_${getEncCalls.get()}",
                                    "rand_str": "r_${getEncCalls.get()}",
                                    "enc_time": 1,
                                    "enc_data": "ed_${getEncCalls.get()}",
                                    "is_special": 0,
                                    "expire_at": ${nowSec + 3600}
                                  }
                                }
                                """.trimIndent()
                            )
                        }

                        else -> throw AssertionError("Unexpected URL: ${req.url}")
                    }
                })
                .build()

            val extractor = DouyuExtractor(httpClient = mockClient, clockMs = { nowClock.get() })

            // Pre-populate encryption cache for did="did_renew_1" to verify safeAuth invalidates it
            val oldJwtExpiringIn6h = buildJwt(nowSec + 6 * 3600L, uid = 11223344L) // < 12h (43200s) window!
            val preCookie =
                "LTP0=valid_ltp0_token; acf_auth=old_acf; acf_jwt_token=$oldJwtExpiringIn6h; dy_did=did_renew_1; acf_did=did_renew_1"
            extractor.signer.getOrFetchDescriptor(
                DouyuCookieSanitizer.sanitize(preCookie, nowEpochSec = nowSec),
                nowMs = nowClock.get()
            )
            assertEquals(1, getEncCalls.get())

            // 1) < 12h remaining JWT triggers proactive Step 1 safeAuth renewal + protects LTP0 + invalidates signer
            val checkRes = extractor.inspectAndRenewSession(preCookie, allowRenewal = true)
            assertTrue("Expected Valid auto-renewed session, got $checkRes", checkRes is PlatformSessionCheckResult.Valid)
            checkRes as PlatformSessionCheckResult.Valid
            assertTrue(checkRes.autoRenewed)
            assertEquals("静默续期君", checkRes.accountName)
            assertEquals("11223344", checkRes.accountId)
            assertEquals(freshExp, checkRes.expiresAtEpochSec)
            assertNotNull(checkRes.updatedCookie)

            val renewedMap = PlatformCookieUtils.parseCookieHeader(checkRes.updatedCookie!!)
            assertEquals("valid_ltp0_token", renewedMap["LTP0"])
            assertEquals("renewed_acf_2026", renewedMap["acf_auth"])
            assertEquals(freshJwt, renewedMap["acf_jwt_token"])
            assertEquals("did_renew_1", renewedMap["dy_did"])

            // Confirm signer cache for did_renew_1 was invalidated (re-fetching old auth triggers new getEncryption)
            extractor.signer.getOrFetchDescriptor(
                DouyuCookieSanitizer.sanitize(preCookie, nowEpochSec = nowSec),
                nowMs = nowClock.get()
            )
            assertEquals(2, getEncCalls.get())

            // 2) enrichSavedCookie bootstraps missing acf_auth/acf_jwt_token when WebView only captured LTP0
            val webViewPartial = "LTP0=valid_ltp0_token; dy_did=did_webview"
            val enriched = extractor.enrichSavedCookie(webViewPartial)
            val enrichedMap = PlatformCookieUtils.parseCookieHeader(enriched)
            assertEquals("valid_ltp0_token", enrichedMap["LTP0"])
            assertEquals("renewed_acf_2026", enrichedMap["acf_auth"])
            assertEquals(freshJwt, enrichedMap["acf_jwt_token"])

            // 3) Primary safeAuth returning non-0 and non-16 falls back to /lapi/passport/iframe/safeAuth?client_id=1
            primaryErrorCode = 5002
            val expiredJwt = buildJwt(nowSec - 3600L, uid = 11223344L)
            val fallbackRes = extractor.inspectAndRenewSession(
                "LTP0=valid_ltp0_token; acf_auth=old_acf; acf_jwt_token=$expiredJwt; dy_did=did_fb",
                allowRenewal = true
            )
            assertTrue(fallbackRes is PlatformSessionCheckResult.Valid)
            fallbackRes as PlatformSessionCheckResult.Valid
            assertEquals(1, safeAuthIframeCalls.get())
            assertTrue(fallbackRes.updatedCookie!!.contains("acf_auth=iframe_acf_2026"))

            // 4) Primary safeAuth returning error == 16 (not logged in) does NOT call iframe fallback -> Expired
            primaryErrorCode = 16
            safeAuthIframeCalls.set(0)
            val err16Res = extractor.inspectAndRenewSession(
                "LTP0=dead_ltp0; acf_auth=old_acf; acf_jwt_token=$expiredJwt; acf_uid=11223344; acf_nickname=OldNick",
                allowRenewal = true
            )
            assertTrue(err16Res is PlatformSessionCheckResult.Expired)
            err16Res as PlatformSessionCheckResult.Expired
            assertEquals(0, safeAuthIframeCalls.get())
            assertEquals("斗鱼登录令牌已过期，请重新登录", err16Res.reason)
            assertEquals("OldNick", err16Res.previousAccountName)
            assertEquals("11223344", err16Res.previousAccountId)
        }

    @Test
    fun specialHeadList_detectsForgedOrServerKickedTokensWithUnexpiredJwt_andRecoversViaLtp0WhenAvailable() =
        runBlocking {
            val fixedNowMs = 1_797_250_000_000L
            val nowSec = fixedNowMs / 1000L
            val futureJwt = buildJwt(nowSec + 7 * 86_400L, uid = 55667788L) // 7 days remaining (> 12h)
            val renewedJwt = buildJwt(nowSec + 14 * 86_400L, uid = 55667788L)
            var headErrorCode = 901

            val mockClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val ck = req.header("Cookie").orEmpty()
                    when (req.url.encodedPath) {
                        "/wgapi/livenc/liveweb/follow/specialHeadList" -> {
                            if (ck.contains("acf_auth=recovered_acf")) {
                                jsonResponse(req, """{"error":0,"data":{}}""")
                            } else {
                                jsonResponse(req, """{"error":$headErrorCode,"msg":"kicked offline"}""")
                            }
                        }

                        "/wgapi/member/passport/safeAuth" -> {
                            if (ck.contains("LTP0=good_ltp0")) {
                                jsonResponse(
                                    req,
                                    """{"error":0}""",
                                    setCookies = listOf(
                                        "acf_auth=recovered_acf; Domain=.douyu.com; Path=/",
                                        "acf_jwt_token=$renewedJwt; Domain=.douyu.com; Path=/"
                                    )
                                )
                            } else {
                                jsonResponse(req, """{"error":16,"msg":"ltp0 expired"}""")
                            }
                        }

                        else -> throw AssertionError("Unexpected URL: ${req.url}")
                    }
                }
                .build()

            val extractor = DouyuExtractor(httpClient = mockClient, clockMs = { fixedNowMs })

            // 1) Forged / server-revoked token without LTP0 (despite 7d future JWT exp!) -> caught by specialHeadList
            for (kickedCode in listOf(-1, 901, -99)) {
                headErrorCode = kickedCode
                val forgedCookie =
                    "acf_auth=forged_token; acf_jwt_token=$futureJwt; acf_uid=55667788; acf_nickname=%E8%A2%AB%E8%B8%A2%E7%8E%A9%E5%AE%B6"
                val res = extractor.inspectAndRenewSession(forgedCookie, allowRenewal = true)
                assertTrue("Code $kickedCode must mark session Expired, got $res", res is PlatformSessionCheckResult.Expired)
                res as PlatformSessionCheckResult.Expired
                assertEquals("斗鱼登录态已失效，请重新登录", res.reason)
                assertEquals("被踢玩家", res.previousAccountName)
                assertEquals("55667788", res.previousAccountId)
            }

            // 2) Server-revoked H5 token WITH valid LTP0 -> reactive Step 3 safeAuth + specialHeadList recheck succeeds!
            headErrorCode = -1
            val recoverableCookie =
                "LTP0=good_ltp0; acf_auth=kicked_h5_tok; acf_jwt_token=$futureJwt; acf_uid=55667788; acf_nickname=%E5%A4%8D%E6%B4%BB%E7%8E%A9%E5%AE%B6"
            val recovered = extractor.inspectAndRenewSession(recoverableCookie, allowRenewal = true)
            assertTrue("Expected reactive safeAuth recovery, got $recovered", recovered is PlatformSessionCheckResult.Valid)
            recovered as PlatformSessionCheckResult.Valid
            assertTrue(recovered.autoRenewed)
            assertTrue(recovered.updatedCookie!!.contains("acf_auth=recovered_acf"))
            assertEquals("复活玩家", recovered.accountName)
            assertEquals("55667788", recovered.accountId)

            // 3) Invalid format when neither H5 pair nor LTP0 is present
            assertEquals(PlatformSessionCheckResult.NotLoggedIn, extractor.inspectAndRenewSession(""))
            val invalid = extractor.inspectAndRenewSession("dy_did=123; PHPSESSID=xyz")
            assertTrue(invalid is PlatformSessionCheckResult.InvalidFormat)
            assertEquals(
                "缺少斗鱼核心登录字段 acf_auth / acf_jwt_token",
                (invalid as PlatformSessionCheckResult.InvalidFormat).reason
            )
        }

    @Test
    fun transientNetworkErrorsNeverFalseExpire_andResolvePlayableStreamSupportsInlineRenewalBypassAndAnomalyReporting() =
        runBlocking {
            val fixedNowMs = 1_797_250_000_000L
            val nowSec = fixedNowMs / 1000L
            val expiredJwt = buildJwt(nowSec - 1800L, uid = 77665544L)
            val freshJwt = buildJwt(nowSec + 86_400L, uid = 77665544L)

            // 1) Transient network timeout during safeAuth when JWT is expired -> TransientError (NOT Expired!)
            val timeoutClient = OkHttpClient.Builder()
                .addInterceptor { throw SocketTimeoutException("passport.douyu.com timed out") }
                .build()
            val timeoutExtractor = DouyuExtractor(httpClient = timeoutClient, clockMs = { fixedNowMs })
            val transientSafeAuth = timeoutExtractor.inspectAndRenewSession(
                "LTP0=live_ltp0; acf_auth=old; acf_jwt_token=$expiredJwt",
                allowRenewal = true
            )
            assertTrue(
                "Network timeout during safeAuth must return TransientError, got $transientSafeAuth",
                transientSafeAuth is PlatformSessionCheckResult.TransientError
            )

            // 2) HTTP 502 on specialHeadList -> TransientError (NOT Expired!)
            val http502Client = OkHttpClient.Builder()
                .addInterceptor { chain -> jsonResponse(chain.request(), "Bad Gateway", code = 502) }
                .build()
            val http502Extractor = DouyuExtractor(httpClient = http502Client, clockMs = { fixedNowMs })
            val transientHead = http502Extractor.inspectAndRenewSession(
                "acf_auth=good; acf_jwt_token=$freshJwt",
                allowRenewal = true
            )
            assertTrue(transientHead is PlatformSessionCheckResult.TransientError)

            // 3) Inline renewal in resolvePlayableStream: expired JWT + live LTP0 -> zero-degradation high-bitrate origin!
            val initialExpiredWithLtp0 =
                "LTP0=live_ltp0; acf_auth=expired_acf; acf_jwt_token=$expiredJwt; dy_did=did_inline"
            val inlineStore = RecordingDouyuAuthStore(initialCookie = initialExpiredWithLtp0)

            val inlineClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val path = req.url.encodedPath
                    val ck = req.header("Cookie").orEmpty()
                    when {
                        path == "/wgapi/member/passport/safeAuth" -> jsonResponse(
                            req,
                            """{"error":0}""",
                            setCookies = listOf(
                                "acf_auth=inline_fresh_acf; Domain=.douyu.com; Path=/",
                                "acf_jwt_token=$freshJwt; Domain=.douyu.com; Path=/"
                            )
                        )
                        path == "/wgapi/livenc/liveweb/follow/specialHeadList" ->
                            jsonResponse(req, """{"error":0,"data":{}}""")
                        path.contains("getEncryption") -> jsonResponse(
                            req,
                            """
                            {
                              "error": 0,
                              "data": {
                                "key": "ik",
                                "rand_str": "ir",
                                "enc_time": 1,
                                "enc_data": "ied",
                                "is_special": 0,
                                "expire_at": ${nowSec + 3600}
                              }
                            }
                            """.trimIndent()
                        )
                        path.contains("getH5PlayV1") -> {
                            assertTrue(
                                "getH5PlayV1 must receive inline-renewed sanitized H5 session",
                                ck.contains("acf_auth=inline_fresh_acf") && !ck.contains("LTP0")
                            )
                            jsonResponse(
                                req,
                                """
                                {
                                  "error": 0,
                                  "data": {
                                    "room_id": 8888,
                                    "rtmp_live": "https://hw.douyucdn2.cn/live/8888r_10m_origin.flv?wsAuth=authed",
                                    "rtmp_cdn": "hw-h5",
                                    "rate": 0,
                                    "cdnsWithName": [{"name": "华为", "cdn": "hw-h5"}],
                                    "multirates": [{"name": "蓝光10M", "rate": 0, "bit": 10000}]
                                  }
                                }
                                """.trimIndent()
                            )
                        }
                        else -> throw AssertionError("Unexpected URL: ${req.url}")
                    }
                }
                .build()

            val inlineExtractor = DouyuExtractor(
                authStore = inlineStore,
                httpClient = inlineClient,
                clockMs = { fixedNowMs }
            )
            val inlineStream = inlineExtractor.resolvePlayableStream("8888").getOrThrow()
            assertTrue(inlineStream.url.contains("8888r_10m_origin.flv"))
            assertNull("Authenticated stream must have null expiresAtEpochSec (no 300s guest cutoff)", inlineStream.expiresAtEpochSec)
            assertEquals(1, inlineStore.atomicUpdates.size)
            assertTrue(inlineStore.getCookie(Platform.DOUYU).contains("LTP0=live_ltp0"))
            assertTrue(inlineStore.getCookie(Platform.DOUYU).contains("acf_auth=inline_fresh_acf"))
            assertTrue(inlineStore.anomalies.isEmpty())

            // 4) Fast bypass when hasExpiredAlert == true, and passive anomaly reporting when getH5PlayV1 falls back to guest
            val bypassStore = RecordingDouyuAuthStore(
                initialCookie = "LTP0=dead; acf_auth=dead; acf_jwt_token=$freshJwt; dy_did=did_bypass",
                initialStatus = PlatformAuthStatus.EXPIRED
            )
            val fallbackStore = RecordingDouyuAuthStore(
                initialCookie = "acf_auth=revoked_server_tok; acf_jwt_token=$freshJwt; dy_did=did_fb2"
            )
            val bypassSafeAuthCalls = AtomicInteger(0)

            val bypassAndFallbackClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val path = req.url.encodedPath
                    val ck = req.header("Cookie").orEmpty()
                    when {
                        path.contains("safeAuth") -> {
                            bypassSafeAuthCalls.incrementAndGet()
                            jsonResponse(req, """{"error":16}""")
                        }
                        path.contains("getEncryption") -> jsonResponse(
                            req,
                            """
                            {
                              "error": 0,
                              "data": {
                                "key": "gk",
                                "rand_str": "gr",
                                "enc_time": 1,
                                "enc_data": "ged",
                                "is_special": 0,
                                "expire_at": ${nowSec + 3600}
                              }
                            }
                            """.trimIndent()
                        )
                        path.contains("getH5PlayV1") -> {
                            if (ck.contains("acf_auth=")) {
                                jsonResponse(req, """{"error":403,"msg":"revoked"}""")
                            } else {
                                jsonResponse(
                                    req,
                                    """
                                    {
                                      "error": 0,
                                      "data": {
                                        "room_id": 7777,
                                        "rtmp_live": "https://hw.douyucdn2.cn/live/7777r_guest.flv?wsAuth=guest",
                                        "rtmp_cdn": "hw-h5",
                                        "rate": 0,
                                        "cdnsWithName": [{"name": "华为", "cdn": "hw-h5"}],
                                        "multirates": [{"name": "原画", "rate": 0, "bit": 4000}]
                                      }
                                    }
                                    """.trimIndent()
                                )
                            }
                        }
                        else -> throw AssertionError("Unexpected URL: ${req.url}")
                    }
                }
                .build()

            val bypassExtractor = DouyuExtractor(
                authStore = bypassStore,
                httpClient = bypassAndFallbackClient,
                clockMs = { fixedNowMs }
            )
            val bypassedStream = bypassExtractor.resolvePlayableStream("7777").getOrThrow()
            assertTrue(bypassedStream.url.contains("7777r_guest.flv"))
            assertEquals(0, bypassSafeAuthCalls.get())
            assertTrue("Already-expired alert must bypass without re-reporting anomaly", bypassStore.anomalies.isEmpty())

            val fallbackExtractor = DouyuExtractor(
                authStore = fallbackStore,
                httpClient = bypassAndFallbackClient,
                clockMs = { fixedNowMs }
            )
            val fallbackStream = fallbackExtractor.resolvePlayableStream("7777").getOrThrow()
            assertTrue(fallbackStream.url.contains("7777r_guest.flv"))
            assertEquals(1, fallbackStore.anomalies.size)
            assertEquals("douyu_auth_expired", fallbackStore.anomalies.single().reason)
        }

    private fun jsonResponse(
        request: Request,
        body: String,
        code: Int = 200,
        setCookies: List<String> = emptyList()
    ): Response {
        val builder = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(body.toResponseBody("application/json;charset=UTF-8".toMediaType()))
        for (ck in setCookies) {
            builder.addHeader("Set-Cookie", ck)
        }
        return builder.build()
    }
}
