package io.github.kasuganobot.stream.platform.douyin

import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.DanmakuType
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.StreamFormat
import io.github.kasuganobot.stream.core.platform.PlatformAuthStore
import io.github.kasuganobot.stream.core.platform.QrPollStatus
import io.github.kasuganobot.stream.core.platform.RoomUnavailableException
import io.github.kasuganobot.stream.core.proto.ProtoWireWriter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream

class DouyinUnitTest {

    private class FakeAuthStore(initialCookie: String = "") : PlatformAuthStore {
        private val state = MutableStateFlow(
            if (initialCookie.isNotEmpty()) mapOf(Platform.DOUYIN to initialCookie) else emptyMap()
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
        0x00, 0x00, 0x00, 0x40, 0x00, 0x00, 0x00, 0x40,
        0x08, 0x02, 0x00, 0x00, 0x00, 0x25, 0x0B, 0xE6.toByte(), 0x89.toByte()
    )

    // =========================================================================
    // 1. SM3 (GB/T 32905-2016) Standard Test Vectors & Cryptographic Signers
    // =========================================================================

    @Test
    fun `sm3 matches official GB_T 32905-2016 standard test vectors`() {
        // Vector 1: "abc" (3 bytes, 1 block)
        assertEquals(
            "66c7f0f462eeedd9d1f2d46bdc10e4e24167c4875cf2f7a2297da02b8f4ba8e0",
            DouyinCrypto.sm3Hex("abc".toByteArray(Charsets.UTF_8))
        )

        // Vector 2: "abcd" * 16 (64 bytes, 2 blocks)
        val msg64 = "abcd".repeat(16).toByteArray(Charsets.UTF_8)
        assertEquals(64, msg64.size)
        assertEquals(
            "debe9ff92275b8a138604889c18e5a4d6fdb70e5387e5765293dcba39c0c5732",
            DouyinCrypto.sm3Hex(msg64)
        )

        // Empty input vector
        assertEquals(
            "1ab21d8355cfa17f8e61194831e81a8f22bec8c728fefb747ed035eb5082aa2b",
            DouyinCrypto.sm3Hex(ByteArray(0))
        )
    }

    @Test
    fun `ABogusV2 signs both LIVE_DEFAULT and WWW_SEARCH profiles with valid BDMS structure`() {
        val s4Alphabet = "Dkdpgh2ZmsQB80/MfvV36XI1R45-WUAlEixNLwoqYTOPuzKFjJnry79HbGcaStCe"
        val query = "aid=6383&app_name=douyin_web&live_id=1&web_rid=954422906607"

        val liveToken = DouyinCrypto.signAbogusV2(
            encodedQuery = query,
            profile = DouyinCrypto.AbogusHostProfile.LIVE_DEFAULT,
            nowMs = 1_797_300_000_000L
        )
        val searchToken = DouyinCrypto.signAbogusV2(
            encodedQuery = "aid=6383&keyword=%E8%8B%B1%E9%9B%84%E8%81%94%E7%9B%9F",
            profile = DouyinCrypto.AbogusHostProfile.WWW_SEARCH,
            nowMs = 1_797_300_000_000L
        )

        for (tok in listOf(liveToken, searchToken)) {
            assertEquals("ABogusV2 must be multiple of 4 Base64 chars", 0, tok.length % 4)
            assertTrue("Unexpected ABogusV2 length: ${tok.length}", tok.length in 160..220)
            for (ch in tok.trimEnd('=')) {
                assertTrue("Invalid char '$ch' not in s4 alphabet", s4Alphabet.indexOf(ch) >= 0)
            }
        }

        // Verify BDMS RC4 is a symmetric involution (encrypting twice with same key restores plaintext)
        val samplePlain = "bdms-rc4-roundtrip-check".toByteArray(Charsets.UTF_8)
        val key = byteArrayOf(0, 1, 14)
        val enc = DouyinCrypto.bdmsRc4(key, samplePlain)
        assertFalse(samplePlain.contentEquals(enc))
        assertArrayEquals(samplePlain, DouyinCrypto.bdmsRc4(key, enc))
    }

    @Test
    fun `generateWsSignature produces valid 16-char frontier signature with verifiable double-MD5 & XOR checksum`() {
        val wsAlphabet = "Dkdpgh4ZKsQB80/Mfvw36XI1R25+WUAlEi7NLboqYTOPuzmFjJnryx9HVGcaStCe"
        val roomId = "7719369248673729280"
        val userId = "7351234567890123456"
        val sig = DouyinCrypto.generateWsSignature(roomId, userId)

        assertEquals(16, sig.length)
        assertTrue(sig.all { wsAlphabet.indexOf(it) >= 0 })

        // Decode 16 custom-Base64 chars back into 12 bytes and verify RC4 + double-MD5 + XOR checksum!
        val raw12 = ByteArray(12)
        var outPos = 0
        for (grp in 0 until 4) {
            val c0 = wsAlphabet.indexOf(sig[grp * 4])
            val c1 = wsAlphabet.indexOf(sig[grp * 4 + 1])
            val c2 = wsAlphabet.indexOf(sig[grp * 4 + 2])
            val c3 = wsAlphabet.indexOf(sig[grp * 4 + 3])
            val block = (c0 shl 18) or (c1 shl 12) or (c2 shl 6) or c3
            raw12[outPos++] = ((block ushr 16) and 0xFF).toByte()
            raw12[outPos++] = ((block ushr 8) and 0xFF).toByte()
            raw12[outPos++] = (block and 0xFF).toByte()
        }

        assertEquals(0x40, raw12[0].toInt() and 0xE0)
        val rand2Key = byteArrayOf(raw12[1])
        val decrypted10 = DouyinCrypto.stdRc4(raw12.copyOfRange(2, 12), rand2Key)

        // Verify XOR checksum byte 9 == XOR(bytes 0..8)
        var xor = 0
        for (i in 0 until 9) xor = xor xor (decrypted10[i].toInt() and 0xFF)
        assertEquals(xor, decrypted10[9].toInt() and 0xFF)

        // Verify bytes 6..7 match last 2 bytes of MD5(MD5_raw16(tpl))
        val tpl = "live_id=1,aid=6383,version_code=180800,webcast_sdk_version=1.0.15," +
            "room_id=$roomId,sub_room_id=,sub_channel_id=,did_rule=3," +
            "user_unique_id=$userId,device_platform=web,device_type=,ac=,identity=audience"
        val md5Second = MessageDigest.getInstance("MD5").digest(
            MessageDigest.getInstance("MD5").digest(tpl.toByteArray(Charsets.UTF_8))
        )
        assertEquals(md5Second[14], decrypted10[6])
        assertEquals(md5Second[15], decrypted10[7])
    }

    @Test
    fun `generateAcSignature matches exact deterministic 47-char reference vector`() {
        val acSig = DouyinCrypto.generateAcSignature(
            siteHost = "www.douyin.com",
            acNonce = "06759a1b2c3d4e5f60718",
            ua = DouyinCrypto.DOUYIN_USER_AGENT,
            epochSec = 1_797_300_000L
        )
        assertEquals(47, acSig.length)
        assertTrue(acSig.startsWith("_02B4Z6wo00f01"))
        assertEquals("_02B4Z6wo00f0184GRKgAAIDDRMH2yR.BybfOJkAAAJiq7c", acSig)

        assertEquals(184, DouyinCrypto.generateMsToken().length)
        val fp = DouyinCrypto.generateVerifyFp(1_797_300_000_000L)
        assertTrue("Invalid verifyFp: $fp", fp.startsWith("verify_"))
        val uid = DouyinCrypto.generateUserUniqueId()
        assertEquals(19, uid.length)
        assertTrue(uid.toLong() in 7_300_000_000_000_000_000L..7_999_999_999_999_999_999L)
    }

    // =========================================================================
    // 2. DouyinDanmakuCodec: PushFrame, Gzip Response, Chat/RTF, Popularity & ACK/HB
    // =========================================================================

