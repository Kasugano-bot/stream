package io.github.kasuganobot.stream.platform.huya

import io.github.kasuganobot.stream.core.media.rankedVideoQuality
import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.DanmakuType
import io.github.kasuganobot.stream.core.model.LiveCategory
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.StreamFormat
import io.github.kasuganobot.stream.core.model.StreamQuality
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.platform.LiveStreamEmptyException
import io.github.kasuganobot.stream.core.platform.PlatformAuthStore
import io.github.kasuganobot.stream.core.platform.RoomUnavailableException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.UnknownHostException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI

class HuyaProtocolUnitTest {

    @Test
    fun tarsCodec_roundTripsAllFourteenTypesAndExtendedTags() {
        val longString = "虎牙直播Tars长字符串测试_".repeat(30) // > 255 UTF-8 bytes -> STRING4
        val rawBinary = ByteArray(259) { idx -> (idx and 0xFF).toByte() } // SIMPLE_LIST

        val encoded = HuyaTarsCodec.buildBytes { w ->
            w.writeByte(0, 0) // ZERO_TAG (12)
            w.writeByte(1, (-42).toByte()) // BYTE (0)
            w.writeShort(2, (-12345).toShort()) // SHORT (1)
            w.writeInt(3, -1_234_567_890) // INT (2)
            w.writeLong(4, 2_367_547_387L) // LONG (3) > Int.MAX_VALUE!
            w.writeLong(5, -9_000_123_456_789L) // Negative 64-bit LONG (3)
            w.writeFloat(6, 0.0f) // ZERO_TAG float
            w.writeFloat(7, -3.25f) // FLOAT (4)
            w.writeDouble(8, PI) // DOUBLE (5)
            w.writeString(9, "虎牙原画60帧") // STRING1 (6)
            w.writeString(10, longString) // STRING4 (7)
            w.writeStringMap(11, mapOf("k1" to "v1", "平台" to "虎牙")) // MAP (8)
            w.writeStringList(12, listOf("live:1346609715", "chat:1346609715")) // LIST (9)
            w.writeStruct(13) { nested -> // STRUCT_BEGIN (10) & STRUCT_END (11)
                nested.writeLong(0, 4_735_218_230L)
                nested.writeString(2, "NestedStreamer")
            }
            w.writeBytes(14, rawBinary) // SIMPLE_LIST (13)
            w.writeLong(20, 9_876_543_210L) // Extended tag >= 15
            w.writeString(200, "ExtendedTag200")
        }

        val r = HuyaTarsCodec.Reader(encoded)
        assertEquals(0.toByte(), r.readByte(0))
        assertEquals((-42).toByte(), r.readByte(1))
        assertEquals((-12345).toShort(), r.readShort(2))
        assertEquals(-1_234_567_890, r.readInt(3))
        assertEquals(2_367_547_387L, r.readLong(4))
        assertEquals(-9_000_123_456_789L, r.readLong(5))
        assertEquals(0.0f, r.readFloat(6), 1e-6f)
        assertEquals(-3.25f, r.readFloat(7), 1e-6f)
        assertEquals(PI, r.readDouble(8), 1e-12)
        assertEquals("虎牙原画60帧", r.readString(9))
        assertEquals(longString, r.readString(10))
        assertEquals(mapOf("k1" to "v1", "平台" to "虎牙"), r.readStringMap(11))
        assertEquals(listOf("live:1346609715", "chat:1346609715"), r.readStringList(12))

        // Verify optional missing tag lookup does not corrupt reader position
        assertEquals("fallback", r.readString(99, "fallback"))

        val nestedPair = r.readStruct(13) { nested ->
            nested.readLong(0) to nested.readString(2)
        }
        assertEquals(4_735_218_230L to "NestedStreamer", nestedPair)
        assertArrayEquals(rawBinary, r.readBytes(14))
        assertEquals(9_876_543_210L, r.readLong(20))
        assertEquals("ExtendedTag200", r.readString(200))
        assertFalse(r.hasRemaining())
    }

    @Test
    fun tarsCodec_readStructConsumesUnreadTrailingInnerTagsWithoutOuterTagCollision() {
        // Reproduces Huya's exact MessageNotice hazard: HYSender (struct@tag0) has gender at inner tag 3,
        // while outer MessageNotice has chat text at outer tag 3!
        val payload = HuyaTarsCodec.buildBytes { outer ->
            outer.writeStruct(0) { sender ->
                sender.writeLong(0, 2_367_547_387L)
                sender.writeLong(1, 2_367_547_387L)
                sender.writeString(2, "狂魔哥")
                sender.writeInt(3, 1) // inner tag 3 (gender) intentionally NOT read by block below
                sender.writeString(4, "extraInnerField")
            }
            outer.writeLong(1, 1346609715L)
            outer.writeString(3, "这波团战太顶了！") // outer tag 3 (chat content)
        }

        val reader = HuyaTarsCodec.Reader(payload)
        val nick = reader.readStruct(0) { sender ->
            // Intentionally read ONLY tag 2 and leave inner tag 3 & tag 4 unread
            sender.readString(2)
        }
        val chatContent = reader.readString(3)

        assertEquals("狂魔哥", nick)
        assertEquals("这波团战太顶了！", chatContent)
    }

    @Test
    fun tup3Framing_roundTripsGetCdnTokenInfoExRequestAndResponse() {
        val reqFramed = HuyaAntiCodeSigner.encodeGetCdnTokenInfoExRequest(
            flvUrl = "http://tx.flv.huya.com/src",
            streamName = "78941969-2559461593-imgplus",
            requestId = 42
        )
        val decodedReq = HuyaTarsCodec.decodeTupPacket(reqFramed)
        assertEquals(HuyaTarsCodec.TUP_VERSION_3, decodedReq.version)
        assertEquals(42, decodedReq.requestId)
        assertEquals("liveui", decodedReq.servantName)
        assertEquals("getCdnTokenInfoEx", decodedReq.funcName)
        val tReqBytes = decodedReq.attributes["tReq"]
        assertNotNull(tReqBytes)
        val parsedReq = HuyaTarsCodec.Reader(tReqBytes!!).readStruct(0) { r ->
            Triple(r.readString(0), r.readString(1), r.readInt(4))
        }
        assertEquals(
            Triple("http://tx.flv.huya.com/src", "78941969-2559461593-imgplus", 66),
            parsedReq
        )

        // Simulate WUP TUP3 response containing tRsp -> GetCdnTokenExResp
        val sampleToken =
            "wsSecret=12a05d56cc426a28b0dea184b824d2a4&wsTime=6b1fae2c&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D&ctype=huya_pc_exe&fs=gctex"
        val tRspStruct = HuyaTarsCodec.buildStructPayload(0) { w ->
            w.writeString(0, sampleToken)
            w.writeInt(1, 7200)
        }
        val fakeRespPacket = HuyaTarsCodec.encodeTup3Request(
            servantName = "liveui",
            funcName = "getCdnTokenInfoEx",
            attributes = mapOf("tRsp" to tRspStruct),
            requestId = 42,
            status = mapOf("STATUS_RESULT_CODE" to "0")
        )
        val (flvToken, expireSec) = HuyaAntiCodeSigner.decodeGetCdnTokenInfoExResponse(fakeRespPacket)
        assertEquals(sampleToken, flvToken)
        assertEquals(7200, expireSec)
    }

    @Test
    fun parseFlexLong_handlesScientificFloatsAndWrappedJsonValues() {
        assertEquals(2_367_547_387L, HuyaTarsCodec.parseFlexLong("2.367547387e+09"))
        assertEquals(49_900_521L, HuyaTarsCodec.parseFlexLong("49900521.0"))
        assertEquals(1_346_609_715L, HuyaTarsCodec.parseFlexLong("\"1346609715\""))

        val jsonObj = Json.parseToJsonElement(
            """{"sci": 2.367547387e+09, "gidMap": {"value": "1663,2001"}, "floatGid": 1.0}"""
        )
        val map = jsonObj as kotlinx.serialization.json.JsonObject
        assertEquals(2_367_547_387L, HuyaTarsCodec.parseFlexLong(map["sci"]))
        assertEquals(1663L, HuyaTarsCodec.parseFlexLong(map["gidMap"]))
        assertEquals("1", HuyaTarsCodec.parseFlexString(map["floatGid"]))
    }

