package io.github.kasuganobot.stream.platform.bilibili

import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlatformAuthHealth
import io.github.kasuganobot.stream.core.model.PlatformAuthStatus
import io.github.kasuganobot.stream.core.platform.LiveStreamEmptyException
import io.github.kasuganobot.stream.core.platform.PlatformAuthAnomaly
import io.github.kasuganobot.stream.core.platform.PlatformAuthStore
import io.github.kasuganobot.stream.core.platform.PlatformSessionCheckResult
import io.github.kasuganobot.stream.core.platform.QrLoginSession
import io.github.kasuganobot.stream.core.platform.QrPollStatus
import io.github.kasuganobot.stream.core.platform.RoomUnavailableException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.spec.MGF1ParameterSpec
import java.util.Base64
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec

class BilibiliAuthAndRenewalUnitTest {

    private class RecordingAuthStore(
        initialCookie: String = "",
        initialHealth: PlatformAuthHealth? = null
    ) : PlatformAuthStore {
        private val cookiesState = MutableStateFlow(
            if (initialCookie.isEmpty()) emptyMap() else mapOf(Platform.BILIBILI to initialCookie)
        )
        private val healthState = MutableStateFlow(
            if (initialHealth == null) emptyMap() else mapOf(Platform.BILIBILI to initialHealth)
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

        fun setHealth(health: PlatformAuthHealth) {
            healthState.value = healthState.value + (health.platform to health)
        }

        override fun notifyAuthAnomaly(platform: Platform, failedCookie: String, reason: String) {
            anomalies.add(PlatformAuthAnomaly(platform = platform, failedCookie = failedCookie, reason = reason))
        }
    }

    @Test
    fun `RSA-OAEP SHA-256 MGF1 round-trips with SHA-256 MGF1 rejects SHA-1 MGF1 and encrypts with official Bilibili public key`() {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(1024)
        val keyPair = kpg.generateKeyPair()
        val pubBase64 = Base64.getEncoder().encodeToString(keyPair.public.encoded)

        val tsMs = 1_776_240_123_456L
        val correspondHex = BilibiliSigner.generateCorrespondPath(
            timestampMs = tsMs,
            publicKeyBase64 = pubBase64
        )
        assertTrue("Expected 256 lowercase hex chars, got: $correspondHex", Regex("^[0-9a-f]{256}$").matches(correspondHex))

        val cipherBytes = hexToBytes(correspondHex)

        // 1) Decrypting with JCA default MGF1-SHA1 MUST fail, proving MGF1ParameterSpec.SHA256 was explicitly used
        try {
            val sha1MgfCipher = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding")
            sha1MgfCipher.init(
                Cipher.DECRYPT_MODE,
                keyPair.private,
                OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT)
            )
            sha1MgfCipher.doFinal(cipherBytes)
            fail("Expected BadPaddingException when decrypting MGF1-SHA256 ciphertext with MGF1-SHA1")
        } catch (_: BadPaddingException) {
            // Expected
        }

        // 2) Decrypting with explicit OAEPParameterSpec(SHA-256 + MGF1ParameterSpec.SHA256) MUST recover exact plaintext
        val sha256MgfCipher = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding")
        sha256MgfCipher.init(
            Cipher.DECRYPT_MODE,
            keyPair.private,
            OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT)
        )
        val decrypted = String(sha256MgfCipher.doFinal(cipherBytes), Charsets.UTF_8)
        assertEquals("refresh_$tsMs", decrypted)

        // 3) Official Bilibili 1024-bit public key produces valid 256-char randomized lowercase hex OAEP output
        val officialPath1 = BilibiliSigner.generateCorrespondPath(tsMs)
        val officialPath2 = BilibiliSigner.generateCorrespondPath(tsMs)
        assertTrue(Regex("^[0-9a-f]{256}$").matches(officialPath1))
        assertTrue(Regex("^[0-9a-f]{256}$").matches(officialPath2))
        assertNotEquals("OAEP random seed must produce non-deterministic ciphertexts", officialPath1, officialPath2)

