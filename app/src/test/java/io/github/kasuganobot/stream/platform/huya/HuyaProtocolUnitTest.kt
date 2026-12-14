package io.github.kasuganobot.stream.platform.huya

import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.DanmakuType
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.StreamFormat
import io.github.kasuganobot.stream.core.model.StreamQuality
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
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
        val phase = AtomicInteger(1)

        val collectJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            client.events.collect { ev ->
                events.add(ev)
                if (phase.get() == 1 && ev is DanmakuEvent.Message) {
                    firstSessionMessageReady.complete(Unit)
                } else if (phase.get() == 2 && ev is DanmakuEvent.Connected) {
                    secondSessionConnected.complete(Unit)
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
        }
        assertEquals(3, wsAttempts.get())

        client.disconnect()
        assertFalse("Scope must be cancelled after second disconnect()", client.isScopeActiveForTest)
        collectJob.cancel()
    }
}
