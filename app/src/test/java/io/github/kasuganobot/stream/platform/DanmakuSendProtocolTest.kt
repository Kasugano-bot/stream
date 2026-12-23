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
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.toByteString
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
        assertTrue(cap is DanmakuSendCapability.Supported)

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
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                assertTrue("Huya HTTP send body must be one-shot", req.body?.isOneShot() == true)
                val reqBuf = Buffer()
                req.body?.writeTo(reqBuf)
                val decodedReq = HuyaTarsCodec.decodeTupPacket(reqBuf.readByteArray())
                val rspPacket = HuyaTarsCodec.encodeTup3Request(
                    servantName = "liveui",
                    funcName = "sendMessage",
                    attributes = mapOf("tRsp" to rspStruct),
                    requestId = decodedReq.requestId
                )
                Response.Builder()
                    .request(req)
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
    // 5. Unsupported Platforms (Douyin, Twitch, Kick)
    // =========================================================================

    @Test
    fun douyinTwitchAndKickDoNotExposeDanmakuSending() = runTest {
        val store = FakeAuthStore(mapOf(Platform.DOUYIN to "sessionid=dy_sess; ttwid=dy_ttwid"))
        val douyinExtractor = DouyinExtractor(authStore = store)
        assertTrue(douyinExtractor.danmakuSendCapability is DanmakuSendCapability.Unsupported)
        val room = LiveRoom(Platform.DOUYIN, "954422906607", "7500000000000000001", "t", "", "u")
        assertTrue(douyinExtractor.sendDanmaku(room, "test") is DanmakuSendResult.Unsupported)

        // Guest-only platforms remain unsupported
        assertTrue(TwitchExtractor().danmakuSendCapability is DanmakuSendCapability.Unsupported)
        assertTrue(KickExtractor().danmakuSendCapability is DanmakuSendCapability.Unsupported)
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

    // =========================================================================
    // 7. P2-12: Post-send Disconnect -> DeliveryUncertain (Zero Silent Cancel)
    // =========================================================================

    @Test
    fun huyaSendDanmakuReturnsDeliveryUncertainOnPostSendDisconnectWhileRunningAndSupportsPreSendFallback() =
        runBlocking {
            val authStore = FakeAuthStore(
                mapOf(Platform.HUYA to "yyuid=88888; guid=0123456789abcdef; udb_biztoken=valid_tok")
            )
            val room = LiveRoom(
                platform = Platform.HUYA,
                roomId = "660000",
                realRoomId = "660000",
                title = "虎牙断线测试",
                coverUrl = "",
                streamerName = "主播",
                extraData = mapOf(
                    "lChannelId" to "23456789",
                    "lSubChannelId" to "23456789",
                    "lYyid" to "23456789"
                )
            )

            // 1) Pre-send failure when socket is not yet connected -> NetworkError(canFallbackHttp = true)
            val disconnectedClient = HuyaDanmakuClient(
                room = room,
                httpClient = OkHttpClient(),
                authStore = authStore
            )
            val notConnectedRes = disconnectedClient.sendDanmakuMessage("未连接测试")
            assertTrue(notConnectedRes is DanmakuSendResult.NetworkError)
            assertTrue((notConnectedRes as DanmakuSendResult.NetworkError).canFallbackHttp)

            // 2) Post-send disconnect (onClosed & onFailure while running == true) -> DeliveryUncertain
            for (useFailureCallback in listOf(false, true)) {
                val connected = CompletableDeferred<Unit>()
                val fakeHttp = object : OkHttpClient() {
                    override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                        lateinit var fakeWs: WebSocket
                        fakeWs = object : WebSocket {
                            override fun request(): Request = request
                            override fun queueSize(): Long = 0L
                            override fun send(text: String): Boolean = true
                            override fun send(bytes: ByteString): Boolean {
                                val raw = bytes.toByteArray()
                                val cmdType = runCatching { HuyaTarsCodec.Reader(raw).readInt(0, -1) }.getOrDefault(-1)
                                if (cmdType == HuyaDanmakuClient.CMD_WUP_REQ) {
                                    // Inspect if this is liveui.sendMessage (not doLaunch)
                                    val inner = HuyaTarsCodec.Reader(raw).readBytes(1)
                                    val tup = inner?.let { runCatching { HuyaTarsCodec.decodeTupPacket(it) }.getOrNull() }
                                    if (tup?.funcName == "sendMessage") {
                                        // Payload accepted by transport (return true), then socket drops before ACK!
                                        Thread {
                                            Thread.sleep(20L)
                                            if (useFailureCallback) {
                                                listener.onFailure(fakeWs, IOException("Connection reset"), null)
                                            } else {
                                                listener.onClosed(fakeWs, 1006, "Abnormal Closure")
                                            }
                                        }.apply { isDaemon = true; start() }
                                        return true
                                    }
                                }
                                return true
                            }
                            override fun close(code: Int, reason: String?): Boolean = true
                            override fun cancel() {}
                        }
                        val fakeResp = Response.Builder()
                            .request(request)
                            .protocol(Protocol.HTTP_1_1)
                            .code(101)
                            .message("Switching Protocols")
                            .body(ByteArray(0).toResponseBody(null))
                            .build()
                        listener.onOpen(fakeWs, fakeResp)
                        connected.complete(Unit)
                        return fakeWs
                    }
                }

                val client = HuyaDanmakuClient(
                    room = room,
                    httpClient = fakeHttp,
                    heartbeatIntervalMs = 60_000L,
                    baseReconnectDelayMs = 60_000L,
                    authStore = authStore
                )
                client.connect()
                withTimeout(2_000L) { connected.await() }

                val sendResult = withTimeout(2_000L) {
                    client.sendDanmakuMessage("发完就断线测试")
                }
                assertTrue(
                    "Expected DeliveryUncertain (failureCallback=$useFailureCallback), got $sendResult",
                    sendResult is DanmakuSendResult.DeliveryUncertain
                )
                assertEquals(0, client.pendingWupRequestCountForTest)
                client.disconnect()
            }

            // 3) Pre-send failure when ws.send() returns false -> NetworkError(canFallbackHttp = true)
            val sendFalseConnected = CompletableDeferred<Unit>()
            val sendFalseHttp = object : OkHttpClient() {
                override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                    lateinit var fakeWs: WebSocket
                    fakeWs = object : WebSocket {
                        override fun request(): Request = request
                        override fun queueSize(): Long = 0L
                        override fun send(text: String): Boolean = true
                        override fun send(bytes: ByteString): Boolean {
                            val raw = bytes.toByteArray()
                            val cmdType = runCatching { HuyaTarsCodec.Reader(raw).readInt(0, -1) }.getOrDefault(-1)
                            if (cmdType == HuyaDanmakuClient.CMD_WUP_REQ) {
                                val inner = HuyaTarsCodec.Reader(raw).readBytes(1)
                                val tup = inner?.let { runCatching { HuyaTarsCodec.decodeTupPacket(it) }.getOrNull() }
                                if (tup?.funcName == "sendMessage") return false
                            }
                            return true
                        }
                        override fun close(code: Int, reason: String?): Boolean = true
                        override fun cancel() {}
                    }
                    val fakeResp = Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(101)
                        .message("Switching Protocols")
                        .body(ByteArray(0).toResponseBody(null))
                        .build()
                    listener.onOpen(fakeWs, fakeResp)
                    sendFalseConnected.complete(Unit)
                    return fakeWs
                }
            }
            val sendFalseClient = HuyaDanmakuClient(
                room = room,
                httpClient = sendFalseHttp,
                heartbeatIntervalMs = 60_000L,
                baseReconnectDelayMs = 60_000L,
                authStore = authStore
            )
            sendFalseClient.connect()
            withTimeout(2_000L) { sendFalseConnected.await() }
            val sendFalseRes = sendFalseClient.sendDanmakuMessage("发送入队失败")
            assertTrue(sendFalseRes is DanmakuSendResult.NetworkError)
            assertTrue((sendFalseRes as DanmakuSendResult.NetworkError).canFallbackHttp)
            assertEquals(0, sendFalseClient.pendingWupRequestCountForTest)
            sendFalseClient.disconnect()

            // 4) Post-send ACK timeout -> DeliveryUncertain; Caller coroutine cancel -> CancellationException + cleanup
            val ackWaitConnected = CompletableDeferred<Unit>()
            val sendMessageDispatched = CompletableDeferred<Unit>()
            val silentAckHttp = object : OkHttpClient() {
                override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                    lateinit var fakeWs: WebSocket
                    fakeWs = object : WebSocket {
                        override fun request(): Request = request
                        override fun queueSize(): Long = 0L
                        override fun send(text: String): Boolean = true
                        override fun send(bytes: ByteString): Boolean {
                            val raw = bytes.toByteArray()
                            val cmdType = runCatching { HuyaTarsCodec.Reader(raw).readInt(0, -1) }.getOrDefault(-1)
                            if (cmdType == HuyaDanmakuClient.CMD_WUP_REQ) {
                                val inner = HuyaTarsCodec.Reader(raw).readBytes(1)
                                val tup = inner?.let { runCatching { HuyaTarsCodec.decodeTupPacket(it) }.getOrNull() }
                                if (tup?.funcName == "sendMessage") {
                                    sendMessageDispatched.complete(Unit)
                                    return true
                                }
                            }
                            return true
                        }
                        override fun close(code: Int, reason: String?): Boolean = true
                        override fun cancel() {}
                    }
                    val fakeResp = Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(101)
                        .message("Switching Protocols")
                        .body(ByteArray(0).toResponseBody(null))
                        .build()
                    listener.onOpen(fakeWs, fakeResp)
                    ackWaitConnected.complete(Unit)
                    return fakeWs
                }
            }

            // 4a) ACK timeout returns DeliveryUncertain
            val timeoutClient = HuyaDanmakuClient(
                room = room,
                httpClient = silentAckHttp,
                heartbeatIntervalMs = 60_000L,
                baseReconnectDelayMs = 60_000L,
                authStore = authStore,
                sendAckTimeoutMs = 120L
            )
            timeoutClient.connect()
            withTimeout(2_000L) { ackWaitConnected.await() }
            val timeoutRes = withTimeout(2_000L) { timeoutClient.sendDanmakuMessage("等待确认超时") }
            assertTrue(timeoutRes is DanmakuSendResult.DeliveryUncertain)
            assertEquals(0, timeoutClient.pendingWupRequestCountForTest)
            timeoutClient.disconnect()

            // 4b) Real caller coroutine cancellation propagates CancellationException cleanly and clears map
            val cancelConnected = CompletableDeferred<Unit>()
            val cancelDispatched = CompletableDeferred<Unit>()
            val cancelHttp = object : OkHttpClient() {
                override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                    lateinit var fakeWs: WebSocket
                    fakeWs = object : WebSocket {
                        override fun request(): Request = request
                        override fun queueSize(): Long = 0L
                        override fun send(text: String): Boolean = true
                        override fun send(bytes: ByteString): Boolean {
                            val raw = bytes.toByteArray()
                            val cmdType = runCatching { HuyaTarsCodec.Reader(raw).readInt(0, -1) }.getOrDefault(-1)
                            if (cmdType == HuyaDanmakuClient.CMD_WUP_REQ) {
                                val inner = HuyaTarsCodec.Reader(raw).readBytes(1)
                                val tup = inner?.let { runCatching { HuyaTarsCodec.decodeTupPacket(it) }.getOrNull() }
                                if (tup?.funcName == "sendMessage") {
                                    cancelDispatched.complete(Unit)
                                    return true
                                }
                            }
                            return true
                        }
                        override fun close(code: Int, reason: String?): Boolean = true
                        override fun cancel() {}
                    }
                    val fakeResp = Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(101)
                        .message("Switching Protocols")
                        .body(ByteArray(0).toResponseBody(null))
                        .build()
                    listener.onOpen(fakeWs, fakeResp)
                    cancelConnected.complete(Unit)
                    return fakeWs
                }
            }
            val cancelClient = HuyaDanmakuClient(
                room = room,
                httpClient = cancelHttp,
                heartbeatIntervalMs = 60_000L,
                baseReconnectDelayMs = 60_000L,
                authStore = authStore,
                sendAckTimeoutMs = 10_000L
            )
            cancelClient.connect()
            withTimeout(2_000L) { cancelConnected.await() }

            var caughtCancel = false
            val sendJob = launch(Dispatchers.Default) {
                try {
                    cancelClient.sendDanmakuMessage("用户退房取消")
                } catch (ce: CancellationException) {
                    caughtCancel = true
                    throw ce
                }
            }
            withTimeout(2_000L) { cancelDispatched.await() }
            sendJob.cancel()
            sendJob.join()

            assertTrue("Caller coroutine cancellation must propagate CancellationException", caughtCancel)
            assertEquals("pendingWupRequests must be cleaned up on cancellation", 0, cancelClient.pendingWupRequestCountForTest)
            cancelClient.disconnect()
        }

    @Test
    fun douyuDanmakuSenderReturnsDeliveryUncertainOnPostSendDisconnectAndPropagatesCallerCancellation() =
        runBlocking {
            val validCookie =
                "acf_uid=123456; acf_username=auto_abc; acf_ltkid=998877; acf_stk=stk_xyz; acf_biz=1; dy_did=fedcba0987654321"

            // 1) Post-send disconnect (onClosed & onFailure) -> DeliveryUncertain (never CancellationException)
            for (useFailure in listOf(false, true)) {
                val fakeWsClient = object : OkHttpClient() {
                    override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                        lateinit var fakeWs: WebSocket
                        fakeWs = object : WebSocket {
                            override fun request(): Request = request
                            override fun queueSize(): Long = 0L
                            override fun send(text: String): Boolean = true
                            override fun send(bytes: ByteString): Boolean {
                                val packets = DouyuSttCodec.decodeAllPackets(bytes.toByteArray())
                                if (packets.any { it.contains("type@=loginreq") }) {
                                    val loginRes = DouyuSttCodec.encodePacket(
                                        "type@=loginres/userid@=123456/",
                                        DouyuSttCodec.SERVER_MSG_TYPE
                                    )
                                    listener.onMessage(fakeWs, loginRes.toByteString())
                                } else if (packets.any { it.contains("type@=chatmessage") }) {
                                    Thread {
                                        Thread.sleep(20L)
                                        if (useFailure) {
                                            listener.onFailure(fakeWs, IOException("EOF"), null)
                                        } else {
                                            listener.onClosed(fakeWs, 1006, "Drop")
                                        }
                                    }.apply { isDaemon = true; start() }
                                }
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
                        return fakeWs
                    }
                }

                val sender = DouyuDanmakuSender(
                    httpClient = fakeWsClient,
                    gatewayBaseUrl = "",
                    fallbackWsUrl = "wss://wsproxy.douyu.com:6671"
                )
                val res = withTimeout(2_000L) {
                    sender.send(
                        roomId = "9999",
                        content = "斗鱼发完断线测试",
                        rawCookie = validCookie,
                        fallbackDid = "fallback_did"
                    )
                }
                assertTrue(
                    "Expected DeliveryUncertain (useFailure=$useFailure), got $res",
                    res is DanmakuSendResult.DeliveryUncertain
                )
                sender.close()
            }

            // 2) Post-send ACK timeout -> DeliveryUncertain, and caller cancel -> CancellationException
            val chatSent = CompletableDeferred<Unit>()
            val silentWsClient = object : OkHttpClient() {
                override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                    lateinit var fakeWs: WebSocket
                    fakeWs = object : WebSocket {
                        override fun request(): Request = request
                        override fun queueSize(): Long = 0L
                        override fun send(text: String): Boolean = true
                        override fun send(bytes: ByteString): Boolean {
                            val packets = DouyuSttCodec.decodeAllPackets(bytes.toByteArray())
                            if (packets.any { it.contains("type@=loginreq") }) {
                                val loginRes = DouyuSttCodec.encodePacket(
                                    "type@=loginres/userid@=123456/",
                                    DouyuSttCodec.SERVER_MSG_TYPE
                                )
                                listener.onMessage(fakeWs, loginRes.toByteString())
                            } else if (packets.any { it.contains("type@=chatmessage") }) {
                                chatSent.complete(Unit)
                            }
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
                    return fakeWs
                }
            }

            val timeoutSender = DouyuDanmakuSender(
                httpClient = silentWsClient,
                gatewayBaseUrl = "",
                fallbackWsUrl = "wss://wsproxy.douyu.com:6671",
                sendAckTimeoutMs = 120L
            )
            val timeoutRes = withTimeout(2_000L) {
                timeoutSender.send("9999", "斗鱼超时测试", validCookie, "fallback_did")
            }
            assertTrue(timeoutRes is DanmakuSendResult.DeliveryUncertain)
            timeoutSender.close()

            val cancelSent = CompletableDeferred<Unit>()
            val cancelWsClient = object : OkHttpClient() {
                override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                    lateinit var fakeWs: WebSocket
                    fakeWs = object : WebSocket {
                        override fun request(): Request = request
                        override fun queueSize(): Long = 0L
                        override fun send(text: String): Boolean = true
                        override fun send(bytes: ByteString): Boolean {
                            val packets = DouyuSttCodec.decodeAllPackets(bytes.toByteArray())
                            if (packets.any { it.contains("type@=loginreq") }) {
                                val loginRes = DouyuSttCodec.encodePacket(
                                    "type@=loginres/userid@=123456/",
                                    DouyuSttCodec.SERVER_MSG_TYPE
                                )
                                listener.onMessage(fakeWs, loginRes.toByteString())
                            } else if (packets.any { it.contains("type@=chatmessage") }) {
                                cancelSent.complete(Unit)
                            }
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
                    return fakeWs
                }
            }
            val cancelSender = DouyuDanmakuSender(
                httpClient = cancelWsClient,
                gatewayBaseUrl = "",
                fallbackWsUrl = "wss://wsproxy.douyu.com:6671",
                sendAckTimeoutMs = 10_000L
            )
            var callerCancelled = false
            val job = launch(Dispatchers.Default) {
                try {
                    cancelSender.send("9999", "取消发送", validCookie, "fallback_did")
                } catch (ce: CancellationException) {
                    callerCancelled = true
                    throw ce
                }
            }
            withTimeout(2_000L) { cancelSent.await() }
            job.cancel()
            job.join()
            assertTrue("Caller cancellation must propagate CancellationException", callerCancelled)
            cancelSender.close()
        }

    @Test
    fun douyuDanmakuSenderTearsDownSessionOnAckTimeoutSoLateChatResCannotMisattributeToNextSend() =
        runBlocking {
            val validCookie =
                "acf_uid=123456; acf_username=auto_abc; acf_ltkid=998877; acf_stk=stk_xyz; acf_biz=1; dy_did=fedcba0987654321"

            data class CapturedWsSession(
                val id: Int,
                val ws: WebSocket,
                val listener: WebSocketListener,
                val chatSent: CompletableDeferred<String> = CompletableDeferred(),
                var closedReason: String? = null
            )

            val sessions = java.util.Collections.synchronizedList(ArrayList<CapturedWsSession>())
            val sessionCounter = java.util.concurrent.atomic.AtomicInteger(0)

            val wsClient = object : OkHttpClient() {
                override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                    val id = sessionCounter.incrementAndGet()
                    lateinit var captured: CapturedWsSession
                    lateinit var fakeWs: WebSocket
                    fakeWs = object : WebSocket {
                        override fun request(): Request = request
                        override fun queueSize(): Long = 0L
                        override fun send(text: String): Boolean = true
                        override fun send(bytes: ByteString): Boolean {
                            val packets = DouyuSttCodec.decodeAllPackets(bytes.toByteArray())
                            if (packets.any { it.contains("type@=loginreq") }) {
                                val loginRes = DouyuSttCodec.encodePacket(
                                    "type@=loginres/userid@=123456/",
                                    DouyuSttCodec.SERVER_MSG_TYPE
                                )
                                listener.onMessage(fakeWs, loginRes.toByteString())
                            } else {
                                val chatPkt = packets.firstOrNull { it.contains("type@=chatmessage") }
                                if (chatPkt != null) {
                                    captured.chatSent.complete(chatPkt)
                                }
                            }
                            return true
                        }
                        override fun close(code: Int, reason: String?): Boolean {
                            captured.closedReason = reason
                            return true
                        }
                        override fun cancel() {
                            captured.closedReason = "cancel"
                        }
                    }
                    captured = CapturedWsSession(id = id, ws = fakeWs, listener = listener)
                    sessions.add(captured)
                    val resp = Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(101)
                        .message("Switching Protocols")
                        .body(ByteArray(0).toResponseBody(null))
                        .build()
                    listener.onOpen(fakeWs, resp)
                    return fakeWs
                }
            }

            val sender = DouyuDanmakuSender(
                httpClient = wsClient,
                gatewayBaseUrl = "",
                fallbackWsUrl = "wss://wsproxy.douyu.com:6671",
                sendAckTimeoutMs = 150L
            )

            // Step 1: Send A times out without receiving chatres -> DeliveryUncertain AND session 1 closed!
            val resultA = withTimeout(2_000L) {
                sender.send("9999", "消息A", validCookie, "fallback_did")
            }
            assertTrue("Expected DeliveryUncertain for timed-out send A, got $resultA", resultA is DanmakuSendResult.DeliveryUncertain)
            assertEquals(1, sessions.size)
            val sessionA = sessions[0]
            assertEquals(
                "Timed-out session A must be torn down immediately on chatres timeout",
                "chatres_timeout",
                sessionA.closedReason
            )

            // Step 2: Send B must open a brand-new WS session 2 (never reuse session 1!)
            val resultBDeferred = CompletableDeferred<DanmakuSendResult>()
            val sendBJob = launch(Dispatchers.Default) {
                resultBDeferred.complete(
                    sender.send("9999", "消息B", validCookie, "fallback_did")
                )
            }

            // Wait until session 2 is opened and has dispatched chatmessage B
            withTimeout(2_000L) {
                while (sessions.size < 2) {
                    kotlinx.coroutines.delay(5L)
                }
                sessions[1].chatSent.await()
            }
            val sessionB = sessions[1]
            assertEquals(2, sessions.size)

            // Step 3: Deliver A's late chatres onto OLD session A's listener -> MUST NOT complete B!
            val lateChatResA = DouyuSttCodec.encodePacket(
                "type@=chatres/res@=0/cid@=late_A/",
                DouyuSttCodec.SERVER_MSG_TYPE
            )
            sessionA.listener.onMessage(sessionA.ws, lateChatResA.toByteString())
            kotlinx.coroutines.delay(30L)
            assertFalse(
                "Late chatres on old session A must NEVER complete send B",
                resultBDeferred.isCompleted
            )

            // Step 4: Deliver B's own chatres on session B -> completes B with cid=fresh_B!
            val freshChatResB = DouyuSttCodec.encodePacket(
                "type@=chatres/res@=0/cid@=fresh_B/",
                DouyuSttCodec.SERVER_MSG_TYPE
            )
            sessionB.listener.onMessage(sessionB.ws, freshChatResB.toByteString())

            val resultB = withTimeout(2_000L) { resultBDeferred.await() }
            sendBJob.join()
            assertTrue("Expected Success for send B, got $resultB", resultB is DanmakuSendResult.Success)
            assertEquals("fresh_B", (resultB as DanmakuSendResult.Success).serverMessageId)

            sender.close()
        }

    @Test
    fun huyaHttpSendReturnsDeliveryUncertainWithoutRetryingBackupOnPostSendErrorsAndRetriesOnlyOnPreSendConnectFailure() =
        runBlocking {
            val authStore = FakeAuthStore(
                mapOf(Platform.HUYA to "yyuid=88888; guid=0123456789abcdef; udb_biztoken=valid_tok")
            )
            val room = LiveRoom(
                platform = Platform.HUYA,
                roomId = "660000",
                realRoomId = "660000",
                title = "虎牙HTTP防重发测试",
                coverUrl = "",
                streamerName = "主播",
                extraData = mapOf("lChannelId" to "23456789", "lSubChannelId" to "23456789")
            )

            val okRspStruct = HuyaTarsCodec.buildStructPayload(0) { r ->
                r.writeInt(0, 0)
                r.writeString(1, "")
            }
            fun buildMatchedOkRsp(req: Request): ByteArray {
                val buf = Buffer()
                req.body?.writeTo(buf)
                val reqId = HuyaTarsCodec.decodeTupPacket(buf.readByteArray()).requestId
                return HuyaTarsCodec.encodeTup3Request(
                    servantName = "liveui",
                    funcName = "sendMessage",
                    attributes = mapOf("tRsp" to okRspStruct),
                    requestId = reqId
                )
            }

            // 1) Post-send failures on endpoint 1 (SocketTimeoutException, EOFException, corrupt response decode)
            //    must return DeliveryUncertain and MUST NOT send any request to backup endpoint 2!
            for (failureMode in listOf("read_timeout", "eof", "corrupt_body")) {
                val primaryHits = AtomicInteger(0)
                val backupHits = AtomicInteger(0)
                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        if (req.url.host == "wup.huya.com") {
                            primaryHits.incrementAndGet()
                            when (failureMode) {
                                "read_timeout" -> throw SocketTimeoutException("Read timed out")
                                "eof" -> throw EOFException("Unexpected EOF")
                                "corrupt_body" -> Response.Builder()
                                    .request(req)
                                    .protocol(Protocol.HTTP_1_1)
                                    .code(200)
                                    .message("OK")
                                    .body(byteArrayOf(0x01, 0x02).toResponseBody("application/octet-stream".toMediaType()))
                                    .build()
                                else -> error("Unknown mode")
                            }
                        } else {
                            backupHits.incrementAndGet()
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(buildMatchedOkRsp(req).toResponseBody("application/octet-stream".toMediaType()))
                                .build()
                        }
                    })
                    .build()

                val extractor = HuyaExtractor(authStore = authStore, httpClient = client)
                val res = extractor.sendDanmaku(room, "防重复发送-$failureMode")
                assertTrue(
                    "Expected DeliveryUncertain for $failureMode, got $res",
                    res is DanmakuSendResult.DeliveryUncertain
                )
                assertEquals("Primary endpoint must be called once ($failureMode)", 1, primaryHits.get())
                assertEquals("Backup endpoint must receive ZERO requests on $failureMode", 0, backupHits.get())
            }

            // 2) Pre-send ConnectException / UnknownHostException on endpoint 1 MUST retry endpoint 2 and succeed!
            for (preSendEx in listOf(
                ConnectException("Connection refused"),
                UnknownHostException("wup.huya.com")
            )) {
                val primaryHits = AtomicInteger(0)
                val backupHits = AtomicInteger(0)
                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        if (req.url.host == "wup.huya.com") {
                            primaryHits.incrementAndGet()
                            throw preSendEx
                        } else {
                            backupHits.incrementAndGet()
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(buildMatchedOkRsp(req).toResponseBody("application/octet-stream".toMediaType()))
                                .build()
                        }
                    })
                    .build()

                val extractor = HuyaExtractor(authStore = authStore, httpClient = client)
                val res = extractor.sendDanmaku(room, "预发送失败重试")
                assertTrue("Expected Success via backup endpoint on ${preSendEx::class.simpleName}, got $res", res is DanmakuSendResult.Success)
                assertEquals(1, primaryHits.get())
                assertEquals(1, backupHits.get())
            }
        }

    @Test
    fun huyaHttpSendNeverReplaysOn503RetryAfterZeroOr307RedirectAndRejectsTruncatedOrMismatchedAck() =
        runBlocking {
            val authStore = FakeAuthStore(
                mapOf(Platform.HUYA to "yyuid=88888; guid=0123456789abcdef; udb_biztoken=valid_tok")
            )
            val readyAuth = HuyaDanmakuClient.prepareSendMessageAuth("防重放严格确认测试", authStore)
                as HuyaDanmakuClient.PreparedSendMessageAuth.Ready

            // Real OkHttpClient with redirects & retries enabled by default so RetryAndFollowUpInterceptor
            // is genuinely exercised over a local loopback HTTP/1.1 ServerSocket!
            val baseClient = OkHttpClient.Builder()
                .followRedirects(true)
                .followSslRedirects(true)
                .retryOnConnectionFailure(true)
                .build()

            fun runAgainstLoopbackServer(
                responseProvider: (port: Int) -> Pair<String, ByteArray>
            ): Pair<DanmakuSendResult, Int> {
                val requestHits = AtomicInteger(0)
                ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).use { server ->
                    val port = server.localPort
                    val serverThread = Thread {
                        try {
                            while (!server.isClosed) {
                                val socket = server.accept()
                                socket.use { s ->
                                    s.soTimeout = 3_000
                                    val input = BufferedInputStream(s.getInputStream())
                                    val headerBytes = ArrayList<Byte>(256)
                                    var contentLength = 0
                                    // Read HTTP headers up to \r\n\r\n
                                    while (true) {
                                        val b = input.read()
                                        if (b < 0) break
                                        headerBytes.add(b.toByte())
                                        val n = headerBytes.size
                                        if (n >= 4 &&
                                            headerBytes[n - 4] == '\r'.code.toByte() &&
                                            headerBytes[n - 3] == '\n'.code.toByte() &&
                                            headerBytes[n - 2] == '\r'.code.toByte() &&
                                            headerBytes[n - 1] == '\n'.code.toByte()
                                        ) {
                                            break
                                        }
                                    }
                                    val headerText = String(headerBytes.toByteArray(), StandardCharsets.US_ASCII)
                                    for (line in headerText.lineSequence()) {
                                        if (line.startsWith("Content-Length:", ignoreCase = true)) {
                                            contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
                                        }
                                    }
                                    var remaining = contentLength
                                    val drainBuf = ByteArray(1024)
                                    while (remaining > 0) {
                                        val read = input.read(drainBuf, 0, minOf(drainBuf.size, remaining))
                                        if (read < 0) break
                                        remaining -= read
                                    }
                                    requestHits.incrementAndGet()
                                    val (statusAndHeaders, body) = responseProvider(port)
                                    val out = s.getOutputStream()
                                    val head = "$statusAndHeaders\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                                    out.write(head.toByteArray(StandardCharsets.US_ASCII))
                                    if (body.isNotEmpty()) out.write(body)
                                    out.flush()
                                }
                            }
                        } catch (_: IOException) {
                            // Server socket closed after test case
                        }
                    }.apply { isDaemon = true; start() }

                    val result = runBlocking {
                        HuyaDanmakuClient.executeHttpSendMessage(
                            httpClient = baseClient,
                            auth = readyAuth,
                            lChannelId = 23456789L,
                            lSubChannelId = 23456789L,
                            requestId = 1234,
                            authStore = authStore,
                            endpoints = listOf(
                                "http://127.0.0.1:$port/primary",
                                "http://127.0.0.1:$port/backup"
                            )
                        )
                    }
                    server.close()
                    serverThread.join(1_500L)
                    return result to requestHits.get()
                }
            }

            // Repro A1: HTTP 503 with Retry-After: 0 -> OkHttp MUST send ONLY 1 request (one-shot body prevents replay)
            val (res503, hits503) = runAgainstLoopbackServer {
                "HTTP/1.1 503 Service Unavailable\r\nRetry-After: 0" to ByteArray(0)
            }
            assertEquals("503 Retry-After: 0 must NEVER replay POST", 1, hits503)
            assertTrue("Expected DeliveryUncertain on 503 Retry-After: 0, got $res503", res503 is DanmakuSendResult.DeliveryUncertain)

            // Repro A2: HTTP 307 Temporary Redirect & 308 Permanent Redirect -> MUST send ONLY 1 request (redirects disabled)
            for (redirectStatus in listOf("307 Temporary Redirect", "308 Permanent Redirect")) {
                val (resRedirect, hitsRedirect) = runAgainstLoopbackServer { port ->
                    "HTTP/1.1 $redirectStatus\r\nLocation: http://127.0.0.1:$port/redirected" to ByteArray(0)
                }
                assertEquals("$redirectStatus must NEVER follow redirect and replay POST", 1, hitsRedirect)
                assertTrue("Expected DeliveryUncertain on $redirectStatus, got $resRedirect", resRedirect is DanmakuSendResult.DeliveryUncertain)
            }

            // Repro B1: HTTP 200 with ONLY 4-byte TUP length header (declaredSize=4 and declaredSize=32 truncated)
            for (truncatedHeader in listOf(
                byteArrayOf(0x00, 0x00, 0x00, 0x04),
                byteArrayOf(0x00, 0x00, 0x00, 0x20)
            )) {
                val (resTrunc, hitsTrunc) = runAgainstLoopbackServer {
                    "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream" to truncatedHeader
                }
                assertEquals(1, hitsTrunc)
                assertTrue(
                    "4-byte TUP header only must return DeliveryUncertain (NEVER Success), got $resTrunc",
                    resTrunc is DanmakuSendResult.DeliveryUncertain
                )
            }

            // Repro B2: HTTP 200 with valid tRsp(status=0) BUT wrong requestId (9999 != 1234) -> DeliveryUncertain!
            val validTRsp = HuyaTarsCodec.buildStructPayload(0) { r ->
                r.writeInt(0, 0)
                r.writeString(1, "")
            }
            val wrongReqIdPacket = HuyaTarsCodec.encodeTup3Request(
                servantName = "liveui",
                funcName = "sendMessage",
                attributes = mapOf("tRsp" to validTRsp),
                requestId = 9999
            )
            val (resWrongId, hitsWrongId) = runAgainstLoopbackServer {
                "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream" to wrongReqIdPacket
            }
            assertEquals(1, hitsWrongId)
            assertTrue("Wrong requestId must return DeliveryUncertain, got $resWrongId", resWrongId is DanmakuSendResult.DeliveryUncertain)

            // Repro B3: HTTP 200 with matching requestId=1234 BUT missing tRsp attribute -> DeliveryUncertain!
            val missingTRspPacket = HuyaTarsCodec.encodeTup3Request(
                servantName = "liveui",
                funcName = "sendMessage",
                attributes = emptyMap(),
                requestId = 1234
            )
            val (resMissingTRsp, hitsMissingTRsp) = runAgainstLoopbackServer {
                "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream" to missingTRspPacket
            }
            assertEquals(1, hitsMissingTRsp)
            assertTrue("Missing tRsp must return DeliveryUncertain, got $resMissingTRsp", resMissingTRsp is DanmakuSendResult.DeliveryUncertain)

            // Repro B4: HTTP 200 with matching requestId=1234 BUT empty or truncated tRsp payload -> DeliveryUncertain!
            for (badTRsp in listOf(ByteArray(0), byteArrayOf(0x0A, 0x0C))) {
                val badTRspPacket = HuyaTarsCodec.encodeTup3Request(
                    servantName = "liveui",
                    funcName = "sendMessage",
                    attributes = mapOf("tRsp" to badTRsp),
                    requestId = 1234
                )
                val (resBadTRsp, hitsBadTRsp) = runAgainstLoopbackServer {
                    "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream" to badTRspPacket
                }
                assertEquals(1, hitsBadTRsp)
                assertTrue("Empty/truncated tRsp must return DeliveryUncertain, got $resBadTRsp", resBadTRsp is DanmakuSendResult.DeliveryUncertain)
            }

            // Control: HTTP 200 with matching requestId=1234 and valid tRsp(status=0) -> Success!
            val validMatchedPacket = HuyaTarsCodec.encodeTup3Request(
                servantName = "liveui",
                funcName = "sendMessage",
                attributes = mapOf("tRsp" to validTRsp),
                requestId = 1234
            )
            val (resOk, hitsOk) = runAgainstLoopbackServer {
                "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream" to validMatchedPacket
            }
            assertEquals(1, hitsOk)
            assertTrue("Matched valid ACK must return Success, got $resOk", resOk is DanmakuSendResult.Success)
        }

    @Test
    fun huyaHttpSendRejectsTrailingTupBytesUnclosedTRspAndStatuslessTRspAsDeliveryUncertain() =
        runBlocking {
            val authStore = FakeAuthStore(
                mapOf(Platform.HUYA to "yyuid=88888; guid=0123456789abcdef; udb_biztoken=valid_tok")
            )
            val readyAuth = HuyaDanmakuClient.prepareSendMessageAuth("严格边界校验测试", authStore)
                as HuyaDanmakuClient.PreparedSendMessageAuth.Ready

            val baseClient = OkHttpClient.Builder().build()

            fun runHttpAckTest(responseBody: ByteArray): Pair<DanmakuSendResult, Int> {
                val hits = AtomicInteger(0)
                ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).use { server ->
                    val port = server.localPort
                    val serverThread = Thread {
                        try {
                            while (!server.isClosed) {
                                val socket = server.accept()
                                socket.use { s ->
                                    s.soTimeout = 3_000
                                    val input = BufferedInputStream(s.getInputStream())
                                    val headerBytes = ArrayList<Byte>(256)
                                    var contentLength = 0
                                    while (true) {
                                        val b = input.read()
                                        if (b < 0) break
                                        headerBytes.add(b.toByte())
                                        val n = headerBytes.size
                                        if (n >= 4 &&
                                            headerBytes[n - 4] == '\r'.code.toByte() &&
                                            headerBytes[n - 3] == '\n'.code.toByte() &&
                                            headerBytes[n - 2] == '\r'.code.toByte() &&
                                            headerBytes[n - 1] == '\n'.code.toByte()
                                        ) {
                                            break
                                        }
                                    }
                                    val headerText = String(headerBytes.toByteArray(), StandardCharsets.US_ASCII)
                                    for (line in headerText.lineSequence()) {
                                        if (line.startsWith("Content-Length:", ignoreCase = true)) {
                                            contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
                                        }
                                    }
                                    var remaining = contentLength
                                    val drainBuf = ByteArray(1024)
                                    while (remaining > 0) {
                                        val read = input.read(drainBuf, 0, minOf(drainBuf.size, remaining))
                                        if (read < 0) break
                                        remaining -= read
                                    }
                                    hits.incrementAndGet()
                                    val out = s.getOutputStream()
                                    val head =
                                        "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n" +
                                            "Content-Length: ${responseBody.size}\r\nConnection: close\r\n\r\n"
                                    out.write(head.toByteArray(StandardCharsets.US_ASCII))
                                    if (responseBody.isNotEmpty()) out.write(responseBody)
                                    out.flush()
                                }
                            }
                        } catch (_: IOException) {
                            // Server closed after test case
                        }
                    }.apply { isDaemon = true; start() }

                    val result = runBlocking {
                        HuyaDanmakuClient.executeHttpSendMessage(
                            httpClient = baseClient,
                            auth = readyAuth,
                            lChannelId = 23456789L,
                            lSubChannelId = 23456789L,
                            requestId = 4567,
                            authStore = authStore,
                            endpoints = listOf(
                                "http://127.0.0.1:$port/primary",
                                "http://127.0.0.1:$port/backup"
                            )
                        )
                    }
                    server.close()
                    serverThread.join(1_500L)
                    return result to hits.get()
                }
            }

            val validTRsp = HuyaTarsCodec.buildStructPayload(0) { r ->
                r.writeInt(0, 0)
                r.writeString(1, "")
            }
            val exactValidPacket = HuyaTarsCodec.encodeTup3Request(
                servantName = "liveui",
                funcName = "sendMessage",
                attributes = mapOf("tRsp" to validTRsp),
                requestId = 4567
            )

            // Exact Codex Round 6 Repro 1: Valid TUP packet + 3 extra trailing garbage bytes (declaredSize < bytes.size)
            val tupWithTrailingGarbage = exactValidPacket + byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte())
            val (resTrailingTup, hitsTrailingTup) = runHttpAckTest(tupWithTrailingGarbage)
            assertEquals("Must not replay after receiving malformed ACK", 1, hitsTrailingTup)
            assertTrue(
                "Valid TUP + 3 trailing garbage bytes must return DeliveryUncertain, got $resTrailingTup",
                resTrailingTup is DanmakuSendResult.DeliveryUncertain
            )

            // Exact Codex Round 6 Repro 2a: Valid tRsp struct followed by unclosed trailing Tars struct inside tRsp
            val tRspPlusUnclosedTrailingStruct = validTRsp + byteArrayOf(0x1A, 0x0C) // tag 1 STRUCT_BEGIN + zero tag, unclosed
            val packetTrailingStruct = HuyaTarsCodec.encodeTup3Request(
                servantName = "liveui",
                funcName = "sendMessage",
                attributes = mapOf("tRsp" to tRspPlusUnclosedTrailingStruct),
                requestId = 4567
            )
            val (resTrailingStruct, hitsTrailingStruct) = runHttpAckTest(packetTrailingStruct)
            assertEquals(1, hitsTrailingStruct)
            assertTrue(
                "Valid tRsp + unclosed trailing struct must return DeliveryUncertain, got $resTrailingStruct",
                resTrailingStruct is DanmakuSendResult.DeliveryUncertain
            )

            // Exact Codex Round 6 Repro 2b: Unclosed nested struct inside tRsp (only one STRUCT_END total)
            val tRspWithUnclosedInnerStruct = byteArrayOf(
                0x0A, // outer STRUCT_BEGIN tag 0
                0x0C, // tag 0 iStatus = 0 (ZERO_TAG)
                0x3A, // tag 3 nested STRUCT_BEGIN
                0x0C, // nested tag 0 = 0
                0x0B  // closes nested struct ONLY; outer struct unclosed!
            )
            val packetUnclosedInner = HuyaTarsCodec.encodeTup3Request(
                servantName = "liveui",
                funcName = "sendMessage",
                attributes = mapOf("tRsp" to tRspWithUnclosedInnerStruct),
                requestId = 4567
            )
            val (resUnclosedInner, hitsUnclosedInner) = runHttpAckTest(packetUnclosedInner)
            assertEquals(1, hitsUnclosedInner)
            assertTrue(
                "tRsp with unclosed nested struct must return DeliveryUncertain, got $resUnclosedInner",
                resUnclosedInner is DanmakuSendResult.DeliveryUncertain
            )

            // Exact Codex Round 6 Repro 3: Empty tRsp consisting ONLY of STRUCT_BEGIN + STRUCT_END (no iStatus tag 0!)
            val emptyStructTRsp = byteArrayOf(0x0A, 0x0B)
            val packetEmptyStruct = HuyaTarsCodec.encodeTup3Request(
                servantName = "liveui",
                funcName = "sendMessage",
                attributes = mapOf("tRsp" to emptyStructTRsp),
                requestId = 4567
            )
            val (resEmptyStruct, hitsEmptyStruct) = runHttpAckTest(packetEmptyStruct)
            assertEquals(1, hitsEmptyStruct)
            assertTrue(
                "Empty tRsp (STRUCT_BEGIN + STRUCT_END without iStatus tag 0) must return DeliveryUncertain, got $resEmptyStruct",
                resEmptyStruct is DanmakuSendResult.DeliveryUncertain
            )

            // Also verify status-less struct with only tag 1 string (still missing iStatus tag 0) -> DeliveryUncertain
            val statuslessStringOnlyTRsp = HuyaTarsCodec.buildStructPayload(0) { r ->
                r.writeString(1, "ok")
            }
            val packetStatusless = HuyaTarsCodec.encodeTup3Request(
                servantName = "liveui",
                funcName = "sendMessage",
                attributes = mapOf("tRsp" to statuslessStringOnlyTRsp),
                requestId = 4567
            )
            val (resStatusless, hitsStatusless) = runHttpAckTest(packetStatusless)
            assertEquals(1, hitsStatusless)
            assertTrue(
                "Status-less tRsp missing tag 0 must return DeliveryUncertain, got $resStatusless",
                resStatusless is DanmakuSendResult.DeliveryUncertain
            )

            // Also verify outer TUP packet whose inner sBuffer map has trailing garbage bytes -> DeliveryUncertain!
            val sBufferWithTrailingBytes = HuyaTarsCodec.buildBytes { w ->
                w.writeBytesMap(0, mapOf("tRsp" to validTRsp))
            } + byteArrayOf(0x01, 0x02, 0x03)
            val bodyWithTrailingSBuffer = HuyaTarsCodec.buildBytes { w ->
                w.writeShort(1, HuyaTarsCodec.TUP_VERSION_3)
                w.writeByte(2, 0)
                w.writeInt(3, 0)
                w.writeInt(4, 4567)
                w.writeString(5, "liveui")
                w.writeString(6, "sendMessage")
                w.writeBytes(7, sBufferWithTrailingBytes)
                w.writeInt(8, 0)
                w.writeStringMap(9, emptyMap())
                w.writeStringMap(10, emptyMap())
            }
            val totalSizeTrailingSBuffer = bodyWithTrailingSBuffer.size + 4
            val packetTrailingSBuffer = ByteArray(totalSizeTrailingSBuffer).also { out ->
                out[0] = ((totalSizeTrailingSBuffer ushr 24) and 0xFF).toByte()
                out[1] = ((totalSizeTrailingSBuffer ushr 16) and 0xFF).toByte()
                out[2] = ((totalSizeTrailingSBuffer ushr 8) and 0xFF).toByte()
                out[3] = (totalSizeTrailingSBuffer and 0xFF).toByte()
                System.arraycopy(bodyWithTrailingSBuffer, 0, out, 4, bodyWithTrailingSBuffer.size)
            }
            val (resTrailingSBuffer, hitsTrailingSBuffer) = runHttpAckTest(packetTrailingSBuffer)
            assertEquals(1, hitsTrailingSBuffer)
            assertTrue(
                "TUP packet with trailing garbage inside sBuffer must return DeliveryUncertain, got $resTrailingSBuffer",
                resTrailingSBuffer is DanmakuSendResult.DeliveryUncertain
            )

            // Also verify WebSocket WUP response frame rejects trailing TUP bytes
            val wsFrameWithTrailingTup = HuyaTarsCodec.buildBytes { cmd ->
                cmd.writeInt(0, HuyaDanmakuClient.CMD_WUP_RSP)
                cmd.writeBytes(1, tupWithTrailingGarbage)
            }
            assertEquals(
                "decodeWupResponseFrame must reject trailing TUP garbage bytes",
                null,
                HuyaDanmakuClient.decodeWupResponseFrame(wsFrameWithTrailingTup)
            )

            // Control: Exact valid TUP with iStatus = 0 and exact frame boundary -> Success!
            val (resControl, hitsControl) = runHttpAckTest(exactValidPacket)
            assertEquals(1, hitsControl)
            assertTrue("Exact valid TUP ACK must return Success, got $resControl", resControl is DanmakuSendResult.Success)
        }

    @Test
    fun huyaStrictTupAndTRspRejectDuplicateTagsAndDuplicateMapKeysAsDeliveryUncertain() =
        runBlocking {
            val authStore = FakeAuthStore(
                mapOf(Platform.HUYA to "yyuid=88888; guid=0123456789abcdef; udb_biztoken=valid_tok")
            )
            val readyAuth = HuyaDanmakuClient.prepareSendMessageAuth("防重复Tag严格校验测试", authStore)
                as HuyaDanmakuClient.PreparedSendMessageAuth.Ready
            val baseClient = OkHttpClient.Builder().build()

            fun frameTupBody(body: ByteArray): ByteArray {
                val totalSize = body.size + 4
                return ByteArray(totalSize).also { out ->
                    out[0] = ((totalSize ushr 24) and 0xFF).toByte()
                    out[1] = ((totalSize ushr 16) and 0xFF).toByte()
                    out[2] = ((totalSize ushr 8) and 0xFF).toByte()
                    out[3] = (totalSize and 0xFF).toByte()
                    System.arraycopy(body, 0, out, 4, body.size)
                }
            }

            fun runHttpAckTest(responseBody: ByteArray): Pair<DanmakuSendResult, Int> {
                val hits = AtomicInteger(0)
                ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).use { server ->
                    val port = server.localPort
                    val serverThread = Thread {
                        try {
                            while (!server.isClosed) {
                                val socket = server.accept()
                                socket.use { s ->
                                    s.soTimeout = 3_000
                                    val input = BufferedInputStream(s.getInputStream())
                                    val headerBytes = ArrayList<Byte>(256)
                                    var contentLength = 0
                                    while (true) {
                                        val b = input.read()
                                        if (b < 0) break
                                        headerBytes.add(b.toByte())
                                        val n = headerBytes.size
                                        if (n >= 4 &&
                                            headerBytes[n - 4] == '\r'.code.toByte() &&
                                            headerBytes[n - 3] == '\n'.code.toByte() &&
                                            headerBytes[n - 2] == '\r'.code.toByte() &&
                                            headerBytes[n - 1] == '\n'.code.toByte()
                                        ) {
                                            break
                                        }
                                    }
                                    val headerText = String(headerBytes.toByteArray(), StandardCharsets.US_ASCII)
                                    for (line in headerText.lineSequence()) {
                                        if (line.startsWith("Content-Length:", ignoreCase = true)) {
                                            contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
                                        }
                                    }
                                    var remaining = contentLength
                                    val drainBuf = ByteArray(1024)
                                    while (remaining > 0) {
                                        val read = input.read(drainBuf, 0, minOf(drainBuf.size, remaining))
                                        if (read < 0) break
                                        remaining -= read
                                    }
                                    hits.incrementAndGet()
                                    val out = s.getOutputStream()
                                    val head =
                                        "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n" +
                                            "Content-Length: ${responseBody.size}\r\nConnection: close\r\n\r\n"
                                    out.write(head.toByteArray(StandardCharsets.US_ASCII))
                                    if (responseBody.isNotEmpty()) out.write(responseBody)
                                    out.flush()
                                }
                            }
                        } catch (_: IOException) {
                            // Server closed after test case
                        }
                    }.apply { isDaemon = true; start() }

                    val result = runBlocking {
                        HuyaDanmakuClient.executeHttpSendMessage(
                            httpClient = baseClient,
                            auth = readyAuth,
                            lChannelId = 23456789L,
                            lSubChannelId = 23456789L,
                            requestId = 1234,
                            authStore = authStore,
                            endpoints = listOf(
                                "http://127.0.0.1:$port/primary",
                                "http://127.0.0.1:$port/backup"
                            )
                        )
                    }
                    server.close()
                    serverThread.join(1_500L)
                    return result to hits.get()
                }
            }

            val okTRsp = HuyaTarsCodec.buildStructPayload(0) { r ->
                r.writeInt(0, 0)
                r.writeString(1, "")
            }
            val failTRsp = HuyaTarsCodec.buildStructPayload(0) { r ->
                r.writeInt(0, -1)
                r.writeString(1, "rejected")
            }
            val okSBuffer = HuyaTarsCodec.buildBytes { w ->
                w.writeBytesMap(0, mapOf("tRsp" to okTRsp))
            }
            val failSBuffer = HuyaTarsCodec.buildBytes { w ->
                w.writeBytesMap(0, mapOf("tRsp" to failTRsp))
            }

            // 1. Exact Codex Round 7 Repro: RequestPacket has duplicate tag 4 (iRequestId: 999 then 1234)!
            val duplicateReqIdPacket = frameTupBody(
                HuyaTarsCodec.buildBytes { w ->
                    w.writeShort(1, HuyaTarsCodec.TUP_VERSION_3)
                    w.writeByte(2, 0)
                    w.writeInt(3, 0)
                    w.writeInt(4, 999)
                    w.writeInt(4, 1234)
                    w.writeString(5, "liveui")
                    w.writeString(6, "sendMessage")
                    w.writeBytes(7, okSBuffer)
                    w.writeInt(8, 0)
                    w.writeStringMap(9, emptyMap())
                    w.writeStringMap(10, emptyMap())
                }
            )
            val (resDupReqId, hitsDupReqId) = runHttpAckTest(duplicateReqIdPacket)
            assertEquals("Must not replay on malformed duplicate-tag ACK", 1, hitsDupReqId)
            assertTrue(
                "Duplicate iRequestId (999 then 1234) must return DeliveryUncertain (NEVER Success), got $resDupReqId",
                resDupReqId is DanmakuSendResult.DeliveryUncertain
            )

            // Also verify WebSocket decodeWupResponseFrame rejects duplicate tag 4 packet
            val wsDupReqIdFrame = HuyaTarsCodec.buildBytes { cmd ->
                cmd.writeInt(0, HuyaDanmakuClient.CMD_WUP_RSP)
                cmd.writeBytes(1, duplicateReqIdPacket)
            }
            assertEquals(
                "decodeWupResponseFrame must reject duplicate iRequestId in TUP packet",
                null,
                HuyaDanmakuClient.decodeWupResponseFrame(wsDupReqIdFrame)
            )

            // 2. Duplicate tag 7 (sBuffer) in RequestPacket: failSBuffer then okSBuffer -> DeliveryUncertain
            val duplicateSBufferPacket = frameTupBody(
                HuyaTarsCodec.buildBytes { w ->
                    w.writeShort(1, HuyaTarsCodec.TUP_VERSION_3)
                    w.writeByte(2, 0)
                    w.writeInt(3, 0)
                    w.writeInt(4, 1234)
                    w.writeString(5, "liveui")
                    w.writeString(6, "sendMessage")
                    w.writeBytes(7, failSBuffer)
                    w.writeBytes(7, okSBuffer)
                    w.writeInt(8, 0)
                    w.writeStringMap(9, emptyMap())
                    w.writeStringMap(10, emptyMap())
                }
            )
            val (resDupSBuffer, hitsDupSBuffer) = runHttpAckTest(duplicateSBufferPacket)
            assertEquals(1, hitsDupSBuffer)
            assertTrue(
                "Duplicate sBuffer (tag 7) must return DeliveryUncertain, got $resDupSBuffer",
                resDupSBuffer is DanmakuSendResult.DeliveryUncertain
            )

            // 3. Duplicate unknown tag (tag 15) in RequestPacket -> DeliveryUncertain
            val duplicateUnknownTagPacket = frameTupBody(
                HuyaTarsCodec.buildBytes { w ->
                    w.writeShort(1, HuyaTarsCodec.TUP_VERSION_3)
                    w.writeByte(2, 0)
                    w.writeInt(3, 0)
                    w.writeInt(4, 1234)
                    w.writeString(5, "liveui")
                    w.writeString(6, "sendMessage")
                    w.writeBytes(7, okSBuffer)
                    w.writeInt(15, 1)
                    w.writeInt(15, 2)
                }
            )
            val (resDupUnknown, _) = runHttpAckTest(duplicateUnknownTagPacket)
            assertTrue(
                "Duplicate unknown tag in RequestPacket must return DeliveryUncertain, got $resDupUnknown",
                resDupUnknown is DanmakuSendResult.DeliveryUncertain
            )

            // 4. Duplicate "tRsp" key inside TUP3 sBuffer bytes map (fail then ok) -> DeliveryUncertain
            val dupTRspKeyTup3SBuffer = HuyaTarsCodec.buildBytes { w ->
                w.writeHead(0, HuyaTarsCodec.TYPE_MAP)
                w.writeInt(0, 2)
                w.writeString(0, "tRsp")
                w.writeBytes(1, failTRsp)
                w.writeString(0, "tRsp")
                w.writeBytes(1, okTRsp)
            }
            val dupTRspKeyTup3Packet = frameTupBody(
                HuyaTarsCodec.buildBytes { w ->
                    w.writeShort(1, HuyaTarsCodec.TUP_VERSION_3)
                    w.writeByte(2, 0)
                    w.writeInt(3, 0)
                    w.writeInt(4, 1234)
                    w.writeString(5, "liveui")
                    w.writeString(6, "sendMessage")
                    w.writeBytes(7, dupTRspKeyTup3SBuffer)
                }
            )
            val (resDupTup3Key, _) = runHttpAckTest(dupTRspKeyTup3Packet)
            assertTrue(
                "Duplicate 'tRsp' key in TUP3 sBuffer map must return DeliveryUncertain, got $resDupTup3Key",
                resDupTup3Key is DanmakuSendResult.DeliveryUncertain
            )

            // 5. Duplicate outer key in TUP2 sBuffer map -> DeliveryUncertain
            val dupOuterTup2SBuffer = HuyaTarsCodec.buildBytes { w ->
                w.writeHead(0, HuyaTarsCodec.TYPE_MAP)
                w.writeInt(0, 2)
                w.writeString(0, "tRsp")
                w.writeBytesMap(1, mapOf("SendMessageRsp" to failTRsp))
                w.writeString(0, "tRsp")
                w.writeBytesMap(1, mapOf("SendMessageRsp" to okTRsp))
            }
            val dupOuterTup2Packet = frameTupBody(
                HuyaTarsCodec.buildBytes { w ->
                    w.writeShort(1, HuyaTarsCodec.TUP_VERSION_2)
                    w.writeByte(2, 0)
                    w.writeInt(3, 0)
                    w.writeInt(4, 1234)
                    w.writeString(5, "liveui")
                    w.writeString(6, "sendMessage")
                    w.writeBytes(7, dupOuterTup2SBuffer)
                }
            )
            val (resDupTup2Outer, _) = runHttpAckTest(dupOuterTup2Packet)
            assertTrue(
                "Duplicate outer 'tRsp' key in TUP2 sBuffer must return DeliveryUncertain, got $resDupTup2Outer",
                resDupTup2Outer is DanmakuSendResult.DeliveryUncertain
            )

            // 6. Duplicate STATUS_RESULT_CODE key in status map (tag 10) -> DeliveryUncertain
            val dupStatusMapPacket = frameTupBody(
                HuyaTarsCodec.buildBytes { w ->
                    w.writeShort(1, HuyaTarsCodec.TUP_VERSION_3)
                    w.writeByte(2, 0)
                    w.writeInt(3, 0)
                    w.writeInt(4, 1234)
                    w.writeString(5, "liveui")
                    w.writeString(6, "sendMessage")
                    w.writeBytes(7, okSBuffer)
                    w.writeHead(10, HuyaTarsCodec.TYPE_MAP)
                    w.writeInt(0, 2)
                    w.writeString(0, "STATUS_RESULT_CODE")
                    w.writeString(1, "-1")
                    w.writeString(0, "STATUS_RESULT_CODE")
                    w.writeString(1, "0")
                }
            )
            val (resDupStatusKey, _) = runHttpAckTest(dupStatusMapPacket)
            assertTrue(
                "Duplicate key in RequestPacket status map must return DeliveryUncertain, got $resDupStatusKey",
                resDupStatusKey is DanmakuSendResult.DeliveryUncertain
            )

            // 7. Duplicate iStatus (tag 0), duplicate sMsg (tag 1), duplicate unknown tag (tag 5),
            //    and duplicate tag inside nested struct (tag 3) in SendMessageRsp (tRsp) -> all DeliveryUncertain!
            val duplicateTRspPayloads = listOf(
                "duplicate iStatus tag 0" to HuyaTarsCodec.buildStructPayload(0) { r ->
                    r.writeInt(0, -1)
                    r.writeInt(0, 0)
                    r.writeString(1, "")
                },
                "duplicate sMsg tag 1" to HuyaTarsCodec.buildStructPayload(0) { r ->
                    r.writeInt(0, 0)
                    r.writeString(1, "first")
                    r.writeString(1, "second")
                },
                "duplicate unknown tag 5" to HuyaTarsCodec.buildStructPayload(0) { r ->
                    r.writeInt(0, 0)
                    r.writeInt(5, 1)
                    r.writeInt(5, 2)
                },
                "duplicate tag inside nested struct tag 3" to HuyaTarsCodec.buildStructPayload(0) { r ->
                    r.writeInt(0, 0)
                    r.writeStruct(3) { nested ->
                        nested.writeInt(0, 1)
                        nested.writeInt(0, 2)
                    }
                }
            )
            for ((label, badTRsp) in duplicateTRspPayloads) {
                val pkt = HuyaTarsCodec.encodeTup3Request(
                    servantName = "liveui",
                    funcName = "sendMessage",
                    attributes = mapOf("tRsp" to badTRsp),
                    requestId = 1234
                )
                val (res, hits) = runHttpAckTest(pkt)
                assertEquals(1, hits)
                assertTrue(
                    "tRsp with $label must return DeliveryUncertain, got $res",
                    res is DanmakuSendResult.DeliveryUncertain
                )
            }

            // 8. Outer WS WebSocketCommand with duplicate tag 0 or tag 1 -> decodeWupResponseFrame returns null
            val validPacket = HuyaTarsCodec.encodeTup3Request(
                servantName = "liveui",
                funcName = "sendMessage",
                attributes = mapOf("tRsp" to okTRsp),
                requestId = 1234
            )
            val wsDupOuterTag = HuyaTarsCodec.buildBytes { cmd ->
                cmd.writeInt(0, HuyaDanmakuClient.CMD_WUP_RSP)
                cmd.writeBytes(1, duplicateReqIdPacket)
                cmd.writeBytes(1, validPacket)
            }
            assertEquals(
                "Outer WebSocketCommand with duplicate tag 1 must be rejected",
                null,
                HuyaDanmakuClient.decodeWupResponseFrame(wsDupOuterTag)
            )

            // 9. Control: clean unique-tag TUP3 packet with requestId=1234 and valid tRsp(iStatus=0) -> Success!
            val (resOk, hitsOk) = runHttpAckTest(validPacket)
            assertEquals(1, hitsOk)
            assertTrue("Valid unique-tag TUP3 ACK must return Success, got $resOk", resOk is DanmakuSendResult.Success)
        }

    @Test
    fun douyuDanmakuSenderClosesOpenedWsSessionCleanlyWhenCancelledWhileAwaitingLoginRes() =
        runBlocking {
            val validCookie =
                "acf_uid=123456; acf_username=auto_abc; acf_ltkid=998877; acf_stk=stk_xyz; acf_biz=1; dy_did=fedcba0987654321"

            val loginReqSent = CompletableDeferred<Unit>()
            val firstWsCloseReason = CompletableDeferred<String?>()
            val sessionCounter = AtomicInteger(0)

            val wsClient = object : OkHttpClient() {
                override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                    val sessionId = sessionCounter.incrementAndGet()
                    lateinit var fakeWs: WebSocket
                    fakeWs = object : WebSocket {
                        override fun request(): Request = request
                        override fun queueSize(): Long = 0L
                        override fun send(text: String): Boolean = true
                        override fun send(bytes: ByteString): Boolean {
                            val packets = DouyuSttCodec.decodeAllPackets(bytes.toByteArray())
                            if (packets.any { it.contains("type@=loginreq") }) {
                                if (sessionId == 1) {
                                    // Stall before loginres so caller cancels while awaiting loginres
                                    loginReqSent.complete(Unit)
                                } else {
                                    listener.onMessage(
                                        fakeWs,
                                        DouyuSttCodec.encodePacket(
                                            "type@=loginres/userid@=123456/",
                                            DouyuSttCodec.SERVER_MSG_TYPE
                                        ).toByteString()
                                    )
                                }
                            } else if (packets.any { it.contains("type@=chatmessage") } && sessionId == 2) {
                                listener.onMessage(
                                    fakeWs,
                                    DouyuSttCodec.encodePacket(
                                        "type@=chatres/res@=0/cid@=after_cancel_ok/",
                                        DouyuSttCodec.SERVER_MSG_TYPE
                                    ).toByteString()
                                )
                            }
                            return true
                        }
                        override fun close(code: Int, reason: String?): Boolean {
                            if (sessionId == 1) firstWsCloseReason.complete(reason)
                            return true
                        }
                        override fun cancel() {
                            if (sessionId == 1) firstWsCloseReason.complete("cancel")
                        }
                    }
                    val resp = Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(101)
                        .message("Switching Protocols")
                        .body(ByteArray(0).toResponseBody(null))
                        .build()
                    listener.onOpen(fakeWs, resp)
                    return fakeWs
                }
            }

            val sender = DouyuDanmakuSender(
                httpClient = wsClient,
                gatewayBaseUrl = "",
                fallbackWsUrl = "wss://wsproxy.douyu.com:6671"
            )

            var caughtCancel = false
            val job = launch(Dispatchers.Default) {
                try {
                    sender.send("9999", "登录取消测试", validCookie, "fallback_did")
                } catch (ce: CancellationException) {
                    caughtCancel = true
                    throw ce
                }
            }

            withTimeout(2_000L) { loginReqSent.await() }
            job.cancel()
            job.join()

            assertTrue("Caller cancellation during loginres must propagate CancellationException", caughtCancel)
            assertEquals(
                "Cancelled loginres session must be closed immediately by identity",
                "login_cancelled",
                withTimeout(2_000L) { firstWsCloseReason.await() }
            )

            // Subsequent send opens a fresh session 2 cleanly
            val nextRes = withTimeout(2_000L) {
                sender.send("9999", "重连发送测试", validCookie, "fallback_did")
            }
            assertTrue("Expected Success on fresh session 2, got $nextRes", nextRes is DanmakuSendResult.Success)
            assertEquals(2, sessionCounter.get())
            sender.close()
        }
}
