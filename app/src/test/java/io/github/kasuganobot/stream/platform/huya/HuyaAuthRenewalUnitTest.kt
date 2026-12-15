package io.github.kasuganobot.stream.platform.huya

import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlatformAuthHealth
import io.github.kasuganobot.stream.core.model.PlatformAuthStatus
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.platform.PlatformAuthAnomaly
import io.github.kasuganobot.stream.core.platform.PlatformAuthStore
import io.github.kasuganobot.stream.core.platform.PlatformSessionCheckResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

class HuyaAuthRenewalUnitTest {

    private class RecordingAuthStore(
        initialCookie: String = "",
        initialStatus: PlatformAuthStatus = if (initialCookie.isBlank()) {
            PlatformAuthStatus.NOT_LOGGED_IN
        } else {
            PlatformAuthStatus.UNVERIFIED
        }
    ) : PlatformAuthStore {
        private val cookiesState = MutableStateFlow(
            if (initialCookie.isNotEmpty()) mapOf(Platform.HUYA to initialCookie) else emptyMap()
        )
        private val healthState = MutableStateFlow(
            mapOf(Platform.HUYA to PlatformAuthHealth(platform = Platform.HUYA, status = initialStatus))
        )
        val anomalies = Collections.synchronizedList(ArrayList<PlatformAuthAnomaly>())

        override val cookiesFlow: StateFlow<Map<Platform, String>> = cookiesState
        override val authHealthFlow: StateFlow<Map<Platform, PlatformAuthHealth>> = healthState

        override fun getCookie(platform: Platform): String = cookiesState.value[platform].orEmpty()

        override suspend fun setCookie(platform: Platform, cookie: String) {
            cookiesState.value = cookiesState.value + (platform to cookie)
        }

        override suspend fun clearCookie(platform: Platform) {
            cookiesState.value = cookiesState.value - platform
        }

        override fun notifyAuthAnomaly(platform: Platform, failedCookie: String, reason: String) {
            anomalies.add(PlatformAuthAnomaly(platform, failedCookie, reason))
        }
    }

    @Test
    fun authProofKeys_rejectUdbNOnlyFalsePositive_andAcceptRealAuthProofTokens() = runBlocking {
        // udb_n is pure display nickname and must NEVER qualify as an authentication proof token
        assertFalse(HuyaCookieHelper.AUTH_PROOF_KEYS.contains("udb_n"))
        assertFalse(
            HuyaCookieHelper.hasAuthenticatedToken("yyuid=1486578378; udb_n=%E6%B5%81%E5%85%89%E8%99%8E%E7%89%99")
        )
        assertFalse(
            HuyaCookieHelper.hasAuthenticatedToken("udb_uid=1199573670219; udb_n=NickOnly; guid=abc; sdid=s1")
        )
        assertFalse(HuyaCookieHelper.hasAuthenticatedToken("udb_biztoken=tok_without_uid"))

        // Each real proof key paired with yyuid or udb_uid must be accepted (including pasted "Cookie:" prefix)
        for (proofKey in listOf("udb_biztoken", "udb_cred", "udb_l", "udb_oar", "udb_c")) {
            assertTrue(
                "Expected $proofKey + yyuid to pass hasAuthenticatedToken",
                HuyaCookieHelper.hasAuthenticatedToken("Cookie: yyuid=1486578378; $proofKey=token_val")
            )
            assertTrue(
                "Expected $proofKey + udb_uid to pass hasAuthenticatedToken",
                HuyaCookieHelper.hasAuthenticatedToken("udb_uid=1199573670219; $proofKey=token_val")
            )
        }

        val httpCalls = AtomicInteger(0)
        val noNetworkClient = OkHttpClient.Builder()
            .addInterceptor {
                httpCalls.incrementAndGet()
                throw AssertionError("Network must not be called for blank or invalid-format cookies")
            }
            .build()
        val extractor = HuyaExtractor(httpClient = noNetworkClient)

        assertEquals(PlatformSessionCheckResult.NotLoggedIn, extractor.inspectAndRenewSession("   "))
        val invalid = extractor.inspectAndRenewSession("yyuid=1486578378; udb_n=%E6%B5%81%E5%85%89")
        assertTrue("Expected InvalidFormat, got $invalid", invalid is PlatformSessionCheckResult.InvalidFormat)
        assertEquals(
            "缺少虎牙核心 UDB 登录凭证",
            (invalid as PlatformSessionCheckResult.InvalidFormat).reason
        )
        assertEquals(0, httpCalls.get())
    }

