package io.github.kasuganobot.stream.platform.bilibili

import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.DanmakuMessage
import io.github.kasuganobot.stream.core.model.DanmakuType
import io.github.kasuganobot.stream.core.model.Platform
import kotlinx.serialization.json.JsonObject
import org.brotli.dec.BrotliInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

/**
 * 16-byte Big-Endian binary packet codec and sub-packet walker for Bilibili Live Danmaku WebSocket.
 *
 * Header layout (16 bytes, Big-Endian):
 * - `[0..3]`  uint32: total packet length (`16 + payload.size`)
 * - `[4..5]`  uint16: header length (`16`)
 * - `[6..7]`  uint16: protocol version (`0`=JSON, `1`=Control/Int32, `2`=Zlib sub-packets, `3`=Brotli sub-packets)
 * - `[8..11]` uint32: operation (`2`=Heartbeat, `3`=HeartbeatReply, `5`=Command, `7`=AuthJoin, `8`=AuthReply)
 * - `[12..15]` uint32: sequence id (`1`)
 */
object BilibiliDanmakuCodec {
    const val HEADER_LENGTH: Int = 16

    const val PROTO_VER_JSON: Int = 0
    const val PROTO_VER_CONTROL: Int = 1
    const val PROTO_VER_ZLIB: Int = 2
    const val PROTO_VER_BROTLI: Int = 3

    const val OP_HEARTBEAT: Int = 2
    const val OP_HEARTBEAT_REPLY: Int = 3
    const val OP_NOTIFICATION: Int = 5
    const val OP_AUTH_JOIN: Int = 7
    const val OP_AUTH_REPLY: Int = 8

    private const val MAX_DECOMPRESSED_BYTES: Int = 8 * 1024 * 1024
    private const val MAX_RECURSION_DEPTH: Int = 6

    private val messageIdGenerator = AtomicLong(1L)

    data class RawPacket(
        val protocolVersion: Int,
        val operation: Int,
        val sequenceId: Int,
        val body: ByteArray
    )

    fun encodePacket(
        operation: Int,
        payload: ByteArray,
        protocolVersion: Int = PROTO_VER_CONTROL,
        sequenceId: Int = 1
    ): ByteArray {
        val totalLen = HEADER_LENGTH + payload.size
        val buffer = ByteBuffer.allocate(totalLen).order(ByteOrder.BIG_ENDIAN)
        buffer.putInt(totalLen)
        buffer.putShort(HEADER_LENGTH.toShort())
        buffer.putShort(protocolVersion.toShort())
        buffer.putInt(operation)
        buffer.putInt(sequenceId)
        buffer.put(payload)
        return buffer.array()
    }

    fun encodeJoinPacket(
        uid: Long,
        realRoomId: Long,
        token: String,
        buvid: String,
        protover: Int = PROTO_VER_BROTLI
    ): ByteArray {
        val escapedToken = escapeJsonString(token)
        val escapedBuvid = escapeJsonString(buvid)
        val json = """{"uid":$uid,"roomid":$realRoomId,"protover":$protover,"buvid":"$escapedBuvid","platform":"web","type":2,"key":"$escapedToken"}"""
        return encodePacket(
            operation = OP_AUTH_JOIN,
            payload = json.toByteArray(Charsets.UTF_8),
            protocolVersion = PROTO_VER_CONTROL,
            sequenceId = 1
        )
    }

    fun encodeHeartbeatPacket(): ByteArray =
        encodePacket(
            operation = OP_HEARTBEAT,
            payload = "[object Object]".toByteArray(Charsets.UTF_8),
            protocolVersion = PROTO_VER_CONTROL,
            sequenceId = 1
        )

    /**
     * Exact 16-byte header walker that recursively unpacks Zlib (`protover=2`) and Brotli (`protover=3`)
     * multi-packet containers without regex splitting.
     */
    fun unpackPackets(frameBytes: ByteArray): List<RawPacket> {
        val out = ArrayList<RawPacket>()
        walkPackets(frameBytes, depth = 0, out = out)
        return out
    }

