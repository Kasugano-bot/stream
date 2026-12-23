package io.github.kasuganobot.stream.platform.bilibili

import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.DanmakuType
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.StreamFormat
import io.github.kasuganobot.stream.core.platform.PlatformAuthStore
import io.github.kasuganobot.stream.core.platform.QrLoginSession
import io.github.kasuganobot.stream.core.platform.QrPollStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.DeflaterOutputStream

class BilibiliSignerAndProtocolUnitTest {
    @Test
    fun protocolHeartbeatDoesNotCompeteWithTransportPing() {
        val api = OkHttpClient.Builder().pingInterval(25, java.util.concurrent.TimeUnit.SECONDS).build()
        val ws = BilibiliDanmakuClient.heartbeatClient(api)
        assertEquals(25_000, api.pingIntervalMillis)
        assertEquals(0, ws.pingIntervalMillis)
        assertTrue(api.dispatcher === ws.dispatcher)
        assertTrue(ws === BilibiliDanmakuClient.heartbeatClient(ws))
        assertFalse(BilibiliDanmakuClient.isHeartbeatStale(30_300))
        assertFalse(BilibiliDanmakuClient.isHeartbeatStale(59_999))
        assertTrue(BilibiliDanmakuClient.isHeartbeatStale(60_000))
        assertTrue(BilibiliDanmakuClient.isHeartbeatStale(95_000))
    }

    @Test
    fun rawHevcDoesNotDisplaceSameTierAvcOnSameHost() {
        val host = "https://d1--cn-gotcha01.bilivideo.com"
        val hevc = BilibiliExtractor.RawPlayUrlEntry("$host/live.flv", host, "http_stream", "flv", "hevc", 10000)
        val avc = hevc.copy(url = "$host/live_bluray.flv", codecName = "avc")
        val sorted = BilibiliExtractor.buildRankedCandidates(listOf(hevc, avc), emptyMap(), 10000)
        assertEquals(listOf("avc", "hevc"), sorted.map { it.line.videoCodec })
        assertEquals(avc.url, sorted.first().url)
    }

    @Test
    fun `wbi mixin key and official signature vector match specification`() {
        assertEquals(64, BilibiliSigner.MIXIN_KEY_ENC_TAB.size)
        assertEquals(64, BilibiliSigner.MIXIN_KEY_ENC_TAB.toSet().size)

        val imgKey = BilibiliSigner.extractWbiKeyFromUrl(
            "https://i0.hdslb.com/bfs/wbi/7cd084941338484aae1ad9425b84077c.png"
        )
        val subKey = BilibiliSigner.extractWbiKeyFromUrl(
            "https://i0.hdslb.com/bfs/wbi/4932caff0ff746eab6f01bf08b70ac45.png?x=1"
        )
        assertEquals("7cd084941338484aae1ad9425b84077c", imgKey)
        assertEquals("4932caff0ff746eab6f01bf08b70ac45", subKey)

        val mixinKey = BilibiliSigner.computeMixinKey(imgKey, subKey)
        assertEquals("ea1db124af3c7062474693fa704f4ff8", mixinKey)

        // Deterministic WBI signature vector:
        // md5("bar=514&baz=1919810&foo=114&wts=1702204169ea1db124af3c7062474693fa704f4ff8")
        //   == "6149fdadf571698ca7e6a567265cd0ee"
        val query = BilibiliSigner.buildWbiSignedQuery(
            params = mapOf(
                "foo" to "114",
                "bar" to "514",
                "baz" to "1919810"
            ),
            imgKey = imgKey,
            subKey = subKey,
            wtsEpochSec = 1702204169L
        )
        assertEquals(
            "bar=514&baz=1919810&foo=114&wts=1702204169&w_rid=6149fdadf571698ca7e6a567265cd0ee",
            query
        )
    }