    @Test
    fun `DouyinDanmakuCodec decodes gzipped PushFrame Chat RTF Popularity Control and encodes ACK & HB`() {
        // 1. Heartbeat frame literal bytes
        assertArrayEquals(
            byteArrayOf(0x3A, 0x02, 0x68, 0x62),
            DouyinDanmakuCodec.HEARTBEAT_FRAME
        )

        // 2. Build a synthetic protobuf Response containing:
        //    - WebcastChatMessage #1 (normal text + hex color #FF3366)
        //    - WebcastChatMessage #2 (empty content + rtfContent emoji fallback + default color)
        //    - WebcastRoomUserSeqMessage (field 3 total = 15016 vs field 7 totalUser = 222585!)
        //    - WebcastControlMessage (status = 3 stream ended)
        val chat1Payload = ProtoWireWriter().apply {
            writeMessageField(1) { common -> common.writeVarintField(2, 9001L) }
            writeMessageField(2) { user -> user.writeStringField(3, "流光观众A") }
            writeStringField(3, "前排围观666")
            writeStringField(6, "#FF3366")
        }.toByteArray()

        val chat2RtfOnlyPayload = ProtoWireWriter().apply {
            writeMessageField(2) { user -> user.writeStringField(3, "纯表情观众B") }
            writeStringField(3, "") // empty plain content!
            writeMessageField(22) { rtfText ->
                rtfText.writeMessageField(4) { piece1 ->
                    piece1.writeStringField(3, "[赞]")
                }
                rtfText.writeMessageField(4) { piece2 ->
                    piece2.writeMessageField(7) { patRef ->
                        patRef.writeStringField(2, "[666]")
                    }
                }
                rtfText.writeMessageField(4) { piece3 ->
                    piece3.writeMessageField(8) { imgPiece ->
                        imgPiece.writeMessageField(1) { img ->
                            img.writeMessageField(8) { imgContent ->
                                imgContent.writeStringField(4, "[玫瑰]")
                            }
                        }
                    }
                }
            }
        }.toByteArray()

        val roomUserSeqPayload = ProtoWireWriter().apply {
            writeVarintField(3, 15_016L) // Field 3: current concurrent online viewers!
            writeVarintField(7, 222_585L) // Field 7: cumulative PV (must NOT be emitted as Popularity!)
            writeStringField(10, "1.5万")
        }.toByteArray()

        val controlEndPayload = ProtoWireWriter().apply {
            writeInt32Field(2, 3) // status == 3 -> broadcast ended
        }.toByteArray()

        val responseProto = ProtoWireWriter().apply {
            writeMessageField(1) { m ->
                m.writeStringField(1, "WebcastChatMessage")
                m.writeBytesField(2, chat1Payload)
                m.writeVarintField(3, 10001L)
            }
            writeMessageField(1) { m ->
                m.writeStringField(1, "WebcastChatMessage")
                m.writeBytesField(2, chat2RtfOnlyPayload)
                m.writeVarintField(3, 10002L)
            }
            writeMessageField(1) { m ->
                m.writeStringField(1, "WebcastRoomUserSeqMessage")
                m.writeBytesField(2, roomUserSeqPayload)
                m.writeVarintField(3, 10003L)
            }
            writeMessageField(1) { m ->
                m.writeStringField(1, "WebcastControlMessage")
                m.writeBytesField(2, controlEndPayload)
                m.writeVarintField(3, 10004L)
            }
            writeStringField(2, "cursor_next_888")
            writeStringField(5, "internal_src:dim|wss_push_room_id:7719369248673729280")
            writeVarintField(8, 12_000L) // heartbeatDuration
            writeBoolField(9, true) // needAck
            writeStringField(10, "wss://webcast5-ws-web-lf.douyin.com/webcast/im/push/v2/")
        }.toByteArray()

        val gzippedResponse = ByteArrayOutputStream().use { bos ->
            GZIPOutputStream(bos).use { gz -> gz.write(responseProto) }
            bos.toByteArray()
        }

        val pushFrameBytes = ProtoWireWriter().apply {
            writeVarintField(1, 42L) // seqId
            writeVarintField(2, 9876543210L) // logId
            writeMessageField(5) { hdr ->
                hdr.writeStringField(1, "compress_type")
                hdr.writeStringField(2, "gzip")
            }
            writeStringField(6, "gzip")
            writeStringField(7, "msg")
            writeBytesField(8, gzippedResponse)
        }.toByteArray()

        val decoded = DouyinDanmakuCodec.decodeWebSocketFrame(pushFrameBytes)
        assertEquals(9876543210L, decoded.logId)
        assertEquals("msg", decoded.payloadType)
        assertTrue(decoded.needAck)
        assertEquals("internal_src:dim|wss_push_room_id:7719369248673729280", decoded.internalExt)
        assertEquals("cursor_next_888", decoded.response?.effectiveCursor)
        assertEquals(12_000L, decoded.response?.heartbeatDurationMs)
        assertTrue(decoded.response?.streamEnded == true)

        val events = decoded.events
        assertEquals(4, events.size)

        val ev0 = events[0] as DanmakuEvent.Message
        assertEquals(10001L, ev0.message.id)
        assertEquals("流光观众A", ev0.message.userName)
        assertEquals("前排围观666", ev0.message.content)
        assertEquals(0xFF3366, ev0.message.colorRgb)

        val ev1 = events[1] as DanmakuEvent.Message
        assertEquals(10002L, ev1.message.id)
        assertEquals("纯表情观众B", ev1.message.userName)
        assertEquals("[赞][666][玫瑰]", ev1.message.content)
        assertEquals(0xFFFFFF, ev1.message.colorRgb)

        val ev2 = events[2] as DanmakuEvent.Popularity
        assertEquals("Must emit field 3 (total), NOT field 7 (totalUser)!", 15_016L, ev2.count)

        val ev3 = events[3] as DanmakuEvent.Message
        assertEquals(DanmakuType.SYSTEM, ev3.message.type)

        // 3. Verify ACK frame roundtrip
        val ackBytes = DouyinDanmakuCodec.encodeAckFrame(decoded.logId, decoded.internalExt)
        val decodedAck = DouyinDanmakuCodec.decodePushFrame(ackBytes)
        assertEquals(9876543210L, decodedAck.logId)
        assertEquals("ack", decodedAck.payloadType)
        assertEquals(decoded.internalExt, decodedAck.rawPayload.toString(Charsets.UTF_8))
    }

    // =========================================================================
    // 3. Stream Deduplication, Media3 HEVC/AVC Guard, Expiry & SSR Categories
    // =========================================================================