    private fun walkPackets(data: ByteArray, depth: Int, out: MutableList<RawPacket>) {
        if (depth > MAX_RECURSION_DEPTH || data.size < HEADER_LENGTH) return

        var offset = 0
        while (offset + HEADER_LENGTH <= data.size) {
            val packetLen = readUint32BE(data, offset)
            val headerLen = readUint16BE(data, offset + 4)
            val protoVer = readUint16BE(data, offset + 6)
            val operation = readUint32BE(data, offset + 8).toInt()
            val seq = readUint32BE(data, offset + 12).toInt()

            if (headerLen < HEADER_LENGTH || packetLen < headerLen.toLong()) {
                break
            }
            val endOffsetLong = offset.toLong() + packetLen
            if (endOffsetLong > data.size.toLong() || endOffsetLong > Int.MAX_VALUE.toLong()) {
                break
            }
            val endOffset = endOffsetLong.toInt()
            val bodyStart = offset + headerLen
            val body = data.copyOfRange(bodyStart, endOffset)
            offset = endOffset

            when (protoVer) {
                PROTO_VER_ZLIB -> {
                    val decompressed = decompressZlib(body)
                    if (looksLikeFramedSubPackets(decompressed)) {
                        walkPackets(decompressed, depth + 1, out)
                    } else if (decompressed.isNotEmpty()) {
                        out.add(RawPacket(PROTO_VER_JSON, operation, seq, decompressed))
                    }
                }
                PROTO_VER_BROTLI -> {
                    val decompressed = decompressBrotli(body)
                    if (looksLikeFramedSubPackets(decompressed)) {
                        walkPackets(decompressed, depth + 1, out)
                    } else if (decompressed.isNotEmpty()) {
                        out.add(RawPacket(PROTO_VER_JSON, operation, seq, decompressed))
                    }
                }
                else -> {
                    out.add(RawPacket(protoVer, operation, seq, body))
                }
            }
        }
    }

    private fun looksLikeFramedSubPackets(bytes: ByteArray): Boolean {
        if (bytes.size < HEADER_LENGTH) return false
        val firstPackLen = readUint32BE(bytes, 0)
        val firstHeaderLen = readUint16BE(bytes, 4)
        return firstHeaderLen == HEADER_LENGTH && firstPackLen >= HEADER_LENGTH && firstPackLen <= bytes.size.toLong()
    }

    fun decompressZlib(compressed: ByteArray): ByteArray {
        if (compressed.isEmpty()) return ByteArray(0)
        return try {
            inflateWithFlag(compressed, nowrap = false)
        } catch (_: Exception) {
            inflateWithFlag(compressed, nowrap = true)
        }
    }

    private fun inflateWithFlag(compressed: ByteArray, nowrap: Boolean): ByteArray {
        val inflater = Inflater(nowrap)
        try {
            InflaterInputStream(ByteArrayInputStream(compressed), inflater).use { input ->
                return readBounded(input)
            }
        } finally {
            inflater.end()
        }
    }

    fun decompressBrotli(compressed: ByteArray): ByteArray {
        if (compressed.isEmpty()) return ByteArray(0)
        BrotliInputStream(ByteArrayInputStream(compressed)).use { input ->
            return readBounded(input)
        }
    }

