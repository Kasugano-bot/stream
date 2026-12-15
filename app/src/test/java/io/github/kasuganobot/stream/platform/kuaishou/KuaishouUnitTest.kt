package io.github.kasuganobot.stream.platform.kuaishou

import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.LiveCategory
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.StreamFormat
import io.github.kasuganobot.stream.core.platform.PlatformAuthStore
import io.github.kasuganobot.stream.core.platform.QrPollStatus
import io.github.kasuganobot.stream.core.proto.ProtoWireWriter
import io.github.kasuganobot.stream.platform.kuaishou.KuaishouInitialStateParser.arrayOrNull
import io.github.kasuganobot.stream.platform.kuaishou.KuaishouInitialStateParser.objectOrNull
import io.github.kasuganobot.stream.platform.kuaishou.KuaishouInitialStateParser.stringOrEmpty
import io.github.kasuganobot.stream.ui.screens.QrCodeGenerator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.Base64
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

class KuaishouUnitTest {

    private class FakeAuthStore(initialCookie: String = "") : PlatformAuthStore {
        private val state = MutableStateFlow(
            if (initialCookie.isNotEmpty()) mapOf(Platform.KUAISHOU to initialCookie) else emptyMap()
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

    private val sampleValidPngBytes = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
        0x00, 0x00, 0x00, 0x80.toByte(), 0x00, 0x00, 0x00, 0x80.toByte(),
        0x08, 0x02, 0x00, 0x00, 0x00, 0x4C, 0x5C, 0xF6.toByte(), 0x9C.toByte()
    )

    // -------------------------------------------------------------------------
    // 1. KuaishouInitialStateParser Unit Tests
    // -------------------------------------------------------------------------

    @Test
    fun initialStateParser_extractsBalancedBracesWithSemicolonsAndPreservesQuotedUndefined() {
        val html = """
            <!DOCTYPE html>
            <html>
            <head><title>快手直播</title></head>
            <body>
            <script>
            window.__INITIAL_STATE__ = {
              "liveroom": {
                "playList": [
                  {
                    "isLiving": true,
                    "errorType": undefined,
                    "shareLink": "https://m.gifshow.com/fw/live/undefined",
                    "nestedUndefinedUrl": "https://live.kuaishou.com/u/undefined_user;test=1",
                    "author": {
                      "id": "Kslala666",
                      "name": "王者荣耀;辣辣\"冲国一\"",
                      "description": "每晚8点直播; {不见不散}\\n感谢关注"
                    },
                    "liveStream": {
                      "id": "Ey64lCOyXD8",
                      "caption": undefined,
                      "tags": [undefined, "王者;排位", undefined]
                    }
                  }
                ]
              }
            };(function(){var s=document.currentScript;})();
            </script>
            </body>
            </html>
        """.trimIndent()

        val state = KuaishouInitialStateParser.extractInitialStateJson(html)
        assertNotNull("Expected balanced-brace lexer to parse __INITIAL_STATE__", state)

        val playItem = state!!.objectOrNull("liveroom")!!
            .arrayOrNull("playList")!!
            .first().jsonObject

        assertTrue("Bare undefined field must become JsonNull", playItem["errorType"] is JsonNull)
        assertEquals(
            "Quoted 'undefined' inside URL string must never be replaced with null",
            "https://m.gifshow.com/fw/live/undefined",
            playItem.stringOrEmpty("shareLink")
        )
        assertEquals(
            "https://live.kuaishou.com/u/undefined_user;test=1",
            playItem.stringOrEmpty("nestedUndefinedUrl")
        )

        val author = playItem.objectOrNull("author")!!
        assertEquals("Kslala666", author.stringOrEmpty("id"))
        assertEquals("王者荣耀;辣辣\"冲国一\"", author.stringOrEmpty("name"))
        assertTrue(author.stringOrEmpty("description").contains("每晚8点直播; {不见不散}"))

        val liveStream = playItem.objectOrNull("liveStream")!!
        assertTrue(liveStream["caption"] is JsonNull)
        val tags = liveStream.arrayOrNull("tags")!!
        assertEquals(3, tags.size)
        assertTrue(tags[0] is JsonNull)
        assertTrue(tags[2] is JsonNull)
    }

    @Test
    fun initialStateParser_unwrapsUpToThreeLevelsOfDoubleEncodedJson() {
        val rawLevel0 = """{"result":1,"cursor":"abc_123"}"""
        val obj0 = KuaishouInitialStateParser.unwrapDoubleEncodedJson(rawLevel0) as JsonObject
        assertEquals("abc_123", obj0.stringOrEmpty("cursor"))

        // Level 1: "/wap/live/feed" double-encoded JSON string literal
        val level1 = KuaishouInitialStateParser.lenientJson.encodeToString(
            kotlinx.serialization.serializer<String>(),
            rawLevel0
        )
        val obj1 = KuaishouInitialStateParser.unwrapDoubleEncodedJson(level1) as JsonObject
        assertEquals(1, obj1["result"].toString().toInt())
        assertEquals("abc_123", obj1.stringOrEmpty("cursor"))

        // Level 2 & Level 3 nested string encoding
        val level2 = KuaishouInitialStateParser.lenientJson.encodeToString(
            kotlinx.serialization.serializer<String>(),
            level1
        )
        val level3 = KuaishouInitialStateParser.lenientJson.encodeToString(
            kotlinx.serialization.serializer<String>(),
            level2
        )
        val obj3 = KuaishouInitialStateParser.unwrapDoubleEncodedJson(level3) as JsonObject
        assertEquals("abc_123", obj3.stringOrEmpty("cursor"))
    }