    @Test
    fun rotl32By8_and_buildAntiCode_matchDeterministicVectorsAndOmitOriginRatio() {
        // 1346609715 = 0x00000000_5043A233 -> low rotl8 = 0x43A23350 = 1134703440
        assertEquals(1_134_703_440L, HuyaAntiCodeSigner.rotl32By8(1_346_609_715L))
        // 2367547387 = 0x00000000_8D1DE7FB -> low rotl8 = 0x1DE7FB8D = 501742477
        assertEquals(501_742_477L, HuyaAntiCodeSigner.rotl32By8(2_367_547_387L))
        // High 32 bits preserved without sign-extension corruption when bit 31 of rotated low is 1
        assertEquals(0x00000002_80345612L, HuyaAntiCodeSigner.rotl32By8(0x00000002_12803456L))

        val presenterUid = 1_346_609_715L
        val streamName = "78941969-2559461593-10992803837303062528-2693342886-10057-A-0-1-imgplus"
        val rawWupToken =
            "wsSecret=old&wsTime=6b1fae50&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D&ctype=huya_pc_exe&fs=gctex"
        val fixedNowMs = 1_797_238_000_000L

        val signedPc = HuyaAntiCodeSigner.buildAntiCode(
            streamName = streamName,
            presenterUid = presenterUid,
            rawToken = rawWupToken,
            nowMs = fixedNowMs,
            randomDouble1 = 0.25,
            randomDouble2 = 0.5,
            extendShortWsTime = false
        )

        val expectedSeqId = presenterUid + fixedNowMs
        val expectedConvertUid = 1_134_703_440L
        val expectedSecretHash = NetworkClientFactory.md5Hex("$expectedSeqId|huya_pc_exe|0")
        val expectedWsSecret = NetworkClientFactory.md5Hex(
            "DWq8BcJ3h6DJt6TY_${expectedConvertUid}_${streamName}_${expectedSecretHash}_6b1fae50"
        )

        val parsedParams = HuyaAntiCodeSigner.parseQueryParams(signedPc)
        assertEquals(expectedWsSecret, parsedParams["wsSecret"])
        assertEquals("6b1fae50", parsedParams["wsTime"])
        assertEquals(expectedSeqId.toString(), parsedParams["seqid"])
        assertEquals("huya_pc_exe", parsedParams["ctype"])
        assertEquals("gctex", parsedParams["fs"])
        assertEquals("0", parsedParams["t"])
        assertEquals(expectedConvertUid.toString(), parsedParams["u"])
        assertEquals("2401090219", parsedParams["sv"])
        assertEquals(fixedNowMs.toString(), parsedParams["sdk_sid"])
        // Ensure fm was NOT double-encoded (%253D)
        assertFalse(signedPc.contains("%253D", ignoreCase = true))
        assertTrue(signedPc.contains("fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D"))

        // Verify Origin (bitrate == 0) omits &ratio= completely and upgrades http:// -> https://
        val originUrl = HuyaAntiCodeSigner.buildSignedFlvUrl(
            baseFlvUrl = "http://tx.flv.huya.com/src",
            streamName = streamName,
            signedAntiCode = signedPc,
            bitrate = 0
        )
        assertTrue(originUrl.startsWith("https://tx.flv.huya.com/src/$streamName.flv?"))
        assertTrue(originUrl.endsWith("&codec=264"))
        assertFalse("Origin URL must NEVER include ratio parameter", originUrl.contains("ratio="))

        // Verify positive bitrate appends &ratio=4000 when different from defaultBitrate
        val hdUrl = HuyaAntiCodeSigner.buildSignedFlvUrl(
            baseFlvUrl = "http://tx.flv.huya.com/src",
            streamName = streamName,
            signedAntiCode = signedPc,
            bitrate = 4000,
            defaultBitrate = 20000
        )
        assertTrue(hdUrl.endsWith("&codec=264&ratio=4000"))

        // Verify bitrate == defaultBitrate omits &ratio= completely
        val defaultRateUrl = HuyaAntiCodeSigner.buildSignedFlvUrl(
            baseFlvUrl = "http://tx.flv.huya.com/src",
            streamName = streamName,
            signedAntiCode = signedPc,
            bitrate = 20000,
            defaultBitrate = 20000
        )
        assertFalse("bitrate == defaultBitrate must omit ratio=", defaultRateUrl.contains("ratio="))

        // Verify tars_mp (t=102) web fallback uses matched ctype=tars_mp&t=102 and +24h wsTime
        val fallbackAnti = HuyaAntiCodeSigner.buildWebFallbackAntiCode(
            streamName = streamName,
            presenterUid = presenterUid,
            rawWebAntiCode = rawWupToken,
            nowMs = fixedNowMs,
            randomDouble1 = 0.1,
            randomDouble2 = 0.2
        )
        val fallbackParams = HuyaAntiCodeSigner.parseQueryParams(fallbackAnti)
        assertEquals("tars_mp", fallbackParams["ctype"])
        assertEquals("102", fallbackParams["t"])
        assertEquals(expectedConvertUid.toString(), fallbackParams["u"])
        assertEquals(((fixedNowMs / 1000L) + 86_400L).toString(16), fallbackParams["wsTime"])
    }

    @Test
    fun extractorParsers_handleScientificIdsCdnPriorityAndMobileHnfGlobalInit() {
        val sampleProfileJson = """
            {
              "status": 200,
              "data": {
                "liveStatus": "ON",
                "realLiveStatus": "ON",
                "chTopId": 2.367547387e+09,
                "subChId": 2.367547387e+09,
                "profileInfo": {
                  "nick": "姿态Zz1tai",
                  "avatar180": "http://huyaimg.msstatic.com/avatar/test.jpg",
                  "yyid": 1.486578378e+09
                },
                "liveData": {
                  "profileRoom": 333003,
                  "introduction": "英雄联盟解说 &amp; 复盘",
                  "screenshot": "http://live-cover.msstatic.com/huyalive/cover.jpg",
                  "gameFullName": "英雄联盟",
                  "totalCount": 2.98e+06,
                  "bitRateInfo": "[{\"sDisplayName\":\"蓝光10M\",\"iBitRate\":0,\"iCodecType\":0},{\"sDisplayName\":\"蓝光4M\",\"iBitRate\":4000,\"iCodecType\":0},{\"sDisplayName\":\"超清\",\"iBitRate\":2000,\"iCodecType\":0}]"
                },
                "stream": {
                  "baseSteamInfoList": [
                    {"sCdnType": "HW", "sFlvUrl": "http://hw.flv.huya.com/src", "sStreamName": "s1", "lChannelId": 2.367547387e+09, "sFlvAntiCode": "wsTime=1&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D&fs=bgct"},
                    {"sCdnType": "HS", "sFlvUrl": "http://hs.flv.huya.com/src", "sStreamName": "s1", "lChannelId": 2.367547387e+09, "sFlvAntiCode": "wsTime=1&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D&fs=bgct"},
                    {"sCdnType": "AL", "sFlvUrl": "http://al.flv.huya.com/src", "sStreamName": "s1", "lChannelId": 2.367547387e+09, "sFlvAntiCode": "wsTime=1&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D&fs=bgct"},
                    {"sCdnType": "TX", "sFlvUrl": "http://tx.flv.huya.com/src", "sStreamName": "s1", "lChannelId": 2.367547387e+09, "sFlvAntiCode": "wsTime=1&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D&fs=bgct"}
                  ]
                }
              }
            }
        """.trimIndent()

        val snap = HuyaExtractor.parseProfileRoomJson("333003", sampleProfileJson)
        assertEquals(LiveStatus.LIVE, snap.room.status)
        assertEquals("333003", snap.room.realRoomId)
        assertEquals("英雄联盟解说 & 复盘", snap.room.title)
        assertEquals(2_367_547_387L, snap.lChannelId)
        assertEquals("2367547387", snap.room.extraData["lChannelId"])
        assertEquals(2_980_000L, snap.room.viewerCount)
        assertEquals(listOf("TX", "AL", "HS", "HW"), snap.candidates.map { it.cdnType })
        assertEquals(0, snap.qualities.first().bitrate)

        // Verify mobile HNF_GLOBAL_INIT parser with vanity slug + embedded JS function
        val sampleMobileHtml = """
            <html><body><script>
            window.HNF_GLOBAL_INIT = {
              "welcomeText": "欢迎来到LPL官方直播间",
              "helperFn": function(a, b) { return a + b; },
              "roomInfo": {
                "eLiveStatus": 3,
                "tProfileInfo": {"sNick": "虎牙英雄联盟赛事", "sAvatar180": "https://huyaimg.msstatic.com/a.jpg"},
                "tLiveInfo": {
                  "lProfileRoom": 660000,
                  "lYyid": 1486578378,
                  "sIntroduction": "LPL 精彩赛事重播",
                  "sScreenshot": "https://live-cover.msstatic.com/lpl.jpg",
                  "sGameFullName": "英雄联盟",
                  "lTotalCount": 1250000,
                  "tLiveStreamInfo": {
                    "vStreamInfo": {"value": []},
                    "vBitRateInfo": {"value": [{"sDisplayName": "2K HDR", "iBitRate": 14100, "iCodecType": 1}, {"sDisplayName": "蓝光10M", "iBitRate": 0, "iCodecType": 0}]}
                  }
                }
              }
            };
            </script></body></html>
        """.trimIndent()
        val mobileSnap = HuyaExtractor.parseMobileHtmlInit("lpl", sampleMobileHtml)
        assertEquals("lpl", mobileSnap.room.roomId)
        assertEquals("660000", mobileSnap.room.realRoomId)
        assertEquals(LiveStatus.REPLAY, mobileSnap.room.status)
        assertEquals("虎牙英雄联盟赛事", mobileSnap.room.streamerName)
        assertEquals(1, mobileSnap.qualities.size) // HDR filtered out, Origin preserved
        assertEquals(0, mobileSnap.qualities.first().bitrate)
    }