    @Test
    fun `resolvePlayableStream caps playinfo fetches at 2 calls and QR poll saves cookie to authStore`() = runBlocking {
        val playInfoCalls = AtomicInteger(0)
        val storedCookies = MutableStateFlow<Map<Platform, String>>(
            mapOf(Platform.BILIBILI to "buvid3=B3-PRE; buvid4=B4-PRE")
        )
        val fakeStore = object : PlatformAuthStore {
            override val cookiesFlow: StateFlow<Map<Platform, String>> = storedCookies
            override fun getCookie(platform: Platform): String = storedCookies.value[platform].orEmpty()
            override suspend fun setCookie(platform: Platform, cookie: String) {
                storedCookies.value = storedCookies.value + (platform to cookie)
            }
            override suspend fun clearCookie(platform: Platform) {
                storedCookies.value = storedCookies.value - platform
            }
        }

        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/getRoomPlayInfo") -> {
                        playInfoCalls.incrementAndGet()
                        // Verify WBI-signed getRoomPlayInfo parameters
                        assertEquals("444.8", req.url.queryParameter("web_location"))
                        assertNotNull("getRoomPlayInfo must carry WBI w_rid", req.url.queryParameter("w_rid"))
                        assertNotNull("getRoomPlayInfo must carry WBI wts", req.url.queryParameter("wts"))
                        val reqQn = req.url.queryParameter("qn")?.toIntOrNull() ?: 10000
                        // Simulate room only supporting [10000, 250, 150]; requesting 400 initially returns 10000,
                        // triggering single clean fallback fetch for qn=250 (nearest <= 400).
                        val returnedQn = if (reqQn == 250) 250 else 10000
                        val json = """
                            {
                              "code": 0,
                              "data": {
                                "room_id": 7734200,
                                "live_status": 1,
                                "playurl_info": {
                                  "playurl": {
                                    "current_qn": $returnedQn,
                                    "g_qn_desc": [
                                      {"qn": 10000, "desc": "原画"},
                                      {"qn": 250, "desc": "超清"},
                                      {"qn": 150, "desc": "高清"}
                                    ],
                                    "stream": [
                                      {
                                        "protocol_name": "http_stream",
                                        "format": [
                                          {
                                            "format_name": "flv",
                                            "codec": [
                                              {
                                                "codec_name": "avc",
                                                "current_qn": $returnedQn,
                                                "accept_qn": [10000, 250, 150],
                                                "base_url": "/live-bvc/test_$returnedQn.flv",
                                                "url_info": [
                                                  {"host": "https://xy1.mcdn.bilivideo.cn", "extra": "?expires=1900000000"},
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
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(json.toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                    path.endsWith("/qrcode/poll") -> {
                        val json = """
                            {
                              "code": 0,
                              "data": {
                                "code": 0,
                                "message": "",
                                "url": "https://passport.biligame.com/crossDomain?DedeUserID=987654321&sid=sid_ok"
                              }
                            }
                        """.trimIndent()
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .addHeader("Set-Cookie", "SESSDATA=sess_abc; Path=/; Domain=.bilibili.com; HttpOnly")
                            .addHeader("Set-Cookie", "bili_jct=csrf_def; Path=/; Domain=.bilibili.com")
                            .addHeader("Set-Cookie", "DedeUserID=987654321; Path=/; Domain=.bilibili.com")
                            .body(json.toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                    path.endsWith("/x/web-interface/nav") -> {
                        val json = """{"code":0,"data":{"isLogin":true,"uname":"测试大会员"}}"""
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(json.toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                    else -> error("Unexpected mock path: $path")
                }
            }
            .build()

        val extractor = BilibiliExtractor(authStore = fakeStore, httpClient = mockClient)

        val stream = extractor.resolvePlayableStream(roomId = "6", preferredQualityId = "400").getOrThrow()
        assertEquals("Expected at most 2 getRoomPlayInfo calls", 2, playInfoCalls.get())
        assertEquals("250", stream.currentQuality.id)
        assertTrue(stream.url.startsWith("https://d1--cn-gotcha08.bilivideo.com/live-bvc/test_250.flv"))
        assertEquals(1900000000L, stream.expiresAtEpochSec)

        val pollStatus = extractor.pollQrLoginSession(
            QrLoginSession(Platform.BILIBILI, "https://passport.bilibili.com/qr", "key_123")
        ).getOrThrow()
        assertTrue(pollStatus is QrPollStatus.Success)
        val success = pollStatus as QrPollStatus.Success
        assertEquals("测试大会员", success.userSummary)
        assertEquals(987654321L, extractor.getLoggedInUid())
        assertTrue(fakeStore.getCookie(Platform.BILIBILI).contains("SESSDATA=sess_abc"))
    }

    @Test
    fun `wbiEncode strips forbidden punctuation and applies uppercase RFC3986 encoding`() {
        val raw = "Hello! 'World' (2026)* 英雄~_.-"
        val encoded = BilibiliSigner.wbiEncode(raw)
        assertFalse(encoded.contains("!"))
        assertFalse(encoded.contains("'"))
        assertFalse(encoded.contains("("))
        assertFalse(encoded.contains(")"))
        assertFalse(encoded.contains("*"))
        assertFalse(encoded.contains("+"))
        assertEquals("Hello%20World%202026%20%E8%8B%B1%E9%9B%84~_.-", encoded)
    }

    @Test
    fun `accessId HTML extraction and JWT buvid claim decoding work accurately`() {
        val jwtPayload = """{"spm_id":"444.253","buvid":"762CA514-TEST-BUVID-INFOC","ttl":86400}"""
        val encodedPayload = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(jwtPayload.toByteArray(Charsets.UTF_8))
        val fakeJwt = "eyJhbGciOiJSUzI1NiJ9.$encodedPayload.signaturePart123"
        val html = """<script>window.__NEPTUNE_IS_MY_WAIFU__={"access_id": "$fakeJwt", "other": 1}</script>"""

        val extractedId = BilibiliSigner.extractAccessIdFromHtml(html)
        assertEquals(fakeJwt, extractedId)
        assertEquals(
            "762CA514-TEST-BUVID-INFOC",
            BilibiliSigner.extractBuvidFromAccessIdJwt(extractedId!!)
        )
    }

    @Test
    fun `cookie helper extracts DedeUserID merges buvid and parses QR Set-Cookie headers`() {
        assertEquals(0L, BilibiliCookieHelper.extractDedeUserId(""))
        assertEquals(0L, BilibiliCookieHelper.extractDedeUserId("buvid3=abc;"))

        val setCookies = listOf(
            "SESSDATA=sess_token_xyz%2C123; Path=/; Domain=bilibili.com; Max-Age=15552000; HttpOnly; Secure",
            "bili_jct=csrf_token_987; Path=/; Domain=.bilibili.com",
            "DedeUserID=349311083912; Path=/; Domain=.bilibili.com",
            "DedeUserID__ckMd5=deadbeef1234; Path=/; Domain=.bilibili.com",
            "other_tracker=ignore_me; Path=/; Domain=example.org"
        )
        val callbackUrl =
            "https://passport.biligame.com/x/passport-login/web/crossDomain?DedeUserID=349311083912&sid=sid_from_query_555"

        val qrCookie = BilibiliCookieHelper.extractQrLoginCookie(
            setCookieHeaders = setCookies,
            callbackUrl = callbackUrl,
            existingBuvid3 = "B3-UUID-1",
            existingBuvid4 = "B4-UUID-2"
        )
        assertTrue(BilibiliCookieHelper.hasLoginSession(qrCookie))
        assertEquals(349311083912L, BilibiliCookieHelper.extractDedeUserId(qrCookie))
        assertEquals("sid_from_query_555", BilibiliCookieHelper.extractCookieValue(qrCookie, "sid"))
        assertEquals("B3-UUID-1", BilibiliCookieHelper.extractCookieValue(qrCookie, "buvid3"))
        assertEquals("B4-UUID-2", BilibiliCookieHelper.extractCookieValue(qrCookie, "buvid4"))
        assertEquals(null, BilibiliCookieHelper.extractCookieValue(qrCookie, "other_tracker"))

        val overridden = BilibiliCookieHelper.mergeCookieHeader(
            authCookie = qrCookie,
            buvid3 = "FALLBACK-B3",
            buvid4 = "FALLBACK-B4",
            overrideBuvid3 = "JWT-BOUND-B3"
        )
        assertEquals("JWT-BOUND-B3", BilibiliCookieHelper.extractCookieValue(overridden, "buvid3"))
        assertEquals(349311083912L, BilibiliCookieHelper.extractDedeUserId(overridden))
    }

    @Test
    fun `CDN host scoring ranks Tier-1 d1--cn-gotcha and cn-gotcha highest and demotes mcdn last`() {
        val headers = mapOf("Referer" to "https://live.bilibili.com/7734200")
        val rawEntries = listOf(
            BilibiliExtractor.RawPlayUrlEntry(
                url = "https://xy118x202.mcdn.bilivideo.cn:4483/live-bvc/123/live_1.flv?expires=1800000000",
                host = "https://xy118x202.mcdn.bilivideo.cn:4483",
                protocolName = "http_stream",
                formatName = "flv",
                codecName = "avc",
                currentQn = 10000
            ),
            BilibiliExtractor.RawPlayUrlEntry(
                url = "https://upos-sz-live.bilivideo.com/live-bvc/123/live_1.flv?expires=1800000000",
                host = "https://upos-sz-live.bilivideo.com",
                protocolName = "http_stream",
                formatName = "flv",
                codecName = "avc",
                currentQn = 10000
            ),
            BilibiliExtractor.RawPlayUrlEntry(
                url = "https://d1--cn-gotcha209.bilivideo.com/live-bvc/123/live_1/index.m3u8?expires=1800000000",
                host = "https://d1--cn-gotcha209.bilivideo.com",
                protocolName = "http_hls",
                formatName = "fmp4",
                codecName = "avc",
                currentQn = 10000
            ),
            BilibiliExtractor.RawPlayUrlEntry(
                url = "https://cn-gotcha04.bilivideo.com/live-bvc/123/live_1.flv?expires=1800000000",
                host = "https://cn-gotcha04.bilivideo.com",
                protocolName = "http_stream",
                formatName = "flv",
                codecName = "avc",
                currentQn = 10000
            ),
            BilibiliExtractor.RawPlayUrlEntry(
                url = "https://d1--cn-gotcha08.bilivideo.com/live-bvc/123/live_1.flv?expires=1800000000",
                host = "https://d1--cn-gotcha08.bilivideo.com",
                protocolName = "http_stream",
                formatName = "flv",
                codecName = "avc",
                currentQn = 10000
            )
        )

        val candidates = BilibiliExtractor.buildRankedCandidates(rawEntries, headers)
        assertEquals(5, candidates.size)

        // First two are d1--cn-gotcha08 FLV and d1--cn-gotcha209 HLS fMP4, third is cn-gotcha04, last is mcdn
        assertEquals("d1--cn-gotcha08.bilivideo.com", candidates[0].line.cdnTag)
        assertEquals(StreamFormat.FLV, candidates[0].format)
        assertEquals("线路 1 · 主干 FLV", candidates[0].line.name)

        assertEquals("d1--cn-gotcha209.bilivideo.com", candidates[1].line.cdnTag)
        assertEquals(StreamFormat.HLS, candidates[1].format)
        assertEquals("线路 2 · 主干 HLS fMP4", candidates[1].line.name)

        assertEquals("cn-gotcha04.bilivideo.com", candidates[2].line.cdnTag)
        assertEquals("upos-sz-live.bilivideo.com", candidates[3].line.cdnTag)

        assertTrue(candidates.last().line.cdnTag.contains("mcdn"))
        assertTrue(candidates.last().line.name.contains("P2P"))
    }

    @Test
    fun `16-byte binary framing encodes auth join and decodes popularity plus Zlib sub-packets`() {
        val joinPacket = BilibiliDanmakuCodec.encodeJoinPacket(
            uid = 12345678L,
            realRoomId = 7734200L,
            token = "tok_abc",
            buvid = "BUVID-XYZ",
            protover = 3
        )
        val unpackedJoin = BilibiliDanmakuCodec.unpackPackets(joinPacket)
        assertEquals(1, unpackedJoin.size)
        assertEquals(BilibiliDanmakuCodec.OP_AUTH_JOIN, unpackedJoin[0].operation)
        val joinJson = BilibiliJson.parseObject(String(unpackedJoin[0].body, Charsets.UTF_8))
        assertEquals(12345678L, joinJson.long("uid"))
        assertEquals(7734200L, joinJson.long("roomid"))
        assertEquals(3, joinJson.int("protover"))
        assertEquals("BUVID-XYZ", joinJson.str("buvid"))
        assertEquals("web", joinJson.str("platform"))
        assertEquals(2, joinJson.int("type"))
        assertEquals("tok_abc", joinJson.str("key"))

        // op=3 popularity (4-byte Big-Endian 520_131)
        val popBody = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(520_131).array()
        val popFrame = BilibiliDanmakuCodec.encodePacket(
            operation = BilibiliDanmakuCodec.OP_HEARTBEAT_REPLY,
            payload = popBody,
            protocolVersion = BilibiliDanmakuCodec.PROTO_VER_CONTROL
        )
        val popEvent = BilibiliDanmakuCodec.decodePacketToEvent(BilibiliDanmakuCodec.unpackPackets(popFrame).single())
        assertEquals(DanmakuEvent.Popularity(520_131L), popEvent)

        // op=5 protover=2 Zlib container holding 3 sub-packets (scroll, top, bottom DANMU_MSG*)
        val sub1 = BilibiliDanmakuCodec.encodePacket(
            operation = BilibiliDanmakuCodec.OP_NOTIFICATION,
            payload = """{"cmd":"DANMU_MSG","info":[[0,1,25,16777215,1797238000000],"第一条滚动弹幕",[1001,"舰长甲"]]}"""
                .toByteArray(Charsets.UTF_8),
            protocolVersion = BilibiliDanmakuCodec.PROTO_VER_JSON
        )
        val sub2 = BilibiliDanmakuCodec.encodePacket(
            operation = BilibiliDanmakuCodec.OP_NOTIFICATION,
            payload = """{"cmd":"DANMU_MSG:4:0:2:2:2:0","info":[[0,5,25,16711680,1797238001000],"顶部红字提示",[1002,"房管乙"]]}"""
                .toByteArray(Charsets.UTF_8),
            protocolVersion = BilibiliDanmakuCodec.PROTO_VER_JSON
        )
        val sub3 = BilibiliDanmakuCodec.encodePacket(
            operation = BilibiliDanmakuCodec.OP_NOTIFICATION,
            payload = """{"cmd":"DANMU_MSG","info":[[0,4,25,65280,1797238002000],"底部绿字打卡",[1003,"观众丙"]]}"""
                .toByteArray(Charsets.UTF_8),
            protocolVersion = BilibiliDanmakuCodec.PROTO_VER_JSON
        )

        val concatenated = sub1 + sub2 + sub3
        val zlibOut = ByteArrayOutputStream()
        DeflaterOutputStream(zlibOut).use { it.write(concatenated) }

        val outerZlibPacket = BilibiliDanmakuCodec.encodePacket(
            operation = BilibiliDanmakuCodec.OP_NOTIFICATION,
            payload = zlibOut.toByteArray(),
            protocolVersion = BilibiliDanmakuCodec.PROTO_VER_ZLIB
        )

        val unpacked = BilibiliDanmakuCodec.unpackPackets(outerZlibPacket)
        assertEquals(3, unpacked.size)
        val messages = unpacked.mapNotNull {
            (BilibiliDanmakuCodec.decodePacketToEvent(it) as? DanmakuEvent.Message)?.message
        }
        assertEquals(3, messages.size)

        assertEquals(Platform.BILIBILI, messages[0].platform)
        assertEquals(DanmakuType.SCROLL, messages[0].type)
        assertEquals(0xFFFFFF, messages[0].colorRgb)
        assertEquals("舰长甲", messages[0].userName)
        assertEquals("第一条滚动弹幕", messages[0].content)

        assertEquals(DanmakuType.TOP, messages[1].type)
        assertEquals(0xFF0000, messages[1].colorRgb)
        assertEquals("房管乙", messages[1].userName)
        assertEquals("顶部红字提示", messages[1].content)

        assertEquals(DanmakuType.BOTTOM, messages[2].type)
        assertEquals(0x00FF00, messages[2].colorRgb)
        assertEquals("观众丙", messages[2].userName)
        assertEquals("底部绿字打卡", messages[2].content)
    }

    @Test
    fun `16-byte binary framing decodes Brotli protover=3 sub-packets including SUPER_CHAT_MESSAGE`() {
        val dmSub = BilibiliDanmakuCodec.encodePacket(
            operation = BilibiliDanmakuCodec.OP_NOTIFICATION,
            payload = """{"cmd":"DANMU_MSG","info":[[0,1,25,5592575,1797238100000],"Brotli子包弹幕\n含换行",[2001,"B站老用户"]]}"""
                .toByteArray(Charsets.UTF_8),
            protocolVersion = BilibiliDanmakuCodec.PROTO_VER_JSON
        )
        val scSub = BilibiliDanmakuCodec.encodePacket(
            operation = BilibiliDanmakuCodec.OP_NOTIFICATION,
            payload = """{"cmd":"SUPER_CHAT_MESSAGE","data":{"id":998877,"price":100,"message":"主播加油冲冲冲！","background_bottom_color":"#E65100","start_time":1797238105,"user_info":{"uname":"总督大佬"}}}"""
                .toByteArray(Charsets.UTF_8),
            protocolVersion = BilibiliDanmakuCodec.PROTO_VER_JSON
        )

        val brotliPayload = encodeRfc7932UncompressedBrotli(dmSub + scSub)
        val outerBrotliFrame = BilibiliDanmakuCodec.encodePacket(
            operation = BilibiliDanmakuCodec.OP_NOTIFICATION,
            payload = brotliPayload,
            protocolVersion = BilibiliDanmakuCodec.PROTO_VER_BROTLI
        )

        val authReplyFrame = BilibiliDanmakuCodec.encodePacket(
            operation = BilibiliDanmakuCodec.OP_AUTH_REPLY,
            payload = """{"code":0}""".toByteArray(Charsets.UTF_8),
            protocolVersion = BilibiliDanmakuCodec.PROTO_VER_CONTROL
        )

        // Concatenate two top-level frames in a single WebSocket binary message
        val unpacked = BilibiliDanmakuCodec.unpackPackets(authReplyFrame + outerBrotliFrame)
        assertEquals(3, unpacked.size)

        val events = unpacked.mapNotNull { BilibiliDanmakuCodec.decodePacketToEvent(it) }
        assertEquals(3, events.size)
        assertEquals(DanmakuEvent.Connected, events[0])

        val msg1 = (events[1] as DanmakuEvent.Message).message
        assertNotNull(msg1)
        assertEquals("B站老用户", msg1.userName)
        assertEquals("Brotli子包弹幕\n含换行", msg1.content)
        assertEquals(5592575, msg1.colorRgb)
        assertEquals(DanmakuType.SCROLL, msg1.type)

        val scMsg = (events[2] as DanmakuEvent.Message).message
        assertEquals(998877L, scMsg.id)
        assertEquals(DanmakuType.SUPER_CHAT, scMsg.type)
        assertEquals("总督大佬", scMsg.userName)
        assertEquals("主播加油冲冲冲！", scMsg.content)
        assertEquals("¥100", scMsg.priceText)
        assertEquals(0xE65100, scMsg.colorRgb)
    }

    @Test
    fun `getRoomPlayInfo skips drm codecs upgrades degraded qn 10000 to highest unlocked accept_qn and falls back when WBI fails`() =
        runBlocking {
            val playCalls = AtomicInteger(0)
            val requestedQns = ArrayList<Int>()
            val storedCookies = MutableStateFlow<Map<Platform, String>>(
                mapOf(Platform.BILIBILI to "buvid3=B3-DRM; buvid4=B4-DRM")
            )
            val fakeStore = object : PlatformAuthStore {
                override val cookiesFlow: StateFlow<Map<Platform, String>> = storedCookies
                override fun getCookie(platform: Platform): String = storedCookies.value[platform].orEmpty()
                override suspend fun setCookie(platform: Platform, cookie: String) {
                    storedCookies.value = storedCookies.value + (platform to cookie)
                }
                override suspend fun clearCookie(platform: Platform) {
                    storedCookies.value = storedCookies.value - platform
                }
            }

            val mockClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val path = req.url.encodedPath
                    when {
                        path.endsWith("/x/web-interface/nav") -> {
                            val json = """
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
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(json.toResponseBody("application/json".toMediaType()))
                                .build()
                        }
                        path.endsWith("/getRoomPlayInfo") -> {
                            val callNum = playCalls.incrementAndGet()
                            val reqQn = req.url.queryParameter("qn")?.toIntOrNull() ?: 0
                            val hasWbi = req.url.queryParameter("w_rid") != null
                            // Simulate WBI -352 rejection on call 1 & 2 if w_rid is present? First test normal WBI upgrade:
                            if (req.url.queryParameter("room_id") == "999999" && hasWbi) {
                                // Simulate WBI rejection (-352) to verify graceful fallback to plain executeGetJson
                                val rejectJson = """{"code": -352, "message": "wbi rejected"}"""
                                return@addInterceptor Response.Builder()
                                    .request(req)
                                    .protocol(Protocol.HTTP_1_1)
                                    .code(200)
                                    .message("OK")
                                    .body(rejectJson.toResponseBody("application/json".toMediaType()))
                                    .build()
                            }

                            requestedQns.add(reqQn)
                            // When qn=10000 is requested anonymously, Bilibili degrades current_qn to 150
                            // while reporting accept_qn=[400, 250, 150]; follow-up qn=400 unlocks 400!
                            val returnedQn = if (reqQn >= 10000) 150 else reqQn
                            val json = """
                                {
                                  "code": 0,
                                  "data": {
                                    "room_id": ${req.url.queryParameter("room_id")},
                                    "live_status": 1,
                                    "playurl_info": {
                                      "playurl": {
                                        "current_qn": $returnedQn,
                                        "g_qn_desc": [
                                          {"qn": 10000, "desc": "原画"},
                                          {"qn": 400, "desc": "蓝光"},
                                          {"qn": 250, "desc": "超清"},
                                          {"qn": 150, "desc": "高清"}
                                        ],
                                        "stream": [
                                          {
                                            "protocol_name": "http_stream",
                                            "format": [
                                              {
                                                "format_name": "flv",
                                                "codec": [
                                                  {
                                                    "codec_name": "hevc",
                                                    "drm": true,
                                                    "current_qn": 10000,
                                                    "accept_qn": [10000],
                                                    "base_url": "/live-bvc/drm_encrypted_$callNum.flv",
                                                    "url_info": [
                                                      {"host": "https://d1--cn-gotcha08.bilivideo.com", "extra": "?expires=1900000000"}
                                                    ]
                                                  },
                                                  {
                                                    "codec_name": "avc",
                                                    "drm": false,
                                                    "current_qn": $returnedQn,
                                                    "accept_qn": [400, 250, 150],
                                                    "base_url": "/live-bvc/clean_${returnedQn}.flv",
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
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(json.toResponseBody("application/json".toMediaType()))
                                .build()
                        }
                        else -> error("Unexpected mock path: $path")
                    }
                }
                .build()

            val extractor = BilibiliExtractor(authStore = fakeStore, httpClient = mockClient)

            // 1) Default Origin (qn=10000) degrades to 150 -> upgrades in 1 extra call to 400, and skips drm=true codec!
            val upgraded = extractor.resolvePlayableStream(roomId = "7734200").getOrThrow()
            assertEquals(listOf(10000, 400), requestedQns)
            assertEquals("400", upgraded.currentQuality.id)
            assertTrue(upgraded.url.contains("/live-bvc/clean_400.flv"))
            assertTrue(upgraded.candidateUrls.none { it.url.contains("drm_encrypted") })

            // 2) Graceful fallback to plain executeGetJson when WBI returns -352
            val fallbackStream = extractor.resolvePlayableStream(
                roomId = "999999",
                preferredQualityId = "400"
            ).getOrThrow()
            assertEquals("400", fallbackStream.currentQuality.id)
            assertTrue(fallbackStream.url.contains("/live-bvc/clean_400.flv"))
        }

    @Test
    fun `BilibiliDanmakuClient skips redundant getRoomDetail for short realRoomIds with uid uses cached shortId and cancels scope cleanly`() =
        runBlocking {
            val getInfoCalls = AtomicInteger(0)
            val wsConnectCalls = AtomicInteger(0)
            val storedCookies = MutableStateFlow<Map<Platform, String>>(
                mapOf(Platform.BILIBILI to "buvid3=B3-DM; buvid4=B4-DM")
            )
            val fakeStore = object : PlatformAuthStore {
                override val cookiesFlow: StateFlow<Map<Platform, String>> = storedCookies
                override fun getCookie(platform: Platform): String = storedCookies.value[platform].orEmpty()
                override suspend fun setCookie(platform: Platform, cookie: String) {
                    storedCookies.value = storedCookies.value + (platform to cookie)
                }
                override suspend fun clearCookie(platform: Platform) {
                    storedCookies.value = storedCookies.value - platform
                }
            }

            val authReplyFrame = BilibiliDanmakuCodec.encodePacket(
                operation = BilibiliDanmakuCodec.OP_AUTH_REPLY,
                payload = """{"code":0}""".toByteArray(Charsets.UTF_8),
                protocolVersion = BilibiliDanmakuCodec.PROTO_VER_CONTROL
            ).toByteString()

            val baseMockHttp = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val path = req.url.encodedPath
                    val json = when {
                        path.endsWith("/room/v1/Room/get_info") -> {
                            getInfoCalls.incrementAndGet()
                            """
                            {
                              "code": 0,
                              "data": {
                                "room_id": 7734200,
                                "short_id": 6,
                                "uid": 50329118,
                                "live_status": 1,
                                "title": "英雄联盟赛事"
                              }
                            }
                            """.trimIndent()
                        }
                        path.endsWith("/x/web-interface/nav") -> {
                            """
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
                        }
                        path.endsWith("/getInfoByRoom") -> {
                            """{"code": 0, "data": {"room_info": {"room_id": 7734200, "live_status": 1, "title": "LPL"}}}"""
                        }
                        path.endsWith("/getDanmuInfo") -> {
                            """
                            {
                              "code": 0,
                              "data": {
                                "token": "danmu_tok_123",
                                "host_list": [{"host": "broadcastlv.chat.bilibili.com"}]
                              }
                            }
                            """.trimIndent()
                        }
                        else -> error("Unexpected HTTP path: $path")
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