        // 4) Verify HTML refreshCsrf extraction from correspond/1 page
        val correspondHtml = """
            <!DOCTYPE html>
            <html lang="zh-Hans">
            <body><div id="1-name">b0cc8411ded2f9db2cff2edb3123abcd</div></body>
            </html>
        """.trimIndent()
        assertEquals("b0cc8411ded2f9db2cff2edb3123abcd", BilibiliSigner.extractRefreshCsrfFromHtml(correspondHtml))
    }

    @Test
    fun `parseSessdataExpiryEpochSec handles URL-encoded plain and out-of-range SESSDATA values`() {
        assertEquals(
            1_781_234_567L,
            BilibiliCookieHelper.parseSessdataExpiryEpochSec(
                "buvid3=B3; SESSDATA=6f4e2a1b%2C1781234567%2C9a8b7%2A31CjABCD; bili_jct=csrf1"
            )
        )
        assertEquals(
            1_893_456_000L,
            BilibiliCookieHelper.parseSessdataExpiryEpochSec(
                "SESSDATA=6f4e2a1b,1893456000,9a8b7*31"
            )
        )
        assertEquals(
            1_781_234_567L,
            BilibiliCookieHelper.parseSessdataExpiryEpochSec(
                "SESSDATA=6f4e2a1b%252C1781234567%252C9a8b7"
            )
        )
        assertNull(BilibiliCookieHelper.parseSessdataExpiryEpochSec("buvid3=only_guest"))
        assertNull(BilibiliCookieHelper.parseSessdataExpiryEpochSec("SESSDATA=opaque_token_without_commas"))
        assertNull(BilibiliCookieHelper.parseSessdataExpiryEpochSec("SESSDATA=hex%2C1500000000%2Crand"))
        assertNull(BilibiliCookieHelper.parseSessdataExpiryEpochSec("SESSDATA=hex%2C4200000000%2Crand"))
    }

    @Test
    fun `outbound cookie builders strictly strip ac_time_value and bili_ticket_expires while QR login persists refresh_token`() =
        runBlocking {
            val persisted = "SESSDATA=6f4e%2C1800000000%2C12; bili_jct=csrf_ok; DedeUserID=349311; " +
                "buvid3=B3-1; buvid4=B4-1; bili_ticket=jwt_ticket_val; bili_ticket_expires=1800100000; " +
                "ac_time_value=secret_refresh_token_xyz"

            val sanitized = BilibiliCookieHelper.sanitizeOutboundCookieHeader(persisted)
            assertTrue(sanitized.contains("SESSDATA=6f4e%2C1800000000%2C12"))
            assertTrue(sanitized.contains("bili_ticket=jwt_ticket_val"))
            assertFalse("ac_time_value MUST NEVER leak in outbound Cookie", sanitized.contains("ac_time_value"))
            assertFalse("secret_refresh_token_xyz MUST NEVER leak in outbound Cookie", sanitized.contains("secret_refresh_token_xyz"))
            assertFalse("bili_ticket_expires MUST NEVER leak in outbound Cookie", sanitized.contains("bili_ticket_expires"))

            val merged = BilibiliCookieHelper.mergeCookieHeader(
                authCookie = persisted,
                buvid3 = "FALLBACK-B3",
                buvid4 = "FALLBACK-B4"
            )
            assertFalse(merged.contains("ac_time_value"))
            assertFalse(merged.contains("bili_ticket_expires"))
            assertTrue(merged.contains("bili_ticket=jwt_ticket_val"))

            // Verify pollQrLoginSession saves ac_time_value to store, while outbound /nav request strips it
            val store = RecordingAuthStore(initialCookie = "buvid3=B3-QR; buvid4=B4-QR")
            var capturedNavCookieHeader: String? = null
            val mockClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val path = req.url.encodedPath
                    val json = when {
                        path.endsWith("/qrcode/poll") -> {
                            return@addInterceptor Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .addHeader("Set-Cookie", "SESSDATA=qr_sess%2C1850000000%2Cab; Path=/; Domain=.bilibili.com; HttpOnly")
                                .addHeader("Set-Cookie", "bili_jct=qr_csrf_99; Path=/; Domain=.bilibili.com")
                                .addHeader("Set-Cookie", "DedeUserID=1234567; Path=/; Domain=.bilibili.com")
                                .body(
                                    """
                                    {
                                      "code": 0,
                                      "data": {
                                        "code": 0,
                                        "refresh_token": "qr_refresh_tok_secret_888",
                                        "url": "https://passport.biligame.com/x/passport-login/web/crossDomain?DedeUserID=1234567"
                                      }
                                    }
                                    """.trimIndent().toResponseBody("application/json".toMediaType())
                                )
                                .build()
                        }
                        path.endsWith("/x/web-interface/nav") -> {
                            capturedNavCookieHeader = req.header("Cookie").orEmpty()
                            """{"code":0,"data":{"isLogin":true,"uname":"扫码用户"}}"""
                        }
                        else -> error("Unexpected path: $path")
                    }
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(json.toResponseBody("application/json".toMediaType()))
                        .build()
                }
                .build()

            val extractor = BilibiliExtractor(authStore = store, httpClient = mockClient)
            val status = extractor.pollQrLoginSession(
                QrLoginSession(Platform.BILIBILI, "https://passport.bilibili.com/qr", "poll_k1")
            ).getOrThrow()

            assertTrue(status is QrPollStatus.Success)
            val savedCookie = store.getCookie(Platform.BILIBILI)
            assertEquals("qr_refresh_tok_secret_888", BilibiliCookieHelper.extractCookieValue(savedCookie, "ac_time_value"))
            assertEquals("B3-QR", BilibiliCookieHelper.extractCookieValue(savedCookie, "buvid3"))
            assertEquals("B4-QR", BilibiliCookieHelper.extractCookieValue(savedCookie, "buvid4"))

            val navCookie = capturedNavCookieHeader
            assertNotNull(navCookie)
            assertTrue(navCookie.orEmpty().contains("SESSDATA=qr_sess%2C1850000000%2Cab"))
            assertFalse("Outbound /nav request must strip ac_time_value", navCookie.orEmpty().contains("ac_time_value"))

            val effectiveOutbound = extractor.getEffectiveCookieHeader()
            assertFalse(effectiveOutbound.contains("ac_time_value"))
        }

    @Test
    fun `GenWebTicket HMAC-SHA256 vector and enrichSavedCookie normalize refresh_token backfill buvid and issue bili_ticket`() =
        runBlocking {
            val fixedNowMs = 1_750_000_000_000L
            val fixedTsSec = fixedNowMs / 1000L

            // Verify HMAC-SHA256 signature against independent JCA calculation
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec("XgwSnGZ1p".toByteArray(Charsets.UTF_8), "HmacSHA256"))
            val expectedHex = mac.doFinal("ts$fixedTsSec".toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            assertEquals(expectedHex, BilibiliSigner.computeBiliTicketHexSign(fixedTsSec))

            val store = RecordingAuthStore()
            val mockClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val path = req.url.encodedPath
                    val outboundCookie = req.header("Cookie").orEmpty()
                    assertFalse("Outbound Cookie leaked ac_time_value on $path", outboundCookie.contains("ac_time_value"))
                    assertFalse("Outbound Cookie leaked bili_ticket_expires on $path", outboundCookie.contains("bili_ticket_expires"))

                    val json = when {
                        path.endsWith("/x/frontend/finger/spi") -> {
                            """{"code":0,"data":{"b_3":"SPI-BUVID3-INFOC","b_4":"SPI-BUVID4"}}"""
                        }
                        path.endsWith("/bapis/bilibili.api.ticket.v1.Ticket/GenWebTicket") -> {
                            assertEquals("POST", req.method)
                            assertEquals(0L, req.body?.contentLength() ?: 0L)
                            assertEquals("ec02", req.url.queryParameter("key_id"))
                            assertEquals(expectedHex, req.url.queryParameter("hexsign"))
                            assertEquals(fixedTsSec.toString(), req.url.queryParameter("context[ts]"))
                            assertTrue(req.url.encodedQuery.orEmpty().contains("context%5Bts%5D=$fixedTsSec"))
                            assertEquals("csrf_manual_1", req.url.queryParameter("csrf"))
                            assertEquals("https://www.bilibili.com/", req.header("Referer"))
                            """
                            {
                              "code": 0,
                              "data": {
                                "ticket": "eyJhbGciOiJIUzI1NiJ9.ticket_payload.sig",
                                "created_at": $fixedTsSec,
                                "ttl": 259200
                              }
                            }
                            """.trimIndent()
                        }
                        else -> error("Unexpected path: $path")
                    }
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(json.toResponseBody("application/json".toMediaType()))
                        .build()
                }
                .build()

            val extractor = BilibiliExtractor(
                authStore = store,
                httpClient = mockClient,
                clockMs = { fixedNowMs }
            )

            val pastedInput = """
                Cookie: SESSDATA=abcd%2C1800000000%2Cef01; bili_jct=csrf_manual_1; DedeUserID=998877
                {"refresh_token":"manual_json_rt_555"}
            """.trimIndent()

            val enriched = extractor.enrichSavedCookie(pastedInput)
            val map = BilibiliCookieHelper.parseCookieMap(enriched)
            assertEquals("abcd%2C1800000000%2Cef01", map["SESSDATA"])
            assertEquals("csrf_manual_1", map["bili_jct"])
            assertEquals("manual_json_rt_555", map["ac_time_value"])
            assertEquals("SPI-BUVID3-INFOC", map["buvid3"])
            assertEquals("SPI-BUVID4", map["buvid4"])
            assertEquals("eyJhbGciOiJIUzI1NiJ9.ticket_payload.sig", map["bili_ticket"])
            assertEquals((fixedTsSec + 259_200L).toString(), map["bili_ticket_expires"])
        }

    @Test
    fun `inspectAndRenewSession distinguishes NotLoggedIn InvalidFormat authoritative -101 Expired and HTTP 502 TransientError`() =
        runBlocking {
            val nowSec = 1_760_000_000L
            val nowMs = nowSec * 1000L
            val store = RecordingAuthStore()

            var navMode = "minus_101"
            val mockClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    assertFalse(req.header("Cookie").orEmpty().contains("ac_time_value"))
                    when (navMode) {
                        "minus_101" -> Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body("""{"code":-101,"message":"账号未登录","data":{"isLogin":false}}""".toResponseBody("application/json".toMediaType()))
                            .build()
                        "http_502" -> Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(502)
                            .message("Bad Gateway")
                            .body("<html>502 Bad Gateway</html>".toResponseBody("text/html".toMediaType()))
                            .build()
                        "non_json_200" -> Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body("<html>WAF Challenge Page</html>".toResponseBody("text/html".toMediaType()))
                            .build()
                        else -> error("Unknown mode: $navMode")
                    }
                }
                .build()

            val extractor = BilibiliExtractor(authStore = store, httpClient = mockClient, clockMs = { nowMs })

            // 1) Blank -> NotLoggedIn
            assertEquals(PlatformSessionCheckResult.NotLoggedIn, extractor.inspectAndRenewSession("   "))

            // 2) Missing SESSDATA -> InvalidFormat
            val invalidRes = extractor.inspectAndRenewSession("buvid3=B3-ONLY; bili_jct=csrf1")
            assertTrue(invalidRes is PlatformSessionCheckResult.InvalidFormat)

            // 3) Authoritative -101 -> Expired
            navMode = "minus_101"
            val futureSess = "SESSDATA=dead%2C${nowSec + 86400L}%2C11; bili_jct=c1; DedeUserID=10086; ac_time_value=rt1"
            val minus101Res = extractor.inspectAndRenewSession(futureSess)
            assertTrue(minus101Res is PlatformSessionCheckResult.Expired)
            assertTrue((minus101Res as PlatformSessionCheckResult.Expired).reason.contains("-101"))
            assertEquals("10086", minus101Res.previousAccountId)

            // 4) HTTP 502 with future SESSDATA -> TransientError (NEVER misclassified as Expired!)
            navMode = "http_502"
            val transient502 = extractor.inspectAndRenewSession(futureSess)
            assertTrue("HTTP 502 must return TransientError, got: $transient502", transient502 is PlatformSessionCheckResult.TransientError)

            // 5) HTTP 200 non-JSON HTML -> TransientError
            navMode = "non_json_200"
            val transientHtml = extractor.inspectAndRenewSession(futureSess)
            assertTrue(transientHtml is PlatformSessionCheckResult.TransientError)

            // 6) HTTP 502 with locally expired SESSDATA (> 60s past) + NO ac_time_value -> Expired
            navMode = "http_502"
            val locallyExpiredNoRt = "SESSDATA=old%2C${nowSec - 120L}%2C11; bili_jct=c1; DedeUserID=10086"
            val localExpRes = extractor.inspectAndRenewSession(locallyExpiredNoRt)
            assertTrue(localExpRes is PlatformSessionCheckResult.Expired)
            assertEquals("B站 SESSDATA 已超过有效期", (localExpRes as PlatformSessionCheckResult.Expired).reason)

            // 7) HTTP 502 with locally expired SESSDATA + HAS ac_time_value -> still TransientError
            val locallyExpiredWithRt = "$locallyExpiredNoRt; ac_time_value=rt_keep_alive"
            assertTrue(extractor.inspectAndRenewSession(locallyExpiredWithRt) is PlatformSessionCheckResult.TransientError)
        }

    @Test
    fun `inspectAndRenewSession executes full 5-step RSA-OAEP cookie refresh loop and separates bili_ticket-only rotation flag`() =
        runBlocking {
            val nowSec = 1_770_000_000L
            val nowMs = nowSec * 1000L
            val serverTsMs = 1_770_000_005_678L

            // Generate 1024-bit RSA keypair so mock /correspond/1/ endpoint can cryptographically decrypt correspondPath!
            val kpg = KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }
            val rsaKeyPair = kpg.generateKeyPair()
            val testPubKeyB64 = Base64.getEncoder().encodeToString(rsaKeyPair.public.encoded)

            val stepLog = Collections.synchronizedList(ArrayList<String>())
            var cookieInfoRefreshFlag = false

            val mockClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val path = req.url.encodedPath
                    val cookieHdr = req.header("Cookie").orEmpty()
                    assertFalse("ac_time_value leaked on $path: $cookieHdr", cookieHdr.contains("ac_time_value"))
                    assertFalse("bili_ticket_expires leaked on $path: $cookieHdr", cookieHdr.contains("bili_ticket_expires"))

                    when {
                        path.endsWith("/x/web-interface/nav") -> {
                            stepLog.add("nav")
                            val json = """
                                {
                                  "code": 0,
                                  "data": {
                                    "isLogin": true,
                                    "uname": "流光大会员",
                                    "mid": 349311083912,
                                    "wbi_img": {
                                      "img_url": "https://i0.hdslb.com/bfs/wbi/7cd084941338484aae1ad9425b84077c.png",
                                      "sub_url": "https://i0.hdslb.com/bfs/wbi/4932caff0ff746eab6f01bf08b70ac45.png"
                                    }
                                  }
                                }
                            """.trimIndent()
                            jsonResponse(req, json)
                        }
                        path.endsWith("/bapis/bilibili.api.ticket.v1.Ticket/GenWebTicket") -> {
                            stepLog.add("gen_ticket")
                            val json = """
                                {
                                  "code": 0,
                                  "data": {
                                    "ticket": "fresh_bili_ticket_jwt",
                                    "created_at": $nowSec,
                                    "ttl": 259200
                                  }
                                }
                            """.trimIndent()
                            jsonResponse(req, json)
                        }
                        path.endsWith("/x/passport-login/web/cookie/info") -> {
                            stepLog.add("cookie_info")
                            assertEquals("old_csrf_111", req.url.queryParameter("csrf"))
                            val json = """
                                {
                                  "code": 0,
                                  "data": {
                                    "refresh": $cookieInfoRefreshFlag,
                                    "timestamp": $serverTsMs
                                  }
                                }
                            """.trimIndent()
                            jsonResponse(req, json)
                        }
                        path.startsWith("/correspond/1/") -> {
                            stepLog.add("correspond")
                            assertNull(
                                "correspond/1 must NOT override Accept-Encoding so OkHttp transparent GZIP remains active",
                                req.header("Accept-Encoding")
                            )
                            assertTrue("correspond/1 must carry valid outbound SESSDATA", cookieHdr.contains("SESSDATA=old_sess"))
                            val hexCipher = path.removePrefix("/correspond/1/")
                            val oaepCipher = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding")
                            oaepCipher.init(
                                Cipher.DECRYPT_MODE,
                                rsaKeyPair.private,
                                OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT)
                            )
                            val decrypted = String(oaepCipher.doFinal(hexToBytes(hexCipher)), Charsets.UTF_8)
                            assertEquals("refresh_$serverTsMs", decrypted)

                            val html = """<html><body><div id="1-name">csrf_from_correspond_777</div></body></html>"""
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(html.toResponseBody("text/html".toMediaType()))
                                .build()
                        }
                        path.endsWith("/x/passport-login/web/cookie/refresh") -> {
                            stepLog.add("cookie_refresh")
                            assertEquals("POST", req.method)
                            assertTrue(cookieHdr.contains("SESSDATA=old_sess"))
                            val form = req.body as FormBody
                            val formMap = (0 until form.size).associate { form.name(it) to form.value(it) }
                            assertEquals("old_csrf_111", formMap["csrf"])
                            assertEquals("csrf_from_correspond_777", formMap["refresh_csrf"])
                            assertEquals("main_web", formMap["source"])
                            assertEquals("old_rt_secret_111", formMap["refresh_token"])

                            val newExpiry = nowSec + 180L * 86_400L
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .addHeader("Set-Cookie", "SESSDATA=new_sess%2C$newExpiry%2C99aa; Path=/; Domain=.bilibili.com; HttpOnly")
                                .addHeader("Set-Cookie", "bili_jct=new_csrf_222; Path=/; Domain=.bilibili.com")
                                .addHeader("Set-Cookie", "DedeUserID=349311083912; Path=/; Domain=.bilibili.com")
                                .addHeader("Set-Cookie", "sid=new_sid_333; Path=/; Domain=.bilibili.com")
                                .body("""{"code":0,"data":{"refresh_token":"new_rt_secret_222"}}""".toResponseBody("application/json".toMediaType()))
                                .build()
                        }
                        path.endsWith("/x/passport-login/web/confirm/refresh") -> {
                            stepLog.add("confirm_refresh")
                            assertEquals("POST", req.method)
                            // Step 5 MUST carry Step 4's NEW outbound Cookie + NEW bili_jct + OLD refresh_token!
                            assertTrue("confirm/refresh must carry NEW SESSDATA", cookieHdr.contains("SESSDATA=new_sess%2C"))
                            assertTrue("confirm/refresh must carry NEW bili_jct", cookieHdr.contains("bili_jct=new_csrf_222"))
                            val form = req.body as FormBody
                            val formMap = (0 until form.size).associate { form.name(it) to form.value(it) }
                            assertEquals("new_csrf_222", formMap["csrf"])
                            assertEquals("old_rt_secret_111", formMap["refresh_token"])
                            jsonResponse(req, """{"code":0,"message":"0"}""")
                        }
                        else -> error("Unexpected path: $path")
                    }
                }
                .build()

            val store = RecordingAuthStore()
            val extractor = BilibiliExtractor(
                authStore = store,
                httpClient = mockClient,
                clockMs = { nowMs }
            ).also {
                it.correspondPublicKeyBase64 = testPubKeyB64
            }

            // Case A: SESSDATA still has 60 days left, cookie/info refresh=false, but bili_ticket has <12h left:
            // -> rotates ONLY bili_ticket (updatedCookie != null, autoRenewed == false!)
            val farExpiry = nowSec + 60L * 86_400L
            val expiringTicketExp = nowSec + 3600L // 1h left (< 12h threshold)
            val cookieTicketOnly =
                "SESSDATA=old_sess%2C$farExpiry%2C11; bili_jct=old_csrf_111; DedeUserID=349311083912; " +
                    "buvid3=B3-KEEP; buvid4=B4-KEEP; bili_ticket=old_ticket; bili_ticket_expires=$expiringTicketExp; " +
                    "ac_time_value=old_rt_secret_111"

            val ticketOnlyRes = extractor.inspectAndRenewSession(cookieTicketOnly, allowRenewal = true)
            assertTrue(ticketOnlyRes is PlatformSessionCheckResult.Valid)
            val validTicketOnly = ticketOnlyRes as PlatformSessionCheckResult.Valid
            assertFalse("bili_ticket-only rotation must NOT set autoRenewed=true", validTicketOnly.autoRenewed)
            assertNotNull(validTicketOnly.updatedCookie)
            assertEquals(
                "fresh_bili_ticket_jwt",
                BilibiliCookieHelper.extractCookieValue(validTicketOnly.updatedCookie!!, "bili_ticket")
            )
            assertEquals(listOf("nav", "gen_ticket", "cookie_info"), stepLog.toList())

            // Case B: Proactive <15d expiry window (10 days left) triggers full 5-step renewal even when cookie/info refresh=false!
            stepLog.clear()
            cookieInfoRefreshFlag = false
            val soonExpiry = nowSec + 10L * 86_400L // 10d < 15d proactive window
            val freshTicketExp = nowSec + 200_000L // > 12h left, no ticket rotation needed
            val cookieNeedsProactiveRenewal =
                "SESSDATA=old_sess%2C$soonExpiry%2C11; bili_jct=old_csrf_111; DedeUserID=349311083912; " +
                    "buvid3=B3-KEEP; buvid4=B4-KEEP; bili_ticket=already_fresh_ticket; bili_ticket_expires=$freshTicketExp; " +
                    "ac_time_value=old_rt_secret_111"

            val renewedRes = extractor.inspectAndRenewSession(cookieNeedsProactiveRenewal, allowRenewal = true)
            assertTrue(renewedRes is PlatformSessionCheckResult.Valid)
            val validRenewed = renewedRes as PlatformSessionCheckResult.Valid
            assertTrue("5-step main SESSDATA refresh MUST set autoRenewed=true", validRenewed.autoRenewed)
            assertEquals("流光大会员", validRenewed.accountName)
            assertEquals("349311083912", validRenewed.accountId)
            assertEquals(nowSec + 180L * 86_400L, validRenewed.expiresAtEpochSec)
            assertEquals(
                listOf("nav", "cookie_info", "correspond", "cookie_refresh", "confirm_refresh"),
                stepLog.toList()
            )

            val updatedMap = BilibiliCookieHelper.parseCookieMap(validRenewed.updatedCookie!!)
            assertEquals("new_sess%2C${nowSec + 180L * 86_400L}%2C99aa", updatedMap["SESSDATA"])
            assertEquals("new_csrf_222", updatedMap["bili_jct"])
            assertEquals("new_sid_333", updatedMap["sid"])
            assertEquals("new_rt_secret_222", updatedMap["ac_time_value"])
            assertEquals("B3-KEEP", updatedMap["buvid3"])
            assertEquals("B4-KEEP", updatedMap["buvid4"])
            assertEquals("already_fresh_ticket", updatedMap["bili_ticket"])

            // Case C: Server-initiated cookie/info refresh=true even when localExpiry > 15d, vs allowRenewal=false
            stepLog.clear()
            cookieInfoRefreshFlag = true
            val readOnlyRes = extractor.inspectAndRenewSession(cookieTicketOnly, allowRenewal = false)
            assertTrue(readOnlyRes is PlatformSessionCheckResult.Valid)
            assertNull((readOnlyRes as PlatformSessionCheckResult.Valid).updatedCookie)
            assertFalse(readOnlyRes.autoRenewed)
            assertEquals("allowRenewal=false must only call /nav", listOf("nav"), stepLog.toList())

            stepLog.clear()
            val serverTriggeredCookie =
                "SESSDATA=old_sess%2C$farExpiry%2C11; bili_jct=old_csrf_111; DedeUserID=349311083912; " +
                    "buvid3=B3-KEEP; buvid4=B4-KEEP; bili_ticket=already_fresh_ticket; bili_ticket_expires=$freshTicketExp; " +
                    "ac_time_value=old_rt_secret_111"
            val serverTriggeredRes = extractor.inspectAndRenewSession(serverTriggeredCookie, allowRenewal = true)
            assertTrue((serverTriggeredRes as PlatformSessionCheckResult.Valid).autoRenewed)
            assertEquals(
                listOf("nav", "cookie_info", "correspond", "cookie_refresh", "confirm_refresh"),
                stepLog.toList()
            )
        }

    @Test
    fun `GenWebTicket transient failure never blocks Valid session inspection`() = runBlocking {
        val nowSec = 1_770_000_000L
        val store = RecordingAuthStore()
        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/x/web-interface/nav") ->
                        jsonResponse(req, """{"code":0,"data":{"isLogin":true,"uname":"正常用户","mid":42}}""")
                    path.endsWith("/GenWebTicket") ->
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(503)
                            .message("Service Unavailable")
                            .body("503".toResponseBody("text/plain".toMediaType()))
                            .build()
                    else -> error("Unexpected path: $path")
                }
            }
            .build()

        val extractor = BilibiliExtractor(authStore = store, httpClient = mockClient, clockMs = { nowSec * 1000L })
        val res = extractor.inspectAndRenewSession(
            rawCookie = "SESSDATA=ok%2C${nowSec + 90L * 86_400L}%2Caa; bili_jct=csrf1; DedeUserID=42",
            allowRenewal = true
        )
        assertTrue("GenWebTicket 503 must not block Valid result, got: $res", res is PlatformSessionCheckResult.Valid)
        val valid = res as PlatformSessionCheckResult.Valid
        assertEquals("正常用户", valid.accountName)
        assertEquals("42", valid.accountId)
        assertNull(valid.updatedCookie)
        assertFalse(valid.autoRenewed)
    }

    @Test
    fun `passive -101 on playinfo and danmu reports notifyAuthAnomaly while hasExpiredAlert fast-bypasses dead SESSDATA`() =
        runBlocking {
            val deadCookie =
                "SESSDATA=dead_sess%2C1800000000%2C00; bili_jct=csrf_1; DedeUserID=77665544; " +
                    "buvid3=B3-FAST; buvid4=B4-FAST; ac_time_value=rt_dead"
            val store = RecordingAuthStore(initialCookie = deadCookie)

            val minus101Hits = AtomicInteger(0)
            val totalPlayInfoCalls = AtomicInteger(0)
            val totalDanmuInfoCalls = AtomicInteger(0)
            val capturedJoinPackets = Collections.synchronizedList(ArrayList<ByteArray>())

            val authReplyFrame = BilibiliDanmakuCodec.encodePacket(
                operation = BilibiliDanmakuCodec.OP_AUTH_REPLY,
                payload = """{"code":0}""".toByteArray(Charsets.UTF_8),
                protocolVersion = BilibiliDanmakuCodec.PROTO_VER_CONTROL
            ).toByteString()

            val baseHttp = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val path = req.url.encodedPath
                    val cookieHdr = req.header("Cookie").orEmpty()
                    assertFalse(cookieHdr.contains("ac_time_value"))
                    val hasSessData = cookieHdr.contains("SESSDATA=")

                    val json = when {
                        path.endsWith("/x/web-interface/nav") -> """
                            {
                              "code": 0,
                              "data": {
                                "isLogin": false,
                                "wbi_img": {
                                  "img_url": "https://i0.hdslb.com/bfs/wbi/7cd084941338484aae1ad9425b84077c.png",
                                  "sub_url": "https://i0.hdslb.com/bfs/wbi/4932caff0ff746eab6f01bf08b70ac45.png"
                                }
                              }
                            }
                        """.trimIndent()
                        path.endsWith("/getRoomPlayInfo") -> {
                            totalPlayInfoCalls.incrementAndGet()
                            if (hasSessData) {
                                minus101Hits.incrementAndGet()
                                """{"code": -101, "message": "账号未登录"}"""
                            } else {
                                """
                                {
                                  "code": 0,
                                  "data": {
                                    "room_id": 7734200,
                                    "live_status": 1,
                                    "playurl_info": {
                                      "playurl": {
                                        "current_qn": 400,
                                        "g_qn_desc": [{"qn": 400, "desc": "蓝光"}],
                                        "stream": [
                                          {
                                            "protocol_name": "http_stream",
                                            "format": [
                                              {
                                                "format_name": "flv",
                                                "codec": [
                                                  {
                                                    "codec_name": "avc",
                                                    "current_qn": 400,
                                                    "accept_qn": [400],
                                                    "base_url": "/live-bvc/guest_bypass_400.flv",
                                                    "url_info": [
                                                      {"host": "https://d1--cn-gotcha08.bilivideo.com", "extra": "?expires=1900000000"}
                                                    ]
                                                  }
                                                ]
                                              }
                                            ]
                                          }
                                        ]
                                      }
                                    }
                                  }
                                }
                                """.trimIndent()
                            }
                        }
                        path.endsWith("/getDanmuInfo") -> {
                            totalDanmuInfoCalls.incrementAndGet()
                            if (hasSessData) {
                                minus101Hits.incrementAndGet()
                                """{"code": -101, "message": "账号未登录"}"""
                            } else {
                                """
                                {
                                  "code": 0,
                                  "data": {
                                    "token": "guest_tok_fast",
                                    "host_list": [{"host": "broadcastlv.chat.bilibili.com"}]
                                  }
                                }
                                """.trimIndent()
                            }
                        }
                        else -> error("Unexpected path: $path")
                    }
                    jsonResponse(req, json)
                }
                .build()

            val wsHttp = object : OkHttpClient() {
                override fun newCall(request: Request) = baseHttp.newCall(request)
                override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                    assertFalse(request.header("Cookie").orEmpty().contains("ac_time_value"))
                    val fakeWs = object : WebSocket {
                        override fun request(): Request = request
                        override fun queueSize(): Long = 0L
                        override fun send(text: String): Boolean = true
                        override fun send(bytes: ByteString): Boolean {
                            capturedJoinPackets.add(bytes.toByteArray())
                            return true
                        }
                        override fun close(code: Int, reason: String?): Boolean = true
                        override fun cancel() {}
                    }
                    val resp = Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(101)
                        .message("Switching Protocols")
                        .body(ByteArray(0).toResponseBody(null))
                        .build()
                    listener.onOpen(fakeWs, resp)
                    listener.onMessage(fakeWs, authReplyFrame)
                    return fakeWs
                }
            }

            val extractor = BilibiliExtractor(authStore = store, httpClient = wsHttp)

            // Phase 1: Unverified health -> hits -101 once per API, reports bili_api_-101 anomaly, and falls back to guest
            val stream1 = extractor.resolvePlayableStream("7734200", preferredQualityId = "400").getOrThrow()
            assertTrue(stream1.url.contains("guest_bypass_400.flv"))
            assertEquals(1, store.anomalies.size)
            assertEquals(Platform.BILIBILI, store.anomalies[0].platform)
            assertEquals(deadCookie, store.anomalies[0].failedCookie)
            assertEquals("bili_api_-101", store.anomalies[0].reason)

            val danmuInfo1 = extractor.fetchDanmuServerInfo("7734200")
            assertTrue(danmuInfo1.usedGuestFallback)
            assertEquals(2, store.anomalies.size)
            assertEquals("bili_api_-101", store.anomalies[1].reason)
            assertEquals(2, minus101Hits.get())

            // Phase 2: Auth coordinator marks BILIBILI health as EXPIRED (hasExpiredAlert == true) ->
            // subsequent resolvePlayableStream & BilibiliDanmakuClient MUST fast-bypass dead SESSDATA (0 extra -101 calls!)
            store.setHealth(
                PlatformAuthHealth(
                    platform = Platform.BILIBILI,
                    status = PlatformAuthStatus.EXPIRED,
                    statusMessage = "B站登录凭证已失效 (-101)，请重新登录"
                )
            )
            totalPlayInfoCalls.set(0)
            totalDanmuInfoCalls.set(0)
            minus101Hits.set(0)

            val stream2 = extractor.resolvePlayableStream("7734200", preferredQualityId = "400").getOrThrow()
            assertTrue(stream2.url.contains("guest_bypass_400.flv"))
            assertEquals("Fast-bypass must resolve stream in 1 guest call without -101", 1, totalPlayInfoCalls.get())
            assertEquals(0, minus101Hits.get())
            assertEquals(0L, extractor.getLoggedInUid())

            val room = LiveRoom(
                platform = Platform.BILIBILI,
                roomId = "7734200",
                realRoomId = "7734200",
                title = "LPL",
                streamerName = "LPL",
                extraData = mapOf("uid" to "50329118")
            )
            val dmClient = BilibiliDanmakuClient(room, extractor, wsHttp)
            val connected = CompletableDeferred<Unit>()
            val collectJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                dmClient.events.collect { ev ->
                    if (ev is DanmakuEvent.Connected) connected.complete(Unit)
                }
            }
            dmClient.connect()
            withTimeout(3_000L) { connected.await() }
            dmClient.disconnect()
            collectJob.cancel()

            assertEquals("Fast-bypass must resolve Danmaku token in 1 guest call without -101", 1, totalDanmuInfoCalls.get())
            assertEquals(0, minus101Hits.get())
            assertTrue(capturedJoinPackets.isNotEmpty())
            val joinPacket = BilibiliDanmakuCodec.unpackPackets(capturedJoinPackets.last()).first()
            val joinJson = BilibiliJson.parseObject(String(joinPacket.body, Charsets.UTF_8))
            assertEquals("Expired fast-bypass Danmaku MUST join with uid=0", 0L, joinJson.long("uid", -1L))
        }

    @Test
    fun `coldStart deduplicates web-interface nav between getWbiKeys and inspectAndRenewSession and bounds cache to 8 entries`() =
        runBlocking {
            BilibiliSigner.invalidateSharedNavCache()
            val fakeNowMs = java.util.concurrent.atomic.AtomicLong(1_770_000_000_000L)
            val nowSec = fakeNowMs.get() / 1000L
            val persistedCookie =
                "SESSDATA=cold_sess%2C${nowSec + 90L * 86_400L}%2Caa; bili_jct=csrf_cold; DedeUserID=889900; " +
                    "buvid3=B3-COLD; buvid4=B4-COLD; bili_ticket=tok_cold; bili_ticket_expires=${nowSec + 200_000L}"

            val navHits = AtomicInteger(0)
            val mockClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val path = req.url.encodedPath
                    when {
                        path.endsWith("/x/web-interface/nav") -> {
                            navHits.incrementAndGet()
                            jsonResponse(
                                req,
                                """
                                {
                                  "code": 0,
                                  "data": {
                                    "isLogin": true,
                                    "uname": "冷启动去重用户",
                                    "mid": 889900,
                                    "wbi_img": {
                                      "img_url": "https://i0.hdslb.com/bfs/wbi/7cd084941338484aae1ad9425b84077c.png",
                                      "sub_url": "https://i0.hdslb.com/bfs/wbi/4932caff0ff746eab6f01bf08b70ac45.png"
                                    }
                                  }
                                }
                                """.trimIndent()
                            )
                        }
                        path.endsWith("/getListByArea") -> {
                            assertNotNull("WBI w_rid signature must be present", req.url.queryParameter("w_rid"))
                            jsonResponse(
                                req,
                                """{"code":0,"data":{"list":[{"roomid":6,"title":"LPL","uname":"英雄联盟","online":99999}]}}"""
                            )
                        }
                        else -> error("Unexpected path: $path")
                    }
                }
                .build()

            val store = RecordingAuthStore(initialCookie = persistedCookie)
            val extractor = BilibiliExtractor(
                authStore = store,
                httpClient = mockClient,
                clockMs = { fakeNowMs.get() }
            )

            // 1) Concurrent cold-start: getPopularRooms(1) (WBI signing) + inspectAndRenewSession fire together -> 1 /nav GET!
            val popularDeferred = async { extractor.getPopularRooms(1).getOrThrow() }
            val sessionDeferred = async {
                extractor.inspectAndRenewSession(persistedCookie, allowRenewal = false)
            }
            val rooms = popularDeferred.await()
            val check1 = sessionDeferred.await()
            assertEquals(1, rooms.size)
            assertTrue(check1 is PlatformSessionCheckResult.Valid)
            assertEquals("冷启动去重用户", (check1 as PlatformSessionCheckResult.Valid).accountName)
            assertEquals("Concurrent WBI signing + inspectAndRenewSession must hit /nav only once", 1, navHits.get())

            // 2) Within 20_000ms window (+1_800ms), another inspectAndRenewSession reuses cached /nav JSON
            fakeNowMs.addAndGet(1_800L)
            val check2 = extractor.inspectAndRenewSession(persistedCookie, allowRenewal = false)
            assertTrue(check2 is PlatformSessionCheckResult.Valid)
            assertEquals(1, navHits.get())

            // 3) Past 20_000ms window (+20_500ms), /nav cache expires and refreshes cleanly
            fakeNowMs.addAndGet(20_500L)
            val check3 = extractor.inspectAndRenewSession(persistedCookie, allowRenewal = false)
            assertTrue(check3 is PlatformSessionCheckResult.Valid)
            assertEquals(2, navHits.get())

            // 4) Bounded LRU eviction (<= 8 entries across multiple test OkHttpClient instances)
            repeat(12) { idx ->
                val oneOffClient = OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        jsonResponse(chain.request(), """{"code":0,"data":{"isLogin":false}}""")
                    }
                    .build()
                BilibiliSigner.fetchNavResponseJson(
                    httpClient = oneOffClient,
                    cookie = "buvid3=B3-$idx",
                    clockMs = { fakeNowMs.get() }
                )
            }
            assertTrue(
                "Shared /nav cache must remain bounded <= 8 entries, got ${BilibiliSigner.sharedNavCacheSizeForTest()}",
                BilibiliSigner.sharedNavCacheSizeForTest() <= BilibiliSigner.MAX_NAV_CACHE_ENTRIES
            )
            BilibiliSigner.invalidateSharedNavCache()
        }

    @Test
    fun roomDetailWithoutRecognizedStatusIsNotTreatedAsOffline() = runBlocking {
        for (status in listOf("null", "9", "0")) {
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                val json = when {
                    req.url.encodedPath.endsWith("/get_info") ->
                        """{"code":0,"data":{"room_id":123,"uname":"Test","live_status":$status}}"""
                    else -> """{"code":-1}"""
                }
                jsonResponse(req, json)
            }.build()
            val result = BilibiliExtractor(RecordingAuthStore("buvid3=B3; buvid4=B4"), client).getRoomDetail("123")
            if (status == "0") {
                assertEquals("OFFLINE", result.getOrThrow().status.name)
            } else {
                assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("开播状态"))
            }
        }
    }

    @Test
    fun confirmedOfflineSkipsGuestRetryButUnknownReplayAndLiveAreNotOffline() = runBlocking {
        for (status in listOf("0", "1", "2", "null")) {
            val calls = AtomicInteger()
            val store = RecordingAuthStore("SESSDATA=fixture; buvid3=B3; buvid4=B4; DedeUserID=42")
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                val reply = when {
                    request.url.encodedPath.endsWith("/nav") ->
                        """{"code":0,"data":{"wbi_img":{"img_url":"https://i0.hdslb.com/7cd084941338484aae1ad9425b84077c.png","sub_url":"https://i0.hdslb.com/4932caff0ff746eab6f01bf08b70ac45.png"}}}"""
                    request.url.encodedPath.endsWith("/getRoomPlayInfo") -> {
                        calls.incrementAndGet()
                        """{"code":0,"data":{"room_id":123,"live_status":$status}}"""
                    }
                    else -> """{"code":0,"data":{"b_3":"B3","b_4":"B4"}}"""
                }
                jsonResponse(request, reply)
            }.build()
            val result = BilibiliExtractor(store, client).resolvePlayableStream("123", null, null)
            assertTrue(result.isFailure)
            val err = result.exceptionOrNull()
            val expected = when (status) {
                "0" -> LiveStatus.OFFLINE
                "2" -> LiveStatus.REPLAY
                else -> null
            }
            assertEquals("status $status", expected, (err as? RoomUnavailableException)?.status)
            if (status == "1") {
                assertTrue("status 1 must throw LiveStreamEmptyException, got $err", err is LiveStreamEmptyException)
                assertEquals("当前直播暂无可播放地址", err?.message)
                assertFalse(err?.message.orEmpty().contains("roomId="))
            } else {
                assertFalse("status $status must not throw LiveStreamEmptyException", err is LiveStreamEmptyException)
            }
            assertEquals("status $status", if (status == "0") 1 else 2, calls.get())
            assertTrue(store.anomalies.isEmpty())
        }
    }

    private fun jsonResponse(req: Request, json: String): Response =
        Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(json.toResponseBody("application/json".toMediaType()))
            .build()

    private fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0)
        return ByteArray(hex.length / 2) { idx ->
            hex.substring(idx * 2, idx * 2 + 2).toInt(16).toByte()
        }
    }
}
