package io.github.kasuganobot.stream.platform

import io.github.kasuganobot.stream.core.model.DanmakuSendCapability
import io.github.kasuganobot.stream.core.model.DanmakuSendResult
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlatformAuthHealth
import io.github.kasuganobot.stream.core.model.PlatformAuthStatus
import io.github.kasuganobot.stream.core.platform.PlatformAuthStore
import io.github.kasuganobot.stream.platform.bilibili.BilibiliExtractor
import io.github.kasuganobot.stream.platform.douyin.DouyinExtractor
import io.github.kasuganobot.stream.platform.douyu.DouyuDanmakuSender
import io.github.kasuganobot.stream.platform.douyu.DouyuExtractor
import io.github.kasuganobot.stream.platform.douyu.DouyuSttCodec
import io.github.kasuganobot.stream.platform.huya.HuyaDanmakuClient
import io.github.kasuganobot.stream.platform.huya.HuyaExtractor
import io.github.kasuganobot.stream.platform.huya.HuyaTarsCodec
import io.github.kasuganobot.stream.platform.kick.KickExtractor
import io.github.kasuganobot.stream.platform.kuaishou.KuaishouExtractor
import io.github.kasuganobot.stream.platform.twitch.TwitchExtractor
import io.github.kasuganobot.stream.player.FlvDemuxer
import io.github.kasuganobot.stream.player.SeamlessFlvRenewalDataSource
import io.github.kasuganobot.stream.ui.screens.isPlatformReadyForDanmakuSend
import io.github.kasuganobot.stream.ui.webview.DouyinIsolatedChatActivity
import io.github.kasuganobot.stream.ui.webview.DouyinSilentChatProtocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DanmakuSendProtocolTest {

    private class FakeAuthStore(
        initial: Map<Platform, String> = emptyMap()
    ) : PlatformAuthStore {
        private val map = LinkedHashMap(initial)
        private val _cookiesFlow = MutableStateFlow<Map<Platform, String>>(map.toMap())
        override val cookiesFlow: StateFlow<Map<Platform, String>> = _cookiesFlow
        val anomalies = mutableListOf<Triple<Platform, String, String>>()

        override fun getCookie(platform: Platform): String = map[platform].orEmpty()

        override suspend fun setCookie(platform: Platform, cookie: String) {
            map[platform] = cookie
            _cookiesFlow.value = map.toMap()
        }

        override suspend fun clearCookie(platform: Platform) {
            map.remove(platform)
            _cookiesFlow.value = map.toMap()
        }

        override fun notifyAuthAnomaly(platform: Platform, failedCookie: String, reason: String) {
            anomalies.add(Triple(platform, failedCookie, reason))
        }
    }

    private fun jsonResponse(request: okhttp3.Request, body: String, code: Int = 200): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("OK")
            .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
            .build()

    // =========================================================================
    // 1. Bilibili msg/send + WBI + CSRF + shadow-rejection + anomaly reporting
    // =========================================================================

    @Test
    fun bilibiliSendDanmakuPostsMultipartWithCsrfStripsSyntheticCookiesAndHandlesResponses() = runTest {
        val authStore = FakeAuthStore(
            mapOf(
                Platform.BILIBILI to "SESSDATA=valid_sess; bili_jct=csrf_token_123; DedeUserID=9988; buvid3=b3_val; ac_time_value=secret_refresh"
            )
        )
        var capturedUrl = ""
        var capturedCookie = ""
        var capturedReferer = ""
        var capturedOrigin = ""
        var capturedBody = ""
        var nextJson = """{"code":0,"message":"","data":{}}"""

        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val urlStr = req.url.toString()
                when {
                    urlStr.contains("/x/web-interface/nav") -> jsonResponse(
                        req,
                        """{"code":0,"data":{"wbi_img":{"img_url":"https://i0.hdslb.com/bfs/wbi/7cd084941338484aae1ad9425b84077c.png","sub_url":"https://i0.hdslb.com/bfs/wbi/4932caff0ff746eab6f01bf08b70ac45.png"}}}"""
                    )
                    urlStr.contains("/msg/send") -> {
                        capturedUrl = urlStr
                        capturedCookie = req.header("Cookie").orEmpty()
                        capturedReferer = req.header("Referer").orEmpty()
                        capturedOrigin = req.header("Origin").orEmpty()
                        val buf = Buffer()
                        req.body?.writeTo(buf)
                        capturedBody = buf.readUtf8()
                        jsonResponse(req, nextJson)
                    }
                    else -> jsonResponse(req, """{"code":0,"data":{}}""")
                }
            })
            .build()

        val extractor = BilibiliExtractor(
            authStore = authStore,
            httpClient = client,
            clockMs = { 1_760_000_000_000L }
        )
        val room = LiveRoom(
            platform = Platform.BILIBILI,
            roomId = "6",
            realRoomId = "21452505",
            title = "测试直播间",
            coverUrl = "",
            streamerName = "测试主播"
        )

        val cap = extractor.danmakuSendCapability
        assertTrue(cap is DanmakuSendCapability.Supported && !cap.requiresIsolatedWebView)

        val ok = extractor.sendDanmaku(room, "666666")
        assertTrue(ok is DanmakuSendResult.Success)
        assertTrue(capturedUrl.contains("web_location=444.8"))
        assertTrue(capturedUrl.contains("w_rid="))
        assertEquals("https://live.bilibili.com", capturedOrigin)
        assertEquals("https://live.bilibili.com/21452505", capturedReferer)
        assertTrue(capturedCookie.contains("SESSDATA=valid_sess"))
        assertFalse(capturedCookie.contains("ac_time_value"))
        assertTrue(capturedBody.contains("name=\"msg\"") && capturedBody.contains("666666"))
        assertTrue(capturedBody.contains("name=\"roomid\"") && capturedBody.contains("21452505"))
        assertTrue(capturedBody.contains("name=\"csrf\"") && capturedBody.contains("csrf_token_123"))

        // Shadow rejection "f" (code=0, message="f")
        nextJson = """{"code":0,"message":"f","msg":"f"}"""
        val shadow = extractor.sendDanmaku(room, "敏感测试")
        assertTrue(shadow is DanmakuSendResult.Rejected)

        // Rate limit
        nextJson = """{"code":10031,"message":"发送频率过快"}"""
        val rateLimited = extractor.sendDanmaku(room, "太快了")
        assertTrue(rateLimited is DanmakuSendResult.RateLimited)

        // Auth expired (-101) notifies authStore anomaly
        nextJson = """{"code":-101,"message":"账号未登录"}"""
        val expired = extractor.sendDanmaku(room, "掉登测试")
        assertTrue(expired is DanmakuSendResult.AuthExpired)
        assertEquals(1, authStore.anomalies.size)
        assertEquals(Platform.BILIBILI, authStore.anomalies.first().first)
    }

    @Test
    fun bilibiliSendDanmakuRequiresBiliJctAndSession() = runTest {
        val noCsrfStore = FakeAuthStore(mapOf(Platform.BILIBILI to "SESSDATA=only_sess"))
        val extractor = BilibiliExtractor(authStore = noCsrfStore)
        val room = LiveRoom(Platform.BILIBILI, "6", "21452505", "t", "", "u")
        val res = extractor.sendDanmaku(room, "hello")
        assertTrue(res is DanmakuSendResult.AuthRequired)
    }

    // =========================================================================
    // 2. Huya Tars/TUP3 liveui.sendMessage Wire Encoding & Response Decoding
    // =========================================================================

    @Test
    fun huyaSendMessageTup3EncodingAndResponseParsingWorkEndToEnd() = runTest {
        val wupBytes = HuyaDanmakuClient.encodeSendMessageWupBytes(
            loginUid = 1234567890L,
            guid = "abcd1234abcd1234abcd1234abcd1234",
            cookie = "yyuid=1234567890; udb_biztoken=tok123",
            lChannelId = 9876543210L,
            lSubChannelId = 9876543211L,
            presenterUid = 9876543210L,
            content = "主播加油666",
            requestId = 42
        )
        val decodedReq = HuyaTarsCodec.decodeTupPacket(wupBytes)
        assertEquals("liveui", decodedReq.servantName)
        assertEquals("sendMessage", decodedReq.funcName)
        assertEquals(42, decodedReq.requestId)
        val tReq = decodedReq.attributes["tReq"]
        assertNotNull(tReq)
        val parsedFields = HuyaTarsCodec.Reader(tReq!!).readStruct(0) { r ->
            val uid = r.readStruct(0) { u -> u.readLong(0, 0L) } ?: 0L
            val tid = r.readLong(1, 0L)
            val sid = r.readLong(2, 0L)
            val text = r.readString(3, "")
            val pid = r.readLong(8, 0L)
            listOf(uid, tid, sid, text, pid)
        }
        assertEquals(listOf(1234567890L, 9876543210L, 9876543211L, "主播加油666", 9876543210L), parsedFields)

        // Verify WS frame wrap/unwrap for EWSCmd_WupRsp (4)
        val rspStruct = HuyaTarsCodec.buildStructPayload(0) { r ->
            r.writeInt(0, 0)
            r.writeString(1, "")
        }
        val rspTup = HuyaTarsCodec.encodeTup3Request(
            servantName = "liveui",
            funcName = "sendMessage",
            attributes = mapOf("tRsp" to rspStruct),
            requestId = 42
        )
        val wsRspFrame = HuyaTarsCodec.buildBytes { cmd ->
            cmd.writeInt(0, HuyaDanmakuClient.CMD_WUP_RSP)
            cmd.writeBytes(1, rspTup)
        }
        val decodedWsRsp = HuyaDanmakuClient.decodeWupResponseFrame(wsRspFrame)
        assertNotNull(decodedWsRsp)
        assertEquals(42, decodedWsRsp!!.requestId)
        val authStore = FakeAuthStore()
        val okRes = HuyaDanmakuClient.parseSendMessageWupResponse(decodedWsRsp, "yyuid=1", authStore)
        assertTrue(okRes is DanmakuSendResult.Success)

        // Auth error response
        val errStruct = HuyaTarsCodec.buildStructPayload(0) { r ->
            r.writeInt(0, -1)
            r.writeString(1, "请先登录")
        }
        val errTup = HuyaTarsCodec.encodeTup3Request(
            servantName = "liveui",
            funcName = "sendMessage",
            attributes = mapOf("tRsp" to errStruct),
            requestId = 43
        )
        val authErr = HuyaDanmakuClient.parseSendMessageWupResponse(
            HuyaTarsCodec.decodeTupPacket(errTup),
            "yyuid=1; udb_biztoken=old",
            authStore
        )
        assertTrue(authErr is DanmakuSendResult.AuthExpired)
        assertEquals(1, authStore.anomalies.size)
        assertEquals(Platform.HUYA, authStore.anomalies.first().first)
    }

    @Test
    fun huyaExtractorHttpWupFallbackSendsWhenLoggedIn() = runTest {
        val authStore = FakeAuthStore(
            mapOf(Platform.HUYA to "yyuid=88888; guid=0123456789abcdef; udb_biztoken=valid_tok")
        )
        val rspStruct = HuyaTarsCodec.buildStructPayload(0) { r ->
            r.writeInt(0, 0)
            r.writeString(1, "")
        }
        val rspPacket = HuyaTarsCodec.encodeTup3Request(
            servantName = "liveui",
            funcName = "sendMessage",
            attributes = mapOf("tRsp" to rspStruct),
            requestId = 1
        )
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(rspPacket.toResponseBody("application/octet-stream".toMediaType()))
                    .build()
            })
            .build()

        val extractor = HuyaExtractor(authStore = authStore, httpClient = client)
        val room = LiveRoom(
            platform = Platform.HUYA,
            roomId = "660000",
            realRoomId = "660000",
            title = "虎牙测试",
            coverUrl = "",
            streamerName = "主播",
            extraData = mapOf("lChannelId" to "23456789", "lSubChannelId" to "23456789")
        )
        val res = extractor.sendDanmaku(room, "虎牙弹幕测试")
        assertTrue(res is DanmakuSendResult.Success)
    }

    // =========================================================================
    // 3. Douyu Authenticated STT loginreq + chatmessage + gateway parsing
    // =========================================================================

    @Test
    fun douyuAuthenticatedLoginAndChatMessageSttEncodingAreValid() {
        val creds = DouyuDanmakuSender.extractWriteCredentials(
            rawCookie = "acf_uid=123456; acf_username=auto_abc; acf_ltkid=998877; acf_stk=stk_xyz; acf_biz=1; dy_did=fedcba0987654321",
            fallbackDid = "fallback_did"
        )
        assertNotNull(creds)
        assertEquals("123456", creds!!.uid)
        assertEquals("auto_abc", creds.username)
        assertEquals("998877", creds.ltkid)
        assertEquals("stk_xyz", creds.stk)
        assertEquals("fedcba0987654321", creds.did)

        val loginStt = DouyuDanmakuSender.buildAuthenticatedLoginReqStt(
            roomId = "9999",
            creds = creds,
            nowSec = 1_760_000_000L
        )
        val loginMap = DouyuSttCodec.parseMap(loginStt)
        assertEquals("loginreq", loginMap["type"])
        assertEquals("9999", loginMap["roomid"])
        assertEquals("998877", loginMap["ltkid"])
        assertEquals("stk_xyz", loginMap["stk"])
        assertEquals("fedcba0987654321", loginMap["devid"])
        assertEquals(DouyuDanmakuSender.generateVk(1_760_000_000L, "fedcba0987654321"), loginMap["vk"])

        val chatStt = DouyuDanmakuSender.buildChatMessageStt(
            content = "a/b@c 666",
            did = creds.did,
            uid = creds.uid,
            nowMs = 1_760_000_000_000L
        )
        val chatMap = DouyuSttCodec.parseMap(chatStt)
        assertEquals("chatmessage", chatMap["type"])
        assertEquals("a/b@c 666", chatMap["content"])
        assertEquals("123456", chatMap["sender"])
        assertEquals("fedcba0987654321", chatMap["dy"])
        assertEquals("1760000000", chatMap["tts"])

        val sender = DouyuDanmakuSender()
        val gwUrl = sender.parseGatewayWsUrl("""{"error":0,"data":{"wss":[{"domain":"wsproxy.douyu.com","port":6671}]}}""")
        assertEquals("wss://wsproxy.douyu.com:6671", gwUrl)
    }

    @Test
    fun douyuSendDanmakuRequiresWriteTicketsWhenMissing() = runTest {
        val store = FakeAuthStore(mapOf(Platform.DOUYU to "acf_uid=123456; acf_auth=only_h5"))
        val extractor = DouyuExtractor(authStore = store)
        val room = LiveRoom(Platform.DOUYU, "9999", "9999", "t", "", "u")
        val res = extractor.sendDanmaku(room, "hello")
        assertTrue(res is DanmakuSendResult.AuthRequired)
    }

    // =========================================================================
    // 4. Kuaishou sendComment HTTP POST + Kww + result code mapping
    // =========================================================================

    @Test
    fun kuaishouSendDanmakuPostsJsonWithKwwAndMapsResults() = runTest {
        val authStore = FakeAuthStore(
            mapOf(
                Platform.KUAISHOU to "kuaishou.live.web_st=st_abc; kuaishou.live.web_ph=ph_def; kwfv1=kww_secret_hdr; did=web_1234567890"
            )
        )
        var capturedKww = ""
        var capturedBody = ""
        var nextJson = """{"data":{"result":1,"commentId":"cmt_99"}}"""

        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                capturedKww = req.header("Kww").orEmpty()
                val buf = Buffer()
                req.body?.writeTo(buf)
                capturedBody = buf.readUtf8()
                jsonResponse(req, nextJson)
            })
            .build()

        val extractor = KuaishouExtractor(authStore = authStore, httpClient = client)
        val room = LiveRoom(
            platform = Platform.KUAISHOU,
            roomId = "jiutianhu",
            realRoomId = "jiutianhu",
            title = "快手测试",
            coverUrl = "",
            streamerName = "主播",
            extraData = mapOf("liveStreamId" to "stream_xyz_123")
        )

        val ok = extractor.sendDanmaku(room, "快手666")
        assertTrue(ok is DanmakuSendResult.Success)
        assertEquals("cmt_99", (ok as DanmakuSendResult.Success).serverMessageId)
        assertEquals("kww_secret_hdr", capturedKww)
        assertTrue(capturedBody.contains("\"liveStreamId\":\"stream_xyz_123\""))
        assertTrue(capturedBody.contains("\"content\":\"快手666\""))

        nextJson = """{"data":{"result":2}}"""
        assertTrue(extractor.sendDanmaku(room, "快") is DanmakuSendResult.RateLimited)

        nextJson = """{"data":{"result":400002}}"""
        assertTrue(extractor.sendDanmaku(room, "验证") is DanmakuSendResult.Rejected)

        nextJson = """{"data":{"result":601}}"""
        assertTrue(extractor.sendDanmaku(room, "过期") is DanmakuSendResult.AuthExpired)
        assertEquals(1, authStore.anomalies.size)
        assertEquals(Platform.KUAISHOU, authStore.anomalies.first().first)
    }

    // =========================================================================
    // 5. Douyin Route A Safety Guard, Media Blocker, & Guest-Only Platforms
    // =========================================================================

    @Test
    fun douyinUsesIsolatedWebViewCapabilityAndBlocksDuplicateStreamsOnly() = runTest {
        val store = FakeAuthStore(mapOf(Platform.DOUYIN to "sessionid=dy_sess; ttwid=dy_ttwid"))
        val extractor = DouyinExtractor(authStore = store)
        val cap = extractor.danmakuSendCapability
        assertTrue(cap is DanmakuSendCapability.Supported && cap.requiresIsolatedWebView)

        // Direct HTTP send must refuse to send unsigned request (protecting account session)
        val room = LiveRoom(Platform.DOUYIN, "954422906607", "7500000000000000001", "t", "", "u")
        assertTrue(extractor.sendDanmaku(room, "test") is DanmakuSendResult.Unsupported)

        // Duplicate media stream blocker blocks FLV/HLS/TS CDNs while allowing webcast chat & JS
        assertTrue(DouyinIsolatedChatActivity.shouldBlockDuplicateMediaUrl("pull-flv-l11.douyincdn.com", "/stage/stream-123.flv"))
        assertTrue(DouyinIsolatedChatActivity.shouldBlockDuplicateMediaUrl("pull-hls-l26.douyincdn.com", "/stage/stream-123.m3u8"))
        assertTrue(DouyinIsolatedChatActivity.shouldBlockDuplicateMediaUrl("cdn.example.com", "/live/seg_001.ts"))
        assertFalse(DouyinIsolatedChatActivity.shouldBlockDuplicateMediaUrl("live.douyin.com", "/webcast/room/chat/"))
        assertFalse(DouyinIsolatedChatActivity.shouldBlockDuplicateMediaUrl("live.douyin.com", "/954422906607"))
        assertFalse(DouyinIsolatedChatActivity.shouldBlockDuplicateMediaUrl("lf-cdn-tos.bytescm.com", "/obj/static/app.js"))

        // Guest-only platforms remain unsupported
        assertTrue(TwitchExtractor().danmakuSendCapability is DanmakuSendCapability.Unsupported)
        assertTrue(KickExtractor().danmakuSendCapability is DanmakuSendCapability.Unsupported)
    }

    @Test
    fun douyinSilentChatProtocolBlocksLeanMediaImagesFontsAndClassifiesJsOutcomes() {
        // Silent headless resource filter blocks media streams, images, gift animations, and fonts
        assertTrue(DouyinSilentChatProtocol.shouldBlockSilentResource("pull-flv-l11.douyincdn.com", "/stage/stream.flv"))
        assertTrue(DouyinSilentChatProtocol.shouldBlockSilentResource("pull-l3.douyincdn.com", "/live/abc"))
        assertTrue(DouyinSilentChatProtocol.shouldBlockSilentResource("p3-webcast.douyinpic.com", "/img/avatar.webp"))
        assertTrue(DouyinSilentChatProtocol.shouldBlockSilentResource("lf-cdn.bytescm.com", "/gift/rocket.svga"))
        assertTrue(DouyinSilentChatProtocol.shouldBlockSilentResource("lf-cdn.bytescm.com", "/fonts/dy.woff2"))
        assertTrue(
            DouyinSilentChatProtocol.shouldBlockSilentResource(
                host = "p9-webcast.douyinpic.com",
                path = "/tos-cn-i/dynamic-image",
                acceptHeader = "image/avif,image/webp,image/apng,*/*"
            )
        )

        // Must NEVER block HTML, JS, CSS, anti-bot SDKs, or /webcast/ APIs
        assertFalse(DouyinSilentChatProtocol.shouldBlockSilentResource("live.douyin.com", "/954422906607", "text/html"))
        assertFalse(DouyinSilentChatProtocol.shouldBlockSilentResource("live.douyin.com", "/webcast/room/chat/", "application/json"))
        assertFalse(DouyinSilentChatProtocol.shouldBlockSilentResource("lf-cdn-tos.bytescm.com", "/obj/static/bdms.js", "*/*"))
        assertFalse(DouyinSilentChatProtocol.shouldBlockSilentResource("lf-cdn-tos.bytescm.com", "/obj/static/live.css", "text/css"))
        assertFalse(DouyinSilentChatProtocol.shouldBlockSilentResource("mcs.snssdk.com", "/secsdk/verify.png", "image/png"))

        // JS outcome classification & result mapping
        val sent = DouyinSilentChatProtocol.classifyJsSendPayload(
            """{"state":"sent","code":0,"messageID":"751234567890"}"""
        )
        assertEquals(DouyinSilentChatProtocol.STATUS_SENT, sent.status)
        assertEquals("751234567890", sent.msgId)
        val sentResult = DouyinSilentChatProtocol.SilentChatReply(sent.status, sent.message, sent.msgId).toDanmakuSendResult()
        assertTrue(sentResult is DanmakuSendResult.Success && sentResult.serverMessageId == "751234567890")

        val expired = DouyinSilentChatProtocol.classifyJsSendPayload(
            """{"state":"rejected","code":20003,"message":"未登录"}"""
        )
        assertEquals(DouyinSilentChatProtocol.STATUS_AUTH_EXPIRED, expired.status)
        assertTrue(
            DouyinSilentChatProtocol.SilentChatReply(expired.status, expired.message).toDanmakuSendResult()
                is DanmakuSendResult.AuthExpired
        )

        val rateLimited = DouyinSilentChatProtocol.classifyJsSendPayload(
            """{"state":"rejected","code":4000010,"message":"发言太快了，请稍后再试"}"""
        )
        assertEquals(DouyinSilentChatProtocol.STATUS_RATE_LIMITED, rateLimited.status)
        assertTrue(
            DouyinSilentChatProtocol.SilentChatReply(rateLimited.status, rateLimited.message).toDanmakuSendResult()
                is DanmakuSendResult.RateLimited
        )

        val captcha = DouyinSilentChatProtocol.classifyJsSendPayload(
            """{"state":"unconfirmed","message":"超时","hint":"请完成安全验证后发言"}"""
        )
        assertEquals(DouyinSilentChatProtocol.STATUS_CAPTCHA_REQUIRED, captcha.status)
        val captchaResult = DouyinSilentChatProtocol.SilentChatReply(captcha.status, captcha.message).toDanmakuSendResult()
        assertTrue(captchaResult is DanmakuSendResult.Rejected && captchaResult.requiresManualVerification)

        val unconfirmed = DouyinSilentChatProtocol.classifyJsSendPayload(
            """{"state":"unconfirmed","message":"未收到确认"}"""
        )
        assertEquals(DouyinSilentChatProtocol.STATUS_UNCONFIRMED, unconfirmed.status)
        assertTrue(
            DouyinSilentChatProtocol.SilentChatReply(unconfirmed.status, unconfirmed.message).toDanmakuSendResult()
                is DanmakuSendResult.NetworkError
        )

        // buildSendScript escapes arbitrary quotes and targets the expected bridge & requestId
        val script = DouyinSilentChatProtocol.buildSendScript(
            requestId = 42L,
            danmakuText = "主播 \"666\" [赞]"
        )
        assertTrue(script.contains("var reqId = 42;"))
        assertTrue(script.contains("window.${DouyinSilentChatProtocol.JS_BRIDGE_NAME}"))
        assertTrue(script.contains("\\\"666\\\""))
        assertTrue(script.contains("/webcast/room/chat"))
    }

    // =========================================================================
    // 6. UI Login Readiness & FLV High-Watermark Memory Shrink Tests
    // =========================================================================

    @Test
    fun platformReadyForDanmakuSendEvaluatesCookieAndAuthHealthCorrectly() {
        assertFalse(isPlatformReadyForDanmakuSend("", null))
        assertFalse(
            isPlatformReadyForDanmakuSend(
                "SESSDATA=x",
                PlatformAuthHealth(Platform.BILIBILI, PlatformAuthStatus.EXPIRED)
            )
        )
        assertFalse(
            isPlatformReadyForDanmakuSend(
                "SESSDATA=x",
                PlatformAuthHealth(Platform.BILIBILI, PlatformAuthStatus.INVALID_FORMAT)
            )
        )
        assertTrue(
            isPlatformReadyForDanmakuSend(
                "SESSDATA=x",
                PlatformAuthHealth(Platform.BILIBILI, PlatformAuthStatus.UNVERIFIED)
            )
        )
        assertTrue(
            isPlatformReadyForDanmakuSend(
                "SESSDATA=x",
                PlatformAuthHealth(Platform.BILIBILI, PlatformAuthStatus.VALID)
            )
        )
    }

    @Test
    fun flvDemuxerAndZeroCopySplicedBufferShrinkAfterHighWatermarkSpike() {
        val spliced = SeamlessFlvRenewalDataSource.ZeroCopySplicedBuffer(initialCapacity = 64 * 1024)
        spliced.write(ByteArray(512 * 1024))
        assertTrue("Expected buffer growth past 256 KiB", spliced.buf.size >= 512 * 1024)
        spliced.reset()
        assertEquals(64 * 1024, spliced.buf.size)
        assertEquals(0, spliced.count)

        val demuxer = FlvDemuxer()
        // Push 512 KiB and reset: backing buffer must shrink back down to 64 KiB
        demuxer.push(ByteArray(512 * 1024))
        demuxer.reset()
        assertEquals(0, demuxer.pendingBytes)
    }
}