    private fun readBounded(input: java.io.InputStream): ByteArray {
        val out = ByteArrayOutputStream(minOf(MAX_DECOMPRESSED_BYTES, 4096))
        val buf = ByteArray(4096)
        var total = 0
        while (true) {
            val read = input.read(buf)
            if (read < 0) break
            total += read
            if (total > MAX_DECOMPRESSED_BYTES) {
                throw IllegalStateException("Decompressed danmaku frame exceeds $MAX_DECOMPRESSED_BYTES bytes")
            }
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    /**
     * Decodes a single unpacked `RawPacket` into zero or one `DanmakuEvent`.
     */
    fun decodePacketToEvent(packet: RawPacket): DanmakuEvent? {
        return when (packet.operation) {
            OP_AUTH_REPLY -> {
                val code = runCatching {
                    val json = String(packet.body, Charsets.UTF_8).trim()
                    if (json.isEmpty()) 0 else BilibiliJson.parseObject(json).int("code", 0)
                }.getOrDefault(0)
                if (code == 0) {
                    DanmakuEvent.Connected
                } else {
                    DanmakuEvent.Error("Bilibili 弹幕鉴权失败 (code=$code)")
                }
            }
            OP_HEARTBEAT_REPLY -> {
                val popularity = decodePopularity(packet.body)
                DanmakuEvent.Popularity(popularity)
            }
            OP_NOTIFICATION -> {
                val jsonText = String(packet.body, Charsets.UTF_8).trim()
                if (jsonText.isEmpty() || !jsonText.startsWith('{')) return null
                parseCommandJson(jsonText)?.let { DanmakuEvent.Message(it) }
            }
            else -> null
        }
    }

    fun decodePopularity(body: ByteArray): Long {
        if (body.isEmpty()) return 0L
        if (body[0] == '{'.code.toByte()) {
            val parsed = runCatching {
                BilibiliJson.parseObject(String(body, Charsets.UTF_8)).long("popularity", -1L)
            }.getOrDefault(-1L)
            if (parsed >= 0L) return parsed
        }
        if (body.size >= 4) {
            return readUint32BE(body, 0)
        }
        return 0L
    }

    fun parseCommandJson(jsonText: String): DanmakuMessage? {
        val obj = runCatching { BilibiliJson.parseObject(jsonText) }.getOrNull() ?: return null
        val cmd = obj.str("cmd")
        if (cmd.isEmpty()) return null

        return when {
            cmd.startsWith("DANMU_MSG") -> parseDanmuMsg(obj)
            cmd == "SUPER_CHAT_MESSAGE" -> parseSuperChatMsg(obj)
            else -> null
        }
    }

    private fun parseDanmuMsg(root: JsonObject): DanmakuMessage? {
        val info = root.arr("info") ?: return null
        if (info.size < 3) return null

        val content = info[1].asStr().trim()
        if (content.isEmpty()) return null

        val meta = info[0].asArr()
        val rawMode = meta?.getOrNull(1).asInt(1)
        val danmakuType = when (rawMode) {
            4 -> DanmakuType.BOTTOM
            5 -> DanmakuType.TOP
            else -> DanmakuType.SCROLL
        }

        val rawColor = meta?.getOrNull(3).asInt(0xFFFFFF)
        val colorRgb = if (rawColor <= 0) 0xFFFFFF else (rawColor and 0xFFFFFF)

        val rawTs = meta?.getOrNull(4).asLong(0L) ?: 0L
        val timestampMs = when {
            rawTs > 1_000_000_000_000L -> rawTs
            rawTs > 1_000_000_000L -> rawTs * 1000L
            else -> System.currentTimeMillis()
        }

        val userArr = info[2].asArr()
        val sender = userArr?.getOrNull(1).asStr().trim().ifEmpty { "匿名用户" }

        return DanmakuMessage(
            id = messageIdGenerator.getAndIncrement(),
            platform = Platform.BILIBILI,
            userName = sender,
            content = content,
            colorRgb = colorRgb,
            type = danmakuType,
            priceText = null,
            timestampMs = timestampMs
        )
    }

    private fun parseSuperChatMsg(root: JsonObject): DanmakuMessage? {
        val data = root.obj("data") ?: return null
        val content = data.str("message").trim()
        val userInfo = data.obj("user_info")
        val userName = userInfo?.str("uname")?.trim().orEmpty().ifEmpty {
            data.str("uname").trim().ifEmpty { "醒目留言" }
        }
        if (content.isEmpty() && userName.isEmpty()) return null

        val price = data.long("price", 0L)
        val priceText = if (price > 0L) "¥$price" else null

        val hexColorStr = BilibiliJson.firstNonBlank(
            data.str("background_bottom_color"),
            data.str("background_price_color"),
            data.str("background_color")
        )
        val colorRgb = parseHexColorRgb(hexColorStr, defaultRgb = 0xFFAA00)

        val rawId = data.long("id", 0L)
        val id = if (rawId > 0L) rawId else messageIdGenerator.getAndIncrement()

        val startTime = data.long("start_time", 0L)
        val timestampMs = if (startTime > 1_000_000_000L) startTime * 1000L else System.currentTimeMillis()

        return DanmakuMessage(
            id = id,
            platform = Platform.BILIBILI,
            userName = userName,
            content = content.ifEmpty { "发送了醒目留言" },
            colorRgb = colorRgb,
            type = DanmakuType.SUPER_CHAT,
            priceText = priceText,
            timestampMs = timestampMs
        )
    }

    internal fun parseHexColorRgb(raw: String, defaultRgb: Int = 0xFFFFFF): Int {
        val cleaned = raw.trim().removePrefix("#")
        if (cleaned.length != 6) return defaultRgb
        return cleaned.toIntOrNull(16)?.and(0xFFFFFF) ?: defaultRgb
    }

    internal fun readUint32BE(bytes: ByteArray, offset: Int): Long {
        val b0 = (bytes[offset].toLong() and 0xFFL) shl 24
        val b1 = (bytes[offset + 1].toLong() and 0xFFL) shl 16
        val b2 = (bytes[offset + 2].toLong() and 0xFFL) shl 8
        val b3 = bytes[offset + 3].toLong() and 0xFFL
        return b0 or b1 or b2 or b3
    }

    internal fun readUint16BE(bytes: ByteArray, offset: Int): Int {
        val b0 = (bytes[offset].toInt() and 0xFF) shl 8
        val b1 = bytes[offset + 1].toInt() and 0xFF
        return b0 or b1
    }

    private fun escapeJsonString(raw: String): String = buildString(raw.length + 8) {
        for (ch in raw) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
    }
}
