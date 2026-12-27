package io.github.kasuganobot.stream.platform.douyu

import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.LiveCategory
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.platform.PlatformAuthStore
import io.github.kasuganobot.stream.core.platform.RoomUnavailableException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class DouyuUnitTest {

    @Test
    fun `DouyuEncryptionSigner computes exact multi-step white-key MD5 chain`() {
        val randStr = "r4nd0mSeed"
        val key = "wh1teKey2026"
        val roomId = "6496945"
        val ts = 1797238000L

        // Manual step-by-step MD5 chain for enc_time = 3, is_special = 0
        val s1 = NetworkClientFactory.md5Hex(randStr + key)
        val s2 = NetworkClientFactory.md5Hex(s1 + key)
        val s3 = NetworkClientFactory.md5Hex(s2 + key)
        val expectedNormal = NetworkClientFactory.md5Hex(s3 + key + "$roomId$ts")

        val actualNormal = DouyuEncryptionSigner.computeAuth(
            randStr = randStr,
            key = key,
            encTime = 3,
            isSpecial = 0,
            realRoomId = roomId,
            tsEpochSec = ts
        )
        assertEquals(expectedNormal, actualNormal)

        // When is_special == 1, suffix MUST be empty string
        val expectedSpecial = NetworkClientFactory.md5Hex(s3 + key)
        val actualSpecial = DouyuEncryptionSigner.computeAuth(
            randStr = randStr,
            key = key,
            encTime = 3,
            isSpecial = 1,
            realRoomId = roomId,
            tsEpochSec = ts
        )
        assertEquals(expectedSpecial, actualSpecial)

        val descriptor = DouyuEncryptionDescriptor(
            did = "abcdef0123456789abcdef0123456789",
            key = key,
            randStr = randStr,
            encTime = 3,
            encData = "encPayloadXYZ",
            isSpecial = 0,
            expireAtEpochSec = ts + 3600L,
            fetchedAtMs = ts * 1000L
        )
        val form = DouyuEncryptionSigner.buildSignedForm(
            descriptor = descriptor,
            realRoomId = roomId,
            tsEpochSec = ts,
            cdn = "hw-h5",
            rate = "0"
        ).toFormMap()

        assertEquals("encPayloadXYZ", form["enc_data"])
        assertEquals(ts.toString(), form["tt"])
        assertEquals("abcdef0123456789abcdef0123456789", form["did"])
        assertEquals(expectedNormal, form["auth"])
        assertEquals("hw-h5", form["cdn"])
        assertEquals("0", form["rate"])
        assertEquals("Douyu_new", form["ver"])
        assertEquals("0", form["iar"])
        assertEquals("0", form["ive"])
        assertEquals("0", form["hevc"])
        assertEquals("0", form["fa"])
    }

    @Test
    fun `DouyuEncryptionSigner caches descriptor 5m per did and enforces 30s expiry guard`() = runBlocking {
        val getEncCalls = AtomicInteger(0)
        val mockClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                getEncCalls.incrementAndGet()
                val body = """
                    {
                      "error": 0,
                      "msg": "ok",
                      "data": {
                        "key": "k_${getEncCalls.get()}",
                        "rand_str": "r_${getEncCalls.get()}",
                        "enc_time": 2,
                        "enc_data": "ed_${getEncCalls.get()}",
                        "is_special": 0,
                        "expire_at": 2000
                      }
                    }
                """.trimIndent()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()

        val signer = DouyuEncryptionSigner(mockClient)
        val authA = DouyuCookieSanitizer.sanitize(null, fallbackDid = "did_a")
        val authB = DouyuCookieSanitizer.sanitize(null, fallbackDid = "did_b")

        val baseMs = 1_500_000L // 1500s, expire_at = 2000s (500s remaining)
        val d1 = signer.getOrFetchDescriptor(authA, nowMs = baseMs)
        val d2 = signer.getOrFetchDescriptor(authA, nowMs = baseMs + 4 * 60 * 1000L) // +240s (< 5m, 260s before expire)
        assertEquals(1, getEncCalls.get())
        assertEquals(d1.key, d2.key)

        // Different did fetches independently
        val dB = signer.getOrFetchDescriptor(authB, nowMs = baseMs + 10_000L)
        assertEquals(2, getEncCalls.get())
        assertEquals("k_2", dB.key)

        // Within 30s expiry guard (now = 1975s, expire_at = 2000s -> <= now + 30) triggers refresh
        // (and rejects if newly returned descriptor is also expired)
        assertFalse(d1.isValidAt(1_975_000L))
    }

    @Test
    fun `DouyuCookieSanitizer strictly strips dy_auth LTP0 PHPSESSID and unpaired H5 tokens`() {
        val rawDirty = "Cookie: dy_auth=webSecret; LTP0=renewSecret; PHPSESSID=sess123; " +
            "acf_auth=h5AuthVal; acf_jwt_token=h5JwtVal; dy_did=customDid999; Hm_lvt_abc=12345"
        val sanitized = DouyuCookieSanitizer.sanitize(rawDirty, fallbackDid = "fallbackDid")

        assertTrue(sanitized.hasH5Session)
        assertEquals("customDid999", sanitized.did)
        assertEquals(
            "acf_auth=h5AuthVal; acf_jwt_token=h5JwtVal; dy_did=customDid999; acf_did=customDid999",
            sanitized.cookieHeader
        )
        assertFalse(sanitized.cookieHeader.contains("dy_auth"))
        assertFalse(sanitized.cookieHeader.contains("LTP0"))
        assertFalse(sanitized.cookieHeader.contains("PHPSESSID"))
        assertFalse(sanitized.cookieHeader.contains("Hm_lvt"))

        // Unpaired acf_auth (missing acf_jwt_token) must NOT be sent to avoid Douyu edge 403
        val unpaired = DouyuCookieSanitizer.sanitize(
            "acf_auth=onlyOneToken; dy_auth=webToken; acf_did=didOnly1",
            fallbackDid = "fallbackDid"
        )
        assertFalse(unpaired.hasH5Session)
        assertEquals("dy_did=didOnly1; acf_did=didOnly1", unpaired.cookieHeader)
    }

    @Test
    fun `DouyuExtractor resolvePlayableStream performs single H5 request sorts scdn last sets TTL and retries or falls back`() =
        runBlocking {
            val getEncCount = AtomicInteger(0)
            val h5PlayCount = AtomicInteger(0)
            val capturedCookies = Collections.synchronizedList(ArrayList<String>())

            val fakeAuthStore = object : PlatformAuthStore {
                private val state = MutableStateFlow(
                    mapOf(
                        Platform.DOUYU to "dy_auth=badWebToken; LTP0=badLtp; PHPSESSID=badPhp; " +
                            "acf_auth=goodAcf; acf_jwt_token=goodJwt; dy_did=testDid32"
                    )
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

            val nowSec = System.currentTimeMillis() / 1000L
            val mockClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    req.header("Cookie")?.let(capturedCookies::add)
                    val path = req.url.encodedPath
                    val jsonBody = when {
                        path.contains("getEncryption") -> {
                            getEncCount.incrementAndGet()
                            """
                            {
                              "error": 0,
                              "data": {
                                "key": "unitKey",
                                "rand_str": "unitRand",
                                "enc_time": 2,
                                "enc_data": "unitEncData",
                                "is_special": 0,
                                "expire_at": ${nowSec + 3600}
                              }
                            }
                            """.trimIndent()
                        }
                        path.contains("getH5PlayV1") -> {
                            val attempt = h5PlayCount.incrementAndGet()
                            val formBuf = Buffer()
                            req.body?.writeTo(formBuf)
                            val formText = formBuf.readUtf8()
                            assertTrue(formText.contains("ver=Douyu_new"))
                            assertTrue(formText.contains("iar=0"))
                            assertTrue(formText.contains("hevc=0"))

                            if (attempt == 1) {
                                // Simulate first-attempt stale signature error to verify 1x force-refresh retry
                                """{"error": 501, "msg": "stale auth"}"""
                            } else {
                                """
                                {
                                  "error": 0,
                                  "msg": "ok",
                                  "data": {
                                    "room_id": 6496945,
                                    "rtmp_url": "https://hw3a.douyucdn2.cn/live",
                                    "rtmp_live": "6496945rTest_8000.flv?wsAuth=abc&amp;token=web-h5",
                                    "rtmp_cdn": "hw-h5",
                                    "rate": 0,
                                    "cdnsWithName": [
                                      {"name": "线路1", "cdn": "scdnctzhjhz"},
                                      {"name": "线路7", "cdn": "hw-h5"},
                                      {"name": "线路2", "cdn": "scdnctanhhf"},
                                      {"name": "线路5", "cdn": "ws-h5"}
                                    ],
                                    "multirates": [
                                      {"name": "原画1080P60", "rate": 0, "bit": 8000},
                                      {"name": "蓝光4M", "rate": 4, "bit": 4000},
                                      {"name": "超清", "rate": 3, "bit": 2000}
                                    ]
                                  }
                                }
                                """.trimIndent()
                            }
                        }
                        else -> error("Unexpected URL ${req.url}")
                    }
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(jsonBody.toResponseBody("application/json".toMediaType()))
                        .build()
                })
                .build()

            val extractor = DouyuExtractor(authStore = fakeAuthStore, httpClient = mockClient)
            val stream = extractor.resolvePlayableStream("6496945").getOrThrow()

            // Attempt 1 failed -> forced 1x refresh on attempt 2, then succeeded
            assertEquals(2, getEncCount.get())
            assertEquals(2, h5PlayCount.get())

            // Second call reuses cached descriptor & takes strictly 1 getH5PlayV1 call (NO N×M storm!)
            val stream2 = extractor.resolvePlayableStream("6496945").getOrThrow()
            assertEquals(2, getEncCount.get())
            assertEquals(3, h5PlayCount.get())

            // Cookie hygiene verified on every outbound request AND attached to logged-in FLV stream headers
            val expectedSanitizedCookie =
                "acf_auth=goodAcf; acf_jwt_token=goodJwt; dy_did=testDid32; acf_did=testDid32"
            assertTrue(capturedCookies.isNotEmpty())
            for (ck in capturedCookies) {
                assertEquals(expectedSanitizedCookie, ck)
            }
            assertEquals(expectedSanitizedCookie, stream.headers["Cookie"])
            assertEquals(expectedSanitizedCookie, stream.candidateUrls.first().headers["Cookie"])

            // Qualities preserve Douyu multirates order
            assertEquals(listOf("0", "4", "3"), stream2.qualities.map { it.id })
            assertEquals("0", stream2.currentQuality.id)
            assertEquals("https://hw3a.douyucdn2.cn/live/6496945rTest_8000.flv?wsAuth=abc&token=web-h5", stream.url)

            // Lines stable-sort scdn* P2P nodes LAST
            assertEquals(
                listOf("hw-h5", "ws-h5", "scdnctzhjhz", "scdnctanhhf"),
                stream.lines.map { it.id }
            )
            assertEquals("hw-h5", stream.currentLine.id)

            // Logged-in session with absent/0 expire param must NOT force artificial 290s splicing
            assertNull(stream.expiresAtEpochSec)
        }

    @Test
    fun `DouyuExtractor falls back to WeChat mini-program wxapp when H5 fails and maps replay status and viewer counts`() =
        runBlocking {
            val mockClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    val url = req.url.toString()
                    val body = when {
                        url.contains("getEncryption") -> """{"error": 999, "msg": "h5 down"}"""
                        url.contains("wxapp.douyucdn.cn/api/wechatsearch/nc/search/multiv2") -> """
                            {
                              "error": 0,
                              "data": {
                                "recom": {
                                  "roomId": 6496945,
                                  "isLive": 1,
                                  "roomName": "备用测试",
                                  "nickname": "主播A",
                                  "stream": "https://openflv-hw.douyucdn2.cn/live/6496945r_2000.flv?wsAuth=wx123"
                                }
                              }
                            }
                        """.trimIndent()
                        url.contains("/betard/9999") -> """
                            {
                              "room": {
                                "room_id": 9999,
                                "room_name": "经典赛事轮播&nbsp;24小时",
                                "nickname": "YYF",
                                "room_src": "asrpic/261214/9999_cover.avif/dy1",
                                "avatar_mid": "avatar_v3/202009/abcdef123456",
                                "second_lvl_name": "DOTA2",
                                "show_status": 1,
                                "videoLoop": 1,
                                "room_biz_all": {"hot": "12.5万"}
                              }
                            }
                        """.trimIndent()
                        else -> error("Unexpected URL $url")
                    }
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(body.toResponseBody("application/json".toMediaType()))
                        .build()
                })
                .build()

            val extractor = DouyuExtractor(httpClient = mockClient)
            val fallbackStream = extractor.resolvePlayableStream("6496945").getOrThrow()
            assertEquals("wxapp", fallbackStream.currentLine.id)
            assertEquals("https://openflv-hw.douyucdn2.cn/live/6496945r_2000.flv?wsAuth=wx123", fallbackStream.url)
            assertNotNull(fallbackStream.expiresAtEpochSec)

            val replayRoom = extractor.getRoomDetail("9999").getOrThrow()
            assertEquals(LiveStatus.REPLAY, replayRoom.status)
            assertEquals("经典赛事轮播 24小时", replayRoom.title)
            assertEquals(125_000L, replayRoom.viewerCount)
            assertEquals("https://rpic.douyucdn.cn/asrpic/261214/9999_cover.avif/dy2", replayRoom.coverUrl)
            assertEquals(
                "https://apic.douyucdn.cn/upload/avatar_v3/202009/abcdef123456_big.jpg",
                replayRoom.streamerAvatar
            )

            // Viewer count parser edge cases
            assertEquals(12_000L, DouyuExtractor.parseViewerCount("1.2万"))
            assertEquals(2_511_000L, DouyuExtractor.parseViewerCount("251.1万"))
            assertEquals(150_000_000L, DouyuExtractor.parseViewerCount("1.5亿"))
            assertEquals(856L, DouyuExtractor.parseViewerCount("856"))
            assertEquals(0L, DouyuExtractor.parseViewerCount(""))

            // Danmaku client always binds realRoomId (never short roomId or ownerUID)
            val vanityRoom = LiveRoom(
                platform = Platform.DOUYU,
                roomId = "123",
                realRoomId = "6496945",
                title = "Test",
                streamerName = "Tester"
            )
            val dmClient = extractor.createDanmakuClient(vanityRoom) as DouyuDanmakuClient
            assertEquals("6496945", dmClient.realRoomId)
        }

    @Test
    fun `DouyuSttCodec frames UTF-8 lengths little-endian unframes fragmented multi-packets unescapes S before A and maps 7 colors`() {
        // 1. UTF-8 byte length verification with CJK + Emoji (4-byte UTF-8 surrogate pair!)
        val cjkMsg = "type@=chatmsg/nn@=斗鱼测试/txt@=冲冲冲🔥666/"
        val utf8Bytes = cjkMsg.toByteArray(Charsets.UTF_8)
        assertTrue("UTF-8 bytes must exceed char count", utf8Bytes.size > cjkMsg.length)

        val encoded = DouyuSttCodec.encodePacket(cjkMsg)
        assertEquals(utf8Bytes.size + 13, encoded.size)

        val headerBuf = ByteBuffer.wrap(encoded, 0, 12).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(utf8Bytes.size + 9, headerBuf.int)
        assertEquals(utf8Bytes.size + 9, headerBuf.int)
        assertEquals(689.toShort(), headerBuf.short)
        assertEquals(0.toByte(), headerBuf.get())
        assertEquals(0.toByte(), headerBuf.get())
        assertEquals(0.toByte(), encoded.last())

        // 2. Escaping & unescaping order: @S -> / MUST run BEFORE @A -> @
        // Literal "@S" escapes to "@AS"; wrong unescape order (@A->@ first) would turn "@AS" -> "@S" -> "/"!
        val trickyValue = "literal@Sand/slash@at/@A@S"
        val escaped = DouyuSttCodec.escape(trickyValue)
        assertEquals("literal@ASand@Sslash@Aat@S@AA@AS", escaped)
        assertEquals(trickyValue, DouyuSttCodec.unescape(escaped))

        val wireStt = "type@=chatmsg/nn@=User@A1/txt@=$escaped/col@=4/"
        val parsed = DouyuSttCodec.parseMap(wireStt)
        assertEquals("chatmsg", parsed["type"])
        assertEquals("User@1", parsed["nn"])
        assertEquals(trickyValue, parsed["txt"])
        assertEquals("4", parsed["col"])

        // 3. Multi-packet coalescing & 2-byte drip-feed TCP InputStream unframing
        val p1 = DouyuSttCodec.encodePacket("type@=loginres/userid@=0/", DouyuSttCodec.SERVER_MSG_TYPE)
        val p2 = DouyuSttCodec.encodePacket(wireStt, DouyuSttCodec.SERVER_MSG_TYPE)
        val p3 = DouyuSttCodec.encodePacket("type@=pingreq/tick@=12345/", DouyuSttCodec.SERVER_MSG_TYPE)

        val combined = ByteArrayOutputStream().apply {
            write(p1)
            write(p2)
            write(p3)
        }.toByteArray()

        assertEquals(
            listOf("type@=loginres/userid@=0/", wireStt, "type@=pingreq/tick@=12345/"),
            DouyuSttCodec.decodeAllPackets(combined)
        )

        val dripInput = object : InputStream() {
            private val delegate = ByteArrayInputStream(combined)
            override fun read(): Int = delegate.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                // Force max 2 bytes per read() to stress partial length/payload reassembly
                return delegate.read(b, off, minOf(len, 2))
            }
        }
        assertEquals("type@=loginres/userid@=0/", DouyuSttCodec.readPacket(dripInput))
        assertEquals(wireStt, DouyuSttCodec.readPacket(dripInput))
        assertEquals("type@=pingreq/tick@=12345/", DouyuSttCodec.readPacket(dripInput))
        assertNull(DouyuSttCodec.readPacket(dripInput))

        // 4. Official 7-color palette + #FFFFFF default
        assertEquals(0xFF2E2E, DouyuSttCodec.mapColorRgb("1"))
        assertEquals(0x00CCFF, DouyuSttCodec.mapColorRgb("2"))
        assertEquals(0x66FF00, DouyuSttCodec.mapColorRgb("3"))
        assertEquals(0xFF6600, DouyuSttCodec.mapColorRgb("4"))
        assertEquals(0xCC00FF, DouyuSttCodec.mapColorRgb("5"))
        assertEquals(0xF6447F, DouyuSttCodec.mapColorRgb("6"))
        assertEquals(0xFF84F6, DouyuSttCodec.mapColorRgb("7"))
        assertEquals(0xFFFFFF, DouyuSttCodec.mapColorRgb("0"))
        assertEquals(0xFFFFFF, DouyuSttCodec.mapColorRgb(""))
        assertEquals(0xFFFFFF, DouyuSttCodec.mapColorRgb(null))
        assertEquals(0xFFFFFF, DouyuSttCodec.mapColorRgb("99"))
    }

    @Test
    fun `DouyuDanmakuClient connects over raw TCP waits for loginres before joingroup and emits single Connected`() =
        runBlocking {
            ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
                val port = server.localPort
                val serverReceived = Collections.synchronizedList(ArrayList<String>())
                val loginReqSeen = CompletableDeferred<Unit>()
                val proceedWithLoginRes = CompletableDeferred<Unit>()
                val allClientRepliesLatch = CountDownLatch(1)

                val serverThread = Thread {
                    server.accept().use { conn ->
                        val input = conn.getInputStream()
                        val output = conn.getOutputStream()

                        // Step 1: Client sends ONLY loginreq before loginres (no premature pipelined joingroup!)
                        val login = DouyuSttCodec.readPacket(input)
                        if (login != null) serverReceived.add(login)
                        loginReqSeen.complete(Unit)

                        runBlocking { proceedWithLoginRes.await() }

                        // Step 2: Server replies with loginres + duplicate loginres + pingreq + 2 colored chatmsg frames
                        val coalesced = ByteArrayOutputStream().apply {
                            write(DouyuSttCodec.encodePacket("type@=loginres/userid@=0/", DouyuSttCodec.SERVER_MSG_TYPE))
                            write(DouyuSttCodec.encodePacket("type@=loginres/userid@=0/", DouyuSttCodec.SERVER_MSG_TYPE))
                            write(DouyuSttCodec.encodePacket("type@=pingreq/", DouyuSttCodec.SERVER_MSG_TYPE))
                            write(
                                DouyuSttCodec.encodePacket(
                                    "type@=chatmsg/nn@=水友@A一号/txt@=666@S牛逼@AS/col@=2/cst@=1797238000123/",
                                    DouyuSttCodec.SERVER_MSG_TYPE
                                )
                            )
                            write(
                                DouyuSttCodec.encodePacket(
                                    "type@=chatmsg/nn@=榜一大哥/txt@=大气！/col@=6/",
                                    DouyuSttCodec.SERVER_MSG_TYPE
                                )
                            )
                        }.toByteArray()
                        output.write(coalesced)
                        output.flush()

                        // Step 3: Read client's joingroup + mrkl (for 1st loginres), joingroup + mrkl (for 2nd loginres), + mrkl (for pingreq)
                        repeat(5) {
                            val pkt = DouyuSttCodec.readPacket(input) ?: return@repeat
                            serverReceived.add(pkt)
                        }
                        allClientRepliesLatch.countDown()
                    }
                }.apply { isDaemon = true; start() }

                val client = DouyuDanmakuClient(
                    realRoomId = "6496945",
                    tcpEndpoints = listOf("127.0.0.1" to port),
                    wsFallbackUrl = null,
                    heartbeatIntervalMs = 45_000L
                )

                val receivedEvents = Collections.synchronizedList(ArrayList<DanmakuEvent>())
                val twoMessagesDone = CompletableDeferred<Unit>()
                val collectJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                    client.events.collect { event ->
                        receivedEvents.add(event)
                        if (receivedEvents.count { it is DanmakuEvent.Message } >= 2) {
                            twoMessagesDone.complete(Unit)
                        }
                    }
                }

                client.connect()
                withTimeout(5_000L) {
                    loginReqSeen.await()
                }
                // Before loginres arrives, neither Connected nor pre-login joingroup has fired!
                assertEquals(listOf("type@=loginreq/roomid@=6496945/"), serverReceived.toList())
                assertEquals(
                    "Connected must NOT be emitted prematurely before loginres",
                    0,
                    receivedEvents.count { it is DanmakuEvent.Connected }
                )

                proceedWithLoginRes.complete(Unit)

                withTimeout(5_000L) {
                    twoMessagesDone.await()
                }
                assertTrue("Timed out waiting for joingroup + mrkl replies", allClientRepliesLatch.await(5, TimeUnit.SECONDS))
                client.disconnect()

                withTimeout(3_000L) {
                    collectJob.cancel()
                }
                serverThread.join(2_000L)

                assertEquals("type@=loginreq/roomid@=6496945/", serverReceived[0])
                assertEquals("type@=joingroup/rid@=6496945/gid@=-9999/", serverReceived[1])
                assertEquals("type@=mrkl/", serverReceived[2])
                assertEquals("type@=joingroup/rid@=6496945/gid@=-9999/", serverReceived[3])
                assertEquals("type@=mrkl/", serverReceived[4])
                assertEquals("type@=mrkl/", serverReceived[5])

                assertEquals(
                    "Connected must be emitted strictly once per session even on duplicate loginres",
                    1,
                    receivedEvents.count { it is DanmakuEvent.Connected }
                )
                val messages = receivedEvents.filterIsInstance<DanmakuEvent.Message>().map { it.message }
                assertEquals(2, messages.size)
                assertEquals("水友@一号", messages[0].userName)
                assertEquals("666/牛逼@S", messages[0].content)
                assertEquals(0x00CCFF, messages[0].colorRgb)
                assertEquals(1797238000123L, messages[0].timestampMs)

                assertEquals("榜一大哥", messages[1].userName)
                assertEquals("大气！", messages[1].content)
                assertEquals(0xF6447F, messages[1].colorRgb)
            }
        }

    @Test
    fun `DouyuEncryptionSigner supports enc_time 1000 for logged-in accounts and Wangsu expire patch keeps unpatched fallback`() =
        runBlocking {
            val nowMs = 1_797_250_000_000L
            val nowSec = nowMs / 1000L
            val signer = DouyuEncryptionSigner()

            // Verify enc_time = 1000 (logged-in Douyu accounts, DTV #167/#186) and enc_time = 0 succeed
            val json1000 = """
                {
                  "error": 0,
                  "data": {
                    "key": "loggedKey",
                    "rand_str": "loggedRand",
                    "enc_time": 1000,
                    "enc_data": "loggedEncData",
                    "is_special": 0,
                    "expire_at": ${nowSec + 3600}
                  }
                }
            """.trimIndent()
            val desc1000 = signer.parseEncryptionResponse(json1000, did = "did1000", nowMs = nowMs)
            assertEquals(1000, desc1000.encTime)
            assertTrue(desc1000.isValidAt(nowMs))

            var expectedSecret = "loggedRand"
            repeat(1000) {
                expectedSecret = NetworkClientFactory.md5Hex(expectedSecret + "loggedKey")
            }
            val expectedAuth1000 = NetworkClientFactory.md5Hex(expectedSecret + "loggedKey" + "6496945$nowSec")
            val signed1000 = DouyuEncryptionSigner.buildSignedForm(
                descriptor = desc1000,
                realRoomId = "6496945",
                tsEpochSec = nowSec,
                cdn = "ws-h5",
                rate = "0"
            )
            assertEquals(expectedAuth1000, signed1000.auth)

            // enc_time = 0 is also valid within 0..10_000
            val json0 = json1000.replace("\"enc_time\": 1000", "\"enc_time\": 0")
            val desc0 = signer.parseEncryptionResponse(json0, did = "did0", nowMs = nowMs)
            assertEquals(0, desc0.encTime)
            assertTrue(desc0.isValidAt(nowMs))

            // enc_time = 10_001 (> MAX_ENC_ITERATIONS) is rejected
            val json10001 = json1000.replace("\"enc_time\": 1000", "\"enc_time\": 10001")
            val overLimit = runCatching { signer.parseEncryptionResponse(json10001, did = "didOver", nowMs = nowMs) }
            assertTrue(overLimit.isFailure)

            // Wangsu fcdn=ws&expire=300 patch keeps unpatched original URL as fallback in candidateUrls,
            // while anonymous stream headers omit Cookie
            val extractor = DouyuExtractor()
            val rawWsUrl = "https://ws.douyucdn2.cn/live/6496945r.flv?wsAuth=xyz&fcdn=ws&expire=300"
            val wsH5Json = """
                {
                  "error": 0,
                  "data": {
                    "room_id": 6496945,
                    "rtmp_live": "$rawWsUrl",
                    "rtmp_cdn": "ws-h5",
                    "rate": 0,
                    "cdnsWithName": [{"name": "网宿", "cdn": "ws-h5"}],
                    "multirates": [{"name": "原画", "rate": 0, "bit": 8000}]
                  }
                }
            """.trimIndent()
            val wsStream = extractor.parseH5PlayResponse(
                bodyText = wsH5Json,
                inputRoomId = "6496945",
                fallbackRealRoomId = "6496945",
                requestedRate = "0",
                preferredQualityId = null,
                preferredLineId = "ws-h5",
                nowEpochSec = nowSec,
                streamCookie = ""
            )
            assertFalse(wsStream.headers.containsKey("Cookie"))
            assertEquals("$rawWsUrl&expire=0", wsStream.url)
            assertEquals(2, wsStream.candidateUrls.size)
            assertEquals("$rawWsUrl&expire=0", wsStream.candidateUrls[0].url)
            assertEquals(rawWsUrl, wsStream.candidateUrls[1].url)
            assertEquals(nowSec + 300L, wsStream.expiresAtEpochSec)
        }

    @Test
    fun `DouyuExtractor parseH5PlayResponse differentiates anonymous 300s TTL authenticated null TTL and positive or epoch expire`() {
        val extractor = DouyuExtractor()
        val nowSec = 1_797_250_000L
        val authCookie = "acf_auth=goodAcf; acf_jwt_token=goodJwt; dy_did=testDid32; acf_did=testDid32"

        fun buildH5Json(rtmpLiveUrl: String): String = """
            {
              "error": 0,
              "data": {
                "room_id": 6496945,
                "rtmp_live": "$rtmpLiveUrl",
                "rtmp_cdn": "hw-h5",
                "rate": 0,
                "cdnsWithName": [{"name": "华为", "cdn": "hw-h5"}],
                "multirates": [{"name": "原画", "rate": 0, "bit": 8000}]
              }
            }
        """.trimIndent()

        // 1) expire=0: anonymous -> nowSec + 300L; authenticated -> null
        val expireZeroJson = buildH5Json("https://hw3a.douyucdn2.cn/live/6496945r.flv?wsAuth=abc&expire=0")
        val anonZero = extractor.parseH5PlayResponse(
            bodyText = expireZeroJson,
            inputRoomId = "6496945",
            fallbackRealRoomId = "6496945",
            requestedRate = "0",
            preferredQualityId = null,
            preferredLineId = null,
            nowEpochSec = nowSec,
            streamCookie = ""
        )
        assertEquals(nowSec + 300L, anonZero.expiresAtEpochSec)

        val authedZero = extractor.parseH5PlayResponse(
            bodyText = expireZeroJson,
            inputRoomId = "6496945",
            fallbackRealRoomId = "6496945",
            requestedRate = "0",
            preferredQualityId = null,
            preferredLineId = null,
            nowEpochSec = nowSec,
            streamCookie = authCookie
        )
        assertNull(authedZero.expiresAtEpochSec)

        // 2) Absent expire: anonymous -> nowSec + 300L; authenticated -> null
        val noExpireJson = buildH5Json("https://hw3a.douyucdn2.cn/live/6496945r.flv?wsAuth=abc")
        val anonAbsent = extractor.parseH5PlayResponse(
            bodyText = noExpireJson,
            inputRoomId = "6496945",
            fallbackRealRoomId = "6496945",
            requestedRate = "0",
            preferredQualityId = null,
            preferredLineId = null,
            nowEpochSec = nowSec,
            streamCookie = ""
        )
        assertEquals(nowSec + 300L, anonAbsent.expiresAtEpochSec)

        val authedAbsent = extractor.parseH5PlayResponse(
            bodyText = noExpireJson,
            inputRoomId = "6496945",
            fallbackRealRoomId = "6496945",
            requestedRate = "0",
            preferredQualityId = null,
            preferredLineId = null,
            nowEpochSec = nowSec,
            streamCookie = authCookie
        )
        assertNull(authedAbsent.expiresAtEpochSec)

        // 3) Wangsu patched URL (fcdn=ws&expire=300 -> &expire=0): authenticated -> null
        val wsPatchedJson = buildH5Json("https://ws.douyucdn2.cn/live/6496945r.flv?wsAuth=xyz&fcdn=ws&expire=300")
        val authedWsPatched = extractor.parseH5PlayResponse(
            bodyText = wsPatchedJson,
            inputRoomId = "6496945",
            fallbackRealRoomId = "6496945",
            requestedRate = "0",
            preferredQualityId = null,
            preferredLineId = null,
            nowEpochSec = nowSec,
            streamCookie = authCookie
        )
        assertNull(authedWsPatched.expiresAtEpochSec)

        // 4) Positive relative expire in 1..86_400 (e.g. expire=600) -> nowSec + 600L
        val relativeExpireJson = buildH5Json("https://hw3a.douyucdn2.cn/live/6496945r.flv?wsAuth=abc&expire=600")
        val authedRelative = extractor.parseH5PlayResponse(
            bodyText = relativeExpireJson,
            inputRoomId = "6496945",
            fallbackRealRoomId = "6496945",
            requestedRate = "0",
            preferredQualityId = null,
            preferredLineId = null,
            nowEpochSec = nowSec,
            streamCookie = authCookie
        )
        assertEquals(nowSec + 600L, authedRelative.expiresAtEpochSec)

        // 5) Absolute epoch expire (> 1_000_000_000L) -> exact epoch value
        val absoluteEpoch = 1_797_253_600L
        val epochExpireJson = buildH5Json("https://hw3a.douyucdn2.cn/live/6496945r.flv?wsAuth=abc&expire=$absoluteEpoch")
        val authedEpoch = extractor.parseH5PlayResponse(
            bodyText = epochExpireJson,
            inputRoomId = "6496945",
            fallbackRealRoomId = "6496945",
            requestedRate = "0",
            preferredQualityId = null,
            preferredLineId = null,
            nowEpochSec = nowSec,
            streamCookie = authCookie
        )
        assertEquals(absoluteEpoch, authedEpoch.expiresAtEpochSec)
    }

    @Test
    fun `DouyuExtractor auto-evicts scdn P2P assignment onto Tier-1 cloud backbone without extra getEncryption call`() =
        runBlocking {
            val getEncCalls = AtomicInteger(0)
            val requestedCdns = Collections.synchronizedList(ArrayList<String>())
            val nowSec = System.currentTimeMillis() / 1000L

            val mockClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    val path = req.url.encodedPath
                    val body = when {
                        path.contains("getEncryption") -> {
                            getEncCalls.incrementAndGet()
                            """
                            {
                              "error": 0,
                              "data": {
                                "key": "evictKey",
                                "rand_str": "evictRand",
                                "enc_time": 2,
                                "enc_data": "evictEncData",
                                "is_special": 0,
                                "expire_at": ${nowSec + 3600}
                              }
                            }
                            """.trimIndent()
                        }
                        path.contains("getH5PlayV1") -> {
                            val buf = Buffer()
                            req.body?.writeTo(buf)
                            val formStr = buf.readUtf8()
                            val cdnParam = formStr.split('&')
                                .firstOrNull { it.startsWith("cdn=") }
                                ?.substringAfter('=')
                                .orEmpty()
                            requestedCdns.add(cdnParam)

                            // When initial default hw-h5 is requested, simulate Douyu assigning scdnctzhjhz P2P
                            // while offering ws-h5, ks-h5, tct-h5, ali-h5 in cdnsWithName.
                            val assignedCdn = if (cdnParam == "hw-h5") "scdnctzhjhz" else cdnParam
                            val hostPrefix = if (assignedCdn.startsWith("scdn")) "scdn-p2p" else "tct-backbone"
                            """
                            {
                              "error": 0,
                              "data": {
                                "room_id": 6496945,
                                "rtmp_url": "https://$hostPrefix.douyucdn2.cn/live",
                                "rtmp_live": "6496945r_${assignedCdn}.flv?wsAuth=ok",
                                "rtmp_cdn": "$assignedCdn",
                                "rate": 0,
                                "cdnsWithName": [
                                  {"name": "P2P节点", "cdn": "scdnctzhjhz"},
                                  {"name": "网宿", "cdn": "ws-h5"},
                                  {"name": "金山", "cdn": "ks-h5"},
                                  {"name": "腾讯", "cdn": "tct-h5"},
                                  {"name": "阿里", "cdn": "ali-h5"}
                                ],
                                "multirates": [
                                  {"name": "蓝光10M", "rate": 0, "bit": 10000, "diamondFan": 1},
                                  {"name": "钻粉专享8M", "rate": 8, "bit": 8000, "diamondFan": 1},
                                  {"name": "蓝光4M", "rate": 4, "bit": 4000, "diamondFan": 0}
                                ]
                              }
                            }
                            """.trimIndent()
                        }
                        else -> error("Unexpected URL: ${req.url}")
                    }
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(body.toResponseBody("application/json".toMediaType()))
                        .build()
                })
                .build()

            val extractor = DouyuExtractor(httpClient = mockClient)
            val stream = extractor.resolvePlayableStream("6496945").getOrThrow()

            // Initial call keeps hw-h5, then 1 fast follow-up evicts scdn onto Tier-1 tct-h5 reusing cached white-key!
            assertEquals(1, getEncCalls.get())
            assertEquals(listOf("hw-h5", "tct-h5"), requestedCdns)
            assertEquals("tct-h5", stream.currentLine.id)
            assertTrue(stream.url.contains("tct-backbone.douyucdn2.cn/live/6496945r_tct-h5.flv"))

            // Verify Tier-1 (tct, ali) > Tier-2 (ws) > other non-scdn (ks) > scdn* P2P ordering
            assertEquals(
                listOf("tct-h5", "ali-h5", "ws-h5", "ks-h5", "scdnctzhjhz"),
                stream.lines.map { it.id }
            )

            // Verify diamondFan == 1 labeling without double-tagging existing "钻粉"
            assertEquals(
                listOf("蓝光10M (钻粉)", "钻粉专享8M", "蓝光4M"),
                stream.qualities.map { it.name }
            )
        }

    @Test
    fun `DouyuCookieSanitizer validates 3-part JWT exp and fetchSignedH5Play retries guest H5 before wxapp`() =
        runBlocking {
            val nowSec = 1_797_250_000L
            fun buildJwt(payloadJson: String): String {
                val hdr = java.util.Base64.getUrlEncoder().withoutPadding()
                    .encodeToString("""{"alg":"HS256"}""".toByteArray(Charsets.UTF_8))
                val body = java.util.Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(payloadJson.toByteArray(Charsets.UTF_8))
                return "$hdr.$body.sig123"
            }

            // 1) Expired 3-part JWT (exp < nowSec - 60) degrades cleanly to guest session
            val expiredJwt = buildJwt("""{"uid":123,"exp":${nowSec - 120}}""")
            val expiredAuth = DouyuCookieSanitizer.sanitize(
                rawCookie = "acf_auth=tok1; acf_jwt_token=$expiredJwt; dy_did=didExp",
                nowEpochSec = nowSec
            )
            assertFalse(expiredAuth.hasH5Session)
            assertEquals("dy_did=didExp; acf_did=didExp", expiredAuth.cookieHeader)

            // 2) Valid future 3-part JWT and non-3-part placeholder "goodJwt" remain authenticated
            val validJwt = buildJwt("""{"uid":123,"exp":${nowSec + 3600}}""")
            val validAuth = DouyuCookieSanitizer.sanitize(
                rawCookie = "acf_auth=tok1; acf_jwt_token=$validJwt; dy_did=didOk",
                nowEpochSec = nowSec
            )
            assertTrue(validAuth.hasH5Session)
            assertTrue(DouyuCookieSanitizer.sanitize("acf_auth=a; acf_jwt_token=goodJwt", nowEpochSec = nowSec).hasH5Session)

            // 3) Server-revoked logged-in H5 session retries clean guest H5 before degrading to 2Mbps wxapp!
            val realNowSec = System.currentTimeMillis() / 1000L
            val liveJwt = buildJwt("""{"uid":123,"exp":${realNowSec + 7200}}""")
            val fakeAuthStore = object : PlatformAuthStore {
                private val state = MutableStateFlow(
                    mapOf(Platform.DOUYU to "acf_auth=revokedAuth; acf_jwt_token=$liveJwt; dy_did=didGuestRetry")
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

            val wxappCalls = AtomicInteger(0)
            val h5GuestCalls = AtomicInteger(0)
            val mockClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    val cookieHdr = req.header("Cookie").orEmpty()
                    val isAuthed = cookieHdr.contains("acf_auth=")
                    val path = req.url.encodedPath
                    val json = when {
                        path.contains("getEncryption") -> """
                            {
                              "error": 0,
                              "data": {
                                "key": "guestKey",
                                "rand_str": "guestRand",
                                "enc_time": 1,
                                "enc_data": "guestEncData",
                                "is_special": 0,
                                "expire_at": ${realNowSec + 3600}
                              }
                            }
                        """.trimIndent()
                        path.contains("getH5PlayV1/6496945") -> {
                            if (isAuthed) {
                                """{"error": 403, "msg": "invalid session"}"""
                            } else {
                                h5GuestCalls.incrementAndGet()
                                """
                                {
                                  "error": 0,
                                  "data": {
                                    "room_id": 6496945,
                                    "rtmp_url": "https://hw3a.douyucdn2.cn/live",
                                    "rtmp_live": "6496945r_guest_origin.flv?wsAuth=guestOk",
                                    "rtmp_cdn": "hw-h5",
                                    "rate": 0,
                                    "cdnsWithName": [{"name": "华为", "cdn": "hw-h5"}],
                                    "multirates": [{"name": "原画1080P60", "rate": 0, "bit": 8000}]
                                  }
                                }
                                """.trimIndent()
                            }
                        }
                        path.contains("getH5PlayV1/40404") -> {
                            if (!isAuthed) h5GuestCalls.incrementAndGet()
                            """{"error": -5, "msg": "room offline"}"""
                        }
                        path.contains("multiv2") -> {
                            wxappCalls.incrementAndGet()
                            """{"error": 0, "data": {"recom": {"roomId": 40404, "isLive": 0}}}"""
                        }
                        else -> error("Unexpected URL: ${req.url}")
                    }
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(json.toResponseBody("application/json".toMediaType()))
                        .build()
                })
                .build()

            val extractor = DouyuExtractor(authStore = fakeAuthStore, httpClient = mockClient)
            val recovered = extractor.resolvePlayableStream("6496945").getOrThrow()
            assertEquals("hw-h5", recovered.currentLine.id)
            assertTrue(recovered.url.contains("6496945r_guest_origin.flv"))
            assertEquals("Must recover via guest H5 without hitting 2Mbps wxapp", 0, wxappCalls.get())
            assertEquals(1, h5GuestCalls.get())

            // Offline error (-5) must NOT trigger a redundant guest H5 retry
            h5GuestCalls.set(0)
            val offlineResult = extractor.resolvePlayableStream("40404")
            assertTrue(offlineResult.isFailure)
            assertEquals(
                LiveStatus.OFFLINE,
                (offlineResult.exceptionOrNull() as? RoomUnavailableException)?.status
            )
            assertEquals("Offline (-5) must not retry getH5PlayV1 as guest", 0, h5GuestCalls.get())
        }

    @Test
    fun `DouyuExtractor detects replay title prefix resolves desktop window_room_id vanity fallback and clears caches`() =
        runBlocking {
            val betardCalls = AtomicInteger(0)
            val mockClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    val url = req.url.toString()
                    val body = when {
                        url == "https://www.douyu.com/betard/lpltopic" -> "not-json"
                        url.contains("multiv2") -> """{"error": 0, "data": {}}"""
                        url == "https://m.douyu.com/lpltopic" -> "<html><body>mobile topic stub</body></html>"
                        url == "https://www.douyu.com/lpltopic" -> """
                            <html><head><script>window.room_id = 288016;</script></head></html>
                        """.trimIndent()
                        url == "https://www.douyu.com/betard/288016" -> {
                            betardCalls.incrementAndGet()
                            """
                            {
                              "room": {
                                "room_id": 288016,
                                "room_name": "【回放】2026春季赛决赛",
                                "nickname": "英雄联盟赛事",
                                "show_status": 1,
                                "videoLoop": 0,
                                "room_biz_all": {"hot": "88.0万"}
                              }
                            }
                            """.trimIndent()
                        }
                        else -> error("Unexpected URL: $url")
                    }
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(body.toResponseBody("text/html".toMediaType()))
                        .build()
                })
                .build()

            val extractor = DouyuExtractor(httpClient = mockClient)
            val room = extractor.getRoomDetail("lpltopic").getOrThrow()
            assertEquals("288016", room.realRoomId)
            assertEquals(LiveStatus.REPLAY, room.status)

            // Cached vanity -> realRoomId skips desktop HTML lookup on second call; clearMemoryCaches resets it
            val cachedRoom = extractor.getRoomDetail("lpltopic").getOrThrow()
            assertEquals("288016", cachedRoom.realRoomId)
            assertEquals(2, betardCalls.get())
            extractor.clearMemoryCaches()
            assertEquals("288016", extractor.resolveVanityRealRoomId("lpltopic"))
        }

    @Test
    fun `DouyuDanmakuClient rotates immediately to Node 1 when Node 0 drops before loginres`() =
        runBlocking {
            ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { node0 ->
                ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { node1 ->
                    val node0Hits = AtomicInteger(0)
                    val node1Hits = AtomicInteger(0)

                    val node0Thread = Thread {
                        try {
                            node0.accept().use { conn ->
                                node0Hits.incrementAndGet()
                                // Read loginreq and immediately close TCP socket without sending loginres
                                DouyuSttCodec.readPacket(conn.getInputStream())
                            }
                        } catch (_: Throwable) {
                        }
                    }.apply { isDaemon = true; start() }

                    val node1Thread = Thread {
                        try {
                            node1.accept().use { conn ->
                                node1Hits.incrementAndGet()
                                val input = conn.getInputStream()
                                val output = conn.getOutputStream()
                                val login = DouyuSttCodec.readPacket(input)
                                if (login != null) {
                                    val reply = ByteArrayOutputStream().apply {
                                        write(DouyuSttCodec.encodePacket("type@=loginres/userid@=0/", DouyuSttCodec.SERVER_MSG_TYPE))
                                        write(
                                            DouyuSttCodec.encodePacket(
                                                "type@=chatmsg/nn@=备用节点水友/txt@=Node1接管成功/",
                                                DouyuSttCodec.SERVER_MSG_TYPE
                                            )
                                        )
                                    }.toByteArray()
                                    output.write(reply)
                                    output.flush()
                                    // Keep socket open briefly while client reads and sends joingroup
                                    DouyuSttCodec.readPacket(input)
                                    Thread.sleep(500L)
                                }
                            }
                        } catch (_: Throwable) {
                        }
                    }.apply { isDaemon = true; start() }

                    val client = DouyuDanmakuClient(
                        realRoomId = "6496945",
                        tcpEndpoints = listOf(
                            "127.0.0.1" to node0.localPort,
                            "127.0.0.1" to node1.localPort
                        ),
                        wsFallbackUrl = null,
                        heartbeatIntervalMs = 45_000L,
                        handshakeTimeoutMs = 2_000L
                    )

                    val events = Collections.synchronizedList(ArrayList<DanmakuEvent>())
                    val msgReceived = CompletableDeferred<DanmakuEvent.Message>()
                    val collectJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                        client.events.collect { ev ->
                            events.add(ev)
                            if (ev is DanmakuEvent.Message) {
                                msgReceived.complete(ev)
                            }
                        }
                    }

                    val startedNs = System.nanoTime()
                    client.connect()
                    val msgEvent = withTimeout(3_000L) { msgReceived.await() }
                    val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)

                    client.disconnect()
                    collectJob.cancel()
                    node0Thread.join(1_000L)
                    node1Thread.join(1_000L)

                    assertEquals(1, node0Hits.get())
                    assertEquals(1, node1Hits.get())
                    assertTrue("Rotation from Node 0 to Node 1 must be immediate (took ${elapsedMs}ms)", elapsedMs < 900L)
                    assertTrue(events.any { it is DanmakuEvent.Connected })
                    assertEquals("Node1接管成功", msgEvent.message.content)
                    assertEquals("备用节点水友", msgEvent.message.userName)
                }
            }
        }

    @Test
    fun `DouyuDanmakuClient rotates to Node 1 when Node 0 hangs past handshakeTimeoutMs`() =
        runBlocking {
            ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { node0 ->
                ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { node1 ->
                    val releaseNode0 = CountDownLatch(1)
                    val node0Hits = AtomicInteger(0)

                    val node0Thread = Thread {
                        try {
                            node0.accept().use { conn ->
                                node0Hits.incrementAndGet()
                                DouyuSttCodec.readPacket(conn.getInputStream())
                                // Hang silently without sending loginres
                                releaseNode0.await(5, TimeUnit.SECONDS)
                            }
                        } catch (_: Throwable) {
                        }
                    }.apply { isDaemon = true; start() }

                    val node1Thread = Thread {
                        try {
                            node1.accept().use { conn ->
                                val input = conn.getInputStream()
                                val output = conn.getOutputStream()
                                DouyuSttCodec.readPacket(input)
                                val reply = ByteArrayOutputStream().apply {
                                    write(DouyuSttCodec.encodePacket("type@=loginres/userid@=0/", DouyuSttCodec.SERVER_MSG_TYPE))
                                    write(
                                        DouyuSttCodec.encodePacket(
                                            "type@=chatmsg/nn@=超时切换/txt@=握手超时切Node1成功/",
                                            DouyuSttCodec.SERVER_MSG_TYPE
                                        )
                                    )
                                }.toByteArray()
                                output.write(reply)
                                output.flush()
                                DouyuSttCodec.readPacket(input)
                                Thread.sleep(500L)
                            }
                        } catch (_: Throwable) {
                        }
                    }.apply { isDaemon = true; start() }

                    val client = DouyuDanmakuClient(
                        realRoomId = "6496945",
                        tcpEndpoints = listOf(
                            "127.0.0.1" to node0.localPort,
                            "127.0.0.1" to node1.localPort
                        ),
                        wsFallbackUrl = null,
                        heartbeatIntervalMs = 45_000L,
                        handshakeTimeoutMs = 200L
                    )

                    val msgReceived = CompletableDeferred<DanmakuEvent.Message>()
                    val collectJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                        client.events.collect { ev ->
                            if (ev is DanmakuEvent.Message) msgReceived.complete(ev)
                        }
                    }

                    val startedNs = System.nanoTime()
                    client.connect()
                    val msgEvent = withTimeout(3_000L) { msgReceived.await() }
                    val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)

                    releaseNode0.countDown()
                    client.disconnect()
                    collectJob.cancel()
                    node0Thread.join(1_000L)
                    node1Thread.join(1_000L)

                    assertEquals(1, node0Hits.get())
                    assertTrue("Expected handshake timeout failover well under 2s (took ${elapsedMs}ms)", elapsedMs < 2_000L)
                    assertEquals("握手超时切Node1成功", msgEvent.message.content)
                }
            }
        }

    @Test
    fun `DouyuDanmakuClient falls back to wsFallbackUrl when all TCP nodes drop before loginres`() =
        runBlocking {
            ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { node0 ->
                ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { node1 ->
                    val node0Hits = AtomicInteger(0)
                    val node1Hits = AtomicInteger(0)
                    val wsUrlHit = CompletableDeferred<String>()

                    val node0Thread = Thread {
                        try {
                            node0.accept().use { conn ->
                                node0Hits.incrementAndGet()
                                DouyuSttCodec.readPacket(conn.getInputStream())
                            }
                        } catch (_: Throwable) {
                        }
                    }.apply { isDaemon = true; start() }

                    val node1Thread = Thread {
                        try {
                            node1.accept().use { conn ->
                                node1Hits.incrementAndGet()
                                val output = conn.getOutputStream()
                                DouyuSttCodec.readPacket(conn.getInputStream())
                                // Reply with pre-loginres server error to verify error-before-loginres also fails over
                                output.write(
                                    DouyuSttCodec.encodePacket("type@=error/code@=51/", DouyuSttCodec.SERVER_MSG_TYPE)
                                )
                                output.flush()
                            }
                        } catch (_: Throwable) {
                        }
                    }.apply { isDaemon = true; start() }

                    val fakeWsHttpClient = object : OkHttpClient() {
                        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                            wsUrlHit.complete(request.url.toString())
                            lateinit var fakeWs: WebSocket
                            fakeWs = object : WebSocket {
                                override fun request(): Request = request
                                override fun queueSize(): Long = 0L
                                override fun send(text: String): Boolean = true
                                override fun send(bytes: ByteString): Boolean {
                                    val packets = DouyuSttCodec.decodeAllPackets(bytes.toByteArray())
                                    if (packets.any { it.contains("type@=loginreq") }) {
                                        val reply = ByteArrayOutputStream().apply {
                                            write(
                                                DouyuSttCodec.encodePacket(
                                                    "type@=loginres/userid@=0/",
                                                    DouyuSttCodec.SERVER_MSG_TYPE
                                                )
                                            )
                                            write(
                                                DouyuSttCodec.encodePacket(
                                                    "type@=chatmsg/nn@=WS回退/txt@=WebSocket回退成功/",
                                                    DouyuSttCodec.SERVER_MSG_TYPE
                                                )
                                            )
                                        }.toByteArray()
                                        listener.onMessage(fakeWs, reply.toByteString())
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
                            return fakeWs
                        }
                    }

                    val wsFallback = "wss://danmuproxy.douyu.com:8506/"
                    val client = DouyuDanmakuClient(
                        realRoomId = "6496945",
                        httpClient = fakeWsHttpClient,
                        tcpEndpoints = listOf(
                            "127.0.0.1" to node0.localPort,
                            "127.0.0.1" to node1.localPort
                        ),
                        wsFallbackUrl = wsFallback,
                        heartbeatIntervalMs = 45_000L,
                        handshakeTimeoutMs = 1_500L
                    )

                    val connectedSeen = CompletableDeferred<Unit>()
                    val msgSeen = CompletableDeferred<DanmakuEvent.Message>()
                    val collectJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                        client.events.collect { ev ->
                            when (ev) {
                                is DanmakuEvent.Connected -> connectedSeen.complete(Unit)
                                is DanmakuEvent.Message -> msgSeen.complete(ev)
                                else -> Unit
                            }
                        }
                    }

                    client.connect()
                    val hitUrl = withTimeout(3_000L) { wsUrlHit.await() }
                    withTimeout(3_000L) { connectedSeen.await() }
                    val msg = withTimeout(3_000L) { msgSeen.await() }

                    client.disconnect()
                    collectJob.cancel()
                    node0Thread.join(1_000L)
                    node1Thread.join(1_000L)

                    assertEquals(1, node0Hits.get())
                    assertEquals(1, node1Hits.get())
                    assertEquals("https://danmuproxy.douyu.com:8506/", hitUrl)
                    assertEquals("WebSocket回退成功", msg.message.content)
                }
            }
        }

    @Test
    fun `DouyuDanmakuClient enforces monotonic handshake total deadline when Node 0 spams pingreq without loginres`() =
        runBlocking {
            ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { node0 ->
                ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { node1 ->
                    val node0Hits = AtomicInteger(0)
                    val node1Hits = AtomicInteger(0)
                    val node0PingReqsSent = AtomicInteger(0)
                    val node0Stop = CountDownLatch(1)

                    val node0Thread = Thread {
                        try {
                            node0.accept().use { conn ->
                                node0Hits.incrementAndGet()
                                val input = conn.getInputStream()
                                val output = conn.getOutputStream()
                                DouyuSttCodec.readPacket(input)
                                // Send pingreq every 50ms forever without ever sending loginres!
                                // Without a monotonic handshake deadline, socket.soTimeout=250ms resets
                                // on every incoming pingreq and stalls on Node 0 indefinitely.
                                val pingPacket = DouyuSttCodec.encodePacket(
                                    "type@=pingreq/",
                                    DouyuSttCodec.SERVER_MSG_TYPE
                                )
                                val stopDeadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                                while (System.nanoTime() < stopDeadlineNs && node0Stop.count > 0) {
                                    output.write(pingPacket)
                                    output.flush()
                                    node0PingReqsSent.incrementAndGet()
                                    Thread.sleep(50L)
                                }
                            }
                        } catch (_: Throwable) {
                            // Expected when client closes socket upon exceeding total handshake deadline
                        }
                    }.apply { isDaemon = true; start() }

                    val node1Thread = Thread {
                        try {
                            node1.accept().use { conn ->
                                node1Hits.incrementAndGet()
                                val input = conn.getInputStream()
                                val output = conn.getOutputStream()
                                DouyuSttCodec.readPacket(input)
                                val reply = ByteArrayOutputStream().apply {
                                    write(
                                        DouyuSttCodec.encodePacket(
                                            "type@=loginres/userid@=0/",
                                            DouyuSttCodec.SERVER_MSG_TYPE
                                        )
                                    )
                                    write(
                                        DouyuSttCodec.encodePacket(
                                            "type@=chatmsg/nn@=单调截止测试/txt@=PingReq泛洪切Node1成功/",
                                            DouyuSttCodec.SERVER_MSG_TYPE
                                        )
                                    )
                                }.toByteArray()
                                output.write(reply)
                                output.flush()
                                DouyuSttCodec.readPacket(input)
                                Thread.sleep(500L)
                            }
                        } catch (_: Throwable) {
                        }
                    }.apply { isDaemon = true; start() }

                    val client = DouyuDanmakuClient(
                        realRoomId = "6496945",
                        tcpEndpoints = listOf(
                            "127.0.0.1" to node0.localPort,
                            "127.0.0.1" to node1.localPort
                        ),
                        wsFallbackUrl = null,
                        heartbeatIntervalMs = 45_000L,
                        handshakeTimeoutMs = 250L
                    )

                    val connectedSeen = CompletableDeferred<Unit>()
                    val msgReceived = CompletableDeferred<DanmakuEvent.Message>()
                    val collectJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                        client.events.collect { ev ->
                            when (ev) {
                                is DanmakuEvent.Connected -> connectedSeen.complete(Unit)
                                is DanmakuEvent.Message -> msgReceived.complete(ev)
                                else -> Unit
                            }
                        }
                    }

                    val startedNs = System.nanoTime()
                    client.connect()
                    withTimeout(2_000L) { connectedSeen.await() }
                    val msgEvent = withTimeout(2_000L) { msgReceived.await() }
                    val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)

                    node0Stop.countDown()
                    client.disconnect()
                    collectJob.cancel()
                    node0Thread.join(1_000L)
                    node1Thread.join(1_000L)

                    assertEquals(1, node0Hits.get())
                    assertEquals(1, node1Hits.get())
                    assertTrue(
                        "Expected Node 0 to send >= 2 pingreq frames during 250ms budget, sent ${node0PingReqsSent.get()}",
                        node0PingReqsSent.get() >= 2
                    )
                    assertTrue(
                        "Client must abort Node 0 after 250ms total deadline and connect to Node 1 in < 900ms (took ${elapsedMs}ms)",
                        elapsedMs < 900L
                    )
                    assertEquals("单调截止测试", msgEvent.message.userName)
                    assertEquals("PingReq泛洪切Node1成功", msgEvent.message.content)
                }
            }
        }

    @Test
    fun `DouyuDanmakuClient ignores pre-loginres chatmsg enforces monotonic handshake deadline and switches to Node 1`() =
        runBlocking {
            ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { node0 ->
                ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { node1 ->
                    val node0Hits = AtomicInteger(0)
                    val node1Hits = AtomicInteger(0)
                    val node0PingReqsSent = AtomicInteger(0)
                    val node0Stop = CountDownLatch(1)

                    val node0Thread = Thread {
                        try {
                            node0.accept().use { conn ->
                                node0Hits.incrementAndGet()
                                val input = conn.getInputStream()
                                val output = conn.getOutputStream()
                                DouyuSttCodec.readPacket(input)

                                // Send a chatmsg BEFORE loginres, then spam pingreq every 50ms forever!
                                // Pre-loginres chatmsg MUST NOT establish handshake, raise soTimeout to 95s,
                                // emit Connected, or block failover to Node 1.
                                output.write(
                                    DouyuSttCodec.encodePacket(
                                        "type@=chatmsg/nn@=恶意节点/txt@=未握手提前弹幕/",
                                        DouyuSttCodec.SERVER_MSG_TYPE
                                    )
                                )
                                output.flush()

                                val pingPacket = DouyuSttCodec.encodePacket(
                                    "type@=pingreq/",
                                    DouyuSttCodec.SERVER_MSG_TYPE
                                )
                                val stopDeadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                                while (System.nanoTime() < stopDeadlineNs && node0Stop.count > 0) {
                                    output.write(pingPacket)
                                    output.flush()
                                    node0PingReqsSent.incrementAndGet()
                                    Thread.sleep(50L)
                                }
                            }
                        } catch (_: Throwable) {
                            // Expected when client closes socket upon exceeding total handshake deadline
                        }
                    }.apply { isDaemon = true; start() }

                    val node1Thread = Thread {
                        try {
                            node1.accept().use { conn ->
                                node1Hits.incrementAndGet()
                                val input = conn.getInputStream()
                                val output = conn.getOutputStream()
                                DouyuSttCodec.readPacket(input)
                                val reply = ByteArrayOutputStream().apply {
                                    write(
                                        DouyuSttCodec.encodePacket(
                                            "type@=loginres/userid@=0/",
                                            DouyuSttCodec.SERVER_MSG_TYPE
                                        )
                                    )
                                    write(
                                        DouyuSttCodec.encodePacket(
                                            "type@=chatmsg/nn@=真节点/txt@=Node1握手成功弹幕/",
                                            DouyuSttCodec.SERVER_MSG_TYPE
                                        )
                                    )
                                }.toByteArray()
                                output.write(reply)
                                output.flush()
                                DouyuSttCodec.readPacket(input)
                                Thread.sleep(500L)
                            }
                        } catch (_: Throwable) {
                        }
                    }.apply { isDaemon = true; start() }

                    val client = DouyuDanmakuClient(
                        realRoomId = "6496945",
                        tcpEndpoints = listOf(
                            "127.0.0.1" to node0.localPort,
                            "127.0.0.1" to node1.localPort
                        ),
                        wsFallbackUrl = null,
                        heartbeatIntervalMs = 45_000L,
                        handshakeTimeoutMs = 250L
                    )

                    val events = Collections.synchronizedList(ArrayList<DanmakuEvent>())
                    val node1MsgSeen = CompletableDeferred<DanmakuEvent.Message>()
                    val collectJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                        client.events.collect { ev ->
                            events.add(ev)
                            if (ev is DanmakuEvent.Message && ev.message.content == "Node1握手成功弹幕") {
                                node1MsgSeen.complete(ev)
                            }
                        }
                    }

                    val startedNs = System.nanoTime()
                    client.connect()
                    val msgEvent = withTimeout(2_000L) { node1MsgSeen.await() }
                    val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)

                    node0Stop.countDown()
                    client.disconnect()
                    collectJob.cancel()
                    node0Thread.join(1_000L)
                    node1Thread.join(1_000L)

                    assertEquals(1, node0Hits.get())
                    assertEquals(1, node1Hits.get())
                    assertTrue(
                        "Expected Node 0 to send >= 2 pingreq frames during 250ms budget, sent ${node0PingReqsSent.get()}",
                        node0PingReqsSent.get() >= 2
                    )
                    assertTrue(
                        "Client must abort Node 0 after ~250ms and switch to Node 1 in < 1200ms (took ${elapsedMs}ms)",
                        elapsedMs < 1_200L
                    )
                    assertEquals(
                        "Connected must be emitted strictly ONCE (only after Node 1 loginres)",
                        1,
                        events.count { it is DanmakuEvent.Connected }
                    )
                    val emittedContents = events.filterIsInstance<DanmakuEvent.Message>().map { it.message.content }
                    assertEquals(listOf("Node1握手成功弹幕"), emittedContents)
                    assertEquals("真节点", msgEvent.message.userName)
                }
            }
        }

    @Test
    fun `DouyuDanmakuClient WS single binary frame error followed by loginres fails immediately with zero Connected events`() =
        runBlocking {
            val wsConnectCount = AtomicInteger(0)
            val wsCancelCount = AtomicInteger(0)
            val firstWsErrorEmitted = CompletableDeferred<DanmakuEvent.Error>()

            val fakeWsHttpClient = object : OkHttpClient() {
                override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                    val attempt = wsConnectCount.incrementAndGet()
                    lateinit var fakeWs: WebSocket
                    fakeWs = object : WebSocket {
                        override fun request(): Request = request
                        override fun queueSize(): Long = 0L
                        override fun send(text: String): Boolean = true
                        override fun send(bytes: ByteString): Boolean {
                            val packets = DouyuSttCodec.decodeAllPackets(bytes.toByteArray())
                            if (packets.any { it.contains("type@=loginreq") } && attempt == 1) {
                                // Single binary WS frame packing error + loginres + chatmsg back-to-back
                                val combinedFrame = ByteArrayOutputStream().apply {
                                    write(
                                        DouyuSttCodec.encodePacket(
                                            "type@=error/code@=51/",
                                            DouyuSttCodec.SERVER_MSG_TYPE
                                        )
                                    )
                                    write(
                                        DouyuSttCodec.encodePacket(
                                            "type@=loginres/userid@=0/",
                                            DouyuSttCodec.SERVER_MSG_TYPE
                                        )
                                    )
                                    write(
                                        DouyuSttCodec.encodePacket(
                                            "type@=chatmsg/nn@=幽灵/txt@=错误后不应收到/",
                                            DouyuSttCodec.SERVER_MSG_TYPE
                                        )
                                    )
                                }.toByteArray()
                                listener.onMessage(fakeWs, combinedFrame.toByteString())
                            }
                            return true
                        }
                        override fun close(code: Int, reason: String?): Boolean = true
                        override fun cancel() {
                            wsCancelCount.incrementAndGet()
                        }
                    }
                    val fakeResp = Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(101)
                        .message("Switching Protocols")
                        .body(ByteArray(0).toResponseBody(null))
                        .build()
                    listener.onOpen(fakeWs, fakeResp)
                    return fakeWs
                }
            }

            val client = DouyuDanmakuClient(
                realRoomId = "6496945",
                httpClient = fakeWsHttpClient,
                tcpEndpoints = emptyList(),
                wsFallbackUrl = "wss://danmuproxy.douyu.com:8506/",
                heartbeatIntervalMs = 45_000L,
                handshakeTimeoutMs = 1_500L
            )

            val events = Collections.synchronizedList(ArrayList<DanmakuEvent>())
            val collectJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                client.events.collect { ev ->
                    events.add(ev)
                    if (ev is DanmakuEvent.Error) {
                        firstWsErrorEmitted.complete(ev)
                    }
                }
            }

            client.connect()
            val errorEvent = withTimeout(2_000L) { firstWsErrorEmitted.await() }
            client.disconnect()
            collectJob.cancel()

            assertTrue("Expected handshake error code=51, got ${errorEvent.reason}", errorEvent.reason.contains("51"))
            assertTrue("WS cancel() must be invoked on pre-loginres error", wsCancelCount.get() >= 1)
            assertEquals(
                "ZERO Connected events may be emitted after single-frame error + loginres",
                0,
                events.count { it is DanmakuEvent.Connected }
            )
            assertEquals(
                "ZERO chat messages may be emitted after single-frame error + loginres + chatmsg",
                0,
                events.count { it is DanmakuEvent.Message }
            )
        }

    @Test
    fun `DouyuDanmakuClient WS single frame loginres then error then chatmsg aborts immediately drops chatmsg and reconnects`() =
        runBlocking {
            val wsConnectCount = AtomicInteger(0)
            val wsCancelCount = AtomicInteger(0)
            val recoveredMsg = CompletableDeferred<DanmakuEvent.Message>()

            val fakeWsHttpClient = object : OkHttpClient() {
                override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                    val attempt = wsConnectCount.incrementAndGet()
                    lateinit var fakeWs: WebSocket
                    fakeWs = object : WebSocket {
                        override fun request(): Request = request
                        override fun queueSize(): Long = 0L
                        override fun send(text: String): Boolean = true
                        override fun send(bytes: ByteString): Boolean {
                            val packets = DouyuSttCodec.decodeAllPackets(bytes.toByteArray())
                            if (packets.any { it.contains("type@=loginreq") }) {
                                if (attempt == 1) {
                                    // Single binary WS frame: loginres -> error(51) -> trailing chatmsg
                                    val combinedFrame = ByteArrayOutputStream().apply {
                                        write(
                                            DouyuSttCodec.encodePacket(
                                                "type@=loginres/userid@=0/",
                                                DouyuSttCodec.SERVER_MSG_TYPE
                                            )
                                        )
                                        write(
                                            DouyuSttCodec.encodePacket(
                                                "type@=error/code@=51/",
                                                DouyuSttCodec.SERVER_MSG_TYPE
                                            )
                                        )
                                        write(
                                            DouyuSttCodec.encodePacket(
                                                "type@=chatmsg/nn@=幽灵/txt@=错误后的脏弹幕/",
                                                DouyuSttCodec.SERVER_MSG_TYPE
                                            )
                                        )
                                    }.toByteArray()
                                    listener.onMessage(fakeWs, combinedFrame.toByteString())
                                } else {
                                    // Attempt 2 succeeds cleanly
                                    val okFrame = ByteArrayOutputStream().apply {
                                        write(
                                            DouyuSttCodec.encodePacket(
                                                "type@=loginres/userid@=0/",
                                                DouyuSttCodec.SERVER_MSG_TYPE
                                            )
                                        )
                                        write(
                                            DouyuSttCodec.encodePacket(
                                                "type@=chatmsg/nn@=重连节点/txt@=WS重连成功/",
                                                DouyuSttCodec.SERVER_MSG_TYPE
                                            )
                                        )
                                    }.toByteArray()
                                    listener.onMessage(fakeWs, okFrame.toByteString())
                                }
                            }
                            return true
                        }
                        override fun close(code: Int, reason: String?): Boolean = true
                        override fun cancel() {
                            wsCancelCount.incrementAndGet()
                        }
                    }
                    val fakeResp = Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(101)
                        .message("Switching Protocols")
                        .body(ByteArray(0).toResponseBody(null))
                        .build()
                    listener.onOpen(fakeWs, fakeResp)
                    return fakeWs
                }
            }

            val client = DouyuDanmakuClient(
                realRoomId = "6496945",
                httpClient = fakeWsHttpClient,
                tcpEndpoints = emptyList(),
                wsFallbackUrl = "wss://danmuproxy.douyu.com:8506/",
                heartbeatIntervalMs = 45_000L,
                handshakeTimeoutMs = 1_500L
            )

            val events = Collections.synchronizedList(ArrayList<DanmakuEvent>())
            val collectJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                client.events.collect { ev ->
                    events.add(ev)
                    if (ev is DanmakuEvent.Message && ev.message.content == "WS重连成功") {
                        recoveredMsg.complete(ev)
                    }
                }
            }

            client.connect()
            val msg = withTimeout(3_000L) { recoveredMsg.await() }
            val transitions = synchronized(events) {
                events.filter { it is DanmakuEvent.Connected || it is DanmakuEvent.Disconnected }
            }
            client.disconnect()
            collectJob.cancelAndJoin()

            assertEquals("WS重连成功", msg.message.content)
            // An error anywhere in the first frame rejects the whole handshake before loginres is applied.
            assertEquals(listOf(DanmakuEvent.Connected), transitions)
            assertTrue("First WS session must be cancelled immediately on loginres->error", wsCancelCount.get() >= 1)
            assertTrue("Must reconnect after error", wsConnectCount.get() >= 2)
            val allContents = events.filterIsInstance<DanmakuEvent.Message>().map { it.message.content }
            assertFalse(
                "Trailing chatmsg after loginres->error must NEVER be delivered, got $allContents",
                "错误后的脏弹幕" in allContents
            )
            assertTrue(events.filterIsInstance<DanmakuEvent.Error>().any { it.reason.contains("51") })

            // Also verify separate WS frames: Frame 1 = [loginres] (ESTABLISHED), Frame 2 = [error(51), chatmsg]
            val sepConnectCount = AtomicInteger(0)
            val sepCancelCount = AtomicInteger(0)
            val sepRecoveredMsg = CompletableDeferred<DanmakuEvent.Message>()
            val sepWsClient = object : OkHttpClient() {
                override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                    val attempt = sepConnectCount.incrementAndGet()
                    lateinit var fakeWs: WebSocket
                    fakeWs = object : WebSocket {
                        override fun request(): Request = request
                        override fun queueSize(): Long = 0L
                        override fun send(text: String): Boolean = true
                        override fun send(bytes: ByteString): Boolean {
                            val packets = DouyuSttCodec.decodeAllPackets(bytes.toByteArray())
                            if (packets.any { it.contains("type@=loginreq") }) {
                                if (attempt == 1) {
                                    // Frame 1 establishes the session
                                    listener.onMessage(
                                        fakeWs,
                                        DouyuSttCodec.encodePacket(
                                            "type@=loginres/userid@=0/",
                                            DouyuSttCodec.SERVER_MSG_TYPE
                                        ).toByteString()
                                    )
                                    // Frame 2 arrives while ESTABLISHED: error(51) followed by trailing chatmsg
                                    val errorBatch = ByteArrayOutputStream().apply {
                                        write(
                                            DouyuSttCodec.encodePacket(
                                                "type@=error/code@=51/",
                                                DouyuSttCodec.SERVER_MSG_TYPE
                                            )
                                        )
                                        write(
                                            DouyuSttCodec.encodePacket(
                                                "type@=chatmsg/nn@=幽灵2/txt@=已建立后错误脏弹幕/",
                                                DouyuSttCodec.SERVER_MSG_TYPE
                                            )
                                        )
                                    }.toByteArray()
                                    listener.onMessage(fakeWs, errorBatch.toByteString())
                                } else {
                                    val okFrame = ByteArrayOutputStream().apply {
                                        write(
                                            DouyuSttCodec.encodePacket(
                                                "type@=loginres/userid@=0/",
                                                DouyuSttCodec.SERVER_MSG_TYPE
                                            )
                                        )
                                        write(
                                            DouyuSttCodec.encodePacket(
                                                "type@=chatmsg/nn@=恢复2/txt@=分帧错误重连成功/",
                                                DouyuSttCodec.SERVER_MSG_TYPE
                                            )
                                        )
                                    }.toByteArray()
                                    listener.onMessage(fakeWs, okFrame.toByteString())
                                }
                            }
                            return true
                        }
                        override fun close(code: Int, reason: String?): Boolean = true
                        override fun cancel() {
                            sepCancelCount.incrementAndGet()
                        }
                    }
                    val fakeResp = Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(101)
                        .message("Switching Protocols")
                        .body(ByteArray(0).toResponseBody(null))
                        .build()
                    listener.onOpen(fakeWs, fakeResp)
                    return fakeWs
                }
            }

            val sepClient = DouyuDanmakuClient(
                realRoomId = "6496945",
                httpClient = sepWsClient,
                tcpEndpoints = emptyList(),
                wsFallbackUrl = "wss://danmuproxy.douyu.com:8506/",
                heartbeatIntervalMs = 45_000L,
                handshakeTimeoutMs = 1_500L
            )
            val sepEvents = Collections.synchronizedList(ArrayList<DanmakuEvent>())
            val sepCollect = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                sepClient.events.collect { ev ->
                    sepEvents.add(ev)
                    if (ev is DanmakuEvent.Message && ev.message.content == "分帧错误重连成功") {
                        sepRecoveredMsg.complete(ev)
                    }
                }
            }
            sepClient.connect()
            assertEquals("分帧错误重连成功", withTimeout(3_000L) { sepRecoveredMsg.await() }.message.content)
            val sepTransitions = synchronized(sepEvents) {
                sepEvents.filter { it is DanmakuEvent.Connected || it is DanmakuEvent.Disconnected }
            }
            sepClient.disconnect()
            sepCollect.cancelAndJoin()
            assertEquals(
                listOf(DanmakuEvent.Connected, DanmakuEvent.Disconnected, DanmakuEvent.Connected),
                sepTransitions
            )
            assertTrue(sepCancelCount.get() >= 1)
            assertTrue(sepConnectCount.get() >= 2)
            assertFalse(
                "Trailing chatmsg after post-loginres WS error must NEVER be delivered",
                sepEvents.filterIsInstance<DanmakuEvent.Message>().any { it.message.content == "已建立后错误脏弹幕" }
            )
        }

    @Test
    fun `DouyuDanmakuClient TCP loginres immediately followed by error then chatmsg closes socket drops chatmsg and rotates to Node 1`() =
        runBlocking {
            ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { node0 ->
                ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { node1 ->
                    val node0Hits = AtomicInteger(0)
                    val node1Hits = AtomicInteger(0)
                    val node0Stop = CountDownLatch(1)

                    val node0Thread = Thread {
                        try {
                            node0.accept().use { conn ->
                                node0Hits.incrementAndGet()
                                val input = conn.getInputStream()
                                val output = conn.getOutputStream()
                                DouyuSttCodec.readPacket(input)
                                val batch = ByteArrayOutputStream().apply {
                                    write(
                                        DouyuSttCodec.encodePacket(
                                            "type@=loginres/userid@=0/",
                                            DouyuSttCodec.SERVER_MSG_TYPE
                                        )
                                    )
                                    write(
                                        DouyuSttCodec.encodePacket(
                                            "type@=error/code@=51/",
                                            DouyuSttCodec.SERVER_MSG_TYPE
                                        )
                                    )
                                    write(
                                        DouyuSttCodec.encodePacket(
                                            "type@=chatmsg/nn@=坏节点/txt@=TCP错误后的脏弹幕/",
                                            DouyuSttCodec.SERVER_MSG_TYPE
                                        )
                                    )
                                }.toByteArray()
                                output.write(batch)
                                output.flush()
                                node0Stop.await(3, TimeUnit.SECONDS)
                            }
                        } catch (_: Throwable) {
                        }
                    }.apply { isDaemon = true; start() }

                    val node1Thread = Thread {
                        try {
                            node1.accept().use { conn ->
                                node1Hits.incrementAndGet()
                                val input = conn.getInputStream()
                                val output = conn.getOutputStream()
                                DouyuSttCodec.readPacket(input)
                                val reply = ByteArrayOutputStream().apply {
                                    write(
                                        DouyuSttCodec.encodePacket(
                                            "type@=loginres/userid@=0/",
                                            DouyuSttCodec.SERVER_MSG_TYPE
                                        )
                                    )
                                    write(
                                        DouyuSttCodec.encodePacket(
                                            "type@=chatmsg/nn@=备份节点/txt@=Node1接管成功/",
                                            DouyuSttCodec.SERVER_MSG_TYPE
                                        )
                                    )
                                }.toByteArray()
                                output.write(reply)
                                output.flush()
                                DouyuSttCodec.readPacket(input)
                                Thread.sleep(500L)
                            }
                        } catch (_: Throwable) {
                        }
                    }.apply { isDaemon = true; start() }

                    val client = DouyuDanmakuClient(
                        realRoomId = "6496945",
                        tcpEndpoints = listOf(
                            "127.0.0.1" to node0.localPort,
                            "127.0.0.1" to node1.localPort
                        ),
                        wsFallbackUrl = null,
                        heartbeatIntervalMs = 45_000L,
                        handshakeTimeoutMs = 1_500L
                    )

                    val events = Collections.synchronizedList(ArrayList<DanmakuEvent>())
                    val node1Msg = CompletableDeferred<DanmakuEvent.Message>()
                    val collectJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                        client.events.collect { ev ->
                            events.add(ev)
                            if (ev is DanmakuEvent.Message && ev.message.content == "Node1接管成功") {
                                node1Msg.complete(ev)
                            }
                        }
                    }

                    val startedNs = System.nanoTime()
                    client.connect()
                    val msg = withTimeout(2_000L) { node1Msg.await() }
                    val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)

                    node0Stop.countDown()
                    client.disconnect()
                    collectJob.cancel()
                    node0Thread.join(1_000L)
                    node1Thread.join(1_000L)

                    assertEquals(1, node0Hits.get())
                    assertEquals(1, node1Hits.get())
                    assertTrue("Expected immediate failover to Node 1 (took ${elapsedMs}ms)", elapsedMs < 900L)
                    assertEquals("Node1接管成功", msg.message.content)
                    assertEquals(
                        listOf(DanmakuEvent.Connected, DanmakuEvent.Disconnected, DanmakuEvent.Connected),
                        synchronized(events) {
                            events.filter { it is DanmakuEvent.Connected || it is DanmakuEvent.Disconnected }.take(3)
                        }
                    )
                    val allContents = events.filterIsInstance<DanmakuEvent.Message>().map { it.message.content }
                    assertFalse(
                        "Trailing chatmsg after TCP loginres->error must NEVER be delivered, got $allContents",
                        "TCP错误后的脏弹幕" in allContents
                    )
                }
            }
        }

    @Test
    fun `DouyuExtractor fails with IOException when error is 0 but status or nested data status is 503`() =
        runBlocking {
            for (badPayload in listOf(
                """{"error": 0, "status": 503, "msg": "busy", "data": {"rl": [], "relateShow": []}}""",
                """{"error": 0, "data": {"status": 503, "rl": [], "relateShow": []}}"""
            )) {
                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(badPayload.toResponseBody("application/json".toMediaType()))
                            .build()
                    })
                    .build()

                val extractor = DouyuExtractor(httpClient = client)
                assertTrue(
                    "getPopularRooms must fail on $badPayload",
                    extractor.getPopularRooms(1).exceptionOrNull() is IOException
                )
                assertTrue(
                    "getCategoryRooms must fail on $badPayload",
                    extractor.getCategoryRooms(LiveCategory(Platform.DOUYU, "1", "1", "LOL"), 1)
                        .exceptionOrNull() is IOException
                )
                assertTrue(
                    "searchRooms must fail on $badPayload",
                    extractor.searchRooms("dota", 1).exceptionOrNull() is IOException
                )
            }
        }

    @Test
    fun `DouyuDanmakuClient TCP handshake watchdog aborts blocked loginreq write and rotates to Node 1`() =
        runBlocking {
            ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { node1 ->
                val dialAttempt = AtomicInteger(0)
                val blockedWriteClosedByWatchdog = CountDownLatch(1)

                val node1Thread = Thread {
                    try {
                        node1.accept().use { conn ->
                            val input = conn.getInputStream()
                            val output = conn.getOutputStream()
                            DouyuSttCodec.readPacket(input)
                            val reply = ByteArrayOutputStream().apply {
                                write(
                                    DouyuSttCodec.encodePacket(
                                        "type@=loginres/userid@=0/",
                                        DouyuSttCodec.SERVER_MSG_TYPE
                                    )
                                )
                                write(
                                    DouyuSttCodec.encodePacket(
                                        "type@=chatmsg/nn@=写阻塞切换/txt@=Node1写超时接管成功/",
                                        DouyuSttCodec.SERVER_MSG_TYPE
                                    )
                                )
                            }.toByteArray()
                            output.write(reply)
                            output.flush()
                            DouyuSttCodec.readPacket(input)
                            Thread.sleep(500L)
                        }
                    } catch (_: Throwable) {
                    }
                }.apply { isDaemon = true; start() }

                val client = DouyuDanmakuClient(
                    realRoomId = "6496945",
                    tcpEndpoints = listOf(
                        "127.0.0.1" to 1, // intercepted by blocking mock socket on attempt 1
                        "127.0.0.1" to node1.localPort
                    ),
                    wsFallbackUrl = null,
                    heartbeatIntervalMs = 45_000L,
                    handshakeTimeoutMs = 150L
                ).apply {
                    socketFactory = {
                        if (dialAttempt.incrementAndGet() == 1) {
                            object : Socket() {
                                private val closedLatch = CountDownLatch(1)
                                override fun connect(endpoint: SocketAddress?, timeout: Int) {}
                                override fun setTcpNoDelay(on: Boolean) {}
                                override fun setKeepAlive(on: Boolean) {}
                                override fun setSoTimeout(timeout: Int) {}
                                override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
                                override fun getOutputStream(): OutputStream = object : OutputStream() {
                                    override fun write(b: Int) {
                                        write(byteArrayOf(b.toByte()), 0, 1)
                                    }
                                    override fun write(b: ByteArray, off: Int, len: Int) {
                                        // Simulate TCP send buffer stall during initial loginreq write until watchdog closes socket!
                                        closedLatch.await(5, TimeUnit.SECONDS)
                                        throw SocketException("Socket closed during blocked loginreq write")
                                    }
                                }
                                override fun close() {
                                    closedLatch.countDown()
                                    blockedWriteClosedByWatchdog.countDown()
                                }
                            }
                        } else {
                            Socket()
                        }
                    }
                }

                val node1Msg = CompletableDeferred<DanmakuEvent.Message>()
                val collectJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                    client.events.collect { ev ->
                        if (ev is DanmakuEvent.Message) node1Msg.complete(ev)
                    }
                }

                val startedNs = System.nanoTime()
                client.connect()
                val msg = withTimeout(2_000L) { node1Msg.await() }
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)

                client.disconnect()
                collectJob.cancel()
                node1Thread.join(1_000L)

                assertTrue(
                    "Handshake watchdog must close socket stuck in initial loginreq write",
                    blockedWriteClosedByWatchdog.await(500, TimeUnit.MILLISECONDS)
                )
                assertEquals(2, dialAttempt.get())
                assertTrue("Expected failover well under 1.5s (took ${elapsedMs}ms)", elapsedMs < 1_500L)
                assertEquals("Node1写超时接管成功", msg.message.content)
            }
        }
}
