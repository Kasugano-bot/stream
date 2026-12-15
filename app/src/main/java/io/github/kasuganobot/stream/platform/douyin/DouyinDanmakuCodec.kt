package io.github.kasuganobot.stream.platform.douyin

import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.DanmakuMessage
import io.github.kasuganobot.stream.core.model.DanmakuType
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.proto.ProtoWireCodec
import io.github.kasuganobot.stream.core.proto.ProtoWireReader
import io.github.kasuganobot.stream.core.proto.ProtoWireWriter
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure-Kotlin, zero-protoc Protobuf binary wire codec for Douyin Webcast IM & WebSocket Danmaku
 * built atop [ProtoWireCodec], [ProtoWireReader], and [ProtoWireWriter].
 *
 * Wire structures:
 * - `PushFrame` (fields `1..8`): outer WebSocket binary frame (`payloadType = "msg" | "hb" | "ack" | "close"`).
 * - `Response` (fields `1..11`): inner payload (often GZIP-compressed) containing `messagesList`,
 *   `cursor`, `internalExt`, `heartbeatDuration`, `needAck`, and `pushServer`.
 * - `Message` (fields `1..3`): `method`, `payload`, `msgId`.
 * - `WebcastChatMessage` (with `rtfContent` rich-text/emoji fallback & `fullScreenTextColor`),
 *   `WebcastRoomUserSeqMessage` (field `3` `total` = concurrent online viewers, NOT field `7` `totalUser`),
 *   and `WebcastControlMessage` (`status == 3` = broadcast ended).
 */
object DouyinDanmakuCodec {

    const val METHOD_CHAT = "WebcastChatMessage"
    const val METHOD_ROOM_USER_SEQ = "WebcastRoomUserSeqMessage"
    const val METHOD_CONTROL = "WebcastControlMessage"

    const val DEFAULT_COLOR_RGB = 0xFFFFFF
    const val CONTROL_STATUS_STREAM_ENDED = 3

    /**
     * Literal 4-byte `PushFrame(payloadType = "hb")`:
     * tag `(7 shl 3) or 2 = 0x3A`, length `0x02`, UTF-8 `"hb"` (`0x68, 0x62`).
     */
    val HEARTBEAT_FRAME: ByteArray = byteArrayOf(0x3A, 0x02, 0x68, 0x62)

    private val fallbackMsgIdGenerator = AtomicLong(1L)

    data class DecodedPushFrame(
        val seqId: Long,
        val logId: Long,
        val service: Long,
        val method: Long,
        val headers: Map<String, String>,
        val payloadEncoding: String,
        val payloadType: String,
        val rawPayload: ByteArray
    ) {
        val isGzipCompressed: Boolean
            get() = ProtoWireCodec.isGzipPayload(rawPayload) ||
                payloadEncoding.equals("gzip", ignoreCase = true) ||
                headers.entries.any { (k, v) ->
                    k.equals("compress_type", ignoreCase = true) && v.equals("gzip", ignoreCase = true)
                }
    }

    data class DecodedResponse(
        val events: List<DanmakuEvent>,
        val cursor: String = "",
        val liveCursor: String = "",
        val fetchIntervalMs: Long = 0L,
        val serverNowMs: Long = 0L,
        val internalExt: String = "",
        val heartbeatDurationMs: Long = 0L,
        val needAck: Boolean = false,
        val pushServer: String = "",
        val streamEnded: Boolean = false
    ) {
        val effectiveCursor: String
            get() = cursor.ifBlank { liveCursor }
    }

    data class DecodedWebSocketFrame(
        val logId: Long,
        val payloadType: String,
        val response: DecodedResponse?
    ) {
        val needAck: Boolean
            get() = response?.needAck == true

        val internalExt: String
            get() = response?.internalExt.orEmpty()

        val events: List<DanmakuEvent>
            get() = response?.events.orEmpty()
    }

    /**
     * Encodes `PushFrame(logId = logId [field 2], payloadType = "ack" [field 7], payload = internalExt [field 8])`.
     */
    fun encodeAckFrame(logId: Long, internalExt: String): ByteArray {
        val writer = ProtoWireWriter(64 + internalExt.length)
        writer.writeVarintField(2, logId, includeDefault = logId != 0L)
        writer.writeStringField(7, "ack")
        if (internalExt.isNotEmpty()) {
            writer.writeBytesField(8, internalExt.toByteArray(Charsets.UTF_8))
        }
        return writer.toByteArray()
    }