    @Test
    fun initialStateParser_normalizesExtensionlessCoversAndPreservesQueryStrings() {
        // Extensionless live screenshot cover -> appends .jpg
        assertEquals(
            "https://live4.static.yximgs.com/live/game/screenshot/Ey64lCOyXD8~1797306663413~1.jpg",
            KuaishouInitialStateParser.normalizeKuaishouImageUrl(
                "https://live4.static.yximgs.com/live/game/screenshot/Ey64lCOyXD8~1797306663413~1"
            )
        )

        // Scheme-relative & HTTP upgrade with existing extension preserved
        assertEquals(
            "https://ali2.a.yximgs.com/bs2/emotion/12345.png",
            KuaishouInitialStateParser.normalizeKuaishouImageUrl("//ali2.a.yximgs.com/bs2/emotion/12345.png")
        )
        assertEquals(
            "https://tx2.a.kwimgs.com/udata/pkg/cover-game-22494.webp",
            KuaishouInitialStateParser.normalizeKuaishouImageUrl("http://tx2.a.kwimgs.com/udata/pkg/cover-game-22494.webp")
        )

        // Query string or fragment present -> MUST NOT append .jpg
        val urlWithQuery = "https://p66.a.kwimgs.com/uhead/ab/2026/avatar?w=200&sig=xyz"
        assertEquals(
            urlWithQuery,
            KuaishouInitialStateParser.normalizeKuaishouImageUrl(urlWithQuery)
        )
        val urlWithFragment = "https://p66.a.kwimgs.com/uhead/ab/2026/avatar#preview"
        assertEquals(
            urlWithFragment,
            KuaishouInitialStateParser.normalizeKuaishouImageUrl(urlWithFragment)
        )
        assertEquals("", KuaishouInitialStateParser.normalizeKuaishouImageUrl("   "))
    }

    @Test
    fun initialStateParser_parsesChineseAndNumericViewerCounts() {
        assertEquals(2456L, KuaishouInitialStateParser.parseViewerCount("2456"))
        assertEquals(25_000L, KuaishouInitialStateParser.parseViewerCount("2.5万"))
        assertEquals(25_000L, KuaishouInitialStateParser.parseViewerCount("2.5w"))
        assertEquals(120_000_000L, KuaishouInitialStateParser.parseViewerCount("1.2亿"))
        assertEquals(10_000L, KuaishouInitialStateParser.parseViewerCount("1万+"))
        assertEquals(999L, KuaishouInitialStateParser.parseViewerCount("999+"))
        assertEquals(0L, KuaishouInitialStateParser.parseViewerCount(null))
        assertEquals(0L, KuaishouInitialStateParser.parseViewerCount(""))
    }

    // -------------------------------------------------------------------------
    // 2. KuaishouDanmakuCodec & Dual-Engine Danmaku Unit Tests
    // -------------------------------------------------------------------------

    @Test
    fun danmakuCodec_roundtripsNoneGzipAndAes128CbcSocketMessages_andDecodesAllPayloads() {
        // 1) CSWebEnterRoom (200) roundtrip
        val enterReq = KuaishouDanmakuCodec.EnterRoomRequest(
            token = "ws_tok_2026_abc",
            liveStreamId = "Ey64lCOyXD8",
            reconnectCount = 1,
            lastErrorCode = 0,
            expTag = "exp_v2",
            attach = "att_1",
            pageId = "AbCdEfGh12345678_1797307000000"
        )
        val enterFrame = KuaishouDanmakuCodec.encodeEnterRoomFrame(enterReq)
        val enterEnv = KuaishouDanmakuCodec.decodeSocketMessage(enterFrame)
        assertEquals(KuaishouDanmakuCodec.PAYLOAD_CS_ENTER_ROOM, enterEnv.payloadType)
        assertEquals(KuaishouDanmakuCodec.COMPRESSION_NONE, enterEnv.compressionType)
        assertEquals(enterReq, KuaishouDanmakuCodec.decodeCsWebEnterRoom(enterEnv.payload))

        // 2) CSWebHeartbeat (1) roundtrip
        val hbTs = 1797307123456L
        val hbFrame = KuaishouDanmakuCodec.encodeHeartbeatFrame(hbTs)
        val hbEnv = KuaishouDanmakuCodec.decodeSocketMessage(hbFrame)
        assertEquals(KuaishouDanmakuCodec.PAYLOAD_CS_HEARTBEAT, hbEnv.payloadType)
        assertEquals(hbTs, KuaishouDanmakuCodec.decodeCsWebHeartbeat(hbEnv.payload))

        // 3) Build synthetic SCWebFeedPush (310) with 2 comments (colored + default + hidden)
        val feedPushInner = ProtoWireWriter(256).apply {
            writeStringField(1, "2.5万") // displayWatchingCount
            writeStringField(2, "10.8万") // displayLikeCount
            writeMessageField(5) { c ->
                c.writeStringField(1, "cmt_001")
                c.writeMessageField(2) { u ->
                    u.writeStringField(1, "jiutianhu")
                    u.writeStringField(2, "王者荣耀九天狐")
                }
                c.writeStringField(3, "666李白无敌[666]")
                c.writeStringField(6, "#FF5722")
                c.writeInt32Field(7, 1) // FEED_SHOW_NORMAL
                c.writeVarintField(9, 1797307010201L)
            }
            writeMessageField(5) { c ->
                c.writeStringField(1, "cmt_hidden")
                c.writeStringField(3, "隐藏弹幕不应展示")
                c.writeInt32Field(7, 2) // FEED_HIDDEN
            }
            writeMessageField(5) { c ->
                c.writeStringField(1, "cmt_002")
                c.writeMessageField(2) { u ->
                    u.writeStringField(1, "user_b")
                    u.writeStringField(2, "路人甲")
                }
                c.writeStringField(3, "主播操作太秀了")
                c.writeStringField(6, "") // default 0xFFFFFF
            }
        }.toByteArray()

        // Verify SocketMessage roundtrip across NONE (1), GZIP (2), and AES (3)!
        for (compression in listOf(
            KuaishouDanmakuCodec.COMPRESSION_NONE,
            KuaishouDanmakuCodec.COMPRESSION_GZIP,
            KuaishouDanmakuCodec.COMPRESSION_AES
        )) {
            val encodedFrame = KuaishouDanmakuCodec.encodeSocketMessage(
                payloadType = KuaishouDanmakuCodec.PAYLOAD_SC_FEED_PUSH,
                innerPayload = feedPushInner,
                compressionType = compression
            )
            val env = KuaishouDanmakuCodec.decodeSocketMessage(encodedFrame)
            assertEquals(KuaishouDanmakuCodec.PAYLOAD_SC_FEED_PUSH, env.payloadType)
            assertEquals(compression, env.compressionType)
            assertArrayEquals(
                "Payload bytes mismatch for compressionType=$compression",
                feedPushInner,
                env.payload
            )

            val packet = KuaishouDanmakuCodec.decodeWsFrame(encodedFrame)
                as KuaishouDanmakuCodec.DecodedWsPacket.FeedPacket
            assertEquals(25_000L, packet.popularity)
            assertEquals(2, packet.comments.size)
            assertEquals("王者荣耀九天狐", packet.comments[0].userName)
            assertEquals("666李白无敌[666]", packet.comments[0].content)
            assertEquals(0xFF5722, packet.comments[0].colorRgb)
            assertEquals("路人甲", packet.comments[1].userName)
            assertEquals(0xFFFFFF, packet.comments[1].colorRgb)
        }

        // 4) Direct SC_WEB_COMMENT_FEED (111) wrapped in AES (3)
        val directCommentBytes = ProtoWireWriter(128).apply {
            writeStringField(1, "direct_111")
            writeMessageField(2) { u ->
                u.writeStringField(1, "ks_direct_uid")
                u.writeStringField(2, "直推弹幕用户")
            }
            writeStringField(3, "单条直推弹幕测试")
            writeStringField(6, "00E5FF")
            writeVarintField(9, 1797307099000L)
        }.toByteArray()

        val directAesFrame = KuaishouDanmakuCodec.encodeSocketMessage(
            payloadType = KuaishouDanmakuCodec.PAYLOAD_SC_WEB_COMMENT_FEED,
            innerPayload = directCommentBytes,
            compressionType = KuaishouDanmakuCodec.COMPRESSION_AES
        )
        val directPacket = KuaishouDanmakuCodec.decodeWsFrame(directAesFrame)
            as KuaishouDanmakuCodec.DecodedWsPacket.FeedPacket
        assertNull(directPacket.popularity)
        assertEquals(1, directPacket.comments.size)
        assertEquals("直推弹幕用户", directPacket.comments[0].userName)
        assertEquals("单条直推弹幕测试", directPacket.comments[0].content)
        assertEquals(0x00E5FF, directPacket.comments[0].colorRgb)

        // 5) SCWebEnterRoomAck (300) default vs custom heartbeat
        val emptyAck = KuaishouDanmakuCodec.decodeEnterRoomAck(ByteArray(0))
        assertEquals(20_000L, emptyAck.heartbeatIntervalMs)

        val customAckBytes = ProtoWireWriter(24).apply {
            writeVarintField(1, 1000L)
            writeVarintField(2, 5000L)
            writeVarintField(3, 15_000L)
        }.toByteArray()
        val customAckFrame = KuaishouDanmakuCodec.encodeSocketMessage(
            KuaishouDanmakuCodec.PAYLOAD_SC_ENTER_ROOM_ACK,
            customAckBytes
        )
        val ackPacket = KuaishouDanmakuCodec.decodeWsFrame(customAckFrame)
            as KuaishouDanmakuCodec.DecodedWsPacket.EnterRoomAckPacket
        assertEquals(15_000L, ackPacket.ack.heartbeatIntervalMs)
    }