            val wsCapableHttp = object : OkHttpClient() {
                override fun newCall(request: Request) = baseMockHttp.newCall(request)
                override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                    wsConnectCalls.incrementAndGet()
                    val fakeWs = object : WebSocket {
                        override fun request(): Request = request
                        override fun queueSize(): Long = 0L
                        override fun send(text: String): Boolean = true
                        override fun send(bytes: ByteString): Boolean = true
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
                    // Fire onOpen + AUTH_REPLY synchronously before returning fakeWs to verify zero race
                    listener.onOpen(fakeWs, resp)
                    listener.onMessage(fakeWs, authReplyFrame)
                    return fakeWs
                }
            }

            val extractor = BilibiliExtractor(authStore = fakeStore, httpClient = wsCapableHttp)

            // 1) <= 4-digit realRoomId ("102" and "6") already resolved with extraData["uid"] -> 0 HTTP calls!
            for (shortRealId in listOf("102", "6", "5050")) {
                val resolvedShortRoom = LiveRoom(
                    platform = Platform.BILIBILI,
                    roomId = shortRealId,
                    realRoomId = shortRealId,
                    title = "短号直播间",
                    streamerName = "老主播",
                    extraData = mapOf("uid" to "998877")
                )
                val dmClient = BilibiliDanmakuClient(resolvedShortRoom, extractor, wsCapableHttp)
                assertEquals(shortRealId.toLong(), dmClient.resolveRealRoomId())
            }
            assertEquals("Resolved <=4-digit LiveRoom with uid must make 0 Room/get_info calls", 0, getInfoCalls.get())