    /**
     * Decodes an outer WebSocket `PushFrame` (`1..8`).
     */
    fun decodePushFrame(frameBytes: ByteArray): DecodedPushFrame {
        val reader = ProtoWireReader(frameBytes)
        var seqId = 0L
        var logId = 0L
        var service = 0L
        var method = 0L
        var headers: LinkedHashMap<String, String>? = null
        var payloadEncoding = ""
        var payloadType = ""
        var payload = ByteArray(0)

        while (reader.nextField() != 0) {
            val wt = reader.currentWireType
            when (reader.currentFieldNumber) {
                1 -> if (wt == ProtoWireCodec.WIRE_VARINT) seqId = reader.readVarint() else reader.skipField(wt)
                2 -> if (wt == ProtoWireCodec.WIRE_VARINT) logId = reader.readVarint() else reader.skipField(wt)
                3 -> if (wt == ProtoWireCodec.WIRE_VARINT) service = reader.readVarint() else reader.skipField(wt)
                4 -> if (wt == ProtoWireCodec.WIRE_VARINT) method = reader.readVarint() else reader.skipField(wt)
                5 -> if (wt == ProtoWireCodec.WIRE_LENGTH_DELIMITED) {
                    val hdrReader = reader.readSlice()
                    var hk = ""
                    var hv = ""
                    while (hdrReader.nextField() != 0) {
                        when (hdrReader.currentFieldNumber) {
                            1 -> if (hdrReader.currentWireType == ProtoWireCodec.WIRE_LENGTH_DELIMITED) {
                                hk = hdrReader.readString()
                            } else {
                                hdrReader.skipField()
                            }
                            2 -> if (hdrReader.currentWireType == ProtoWireCodec.WIRE_LENGTH_DELIMITED) {
                                hv = hdrReader.readString()
                            } else {
                                hdrReader.skipField()
                            }
                            else -> hdrReader.skipField()
                        }
                    }
                    if (hk.isNotEmpty()) {
                        val map = headers ?: LinkedHashMap<String, String>(4).also { headers = it }
                        map[hk] = hv
                    }
                } else {
                    reader.skipField(wt)
                }
                6 -> if (wt == ProtoWireCodec.WIRE_LENGTH_DELIMITED) payloadEncoding = reader.readString() else reader.skipField(wt)
                7 -> if (wt == ProtoWireCodec.WIRE_LENGTH_DELIMITED) payloadType = reader.readString() else reader.skipField(wt)
                8 -> if (wt == ProtoWireCodec.WIRE_LENGTH_DELIMITED) payload = reader.readBytes() else reader.skipField(wt)
                else -> reader.skipField(wt)
            }
        }

        return DecodedPushFrame(
            seqId = seqId,
            logId = logId,
            service = service,
            method = method,
            headers = headers ?: emptyMap(),
            payloadEncoding = payloadEncoding,
            payloadType = payloadType,
            rawPayload = payload
        )
    }

    /**
     * Decodes a full incoming WebSocket binary frame (`PushFrame` -> bounded GZIP -> `Response`).
     */
    fun decodeWebSocketFrame(frameBytes: ByteArray): DecodedWebSocketFrame {
        if (frameBytes.isEmpty()) {
            return DecodedWebSocketFrame(logId = 0L, payloadType = "", response = null)
        }
        val pushFrame = decodePushFrame(frameBytes)
        if (pushFrame.rawPayload.isEmpty() ||
            pushFrame.payloadType.equals("hb", ignoreCase = true) ||
            pushFrame.payloadType.equals("ack", ignoreCase = true) ||
            pushFrame.payloadType.equals("close", ignoreCase = true)
        ) {
            return DecodedWebSocketFrame(
                logId = pushFrame.logId,
                payloadType = pushFrame.payloadType,
                response = null
            )
        }

        val responseBytes = when {
            ProtoWireCodec.isGzipPayload(pushFrame.rawPayload) ->
                ProtoWireCodec.gunzipBounded(pushFrame.rawPayload)
            pushFrame.isGzipCompressed ->
                runCatching { ProtoWireCodec.gunzipBounded(pushFrame.rawPayload) }
                    .getOrDefault(pushFrame.rawPayload)
            else -> pushFrame.rawPayload
        }

        val decodedResponse = decodeResponse(responseBytes)
        return DecodedWebSocketFrame(
            logId = pushFrame.logId,
            payloadType = pushFrame.payloadType,
            response = decodedResponse
        )
    }