    @Test
    fun danmakuClient_mobileFeedUnwrapsDoubleEncodedJson_deduplicatesAndResolvesMissingStreamId() = runBlocking {
        val pollCount = AtomicInteger(0)
        val mockClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                when {
                    req.url.host == "livev.m.chenzhongtech.com" -> {
                        // Simulate primary host 503 on poll 1 to test automatic failover to m.gifshow.com!
                        if (pollCount.get() == 0) {
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(503)
                                .message("Service Unavailable")
                                .body("".toResponseBody("text/plain".toMediaType()))
                                .build()
                        } else {
                            assertEquals("cursor_p1", req.url.queryParameter("cursor"))
                            val innerJson = """
                                {"result":1,"cursor":"cursor_p2","pullCycleSeconds":1,"currentWatchingCount":"3.2万","liveStreamFeeds":[
                                  {"content":"边界重复弹幕","author":{"userName":"用户A","userId":1001},"type":"comment","time":1797307001000},
                                  {"content":"第二轮新弹幕","author":{"userName":"用户B","userId":1002},"type":"comment","time":1797307002000}
                                ]}
                            """.trimIndent()
                            val doubleEncoded = KuaishouInitialStateParser.lenientJson.encodeToString(
                                kotlinx.serialization.serializer<String>(),
                                innerJson
                            )
                            jsonResponse(req, doubleEncoded)
                        }
                    }

                    req.url.host == "m.gifshow.com" && req.url.encodedPath == "/wap/live/feed" -> {
                        assertEquals("resolved_lsid_888", req.url.queryParameter("liveStreamId"))
                        assertNull(req.url.queryParameter("cursor"))
                        assertEquals(KuaishouCookieHelper.KUAISHOU_MOBILE_UA, req.header("User-Agent"))
                        pollCount.incrementAndGet()
                        val innerJson = """
                            {"result":1,"cursor":"cursor_p1","pullCycleSeconds":1,"currentWatchingCount":"2580","liveStreamFeeds":[
                              {"content":"边界重复弹幕","author":{"userName":"用户A","userId":1001},"type":"comment","time":1797307001000},
                              {"content":"送出了火箭","author":{"userName":"土豪"},"type":"gift","time":1797307001100}
                            ]}
                        """.trimIndent()
                        val doubleEncoded = KuaishouInitialStateParser.lenientJson.encodeToString(
                            kotlinx.serialization.serializer<String>(),
                            innerJson
                        )
                        jsonResponse(req, doubleEncoded)
                    }

                    else -> error("Unexpected request: ${req.url}")
                }
            })
            .build()

        val roomWithoutStreamId = LiveRoom(
            platform = Platform.KUAISHOU,
            roomId = "3xabtjri8u2svtg",
            title = "测试房间",
            streamerName = "测试主播"
        )

        val client = KuaishouDanmakuClient(
            room = roomWithoutStreamId,
            extractor = null,
            httpClient = mockClient,
            authStore = null,
            liveStreamIdResolver = { rid ->
                assertEquals("3xabtjri8u2svtg", rid)
                "resolved_lsid_888"
            }
        )