    @Test
    fun `stream parser deduplicates fake-origin unique_id ascending by level and guards HEVC to HLS only`() {
        // Scenario A: Guest fake-origin where "origin" (level=5) has unique_id=..._flv_hd (same _hd suffix as level=3!),
        // while "uhd" (level=4) is HEVC (h265) and "hd" (level=3) is AVC (h264).
        val fakeOriginStreamUrlJson = """
            {
              "live_core_sdk_data": {
                "pull_data": {
                  "options": {
                    "qualities": [
                      {"name": "原画", "sdk_key": "origin", "level": 5, "v_codec": "264"},
                      {"name": "蓝光", "sdk_key": "uhd", "level": 4, "v_codec": "265"},
                      {"name": "超清", "sdk_key": "hd", "level": 3, "v_codec": "264"},
                      {"name": "标清", "sdk_key": "ld", "level": 1, "v_codec": "264"}
                    ]
                  },
                  "stream_data": "{\"data\":{\"origin\":{\"main\":{\"flv\":\"http://pull-flv.douyincdn.com/stage/s1_hd.flv?unique_id=s1_139_flv_hd&expire=1797911659\",\"hls\":\"http://pull-hls.douyincdn.com/stage/s1_hd/index.m3u8?unique_id=s1_139_hls_hd&expire=1797911659\",\"sdk_params\":\"{\\\"vbitrate\\\":6000000,\\\"VCodec\\\":\\\"h264\\\"}\"}},\"uhd\":{\"main\":{\"flv\":\"http://pull-flv.douyincdn.com/stage/s1_uhd.flv?unique_id=s1_139_flv_uhd&expire=6b29f60d\",\"hls\":\"http://pull-hls.douyincdn.com/stage/s1_uhd/index.m3u8?unique_id=s1_139_hls_uhd&expire=6b29f60d\",\"sdk_params\":\"{\\\"vbitrate\\\":10000000,\\\"VCodec\\\":\\\"h265\\\"}\"},\"backup\":{\"flv\":\"http://pull-b.douyincdn.com/stage/s1_uhd.flv?unique_id=s1_139_flv_uhd\",\"hls\":\"http://pull-b.douyincdn.com/stage/s1_uhd/index.m3u8?unique_id=s1_139_hls_uhd\"}},\"hd\":{\"main\":{\"flv\":\"http://pull-flv.douyincdn.com/stage/s1_hd.flv?unique_id=s1_139_flv_hd&expire=1797911659\",\"hls\":\"http://pull-hls.douyincdn.com/stage/s1_hd/index.m3u8?unique_id=s1_139_hls_hd&expire=1797911659\",\"sdk_params\":\"{\\\"vbitrate\\\":6000000,\\\"VCodec\\\":\\\"h264\\\"}\"},\"backup\":{\"flv\":\"http://pull-b.douyincdn.com/stage/s1_hd.flv?unique_id=s1_139_flv_hd\",\"hls\":\"http://pull-b.douyincdn.com/stage/s1_hd/index.m3u8?unique_id=s1_139_hls_hd\"}},\"ld\":{\"main\":{\"flv\":\"http://pull-flv.douyincdn.com/stage/s1_ld.flv?rtm_expr_tag=reflow_room_info\"}}}}"
                }
              }
            }
        """.trimIndent()

        val tiers = DouyinExtractor.parseStreamQualitiesAndCandidates(
            Json.parseToJsonElement(fakeOriginStreamUrlJson).jsonObject
        )

        // Fake "origin" (aliased to _hd) and replay-tagged "ld" (rtm_expr_tag=reflow_room_info) MUST be dropped!
        assertEquals(listOf("uhd", "hd"), tiers.map { it.quality.id })
        assertEquals(listOf(10_000, 6_000), tiers.map { it.quality.bitrate })
        assertEquals(listOf("hevc", "avc"), tiers.map { it.quality.codecs })
        assertTrue(tiers.all { it.quality.width == 0 && it.quality.height == 0 && it.quality.frameRate == 0.0 })

        // Tier 0 ("uhd", HEVC h265): CRITICAL MEDIA3 CODEC GUARD -> ONLY HLS (.m3u8) candidates, NO FLV!
        val hevcTier = tiers[0]
        assertTrue(hevcTier.isHevc)
        assertEquals(listOf("main_hls", "backup_hls"), hevcTier.candidates.map { it.line.id })
        assertTrue(hevcTier.candidates.all { it.format == StreamFormat.HLS && it.url.startsWith("https://") })

        // Tier 1 ("hd", AVC h264): FLV primary + backup, then HLS primary + backup, all upgraded to https://
        val avcTier = tiers[1]
        assertFalse(avcTier.isHevc)
        assertEquals(
            listOf("main_flv", "backup_flv", "main_hls", "backup_hls"),
            avcTier.candidates.map { it.line.id }
        )
        assertEquals(StreamFormat.FLV, avcTier.candidates.first().format)
        assertTrue(avcTier.candidates.all { it.url.startsWith("https://") })
    }

    @Test
    fun sdkHintsStayWithTheSurvivingTierAndNeverUseTheRoomResolution() {
        val data = JsonPrimitive("""
            {"data":{
              "origin":{"main":{"flv":"https://cdn.example/live_hd.flv","sdk_params":{"resolution":"3840x2160","fps":120}}},
              "uhd":{"main":{"flv":"https://cdn.example/live_uhd.flv","sdk_params":{"resolution":"1920x1080","fps":"59.94","VCodec":"h264"}}},
              "hd":{"main":{"flv":"https://cdn.example/live_hd.flv","sdk_params":{"width":720,"height":"1280","fps":30}}},
              "sd":{"main":{"flv":"https://cdn.example/live_sd.flv","sdk_params":{"width":1280,"resolution":"1920x","fps":"NaN"}}},
              "ld":{"backup":{"flv":"https://cdn.example/live_ld.flv","sdk_params":{"resolution":"640X360","fps":0}}}
            }}
        """.trimIndent())
        val stream = Json.parseToJsonElement("""
            {"width":3840,"height":2160,"fps":120,"live_core_sdk_data":{"pull_data":{
              "options":{"qualities":[{"sdk_key":"hd","level":3,"v_codec":"264"}]},
              "stream_data":$data
            }}}
        """.trimIndent()).jsonObject
        val qualities = DouyinExtractor.parseStreamQualitiesAndCandidates(stream).map { it.quality }
        assertEquals(listOf("uhd", "hd", "sd", "ld"), qualities.map { it.id })
        assertEquals(listOf(1920 to 1080, 720 to 1280, 0 to 0, 640 to 360), qualities.map { it.width to it.height })
        assertEquals(listOf(59.94, 30.0, 0.0, 0.0), qualities.map { it.frameRate })
        assertEquals(listOf("avc", "avc", null, null), qualities.map { it.codecs })
    }

    @Test
    fun `parseStreamExpireEpochSec handles decimal 10-digit and hex 8-char timestamps including all-digit hex`() {
        assertEquals(
            1_797_911_659L,
            DouyinExtractor.parseStreamExpireEpochSec("https://pull-flv.douyincdn.com/stage/s.flv?expire=1797911659")
        )
        assertEquals(
            0x6b29f60dL,
            DouyinExtractor.parseStreamExpireEpochSec("https://pull-flv.thirdcdn.com/live/s.flv?expire=6b29f60d")
        )
        // 8-char hex where every digit happens to be '0'..'9' (must decode as 0x67591234 = 1733890612, NOT 67591234!)
        assertEquals(
            0x67591234L,
            DouyinExtractor.parseStreamExpireEpochSec("https://pull-flv.thirdcdn.com/live/s.flv?expire=67591234")
        )
        assertNull(DouyinExtractor.parseStreamExpireEpochSec("https://pull-flv.douyincdn.com/stage/s.flv"))
    }