    /**
     * Decodes a `Response` message (`1..11`), automatically gunzipping if [rawOrGzipBytes] begins
     * with GZIP magic `0x1F 0x8B` (used by both WebSocket frames and HTTP `/webcast/im/fetch/`).
     */
    fun decodeResponse(rawOrGzipBytes: ByteArray): DecodedResponse {
        if (rawOrGzipBytes.isEmpty()) return DecodedResponse(events = emptyList())
        val unwrapped = if (ProtoWireCodec.isGzipPayload(rawOrGzipBytes)) {
            ProtoWireCodec.gunzipBounded(rawOrGzipBytes)
        } else {
            rawOrGzipBytes
        }
        if (unwrapped.isEmpty()) return DecodedResponse(events = emptyList())

        val reader = ProtoWireReader(unwrapped)
        val events = ArrayList<DanmakuEvent>(16)
        var cursor = ""
        var liveCursor = ""
        var fetchInterval = 0L
        var serverNow = 0L
        var internalExt = ""
        var heartbeatDuration = 0L
        var needAck = false
        var pushServer = ""
        var streamEnded = false

        while (reader.nextField() != 0) {
            val wt = reader.currentWireType
            when (reader.currentFieldNumber) {
                1 -> if (wt == ProtoWireCodec.WIRE_LENGTH_DELIMITED) {
                    val msgSlice = reader.readSlice()
                    decodeEnvelopeMessage(msgSlice, events)?.let { ended ->
                        if (ended) streamEnded = true
                    }
                } else {
                    reader.skipField(wt)
                }
                2 -> if (wt == ProtoWireCodec.WIRE_LENGTH_DELIMITED) cursor = reader.readString() else reader.skipField(wt)
                3 -> if (wt == ProtoWireCodec.WIRE_VARINT) fetchInterval = reader.readVarint() else reader.skipField(wt)
                4 -> if (wt == ProtoWireCodec.WIRE_VARINT) serverNow = reader.readVarint() else reader.skipField(wt)
                5 -> if (wt == ProtoWireCodec.WIRE_LENGTH_DELIMITED) internalExt = reader.readString() else reader.skipField(wt)
                6 -> if (wt == ProtoWireCodec.WIRE_VARINT) {
                    val _ = reader.readVarint()
                } else {
                    reader.skipField(wt)
                }
                8 -> if (wt == ProtoWireCodec.WIRE_VARINT) heartbeatDuration = reader.readVarint() else reader.skipField(wt)
                9 -> if (wt == ProtoWireCodec.WIRE_VARINT) needAck = reader.readBool() else reader.skipField(wt)
                10 -> if (wt == ProtoWireCodec.WIRE_LENGTH_DELIMITED) pushServer = reader.readString() else reader.skipField(wt)
                11 -> if (wt == ProtoWireCodec.WIRE_LENGTH_DELIMITED) liveCursor = reader.readString() else reader.skipField(wt)
                else -> reader.skipField(wt)
            }
        }

        return DecodedResponse(
            events = events,
            cursor = cursor,
            liveCursor = liveCursor,
            fetchIntervalMs = fetchInterval,
            serverNowMs = serverNow,
            internalExt = internalExt,
            heartbeatDurationMs = heartbeatDuration,
            needAck = needAck,
            pushServer = pushServer,
            streamEnded = streamEnded
        )
    }

