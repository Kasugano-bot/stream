package io.github.kasuganobot.stream.platform.huya

import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.platform.LivePlatformExtractor
import io.github.kasuganobot.stream.core.platform.PlatformAuthStore
import io.github.kasuganobot.stream.core.platform.QrLoginCapable
import io.github.kasuganobot.stream.core.platform.QrPollStatus
import io.github.kasuganobot.stream.ui.screens.QrCodeGenerator
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class HuyaQrLoginUnitTest {

    private class FakeAuthStore(initialHuyaCookie: String = "") : PlatformAuthStore {
        private val state = MutableStateFlow(
            if (initialHuyaCookie.isNotEmpty()) mapOf(Platform.HUYA to initialHuyaCookie) else emptyMap()
        )
        override val cookiesFlow: StateFlow<Map<Platform, String>> = state

        override fun getCookie(platform: Platform): String = state.value[platform].orEmpty()

        override suspend fun setCookie(platform: Platform, cookie: String) {
            state.value = state.value + (platform to cookie)
        }

        override suspend fun clearCookie(platform: Platform) {
            state.value = state.value - platform
        }
    }

    private val samplePngBytes = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
        0x00, 0x00, 0x00, 0x80.toByte(), 0x00, 0x00, 0x00, 0x80.toByte(),
        0x08, 0x02, 0x00, 0x00, 0x00, 0x4C, 0x5C, 0xF6.toByte(), 0x9C.toByte()
    )

    @Test
    fun qrLoginClient_generatesBase64PngSession_andPollsStages0_1_2WithStringDomainUrlsAndCookieHarvesting() =
        runBlocking {
            val pollCallIndex = AtomicInteger(0)
            val visitedUrls = Collections.synchronizedList(ArrayList<String>())
            val authStore = FakeAuthStore()

            val mockClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    val urlStr = req.url.toString()
                    visitedUrls.add(urlStr)

                    // Assert Desktop Chrome UA across all UDB & domain seed requests
                    assertEquals(NetworkClientFactory.DESKTOP_CHROME_UA, req.header("User-Agent"))

                    when {
                        req.url.encodedPath == "/qrLgn/getQrId" -> {
                            assertEquals("POST", req.method)
                            assertEquals("https://www.huya.com", req.header("Origin"))
                            assertEquals("https://www.huya.com/", req.header("Referer"))
                            assertTrue(
                                req.header("Content-Type").orEmpty().contains("application/json", ignoreCase = true)
                            )

                            val bodyBuf = Buffer()
                            req.body!!.writeTo(bodyBuf)
                            val reqJson = Json.parseToJsonElement(bodyBuf.readUtf8()).jsonObject
                            assertEquals("70001", HuyaTarsCodec.parseFlexString(reqJson["uri"]))
                            assertEquals("2.6", HuyaTarsCodec.parseFlexString(reqJson["version"]))
                            assertEquals("5002", HuyaTarsCodec.parseFlexString(reqJson["appId"]))
                            assertEquals("2052", HuyaTarsCodec.parseFlexString(reqJson["lcid"]))
                            assertEquals("3", HuyaTarsCodec.parseFlexString(reqJson["byPass"]))
                            assertTrue(HuyaTarsCodec.parseFlexString(reqJson["context"]).startsWith("WB-"))
                            assertTrue(HuyaTarsCodec.parseFlexString(reqJson["context"]).endsWith("--"))
                            val dataObj = reqJson["data"]!!.jsonObject
                            assertEquals("https://www.huya.com/", HuyaTarsCodec.parseFlexString(dataObj["page"]))

                            jsonResponse(
                                req,
                                """{"uri":"70002","returnCode":0,"data":{"qrId":"qr_id_alpha+2026"}}""",
                                setCookies = listOf(
                                    "udb_guiddata=guid_abc123; Domain=.huya.com; Path=/",
                                    "sdid=csid_998877; Domain=.huya.com; Path=/"
                                )
                            )
                        }

                        req.url.encodedPath == "/qrLgn/getQrImg" -> {
                            assertEquals("GET", req.method)
                            assertEquals("qr_id_alpha+2026", req.url.queryParameter("k"))
                            assertEquals("5002", req.url.queryParameter("appId"))
                            val sentCookie = req.header("Cookie").orEmpty()
                            assertTrue(sentCookie.contains("udb_guiddata=guid_abc123"))
                            assertTrue(sentCookie.contains("sdid=csid_998877"))

                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .addHeader("Set-Cookie", "udb_deviceid=w_1797238000123456; Domain=.huya.com; Path=/")
                                .addHeader("Set-Cookie", "temp_cookie=to_be_deleted; Path=/")
                                .body(samplePngBytes.toResponseBody("image/png".toMediaType()))
                                .build()
                        }

                        req.url.encodedPath == "/qrLgn/tryQrLogin" -> {
                            assertEquals("POST", req.method)
                            val bodyBuf = Buffer()
                            req.body!!.writeTo(bodyBuf)
                            val reqJson = Json.parseToJsonElement(bodyBuf.readUtf8()).jsonObject
                            assertEquals("70003", HuyaTarsCodec.parseFlexString(reqJson["uri"]))
                            assertEquals("csid_998877", HuyaTarsCodec.parseFlexString(reqJson["sdid"]))
                            val dataObj = reqJson["data"]!!.jsonObject
                            assertEquals("qr_id_alpha+2026", HuyaTarsCodec.parseFlexString(dataObj["qrId"]))
                            assertEquals("1", HuyaTarsCodec.parseFlexString(dataObj["remember"]))

                            when (pollCallIndex.getAndIncrement()) {
                                0 -> jsonResponse(req, """{"returnCode":0,"data":{"stage":0}}""")
                                1 -> jsonResponse(req, """{"returnCode":0,"data":{"stage":4}}""")
                                2 -> jsonResponse(req, """{"returnCode":0,"data":{"stage":1}}""")
                                else -> jsonResponse(
                                    req,
                                    """
                                    {
                                      "returnCode": 0,
                                      "data": {
                                        "stage": 2,
                                        "domainUrlList": [
                                          "https://www.huya.com/udb_web/seed?ticket=t1",
                                          "https://udb.yy.com/web/seed?ticket=t2",
                                          "https://evil.example/steal?cookie=1",
                                          "http://www.huya.com/insecure"
                                        ]
                                      }
                                    }
                                    """.trimIndent(),
                                    setCookies = listOf(
                                        "udb_cred=long_lived_cred_token; Domain=.huya.com; Path=/; HttpOnly",
                                        "temp_cookie=; Max-Age=0; Path=/"
                                    )
                                )
                            }
                        }

                        req.url.host == "www.huya.com" && req.url.encodedPath == "/udb_web/seed" -> {
                            assertTrue(req.header("Cookie").orEmpty().contains("udb_cred=long_lived_cred_token"))
                            jsonResponse(
                                req,
                                "cb({})",
                                setCookies = listOf(
                                    "yyuid=1486578378; Domain=.huya.com; Path=/",
                                    "udb_uid=1199573670219; Domain=.huya.com; Path=/",
                                    "udb_biztoken=biz_token_huya_2026; Domain=.huya.com; Path=/; Secure",
                                    "udb_n=%E6%B5%81%E5%85%89%E8%99%8E%E7%89%99; Domain=.huya.com; Path=/"
                                )
                            )
                        }

                        req.url.host == "udb.yy.com" && req.url.encodedPath == "/web/seed" -> {
                            jsonResponse(
                                req,
                                "ok",
                                setCookies = listOf(
                                    "udb_l=yy_cross_domain_l_tok; Domain=.yy.com; Path=/",
                                    "udb_c=yy_cross_domain_c_tok; Domain=.yy.com; Path=/"
                                )
                            )
                        }

                        else -> throw AssertionError("Unexpected HTTP request to untrusted or unknown URL: $urlStr")
                    }
                })
                .build()

            val qrClient = HuyaQrLoginClient(httpClient = mockClient, authStore = authStore)
            val session = qrClient.createQrLoginSession().getOrThrow()

            assertEquals(Platform.HUYA, session.platform)
            assertTrue(session.pollKey.length == 32)
            assertTrue(session.qrContentUrl.startsWith("data:image/png;base64,"))
            assertFalse("Base64 PNG URI must be single-line NO_WRAP", session.qrContentUrl.contains("\n"))
            assertArrayEquals(samplePngBytes, QrCodeGenerator.decodeBase64PngDataUri(session.qrContentUrl))

            // Stage 0 & 4 -> WaitingScan
            assertEquals(QrPollStatus.WaitingScan, qrClient.pollQrLoginSession(session).getOrThrow())
            assertEquals(QrPollStatus.WaitingScan, qrClient.pollQrLoginSession(session).getOrThrow())

            // Stage 1 -> ScannedWaitingConfirm
            assertEquals(QrPollStatus.ScannedWaitingConfirm, qrClient.pollQrLoginSession(session).getOrThrow())

            // Stage 2 -> Visits trusted huya.com + yy.com URLs, skips evil.example & http://, harvests cookies
            val confirmed = qrClient.pollQrLoginSession(session).getOrThrow()
            assertTrue("Expected QrPollStatus.Success, got $confirmed", confirmed is QrPollStatus.Success)
            val success = confirmed as QrPollStatus.Success

            assertEquals("流光虎牙", success.userSummary)
            assertTrue(success.cookie.contains("yyuid=1486578378"))
            assertTrue(success.cookie.contains("udb_uid=1199573670219"))
            assertTrue(success.cookie.contains("udb_biztoken=biz_token_huya_2026"))
            assertTrue(success.cookie.contains("udb_cred=long_lived_cred_token"))
            assertTrue(success.cookie.contains("udb_l=yy_cross_domain_l_tok"))
            assertTrue(success.cookie.contains("udb_c=yy_cross_domain_c_tok"))
            assertFalse("Max-Age=0 deleted cookie must be evicted", success.cookie.contains("temp_cookie"))

            // AuthStore persisted automatically
            assertEquals(success.cookie, authStore.getCookie(Platform.HUYA))

            // Untrusted hosts were strictly skipped
            assertFalse(visitedUrls.any { it.contains("evil.example") })
            assertFalse(visitedUrls.any { it.startsWith("http://") })
            assertEquals(0, qrClient.activeSessionCountForTest())
        }

    @Test
    fun qrLoginClient_handlesObjectDomainUrlList_stage5Expiry_nonZeroReturnCode_and15MinEviction() = runBlocking {
        val nowClock = AtomicLong(1_797_238_000_000L)
        var pollResponseJson = """{"returnCode":0,"data":{"stage":5}}"""

        val mockClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                when {
                    req.url.encodedPath == "/qrLgn/getQrId" -> jsonResponse(
                        req,
                        """{"returnCode":0,"data":{"qrId":"qr_obj_2026"}}"""
                    )
                    req.url.encodedPath == "/qrLgn/getQrImg" -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(samplePngBytes.toResponseBody("image/png".toMediaType()))
                        .build()
                    req.url.encodedPath == "/qrLgn/tryQrLogin" -> jsonResponse(req, pollResponseJson)
                    req.url.host == "lgn.huya.com" -> jsonResponse(
                        req,
                        "ok",
                        setCookies = listOf("udb_uid=88001122; Path=/", "udb_n=ObjFormatUser; Path=/")
                    )
                    req.url.host == "l.yy.com" -> jsonResponse(
                        req,
                        "ok",
                        setCookies = listOf("udb_biztoken=obj_biz_tok; Path=/")
                    )
                    else -> throw AssertionError("Unexpected URL: ${req.url}")
                }
            })
            .build()

        val authStore = FakeAuthStore()
        val client = HuyaQrLoginClient(
            httpClient = mockClient,
            authStore = authStore,
            clockMs = { nowClock.get() }
        )

        // 1) Object-format domainUrlList on stage 3
        val s1 = client.createQrLoginSession().getOrThrow()
        pollResponseJson = """
            {
              "returnCode": 0,
              "data": {
                "stage": 3,
                "domainUrlList": [
                  {"domain": "huya.com", "url": "https://lgn.huya.com/setCookie?a=1"},
                  {"callbackUrl": "https://l.yy.com/setCookie?b=2"},
                  {"url": "https://attacker.invalid/steal"}
                ]
              }
            }
        """.trimIndent()
        val res1 = client.pollQrLoginSession(s1).getOrThrow() as QrPollStatus.Success
        assertEquals("ObjFormatUser", res1.userSummary)
        assertTrue(res1.cookie.contains("udb_uid=88001122"))
        assertTrue(res1.cookie.contains("udb_biztoken=obj_biz_tok"))

        // 2) Stage 5 -> Expired("虎牙二维码已过期，请点击刷新")
        val s2 = client.createQrLoginSession().getOrThrow()
        pollResponseJson = """{"returnCode":0,"data":{"stage":5}}"""
        val res2 = client.pollQrLoginSession(s2).getOrThrow()
        assertEquals(QrPollStatus.Expired("虎牙二维码已过期，请点击刷新"), res2)

        // 3) Non-zero returnCode -> Expired("虎牙二维码已过期，请点击刷新")
        val s3 = client.createQrLoginSession().getOrThrow()
        pollResponseJson = """{"returnCode":10012,"description":"qr expired"}"""
        val res3 = client.pollQrLoginSession(s3).getOrThrow()
        assertEquals(QrPollStatus.Expired("虎牙二维码已过期，请点击刷新"), res3)

        // 4) Stale session eviction after > 15 minutes
        val s4 = client.createQrLoginSession().getOrThrow()
        assertEquals(1, client.activeSessionCountForTest())
        nowClock.addAndGet(16 * 60 * 1000L) // +16 min > 15 min TTL
        pollResponseJson = """{"returnCode":0,"data":{"stage":0}}"""
        val res4 = client.pollQrLoginSession(s4).getOrThrow()
        assertEquals(QrPollStatus.Expired("虎牙二维码已过期，请点击刷新"), res4)
        assertEquals(0, client.activeSessionCountForTest())

        // 5) Non-PNG bytes from getQrImg must fail createQrLoginSession cleanly
        val badImgClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                when (req.url.encodedPath) {
                    "/qrLgn/getQrId" -> jsonResponse(req, """{"returnCode":0,"data":{"qrId":"qr_bad_png"}}""")
                    "/qrLgn/getQrImg" -> jsonResponse(req, "<html>not a png</html>")
                    else -> throw AssertionError("Unexpected URL: ${req.url}")
                }
            })
            .build()
        val badRes = HuyaQrLoginClient(httpClient = badImgClient).createQrLoginSession()
        assertTrue("Non-PNG getQrImg payload must fail", badRes.isFailure)
    }

    @Test
    fun huyaExtractor_isQrLoginCapable_attachesCookieOnProfileRoom_andPassesUidAndCookieIntoWupHuyaUserId() =
        runBlocking {
            val loggedInCookie =
                "yyuid=1486578378; udb_uid=1199573670219; udb_biztoken=auth_tok_2026; guid=0123456789abcdef0123456789abcdef"
            val authStore = FakeAuthStore(initialHuyaCookie = loggedInCookie)

            var capturedProfileCookie: String? = null
            var capturedMobileHtmlCookie: String? = null
            var capturedWupCookieHeader: String? = null
            var capturedWupPacket: ByteArray? = null

            val sampleProfileJson = """
                {
                  "status": 200,
                  "data": {
                    "liveStatus": "ON",
                    "realLiveStatus": "ON",
                    "chTopId": 2367547387,
                    "subChId": 2367547387,
                    "profileInfo": {"nick": "姿态", "yyid": 1486578378},
                    "liveData": {
                      "profileRoom": 333003,
                      "introduction": "测试原画登录态",
                      "bitRateInfo": "[{\"sDisplayName\":\"蓝光20M\",\"iBitRate\":0,\"iCodecType\":0}]"
                    },
                    "stream": {
                      "baseSteamInfoList": [
                        {
                          "sCdnType": "TX",
                          "sFlvUrl": "http://tx.flv.huya.com/src",
                          "sStreamName": "s_auth_test",
                          "lChannelId": 2367547387,
                          "sFlvAntiCode": "wsTime=6b1fae50&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D&fs=bgct"
                        }
                      ]
                    }
                  }
                }
            """.trimIndent()

            val mockClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    when (req.url.host) {
                        "mp.huya.com" -> {
                            capturedProfileCookie = req.header("Cookie")
                            val requestedNumericId = req.url.queryParameter("roomid") ?: "333003"
                            jsonResponse(req, sampleProfileJson.replace("333003", requestedNumericId))
                        }
                        "m.huya.com" -> {
                            capturedMobileHtmlCookie = req.header("Cookie")
                            val html = """
                                <html><script>
                                window.HNF_GLOBAL_INIT = {
                                  "roomInfo": {
                                    "eLiveStatus": 2,
                                    "tProfileInfo": {"sNick": "LPL官方"},
                                    "tLiveInfo": {
                                      "lProfileRoom": 660000,
                                      "lYyid": 1486578378,
                                      "sIntroduction": "LPL 直播",
                                      "tLiveStreamInfo": {"vStreamInfo": {"value": []}, "vBitRateInfo": {"value": []}}
                                    }
                                  }
                                };
                                </script></html>
                            """.trimIndent()
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(html.toResponseBody("text/html;charset=UTF-8".toMediaType()))
                                .build()
                        }
                        "wup.huya.com" -> {
                            capturedWupCookieHeader = req.header("Cookie")
                            val buf = Buffer()
                            req.body!!.writeTo(buf)
                            capturedWupPacket = buf.readByteArray()

                            val sampleToken =
                                "wsSecret=x&wsTime=6b1fae50&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D&ctype=huya_pc_exe&fs=gctex"
                            val tRspStruct = HuyaTarsCodec.buildStructPayload(0) { w ->
                                w.writeString(0, sampleToken)
                                w.writeInt(1, 7200)
                            }
                            val respBytes = HuyaTarsCodec.encodeTup3Request(
                                servantName = "liveui",
                                funcName = "getCdnTokenInfoEx",
                                attributes = mapOf("tRsp" to tRspStruct),
                                requestId = 1,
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
                })
                .build()

            val extractor = HuyaExtractor(authStore = authStore, httpClient = mockClient)
            val asBaseExtractor: LivePlatformExtractor = extractor
            assertTrue("HuyaExtractor must implement QrLoginCapable", asBaseExtractor is QrLoginCapable)

            val stream = extractor.resolvePlayableStream("333003").getOrThrow()
            assertTrue(stream.url.startsWith("https://tx.flv.huya.com/src/s_auth_test.flv?"))

            // Vanity slug resolves via m.huya.com and also forwards Cookie header
            val vanityRoom = extractor.getRoomDetail("lpl").getOrThrow()
            assertEquals("660000", vanityRoom.realRoomId)
            assertEquals(loggedInCookie, capturedMobileHtmlCookie)

            assertEquals(loggedInCookie, capturedProfileCookie)
            assertEquals(loggedInCookie, capturedWupCookieHeader)
            assertNotNull(capturedWupPacket)

            // Decode WUP TUP3 tReq -> tag 3 (HuyaUserId) and verify lUid + sGuid + sCookie
            val decodedTup = HuyaTarsCodec.decodeTupPacket(capturedWupPacket!!)
            val tReqBytes = decodedTup.attributes["tReq"]!!
            val parsedUserId = HuyaTarsCodec.Reader(tReqBytes).readStruct(0) { reqReader ->
                reqReader.readStruct(3) { userReader ->
                    val lUid = userReader.readLong(0)
                    val sGuid = userReader.readString(1)
                    val sHuyaUa = userReader.readString(3)
                    val sCookie = userReader.readString(4)
                    listOf(lUid.toString(), sGuid, sHuyaUa, sCookie)
                }
            }
            assertNotNull(parsedUserId)
            assertEquals("1486578378", parsedUserId!![0])
            assertEquals("0123456789abcdef0123456789abcdef", parsedUserId[1])
            assertEquals(HuyaAntiCodeSigner.WUP_HUYA_UA, parsedUserId[2])
            assertEquals(loggedInCookie, parsedUserId[3])

            // Also verify >32-bit udb_uid (e.g. 1199573670219L) when yyuid is absent
            val udbOnlyCookie = "udb_uid=1199573670219; udb_biztoken=tok64"
            val pkt64 = HuyaAntiCodeSigner.encodeGetCdnTokenInfoExRequest(
                flvUrl = "http://tx.flv.huya.com/src",
                streamName = "s64",
                cookie = udbOnlyCookie
            )
            val tReq64 = HuyaTarsCodec.decodeTupPacket(pkt64).attributes["tReq"]!!
            val uid64 = HuyaTarsCodec.Reader(tReq64).readStruct(0) { r ->
                r.readStruct(3) { u -> u.readLong(0) }
            }
            assertEquals(1_199_573_670_219L, uid64)
        }

    private fun jsonResponse(
        request: okhttp3.Request,
        body: String,
        code: Int = 200,
        setCookies: List<String> = emptyList()
    ): Response {
        val builder = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("OK")
            .body(body.toResponseBody("application/json;charset=UTF-8".toMediaType()))
        for (ck in setCookies) {
            builder.addHeader("Set-Cookie", ck)
        }
        return builder.build()
    }
}