    @Test
    fun inspectAndRenewSession_validatesCheckLogin_andPerformsRollingCookieExchangeWhenWriteCookieFlagTrue() =
        runBlocking {
            var writeCookieFlag = true
            val exchangeCalls = AtomicInteger(0)

            val mockClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    when {
                        req.url.host == "l.huya.com" && req.url.encodedPath == "/udb_web/udbport2.php" -> {
                            assertEquals("GET", req.method)
                            assertEquals("HuyaLogin", req.url.queryParameter("m"))
                            assertEquals("checkLogin", req.url.queryParameter("do"))
                            assertEquals("https://www.huya.com/", req.header("Referer"))
                            assertEquals(NetworkClientFactory.DESKTOP_CHROME_UA, req.header("User-Agent"))
                            assertTrue(req.header("Cookie").orEmpty().contains("udb_biztoken=initial_biz"))

                            jsonResponse(
                                req,
                                """
                                {
                                  "isLogined": true,
                                  "isChanged": false,
                                  "uid": "1486578378",
                                  "userName": "huya_user_01",
                                  "userNick": "流光虎牙玩家"
                                }
                                """.trimIndent()
                            )
                        }

                        req.url.host == "udblgn.huya.com" && req.url.encodedPath == "/web/cookieExchange" -> {
                            exchangeCalls.incrementAndGet()
                            assertEquals("POST", req.method)
                            assertEquals("https://udblgn.huya.com", req.header("Origin"))
                            assertEquals("https://udblgn.huya.com/proxy.html", req.header("Referer"))
                            assertEquals(NetworkClientFactory.DESKTOP_CHROME_UA, req.header("User-Agent"))

                            val buf = Buffer()
                            req.body!!.writeTo(buf)
                            val payload = Json.parseToJsonElement(buf.readUtf8()).jsonObject
                            assertEquals("70015", HuyaTarsCodec.parseFlexString(payload["uri"]))
                            assertEquals("2.6", HuyaTarsCodec.parseFlexString(payload["version"]))
                            assertEquals("1", HuyaTarsCodec.parseFlexString(payload["context"]))
                            assertEquals("5002", HuyaTarsCodec.parseFlexString(payload["appId"]))
                            assertEquals(
                                "1ce3bf682483d03f146f58232ec10635",
                                HuyaTarsCodec.parseFlexString(payload["appSign"])
                            )
                            assertEquals("2052", HuyaTarsCodec.parseFlexString(payload["lcid"]))
                            assertTrue(HuyaTarsCodec.parseFlexString(payload["traceid"]).isNotBlank())
                            assertEquals("sdid_xyz", HuyaTarsCodec.parseFlexString(payload["sdid"]))
                            val dataObj = payload["data"]!!.jsonObject
                            assertEquals(
                                "https%3A%2F%2Fwww.huya.com%2F",
                                HuyaTarsCodec.parseFlexString(dataObj["page"])
                            )

                            jsonResponse(
                                req,
                                """{"uri":"70016","returnCode":0,"data":{"writeCookieFlag":$writeCookieFlag}}""",
                                setCookies = listOf(
                                    "udb_biztoken=rotated_biz_2026; Domain=.huya.com; Path=/; Secure",
                                    "udb_l=rotated_l_2026; Domain=.huya.com; Path=/",
                                    "udb_cred=deleted; Max-Age=0; Domain=.huya.com; Path=/"
                                )
                            )
                        }

                        else -> throw AssertionError("Unexpected URL: ${req.url}")
                    }
                })
                .build()

            val extractor = HuyaExtractor(httpClient = mockClient)
            val rawCookie =
                "yyuid=1486578378; udb_biztoken=initial_biz; udb_cred=keep_cred; sdid=sdid_xyz; udb_n=%E6%97%A7%E6%98%B5%E7%A7%B0"

            // 1) allowRenewal = false -> skips cookieExchange
            val readOnly = extractor.inspectAndRenewSession(rawCookie, allowRenewal = false)
            assertTrue(readOnly is PlatformSessionCheckResult.Valid)
            readOnly as PlatformSessionCheckResult.Valid
            assertFalse(readOnly.autoRenewed)
            assertNull(readOnly.updatedCookie)
            assertEquals("流光虎牙玩家", readOnly.accountName)
            assertEquals("1486578378", readOnly.accountId)
            assertEquals(0, exchangeCalls.get())

            // 2) allowRenewal = true & writeCookieFlag = true -> absorbs non-deletion Set-Cookie, preserves udb_cred!
            val renewed = extractor.inspectAndRenewSession(rawCookie, allowRenewal = true)
            assertTrue(renewed is PlatformSessionCheckResult.Valid)
            renewed as PlatformSessionCheckResult.Valid
            assertEquals(1, exchangeCalls.get())
            assertTrue(renewed.autoRenewed)
            assertNotNull(renewed.updatedCookie)
            val rotatedCookie = renewed.updatedCookie.orEmpty()
            assertTrue(rotatedCookie.contains("udb_biztoken=rotated_biz_2026"))
            assertTrue(rotatedCookie.contains("udb_l=rotated_l_2026"))
            assertTrue(
                "Rolling cookieExchange must only absorb non-deletion Set-Cookies",
                rotatedCookie.contains("udb_cred=keep_cred")
            )

            // 3) enrichSavedCookie performs 0-RTT format normalization without duplicate checkLogin/cookieExchange calls
            val enriched = extractor.enrichSavedCookie("Cookie: $rawCookie\r\n")
            assertEquals(rawCookie, enriched)
            assertEquals(1, exchangeCalls.get())

            // 4) writeCookieFlag = false -> ignores Set-Cookie headers
            writeCookieFlag = false
            val notRotated = extractor.inspectAndRenewSession(rawCookie, allowRenewal = true)
            assertTrue(notRotated is PlatformSessionCheckResult.Valid)
            notRotated as PlatformSessionCheckResult.Valid
            assertFalse(notRotated.autoRenewed)
            assertNull(notRotated.updatedCookie)
        }

    @Test
    fun inspectAndRenewSession_handlesIsChanged_andResurrectsExpiredSessionViaCredLoginAndRecheck() =
        runBlocking {
            val checkLoginCalls = AtomicInteger(0)
            val credLoginCalls = AtomicInteger(0)
            var isChangedResponse = false
            var credReturnCode = 0

            val mockClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    val cookieHdr = req.header("Cookie").orEmpty()
                    when {
                        req.url.host == "l.huya.com" && req.url.encodedPath == "/udb_web/udbport2.php" -> {
                            checkLoginCalls.incrementAndGet()
                            if (isChangedResponse) {
                                jsonResponse(
                                    req,
                                    """{"isLogined":false,"isChanged":true,"uid":1486578378,"userNick":"改密用户"}"""
                                )
                            } else if (cookieHdr.contains("udb_biztoken=resurrected_biz_tok")) {
                                jsonResponse(
                                    req,
                                    """{"isLogined":true,"isChanged":false,"uid":1486578378,"userName":"resurrected_name","userNick":""}"""
                                )
                            } else {
                                jsonResponse(
                                    req,
                                    """{"isLogined":false,"isChanged":false,"uid":0}"""
                                )
                            }
                        }

                        req.url.host == "udblgn.huya.com" && req.url.encodedPath == "/web/credLogin" -> {
                            credLoginCalls.incrementAndGet()
                            assertEquals("POST", req.method)
                            assertEquals("https://udblgn.huya.com", req.header("Origin"))
                            assertEquals("https://udblgn.huya.com/proxy.html", req.header("Referer"))
                            assertTrue(cookieHdr.contains("udb_cred=valid_long_cred"))

                            val buf = Buffer()
                            req.body!!.writeTo(buf)
                            val payload = Json.parseToJsonElement(buf.readUtf8()).jsonObject
                            assertEquals("70017", HuyaTarsCodec.parseFlexString(payload["uri"]))
                            assertEquals("5002", HuyaTarsCodec.parseFlexString(payload["appId"]))
                            assertEquals(
                                "1ce3bf682483d03f146f58232ec10635",
                                HuyaTarsCodec.parseFlexString(payload["appSign"])
                            )

                            if (credReturnCode == 0) {
                                jsonResponse(
                                    req,
                                    """{"uri":"70018","returnCode":0,"data":{}}""",
                                    setCookies = listOf(
                                        "udb_biztoken=resurrected_biz_tok; Domain=.huya.com; Path=/; Secure",
                                        "udb_l=resurrected_l_tok; Domain=.huya.com; Path=/",
                                        "yyuid=1486578378; Domain=.huya.com; Path=/"
                                    )
                                )
                            } else {
                                jsonResponse(
                                    req,
                                    """{"uri":"70018","returnCode":$credReturnCode,"description":"cred expired"}"""
                                )
                            }
                        }

                        else -> throw AssertionError("Unexpected URL: ${req.url}")
                    }
                })
                .build()

            val extractor = HuyaExtractor(httpClient = mockClient)
            val staleCookieWithCred =
                "yyuid=1486578378; udb_biztoken=stale_biz; udb_cred=valid_long_cred; sdid=s99; udb_n=%E8%80%81%E7%94%A8%E6%88%B7"

            // 1) isChanged == true -> immediately Expired without attempting credLogin
            isChangedResponse = true
            val changedRes = extractor.inspectAndRenewSession(staleCookieWithCred, allowRenewal = true)
            assertTrue(changedRes is PlatformSessionCheckResult.Expired)
            changedRes as PlatformSessionCheckResult.Expired
            assertEquals("虎牙账号密码已变更或已在其他设备下线", changedRes.reason)
            assertEquals("改密用户", changedRes.previousAccountName)
            assertEquals("1486578378", changedRes.previousAccountId)
            assertEquals(0, credLoginCalls.get())

            // 2) isLogined == false + valid udb_cred -> credLogin succeeds + checkLogin re-verifies -> Valid!
            isChangedResponse = false
            credReturnCode = 0
            checkLoginCalls.set(0)
            val resurrected = extractor.inspectAndRenewSession(staleCookieWithCred, allowRenewal = true)
            assertTrue("Expected silent credLogin resurrection, got $resurrected", resurrected is PlatformSessionCheckResult.Valid)
            resurrected as PlatformSessionCheckResult.Valid
            assertEquals(1, credLoginCalls.get())
            assertEquals(2, checkLoginCalls.get()) // initial checkLogin + post-credLogin recheck
            assertTrue(resurrected.autoRenewed)
            assertEquals("resurrected_name", resurrected.accountName) // userNick blank -> fell back to userName
            assertEquals("1486578378", resurrected.accountId)
            val resurrectedCookie = resurrected.updatedCookie.orEmpty()
            assertTrue(resurrectedCookie.contains("udb_biztoken=resurrected_biz_tok"))
            assertTrue(resurrectedCookie.contains("udb_cred=valid_long_cred"))

            // 3) credLogin returnCode = 40002 -> Expired("虎牙登录凭证已过期，请重新登录")
            credReturnCode = 40002
            val failedCred = extractor.inspectAndRenewSession(staleCookieWithCred, allowRenewal = true)
            assertTrue(failedCred is PlatformSessionCheckResult.Expired)
            failedCred as PlatformSessionCheckResult.Expired
            assertEquals("虎牙登录凭证已过期，请重新登录", failedCred.reason)
            assertEquals("老用户", failedCred.previousAccountName)
            assertEquals("1486578378", failedCred.previousAccountId)

            // 4) Cookie without udb_cred when isLogined == false -> Expired without calling credLogin
            credLoginCalls.set(0)
            val noCredRes = extractor.inspectAndRenewSession(
                "yyuid=1486578378; udb_biztoken=stale_biz; udb_n=%E6%97%A0Cred",
                allowRenewal = true
            )
            assertTrue(noCredRes is PlatformSessionCheckResult.Expired)
            assertEquals(0, credLoginCalls.get())
        }

    @Test
    fun transientErrorsNeverFalseExpire_andExpiredHealthBypassesAuthenticatedWup() = runBlocking {
        // 1) Timeout, HTTP 503, and HTML WAF error pages must return TransientError
        var failureMode = "timeout"
        val flakyClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                when (failureMode) {
                    "timeout" -> throw SocketTimeoutException("Read timed out")
                    "http503" -> jsonResponse(req, """{"error":"unavailable"}""", code = 503)
                    else -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("<html><body>502 Bad Gateway</body></html>".toResponseBody("text/html".toMediaType()))
                        .build()
                }
            }
            .build()

        val flakyExtractor = HuyaExtractor(httpClient = flakyClient)
        val validFormatCookie = "yyuid=1486578378; udb_biztoken=tok_2026"
        for (mode in listOf("timeout", "http503", "html")) {
            failureMode = mode
            val res = flakyExtractor.inspectAndRenewSession(validFormatCookie)
            assertTrue("Mode $mode must return TransientError, got $res", res is PlatformSessionCheckResult.TransientError)
        }

        // 2) Fast bypass when authStore reports EXPIRED health: skips dead cookie on both profileRoom and WUP
        val deadCookie = "yyuid=1486578378; udb_biztoken=known_dead_token"
        val expiredStore = RecordingAuthStore(
            initialCookie = deadCookie,
            initialStatus = PlatformAuthStatus.EXPIRED
        )
        val observedWupUids = Collections.synchronizedList(ArrayList<Long>())
        val observedCookies = Collections.synchronizedList(ArrayList<String>())

        val profileJson = """
            {
              "status": 200,
              "data": {
                "liveStatus": "ON",
                "realLiveStatus": "ON",
                "profileInfo": {"uid": 1867489698, "nick": "快速旁路主播", "profileRoom": 91001},
                "liveData": {"profileRoom": 91001, "introduction": "旁路测试"},
                "stream": {
                  "baseSteamInfoList": [
                    {"sCdnType": "TX", "sFlvUrl": "http://tx.flv.huya.com/src", "sStreamName": "s91001", "sFlvAntiCode": "wsTime=1&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D"}
                  ]
                }
              }
            }
        """.trimIndent()

        val bypassClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                req.header("Cookie")?.let(observedCookies::add)
                when (req.url.host) {
                    "mp.huya.com" -> jsonResponse(req, profileJson)
                    "wup.huya.com" -> {
                        val buf = Buffer()
                        req.body!!.writeTo(buf)
                        val tup = HuyaTarsCodec.decodeTupPacket(buf.readByteArray())
                        val uid = HuyaTarsCodec.Reader(tup.attributes["tReq"]!!).readStruct(0) { r ->
                            r.readStruct(3) { u -> u.readLong(0) }
                        } ?: -1L
                        observedWupUids.add(uid)

                        val sampleToken =
                            "wsSecret=w&wsTime=6b1fae50&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D&ctype=huya_pc_exe&fs=gctex"
                        val tRsp = HuyaTarsCodec.buildStructPayload(0) { w ->
                            w.writeString(0, sampleToken)
                            w.writeInt(1, 7200)
                        }
                        val respBytes = HuyaTarsCodec.encodeTup3Request(
                            servantName = "liveui",
                            funcName = "getCdnTokenInfoEx",
                            attributes = mapOf("tRsp" to tRsp),
                            requestId = tup.requestId,
                            status = mapOf("STATUS_RESULT_CODE" to "0")
                        )
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(respBytes.toResponseBody("application/octet-stream".toMediaType()))
                            .build()
                    }
                    else -> throw AssertionError("Unexpected host: ${req.url}")
                }
            }
            .build()

        val bypassExtractor = HuyaExtractor(authStore = expiredStore, httpClient = bypassClient)
        val stream = bypassExtractor.resolvePlayableStream("91001").getOrThrow()
        assertTrue(stream.url.contains("/s91001.flv?"))
        assertEquals("Known-expired health must go straight to anonymous WUP (lUid=0)", listOf(0L), observedWupUids)
        assertTrue("Known-expired cookie must never be attached to outbound requests", observedCookies.isEmpty())
        assertTrue("Already-expired health must not spam duplicate anomaly events", expiredStore.anomalies.isEmpty())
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