    /**
     * Decodes a single `Message` (`1 = method`, `2 = payload`, `3 = msgId`), appending any
     * resulting [DanmakuEvent]s to [outEvents]. Returns `true` if broadcast end was signaled.
     */
    private fun decodeEnvelopeMessage(
        msgReader: ProtoWireReader,
        outEvents: MutableList<DanmakuEvent>
    ): Boolean? {
        var method = ""
        var payloadSlice: ProtoWireReader? = null
        var outerMsgId = 0L

        while (msgReader.nextField() != 0) {
            val wt = msgReader.currentWireType
            when (msgReader.currentFieldNumber) {
                1 -> if (wt == ProtoWireCodec.WIRE_LENGTH_DELIMITED) method = msgReader.readString() else msgReader.skipField(wt)
                2 -> if (wt == ProtoWireCodec.WIRE_LENGTH_DELIMITED) payloadSlice = msgReader.readSlice() else msgReader.skipField(wt)
                3 -> if (wt == ProtoWireCodec.WIRE_VARINT) outerMsgId = msgReader.readVarint() else msgReader.skipField(wt)
                else -> msgReader.skipField(wt)
            }
        }

        val inner = payloadSlice ?: return null
        return when (method) {
            METHOD_CHAT -> {
                decodeChatMessage(inner, outerMsgId)?.let { outEvents.add(DanmakuEvent.Message(it)) }
                false
            }
            METHOD_ROOM_USER_SEQ -> {
                decodeRoomUserSeqPopularity(inner)?.let { outEvents.add(it) }
                false
            }
            METHOD_CONTROL -> {
                val status = decodeControlMessageStatus(inner)
                if (status == CONTROL_STATUS_STREAM_ENDED) {
                    outEvents.add(
                        DanmakuEvent.Message(
                            DanmakuMessage(
                                id = if (outerMsgId != 0L) outerMsgId else fallbackMsgIdGenerator.getAndIncrement(),
                                platform = Platform.DOUYIN,
                                userName = "系统提示",
                                content = "直播已结束",
                                colorRgb = 0xFF9900,
                                type = DanmakuType.SYSTEM
                            )
                        )
                    )
                    true
                } else {
                    false
                }
            }
            else -> false
        }
    }

    /**
     * Decodes `WebcastChatMessage` (`1=common`, `2=user`, `3=content`, `6=fullScreenTextColor`, `22=rtfContent`).
     */
    internal fun decodeChatMessage(reader: ProtoWireReader, outerMsgId: Long = 0L): DanmakuMessage? {
        var commonMsgId = 0L
        var nickName = ""
        var content = ""
        var rawColor = ""
        var rtfSlice: ProtoWireReader? = null

        while (reader.nextField() != 0) {
            val wt = reader.currentWireType
            when (reader.currentFieldNumber) {
                1 -> if (wt == ProtoWireCodec.WIRE_LENGTH_DELIMITED) {
                    commonMsgId = decodeCommonMsgId(reader.readSlice())
                } else {
                    reader.skipField(wt)
                }
                2 -> if (wt == ProtoWireCodec.WIRE_LENGTH_DELIMITED) {
                    nickName = decodeUserNickName(reader.readSlice())
                } else {
                    reader.skipField(wt)
                }
                3 -> if (wt == ProtoWireCodec.WIRE_LENGTH_DELIMITED) {
                    content = reader.readString()
                } else {
                    reader.skipField(wt)
                }
                6 -> if (wt == ProtoWireCodec.WIRE_LENGTH_DELIMITED) {
                    rawColor = reader.readString()
                } else {
                    reader.skipField(wt)
                }
                22 -> if (wt == ProtoWireCodec.WIRE_LENGTH_DELIMITED) {
                    rtfSlice = reader.readSlice()
                } else {
                    reader.skipField(wt)
                }
                else -> reader.skipField(wt)
            }
        }

        val finalContent = content.trim().ifEmpty {
            rtfSlice?.let { decodeRtfFallbackText(it).trim() }.orEmpty()
        }
        if (finalContent.isEmpty()) return null

        val resolvedId = when {
            outerMsgId != 0L -> outerMsgId
            commonMsgId != 0L -> commonMsgId
            else -> fallbackMsgIdGenerator.getAndIncrement()
        }

        return DanmakuMessage(
            id = resolvedId,
            platform = Platform.DOUYIN,
            userName = nickName.trim().ifEmpty { "抖音用户" },
            content = finalContent,
            colorRgb = parseHexColorRgb(rawColor),
            type = DanmakuType.SCROLL
        )
    }

    /**
     * Decodes `WebcastRoomUserSeqMessage`:
     * MUST emit field `3` (`total` = concurrent online viewers), NOT field `7` (`totalUser` = cumulative PV).
     */
    internal fun decodeRoomUserSeqPopularity(reader: ProtoWireReader): DanmakuEvent.Popularity? {
        var concurrentOnlineTotal = 0L
        while (reader.nextField() != 0) {
            val wt = reader.currentWireType
            when (reader.currentFieldNumber) {
                3 -> if (wt == ProtoWireCodec.WIRE_VARINT) {
                    concurrentOnlineTotal = reader.readVarint()
                } else {
                    reader.skipField(wt)
                }
                else -> reader.skipField(wt)
            }
        }
        return if (concurrentOnlineTotal > 0L) DanmakuEvent.Popularity(concurrentOnlineTotal) else null
    }