        val connected = CompletableDeferred<Boolean>()
        val receivedMessages = Collections.synchronizedList(ArrayList<String>())
        val popularities = Collections.synchronizedList(ArrayList<Long>())
        val secondMsgSignal = CompletableDeferred<Boolean>()

        val job = launch(Dispatchers.IO) {
            client.events.collect { ev ->
                when (ev) {
                    is DanmakuEvent.Connected -> connected.complete(true)
                    is DanmakuEvent.Popularity -> popularities.add(ev.count)
                    is DanmakuEvent.Message -> {
                        receivedMessages.add("${ev.message.userName}:${ev.message.content}")
                        if (receivedMessages.size >= 2) {
                            secondMsgSignal.complete(true)
                        }
                    }
                    else -> Unit
                }
            }
        }

        try {
            client.connect()
            assertTrue(withTimeoutOrNull(5_000L) { connected.await() } == true)
            assertTrue(withTimeoutOrNull(5_000L) { secondMsgSignal.await() } == true)

            assertEquals(
                "Boundary duplicate comment must be filtered out by 256-entry ring buffer",
                listOf("用户A:边界重复弹幕", "用户B:第二轮新弹幕"),
                receivedMessages.toList()
            )
            assertTrue(popularities.contains(2580L))
            assertTrue(popularities.contains(32_000L))
        } finally {
            client.disconnect()
            job.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 3. Stream Representation Codec Guard, Expiry, Short-Link & Anti-Throttle Tests
    // -------------------------------------------------------------------------

    @Test
    fun extractor_excludesHevcCodec12Flv_prefersH264MultiCdn_includesHlsBackup_andParsesExpiries() = runBlocking {
        val ssrHitCount = AtomicInteger(0)
        val ssrHtml = """
            <html><body><script>
            window.__INITIAL_STATE__ = {
              "liveroom": {
                "playList": [{
                  "isLiving": true,
                  "author": {
                    "id": "3xabtjri8u2svtg",
                    "name": "金铲铲依然",
                    "avatar": "//p66.a.kwimgs.com/uhead/avatar_s.jpg",
                    "description": "主播简介第一行"
                  },
                  "gameInfo": {
                    "id": 22494,
                    "name": "金铲铲之战",
                    "watchingCount": "99万+"
                  },
                  "liveStream": {
                    "id": "Ey64lCOyXD8",
                    "caption": undefined,
                    "poster": "https://live4.static.yximgs.com/live/game/screenshot/Ey64lCOyXD8~1797306663413~1",
                    "hlsPlayUrl": "https://tx-hls.pull.yximgs.com/gifshow/Ey64lCOyXD8.m3u8?txTime=6B24E080&txSecret=abc",
                    "playUrls": {
                      "hevc": {
                        "adaptationSet": {
                          "representation": [
                            {
                              "bitrate": 12000,
                              "qualityType": "4K",
                              "level": 490,
                              "name": "4K HEVC",
                              "url": "https://tx-origin.pull.yximgs.com/gifshow/Ey64lCOyXD8_GameHevc4K.flv?txTime=6B24E080"
                            }
                          ]
                        }
                      },
                      "h264": {
                        "adaptationSet": {
                          "representation": [
                            {
                              "bitrate": 2000,
                              "qualityType": "HIGH",
                              "level": 50,
                              "name": "超清",
                              "url": "https://ws-origin.pull.yximgs.com/gifshow/Ey64lCOyXD8_avc2000.flv?wsTime=1797578880"
                            },
                            {
                              "bitrate": 8000,
                              "qualityType": "BLUE_RAY",
                              "level": 130,
                              "name": "蓝光 8M",
                              "url": "https://tx-origin.pull.yximgs.com/gifshow/Ey64lCOyXD8_avc8000.flv?txTime=6B24E080"
                            },
                            {
                              "bitrate": 8000,
                              "qualityType": "BLUE_RAY",
                              "level": 130,
                              "name": "蓝光 8M",
                              "url": "https://ali-origin.pull.yximgs.com/gifshow/Ey64lCOyXD8_avc8000.flv?auth_key=1797579999-0-0-deadbeef"
                            }
                          ]
                        }
                      }
                    }
                  }
                }]
              }
            };
            </script></body></html>
        """.trimIndent()

        val homeListJson = """
            {
              "data": {
                "list": [{
                  "gameLiveInfo": [{
                    "liveInfo": [{
                      "id": "Ey64lCOyXD8",
                      "poster": "https://live4.static.yximgs.com/live/game/screenshot/Ey64lCOyXD8~1797306663413~1",
                      "caption": "金铲铲之战冲千分;不吃鸡不下播",
                      "watchingCount": "2456",
                      "living": false,
                      "type": "live",
                      "author": {
                        "id": "3xabtjri8u2svtg",
                        "name": "金铲铲依然",
                        "avatar": "https://p66.a.kwimgs.com/uhead/avatar_s.jpg"
                      },
                      "gameInfo": { "id": 22494, "name": "金铲铲之战" }
                    }]
                  }]
                }]
              }
            }
        """.trimIndent()

        val mockClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                when (req.url.encodedPath) {
                    "/live_api/home/list" -> {
                        assertNull("Public home/list must NOT carry guest Cookie", req.header("Cookie"))
                        jsonResponse(req, homeListJson)
                    }
                    "/u/3xabtjri8u2svtg" -> {
                        ssrHitCount.incrementAndGet()
                        htmlResponse(
                            req,
                            ssrHtml,
                            setCookies = listOf("did=web_0123456789abcdef0123456789abcdef; Path=/")
                        )
                    }
                    else -> error("Unexpected path: ${req.url}")
                }
            })
            .build()

        val extractor = KuaishouExtractor(
            authStore = null,
            httpClient = mockClient,
            ssrMinIntervalMs = 0L,
            enableMisc2Report = false
        )

