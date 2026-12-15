package io.github.kasuganobot.stream.platform.douyin

import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlatformAuthHealth
import io.github.kasuganobot.stream.core.model.PlatformAuthStatus
import io.github.kasuganobot.stream.core.platform.PlatformAuthAnomaly
import io.github.kasuganobot.stream.core.platform.PlatformAuthStore
import io.github.kasuganobot.stream.core.platform.PlatformSessionCheckResult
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
import java.io.IOException
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

class DouyinSessionRenewalUnitTest {

    private class RecordingAuthStore(
        initialCookie: String = "",
        initialStatus: PlatformAuthStatus = if (initialCookie.isNotBlank()) {
            PlatformAuthStatus.VALID
        } else {
            PlatformAuthStatus.NOT_LOGGED_IN
        }
    ) : PlatformAuthStore {
        private val cookiesState = MutableStateFlow(
            if (initialCookie.isNotEmpty()) mapOf(Platform.DOUYIN to initialCookie) else emptyMap()
        )
        private val healthState = MutableStateFlow(
            mapOf(
                Platform.DOUYIN to PlatformAuthHealth(
                    platform = Platform.DOUYIN,
                    status = initialStatus
                )
            )
        )
        val recordedAnomalies: MutableList<PlatformAuthAnomaly> =
            Collections.synchronizedList(ArrayList())

        override val cookiesFlow: StateFlow<Map<Platform, String>> = cookiesState
        override val authHealthFlow: StateFlow<Map<Platform, PlatformAuthHealth>> = healthState

        override fun getCookie(platform: Platform): String = cookiesState.value[platform].orEmpty()

        override suspend fun setCookie(platform: Platform, cookie: String) {
            cookiesState.value = cookiesState.value + (platform to cookie)
        }

        override suspend fun clearCookie(platform: Platform) {
            cookiesState.value = cookiesState.value - platform
        }

        fun setStatus(status: PlatformAuthStatus) {
            val current = getAuthHealth(Platform.DOUYIN)
            healthState.value = healthState.value + (Platform.DOUYIN to current.copy(status = status))
        }

        override fun notifyAuthAnomaly(platform: Platform, failedCookie: String, reason: String) {
            recordedAnomalies.add(
                PlatformAuthAnomaly(
                    platform = platform,
                    failedCookie = failedCookie,
                    reason = reason
                )
            )
        }
    }

    @Test
    fun `parseSidGuardExpiryEpochSec parseTtwidIssuedAtEpochSec and extractUserSummary handle pipe tokens and hex sid safely`() {
        val encodedSidGuardCookie =
            "sessionid=9f8e7d6c5b4a3210fedcba9876543210; " +
                "sid_guard=9f8e7d6c5b4a3210fedcba9876543210%7C1776268800%7C5184000%7CThu%2C+15-Jun-2026+08%3A00%3A00+GMT"
        assertEquals(
            1_776_268_800L + 5_184_000L,
            DouyinCookieHelper.parseSidGuardExpiryEpochSec(encodedSidGuardCookie)
        )

        val rawPipeSidGuardCookie = "sessionid=abc; sid_guard=9f8e7d6c5b4a3210|1797300000|2592000|GMT"
        assertEquals(
            1_797_300_000L + 2_592_000L,
            DouyinCookieHelper.parseSidGuardExpiryEpochSec(rawPipeSidGuardCookie)
        )

        // Reject invalid issuedAt (< 1_600_000_000L), non-positive ttl, or malformed segments
        assertNull(DouyinCookieHelper.parseSidGuardExpiryEpochSec("sid_guard=abc%7C1500000000%7C5184000"))
        assertNull(DouyinCookieHelper.parseSidGuardExpiryEpochSec("sid_guard=abc%7C1797300000%7C0"))
        assertNull(DouyinCookieHelper.parseSidGuardExpiryEpochSec("sid_guard=abc%7C1797300000"))
        assertNull(DouyinCookieHelper.parseSidGuardExpiryEpochSec("sessionid=only_session"))

        // Production sid_guard segment 0 is a 32-char hex session ID (even if all decimal digits!), NEVER a UID
        val allDigitHexSidCookie =
            "sessionid=12345678901234567890123456789012; " +
                "sid_guard=12345678901234567890123456789012%7C1797300000%7C5184000"
        assertEquals("已登录抖音账号", DouyinCookieHelper.extractUserSummary(allDigitHexSidCookie))
        assertFalse(DouyinCookieHelper.extractUserSummary(encodedSidGuardCookie).startsWith("UID:"))

        // Nickname extraction preserves literal '+' characters
        assertEquals(
            "流光C++主播",
            DouyinCookieHelper.extractSavedNickname("sessionid=abc; douyin_nick=%E6%B5%81%E5%85%89C++%E4%B8%BB%E6%92%AD")
        )

        // parseTtwidIssuedAtEpochSec supports both full Cookie headers and direct bare ttwid values
        assertEquals(
            1_797_300_000L,
            DouyinCookieHelper.parseTtwidIssuedAtEpochSec(
                "sessionid=abc; ttwid=1%7CVpW_device_tok%7C1797300000%7C9a8b7c6d"
            )
        )
        assertEquals(
            1_797_300_123L,
            DouyinCookieHelper.parseTtwidIssuedAtEpochSec("1%7CYWJjZA==%7C1797300123%7Cdeadbeef")
        )
        assertEquals(
            1_797_300_456L,
            DouyinCookieHelper.parseTtwidIssuedAtEpochSec("1|raw_pipe_tok|1797300456|deadbeef")
        )
        assertNull(DouyinCookieHelper.parseTtwidIssuedAtEpochSec("sessionid=abc; ttwid=1%7Ctok%7C0%7Csig"))
        assertNull(DouyinCookieHelper.parseTtwidIssuedAtEpochSec("sessionid=abc"))
    }