    /**
     * Decodes `WebcastControlMessage` (`2 = int32 status`; `status == 3` indicates stream ended).
     */
    internal fun decodeControlMessageStatus(reader: ProtoWireReader): Int {
        var status = 0
        while (reader.nextField() != 0) {
            val wt = reader.currentWireType
            when (reader.currentFieldNumber) {
                2 -> if (wt == ProtoWireCodec.WIRE_VARINT) {
                    status = reader.readInt32()
                } else {
                    reader.skipField(wt)
                }
                else -> reader.skipField(wt)
            }
        }
        return status
    }

    private fun decodeCommonMsgId(commonReader: ProtoWireReader): Long {
        var msgId = 0L
        while (commonReader.nextField() != 0) {
            val wt = commonReader.currentWireType
            if (commonReader.currentFieldNumber == 2 && wt == ProtoWireCodec.WIRE_VARINT) {
                msgId = commonReader.readVarint()
            } else {
                commonReader.skipField(wt)
            }
        }
        return msgId
    }

    private fun decodeUserNickName(userReader: ProtoWireReader): String {
        var nick = ""
        var displayId = ""
        while (userReader.nextField() != 0) {
            val wt = userReader.currentWireType
            when (userReader.currentFieldNumber) {
                3 -> if (wt == ProtoWireCodec.WIRE_LENGTH_DELIMITED) nick = userReader.readString() else userReader.skipField(wt)
                38 -> if (wt == ProtoWireCodec.WIRE_LENGTH_DELIMITED) displayId = userReader.readString() else userReader.skipField(wt)
                else -> userReader.skipField(wt)
            }
        }
        return nick.ifBlank { displayId }
    }

    /**
     * Extracts text & emoji descriptions from `Text` (`rtfContent`, field 22 of `ChatMessage`):
     * - `Text.defaultPattern` (field 2)
     * - `Text.piecesList` (field 4 `TextPiece`):
     *   - `stringValue` (field 3)
     *   - `patternRefValue.defaultPattern` (field 7 -> field 2)
     *   - `imageValue.image.content.alternativeText / name` (field 8 -> field 1 -> field 8 -> field 4/1)
     */
    private fun decodeRtfFallbackText(textReader: ProtoWireReader): String {
        var defaultPattern = ""
        val sb = StringBuilder()

        while (textReader.nextField() != 0) {
            val wt = textReader.currentWireType
            when (textReader.currentFieldNumber) {
                2 -> if (wt == ProtoWireCodec.WIRE_LENGTH_DELIMITED) {
                    defaultPattern = textReader.readString()
                } else {
                    textReader.skipField(wt)
                }
                4 -> if (wt == ProtoWireCodec.WIRE_LENGTH_DELIMITED) {
                    val piecePieceText = decodeTextPiece(textReader.readSlice())
                    if (piecePieceText.isNotEmpty()) {
                        sb.append(piecePieceText)
                    }
                } else {
                    textReader.skipField(wt)
                }
                else -> textReader.skipField(wt)
            }
        }

        return if (sb.isNotEmpty()) sb.toString() else defaultPattern
    }

    private fun decodeTextPiece(pieceReader: ProtoWireReader): String {
        var stringVal = ""
        var patternVal = ""
        var imageAltVal = ""

        while (pieceReader.nextField() != 0) {
            val wt = pieceReader.currentWireType
            when (pieceReader.currentFieldNumber) {
                3 -> if (wt == ProtoWireCodec.WIRE_LENGTH_DELIMITED) {
                    stringVal = pieceReader.readString()
                } else {
                    pieceReader.skipField(wt)
                }
                7 -> if (wt == ProtoWireCodec.WIRE_LENGTH_DELIMITED) {
                    val patReader = pieceReader.readSlice()
                    while (patReader.nextField() != 0) {
                        if (patReader.currentFieldNumber == 2 && patReader.currentWireType == ProtoWireCodec.WIRE_LENGTH_DELIMITED) {
                            patternVal = patReader.readString()
                        } else {
                            patReader.skipField()
                        }
                    }
                } else {
                    pieceReader.skipField(wt)
                }
                8 -> if (wt == ProtoWireCodec.WIRE_LENGTH_DELIMITED) {
                    imageAltVal = decodeTextPieceImageAlt(pieceReader.readSlice())
                } else {
                    pieceReader.skipField(wt)
                }
                else -> pieceReader.skipField(wt)
            }
        }

        return when {
            stringVal.isNotBlank() -> stringVal
            patternVal.isNotBlank() -> patternVal
            imageAltVal.isNotBlank() -> imageAltVal
            else -> ""
        }
    }