    @Test
    fun danmakuCodec_preservesContentColorWhenBulletFormatOnlySetsPosition() {
        fun decode(bulletColor: Int?): DanmakuEvent.Message {
            val notice = HuyaTarsCodec.buildBytes { writer ->
                writer.writeString(3, "顶部弹幕")
                writer.writeStruct(5) { it.writeInt(0, 0xFF0000) }
                writer.writeStruct(6) { bullet ->
                    if (bulletColor != null) bullet.writeInt(0, bulletColor)
                    bullet.writeInt(3, 2)
                }
            }
            return HuyaDanmakuClient.decodePushPayload(
                HuyaDanmakuClient.URI_MESSAGE_NOTICE, notice
            ) as DanmakuEvent.Message
        }

        for (missing in listOf(null, 0, -1)) {
            val message = decode(missing).message
            assertEquals(0xFF0000, message.colorRgb)
            assertEquals(DanmakuType.TOP, message.type)
        }
        assertEquals(0x00CCFF, decode(0x00CCFF).message.colorRgb)
    }

    @Test
    fun danmakuCodec_encodesSubscriptionsAndDecodesChatAndPopularityFrames() {
        val channelId = 1_346_609_715L
        val userReg = HuyaDanmakuClient.encodeUserInfoRegisterCommand(
            ayyuid = 1_486_578_378L,
            lChannelId = channelId,
            lSubChannelId = channelId
        )
        val userRegOuter = HuyaTarsCodec.Reader(userReg)
        assertEquals(HuyaDanmakuClient.CMD_REGISTER_USER_INFO, userRegOuter.readInt(0))
        val wsUserReader = HuyaTarsCodec.Reader(userRegOuter.readBytes(1)!!)
        assertEquals(1_486_578_378L, wsUserReader.readLong(0))
        assertTrue(wsUserReader.readBoolean(1))
        assertEquals(channelId, wsUserReader.readLong(4))
        assertEquals(channelId, wsUserReader.readLong(5))

        val topicReg = HuyaDanmakuClient.encodeTopicGroupRegisterCommand(channelId)
        val topicOuter = HuyaTarsCodec.Reader(topicReg)
        assertEquals(HuyaDanmakuClient.CMD_REGISTER_GROUP, topicOuter.readInt(0))
        val topicInner = HuyaTarsCodec.Reader(topicOuter.readBytes(1)!!)
        assertEquals(
            listOf("live:1346609715", "chat:1346609715"),
            topicInner.readStringList(0)
        )

        // Verify heartbeat Tars frame is valid Tars CMD_WUP_HEARTBEAT (cmdType = 3)
        val hbOuter = HuyaTarsCodec.Reader(HuyaDanmakuClient.HEARTBEAT_TARS_BYTES)
        assertEquals(HuyaDanmakuClient.CMD_WUP_HEARTBEAT, hbOuter.readInt(0))
        assertNotNull(hbOuter.readBytes(1))

        // Build synthetic uri == 1400L live chat frame
        val messageNotice = HuyaTarsCodec.buildBytes { m ->
            m.writeStruct(0) { sender ->
                sender.writeLong(0, 2_367_547_387L)
                sender.writeLong(1, 2_367_547_387L)
                sender.writeString(2, "峡谷先锋")
                sender.writeInt(3, 1)
            }
            m.writeString(3, "全华班冲冲冲！")
            m.writeStruct(6) { bf ->
                bf.writeInt(0, 0xFF9500)
                bf.writeInt(3, 1)
            }
        }
        val push1400 = HuyaTarsCodec.buildBytes { p ->
            p.writeInt(0, 0)
            p.writeLong(1, 1400L)
            p.writeBytes(2, messageNotice)
        }
        val frame1400 = HuyaTarsCodec.buildBytes { cmd ->
            cmd.writeInt(0, HuyaDanmakuClient.CMD_S2C_MSG_PUSH)
            cmd.writeBytes(1, push1400)
        }

        val chatEvents = HuyaDanmakuClient.decodeIncomingFrame(frame1400)
        assertEquals(1, chatEvents.size)
        val msgEvent = chatEvents.first() as DanmakuEvent.Message
        assertEquals("峡谷先锋", msgEvent.message.userName)
        assertEquals("全华班冲冲冲！", msgEvent.message.content)
        assertEquals(0xFF9500, msgEvent.message.colorRgb)
        assertEquals(DanmakuType.SCROLL, msgEvent.message.type)

        // Build synthetic uri == 8006L online popularity frame
        val onlinePayload = HuyaTarsCodec.buildBytes { w ->
            w.writeLong(0, 3_456_789L)
        }
        val push8006 = HuyaTarsCodec.buildBytes { p ->
            p.writeInt(0, 0)
            p.writeLong(1, 8006L)
            p.writeBytes(2, onlinePayload)
        }
        val frame8006 = HuyaTarsCodec.buildBytes { cmd ->
            cmd.writeInt(0, HuyaDanmakuClient.CMD_S2C_MSG_PUSH)
            cmd.writeBytes(1, push8006)
        }

        val popEvents = HuyaDanmakuClient.decodeIncomingFrame(frame8006)
        assertEquals(listOf(DanmakuEvent.Popularity(3_456_789L)), popEvents)
    }

    @Test
    fun antiCutoff_wupForcesMatchedPcExeExtends300sWsTimeTo24hAndUnlocksImgplusOrigin() {
        val nowMs = 1_797_247_497_000L
        val nowSec = nowMs / 1000L
        val short300sHex = (nowSec + 300L).toString(16) // ~5-minute WUP wsTime from real phone log
        val expected24hHex = (nowSec + 86_400L).toString(16)
        val presenterUid = 1_867_489_698L
        val streamName = "1867489698-1867489698-8020807178526916608-3735102852-10057-A-0-1"

        // WUP token returning ctype=huya_webh5 WITHOUT &t= and short 300s wsTime
        val mismatchedWupToken =
            "wsSecret=short&wsTime=$short300sHex&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D&ctype=huya_webh5&fs=gctex"

        // 1) When forcePcExe = true (WUP paired with HYSDK_UA), ctype=huya_pc_exe&t=0 + 24h wsTime
        val wupSigned = HuyaAntiCodeSigner.buildAntiCode(
            streamName = streamName,
            presenterUid = presenterUid,
            rawToken = mismatchedWupToken,
            nowMs = nowMs,
            forcePcExe = true
        )
        val wupParams = HuyaAntiCodeSigner.parseQueryParams(wupSigned)
        assertEquals("huya_pc_exe", wupParams["ctype"])
        assertEquals("0", wupParams["t"])
        assertEquals(expected24hHex, wupParams["wsTime"])
        assertEquals("2401090219", wupParams["sv"])
        assertEquals(nowMs.toString(), wupParams["sdk_sid"])

        // 2) When forcePcExe = false, ctype=huya_webh5 maps to t=100 (NEVER ctype=huya_webh5&t=0!)
        val webH5Signed = HuyaAntiCodeSigner.buildAntiCode(
            streamName = streamName,
            presenterUid = presenterUid,
            rawToken = mismatchedWupToken,
            nowMs = nowMs,
            forcePcExe = false
        )
        val webH5Params = HuyaAntiCodeSigner.parseQueryParams(webH5Signed)
        assertEquals("huya_webh5", webH5Params["ctype"])
        assertEquals("100", webH5Params["t"])
        assertEquals(expected24hHex, webH5Params["wsTime"])

        assertEquals("huya_live" to 100L, HuyaAntiCodeSigner.resolveMatchedPlatform("huya_live", null))
        assertEquals("tars_mp" to 102L, HuyaAntiCodeSigner.resolveMatchedPlatform("tars_mp", "0"))
        assertEquals("tars_mobile" to 103L, HuyaAntiCodeSigner.resolveMatchedPlatform("hysdk-m", null))

        // 3) -imgplus Origin unlock: stripped for bitrate == 0 or defaultBitrate when >=4000 tier exists,
        //    preserved on <4000 mobile-only streams!
        val pcQualities = listOf(
            StreamQuality(id = "0", name = "原画 · 蓝光20M", bitrate = 0, sortOrder = 0),
            StreamQuality(id = "8000", name = "蓝光8M", bitrate = 8000, sortOrder = 1),
            StreamQuality(id = "4000", name = "蓝光4M", bitrate = 4000, sortOrder = 2),
            StreamQuality(id = "2000", name = "超清", bitrate = 2000, sortOrder = 3)
        )
        val mobileOnlyQualities = listOf(
            StreamQuality(id = "0", name = "原画", bitrate = 0, sortOrder = 0),
            StreamQuality(id = "2000", name = "超清", bitrate = 2000, sortOrder = 1),
            StreamQuality(id = "500", name = "流畅", bitrate = 500, sortOrder = 2)
        )
        val rawImgPlusName = "${streamName}-imgplus"

        assertEquals(
            streamName,
            HuyaAntiCodeSigner.resolveEffectiveStreamName(rawImgPlusName, 0, 20000, pcQualities)
        )
        assertEquals(
            streamName,
            HuyaAntiCodeSigner.resolveEffectiveStreamName(rawImgPlusName, 20000, 20000, pcQualities)
        )
        assertEquals(
            rawImgPlusName,
            HuyaAntiCodeSigner.resolveEffectiveStreamName(rawImgPlusName, 4000, 20000, pcQualities)
        )
        assertEquals(
            rawImgPlusName,
            HuyaAntiCodeSigner.resolveEffectiveStreamName(rawImgPlusName, 0, 2000, mobileOnlyQualities)
        )
    }