    @Test
    fun `enrichSavedCookie strips transient __ac_nonce __ac_signature __ac_referer before persisting`() =
        runBlocking {
            val mockClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    when {
                        req.url.host == "ttwid.bytedance.com" -> jsonResponse(
                            req,
                            """{"status_code":0}""",
                            setCookies = listOf("ttwid=1%7Cfresh_ttwid%7C1797300000%7Csig; Domain=.douyin.com; Path=/")
                        )
                        req.url.encodedPath == "/webcast/user/me/" -> jsonResponse(
                            req,
                            """{"status_code":0,"data":{"id_str":"998877","nickname":"流光测试员"}}"""
                        )
                        else -> jsonResponse(req, "{}")
                    }
                })
                .build()

            DouyinCookieHelper.clearMemoryCaches()
            val extractor = DouyinExtractor(httpClient = mockClient, clockMs = { 1_797_300_000_000L })
            val rawWithTransientAc =
                "sessionid=sess_clean_1; sid_tt=sess_clean_1; " +
                    "__ac_nonce=06759a1b2c3d4e5f60718; __ac_signature=_02B4Z6wo00f01abc; __ac_referer=__ac_blank"

            val persisted = extractor.enrichSavedCookie(rawWithTransientAc)
            val map = DouyinCookieHelper.parseCookieMap(persisted)

            assertEquals("sess_clean_1", map["sessionid"])
            assertNotNull(map["ttwid"])
            assertEquals("流光测试员", DouyinCookieHelper.extractSavedNickname(persisted))
            assertNull("__ac_nonce must not be persisted", map["__ac_nonce"])
            assertNull("__ac_signature must not be persisted", map["__ac_signature"])
            assertNull("__ac_referer must not be persisted", map["__ac_referer"])
        }

    @Test
    fun `inspectAndRenewSession validates blank InvalidFormat and local sid_guard hard expiry with 60s grace`() =
        runBlocking {
            val networkCalls = AtomicInteger(0)
            val failOnNetworkClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    networkCalls.incrementAndGet()
                    throw AssertionError("Unexpected network call: ${chain.request().url}")
                })
                .build()

            val issuedAt = 1_790_000_000L
            val ttl = 5_184_000L
            val expiry = issuedAt + ttl // 1_795_184_000L
            // Past expiry + 60s grace -> must short-circuit locally as Expired with previousAccountName
            val hardExpiredNowMs = (expiry + 61L) * 1_000L
            val extractor = DouyinExtractor(httpClient = failOnNetworkClient, clockMs = { hardExpiredNowMs })

            assertEquals(PlatformSessionCheckResult.NotLoggedIn, extractor.inspectAndRenewSession("   "))
            val invalid = extractor.inspectAndRenewSession("ttwid=1%7Cguest%7C1790000000%7Csig; msToken=abc")
            assertTrue(invalid is PlatformSessionCheckResult.InvalidFormat)
            assertEquals(
                "缺少抖音核心会话凭证 sessionid / sid_tt",
                (invalid as PlatformSessionCheckResult.InvalidFormat).reason
            )

            val expiredCookie =
                "sessionid=dead_sess; sid_tt=dead_sess; " +
                    "sid_guard=dead_sess%7C$issuedAt%7C$ttl%7CGMT; " +
                    "douyin_nick=%E8%BF%87%E6%9C%9F%2B%E8%B4%A6%E5%8F%B7"
            val expiredRes = extractor.inspectAndRenewSession(expiredCookie)
            assertTrue(expiredRes is PlatformSessionCheckResult.Expired)
            expiredRes as PlatformSessionCheckResult.Expired
            assertEquals("抖音登录会话已超过有效期，请重新登录", expiredRes.reason)
            assertEquals("过期+账号", expiredRes.previousAccountName)
            assertEquals(0, networkCalls.get())

            // Within 60s grace window (nowSec == expiry + 45s) -> must NOT trigger local hard-expiry rejection
            val withinGraceCalls = AtomicInteger(0)
            val graceClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    withinGraceCalls.incrementAndGet()
                    when (req.url.encodedPath) {
                        "/webcast/user/me/" -> jsonResponse(
                            req,
                            """{"status_code":0,"data":{"id_str":"1001","display_id":"dy_grace","nickname":"宽限期有效号"}}"""
                        )
                        else -> jsonResponse(req, """{"message":"success","data":{"error_code":0}}""")
                    }
                })
                .build()
            val graceExtractor = DouyinExtractor(
                httpClient = graceClient,
                clockMs = { (expiry + 45L) * 1_000L }
            )
            val graceRes = graceExtractor.inspectAndRenewSession(
                "sessionid=grace_sess; ttwid=1%7Ctok%7C$expiry%7Csig; sid_guard=grace_sess%7C$issuedAt%7C$ttl",
                allowRenewal = false
            )
            assertTrue(graceRes is PlatformSessionCheckResult.Valid)
            assertTrue(withinGraceCalls.get() >= 1)
        }

    @Test
    fun `inspectAndRenewSession rotates Set-Cookie via passport token beat v2 refreshes 7d aged ttwid and strips __ac_nonce`() =
        runBlocking {
            val nowSec = 1_800_000_000L
            val agedTtwidSec = nowSec - (8 * 86_400L) // 8 days old (> 7 days)
            val freshSidIssuedSec = nowSec - 86_400L
            val rotatedSidExpiry = nowSec + 5_184_000L

            val ttwidCalls = AtomicInteger(0)
            val userMeCalls = AtomicInteger(0)
            val beatCalls = AtomicInteger(0)

            val mockClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    when {
                        req.url.host == "ttwid.bytedance.com" -> {
                            ttwidCalls.incrementAndGet()
                            jsonResponse(
                                req,
                                """{"status_code":0}""",
                                setCookies = listOf("ttwid=1%7Crotated_ttwid%7C$nowSec%7Cnewsig; Domain=.douyin.com; Path=/")
                            )
                        }
                        req.url.encodedPath == "/webcast/user/me/" -> {
                            userMeCalls.incrementAndGet()
                            assertEquals("6383", req.url.queryParameter("aid"))
                            assertEquals("https://live.douyin.com/", req.header("Referer"))
                            assertEquals(DouyinCrypto.DOUYIN_USER_AGENT, req.header("User-Agent"))
                            assertTrue(req.header("Cookie").orEmpty().contains("ttwid="))
                            jsonResponse(
                                req,
                                """{"status_code":0,"data":{"id_str":"88990011","display_id":"stream_lover","sec_uid":"MS4wLjAB_u1","nickname":"流光续期号"}}"""
                            )
                        }
                        req.url.encodedPath == "/passport/token/beat/v2/" -> {
                            beatCalls.incrementAndGet()
                            assertEquals("POST", req.method)
                            assertEquals("6383", req.url.queryParameter("aid"))
                            assertEquals("web", req.url.queryParameter("account_sdk_source"))
                            assertEquals("https://live.douyin.com/", req.header("Referer"))
                            assertEquals("https://live.douyin.com", req.header("Origin"))
                            assertEquals("csrf_tok_2026", req.header("x-tt-passport-csrf-token"))
                            jsonResponse(
                                req,
                                """{"message":"success","data":{"error_code":0}}""",
                                setCookies = listOf(
                                    "sessionid=rotated_sess_v2; Domain=.douyin.com; Path=/; HttpOnly",
                                    "sid_guard=rotated_sess_v2%7C$nowSec%7C5184000%7CGMT; Domain=.douyin.com; Path=/",
                                    // Deletion Set-Cookie must be ignored (honorDeletions = false)!
                                    "sid_tt=deleted; Max-Age=0; Domain=.douyin.com; Path=/"
                                )
                            )
                        }
                        else -> jsonResponse(req, "{}")
                    }
                })
                .build()

            DouyinCookieHelper.clearMemoryCaches()
            val extractor = DouyinExtractor(httpClient = mockClient, clockMs = { nowSec * 1_000L })
            val inputCookie =
                "sessionid=old_sess_v1; sid_tt=keep_sid_tt_v1; " +
                    "sid_guard=old_sess_v1%7C$freshSidIssuedSec%7C5184000%7CGMT; " +
                    "passport_csrf_token=csrf_tok_2026; " +
                    "ttwid=1%7Cold_ttwid%7C$agedTtwidSec%7Coldsig; " +
                    "__ac_nonce=06759a1b2c3d4e5f60718; __ac_signature=_02B4Z6wo00f01xyz; __ac_referer=__ac_blank"

            val res = extractor.inspectAndRenewSession(inputCookie, allowRenewal = true)
            assertTrue(res is PlatformSessionCheckResult.Valid)
            res as PlatformSessionCheckResult.Valid

            assertEquals(1, userMeCalls.get())
            assertEquals(1, beatCalls.get())
            assertEquals("Aged >7d ttwid must be refreshed", 1, ttwidCalls.get())
            assertTrue("Auth Set-Cookie rotation must set autoRenewed=true", res.autoRenewed)
            assertEquals("流光续期号", res.accountName)
            assertEquals("stream_lover", res.accountId)
            assertEquals(rotatedSidExpiry, res.expiresAtEpochSec)

            val updated = res.updatedCookie
            assertNotNull(updated)
            val map = DouyinCookieHelper.parseCookieMap(updated)
            assertEquals("rotated_sess_v2", map["sessionid"])
            assertEquals("keep_sid_tt_v1", map["sid_tt"])
            assertEquals("1%7Crotated_ttwid%7C$nowSec%7Cnewsig", map["ttwid"])
            assertEquals("流光续期号", DouyinCookieHelper.extractSavedNickname(updated))
            assertNull(map["__ac_nonce"])
            assertNull(map["__ac_signature"])
            assertNull(map["__ac_referer"])

            // Second check with fresh (<7d) ttwid and allowRenewal=false makes 0 beat/ttwid calls and updatedCookie=null
            val resNoRenew = extractor.inspectAndRenewSession(updated!!, allowRenewal = false)
            assertTrue(resNoRenew is PlatformSessionCheckResult.Valid)
            resNoRenew as PlatformSessionCheckResult.Valid
            assertFalse(resNoRenew.autoRenewed)
            assertNull("Already clean & unchanged cookie should return updatedCookie=null", resNoRenew.updatedCookie)
            assertEquals(1, beatCalls.get())
            assertEquals(1, ttwidCalls.get())
        }

    @Test
    fun `inspectAndRenewSession dual-confirms 20003 with 401 or fallback 13 and shields against 7 16 2156 502 and blank packets`() =
        runBlocking {
            val nowMs = 1_800_000_000_000L
            val savedCookie =
                "sessionid=sess_probe; sid_tt=sess_probe; ttwid=1%7Ctok%7C1799990000%7Csig; " +
                    "passport_csrf_token_default=csrf_def_1; douyin_nick=%E5%AE%88%E6%8A%A4%E6%B5%8B%E8%AF%95%E5%8F%B7"

            var beatMode = "401"
            var accountInfoMode = "13"

            val mockClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    when (req.url.encodedPath) {
                        "/webcast/user/me/" -> jsonResponse(
                            req,
                            """{"status_code":20003,"data":{"prompts":"User doesn't login"}}"""
                        )
                        "/passport/token/beat/v2/" -> {
                            assertEquals("csrf_def_1", req.header("x-tt-passport-csrf-token"))
                            when (beatMode) {
                                "401" -> jsonResponse(
                                    req,
                                    """{"message":"error","data":{"error_code":401,"description":"未登录"}}"""
                                )
                                "7" -> jsonResponse(
                                    req,
                                    """{"message":"error","data":{"error_code":7,"description":"访问太频繁"}}"""
                                )
                                "16" -> jsonResponse(
                                    req,
                                    """{"message":"error","data":{"error_code":16,"description":"系统繁忙"}}"""
                                )
                                "2156" -> jsonResponse(
                                    req,
                                    """{"message":"error","data":{"error_code":2156,"description":"安全风控"}}"""
                                )
                                "502" -> jsonResponse(req, "Bad Gateway", code = 502)
                                "blank" -> jsonResponse(req, "   ")
                                "io_error" -> throw IOException("beat/v2 connection reset")
                                else -> jsonResponse(req, "{}")
                            }
                        }
                        "/passport/account/info/v2/" -> {
                            assertEquals("www.douyin.com", req.url.host)
                            when (accountInfoMode) {
                                "13" -> jsonResponse(
                                    req,
                                    """{"message":"error","data":{"error_code":13,"description":"未登录"}}"""
                                )
                                "7" -> jsonResponse(
                                    req,
                                    """{"message":"error","data":{"error_code":7,"description":"限流"}}"""
                                )
                                "503" -> jsonResponse(req, "Service Unavailable", code = 503)
                                else -> jsonResponse(req, "{}")
                            }
                        }
                        else -> jsonResponse(req, "{}")
                    }
                })
                .build()

            val extractor = DouyinExtractor(httpClient = mockClient, clockMs = { nowMs })

            // 1. 20003 + beat/v2 401 -> authoritative Expired!
            beatMode = "401"
            val confirmed401 = extractor.inspectAndRenewSession(savedCookie)
            assertTrue(confirmed401 is PlatformSessionCheckResult.Expired)
            confirmed401 as PlatformSessionCheckResult.Expired
            assertEquals("抖音登录凭证已过期，请重新登录", confirmed401.reason)
            assertEquals("守护测试号", confirmed401.previousAccountName)

            // 2. Rate limits / risk control (7, 16, 2156), HTTP 502, and blank packets -> TransientError (zero false kills!)
            for (transientMode in listOf("7", "16", "2156", "502", "blank")) {
                beatMode = transientMode
                val transientRes = extractor.inspectAndRenewSession(savedCookie)
                assertTrue(
                    "Mode '$transientMode' must return TransientError, got: $transientRes",
                    transientRes is PlatformSessionCheckResult.TransientError
                )
            }

            // 3. beat/v2 IOException -> falls back to www.douyin.com/passport/account/info/v2:
            //    error_code=13 -> Expired; error_code=7 or HTTP 503 -> TransientError!
            beatMode = "io_error"
            accountInfoMode = "13"
            val fallbackExpired = extractor.inspectAndRenewSession(savedCookie)
            assertTrue(fallbackExpired is PlatformSessionCheckResult.Expired)
            assertEquals("守护测试号", (fallbackExpired as PlatformSessionCheckResult.Expired).previousAccountName)

            accountInfoMode = "7"
            assertTrue(extractor.inspectAndRenewSession(savedCookie) is PlatformSessionCheckResult.TransientError)

            accountInfoMode = "503"
            assertTrue(extractor.inspectAndRenewSession(savedCookie) is PlatformSessionCheckResult.TransientError)

            // Guard against login.douyin.com/passport/account/info/v2 (which always returns error_code=16)
            val loginHostClient = DouyinQrLoginClient(
                httpClient = mockClient,
                accountInfoUrl = "https://login.douyin.com/passport/account/info/v2/?aid=6383&account_sdk_source=web",
                clockMs = { nowMs }
            )
            assertTrue(loginHostClient.inspectAndRenewSession(savedCookie) is PlatformSessionCheckResult.TransientError)
        }

    @Test
    fun `DouyinExtractor and DouyinDanmakuClient report passive auth anomalies and fast-bypass user cookies when hasExpiredAlert is true`() =
        runBlocking {
            val userCookie = "sessionid=degraded_sess_1; sid_tt=degraded_sess_1; ttwid=1%7Cuser_ttwid%7C1800000000%7Csig"
            val authStore = RecordingAuthStore(
                initialCookie = userCookie,
                initialStatus = PlatformAuthStatus.VALID
            )

            val webEnterCookiesSeen = Collections.synchronizedList(ArrayList<String>())
            val searchCookiesSeen = Collections.synchronizedList(ArrayList<String>())

            val mockClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    val ck = req.header("Cookie").orEmpty()
                    when {
                        req.url.host == "ttwid.bytedance.com" -> jsonResponse(
                            req,
                            """{"status_code":0}""",
                            setCookies = listOf("ttwid=1%7Canonymous_ttwid%7C1800000000%7Csig; Domain=.douyin.com; Path=/")
                        )
                        req.url.host == "www.douyin.com" && req.url.encodedPath == "/" -> jsonResponse(
                            req,
                            "<html></html>",
                            setCookies = listOf("__ac_nonce=06759a1b2c3d4e5f60718; Path=/")
                        )
                        req.url.encodedPath == "/webcast/room/web/enter/" -> {
                            webEnterCookiesSeen.add(ck)
                            if (ck.contains("sessionid=degraded_sess_1")) {
                                // Simulate rejected/degraded user session on web/enter -> forces guest retry
                                jsonResponse(req, """{"status_code":20003,"data":{}}""")
                            } else {
                                jsonResponse(
                                    req,
                                    """
                                    {
                                      "status_code": 0,
                                      "data": {
                                        "data": [
                                          {
                                            "id_str": "7719369248673729280",
                                            "status": 2,
                                            "finish_time": 0,
                                            "title": "匿名回退直播间",
                                            "owner": {"web_rid": "954422906607", "nickname": "流光主播"},
                                            "stream_url": {
                                              "flv_pull_url": {"FULL_HD1": "https://pull-flv.douyincdn.com/stage/s_or4.flv"}
                                            }
                                          }
                                        ]
                                      }
                                    }
                                    """.trimIndent()
                                )
                            }
                        }
                        req.url.encodedPath == "/aweme/v1/web/live/search/" -> {
                            searchCookiesSeen.add(ck)
                            jsonResponse(req, """{"status_code":2483,"status_msg":"请先登录"}""")
                        }
                        else -> jsonResponse(req, "{}")
                    }
                })
                .build()

            DouyinCookieHelper.clearMemoryCaches()
            val extractor = DouyinExtractor(
                authStore = authStore,
                httpClient = mockClient,
                clockMs = { 1_800_000_000_000L }
            )

            // 1. Valid status + web/enter degraded -> retries as guest AND reports douyin_auth_degraded!
            val room = extractor.getRoomDetail("954422906607").getOrThrow()
            assertEquals(LiveStatus.LIVE, room.status)
            assertEquals(2, webEnterCookiesSeen.size)
            assertTrue(webEnterCookiesSeen[0].contains("sessionid=degraded_sess_1"))
            assertFalse(webEnterCookiesSeen[1].contains("sessionid="))
            assertEquals(1, authStore.recordedAnomalies.size)
            assertEquals("douyin_auth_degraded", authStore.recordedAnomalies[0].reason)
            assertEquals(userCookie, authStore.recordedAnomalies[0].failedCookie)

            // 2. Valid status + searchRooms hitting status_code=2483 -> reports douyin_auth_degraded!
            val searchErr = extractor.searchRooms("英雄联盟", 1).exceptionOrNull()
            assertTrue(searchErr is IOException)
            assertEquals(2, authStore.recordedAnomalies.size)
            assertEquals("douyin_auth_degraded", authStore.recordedAnomalies[1].reason)

            // 3. Flip authStore status to EXPIRED (hasExpiredAlert == true):
            //    Both DouyinExtractor and DouyinDanmakuClient must immediately fast-bypass user cookies!
            authStore.setStatus(PlatformAuthStatus.EXPIRED)
            webEnterCookiesSeen.clear()
            extractor.clearMemoryCaches()

            val bypassedRoom = extractor.getRoomDetail("954422906607").getOrThrow()
            assertEquals(LiveStatus.LIVE, bypassedRoom.status)
            assertEquals("Must go straight to anonymous guest request without trying expired cookie", 1, webEnterCookiesSeen.size)
            assertFalse(webEnterCookiesSeen[0].contains("sessionid="))
            assertTrue(webEnterCookiesSeen[0].contains("ttwid=1%7Canonymous_ttwid"))
            assertEquals("Must not emit new anomalies once hasExpiredAlert=true", 2, authStore.recordedAnomalies.size)

            val danmakuClient = DouyinDanmakuClient(
                room = LiveRoom(
                    platform = Platform.DOUYIN,
                    roomId = "954422906607",
                    realRoomId = "7719369248673729280",
                    title = "测试",
                    streamerName = "流光主播"
                ),
                authStore = authStore,
                httpClient = mockClient
            )
            val danmakuCookie = danmakuClient.buildSessionCookieHeader()
            assertFalse("Danmaku session must omit user sessionid when hasExpiredAlert=true", danmakuCookie.contains("sessionid="))
            assertTrue("Danmaku session must include anonymous ttwid", danmakuCookie.contains("ttwid=1%7Canonymous_ttwid"))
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
            .message("OK")
            .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
        for (ck in setCookies) {
            builder.addHeader("Set-Cookie", ck)
        }
        return builder.build()
    }
}