    private fun decodeTextPieceImageAlt(pieceImgReader: ProtoWireReader): String {
        var result = ""
        while (pieceImgReader.nextField() != 0) {
            if (pieceImgReader.currentFieldNumber == 1 && pieceImgReader.currentWireType == ProtoWireCodec.WIRE_LENGTH_DELIMITED) {
                val imgReader = pieceImgReader.readSlice()
                var uri = ""
                var alt = ""
                var name = ""
                while (imgReader.nextField() != 0) {
                    when (imgReader.currentFieldNumber) {
                        2 -> if (imgReader.currentWireType == ProtoWireCodec.WIRE_LENGTH_DELIMITED) {
                            uri = imgReader.readString()
                        } else {
                            imgReader.skipField()
                        }
                        8 -> if (imgReader.currentWireType == ProtoWireCodec.WIRE_LENGTH_DELIMITED) {
                            val contentReader = imgReader.readSlice()
                            while (contentReader.nextField() != 0) {
                                when (contentReader.currentFieldNumber) {
                                    1 -> if (contentReader.currentWireType == ProtoWireCodec.WIRE_LENGTH_DELIMITED) {
                                        name = contentReader.readString()
                                    } else {
                                        contentReader.skipField()
                                    }
                                    4 -> if (contentReader.currentWireType == ProtoWireCodec.WIRE_LENGTH_DELIMITED) {
                                        alt = contentReader.readString()
                                    } else {
                                        contentReader.skipField()
                                    }
                                    else -> contentReader.skipField()
                                }
                            }
                        } else {
                            imgReader.skipField()
                        }
                        else -> imgReader.skipField()
                    }
                }
                result = when {
                    alt.isNotBlank() -> alt.trim()
                    name.isNotBlank() -> name.trim()
                    uri.isNotBlank() && !uri.contains('/') -> "[${uri.trim()}]"
                    else -> "[表情]"
                }
            } else {
                pieceImgReader.skipField()
            }
        }
        return result
    }

    /**
     * Parses `fullScreenTextColor` hex strings (`"#FF5500"`, `"FF5500"`, `"0xFF5500"`, `"#FFFF5500"`)
     * into a 24-bit RGB integer, defaulting to `0xFFFFFF` when blank, zero, or malformed.
     */
    internal fun parseHexColorRgb(raw: String?): Int {
        if (raw.isNullOrBlank()) return DEFAULT_COLOR_RGB
        val cleaned = raw.trim()
            .removePrefix("#")
            .removePrefix("0x")
            .removePrefix("0X")
            .lowercase(Locale.US)
        return when (cleaned.length) {
            6 -> {
                val rgb = cleaned.toIntOrNull(16) ?: return DEFAULT_COLOR_RGB
                if (rgb == 0) DEFAULT_COLOR_RGB else (rgb and 0xFFFFFF)
            }
            8 -> {
                val parsed = cleaned.toLongOrNull(16) ?: return DEFAULT_COLOR_RGB
                // Standard Android/Douyin 8-digit hex is #AARRGGBB; extract low 24-bit RGB
                val rgb = (parsed and 0xFF_FFFFL).toInt()
                if (rgb == 0) DEFAULT_COLOR_RGB else rgb
            }
            3 -> {
                val r = cleaned[0].digitToIntOrNull(16) ?: return DEFAULT_COLOR_RGB
                val g = cleaned[1].digitToIntOrNull(16) ?: return DEFAULT_COLOR_RGB
                val b = cleaned[2].digitToIntOrNull(16) ?: return DEFAULT_COLOR_RGB
                val rgb = ((r * 17) shl 16) or ((g * 17) shl 8) or (b * 17)
                if (rgb == 0) DEFAULT_COLOR_RGB else rgb
            }
            else -> DEFAULT_COLOR_RGB
        }
    }
}