    @Test
    fun extractor_filtersP2pCdnsSortsByWebPriorityRateDedups3sSnapshotAndSignsDistinctCandidates() = runBlocking {
        val profileCalls = AtomicInteger(0)
        val primaryWupCalls = AtomicInteger(0)
        val backupWupCalls = AtomicInteger(0)
        val fakeClockMs = AtomicLong(1_797_248_000_000L)

        val profileRoomJson = """
            {
              "status": 200,
              "data": {
                "liveStatus": "ON",
                "realLiveStatus": "ON",
                "chTopId": 99999999,
                "subChId": 99999999,
                "profileInfo": {
                  "uid": 1867489698,
                  "yyid": 2120076550,
                  "nick": "杨齐家丶",
                  "profileRoom": 60066
                },
                "liveData": {
                  "profileRoom": 60066,
                  "uid": 11111111,
                  "bitRate": 20000,
                  "introduction": "20M真原画防断流测试",
                  "bitRateInfo": "[{\"sDisplayName\":\"蓝光20M\",\"iBitRate\":0,\"iCodecType\":0},{\"sDisplayName\":\"蓝光4M\",\"iBitRate\":4000,\"iCodecType\":0},{\"sDisplayName\":\"超清\",\"iBitRate\":2000,\"iCodecType\":0}]"
                },
                "stream": {
                  "baseSteamInfoList": [
                    {"sCdnType": "HY", "iWebPriorityRate": 100, "sFlvUrl": "http://hy.flv.huya.com/src", "sStreamName": "s60066-imgplus", "lChannelId": 99999999, "sFlvAntiCode": "wsTime=1&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D&fs=bgct"},
                    {"sCdnType": "HUYA", "iWebPriorityRate": 99, "sFlvUrl": "http://huya.flv.huya.com/src", "sStreamName": "s60066-imgplus", "lChannelId": 99999999, "sFlvAntiCode": "wsTime=1&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D&fs=bgct"},
                    {"sCdnType": "HYZJ", "iWebPriorityRate": 95, "sFlvUrl": "http://hyzj.flv.huya.com/src", "sStreamName": "s60066-imgplus", "lChannelId": 99999999, "sFlvAntiCode": "wsTime=1&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D&fs=bgct"},
                    {"sCdnType": "TX", "iWebPriorityRate": -1, "sFlvUrl": "http://tx.flv.huya.com/src", "sHlsUrl": "http://tx.hls.huya.com/src", "sStreamName": "s60066-imgplus", "lChannelId": 99999999, "sFlvAntiCode": "wsTime=1&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D&fs=bgct"},
                    {"sCdnType": "HW", "iWebPriorityRate": 20, "sFlvUrl": "http://hw.flv.huya.com/src", "sHlsUrl": "http://hw.hls.huya.com/src", "sStreamName": "s60066-imgplus", "lChannelId": 99999999, "sFlvAntiCode": "wsTime=1&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D&fs=bgct"},
                    {"sCdnType": "HS", "iWebPriorityRate": 80, "sFlvUrl": "http://hs.flv.huya.com/src", "sHlsUrl": "http://hs.hls.huya.com/src", "sStreamName": "s60066-imgplus", "lChannelId": 99999999, "sFlvAntiCode": "wsTime=1&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D&fs=bgct"}
                  ]
                }
              }
            }
        """.trimIndent()

        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                when (req.url.host) {
                    "mp.huya.com" -> {
                        profileCalls.incrementAndGet()
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(profileRoomJson.toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                    "wup.huya.com" -> {
                        primaryWupCalls.incrementAndGet()
                        // Verify upgraded HTTPS + Origin header (no trailing slash!) + HYSDK_UA 7100007
                        assertEquals("https", req.url.scheme)
                        assertEquals("https://www.huya.com", req.header("Origin"))
                        assertEquals("https://www.huya.com/", req.header("Referer"))
                        assertEquals(HuyaAntiCodeSigner.HYSDK_UA, req.header("User-Agent"))
                        // Simulate HTTP 502 on primary WUP to verify seamless failover to snmhuya.yst.aisee.tv
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(502)
                            .message("Bad Gateway")
                            .body(ByteArray(0).toResponseBody("application/octet-stream".toMediaType()))
                            .build()
                    }
                    "snmhuya.yst.aisee.tv" -> {
                        backupWupCalls.incrementAndGet()
                        val shortWsTime = ((fakeClockMs.get() / 1000L) + 300L).toString(16)
                        val wupToken =
                            "wsSecret=w&wsTime=$shortWsTime&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D&ctype=huya_webh5&fs=gctex"
                        val tRsp = HuyaTarsCodec.buildStructPayload(0) { w ->
                            w.writeString(0, wupToken)
                            w.writeInt(1, 300) // WUP short 300s expireTime that previously caused 5m refresh cutoff
                        }
                        val tupBytes = HuyaTarsCodec.encodeTup3Request(
                            servantName = "liveui",
                            funcName = "getCdnTokenInfoEx",
                            attributes = mapOf("tRsp" to tRsp),
                            requestId = 1,
                            status = mapOf("STATUS_RESULT_CODE" to "0")
                        )
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(tupBytes.toResponseBody("application/octet-stream".toMediaType()))
                            .build()
                    }
                    else -> throw AssertionError("Unexpected request URL: ${req.url}")
                }
            }
            .build()

        val extractor = HuyaExtractor(
            authStore = null,
            httpClient = mockClient,
            clockMs = { fakeClockMs.get() }
        )

        // 1) Simulate getRoomDetail + resolvePlayableStream 100ms apart -> MUST share 1 mp.huya.com call!
        val detail = extractor.getRoomDetail("60066").getOrThrow()
        assertEquals("1867489698", detail.extraData["presenterUid"]) // profileInfo.uid beat chTopId (99999999)!

        fakeClockMs.addAndGet(100L)
        val stream = extractor.resolvePlayableStream("60066", preferredQualityId = "0").getOrThrow()
        assertEquals("Expected 3s snapshot cache to deduplicate 100ms room open burst", 1, profileCalls.get())
        assertTrue(primaryWupCalls.get() >= 3)
        assertEquals(primaryWupCalls.get(), backupWupCalls.get())

        // 2) Blacklisted HY / HUYA / HYZJ filtered out; ordered by iWebPriorityRate (80 > 20 > -1)
        assertEquals(listOf("HS", "HW", "TX"), stream.lines.map { it.id })
        assertEquals("HS", stream.currentLine.id)

        // 3) Primary URL stripped -imgplus, upgraded to HTTPS, forced ctype=huya_pc_exe&t=0, and 24h TTL
        assertTrue(stream.url.startsWith("https://hs.flv.huya.com/src/s60066.flv?"))
        assertTrue(stream.url.contains("ctype=huya_pc_exe"))
        assertTrue(stream.url.contains("&t=0"))
        assertFalse(stream.url.contains("ratio="))
        val expectedExpiresSec = (fakeClockMs.get() / 1000L) + 86_400L
        assertEquals(expectedExpiresSec, stream.expiresAtEpochSec)

        // 4) Candidates include: 3 primary stripped FLVs + 1 secondary -imgplus FLV fallback + 3 tail HTTPS .m3u8 HLS
        val flvCandidates = stream.candidateUrls.filter { it.format == StreamFormat.FLV }
        val hlsCandidates = stream.candidateUrls.filter { it.format == StreamFormat.HLS }
        assertEquals(4, flvCandidates.size)
        assertTrue(flvCandidates.last().url.startsWith("https://hs.flv.huya.com/src/s60066-imgplus.flv?"))
        assertEquals(3, hlsCandidates.size)
        assertTrue(hlsCandidates.all { it.url.startsWith("https://") && it.url.substringBefore('?').endsWith(".m3u8") })
        assertEquals(StreamFormat.HLS, stream.candidateUrls.last().format)

        // 5) Every single candidate URL has a distinct single-use seqid!
        val seqIds = stream.candidateUrls.mapNotNull { cand ->
            HuyaAntiCodeSigner.parseQueryParams(cand.url.substringAfter('?'))["seqid"]
        }
        assertEquals(stream.candidateUrls.size, seqIds.size)
        assertEquals("Every candidate URL must have a distinct single-use seqid", seqIds.size, seqIds.toSet().size)

        // 6) Verify resolveQualityIdForRank reuses 3s snapshot cache with 0 extra mp.huya.com requests
        assertEquals("4000", extractor.resolveQualityIdForRank("60066", 1))
        assertEquals("2000", extractor.resolveQualityIdForRank("60066", 2, isTv = true))
        assertEquals(1, profileCalls.get())

        // 7) Advancing clock past 3_000ms refreshes mp.huya.com snapshot
        fakeClockMs.addAndGet(3_100L)
        val refreshedDetail = extractor.getRoomDetail("60066").getOrThrow()
        assertEquals("60066", refreshedDetail.realRoomId)
        assertEquals(2, profileCalls.get())
    }

    @Test
    fun extractor_prefetchesUniqueWupTokensConcurrentlyInParallel() = runBlocking {
        val wupBarrier = CountDownLatch(4)
        val allFourConcurrent = AtomicInteger(0)

        val profileRoomJson = """
            {
              "status": 200,
              "data": {
                "liveStatus": "ON",
                "realLiveStatus": "ON",
                "chTopId": 88888888,
                "subChId": 88888888,
                "profileInfo": {"uid": 1867489698, "yyid": 2120076550, "nick": "并发测试", "profileRoom": 88001},
                "liveData": {
                  "profileRoom": 88001,
                  "uid": 1867489698,
                  "bitRate": 20000,
                  "introduction": "并行WUP预取验证",
                  "bitRateInfo": "[{\"sDisplayName\":\"原画\",\"iBitRate\":0,\"iCodecType\":0}]"
                },
                "stream": {
                  "baseSteamInfoList": [
                    {"sCdnType": "TX", "iWebPriorityRate": 90, "sFlvUrl": "http://tx.flv.huya.com/src", "sStreamName": "s88001-imgplus", "lChannelId": 88888888, "sFlvAntiCode": "wsTime=1&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D&fs=bgct"},
                    {"sCdnType": "AL", "iWebPriorityRate": 80, "sFlvUrl": "http://al.flv.huya.com/src", "sStreamName": "s88001-imgplus", "lChannelId": 88888888, "sFlvAntiCode": "wsTime=1&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D&fs=bgct"},
                    {"sCdnType": "HS", "iWebPriorityRate": 70, "sFlvUrl": "http://hs.flv.huya.com/src", "sStreamName": "s88001-imgplus", "lChannelId": 88888888, "sFlvAntiCode": "wsTime=1&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D&fs=bgct"},
                    {"sCdnType": "HW", "iWebPriorityRate": 60, "sFlvUrl": "http://hw.flv.huya.com/src", "sStreamName": "s88001-imgplus", "lChannelId": 88888888, "sFlvAntiCode": "wsTime=1&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D&fs=bgct"}
                  ]
                }
              }
            }
        """.trimIndent()

        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                when (req.url.host) {
                    "mp.huya.com" -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(profileRoomJson.toResponseBody("application/json".toMediaType()))
                        .build()
                    "wup.huya.com" -> {
                        wupBarrier.countDown()
                        if (wupBarrier.await(2, TimeUnit.SECONDS)) {
                            allFourConcurrent.incrementAndGet()
                        }
                        val wupToken =
                            "wsSecret=w&wsTime=6b1fae50&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D&ctype=huya_pc_exe&fs=gctex"
                        val tRsp = HuyaTarsCodec.buildStructPayload(0) { w ->
                            w.writeString(0, wupToken)
                            w.writeInt(1, 7200)
                        }
                        val tupBytes = HuyaTarsCodec.encodeTup3Request(
                            servantName = "liveui",
                            funcName = "getCdnTokenInfoEx",
                            attributes = mapOf("tRsp" to tRsp),
                            requestId = 1,
                            status = mapOf("STATUS_RESULT_CODE" to "0")
                        )
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(tupBytes.toResponseBody("application/octet-stream".toMediaType()))
                            .build()
                    }
                    else -> throw AssertionError("Unexpected host: ${req.url.host}")
                }
            }
            .build()

        val extractor = HuyaExtractor(httpClient = mockClient, clockMs = { 1_797_248_000_000L })
        val stream = extractor.resolvePlayableStream("88001").getOrThrow()

        assertEquals(
            "All 4 unique CDN WUP requests must arrive concurrently at the barrier (1x RTT)",
            4,
            allFourConcurrent.get()
        )
        assertEquals(listOf("TX", "AL", "HS", "HW"), stream.lines.map { it.id })
    }