            // 2) Short vanity ID "6" cached by getRoomDetail("6") -> unenriched LiveRoom("6") makes 0 extra get_info calls!
            val detail = extractor.getRoomDetail("6").getOrThrow()
            assertEquals("7734200", detail.realRoomId)
            assertEquals(1, getInfoCalls.get())

            val unenrichedVanityRoom = LiveRoom(
                platform = Platform.BILIBILI,
                roomId = "6",
                realRoomId = "6",
                title = "LPL",
                streamerName = "LPL"
            )
            val cachedDmClient = BilibiliDanmakuClient(unenrichedVanityRoom, extractor, wsCapableHttp)
            assertEquals(7_734_200L, cachedDmClient.resolveRealRoomId())
            assertEquals("Cached short_id -> realRoomId must avoid duplicate Room/get_info", 1, getInfoCalls.get())

            // 3) Verify connect() -> disconnect() -> connect() scope lifecycle without leak
            val activeDm = BilibiliDanmakuClient(detail, extractor, wsCapableHttp)
            assertFalse(activeDm.isScopeActiveForTest)

            val firstConnected = CompletableDeferred<Unit>()
            val secondConnected = CompletableDeferred<Unit>()
            val phase = AtomicInteger(1)
            val events = Collections.synchronizedList(ArrayList<DanmakuEvent>())
            val collectJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                activeDm.events.collect { ev ->
                    events.add(ev)
                    if (ev is DanmakuEvent.Connected) {
                        if (phase.get() == 1) firstConnected.complete(Unit)
                        else secondConnected.complete(Unit)
                    }
                }
            }

            activeDm.connect()
            assertTrue(activeDm.isScopeActiveForTest)
            withTimeout(3_000L) { firstConnected.await() }
            assertEquals(1, wsConnectCalls.get())

            activeDm.disconnect()
            assertFalse("Scope must be cancelled on disconnect()", activeDm.isScopeActiveForTest)

            phase.set(2)
            activeDm.connect()
            assertTrue("Scope must be recreated on reconnect()", activeDm.isScopeActiveForTest)
            withTimeout(3_000L) { secondConnected.await() }
            assertEquals(2, wsConnectCalls.get())
            assertEquals("No extra Room/get_info calls during Danmaku connects", 1, getInfoCalls.get())

            activeDm.disconnect()
            assertFalse(activeDm.isScopeActiveForTest)
            collectJob.cancel()
        }

    @Test
    fun `loggedInAutoUpgrade unlocks 25000 OriginPRO HEVC filters mixed-tier 1080p AVC pollution and caps auto-upgrade below 30000 Dolby`() =
        runBlocking {
            val requestedQns = ArrayList<Int>()
            val storedCookies = MutableStateFlow(
                mapOf(
                    Platform.BILIBILI to "SESSDATA=vip_sess_ok; DedeUserID=10086; buvid3=B3-VIP; buvid4=B4-VIP"
                )
            )
            val fakeStore = object : PlatformAuthStore {
                override val cookiesFlow: StateFlow<Map<Platform, String>> = storedCookies
                override fun getCookie(platform: Platform): String = storedCookies.value[platform].orEmpty()
                override suspend fun setCookie(platform: Platform, cookie: String) {
                    storedCookies.value = storedCookies.value + (platform to cookie)
                }
                override suspend fun clearCookie(platform: Platform) {
                    storedCookies.value = storedCookies.value - platform
                }
            }

            val mockClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val path = req.url.encodedPath
                    when {
                        path.endsWith("/x/web-interface/nav") -> {
                            val json = """
                                {
                                  "code": 0,
                                  "data": {
                                    "isLogin": true,
                                    "wbi_img": {
                                      "img_url": "https://i0.hdslb.com/bfs/wbi/7cd084941338484aae1ad9425b84077c.png",
                                      "sub_url": "https://i0.hdslb.com/bfs/wbi/4932caff0ff746eab6f01bf08b70ac45.png"
                                    }
                                  }
                                }
                            """.trimIndent()
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(json.toResponseBody("application/json".toMediaType()))
                                .build()
                        }
                        path.endsWith("/getRoomPlayInfo") -> {
                            assertEquals("5", req.url.queryParameter("dolby"))
                            assertEquals("1", req.url.queryParameter("panorama"))
                            val reqQn = req.url.queryParameter("qn")?.toIntOrNull() ?: 10000
                            requestedQns.add(reqQn)
                            val hevcDeliveredQn = if (reqQn >= 20000) reqQn else 10000
                            // Simulate Bilibili returning top-level current_qn=10000 + AVC at 10000 alongside HEVC at 25000/20000
                            val json = """
                                {
                                  "code": 0,
                                  "data": {
                                    "room_id": 7734200,
                                    "live_status": 1,
                                    "playurl_info": {
                                      "playurl": {
                                        "current_qn": 10000,
                                        "g_qn_desc": [
                                          {"qn": 30000, "desc": "杜比"},
                                          {"qn": 25000, "desc": ""},
                                          {"qn": 20000, "desc": "4K"},
                                          {"qn": 10000, "desc": "原画"},
                                          {"qn": 400, "desc": "蓝光"}
                                        ],
                                        "stream": [
                                          {
                                            "protocol_name": "http_stream",
                                            "format": [
                                              {
                                                "format_name": "flv",
                                                "codec": [
                                                  {
                                                    "codec_name": "avc",
                                                    "current_qn": 10000,
                                                    "accept_qn": [10000, 400],
                                                    "base_url": "/live-bvc/123/live_avc_10000.flv",
                                                    "url_info": [
                                                      {"host": "https://d1--cn-gotcha08.bilivideo.com", "extra": "?expires=1900000000"}
                                                    ]
                                                  },
                                                  {
                                                    "codec_name": "hevc",
                                                    "current_qn": $hevcDeliveredQn,
                                                    "accept_qn": [30000, 25000, 20000, 10000, 400],
                                                    "base_url": "/live-bvc/123/live_hevc_$hevcDeliveredQn.flv",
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
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(json.toResponseBody("application/json".toMediaType()))
                                .build()
                        }
                        else -> error("Unexpected mock path: $path")
                    }
                }
                .build()

            val extractor = BilibiliExtractor(authStore = fakeStore, httpClient = mockClient)

            // Default (null preferredQualityId) starts at 10000, sees accept_qn=[30000, 25000, 20000, 10000, 400],
            // auto-upgrades to 25000 (skipping manual-only 30000 Dolby), and excludes 10000 AVC from candidates!
            val autoStream = extractor.resolvePlayableStream(roomId = "7734200").getOrThrow()
            assertEquals(listOf(10000, 25000), requestedQns)
            assertEquals("25000", autoStream.currentQuality.id)
            assertEquals("原画PRO", autoStream.currentQuality.name)
            assertEquals(25_000, autoStream.currentQuality.sortOrder)
            assertTrue(autoStream.url.contains("live_hevc_25000.flv"))
            assertTrue(
                "Mixed-tier 10000 AVC URL must NOT pollute 25000 HEVC candidate list",
                autoStream.candidateUrls.none { it.url.contains("live_avc_10000.flv") }
            )

            // Manual 4K (20000) selection delivers 20000 HEVC in 1 call without AVC downgrade
            requestedQns.clear()
            val stream4k = extractor.resolvePlayableStream(roomId = "7734200", preferredQualityId = "20000").getOrThrow()
            assertEquals(listOf(20000), requestedQns)
            assertEquals("20000", stream4k.currentQuality.id)
            assertTrue(stream4k.url.contains("live_hevc_20000.flv"))
            assertTrue(stream4k.candidateUrls.none { it.url.contains("live_avc_10000.flv") })

            // Manual 10000 selection keeps AVC (+30) ahead of HEVC (+10) within the same deliveredQn=10000
            requestedQns.clear()
            val stream10k = extractor.resolvePlayableStream(roomId = "7734200", preferredQualityId = "10000").getOrThrow()
            assertEquals(listOf(10000), requestedQns)
            assertEquals("10000", stream10k.currentQuality.id)
            assertTrue(stream10k.url.contains("live_avc_10000.flv"))
            assertEquals(2, stream10k.candidateUrls.size)
        }

    @Test
    fun `scoreCandidate demotes szbdyd raw IP pcdn xy hosts ignores p2p_type query param ranks upos c1 above bilivideo above regional BCDN and awards raw push bonus`() {
        val gotchaWithP2pQuery = BilibiliExtractor.scoreCandidate(
            url = "https://d1--cn-gotcha08.bilivideo.com/live-bvc/1/live_50329_1.flv?expires=1900000000&p2p_type=1",
            host = "https://d1--cn-gotcha08.bilivideo.com",
            protocolName = "http_stream",
            formatName = "flv",
            codecName = "avc"
        )
        assertEquals("主干", gotchaWithP2pQuery.tierLabel)
        assertTrue(gotchaWithP2pQuery.score > 1000)

        val p2pHosts = listOf(
            "https://tx-p2p.szbdyd.com" to "https://tx-p2p.szbdyd.com/live-bvc/1/live_1.flv?expires=1",
            "https://112.80.248.75:4483" to "https://112.80.248.75:4483/live-bvc/1/live_1.flv?expires=1",
            "https://[240e:978:201::8]:4483" to "https://[240e:978:201::8]:4483/live-bvc/1/live_1.flv?expires=1",
            "https://pcdn-live.bilivideo.com" to "https://pcdn-live.bilivideo.com/live-bvc/1/live_1.flv?expires=1",
            "https://xy42x108.bilivideo.cn" to "https://xy42x108.bilivideo.cn/live-bvc/1/live_1.flv?expires=1"
        )
        for ((host, url) in p2pHosts) {
            val scored = BilibiliExtractor.scoreCandidate(
                url = url,
                host = host,
                protocolName = "http_stream",
                formatName = "flv",
                codecName = "avc"
            )
            assertEquals("Expected $host to be demoted to P2P", "P2P", scored.tierLabel)
            assertTrue("Expected negative P2P score for $host", scored.score < -500)
        }

        val uposScore = BilibiliExtractor.scoreCandidate(
            url = "https://upos-sz-live.bilivideo.com/live-bvc/1/live_1.flv",
            host = "https://upos-sz-live.bilivideo.com",
            protocolName = "http_stream",
            formatName = "flv",
            codecName = "avc"
        ).score
        val c1Score = BilibiliExtractor.scoreCandidate(
            url = "https://c1--cn-live01.bilivideo.com/live-bvc/1/live_1.flv",
            host = "https://c1--cn-live01.bilivideo.com",
            protocolName = "http_stream",
            formatName = "flv",
            codecName = "avc"
        ).score
        val genericBiliScore = BilibiliExtractor.scoreCandidate(
            url = "https://live-play.bilivideo.com/live-bvc/1/live_1.flv",
            host = "https://live-play.bilivideo.com",
            protocolName = "http_stream",
            formatName = "flv",
            codecName = "avc"
        ).score
        val regionalBcdnScore = BilibiliExtractor.scoreCandidate(
            url = "https://cn-hbwh-cm-01-05.bilivideo.com/live-bvc/1/live_1.flv",
            host = "https://cn-hbwh-cm-01-05.bilivideo.com",
            protocolName = "http_stream",
            formatName = "flv",
            codecName = "avc"
        ).score

        assertEquals(uposScore, c1Score)
        assertTrue("upos/c1 (+650) must rank above generic bilivideo.com (+600)", uposScore > genericBiliScore)
        assertTrue("generic bilivideo.com (+600) must rank above regional BCDN (+450)", genericBiliScore > regionalBcdnScore)

        val rawPush = BilibiliExtractor.scoreCandidate(
            url = "https://d1--cn-gotcha08.bilivideo.com/live-bvc/1/live_123_456.flv?expires=1",
            host = "https://d1--cn-gotcha08.bilivideo.com",
            protocolName = "http_stream",
            formatName = "flv",
            codecName = "avc"
        )
        val transcodedBluray = BilibiliExtractor.scoreCandidate(
            url = "https://d1--cn-gotcha08.bilivideo.com/live-bvc/1/live_123_456_bluray.flv?expires=1",
            host = "https://d1--cn-gotcha08.bilivideo.com",
            protocolName = "http_stream",
            formatName = "flv",
            codecName = "avc"
        )
        assertEquals(25, rawPush.score - transcodedBluray.score)
    }

    @Test
    fun `scoreCandidate ranks d1--cn-gotcha04b and gotcha07b mirror FLV ahead of d1--cn-gotcha104 HLS TS avoiding cold-stream stall`() {
        val headers = mapOf("Referer" to "https://live.bilibili.com/4910271")
        val rawEntries = listOf(
            BilibiliExtractor.RawPlayUrlEntry(
                url = "https://d1--cn-gotcha104.bilivideo.com/live-bvc/487323/live_6sbwn_SKwwaJs_ofhi.m3u8?expires=1797258625",
                host = "https://d1--cn-gotcha104.bilivideo.com",
                protocolName = "http_hls",
                formatName = "ts",
                codecName = "avc",
                currentQn = 10000
            ),
            BilibiliExtractor.RawPlayUrlEntry(
                url = "https://d1--cn-gotcha04b.bilivideo.com/live-bvc/135492/live_6sbwn_SKwwaJs_ofhi.flv?expires=1797258631",
                host = "https://d1--cn-gotcha04b.bilivideo.com",
                protocolName = "http_stream",
                formatName = "flv",
                codecName = "avc",
                currentQn = 10000
            )
        )

        val candidates = BilibiliExtractor.buildRankedCandidates(rawEntries, headers)
        assertEquals(2, candidates.size)
        assertEquals("d1--cn-gotcha04b.bilivideo.com", candidates[0].line.cdnTag)
        assertEquals(StreamFormat.FLV, candidates[0].format)
        assertEquals("线路 1 · 主干备用 FLV", candidates[0].line.name)

        assertEquals("d1--cn-gotcha104.bilivideo.com", candidates[1].line.cdnTag)
        assertEquals(StreamFormat.HLS, candidates[1].format)
        assertEquals("线路 2 · 主干 HLS TS", candidates[1].line.name)

        // Also verify cn-gotcha mirror FLV beats cn-gotcha HLS TS while primary FLV still ranks #1
        val cnMirrorFlv = BilibiliExtractor.scoreCandidate(
            url = "https://cn-gotcha07b.bilivideo.com/live-bvc/825388/live_5hvsq.flv?expires=1",
            host = "https://cn-gotcha07b.bilivideo.com",
            protocolName = "http_stream",
            formatName = "flv",
            codecName = "avc"
        )
        val cnPrimaryHlsTs = BilibiliExtractor.scoreCandidate(
            url = "https://cn-gotcha104.bilivideo.com/live-bvc/157606/live_5hvsq.m3u8?expires=1",
            host = "https://cn-gotcha104.bilivideo.com",
            protocolName = "http_hls",
            formatName = "ts",
            codecName = "avc"
        )
        assertTrue(
            "cn-gotcha mirror FLV (${cnMirrorFlv.score}) must rank ahead of cn-gotcha HLS TS (${cnPrimaryHlsTs.score})",
            cnMirrorFlv.score > cnPrimaryHlsTs.score
        )
    }

    @Test
    fun `expired login cookie falls back to clean guest buvid3 buvid4 without wiping persisted cookie and danmaku forces uid 0`() =
        runBlocking {
            val persistedCookie = "SESSDATA=expired_sess_999; bili_jct=csrf_1; DedeUserID=88776655; buvid3=B3-CLEAN; buvid4=B4-CLEAN"
            val storedCookies = MutableStateFlow(mapOf(Platform.BILIBILI to persistedCookie))
            val fakeStore = object : PlatformAuthStore {
                override val cookiesFlow: StateFlow<Map<Platform, String>> = storedCookies
                override fun getCookie(platform: Platform): String = storedCookies.value[platform].orEmpty()
                override suspend fun setCookie(platform: Platform, cookie: String) {
                    storedCookies.value = storedCookies.value + (platform to cookie)
                }
                override suspend fun clearCookie(platform: Platform) {
                    storedCookies.value = storedCookies.value - platform
                }
            }

            val authReplyFrame = BilibiliDanmakuCodec.encodePacket(
                operation = BilibiliDanmakuCodec.OP_AUTH_REPLY,
                payload = """{"code":0}""".toByteArray(Charsets.UTF_8),
                protocolVersion = BilibiliDanmakuCodec.PROTO_VER_CONTROL
            ).toByteString()
            val capturedJoinPackets = Collections.synchronizedList(ArrayList<ByteArray>())

            val baseHttp = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val cookieHdr = req.header("Cookie").orEmpty()
                    val hasSessData = cookieHdr.contains("SESSDATA=")
                    val path = req.url.encodedPath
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
                            if (hasSessData) {
                                """{"code": -101, "message": "账号未登录"}"""
                            } else {
                                assertTrue(cookieHdr.contains("buvid3=B3-CLEAN"))
                                assertFalse(cookieHdr.contains("DedeUserID="))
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
                                                    "base_url": "/live-bvc/guest_400.flv",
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
                            if (hasSessData) {
                                """{"code": -101, "message": "账号未登录"}"""
                            } else {
                                """
                                {
                                  "code": 0,
                                  "data": {
                                    "token": "guest_danmu_tok",
                                    "host_list": [{"host": "broadcastlv.chat.bilibili.com"}]
                                  }
                                }
                                """.trimIndent()
                            }
                        }
                        else -> error("Unexpected mock path: $path")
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

            val wsHttp = object : OkHttpClient() {
                override fun newCall(request: Request) = baseHttp.newCall(request)
                override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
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

            val extractor = BilibiliExtractor(authStore = fakeStore, httpClient = wsHttp)
            val stream = extractor.resolvePlayableStream(roomId = "6").getOrThrow()
            assertEquals("400", stream.currentQuality.id)
            assertTrue(stream.url.contains("guest_400.flv"))
            assertEquals("Persisted cookies must not be wiped", persistedCookie, fakeStore.getCookie(Platform.BILIBILI))
            assertEquals("7734200", extractor.getCachedRealRoomId("6"))

            // Verify Danmaku guest fallback forces uid = 0L in OP_AUTH_JOIN
            val room = LiveRoom(
                platform = Platform.BILIBILI,
                roomId = "7734200",
                realRoomId = "7734200",
                title = "Test",
                streamerName = "Streamer",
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

            assertTrue(capturedJoinPackets.isNotEmpty())
            val joinFrame = BilibiliDanmakuCodec.unpackPackets(capturedJoinPackets.first()).first()
            assertEquals(BilibiliDanmakuCodec.OP_AUTH_JOIN, joinFrame.operation)
            val joinJson = BilibiliJson.parseObject(String(joinFrame.body, Charsets.UTF_8))
            assertEquals("Guest danmu token MUST force uid=0L in auth packet", 0L, joinJson.long("uid", -1L))
            assertEquals("guest_danmu_tok", joinJson.str("key"))

            extractor.clearMemoryCaches()
            assertEquals(null, extractor.getCachedRealRoomId("6"))
        }

    @Test
    fun `refreshRoomsStatusBatch queries get_status_info_by_uids in one POST and leaves UID-less rooms for fallback`() =
        runBlocking {
            val batchPostCount = AtomicInteger(0)
            var capturedBody = ""
            val mockClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    assertTrue(req.url.encodedPath.endsWith("/room/v1/Room/get_status_info_by_uids"))
                    assertEquals("POST", req.method)
                    batchPostCount.incrementAndGet()
                    val buf = okio.Buffer()
                    req.body?.writeTo(buf)
                    capturedBody = buf.readUtf8()
                    val respJson = """
                        {
                          "code": 0,
                          "data": {
                            "10001": {
                              "title": "LPL 季后赛",
                              "room_id": 7734200,
                              "short_id": 6,
                              "uid": 10001,
                              "online": 88420,
                              "live_status": 1,
                              "uname": "哔哩哔哩英雄联盟赛事",
                              "face": "http://i0.hdslb.com/bfs/face/lpl.jpg",
                              "cover_from_user": "http://i0.hdslb.com/bfs/live/lpl_cover.jpg",
                              "area_v2_name": "英雄联盟"
                            },
                            "10002": {
                              "title": "下播休息",
                              "room_id": 22637261,
                              "short_id": 0,
                              "uid": 10002,
                              "online": 0,
                              "live_status": 0,
                              "uname": "测试主播B",
                              "face": "https://i0.hdslb.com/bfs/face/b.jpg",
                              "keyframe": "https://i0.hdslb.com/bfs/live/b_kf.jpg",
                              "area_v2_name": "虚拟日常"
                            }
                          }
                        }
                    """.trimIndent()
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(respJson.toResponseBody("application/json".toMediaType()))
                        .build()
                }
                .build()

            val emptyAuthStore = object : PlatformAuthStore {
                override val cookiesFlow: StateFlow<Map<Platform, String>> = MutableStateFlow(emptyMap())
                override fun getCookie(platform: Platform): String = ""
                override suspend fun setCookie(platform: Platform, cookie: String) {}
                override suspend fun clearCookie(platform: Platform) {}
            }
            val extractor = BilibiliExtractor(authStore = emptyAuthStore, httpClient = mockClient)

            val savedWithUid1 = LiveRoom(
                platform = Platform.BILIBILI,
                roomId = "6",
                realRoomId = "7734200",
                title = "Old",
                streamerName = "Old",
                status = LiveStatus.OFFLINE,
                extraData = mapOf("uid" to "10001")
            )
            val savedWithUid2 = LiveRoom(
                platform = Platform.BILIBILI,
                roomId = "22637261",
                realRoomId = "22637261",
                title = "Old2",
                streamerName = "Old2",
                status = LiveStatus.LIVE,
                extraData = mapOf("uid" to "10002")
            )
            val savedWithoutUid = LiveRoom(
                platform = Platform.BILIBILI,
                roomId = "999888",
                title = "NoUid",
                streamerName = "NoUid"
            )

            val result = extractor.refreshRoomsStatusBatch(listOf(savedWithUid1, savedWithUid2, savedWithoutUid))
            assertEquals(1, batchPostCount.get())
            assertTrue(capturedBody.contains("10001") && capturedBody.contains("10002"))
            assertEquals(2, result?.size)

            val r1 = result!!.getValue("6")
            assertEquals(LiveStatus.LIVE, r1.status)
            assertEquals("7734200", r1.realRoomId)
            assertEquals("LPL 季后赛", r1.title)
            assertEquals(88420L, r1.viewerCount)
            assertEquals("10001", r1.extraData["uid"])

            val r2 = result.getValue("22637261")
            assertEquals(LiveStatus.OFFLINE, r2.status)
            assertEquals(0L, r2.viewerCount)
            assertEquals("测试主播B", r2.streamerName)

            assertFalse("Room lacking UID must be omitted for per-room fallback", result.containsKey("999888"))
        }

    @Test
    fun `getPopularRooms and searchRooms fail on code 0 missing list or result and succeed on valid empty list`() =
        runBlocking {
            val emptyAuthStore = object : PlatformAuthStore {
                override val cookiesFlow: StateFlow<Map<Platform, String>> = MutableStateFlow(emptyMap())
                override fun getCookie(platform: Platform): String = ""
                override suspend fun setCookie(platform: Platform, cookie: String) {}
                override suspend fun clearCookie(platform: Platform) {}
            }

            fun mockJsonClient(body: String): OkHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(body.toResponseBody("application/json".toMediaType()))
                        .build()
                }
                .build()

            val malformedExtractor = BilibiliExtractor(
                authStore = emptyAuthStore,
                httpClient = mockJsonClient("""{"code": 0, "data": {}}""")
            )
            assertTrue(malformedExtractor.getPopularRooms(2).exceptionOrNull() is IOException)
            assertTrue(malformedExtractor.searchRooms("lol", 1).exceptionOrNull() is IOException)

            val validEmptyPopular = BilibiliExtractor(
                authStore = emptyAuthStore,
                httpClient = mockJsonClient("""{"code": 0, "data": {"list": []}}""")
            )
            assertTrue(validEmptyPopular.getPopularRooms(2).getOrThrow().isEmpty())

            val validEmptySearch = BilibiliExtractor(
                authStore = emptyAuthStore,
                httpClient = mockJsonClient("""{"code": 0, "data": {"result": {"live_room": [], "live_user": []}}}""")
            )
            assertTrue(validEmptySearch.searchRooms("lol", 1).getOrThrow().isEmpty())

            // Page 1 primary valid empty list (code=0, list=[]) + failing getRoomList fallback must preserve empty success!
            val fallbackFailClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val urlStr = req.url.toString()
                    when {
                        urlStr.contains("/x/web-interface/nav") -> Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(
                                """{"code":0,"data":{"wbi_img":{"img_url":"https://i0.hdslb.com/bfs/wbi/7cd084941338484aae1ad9425b84077c.png","sub_url":"https://i0.hdslb.com/bfs/wbi/4932caff0ff746eab6f01bf08b70ac45.png"}}}"""
                                    .toResponseBody("application/json".toMediaType())
                            )
                            .build()
                        urlStr.contains("getRoomList") -> Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(503)
                            .message("Service Unavailable")
                            .body("""{"code": -503}""".toResponseBody("application/json".toMediaType()))
                            .build()
                        else -> Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body("""{"code": 0, "data": {"list": []}}""".toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                }
                .build()
            val primaryEmptyBili = BilibiliExtractor(authStore = emptyAuthStore, httpClient = fallbackFailClient)
            assertTrue(
                "Bilibili page 1 valid empty primary page must not be overwritten by failing fallback",
                primaryEmptyBili.getPopularRooms(1).getOrThrow().isEmpty()
            )
        }

    /**
     * Generates a valid RFC 7932 Section 9.2 Brotli stream containing an uncompressed meta-block
     * followed by a final empty meta-block (`ISLAST=1, ISEMPTY=1`), decoded by `BrotliInputStream`.
     */
    private fun encodeRfc7932UncompressedBrotli(raw: ByteArray): ByteArray {
        require(raw.isNotEmpty() && raw.size <= 65536)
        val mlenMinusOne = raw.size - 1
        // Bits [0..23] LSB-first:
        // bit 0 = 0 (WBITS = 16)
        // bit 1 = 0 (ISLAST = 0)
        // bits 2..3 = 00 (MNIBBLES = 4 nibbles -> 16-bit length)
        // bits 4..19 = mlenMinusOne
        // bit 20 = 1 (ISUNCOMPRESSED = 1)
        // bits 21..23 = 000 (alignment zero bits)
        val header24 = ((mlenMinusOne and 0xFFFF) shl 4) or (1 shl 20)
        val out = ByteArray(3 + raw.size + 1)
        out[0] = (header24 and 0xFF).toByte()
        out[1] = ((header24 ushr 8) and 0xFF).toByte()
        out[2] = ((header24 ushr 16) and 0xFF).toByte()
        System.arraycopy(raw, 0, out, 3, raw.size)
        // Final empty meta-block: bit 0 = 1 (ISLAST), bit 1 = 1 (ISEMPTY) -> 0x03
        out[3 + raw.size] = 0x03
        return out
    }
}