        // 1) Seed card metadata via getPopularRooms(1) (also verifies card living:false -> LiveStatus.LIVE)
        val popular = extractor.getPopularRooms(1).getOrThrow()
        assertEquals(1, popular.size)
        assertEquals(LiveStatus.LIVE, popular[0].status)
        assertEquals(2456L, popular[0].viewerCount)
        assertTrue(popular[0].coverUrl.endsWith(".jpg"))

        // 2) Call getRoomDetail followed immediately by resolvePlayableStream -> hits /u/<id> ONLY ONCE (5s cache)
        val detail = extractor.getRoomDetail("3xabtjri8u2svtg").getOrThrow()
        assertEquals("金铲铲之战冲千分;不吃鸡不下播", detail.title)
        assertEquals(
            "Room viewerCount must preserve card viewerCount and NEVER use gameInfo.watchingCount (99万+)",
            2456L,
            detail.viewerCount
        )

        val stream = extractor.resolvePlayableStream("3xabtjri8u2svtg").getOrThrow()
        assertEquals("Expected 5s SSR snapshot cache to deduplicate /u/<id> fetch", 1, ssrHitCount.get())

        // 3) Verify playUrls.hevc (4K HEVC codecId=12) is STRICTLY excluded from FLV qualities!
        assertEquals(listOf("BLUE_RAY", "HIGH"), stream.qualities.map { it.id })
        assertTrue(stream.qualities.none { it.name.contains("HEVC", ignoreCase = true) || it.id == "4K" })
        assertEquals("BLUE_RAY", stream.currentQuality.id)
        assertEquals("tx", stream.currentLine.id)
        assertEquals("腾讯 CDN", stream.currentLine.name)
        assertEquals(StreamFormat.FLV, stream.format)
        assertEquals(0x6B24E080L, stream.expiresAtEpochSec)

        // Verify CDN lines include 腾讯 CDN, 阿里 CDN, and HLS 备用线路
        assertEquals(
            listOf("腾讯 CDN", "阿里 CDN", "HLS 备用线路"),
            stream.lines.map { it.name }
        )

        // Switch to 阿里 CDN -> verifies auth_key 10-digit prefix expiry parsing
        val aliStream = extractor.resolvePlayableStream(
            roomId = "3xabtjri8u2svtg",
            preferredQualityId = "BLUE_RAY",
            preferredLineId = "ali"
        ).getOrThrow()
        assertEquals("ali", aliStream.currentLine.id)
        assertEquals("阿里 CDN", aliStream.currentLine.name)
        assertEquals(1797579999L, aliStream.expiresAtEpochSec)

        // Switch to HIGH quality -> verifies decimal wsTime expiry & 网宿 CDN
        val wsStream = extractor.resolvePlayableStream(
            roomId = "3xabtjri8u2svtg",
            preferredQualityId = "HIGH"
        ).getOrThrow()
        assertEquals("ws", wsStream.currentLine.id)
        assertEquals("网宿 CDN", wsStream.currentLine.name)
        assertEquals(1797578880L, wsStream.expiresAtEpochSec)

        // Switch to HLS 备用线路 -> verifies StreamFormat.HLS
        val hlsStream = extractor.resolvePlayableStream(
            roomId = "3xabtjri8u2svtg",
            preferredLineId = "hls"
        ).getOrThrow()
        assertEquals("hls", hlsStream.currentLine.id)
        assertEquals("HLS 备用线路", hlsStream.currentLine.name)
        assertEquals(StreamFormat.HLS, hlsStream.format)
        assertTrue(hlsStream.url.contains(".m3u8"))