    @Test
    fun `SSR categoryData parser handles escaped Next_js RSC payload and fallback tree`() {
        val mockHtml = """
            <script>self.__next_f.push([1,"{\"pathname\":\"/\",\"categoryData\":[{\"partition\":{\"id_str\":\"103\",\"type\":4,\"title\":\"游戏\"},\"sub_partition\":[{\"partition\":{\"id_str\":\"1010045\",\"type\":1,\"title\":\"王者荣耀\"},\"sub_partition\":[]}]}]}"])</script>
        """.trimIndent()

        val groups = DouyinExtractor.parseCategoriesFromSsrHtml(mockHtml)
        assertEquals(1, groups.size)
        assertEquals("103,4", groups[0].id)
        assertEquals("游戏", groups[0].name)
        assertEquals(2, groups[0].children.size)
        assertEquals("全部游戏", groups[0].children[0].name)
        assertEquals("103,4", groups[0].children[0].id)
        assertEquals("王者荣耀", groups[0].children[1].name)
        assertEquals("1010045,1", groups[0].children[1].id)

        // Nested escaped quotes (\\\") and trailing escaped backslashes (\\\\\") inside RSC payload must never corrupt JSON
        val trickyEscapedHtml = """
            <script>self.__next_f.push([1,"{\"categoryData\":[{\"partition\":{\"id_str\":\"103\",\"type\":4,\"title\":\"游戏\\\"S38\\\" C:\\\\\"},\"sub_partition\":[]}]}"])</script>
        """.trimIndent()
        val trickyGroups = DouyinExtractor.parseCategoriesFromSsrHtml(trickyEscapedHtml)
        assertEquals(1, trickyGroups.size)
        assertEquals("""游戏"S38" C:\""", trickyGroups[0].name)

        // Fallback category tree never crashes on empty/changed HTML
        val fallback = DouyinExtractor.buildFallbackCategoryGroups()
        assertTrue(fallback.isNotEmpty())
        assertTrue(fallback.all { it.children.isNotEmpty() })
    }

    @Test
    fun `extractor caches 3_5s room snapshot and falls back to zero-cookie H5 reflow on enter_mode 1 login wall`() =
        runBlocking {
            val enterCalls = AtomicInteger(0)
            val reflowCalls = AtomicInteger(0)

            val mockClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    when {
                        req.url.host == "ttwid.bytedance.com" -> {
                            jsonResponse(
                                req,
                                """{"status_code":0}""",
                                setCookies = listOf("ttwid=1%7Cmock_ttwid_token; Domain=.douyin.com; Path=/")
                            )
                        }
                        req.url.encodedPath == "/webcast/room/web/enter/" -> {
                            enterCalls.incrementAndGet()
                            assertTrue("Missing a_bogus on web/enter", !req.url.queryParameter("a_bogus").isNullOrBlank())
                            // Simulate login wall: enter_mode=1, empty data.data, valid user.sec_uid
                            jsonResponse(
                                req,
                                """{"status_code":0,"data":{"enter_mode":1,"data":[],"user":{"sec_uid":"MS4wLjABAAAA_mock_sec","nickname":"测试主播"}}}"""
                            )
                        }
                        req.url.encodedPath == "/webcast/room/reflow/info/" -> {
                            reflowCalls.incrementAndGet()
                            assertNull("H5 reflow must be zero-cookie!", req.header("Cookie"))
                            assertEquals("MS4wLjABAAAA_mock_sec", req.url.queryParameter("sec_user_id"))
                            jsonResponse(
                                req,
                                """
                                {
                                  "status_code": 0,
                                  "data": {
                                    "room": {
                                      "id_str": "7719369248673729280",
                                      "status": 2,
                                      "finish_time": 0,
                                      "title": "登录墙回流突破直播间",
                                      "owner": {
                                        "web_rid": "954422906607",
                                        "nickname": "测试主播",
                                        "sec_uid": "MS4wLjABAAAA_mock_sec",
                                        "avatar_thumb": {"url_list": ["http://p3.douyinpic.com/avatar.jpg"]}
                                      },
                                      "cover": {"url_list": ["http://p3.douyinpic.com/cover.jpg"]},
                                      "room_view_stats": {"display_value": 8888, "display_short": "8888"},
                                      "stream_url": {
                                        "live_core_sdk_data": {
                                          "pull_data": {
                                            "options": {"qualities": [{"name": "原画", "sdk_key": "origin", "level": 5, "v_codec": "264"}]},
                                            "stream_data": "{\"data\":{\"origin\":{\"main\":{\"flv\":\"http://pull-flv.douyincdn.com/stage/s_or4.flv?unique_id=s_flv_or4&expire=1797911659\",\"hls\":\"http://pull-hls.douyincdn.com/stage/s_or4/index.m3u8?unique_id=s_hls_or4&expire=1797911659\",\"sdk_params\":\"{\\\"vbitrate\\\":20000000,\\\"VCodec\\\":\\\"h264\\\"}\"}}}}"
                                          }
                                        }
                                      }
                                    }
                                  }
                                }
                                """.trimIndent()
                            )
                        }
                        req.url.encodedPath == "/aweme/v1/web/live/search/" -> {
                            jsonResponse(req, """{"status_code":2483,"status_msg":"请先登录，再继续搜索吧"}""")
                        }
                        req.url.host == "www.douyin.com" -> {
                            jsonResponse(
                                req,
                                "<html></html>",
                                setCookies = listOf("__ac_nonce=06759a1b2c3d4e5f60718; Path=/")
                            )
                        }
                        else -> jsonResponse(req, "{}")
                    }
                })
                .build()

            DouyinCookieHelper.clearMemoryCaches()
            val extractor = DouyinExtractor(httpClient = mockClient, clockMs = { 1_797_300_000_000L })

            // Back-to-back getRoomDetail + resolvePlayableStream must hit network ONCE via 3.5s cache!
            val detail = extractor.getRoomDetail("954422906607").getOrThrow()
            val stream = extractor.resolvePlayableStream("954422906607").getOrThrow()

            assertEquals(1, enterCalls.get())
            assertEquals(1, reflowCalls.get())
            assertEquals("954422906607", detail.roomId)
            assertEquals("7719369248673729280", detail.realRoomId)
            assertEquals(LiveStatus.LIVE, detail.status)
            assertEquals(StreamFormat.FLV, stream.format)
            assertTrue(stream.url.startsWith("https://"))
            assertEquals(1_797_911_659L, stream.expiresAtEpochSec)

            // Unauthenticated keyword search surfaces descriptive IOException on status_code=2483
            val searchErr = extractor.searchRooms("英雄联盟", 1).exceptionOrNull()
            assertTrue(searchErr is IOException)
            assertTrue(searchErr!!.message!!.contains("扫码或网页登录"))

            // Direct numeric room search resolves via getRoomDetail even without login!
            val directHits = extractor.searchRooms("954422906607", 1).getOrThrow()
            assertEquals(1, directHits.size)
            assertEquals("954422906607", directHits[0].roomId)
        }

    // =========================================================================
    // 4. DouyinCookieHelper & DouyinQrLoginClient Full State Machine
    // =========================================================================

    @Test
    fun `DouyinCookieHelper sanitizes CR_LF detects authenticated sessions and extracts user summary`() {
        val dirty = "ttwid=1%7Cabc\r\nsessionid=9f8e7d6c5b4a; uid_tt=1234567890; deleted_key=deleted"
        val clean = DouyinCookieHelper.sanitizeCookieHeader(dirty)
        assertFalse(clean.contains('\r') || clean.contains('\n'))
        assertTrue(DouyinCookieHelper.hasAuthenticatedToken(clean))
        assertFalse(DouyinCookieHelper.hasAuthenticatedToken("ttwid=1%7Cabc; msToken=xyz"))
        assertFalse(DouyinCookieHelper.hasAuthenticatedToken("sessionid=deleted; sid_tt=0"))
        assertEquals("UID: 1234567890", DouyinCookieHelper.extractUserSummary(clean))
    }

    @Test
    fun `DouyinQrLoginClient transitions new to scanned to confirmed redirect cookie harvest to expired`() =
        runBlocking {
            val pollStep = AtomicInteger(0)
            val authStore = FakeAuthStore()
            val pngBase64 = Base64.getEncoder().encodeToString(samplePngBytes)

            val mockClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    assertEquals(DouyinCrypto.DOUYIN_USER_AGENT, req.header("User-Agent"))

                    when {
                        req.url.host == "ttwid.bytedance.com" -> {
                            jsonResponse(
                                req,
                                """{"status_code":0}""",
                                setCookies = listOf("ttwid=1%7Cqr_ttwid; Domain=.douyin.com; Path=/")
                            )
                        }
                        req.url.encodedPath == "/passport/web/get_qrcode/" -> {
                            assertEquals("GET", req.method)
                            assertTrue(!req.header("x-tt-passport-aid-sign").isNullOrBlank())
                            assertTrue(!req.url.queryParameter("a_bogus").isNullOrBlank())
                            assertTrue(!req.url.queryParameter("sign").isNullOrBlank())
                            assertTrue(!req.url.queryParameter("qs").isNullOrBlank())
                            assertTrue(req.header("Cookie").orEmpty().contains("bd_ticket_guard_client_data="))

                            jsonResponse(
                                req,
                                """{"message":"success","data":{"error_code":0,"token":"tok_2026_lf","qrcode":"$pngBase64","qrcode_index_url":"https://api.amemv.com/scan?token=tok_2026_lf"}}""",
                                setCookies = listOf("passport_csrf_token=csrf_abc123; Domain=.douyin.com; Path=/")
                            )
                        }
                        req.url.encodedPath == "/passport/web/check_qrconnect/" -> {
                            assertEquals("POST", req.method)
                            assertEquals("csrf_abc123", req.header("x-tt-passport-csrf-token"))
                            val pubKeyB64 = req.header("bd-ticket-guard-ree-public-key").orEmpty()
                            val pubKeyBytes = Base64.getDecoder().decode(pubKeyB64)
                            assertEquals("P-256 uncompressed SEC1 point must be 65 bytes", 65, pubKeyBytes.size)
                            assertEquals(0x04.toByte(), pubKeyBytes[0])

                            when (pollStep.incrementAndGet()) {
                                1 -> jsonResponse(req, """{"message":"success","data":{"error_code":0,"status":"new"}}""")
                                2 -> jsonResponse(req, """{"message":"success","data":{"error_code":0,"status":"scanned"}}""")
                                3 -> jsonResponse(
                                    req,
                                    """{"message":"success","data":{"error_code":0,"status":"confirmed","redirect_url":"https://login.douyin.com/passport/web/login_callback/?ticket=t1"}}""",
                                    setCookies = listOf("odin_tt=odin_999; Domain=.douyin.com; Path=/")
                                )
                                else -> jsonResponse(req, """{"message":"success","data":{"error_code":0,"status":"expired"}}""")
                            }
                        }
                        req.url.encodedPath == "/passport/web/login_callback/" -> {
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(302)
                                .message("Found")
                                .header("Location", "https://www.douyin.com/?login_done=1")
                                .addHeader("Set-Cookie", "sessionid=sess_live_2026; Domain=.douyin.com; Path=/; HttpOnly")
                                .addHeader("Set-Cookie", "sessionid_ss=sess_live_2026; Domain=.douyin.com; Path=/; Secure")
                                .addHeader("Set-Cookie", "sid_tt=sess_live_2026; Domain=.douyin.com; Path=/")
                                .addHeader("Set-Cookie", "uid_tt=88776655; Domain=.douyin.com; Path=/")
                                .body("".toResponseBody("text/plain".toMediaType()))
                                .build()
                        }
                        req.url.host == "www.douyin.com" && req.url.queryParameter("login_done") == "1" -> {
                            jsonResponse(
                                req,
                                "{}",
                                setCookies = listOf("sid_guard=88776655%7C1797300000%7C5184000; Domain=.douyin.com; Path=/")
                            )
                        }
                        req.url.encodedPath == "/webcast/user/me/" -> {
                            assertTrue(req.header("Cookie").orEmpty().contains("sessionid=sess_live_2026"))
                            jsonResponse(req, """{"status_code":0,"data":{"nickname":"流光测试号"}}""")
                        }
                        else -> jsonResponse(req, "{}")
                    }
                })
                .build()

            DouyinCookieHelper.clearMemoryCaches()
            val qrClient = DouyinQrLoginClient(
                httpClient = mockClient,
                authStore = authStore,
                clockMs = { 1_797_300_000_000L }
            )

            val session = qrClient.createQrLoginSession().getOrThrow()
            assertEquals(Platform.DOUYIN, session.platform)
            assertTrue(session.qrContentUrl.startsWith("data:image/png;base64,"))
            assertEquals(1, qrClient.activeSessionCountForTest())

            // Poll 1: "new" -> WaitingScan
            assertEquals(QrPollStatus.WaitingScan, qrClient.pollQrLoginSession(session).getOrThrow())

            // Poll 2: "scanned" -> ScannedWaitingConfirm
            assertEquals(QrPollStatus.ScannedWaitingConfirm, qrClient.pollQrLoginSession(session).getOrThrow())

            // Poll 3: "confirmed" -> follows 302 redirect chain, harvests cookies + nickname, persists to authStore!
            val success = qrClient.pollQrLoginSession(session).getOrThrow() as QrPollStatus.Success
            assertEquals("流光测试号", success.userSummary)
            assertTrue(DouyinCookieHelper.hasAuthenticatedToken(success.cookie))
            assertTrue(success.cookie.contains("sessionid=sess_live_2026"))
            assertTrue(success.cookie.contains("sid_guard="))
            assertTrue(success.cookie.contains("ttwid="))
            assertEquals(success.cookie, authStore.getCookie(Platform.DOUYIN))
            assertEquals(0, qrClient.activeSessionCountForTest())

            // Poll 4 after session completion -> Expired
            assertTrue(qrClient.pollQrLoginSession(session).getOrThrow() is QrPollStatus.Expired)

            // Also test explicit server "expired" status on a fresh session
            val session2 = qrClient.createQrLoginSession().getOrThrow()
            assertNotNull(session2)
            assertTrue(qrClient.pollQrLoginSession(session2).getOrThrow() is QrPollStatus.Expired)
        }

    @Test
    fun `short-link v_douyin_com redirect authenticated search parsing and guest retry on bad auth cookie work`() =
        runBlocking {
            val webEnterCookiesSeen = ArrayList<String>()
            val mockClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    when {
                        req.url.host == "ttwid.bytedance.com" -> {
                            jsonResponse(
                                req,
                                """{"status_code":0}""",
                                setCookies = listOf("ttwid=1%7Cguest_ttwid; Domain=.douyin.com; Path=/")
                            )
                        }
                        req.url.host == "v.douyin.com" -> {
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(302)
                                .message("Found")
                                .header(
                                    "Location",
                                    "https://webcast.amemv.com/douyin/webcast/reflow/7719369248673729280?sec_user_id=MS4wLjAB_short"
                                )
                                .body("".toResponseBody("text/plain".toMediaType()))
                                .build()
                        }
                        req.url.encodedPath == "/webcast/room/reflow/info/" -> {
                            assertEquals("7719369248673729280", req.url.queryParameter("room_id"))
                            assertEquals("MS4wLjAB_short", req.url.queryParameter("sec_user_id"))
                            jsonResponse(
                                req,
                                """{"status_code":0,"data":{"room":{"id_str":"7719369248673729280","status":2,"finish_time":0,"title":"短链直达房","owner":{"web_rid":"8800112233","nickname":"短链主播"}}}}"""
                            )
                        }
                        req.url.encodedPath == "/webcast/room/web/enter/" -> {
                            val ck = req.header("Cookie").orEmpty()
                            webEnterCookiesSeen.add(ck)
                            if (ck.contains("sessionid=stale_bad_cookie")) {
                                // Simulate risk-control failure on bad user cookie -> must retry as guest!
                                jsonResponse(req, """{"status_code":10001}""")
                            } else {
                                jsonResponse(
                                    req,
                                    """{"status_code":0,"data":{"data":[{"id_str":"7719369248673729999","status":2,"finish_time":0,"title":"游客回退成功","owner":{"web_rid":"123456789","nickname":"回退主播"}}]}}"""
                                )
                            }
                        }
                        req.url.encodedPath == "/aweme/v1/web/live/search/" -> {
                            jsonResponse(
                                req,
                                """
                                {
                                  "status_code": 0,
                                  "data": [
                                    {
                                      "lives": {
                                        "rawdata": "{\"id_str\":\"7719369248673729111\",\"status\":2,\"title\":\"<em>三角洲</em>冲分直播\",\"user_count\":4321,\"owner\":{\"web_rid\":\"6655443322\",\"nickname\":\"<em>流光</em>选手\",\"sec_uid\":\"MS4_search\",\"avatar_thumb\":{\"url_list\":[\"http://p3.douyinpic.com/a.jpg\"]}},\"cover\":{\"url_list\":[\"http://p3.douyinpic.com/c.jpg\"]}}"
                                      }
                                    }
                                  ]
                                }
                                """.trimIndent()
                            )
                        }
                        else -> jsonResponse(req, "{}")
                    }
                })
                .build()

            DouyinCookieHelper.clearMemoryCaches()
            val authStore = FakeAuthStore("sessionid=stale_bad_cookie; __ac_nonce=06759a1b2c3d4e5f60718; __ac_signature=sig")
            val extractor = DouyinExtractor(authStore = authStore, httpClient = mockClient)

            // 1. Short-link resolution ("v.douyin.com:iYAbCd") -> permanent web_rid "8800112233"
            val shortRoom = extractor.getRoomDetail("复制打开抖音看看 https://v.douyin.com/iYAbCd/ 直播").getOrThrow()
            assertEquals("8800112233", shortRoom.roomId)
            assertEquals("7719369248673729280", shortRoom.realRoomId)

            // 2. Guest retry when logged-in cookie hits risk-control error
            val fallbackRoom = extractor.getRoomDetail("123456789").getOrThrow()
            assertEquals(2, webEnterCookiesSeen.size)
            assertTrue(webEnterCookiesSeen[0].contains("sessionid=stale_bad_cookie"))
            assertFalse(webEnterCookiesSeen[1].contains("sessionid="))
            assertEquals("游客回退成功", fallbackRoom.title)

            // 3. Authenticated keyword search strips <em> tags and upgrades cover/avatar to https://
            val searchResults = extractor.searchRooms("三角洲", 1).getOrThrow()
            assertEquals(1, searchResults.size)
            assertEquals("6655443322", searchResults[0].roomId)
            assertEquals("7719369248673729111", searchResults[0].realRoomId)
            assertEquals("三角洲冲分直播", searchResults[0].title)
            assertEquals("流光选手", searchResults[0].streamerName)
            assertTrue(searchResults[0].coverUrl.startsWith("https://"))
        }

    @Test
    fun `DouyinDanmakuClient helpers filter dead webcast100 cluster coerce heartbeat and clean up on disconnect`() {
        assertNull(DouyinDanmakuClient.normalizeWsPushEndpoint("wss://webcast100-ws-web-lq.douyin.com/webcast/im/push/v2/"))
        assertEquals(
            "wss://webcast5-ws-web-lf.douyin.com/webcast/im/push/v2/",
            DouyinDanmakuClient.normalizeWsPushEndpoint("webcast5-ws-web-lf.douyin.com")
        )
        assertEquals(5_000L, DouyinDanmakuClient.coerceHeartbeatInterval(1_000L))
        assertEquals(10_000L, DouyinDanmakuClient.coerceHeartbeatInterval(0L))
        assertEquals(15_000L, DouyinDanmakuClient.coerceHeartbeatInterval(60_000L))
        assertFalse(DouyinDanmakuClient.isValid19DigitRoomId("954422906607"))
        assertTrue(DouyinDanmakuClient.isValid19DigitRoomId("7719369248673729280"))
    }

    @Test
    fun `resolveFutureStreamExpireEpochSec rejects Wangsu issue-time wsTime and legacy HEVC FLV URLs are detected`() {
        val nowSec = 1_800_000_000L
        val issueHex = java.lang.Long.toHexString(nowSec)
        val futureHex = java.lang.Long.toHexString(nowSec + 7200L)

        // Issue-time wsTime (~= nowSec) or past expire must return null so player/recorder never loop
        assertNull(
            DouyinExtractor.resolveFutureStreamExpireEpochSec(
                "https://pull-flv.douyincdn.com/third/stream_or4.flv?wsTime=$issueHex",
                nowEpochSec = nowSec
            )
        )
        assertNull(
            DouyinExtractor.resolveFutureStreamExpireEpochSec(
                "https://pull-flv.douyincdn.com/third/stream_or4.flv?expire=9999999999999999",
                nowEpochSec = nowSec
            )
        )
        // Genuine future expiry (+2h) and 13-digit ms timestamp (+1h) are preserved
        assertEquals(
            nowSec + 7200L,
            DouyinExtractor.resolveFutureStreamExpireEpochSec(
                "https://pull-flv.douyincdn.com/third/stream_or4.flv?expire=$futureHex",
                nowEpochSec = nowSec
            )
        )
        assertEquals(
            nowSec + 3600L,
            DouyinExtractor.resolveFutureStreamExpireEpochSec(
                "https://pull-flv.douyincdn.com/third/stream_or4.flv?expire=${(nowSec + 3600L) * 1000L}",
                nowEpochSec = nowSec
            )
        )

        // Legacy HEVC FLV URL token heuristic
        assertTrue(DouyinExtractor.isLikelyHevcFlvUrl("https://pull-flv.douyincdn.com/stage/stream_uhd_h265.flv"))
        assertTrue(DouyinExtractor.isLikelyHevcFlvUrl("https://pull-flv.douyincdn.com/stage/stream.flv?vcodec=hevc"))
        assertFalse(DouyinExtractor.isLikelyHevcFlvUrl("https://pull-flv.douyincdn.com/stage/stream_or4.flv"))
    }

    @Test
    fun `buildWwwSearchCookieHeader recomputes __ac_signature for DOUYIN_USER_AGENT from existing __ac_nonce without network IO`() =
        runBlocking {
            val networkCalls = AtomicInteger(0)
            val noNetworkClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    networkCalls.incrementAndGet()
                    throw AssertionError("Unexpected network call to ${chain.request().url}")
                })
                .build()

            val existingNonce = "06759a1b2c3d4e5f60718"
            val staleMobileSig = DouyinCrypto.generateAcSignature(
                siteHost = "www.douyin.com",
                acNonce = existingNonce,
                ua = "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 Mobile Safari/537.36",
                epochSec = 1_797_000_000L
            )
            val fixedNowMs = 1_797_300_000_000L
            val expectedDesktopSig = DouyinCrypto.generateAcSignature(
                siteHost = "www.douyin.com",
                acNonce = existingNonce,
                ua = DouyinCrypto.DOUYIN_USER_AGENT,
                epochSec = fixedNowMs / 1_000L
            )
            assertFalse(staleMobileSig == expectedDesktopSig)

            val mobileWebViewCookie =
                "sessionid=mob_sess_2026; ttwid=1%7Cmobile_ttwid; __ac_nonce=$existingNonce; __ac_signature=$staleMobileSig"

            DouyinCookieHelper.clearMemoryCaches()
            val header = DouyinCookieHelper.buildWwwSearchCookieHeader(
                httpClient = noNetworkClient,
                rawUserCookie = mobileWebViewCookie,
                clockMs = { fixedNowMs }
            )

            assertEquals(0, networkCalls.get())
            val parsed = DouyinCookieHelper.parseCookieMap(header)
            assertEquals(existingNonce, parsed["__ac_nonce"])
            assertEquals(expectedDesktopSig, parsed["__ac_signature"])
            assertEquals("__ac_blank", parsed["__ac_referer"])
            assertTrue(parsed["s_v_web_id"].orEmpty().startsWith("verify_"))
        }

    @Test
    fun `DouyinQrLoginClient encodes slash as percent2F handles expire_time rate-limit 7 security gates and accountInfo nickname fallback`() =
        runBlocking {
            // 1. Verify '+' -> %2B, '/' -> %2F, '=' -> %3D percent-encoding for bd_ticket_guard_client_data
            assertEquals(
                "ab%2Bcd%2Fef%3D%3D",
                DouyinQrLoginClient.encodeTicketGuardCookieValue("ab+cd/ef==")
            )

            var currentNowMs = 1_797_300_000_000L
            val checkPollCalls = AtomicInteger(0)
            val pollStep = AtomicInteger(0)
            val userMeCalls = AtomicInteger(0)
            val accountInfoCalls = AtomicInteger(0)
            val authStore = FakeAuthStore()
            val pngBase64 = Base64.getEncoder().encodeToString(samplePngBytes)

            val mockClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    when {
                        req.url.host == "ttwid.bytedance.com" -> {
                            jsonResponse(
                                req,
                                """{"status_code":0}""",
                                setCookies = listOf("ttwid=1%7Chardened_qr_ttwid; Domain=.douyin.com; Path=/")
                            )
                        }
                        req.url.encodedPath == "/passport/web/get_qrcode/" -> {
                            val cookieMap = DouyinCookieHelper.parseCookieMap(req.header("Cookie"))
                            val guardCookie = cookieMap["bd_ticket_guard_client_data"].orEmpty()
                            assertTrue(guardCookie.isNotEmpty())
                            assertFalse("Raw '+' must be percent-encoded", guardCookie.contains('+'))
                            assertFalse("Raw '/' must be percent-encoded", guardCookie.contains('/'))
                            assertFalse("Raw '=' must be percent-encoded", guardCookie.contains('='))

                            val expireEpochSec = (currentNowMs / 1_000L) + 60L
                            jsonResponse(
                                req,
                                """{"message":"success","data":{"error_code":0,"token":"tok_hardened","expire_time":$expireEpochSec,"qrcode":"$pngBase64"}}""",
                                setCookies = listOf("passport_csrf_token=csrf_h1; Domain=.douyin.com; Path=/")
                            )
                        }
                        req.url.encodedPath == "/passport/web/check_qrconnect/" -> {
                            checkPollCalls.incrementAndGet()
                            when (pollStep.incrementAndGet()) {
                                // Session 1 polls (unscanned):
                                1 -> jsonResponse(
                                    req,
                                    """{"message":"success","data":{"error_code":7,"description":"访问太频繁"}}"""
                                )
                                2 -> jsonResponse(req, "   ")
                                // Session 2 polls (scanned + security verification gates + past 60s initial TTL):
                                3 -> jsonResponse(
                                    req,
                                    """{"message":"success","data":{"error_code":1105,"verify_center_decision_conf":"{\"verify\":\"sms\"}"}}"""
                                )
                                4 -> jsonResponse(
                                    req,
                                    """{"message":"success","data":{"error_code":7,"description":"访问太频繁"}}"""
                                )
                                5 -> jsonResponse(
                                    req,
                                    """{"message":"success","data":{"error_code":2046,"description":"请在App完成验证"}}"""
                                )
                                6 -> jsonResponse(req, "")
                                7 -> jsonResponse(
                                    req,
                                    """{"message":"success","data":{"error_code":0,"status":"confirmed","redirect_url":"https://login.douyin.com/passport/web/login_callback/?ticket=t_fallback"}}"""
                                )
                                else -> jsonResponse(req, """{"message":"success","data":{"error_code":0,"status":"expired"}}""")
                            }
                        }
                        req.url.encodedPath == "/passport/web/login_callback/" -> {
                            jsonResponse(
                                req,
                                "{}",
                                setCookies = listOf(
                                    "sessionid=sess_fallback_2026; Domain=.douyin.com; Path=/; HttpOnly",
                                    "sid_tt=sess_fallback_2026; Domain=.douyin.com; Path=/",
                                    "uid_tt=55667788; Domain=.douyin.com; Path=/"
                                )
                            )
                        }
                        req.url.encodedPath == "/webcast/user/me/" -> {
                            userMeCalls.incrementAndGet()
                            // Simulate webcast/user/me failure -> must fall back to passport/account/info/v2!
                            jsonResponse(req, """{"status_code":4001}""", code = 500)
                        }
                        req.url.encodedPath == "/passport/account/info/v2/" -> {
                            accountInfoCalls.incrementAndGet()
                            assertTrue(req.header("Cookie").orEmpty().contains("sessionid=sess_fallback_2026"))
                            jsonResponse(
                                req,
                                """{"message":"success","data":{"error_code":0,"screen_name":"Passport回退昵称"}}"""
                            )
                        }
                        else -> jsonResponse(req, "{}")
                    }
                })
                .build()

            DouyinCookieHelper.clearMemoryCaches()
            val qrClient = DouyinQrLoginClient(
                httpClient = mockClient,
                authStore = authStore,
                clockMs = { currentNowMs }
            )

            // --- Part A: Unscanned session survives error_code=7 & blank packet, then auto-expires at expire_time ---
            val unscannedSession = qrClient.createQrLoginSession().getOrThrow()
            currentNowMs += 15_000L
            assertEquals(QrPollStatus.WaitingScan, qrClient.pollQrLoginSession(unscannedSession).getOrThrow())
            currentNowMs += 10_000L
            assertEquals(QrPollStatus.WaitingScan, qrClient.pollQrLoginSession(unscannedSession).getOrThrow())
            assertEquals(2, checkPollCalls.get())
            assertEquals(1, qrClient.activeSessionCountForTest())

            // Advance past 60s expire_time while still unscanned -> returns Expired locally without network poll!
            currentNowMs += 36_000L // total +61s >= 60s expire_time
            assertTrue(qrClient.pollQrLoginSession(unscannedSession).getOrThrow() is QrPollStatus.Expired)
            assertEquals("Expired unscanned session must not issue extra check_qrconnect call", 2, checkPollCalls.get())
            assertEquals(0, qrClient.activeSessionCountForTest())

            // --- Part B: Scanned session is NOT killed by 60s initial TTL and falls back to accountInfoUrl ---
            currentNowMs = 1_797_400_000_000L
            val scannedSession = qrClient.createQrLoginSession().getOrThrow()

            // Poll step 3 at +20s: verify_center_decision_conf marks hasScanned=true -> ScannedWaitingConfirm
            currentNowMs += 20_000L
            assertEquals(QrPollStatus.ScannedWaitingConfirm, qrClient.pollQrLoginSession(scannedSession).getOrThrow())

            // Advance to +75s (past initial 60s QR scan TTL!): must stay alive while user confirms in App!
            currentNowMs += 55_000L
            // Poll step 4: error_code=7 while hasScanned=true -> ScannedWaitingConfirm
            assertEquals(QrPollStatus.ScannedWaitingConfirm, qrClient.pollQrLoginSession(scannedSession).getOrThrow())
            // Poll step 5: error_code=2046 -> ScannedWaitingConfirm
            assertEquals(QrPollStatus.ScannedWaitingConfirm, qrClient.pollQrLoginSession(scannedSession).getOrThrow())
            // Poll step 6: blank edge packet while hasScanned=true -> ScannedWaitingConfirm
            assertEquals(QrPollStatus.ScannedWaitingConfirm, qrClient.pollQrLoginSession(scannedSession).getOrThrow())

            // Poll step 7: confirmed -> userMeUrl fails (HTTP 500) -> falls back to accountInfoUrl!
            val confirmed = qrClient.pollQrLoginSession(scannedSession).getOrThrow() as QrPollStatus.Success
            assertEquals(1, userMeCalls.get())
            assertEquals(1, accountInfoCalls.get())
            assertEquals("Passport回退昵称", confirmed.userSummary)
            assertEquals("Passport回退昵称", DouyinCookieHelper.extractUserSummary(confirmed.cookie))
            assertTrue(confirmed.cookie.contains("ttwid=1%7Chardened_qr_ttwid"))
            assertTrue(confirmed.cookie.contains("douyin_nick="))
        }

    @Test
    fun `DouyinExtractor enrichSavedCookie merges ttwid and douyin_nick across WebView and manual cookie imports`() =
        runBlocking {
            val ttwidCalls = AtomicInteger(0)
            val userMeCalls = AtomicInteger(0)
            val accountInfoCalls = AtomicInteger(0)

            val mockClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    when {
                        req.url.host == "ttwid.bytedance.com" -> {
                            ttwidCalls.incrementAndGet()
                            jsonResponse(
                                req,
                                """{"status_code":0}""",
                                setCookies = listOf("ttwid=1%7Cenriched_webview_ttwid; Domain=.douyin.com; Path=/")
                            )
                        }
                        req.url.encodedPath == "/webcast/user/me/" -> {
                            userMeCalls.incrementAndGet()
                            jsonResponse(req, """{"status_code":0,"data":{}}""")
                        }
                        req.url.encodedPath == "/passport/account/info/v2/" -> {
                            accountInfoCalls.incrementAndGet()
                            assertTrue(req.header("Cookie").orEmpty().contains("ttwid=1%7Cenriched_webview_ttwid"))
                            jsonResponse(
                                req,
                                """{"message":"success","data":{"nickname":"网页登录达人"}}"""
                            )
                        }
                        else -> jsonResponse(req, "{}")
                    }
                })
                .build()

            DouyinCookieHelper.clearMemoryCaches()
            val extractor = DouyinExtractor(httpClient = mockClient, clockMs = { 1_797_300_000_000L })

            // Unauthenticated cookie is sanitized and returned as-is without network calls
            assertEquals("msToken=guest_only", extractor.enrichSavedCookie("msToken=guest_only\r\n"))
            assertEquals(0, ttwidCalls.get())
            assertEquals(0, userMeCalls.get())
            assertEquals(0, accountInfoCalls.get())

            // Authenticated WebView/imported cookie lacking ttwid & nickname gets both merged
            val rawImported = "sessionid=webview_2026; sid_tt=webview_2026; uid_tt=11223344\r\n"
            val enriched = extractor.enrichSavedCookie(rawImported)

            assertEquals(1, ttwidCalls.get())
            assertEquals(1, userMeCalls.get())
            assertEquals(1, accountInfoCalls.get())
            assertFalse(enriched.contains('\r') || enriched.contains('\n'))
            assertTrue(enriched.contains("sessionid=webview_2026"))
            assertTrue(enriched.contains("ttwid=1%7Cenriched_webview_ttwid"))
            assertTrue(enriched.contains("douyin_nick=${DouyinCrypto.percentEncode("网页登录达人")}"))
            assertEquals("网页登录达人", DouyinCookieHelper.extractUserSummary(enriched))
        }

    @Test
    fun `status 2 with empty stream_url is treated as LIVE tries reflow fallback and throws transient IOException instead of OFFLINE`() =
        runBlocking {
            val enterCalls = AtomicInteger(0)
            val reflowCalls = AtomicInteger(0)
            var reflowProvidesStream = true

            val mockClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    when {
                        req.url.host == "ttwid.bytedance.com" -> {
                            jsonResponse(
                                req,
                                """{"status_code":0}""",
                                setCookies = listOf("ttwid=1%7Cempty_stream_ttwid; Domain=.douyin.com; Path=/")
                            )
                        }
                        req.url.encodedPath == "/webcast/room/web/enter/" -> {
                            enterCalls.incrementAndGet()
                            val webRid = req.url.queryParameter("web_rid")
                            if (webRid == "404040404") {
                                // Confirmed offline (status != 2)
                                jsonResponse(
                                    req,
                                    """
                                    {
                                      "status_code": 0,
                                      "data": {
                                        "data": [
                                          {
                                            "id_str": "7719369248673700004",
                                            "status": 4,
                                            "finish_time": 0,
                                            "title": "下播测试房",
                                            "owner": {"web_rid": "404040404", "nickname": "下播主播"},
                                            "stream_url": {}
                                          }
                                        ]
                                      }
                                    }
                                    """.trimIndent()
                                )
                            } else {
                                // Live room (status == 2) with temporarily empty stream_url: {}
                                jsonResponse(
                                    req,
                                    """
                                    {
                                      "status_code": 0,
                                      "data": {
                                        "data": [
                                          {
                                            "id_str": "7719369248673700002",
                                            "status": 2,
                                            "finish_time": 0,
                                            "title": "正在开播流暂缺",
                                            "owner": {
                                              "web_rid": "202020202",
                                              "nickname": "在线主播",
                                              "sec_uid": "MS4wLjAB_live_empty_stream"
                                            },
                                            "stream_url": {}
                                          }
                                        ]
                                      }
                                    }
                                    """.trimIndent()
                                )
                            }
                        }
                        req.url.encodedPath == "/webcast/room/reflow/info/" -> {
                            reflowCalls.incrementAndGet()
                            if (reflowProvidesStream) {
                                jsonResponse(
                                    req,
                                    """
                                    {
                                      "status_code": 0,
                                      "data": {
                                        "room": {
                                          "id_str": "7719369248673700002",
                                          "status": 2,
                                          "finish_time": 0,
                                          "title": "回流补全流地址",
                                          "owner": {
                                            "web_rid": "202020202",
                                            "nickname": "在线主播",
                                            "sec_uid": "MS4wLjAB_live_empty_stream"
                                          },
                                          "stream_url": {
                                            "flv_pull_url": {
                                              "FULL_HD1": "http://pull-flv.douyincdn.com/stage/recovered.flv?expire=1797911659"
                                            }
                                          }
                                        }
                                      }
                                    }
                                    """.trimIndent()
                                )
                            } else {
                                jsonResponse(
                                    req,
                                    """
                                    {
                                      "status_code": 0,
                                      "data": {
                                        "room": {
                                          "id_str": "7719369248673700002",
                                          "status": 2,
                                          "finish_time": 0,
                                          "title": "回流也暂时无流",
                                          "owner": {"web_rid": "202020202", "nickname": "在线主播"},
                                          "stream_url": {}
                                        }
                                      }
                                    }
                                    """.trimIndent()
                                )
                            }
                        }
                        else -> jsonResponse(req, "{}")
                    }
                })
                .build()

            DouyinCookieHelper.clearMemoryCaches()
            val extractor = DouyinExtractor(httpClient = mockClient, clockMs = { 1_797_300_000_000L })

            // 1) When status==2 and web/enter stream_url=={}, fallback reflow MUST run and recover playable stream!
            val recovered = extractor.resolvePlayableStream("202020202").getOrThrow()
            assertEquals(1, enterCalls.get())
            assertEquals(1, reflowCalls.get())
            assertTrue(recovered.url.contains("recovered.flv"))

            // 2) When BOTH primary and reflow return status==2 with stream_url=={}, MUST NOT classify as OFFLINE!
            extractor.clearMemoryCaches()
            reflowProvidesStream = false
            val transientFail = extractor.resolvePlayableStream("202020202")
            assertTrue(transientFail.isFailure)
            val ex = transientFail.exceptionOrNull()
            assertFalse(
                "status==2 with empty stream_url must NEVER throw RoomUnavailableException(OFFLINE), got $ex",
                ex is RoomUnavailableException
            )
            assertTrue("Expected transient IOException, got $ex", ex is IOException)
            assertEquals(LiveStatus.LIVE, extractor.getRoomDetail("202020202").getOrThrow().status)
            // Transient live-without-tiers snapshot must NOT be cached so retries re-fetch
            assertEquals(3, enterCalls.get())

            // 3) Control: confirmed offline (status == 4) MUST still throw RoomUnavailableException(OFFLINE)
            val offlineRes = extractor.resolvePlayableStream("404040404")
            assertTrue(offlineRes.isFailure)
            val offlineEx = offlineRes.exceptionOrNull() as? RoomUnavailableException
            assertNotNull("Expected RoomUnavailableException for status=4", offlineEx)
            assertEquals(LiveStatus.OFFLINE, offlineEx!!.status)
        }

    @Test
    fun `getPopularRooms page 1 preserves valid empty primary page when webcast feed fallback fails`() =
        runBlocking {
            val mockClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    when {
                        req.url.host == "ttwid.bytedance.com" -> {
                            jsonResponse(
                                req,
                                """{"status_code":0}""",
                                setCookies = listOf("ttwid=1%7Cpop_empty_ttwid; Domain=.douyin.com; Path=/")
                            )
                        }
                        req.url.encodedPath == "/webcast/web/partition/detail/room/v2/" -> {
                            jsonResponse(req, """{"status_code":0,"data":{"status_code":0,"data":[]}}""")
                        }
                        req.url.encodedPath == "/webcast/feed/" -> {
                            jsonResponse(req, """{"status_code":503}""", code = 503)
                        }
                        else -> jsonResponse(req, "{}")
                    }
                })
                .build()

            DouyinCookieHelper.clearMemoryCaches()
            val extractor = DouyinExtractor(httpClient = mockClient, clockMs = { 1_797_300_000_000L })
            val rooms = extractor.getPopularRooms(1).getOrThrow()
            assertTrue("Valid empty primary page must not be overwritten by failing fallback", rooms.isEmpty())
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