    @Test
    fun danmakuClient_neverDropsSynchronousOnFailureOrOnOpenAndCancelsScopeOnDisconnectRestart() = runBlocking {
        val wsAttempts = AtomicInteger(0)
        val staleCloseReasons = Collections.synchronizedList(ArrayList<String>())
        val sentBinaryFrames = Collections.synchronizedList(ArrayList<ByteString>())

        val messageNotice = HuyaTarsCodec.buildBytes { m ->
            m.writeStruct(0) { sender ->
                sender.writeLong(0, 2_367_547_387L)
                sender.writeLong(1, 2_367_547_387L)
                sender.writeString(2, "秒连测试员")
            }
            m.writeString(3, "零竞态弹幕抵达！")
        }
        val push1400 = HuyaTarsCodec.buildBytes { p ->
            p.writeInt(0, 0)
            p.writeLong(1, 1400L)
            p.writeBytes(2, messageNotice)
        }
        val chatFrame = HuyaTarsCodec.buildBytes { cmd ->
            cmd.writeInt(0, HuyaDanmakuClient.CMD_S2C_MSG_PUSH)
            cmd.writeBytes(1, push1400)
        }.toByteString()

        val syncRaceHttpClient = object : OkHttpClient() {
            override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                val attempt = wsAttempts.incrementAndGet()
                val fakeWs = object : WebSocket {
                    override fun request(): Request = request
                    override fun queueSize(): Long = 0L
                    override fun send(text: String): Boolean = true
                    override fun send(bytes: ByteString): Boolean {
                        sentBinaryFrames.add(bytes)
                        return true
                    }
                    override fun close(code: Int, reason: String?): Boolean {
                        if (reason == "Stale socket") {
                            staleCloseReasons.add(reason)
                        }
                        return true
                    }
                    override fun cancel() {}
                }

                if (attempt == 1) {
                    // Fire onFailure SYNCHRONOUSLY before newWebSocket returns!
                    // Old buggy code saw webSocket !== activeWebSocket and silently dropped reconnect.
                    listener.onFailure(
                        fakeWs,
                        UnknownHostException("Unable to resolve host cdnws.api.huya.com: EAI_NODATA"),
                        null
                    )
                } else {
                    // Fire onOpen + onMessage SYNCHRONOUSLY before newWebSocket returns!
                    // Old buggy code saw webSocket !== activeWebSocket and closed socket as "Stale socket".
                    val fakeResponse = Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(101)
                        .message("Switching Protocols")
                        .body(ByteArray(0).toResponseBody(null))
                        .build()
                    listener.onOpen(fakeWs, fakeResponse)
                    listener.onMessage(fakeWs, chatFrame)
                    if (attempt == 3) {
                        listener.onFailure(fakeWs, java.io.IOException("Connection lost"), null)
                    }
                }
                return fakeWs
            }
        }

        val room = LiveRoom(
            platform = Platform.HUYA,
            roomId = "60066",
            realRoomId = "60066",
            title = "Race Test",
            streamerName = "Tester",
            viewerCount = 88_888L,
            extraData = mapOf(
                "lChannelId" to "1346609715",
                "lSubChannelId" to "1346609715",
                "lYyid" to "1486578378"
            )
        )

        val client = HuyaDanmakuClient(
            room = room,
            httpClient = syncRaceHttpClient,
            heartbeatIntervalMs = 60_000L,
            baseReconnectDelayMs = 20L
        )
        assertFalse("Scope must not be allocated before connect()", client.isScopeActiveForTest)

        val events = Collections.synchronizedList(ArrayList<DanmakuEvent>())
        val firstSessionMessageReady = CompletableDeferred<Unit>()
        val secondSessionConnected = CompletableDeferred<Unit>()
        val recoveredAfterFailure = CompletableDeferred<Unit>()
        val phase = AtomicInteger(1)