        // Verify additional CDN label mappings (hw, bd) and Wangsu hlsPlayUrl sidc=...tsc=origin sanitization
        assertEquals("华为 CDN", KuaishouExtractor.inferCdnStreamLine("https://hw-origin.pull.yximgs.com/live/a.flv").name)
        assertEquals("百度 CDN", KuaishouExtractor.inferCdnStreamLine("https://bd-origin.pull.yximgs.com/live/a.flv").name)
        assertEquals(
            "https://ws-origin.hlspull.yximgs.com/gifshow/a.m3u8?wsTime=6b22162c&wsSecret=abc&tsc=origin&oidc=edgeWm&sidc=201230",
            KuaishouExtractor.normalizeMediaStreamUrl(
                "https://ws-origin.hlspull.yximgs.com/gifshow/a.m3u8?wsTime=6b22162c&wsSecret=abc&tsc=origin&oidc=edgeWm&sidc=201230tsc=origin"
            )
        )
    }

    @Test
    fun extractor_resolvesShortLinksStoppingBeforeKwaiSchemeAnd404_andPerformsBoundedAnonymousFallback() = runBlocking {
        val authStore = FakeAuthStore("kuaishou.live.web_st=throttled_user_st; userId=889900; did=web_userdid")
        val www404Hit = AtomicInteger(0)

        val mockClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                when {
                    req.url.host == "v.kuaishou.com" && req.url.encodedPath == "/shortA" -> {
                        // Hop 1 redirects to www.kuaishou.com/u/TargetPid123 (which would 404 on PC if followed!)
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(302)
                            .message("Found")
                            .header("Location", "https://www.kuaishou.com/u/TargetPid123?shareMethod=card")
                            .body("".toResponseBody(null))
                            .build()
                    }

                    req.url.host == "www.kuaishou.com" && req.url.encodedPath.startsWith("/u/") -> {
                        www404Hit.incrementAndGet()
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(404)
                            .message("Not Found")
                            .body("404".toResponseBody("text/plain".toMediaType()))
                            .build()
                    }

                    req.url.host == "www.kuaishou.com" && req.url.encodedPath == "/f/tokXYZ" -> {
                        // Hop redirects to custom kwai:// scheme carrying principalId
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(302)
                            .message("Found")
                            .header("Location", "kwai://live/play?principalId=KwaiSchemePid99")
                            .body("".toResponseBody(null))
                            .build()
                    }

                    req.url.host == "live.kuaishou.com" && req.url.encodedPath == "/u/TargetPid123" -> {
                        val sentCookie = req.header("Cookie").orEmpty()
                        if (sentCookie.contains("throttled_user_st")) {
                            // Simulate account-level risk-control captcha page when logged-in cookie is sent
                            htmlResponse(req, "<html><body>安全验证 captcha challenge</body></html>")
                        } else {
                            // Anonymous fallback succeeds with H.264 stream!
                            htmlResponse(
                                req,
                                """
                                <html><body><script>
                                window.__INITIAL_STATE__ = {
                                  "liveroom": {"playList": [{
                                    "isLiving": true,
                                    "author": {"id": "TargetPid123", "name": "匿名回退成功主播"},
                                    "liveStream": {
                                      "id": "ls_anon_1",
                                      "caption": "正常开播中",
                                      "playUrls": {"h264": {"adaptationSet": {"representation": [
                                        {"bitrate": 4000, "qualityType": "SUPER", "level": 70, "name": "蓝光 4M", "url": "https://tx-origin.pull.yximgs.com/gifshow/ls_anon_1.flv?txTime=6B24E080"}
                                      ]}}}
                                    }
                                  }]}
                                };
                                </script></body></html>
                                """.trimIndent()
                            )
                        }
                    }

                    else -> error("Unexpected request: ${req.url}")
                }
            })
            .build()

        val extractor = KuaishouExtractor(
            authStore = authStore,
            httpClient = mockClient,
            ssrMinIntervalMs = 0L,
            enableMisc2Report = false
        )

        // Direct URL fast-path extraction checks
        assertEquals(
            "3xabtjri8u2svtg",
            extractor.resolvePrincipalId("https://live.kuaishou.com/u/3xabtjri8u2svtg")
        )
        assertEquals(
            "3xabtjri8u2svtg",
            extractor.resolvePrincipalId("https://m.gifshow.com/fw/live/3xabtjri8u2svtg?fid=123")
        )
        assertEquals(
            "KwaiSchemePid99",
            extractor.resolvePrincipalId("ks_f:tokXYZ")
        )

        // Short-link resolution + bounded anonymous fallback check
        val room = extractor.getRoomDetail("v.kuaishou.com:shortA").getOrThrow()
        assertEquals("TargetPid123", room.realRoomId)
        assertEquals("匿名回退成功主播", room.streamerName)
        assertEquals(0, www404Hit.get())

        val stream = extractor.resolvePlayableStream("TargetPid123").getOrThrow()
        assertFalse(
            "Rejected user cookie must NOT be attached to anonymous fallback CDN stream headers",
            stream.headers.containsKey("Cookie")
        )
        assertTrue(
            "Bounded anonymous fallback must NOT erase user's stored cookie in PlatformAuthStore",
            authStore.getCookie(Platform.KUAISHOU).contains("throttled_user_st")
        )
    }

    @Test
    fun extractor_nonGameboardCursorPaginationAndSearchLiteralLssid() = runBlocking {
        val observedUrls = Collections.synchronizedList(ArrayList<String>())
        val mockClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                observedUrls.add(req.url.toString())
                assertNull("Guest category/search must NOT carry cookies", req.header("Cookie"))

                when {
                    req.url.encodedPath == "/live_api/non-gameboard/list" -> {
                        val page = req.url.queryParameter("page")
                        if (page == "1") {
                            assertNull(req.url.queryParameter("cursor"))
                            jsonResponse(
                                req,
                                """
                                {"data":{"cursor":"375_769073717","hasMore":true,"list":[
                                  {"id":"ls1","caption":"才艺1","author":{"id":"AuthorOne","name":"主播1"}},
                                  {"id":"ls2","caption":"才艺2","author":{"id":"AuthorTwo","name":"主播2"}}
                                ]}}
                                """.trimIndent()
                            )
                        } else {
                            assertEquals("375_769073717", req.url.queryParameter("cursor"))
                            jsonResponse(
                                req,
                                """
                                {"data":{"cursor":"217_730448831","hasMore":true,"list":[
                                  {"id":"ls2_dup","caption":"才艺2","author":{"id":"authortwo","name":"主播2大小写重复"}},
                                  {"id":"ls3","caption":"才艺3","author":{"id":"AuthorThree","name":"主播3"}}
                                ]}}
                                """.trimIndent()
                            )
                        }
                    }

                    req.url.encodedPath == "/live_api/search/author" -> {
                        assertTrue(
                            "Search URL must preserve literal &lssid= parameter: ${req.url}",
                            req.url.encodedQuery?.contains("lssid=") == true
                        )
                        jsonResponse(
                            req,
                            """
                            {"data":{"result":1,"ussid":"ussid_next_p2","list":[
                              {"id":"off_1","name":"未开播主播","living":false,"bannedStatus":{"banned":false}},
                              {"id":"ban_1","name":"封禁主播","living":true,"bannedStatus":{"banned":true}},
                              {"id":"live_1","name":"开播主播","living":true,"bannedStatus":{"banned":false},"counts":{"fan":"88.5w"}}
                            ]}}
                            """.trimIndent()
                        )
                    }

                    else -> error("Unexpected request: ${req.url}")
                }
            })
            .build()

        val extractor = KuaishouExtractor(
            authStore = null,
            httpClient = mockClient,
            ssrMinIntervalMs = 0L,
            enableMisc2Report = false
        )

        val nonGameCat = LiveCategory(
            platform = Platform.KUAISHOU,
            id = "1000004",
            parentId = "6",
            name = "才艺"
        )
        val p1 = extractor.getCategoryRooms(nonGameCat, page = 1).getOrThrow()
        val p2 = extractor.getCategoryRooms(nonGameCat, page = 2).getOrThrow()
        assertEquals(listOf("AuthorOne", "AuthorTwo"), p1.map { it.roomId })
        assertEquals(
            "Case-insensitive cross-page duplicate 'authortwo' must be filtered out on page 2",
            listOf("AuthorThree"),
            p2.map { it.roomId }
        )

        val searchResults = extractor.searchRooms("王者荣耀", page = 1).getOrThrow()
        assertEquals(
            "Banned authors must be excluded and LIVE sorted ahead of OFFLINE",
            listOf("live_1", "off_1"),
            searchResults.map { it.roomId }
        )
        assertEquals(LiveStatus.LIVE, searchResults[0].status)
        assertEquals(LiveStatus.OFFLINE, searchResults[1].status)
    }

    // -------------------------------------------------------------------------
    // 4. KuaishouCookieHelper & KuaishouQrLoginClient Mock Flow Tests
    // -------------------------------------------------------------------------

    @Test
    fun cookieHelper_sanitizesMergesValidatesAuthAndGeneratesSyntheticDid() {
        val dirtyCookie = "did=web_abc123;\r\nuserId=987654321;\nkuaishou.live.web_st=st_token_xyz; emptyKey= ; bad=deleted"
        val sanitized = KuaishouCookieHelper.sanitizeCookieHeader(dirtyCookie)
        assertFalse(sanitized.contains('\r') || sanitized.contains('\n'))
        assertTrue(KuaishouCookieHelper.hasAuthenticatedToken(sanitized))
        assertEquals("987654321", KuaishouCookieHelper.extractUserId(sanitized))
        assertEquals("UID: 987654321", KuaishouCookieHelper.extractUserSummary(sanitized))

        assertFalse(KuaishouCookieHelper.hasAuthenticatedToken("did=web_onlyguest; clientid=3"))
        assertTrue(KuaishouCookieHelper.hasAuthenticatedToken("passToken=master_sso_tok; userId=123"))

        val merged = KuaishouCookieHelper.mergeCookies(
            "did=web_old; clientid=3",
            "did=web_new; kuaishou.live.web_ph=ph_456"
        )
        assertEquals("web_new", KuaishouCookieHelper.getCookieValue(merged, "did"))
        assertEquals("3", KuaishouCookieHelper.getCookieValue(merged, "clientid"))
        assertEquals("ph_456", KuaishouCookieHelper.getCookieValue(merged, "kuaishou.live.web_ph"))

        val (did, didv) = KuaishouCookieHelper.generateSyntheticDidPair(1797307000123L)
        assertTrue("Expected web_<32hex>, got $did", Regex("^web_[0-9a-f]{32}$").matches(did))
        assertEquals("1797307000123", didv)
    }

    @Test
    fun qrLoginClient_completesFullSsoLongPollAndStsExchangeFlow_andHandles707Expiry() = runBlocking {
        val authStore = FakeAuthStore()
        val scanCallCount = AtomicInteger(0)
        val acceptCallCount = AtomicInteger(0)
        val base64Png = Base64.getEncoder().encodeToString(sampleValidPngBytes)

        val mockClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                when {
                    req.url.host == "id.kuaishou.com" && req.url.encodedPath == "/rest/c/infra/ks/qr/start" -> {
                        val form = readFormBody(req)
                        assertEquals("sid=kuaishou.live.web", form)
                        assertTrue(req.header("Cookie").orEmpty().contains("did=web_"))
                        jsonResponse(
                            req,
                            """
                            {
                              "result": 1,
                              "expireTime": ${System.currentTimeMillis() + 300_000L},
                              "qrUrl": "https://qr.kuaishou.com/l/tok_alpha",
                              "qrLoginToken": "tok_alpha",
                              "qrLoginSignature": "sig_beta",
                              "imageData": "$base64Png",
                              "sid": "kuaishou.live.web"
                            }
                            """.trimIndent()
                        )
                    }

                    req.url.host == "id.kuaishou.com" && req.url.encodedPath == "/rest/c/infra/ks/qr/scanResult" -> {
                        val form = readFormBody(req)
                        if (form.contains("tok_expired")) {
                            jsonResponse(req, """{"result":707,"error_msg":"登录二维码已过期"}""")
                        } else if (scanCallCount.getAndIncrement() == 0) {
                            // Step 2a: Long-poll timeout -> WaitingScan
                            throw SocketTimeoutException("Read timed out waiting for QR scan")
                        } else {
                            // Step 2b: Scanned on mobile -> ScannedWaitingConfirm
                            jsonResponse(req, """{"result":1,"user":{"user_id":66889900}}""")
                        }
                    }

                    req.url.host == "id.kuaishou.com" && req.url.encodedPath == "/rest/c/infra/ks/qr/acceptResult" -> {
                        val form = readFormBody(req)
                        assertTrue(form.contains("sid=kuaishou.live.web"))
                        if (acceptCallCount.getAndIncrement() == 0) {
                            // Step 3a: Long-poll timeout while user hasn't tapped Confirm -> ScannedWaitingConfirm
                            throw InterruptedIOException("timeout")
                        } else {
                            // Step 3b: Confirmed -> returns qrToken
                            jsonResponse(req, """{"result":1,"qrToken":"qr_final_ticket_99","sid":"kuaishou.live.web"}""")
                        }
                    }

                    req.url.host == "id.kuaishou.com" && req.url.encodedPath == "/pass/kuaishou/login/qr/callback" -> {
                        val form = readFormBody(req)
                        assertTrue(form.contains("qrToken=qr_final_ticket_99"))
                        jsonResponse(
                            req,
                            """
                            {
                              "result": 1,
                              "userId": 66889900,
                              "passToken": "pass_tok_master",
                              "kuaishou.live.web_st": "live_web_st_from_cb",
                              "kuaishou.live.web.at": "live_web_at_from_cb"
                            }
                            """.trimIndent(),
                            setCookies = listOf("passToken=pass_tok_master; Domain=.kuaishou.com; Path=/")
                        )
                    }

                    req.url.host == "id.kuaishou.com" && req.url.encodedPath == "/pass/kuaishou/login/passToken" -> {
                        // 2-hop STS redirect to live.kuaishou.com/rest/infra/sts
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(302)
                            .message("Found")
                            .header(
                                "Location",
                                "https://live.kuaishou.com/rest/infra/sts?authToken=at_xyz&followUrl=https%3A%2F%2Flive.kuaishou.com%2F"
                            )
                            .body("".toResponseBody(null))
                            .build()
                    }

                    req.url.host == "live.kuaishou.com" && req.url.encodedPath == "/rest/infra/sts" -> {
                        jsonResponse(
                            req,
                            """{"result":1}""",
                            setCookies = listOf(
                                "kuaishou.live.web_st=live_web_st_minted; Domain=live.kuaishou.com; Path=/",
                                "kuaishou.live.web_ph=live_web_ph_minted; Domain=live.kuaishou.com; Path=/",
                                "userId=66889900; Domain=live.kuaishou.com; Path=/"
                            )
                        )
                    }

                    req.url.host == "live.kuaishou.com" && req.url.encodedPath == "/" -> {
                        htmlResponse(
                            req,
                            "<html></html>",
                            setCookies = listOf(
                                "clientid=3; Path=/",
                                "client_key=65890b29; Path=/",
                                "kpn=GAME_ZONE; Path=/",
                                "kuaishou.live.bfb1s=bfb1s_seed; Path=/"
                            )
                        )
                    }

                    else -> error("Unexpected QR mock request: ${req.url}")
                }
            })
            .build()

        val qrClient = KuaishouQrLoginClient(httpClient = mockClient, authStore = authStore)
        val session = qrClient.createQrLoginSession().getOrThrow()
        assertEquals(Platform.KUAISHOU, session.platform)
        assertTrue(session.qrContentUrl.startsWith("data:image/png;base64,"))
        assertArrayEquals(sampleValidPngBytes, QrCodeGenerator.decodeBase64PngDataUri(session.qrContentUrl))

        // Poll 1: scanResult timeout -> WaitingScan
        assertEquals(QrPollStatus.WaitingScan, qrClient.pollQrLoginSession(session).getOrThrow())

        // Poll 2: scanResult result=1 -> ScannedWaitingConfirm
        assertEquals(QrPollStatus.ScannedWaitingConfirm, qrClient.pollQrLoginSession(session).getOrThrow())

        // Poll 3: acceptResult timeout -> ScannedWaitingConfirm
        assertEquals(QrPollStatus.ScannedWaitingConfirm, qrClient.pollQrLoginSession(session).getOrThrow())

        // Poll 4: acceptResult result=1 -> callback + 2-hop STS + live.kuaishou.com/ -> Success
        val finalStatus = qrClient.pollQrLoginSession(session).getOrThrow()
        assertTrue("Expected QrPollStatus.Success, got $finalStatus", finalStatus is QrPollStatus.Success)
        val success = finalStatus as QrPollStatus.Success
        assertEquals("UID: 66889900", success.userSummary)
        assertEquals("live_web_st_minted", KuaishouCookieHelper.getCookieValue(success.cookie, "kuaishou.live.web_st"))
        assertEquals("live_web_ph_minted", KuaishouCookieHelper.getCookieValue(success.cookie, "kuaishou.live.web_ph"))
        assertEquals("pass_tok_master", KuaishouCookieHelper.getCookieValue(success.cookie, "passToken"))
        assertEquals("66889900", KuaishouCookieHelper.getCookieValue(success.cookie, "userId"))
        assertEquals("GAME_ZONE", KuaishouCookieHelper.getCookieValue(success.cookie, "kpn"))
        assertEquals(success.cookie, authStore.getCookie(Platform.KUAISHOU))

        // Also verify result == 707 maps to QrPollStatus.Expired
        val expiredMock = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                if (req.url.encodedPath.endsWith("/qr/start")) {
                    jsonResponse(
                        req,
                        """{"result":1,"qrUrl":"https://qr.kuaishou.com/l/tok_expired","qrLoginToken":"tok_expired","qrLoginSignature":"sig_exp"}"""
                    )
                } else {
                    jsonResponse(req, """{"result":707,"error_msg":"登录二维码已过期"}""")
                }
            })
            .build()
        val expClient = KuaishouQrLoginClient(httpClient = expiredMock)
        val expSession = expClient.createQrLoginSession().getOrThrow()
        assertEquals("https://qr.kuaishou.com/l/tok_expired", expSession.qrContentUrl)
        assertTrue(expClient.pollQrLoginSession(expSession).getOrThrow() is QrPollStatus.Expired)
    }

    @Test
    fun `resolveFutureStreamExpiryEpochSec discards Wangsu issue-time wsTime while keeping future txTime and auth_key`() {
        val nowSec = 1_800_000_000L
        val issueHex = java.lang.Long.toHexString(nowSec)
        val futureHex = java.lang.Long.toHexString(nowSec + 86_400L)

        // Wangsu wsTime == issue-time (~= nowSec) must be filtered to null so HLS/FLV never enters a 15s/30s renewal loop
        assertNull(
            KuaishouExtractor.resolveFutureStreamExpiryEpochSec(
                "https://ws-origin.hlspull.yximgs.com/gifshow/stream.m3u8?wsSecret=abc&wsTime=$issueHex",
                nowEpochSec = nowSec
            )
        )
        // Tencent txTime (+24h) and Ali auth_key (+2h) are preserved
        assertEquals(
            nowSec + 86_400L,
            KuaishouExtractor.resolveFutureStreamExpiryEpochSec(
                "https://tx-origin.pull.yximgs.com/gifshow/stream.flv?txSecret=abc&txTime=$futureHex",
                nowEpochSec = nowSec
            )
        )
        assertEquals(
            nowSec + 7200L,
            KuaishouExtractor.resolveFutureStreamExpiryEpochSec(
                "https://ali-origin.pull.yximgs.com/gifshow/stream.flv?auth_key=${nowSec + 7200L}-0-0-deadbeef",
                nowEpochSec = nowSec
            )
        )
    }

    // -------------------------------------------------------------------------
    // Test Helpers
    // -------------------------------------------------------------------------

    private fun readFormBody(req: Request): String {
        val buf = Buffer()
        req.body?.writeTo(buf)
        return buf.readUtf8()
    }

    private fun jsonResponse(
        req: Request,
        body: String,
        code: Int = 200,
        setCookies: List<String> = emptyList()
    ): Response {
        val builder = Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("OK")
            .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
        for (ck in setCookies) {
            builder.addHeader("Set-Cookie", ck)
        }
        return builder.build()
    }

    private fun htmlResponse(
        req: Request,
        html: String,
        code: Int = 200,
        setCookies: List<String> = emptyList()
    ): Response {
        val builder = Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("OK")
            .body(html.toResponseBody("text/html; charset=utf-8".toMediaType()))
        for (ck in setCookies) {
            builder.addHeader("Set-Cookie", ck)
        }
        return builder.build()
    }
}