        val collectJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            client.events.collect { ev ->
                events.add(ev)
                if (phase.get() == 1 && ev is DanmakuEvent.Message) {
                    firstSessionMessageReady.complete(Unit)
                } else if (phase.get() == 2 && ev is DanmakuEvent.Connected) {
                    if (!secondSessionConnected.complete(Unit)) recoveredAfterFailure.complete(Unit)
                }
            }
        }

        client.connect()
        assertTrue("Scope must be active after connect()", client.isScopeActiveForTest)

        withTimeout(3_000L) {
            firstSessionMessageReady.await()
        }

        assertEquals("Synchronous onOpen must NEVER close healthy socket as Stale socket", emptyList<String>(), staleCloseReasons)
        assertEquals("Attempt 1 synchronous failure must schedule Attempt 2 reconnect", 2, wsAttempts.get())
        assertTrue(events.any { it is DanmakuEvent.Error })
        assertTrue(events.any { it is DanmakuEvent.Connected })
        assertTrue(events.any { it is DanmakuEvent.Popularity && it.count == 88_888L })
        assertEquals(2, sentBinaryFrames.size) // UserInfo register + GroupTopic register

        // Verify disconnect() cancels CoroutineScope completely (zero SupervisorJob leak)
        client.disconnect()
        assertFalse("Scope must be cancelled and cleared on disconnect()", client.isScopeActiveForTest)

        // Verify connect() -> disconnect() -> connect() cleanly restarts
        phase.set(2)
        client.connect()
        assertTrue("Scope must be recreated on second connect()", client.isScopeActiveForTest)
        withTimeout(3_000L) {
            secondSessionConnected.await()
            recoveredAfterFailure.await()
        }
        assertEquals(4, wsAttempts.get())
        assertEquals(
            listOf(
                DanmakuEvent.Connected, DanmakuEvent.Disconnected,
                DanmakuEvent.Connected, DanmakuEvent.Disconnected, DanmakuEvent.Connected
            ),
            synchronized(events) { events.filter { it is DanmakuEvent.Connected || it is DanmakuEvent.Disconnected } }
        )

        client.disconnect()
        assertFalse("Scope must be cancelled after second disconnect()", client.isScopeActiveForTest)
        collectJob.cancel()
    }

    @Test
    fun buildAntiCode_replacesDynamicFmPlaceholdersInArbitraryOrderAndFallsBackOnLegacyPrefix() {
        val presenterUid = 1_346_609_715L
        val convertUid = HuyaAntiCodeSigner.rotl32By8(presenterUid)
        val streamName = "s90001"
        val fixedNowMs = 1_797_238_000_000L
        val seqId = presenterUid + fixedNowMs
        val secretHash = NetworkClientFactory.md5Hex("$seqId|huya_pc_exe|0")
        val wsTime = "6b1fae50"

        // Reordered template: $2 (secretHash), $1 (streamName), $3 (wsTime), $0 (calcUid)
        val reorderedFmPlain = "Salt2026_\$2|\$1|\$3|\$0"
        val reorderedFmB64 = java.util.Base64.getEncoder().encodeToString(reorderedFmPlain.toByteArray(Charsets.UTF_8))
        val reorderedToken = "wsSecret=old&wsTime=$wsTime&fm=$reorderedFmB64&ctype=huya_pc_exe&fs=gctex"

        val signedReordered = HuyaAntiCodeSigner.buildAntiCode(
            streamName = streamName,
            presenterUid = presenterUid,
            rawToken = reorderedToken,
            nowMs = fixedNowMs,
            extendShortWsTime = false
        )
        val expectedReorderedSecret = NetworkClientFactory.md5Hex(
            "Salt2026_${secretHash}|${streamName}|${wsTime}|${convertUid}"
        )
        assertEquals(expectedReorderedSecret, HuyaAntiCodeSigner.parseQueryParams(signedReordered)["wsSecret"])

        // Legacy fm without $0..$3 placeholders uses substringBefore('_') fallback
        val legacyFmB64 = java.util.Base64.getEncoder().encodeToString("LegacyPrefix_static".toByteArray(Charsets.UTF_8))
        val legacyToken = "wsSecret=old&wsTime=$wsTime&fm=$legacyFmB64&ctype=huya_pc_exe&fs=gctex"
        val signedLegacy = HuyaAntiCodeSigner.buildAntiCode(
            streamName = streamName,
            presenterUid = presenterUid,
            rawToken = legacyToken,
            nowMs = fixedNowMs,
            extendShortWsTime = false
        )
        val expectedLegacySecret = NetworkClientFactory.md5Hex(
            "LegacyPrefix_${convertUid}_${streamName}_${secretHash}_${wsTime}"
        )
        assertEquals(expectedLegacySecret, HuyaAntiCodeSigner.parseQueryParams(signedLegacy)["wsSecret"])
    }

    @Test
    fun extractor_retriesAnonymousWupOnExpiredCookieAndPrefetchesMatchingUnstrippedImgplusToken() = runBlocking {
        val fakeClockMs = 1_797_248_000_000L
        val rawExpiredCookie = "yyuid=77889900; udb_uid=77889900; udb_biztoken=expired_tok; udb_n=expiredUser"
        val storedCookies = MutableStateFlow(
            mapOf(Platform.HUYA to rawExpiredCookie)
        )
        val reportedAnomalies = Collections.synchronizedList(ArrayList<Pair<String, String>>())
        val fakeAuthStore = object : PlatformAuthStore {
            override val cookiesFlow: StateFlow<Map<Platform, String>> = storedCookies
            override fun getCookie(platform: Platform): String = storedCookies.value[platform].orEmpty()
            override suspend fun setCookie(platform: Platform, cookie: String) {
                storedCookies.value = storedCookies.value + (platform to cookie)
            }
            override suspend fun clearCookie(platform: Platform) {
                storedCookies.value = storedCookies.value - platform
            }
            override fun notifyAuthAnomaly(platform: Platform, failedCookie: String, reason: String) {
                if (platform == Platform.HUYA) {
                    reportedAnomalies.add(failedCookie to reason)
                }
            }
        }

        val wupRequestedStreams = Collections.synchronizedList(ArrayList<String>())
        val profileJson = """
            {
              "status": 200,
              "data": {
                "liveStatus": "ON",
                "realLiveStatus": "ON",
                "chTopId": 99999999,
                "subChId": 99999999,
                "profileInfo": {"uid": 1867489698, "yyid": 2120076550, "nick": "测试主播", "profileRoom": 90001},
                "liveData": {
                  "profileRoom": 90001,
                  "uid": 1867489698,
                  "bitRate": 20000,
                  "introduction": "匿名WUP回退与-imgplus专属签名测试",
                  "bitRateInfo": "[{\"sDisplayName\":\"蓝光20M\",\"iBitRate\":0,\"iCodecType\":0},{\"sDisplayName\":\"蓝光4M\",\"iBitRate\":4000,\"iCodecType\":0}]"
                },
                "stream": {
                  "baseSteamInfoList": [
                    {"sCdnType": "TX", "iWebPriorityRate": 90, "sFlvUrl": "http://tx.flv.huya.com/src", "sStreamName": "s90001-imgplus", "lChannelId": 99999999, "sFlvAntiCode": "wsTime=1&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D&fs=bgct"}
                  ]
                }
              }
            }
        """.trimIndent()

        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                when (req.url.host) {
                    "mp.huya.com" -> {
                        assertEquals("no-cache", req.header("Cache-Control"))
                        assertNotNull("profileRoom must carry cache-buster _", req.url.queryParameter("_"))
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(profileJson.toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                    "wup.huya.com", "snmhuya.yst.aisee.tv" -> {
                        val buf = okio.Buffer()
                        req.body?.writeTo(buf)
                        val tup = HuyaTarsCodec.decodeTupPacket(buf.readByteArray())
                        val tReq = tup.attributes["tReq"]!!
                        val (streamName, reqUid) = HuyaTarsCodec.Reader(tReq).readStruct(0) { r ->
                            val sName = r.readString(1)
                            val uId = r.readStruct(3) { idStruct -> idStruct.readLong(0) } ?: 0L
                            sName to uId
                        }!!

                        // Simulate expired cookie rejection when authenticated (reqUid != 0 || Cookie present)
                        if (reqUid != 0L || !req.header("Cookie").isNullOrBlank()) {
                            return@addInterceptor Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(403)
                                .message("Expired Session")
                                .body(ByteArray(0).toResponseBody("application/octet-stream".toMediaType()))
                                .build()
                        }

                        wupRequestedStreams.add(streamName)
                        val perStreamSalt = if (streamName.endsWith("-imgplus")) "ImgPlusSalt" else "StrippedSalt"
                        val fmB64 = java.util.Base64.getEncoder()
                            .encodeToString("${perStreamSalt}_\$0_\$1_\$2_\$3".toByteArray(Charsets.UTF_8))
                        val wupToken = "wsSecret=w&wsTime=6b1fae50&fm=$fmB64&ctype=huya_pc_exe&fs=gctex"
                        val tRsp = HuyaTarsCodec.buildStructPayload(0) { w ->
                            w.writeString(0, wupToken)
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
                    else -> error("Unexpected host: ${req.url.host}")
                }
            }
            .build()

        val extractor = HuyaExtractor(
            authStore = fakeAuthStore,
            httpClient = mockClient,
            clockMs = { fakeClockMs }
        )
        val stream = extractor.resolvePlayableStream("90001").getOrThrow()

        // Both stripped primary ("s90001") and unstripped secondary ("s90001-imgplus") recovered via anonymous WUP!
        assertEquals(setOf("s90001", "s90001-imgplus"), wupRequestedStreams.toSet())
        val flvCands = stream.candidateUrls.filter { it.format == StreamFormat.FLV }
        assertEquals(2, flvCands.size)
        assertTrue(flvCands[0].url.contains("/s90001.flv?"))
        assertTrue(flvCands[0].url.contains("ctype=huya_pc_exe"))
        assertTrue(flvCands[1].url.contains("/s90001-imgplus.flv?"))
        assertTrue(flvCands[1].url.contains("ctype=huya_pc_exe"))

        // Verify each FLV candidate carries its own streamName-matched fm token!
        val primaryFm = HuyaAntiCodeSigner.decodeFmBase64(
            HuyaAntiCodeSigner.parseQueryParams(flvCands[0].url.substringAfter('?'))["fm"]!!
        )
        val fallbackFm = HuyaAntiCodeSigner.decodeFmBase64(
            HuyaAntiCodeSigner.parseQueryParams(flvCands[1].url.substringAfter('?'))["fm"]!!
        )
        assertTrue(primaryFm.startsWith("StrippedSalt_"))
        assertTrue(fallbackFm.startsWith("ImgPlusSalt_"))
        assertEquals(listOf(rawExpiredCookie to "huya_wup_auth_fallback"), reportedAnomalies)
    }

    @Test
    fun extractor_deduplicatesAliasCdnsRanksBdAboveWsAvoidsFakeQualitiesSupportsReplayHlsAndMomentAndSearchV1() =
        runBlocking {
            // 1) Alias CDN dedup (AL/AL13, TX/TX15 sharing host+streamName) + BD (8) > WS (9) + empty bitRateInfo -> only 原画
            val aliasJson = """
                {
                  "status": 200,
                  "data": {
                    "liveStatus": "ON",
                    "realLiveStatus": "ON",
                    "profileInfo": {"uid": 1867489698, "nick": "CDN去重测试", "profileRoom": 70001},
                    "liveData": {"profileRoom": 70001, "introduction": "去重"},
                    "stream": {
                      "baseSteamInfoList": [
                        {"sCdnType": "WS", "sFlvUrl": "http://ws.flv.huya.com/src", "sStreamName": "s70001", "sFlvAntiCode": "wsTime=1&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D"},
                        {"sCdnType": "BD", "sFlvUrl": "http://bd.flv.huya.com/src", "sStreamName": "s70001", "sFlvAntiCode": "wsTime=1&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D"},
                        {"sCdnType": "AL13", "sFlvUrl": "https://al.flv.huya.com/src/", "sStreamName": "s70001", "sFlvAntiCode": "wsTime=1&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D"},
                        {"sCdnType": "AL", "sFlvUrl": "http://al.flv.huya.com/src", "sStreamName": "s70001", "sFlvAntiCode": "wsTime=1&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D"},
                        {"sCdnType": "TX15", "sFlvUrl": "http://tx.flv.huya.com/src/", "sStreamName": "s70001", "sFlvAntiCode": "wsTime=1&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D"},
                        {"sCdnType": "TX", "sFlvUrl": "http://tx.flv.huya.com/src", "sStreamName": "s70001", "sFlvAntiCode": "wsTime=1&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D"}
                      ]
                    }
                  }
                }
            """.trimIndent()

            val aliasSnap = HuyaExtractor.parseProfileRoomJson("70001", aliasJson)
            assertEquals(listOf("TX", "AL", "BD", "WS"), aliasSnap.candidates.map { it.cdnType })
            assertEquals("Empty multi-stream info must NOT invent fake 4000/2000 tiers", 1, aliasSnap.qualities.size)
            assertEquals("原画", aliasSnap.qualities.single().name)

            // 2) REPLAY HLS VOD playback via liveData.hlsUrl AND liveapi.huya.com/moment/getMomentContent?videoId=<vid>
            val replayProfileJson = """
                {
                  "status": 200,
                  "data": {
                    "liveStatus": "REPLAY",
                    "realLiveStatus": "OFF",
                    "profileInfo": {"uid": 1867489698, "nick": "赛事回放", "profileRoom": 660000},
                    "liveData": {
                      "profileRoom": 660000,
                      "introduction": "LPL总决赛回放",
                      "hlsUrl": "http://replay.hls.huya.com/vod/660000_master.m3u8"
                    },
                    "stream": {"baseSteamInfoList": []}
                  }
                }
            """.trimIndent()

            val momentJson = """
                {
                  "status": 200,
                  "data": {
                    "moment": {
                      "videoInfo": {
                        "definitions": [
                          {"defName": "超清", "definition": "720P", "bitrate": 2000, "m3u8": "http://vod.huya.com/554433_720.m3u8"},
                          {"defName": "原画1080P", "definition": "1080P", "bitrate": 6000, "m3u8": "http://vod.huya.com/554433_1080.m3u8"}
                        ]
                      }
                    }
                  }
                }
            """.trimIndent()

            var observedSearchVersion: String? = null
            val docs30 = (1..30).joinToString(",") { i ->
                """{"room_id": ${80000 + i}, "game_nick": "主播$i", "game_introduction": "房间$i", "game_total_count": 1000}"""
            }
            val searchCumulativeJson = """{"response": {"1": {"docs": []}, "3": {"docs": [$docs30]}}}"""

            val mockClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val body = when (req.url.host) {
                        "mp.huya.com" -> replayProfileJson
                        "liveapi.huya.com" -> {
                            assertEquals("554433", req.url.queryParameter("videoId"))
                            momentJson
                        }
                        "search.cdn.huya.com" -> {
                            observedSearchVersion = req.url.queryParameter("v")
                            searchCumulativeJson
                        }
                        else -> error("Unexpected host: ${req.url.host}")
                    }
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(body.toResponseBody("application/json".toMediaType()))
                        .build()
                }
                .build()

            val extractor = HuyaExtractor(httpClient = mockClient)

            // Direct REPLAY room without vid -> resolves liveData.hlsUrl upgraded to HTTPS
            val directReplay = extractor.resolvePlayableStream("660000").getOrThrow()
            assertEquals(StreamFormat.HLS, directReplay.format)
            assertEquals("https://replay.hls.huya.com/vod/660000_master.m3u8", directReplay.url)

            // REPLAY room with ?vid=554433 -> resolves moment definitions sorted by bitrate DESC
            val momentReplay = extractor.resolvePlayableStream("https://www.huya.com/660000?vid=554433").getOrThrow()
            assertEquals(StreamFormat.HLS, momentReplay.format)
            assertEquals("https://vod.huya.com/554433_1080.m3u8", momentReplay.url)
            assertEquals(listOf("原画1080P", "超清"), momentReplay.qualities.map { it.name })
            assertNull(extractor.resolveQualityIdForRank("660000", 2, isTv = true))
            val balanced = rankedVideoQuality(momentReplay.qualities, 2, isTv = true)
            val tvReplay = extractor.resolvePlayableStream("https://www.huya.com/660000?vid=554433", balanced?.id).getOrThrow()
            assertEquals("https://vod.huya.com/554433_720.m3u8", tvReplay.url)

            // Search v=1 + page 2 strips cumulative prefix (start=20 -> drops first 20 items, returns 80021..80030)
            val page2Results = extractor.searchRooms("英雄联盟", page = 2).getOrThrow()
            assertEquals("1", observedSearchVersion)
            assertEquals(10, page2Results.size)
            assertEquals("80021", page2Results.first().roomId)
            assertEquals("80030", page2Results.last().roomId)

            // Unpaged search response with <= start items returns emptyList() instead of repeating page 1
            val page3Exhausted = HuyaExtractor.parseSearchResponseJson(searchCumulativeJson, start = 40, rows = 20)
            assertTrue("Unpaged search response past total items must return emptyList", page3Exhausted.isEmpty())

            // Server-paged search response (start=20) returns all page-2 items without double-slicing
            val serverPagedJson = """{"response": {"1": {"start": 20, "docs": []}, "3": {"start": 20, "docs": [{"room_id": 90021, "game_nick": "分页主播", "game_introduction": "第二页"}]}}}"""
            val serverPagedResults = HuyaExtractor.parseSearchResponseJson(serverPagedJson, start = 20, rows = 20)
            assertEquals(1, serverPagedResults.size)
            assertEquals("90021", serverPagedResults.single().roomId)

            extractor.clearMemoryCaches()
        }

    @Test
    fun extractor_isolatesHungPerCdnWupSocketAndFallsBackToWebAntiCodeWithoutBlockingFastCdns() = runBlocking {
        assertEquals(4_500L, HuyaExtractor.WUP_PER_CDN_TIMEOUT_MS)

        val baseClient = OkHttpClient()
        val derived1 = HuyaAntiCodeSigner.wupClientFor(baseClient)
        val derived2 = HuyaAntiCodeSigner.wupClientFor(baseClient)
        assertTrue("Derived WUP OkHttpClient must be cached by reference equality", derived1 === derived2)
        assertEquals(3_000, derived1.connectTimeoutMillis)
        assertEquals(3_500, derived1.readTimeoutMillis)
        assertEquals(3_000, derived1.writeTimeoutMillis)
        assertEquals(4_000, derived1.callTimeoutMillis)

        val hungCallObservedCanceled = CompletableDeferred<Boolean>()
        val backupHostHits = AtomicInteger(0)

        val profileRoomJson = """
            {
              "status": 200,
              "data": {
                "liveStatus": "ON",
                "realLiveStatus": "ON",
                "chTopId": 77777777,
                "subChId": 77777777,
                "profileInfo": {"uid": 1867489698, "yyid": 2120076550, "nick": "超时隔离测试", "profileRoom": 998},
                "liveData": {
                  "profileRoom": 998,
                  "uid": 1867489698,
                  "bitRate": 8000,
                  "introduction": "单CDN WUP挂死隔离",
                  "bitRateInfo": "[{\"sDisplayName\":\"原画\",\"iBitRate\":0,\"iCodecType\":0}]"
                },
                "stream": {
                  "baseSteamInfoList": [
                    {"sCdnType": "TX", "iWebPriorityRate": 90, "sFlvUrl": "http://tx.flv.huya.com/src", "sStreamName": "s998", "lChannelId": 77777777, "sFlvAntiCode": "wsTime=1&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D&ctype=tars_mp&t=102&fs=bgct"},
                    {"sCdnType": "AL", "iWebPriorityRate": 80, "sFlvUrl": "http://al.flv.huya.com/src", "sStreamName": "s998", "lChannelId": 77777777, "sFlvAntiCode": "wsTime=1&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D&ctype=tars_mp&t=102&fs=bgct"},
                    {"sCdnType": "HS", "iWebPriorityRate": 70, "sFlvUrl": "http://hs.flv.huya.com/src", "sStreamName": "s998", "lChannelId": 77777777, "sFlvAntiCode": "wsTime=1&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D&ctype=tars_mp&t=102&fs=bgct"},
                    {"sCdnType": "HW", "iWebPriorityRate": 60, "sFlvUrl": "http://hw.flv.huya.com/src", "sStreamName": "s998", "lChannelId": 77777777, "sFlvAntiCode": "wsTime=1&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D&ctype=tars_mp&t=102&fs=bgct"}
                  ]
                }
              }
            }
        """.trimIndent()

        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                when (req.url.host) {
                    "mp.huya.com" -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(profileRoomJson.toResponseBody("application/json".toMediaType()))
                        .build()
                    "snmhuya.yst.aisee.tv" -> {
                        backupHostHits.incrementAndGet()
                        throw java.io.IOException("Backup WUP should NOT be hit on per-CDN timeout cancellation")
                    }
                    "wup.huya.com" -> {
                        val buf = okio.Buffer()
                        req.body?.writeTo(buf)
                        val tup = HuyaTarsCodec.decodeTupPacket(buf.readByteArray())
                        val tReq = tup.attributes["tReq"]!!
                        val flvUrl = HuyaTarsCodec.Reader(tReq).readStruct(0) { r -> r.readString(0) }!!
                        if (flvUrl.contains("hw.flv.huya.com")) {
                            // Simulate 71s hung WUP socket on HW CDN until call is cancelled by per-CDN timeout
                            val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                            while (!chain.call().isCanceled() && System.nanoTime() < deadlineNs) {
                                Thread.sleep(15L)
                            }
                            hungCallObservedCanceled.complete(chain.call().isCanceled())
                            throw java.io.IOException("Canceled")
                        }
                        val wupToken =
                            "wsSecret=w&wsTime=6b1fae50&fm=RFdxOEJjSjNoNkRKdDZUWV8kMF8kMV8kMl8kMw%3D%3D&ctype=huya_pc_exe&fs=gctex"
                        val tRsp = HuyaTarsCodec.buildStructPayload(0) { w ->
                            w.writeString(0, wupToken)
                            w.writeInt(1, 7200)
                        }
                        val tupBytes = HuyaTarsCodec.encodeTup3Request(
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
                            .body(tupBytes.toResponseBody("application/octet-stream".toMediaType()))
                            .build()
                    }
                    else -> throw AssertionError("Unexpected host: ${req.url.host}")
                }
            }
            .build()

        val extractor = HuyaExtractor(
            httpClient = mockClient,
            clockMs = { 1_797_248_000_000L },
            wupPerCdnTimeoutMs = 200L
        )
        val startedNs = System.nanoTime()
        val stream = extractor.resolvePlayableStream("998").getOrThrow()
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)

        assertTrue("resolvePlayableStream must not block on hung CDN (took ${elapsedMs}ms)", elapsedMs < 2_000L)
        assertTrue(
            "Timed-out WUP OkHttp call must be actively cancelled",
            withTimeout(1_000L) { hungCallObservedCanceled.await() }
        )
        assertEquals("Timed-out WUP call must never fall through to backup WUP host", 0, backupHostHits.get())

        val flvCandidatesByLine = stream.candidateUrls
            .filter { it.format == StreamFormat.FLV }
            .associateBy { it.line.id }
        assertEquals(setOf("TX", "AL", "HS", "HW"), flvCandidatesByLine.keys)
        for (fastCdn in listOf("TX", "AL", "HS")) {
            val cand = flvCandidatesByLine.getValue(fastCdn)
            assertTrue("$fastCdn should use WUP gctex token", cand.url.contains("fs=gctex"))
            assertEquals(HuyaAntiCodeSigner.wupPlaybackHeaders, cand.headers)
        }
        val hwCand = flvCandidatesByLine.getValue("HW")
        assertTrue("Timed-out HW CDN should fall back to web anti-code (fs=bgct)", hwCand.url.contains("fs=bgct"))
        assertEquals(HuyaAntiCodeSigner.mobileFallbackPlaybackHeaders, hwCand.headers)
    }

    @Test
    fun fetchWupFlvToken_coroutineCancellationAbortsActiveCallAndNeverHitsBackupEndpoint() = runBlocking {
        val primaryEntered = CompletableDeferred<Unit>()
        val primaryCallCanceled = CompletableDeferred<Boolean>()
        val backupHits = AtomicInteger(0)
        val primaryHits = AtomicInteger(0)

        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                when (req.url.host) {
                    "wup.huya.com" -> {
                        primaryHits.incrementAndGet()
                        primaryEntered.complete(Unit)
                        val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                        while (!chain.call().isCanceled() && System.nanoTime() < deadlineNs) {
                            Thread.sleep(15L)
                        }
                        primaryCallCanceled.complete(chain.call().isCanceled())
                        throw java.io.IOException("Canceled")
                    }
                    "snmhuya.yst.aisee.tv" -> {
                        backupHits.incrementAndGet()
                        throw java.io.IOException("Backup endpoint must NOT be called after room close")
                    }
                    else -> throw AssertionError("Unexpected host: ${req.url.host}")
                }
            }
            .build()

        val job = launch(Dispatchers.IO) {
            HuyaAntiCodeSigner.fetchWupFlvToken(
                httpClient = mockClient,
                flvUrl = "http://tx.flv.huya.com/src",
                streamName = "s998",
                loginUid = 123456L,
                cookie = "yyuid=123456; udb_uid=123456; udb_biztoken=tok"
            )
        }

        withTimeout(1_500L) { primaryEntered.await() }
        job.cancel()
        job.join()

        assertTrue(
            "Cancelling room scope must cancel underlying OkHttp Call immediately",
            withTimeout(1_000L) { primaryCallCanceled.await() }
        )
        assertEquals(1, primaryHits.get())
        assertEquals("Zombie fallback POST to snmhuya.yst.aisee.tv must never fire", 0, backupHits.get())
    }

    @Test
    fun extractor_resolvePlayableStreamThrowsRoomUnavailableOfflineWhenConfirmedOffline() = runBlocking {
        val offlineProfileJson = """
            {
              "status": 200,
              "data": {
                "liveStatus": "OFF",
                "realLiveStatus": "OFF",
                "profileInfo": {"uid": 1867489698, "nick": "已下播主播", "profileRoom": 777001},
                "liveData": {"profileRoom": 777001, "introduction": "休息中"},
                "stream": {"baseSteamInfoList": []}
              }
            }
        """.trimIndent()
        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(offlineProfileJson.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val extractor = HuyaExtractor(httpClient = mockClient)
        val result = extractor.resolvePlayableStream("777001")
        assertTrue(result.isFailure)
        val ex = result.exceptionOrNull() as? RoomUnavailableException
        assertNotNull("Expected RoomUnavailableException on confirmed offline room", ex)
        assertEquals(LiveStatus.OFFLINE, ex!!.status)
    }

    @Test
    fun extractor_resolvePlayableStreamThrowsLiveStreamEmptyWhenOnWithoutCandidates() = runBlocking {
        val liveEmptyProfileJson = """
            {
              "status": 200,
              "data": {
                "liveStatus": "ON",
                "realLiveStatus": "ON",
                "profileInfo": {"uid": 1867489698, "nick": "开播但无流主播", "profileRoom": 777002},
                "liveData": {"profileRoom": 777002, "introduction": "准备推流中"},
                "stream": {"baseSteamInfoList": []}
              }
            }
        """.trimIndent()
        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(liveEmptyProfileJson.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val extractor = HuyaExtractor(httpClient = mockClient)
        val result = extractor.resolvePlayableStream("777002")
        assertTrue(result.isFailure)
        val err = result.exceptionOrNull()
        assertFalse("Live ON room with empty candidates must NOT be RoomUnavailableException", err is RoomUnavailableException)
        assertTrue("Expected LiveStreamEmptyException, got $err", err is LiveStreamEmptyException)
        assertEquals("当前直播暂无可播放地址", err?.message)
    }

    @Test
    fun extractor_resolveReplayWithoutHlsThrowsRoomUnavailableReplayWithCleanMessage() = runBlocking {
        val replayEmptyProfileJson = """
            {
              "status": 200,
              "data": {
                "liveStatus": "REPLAY",
                "realLiveStatus": "OFF",
                "profileInfo": {"uid": 1867489698, "nick": "无源轮播", "profileRoom": 777003},
                "liveData": {"profileRoom": 777003, "introduction": "暂无轮播源"},
                "stream": {"baseSteamInfoList": []}
              }
            }
        """.trimIndent()
        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(replayEmptyProfileJson.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val extractor = HuyaExtractor(httpClient = mockClient)
        val result = extractor.resolvePlayableStream("777003")
        assertTrue(result.isFailure)
        val ex = result.exceptionOrNull() as? RoomUnavailableException
        assertNotNull("Expected RoomUnavailableException on empty replay room", ex)
        assertEquals(LiveStatus.REPLAY, ex!!.status)
        assertEquals("当前轮播暂无可播放地址", ex.message)
    }

    @Test
    fun getCategoryRooms_preservesValidEmptyPrimaryPageWhenFallbackEndpointFails() = runBlocking {
        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                if (req.url.host == "www.huya.com") {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("""{"status": 200, "data": {"datas": []}}""".toResponseBody("application/json".toMediaType()))
                        .build()
                } else {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(503)
                        .message("Service Unavailable")
                        .body("""{"status": 503}""".toResponseBody("application/json".toMediaType()))
                        .build()
                }
            }
            .build()

        val extractor = HuyaExtractor(httpClient = mockClient)
        val rooms = extractor.getCategoryRooms(LiveCategory(Platform.HUYA, "1", "1", "英雄联盟"), 1).getOrThrow()
        assertTrue("Valid empty primary category page must not be overwritten by failing fallback", rooms.isEmpty())
    }
}
