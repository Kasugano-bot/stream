package io.github.kasuganobot.stream.platform.kuaishou

import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.DanmakuMessage
import io.github.kasuganobot.stream.core.model.DanmakuType
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.proto.ProtoWireCodec
import io.github.kasuganobot.stream.core.proto.ProtoWireReader
import io.github.kasuganobot.stream.core.proto.ProtoWireWriter
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure Kotlin binary Protobuf wire encoder/decoder for Kuaishou Live WebSocket danmaku
 * (`com.kuaishou.socket.SocketMessage` & `com.kuaishou.livestream.message.LiveStreamWebMessages`).
 *
 * Supports all 3 `SocketMessage.CompressionType` modes verified in Kuaishou's 2026 web bundle:
 * - `0 / 1 (NONE)`: raw inner Protobuf message bytes
 * - `2 (GZIP)`: bounded GZIP decompression via [ProtoWireCodec.gunzipBounded]
 * - `3 (AES)`: `AES/CBC/PKCS5Padding` with UTF-8 key `"PPbzKKL7NB15leYy"` and UTF-8 IV `"JRODKJiolJ9xqso0"`
 */
object KuaishouDanmakuCodec {

    // PayloadType enum values
    const val PAYLOAD_UNKNOWN = 0
    const val PAYLOAD_CS_HEARTBEAT = 1
    const val PAYLOAD_CS_ERROR = 3
    const val PAYLOAD_CS_PING = 4
    const val PAYLOAD_SC_HEARTBEAT_ACK = 101
    const val PAYLOAD_SC_ECHO = 102
    const val PAYLOAD_SC_ERROR = 103
    const val PAYLOAD_SC_PING_ACK = 104
    const val PAYLOAD_SC_INFO = 105
    const val PAYLOAD_SC_WEB_COMMENT_FEED = 111
    const val PAYLOAD_CS_ENTER_ROOM = 200
    const val PAYLOAD_CS_USER_PAUSE = 201
    const val PAYLOAD_CS_USER_EXIT = 202
    const val PAYLOAD_SC_ENTER_ROOM_ACK = 300
    const val PAYLOAD_SC_FEED_PUSH = 310
    const val PAYLOAD_SC_LIVE_WATCHING_LIST = 340
    const val PAYLOAD_SC_COMMENT_ZONE_RICH_TEXT = 829

    // SocketMessage.CompressionType enum values
    const val COMPRESSION_UNKNOWN = 0
    const val COMPRESSION_NONE = 1
    const val COMPRESSION_GZIP = 2
    const val COMPRESSION_AES = 3

    // WebCommentFeedShowType
    const val FEED_SHOW_HIDDEN = 2

    const val DEFAULT_HEARTBEAT_INTERVAL_MS = 20_000L
    const val MIN_HEARTBEAT_INTERVAL_MS = 5_000L
    const val MAX_HEARTBEAT_INTERVAL_MS = 60_000L

    const val DEFAULT_DANMAKU_COLOR_RGB = 0xFFFFFF
    const val DEFAULT_USER_NAME = "快手用户"

    // Extracted directly from live Kuaishou production bundle app.a6655a372573412b6413.js
    const val WS_AES_KEY_UTF8 = "PPbzKKL7NB15leYy"
    const val WS_AES_IV_UTF8 = "JRODKJiolJ9xqso0"
    private const val AES_CBC_PKCS5 = "AES/CBC/PKCS5Padding"

    private val AES_KEY_BYTES = WS_AES_KEY_UTF8.toByteArray(Charsets.UTF_8)
    private val AES_IV_BYTES = WS_AES_IV_UTF8.toByteArray(Charsets.UTF_8)

    private val messageIdGenerator = AtomicLong(1L)

    data class SocketEnvelope(
        val payloadType: Int,
        val compressionType: Int,
        val payload: ByteArray
    )

    data class EnterRoomRequest(
        val token: String,
        val liveStreamId: String,
        val reconnectCount: Int = 0,
        val lastErrorCode: Int = 0,
        val expTag: String = "",
        val attach: String = "",
        val pageId: String = generatePageId()
    )

    data class EnterRoomAck(
        val minReconnectMs: Long = 0L,
        val maxReconnectMs: Long = 0L,
        val heartbeatIntervalMs: Long = DEFAULT_HEARTBEAT_INTERVAL_MS
    )

    data class HeartbeatAck(
        val timestampMs: Long = 0L,
        val clientTimestampMs: Long = 0L
    )

    data class WebError(
        val code: Int = 0,
        val message: String = "",
        val subCode: Int = 0
    )

    data class CommentFeed(
        val id: String,
        val principalId: String,
        val userName: String,
        val content: String,
        val colorRgb: Int,
        val showType: Int = 0,
        val timestampMs: Long = 0L
    ) {
        fun dedupKey(): String =
            if (id.isNotBlank()) {
                "ws:$id"
            } else {
                "ws:$principalId\u0000$userName\u0000$timestampMs\u0000$content"
            }
    }

    sealed interface DecodedWsPacket {
        data class EnterRoomAckPacket(val ack: EnterRoomAck) : DecodedWsPacket
        data class HeartbeatAckPacket(val ack: HeartbeatAck) : DecodedWsPacket
        data class ErrorPacket(val error: WebError) : DecodedWsPacket
        data class FeedPacket(
            val popularity: Long?,
            val comments: List<CommentFeed>
        ) : DecodedWsPacket
        data class IgnoredPacket(val payloadType: Int) : DecodedWsPacket
    }

    fun nextDanmakuMessageId(): Long = messageIdGenerator.getAndIncrement()

    fun generatePageId(nowMs: Long = System.currentTimeMillis()): String =
        "${KuaishouCookieHelper.generateRandomAlphanumeric(16)}_$nowMs"

    /**
     * Encrypts [plainBytes] using Kuaishou WebSocket `AES-128-CBC` (`PKCS5Padding` / PKCS#7).
     */
    fun encryptAesPayload(plainBytes: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(AES_CBC_PKCS5)
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(AES_KEY_BYTES, "AES"),
            IvParameterSpec(AES_IV_BYTES)
        )
        return cipher.doFinal(plainBytes)
    }

    /**
     * Decrypts [cipherBytes] using Kuaishou WebSocket `AES-128-CBC` (`PKCS5Padding` / PKCS#7).
     */
    fun decryptAesPayload(cipherBytes: ByteArray): ByteArray {
        if (cipherBytes.isEmpty()) return ByteArray(0)
        if (cipherBytes.size > ProtoWireCodec.MAX_SAFE_DECOMPRESSED_BYTES) {
            throw IOException("AES payload exceeded safe bounds (${cipherBytes.size} bytes)")
        }
        val cipher = Cipher.getInstance(AES_CBC_PKCS5)
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(AES_KEY_BYTES, "AES"),
            IvParameterSpec(AES_IV_BYTES)
        )
        return cipher.doFinal(cipherBytes)
    }

    fun gzipCompress(plainBytes: ByteArray): ByteArray {
        if (plainBytes.isEmpty()) return ByteArray(0)
        val bos = ByteArrayOutputStream(plainBytes.size.coerceAtLeast(64))
        GZIPOutputStream(bos).use { gos ->
            gos.write(plainBytes)
        }
        return bos.toByteArray()
    }

    /**
     * Wraps [innerPayload] into an outer `SocketMessage` (`1=payloadType`, `2=compressionType`, `3=payload`),
     * applying GZIP compression or AES-128-CBC encryption according to [compressionType].
     */
    fun encodeSocketMessage(
        payloadType: Int,
        innerPayload: ByteArray,
        compressionType: Int = COMPRESSION_NONE
    ): ByteArray {
        val wirePayload = when (compressionType) {
            COMPRESSION_UNKNOWN, COMPRESSION_NONE -> innerPayload
            COMPRESSION_GZIP -> gzipCompress(innerPayload)
            COMPRESSION_AES -> encryptAesPayload(innerPayload)
            else -> throw IllegalArgumentException("Unsupported compressionType: $compressionType")
        }
        val writer = ProtoWireWriter(wirePayload.size + 16)
        writer.writeInt32Field(1, payloadType)
        writer.writeInt32Field(2, compressionType)
        writer.writeBytesField(3, wirePayload)
        return writer.toByteArray()
    }

    /**
     * Unpacks an outer `SocketMessage` binary frame, decompressing GZIP (`2`) or decrypting AES (`3`).
     */
    fun decodeSocketMessage(frameBytes: ByteArray): SocketEnvelope {
        val reader = ProtoWireReader(frameBytes)
        var payloadType = PAYLOAD_UNKNOWN
        var compressionType = COMPRESSION_UNKNOWN
        var rawPayload = ByteArray(0)

        while (reader.nextField() != 0) {
            when (reader.currentFieldNumber) {
                1 -> if (reader.currentWireType == ProtoWireCodec.WIRE_VARINT) {
                    payloadType = reader.readInt32()
                } else {
                    reader.skipField()
                }

                2 -> if (reader.currentWireType == ProtoWireCodec.WIRE_VARINT) {
                    compressionType = reader.readInt32()
                } else {
                    reader.skipField()
                }

                3 -> if (reader.currentWireType == ProtoWireCodec.WIRE_LENGTH_DELIMITED) {
                    rawPayload = reader.readBytes()
                } else {
                    reader.skipField()
                }

                else -> reader.skipField()
            }
        }

        val unpacked = when (compressionType) {
            COMPRESSION_UNKNOWN, COMPRESSION_NONE -> rawPayload
            COMPRESSION_GZIP -> ProtoWireCodec.gunzipBounded(rawPayload)
            COMPRESSION_AES -> decryptAesPayload(rawPayload)
            else -> throw IOException("Unknown Kuaishou SocketMessage compressionType=$compressionType")
        }

        return SocketEnvelope(
            payloadType = payloadType,
            compressionType = compressionType,
            payload = unpacked
        )
    }

    /**
     * Encodes `CSWebEnterRoom` (`1=token, 2=liveStreamId, 3=reconnectCount, 4=lastErrorCode, 5=expTag, 6=attach, 7=pageId`).
     */
    fun encodeCsWebEnterRoom(req: EnterRoomRequest): ByteArray {
        val w = ProtoWireWriter(128)
        w.writeStringField(1, req.token)
        w.writeStringField(2, req.liveStreamId)
        w.writeUInt32Field(3, req.reconnectCount)
        w.writeUInt32Field(4, req.lastErrorCode)
        w.writeStringField(5, req.expTag)
        w.writeStringField(6, req.attach)
        w.writeStringField(7, req.pageId)
        return w.toByteArray()
    }

    /**
     * Encodes a ready-to-send `SocketMessage(payloadType = 200, compressionType = 1, CSWebEnterRoom)`.
     */
    fun encodeEnterRoomFrame(
        req: EnterRoomRequest,
        compressionType: Int = COMPRESSION_NONE
    ): ByteArray = encodeSocketMessage(
        payloadType = PAYLOAD_CS_ENTER_ROOM,
        innerPayload = encodeCsWebEnterRoom(req),
        compressionType = compressionType
    )

    fun decodeCsWebEnterRoom(payload: ByteArray): EnterRoomRequest {
        val r = ProtoWireReader(payload)
        var token = ""
        var liveStreamId = ""
        var reconnectCount = 0
        var lastErrorCode = 0
        var expTag = ""
        var attach = ""
        var pageId = ""

        while (r.nextField() != 0) {
            when (r.currentFieldNumber) {
                1 -> if (r.currentWireType == ProtoWireCodec.WIRE_LENGTH_DELIMITED) token = r.readString() else r.skipField()
                2 -> if (r.currentWireType == ProtoWireCodec.WIRE_LENGTH_DELIMITED) liveStreamId = r.readString() else r.skipField()
                3 -> if (r.currentWireType == ProtoWireCodec.WIRE_VARINT) reconnectCount = r.readUInt32().toInt() else r.skipField()
                4 -> if (r.currentWireType == ProtoWireCodec.WIRE_VARINT) lastErrorCode = r.readUInt32().toInt() else r.skipField()
                5 -> if (r.currentWireType == ProtoWireCodec.WIRE_LENGTH_DELIMITED) expTag = r.readString() else r.skipField()
                6 -> if (r.currentWireType == ProtoWireCodec.WIRE_LENGTH_DELIMITED) attach = r.readString() else r.skipField()
                7 -> if (r.currentWireType == ProtoWireCodec.WIRE_LENGTH_DELIMITED) pageId = r.readString() else r.skipField()
                else -> r.skipField()
            }
        }
        return EnterRoomRequest(
            token = token,
            liveStreamId = liveStreamId,
            reconnectCount = reconnectCount,
            lastErrorCode = lastErrorCode,
            expTag = expTag,
            attach = attach,
            pageId = pageId
        )
    }

    /**
     * Encodes `CSWebHeartbeat` (`1=timestamp`).
     */
    fun encodeCsWebHeartbeat(timestampMs: Long = System.currentTimeMillis()): ByteArray {
        val w = ProtoWireWriter(16)
        w.writeVarintField(1, timestampMs, includeDefault = true)
        return w.toByteArray()
    }

    /**
     * Encodes a ready-to-send `SocketMessage(payloadType = 1, compressionType = 1, CSWebHeartbeat)`.
     */
    fun encodeHeartbeatFrame(
        timestampMs: Long = System.currentTimeMillis(),
        compressionType: Int = COMPRESSION_NONE
    ): ByteArray = encodeSocketMessage(
        payloadType = PAYLOAD_CS_HEARTBEAT,
        innerPayload = encodeCsWebHeartbeat(timestampMs),
        compressionType = compressionType
    )

    fun decodeCsWebHeartbeat(payload: ByteArray): Long {
        val r = ProtoWireReader(payload)
        var ts = 0L
        while (r.nextField() != 0) {
            if (r.currentFieldNumber == 1 && r.currentWireType == ProtoWireCodec.WIRE_VARINT) {
                ts = r.readVarint()
            } else {
                r.skipField()
            }
        }
        return ts
    }

    fun decodeEnterRoomAck(payload: ByteArray): EnterRoomAck {
        val r = ProtoWireReader(payload)
        var minRec = 0L
        var maxRec = 0L
        var hbMs = 0L
        while (r.nextField() != 0) {
            when (r.currentFieldNumber) {
                1 -> if (r.currentWireType == ProtoWireCodec.WIRE_VARINT) minRec = r.readVarint() else r.skipField()
                2 -> if (r.currentWireType == ProtoWireCodec.WIRE_VARINT) maxRec = r.readVarint() else r.skipField()
                3 -> if (r.currentWireType == ProtoWireCodec.WIRE_VARINT) hbMs = r.readVarint() else r.skipField()
                else -> r.skipField()
            }
        }
        val effectiveHb = if (hbMs <= 0L) {
            DEFAULT_HEARTBEAT_INTERVAL_MS
        } else {
            hbMs.coerceIn(MIN_HEARTBEAT_INTERVAL_MS, MAX_HEARTBEAT_INTERVAL_MS)
        }
        return EnterRoomAck(
            minReconnectMs = minRec,
            maxReconnectMs = maxRec,
            heartbeatIntervalMs = effectiveHb
        )
    }

    fun decodeHeartbeatAck(payload: ByteArray): HeartbeatAck {
        val r = ProtoWireReader(payload)
        var serverTs = 0L
        var clientTs = 0L
        while (r.nextField() != 0) {
            when (r.currentFieldNumber) {
                1 -> if (r.currentWireType == ProtoWireCodec.WIRE_VARINT) serverTs = r.readVarint() else r.skipField()
                2 -> if (r.currentWireType == ProtoWireCodec.WIRE_VARINT) clientTs = r.readVarint() else r.skipField()
                else -> r.skipField()
            }
        }
        return HeartbeatAck(timestampMs = serverTs, clientTimestampMs = clientTs)
    }

    fun decodeWebError(payload: ByteArray): WebError {
        val r = ProtoWireReader(payload)
        var code = 0
        var msg = ""
        var subCode = 0
        while (r.nextField() != 0) {
            when (r.currentFieldNumber) {
                1 -> if (r.currentWireType == ProtoWireCodec.WIRE_VARINT) code = r.readUInt32().toInt() else r.skipField()
                2 -> if (r.currentWireType == ProtoWireCodec.WIRE_LENGTH_DELIMITED) msg = r.readString() else r.skipField()
                3 -> if (r.currentWireType == ProtoWireCodec.WIRE_VARINT) subCode = r.readUInt32().toInt() else r.skipField()
                else -> r.skipField()
            }
        }
        return WebError(code = code, message = msg, subCode = subCode)
    }

    /**
     * Decodes a `WebCommentFeed` message from [reader]:
     * `1=id, 2=SimpleUserInfo{1=principalId, 2=userName}, 3=content, 6=color, 7=showType, 9=time`.
     */
    fun decodeWebCommentFeed(reader: ProtoWireReader): CommentFeed? {
        var id = ""
        var principalId = ""
        var userName = ""
        var content = ""
        var colorStr = ""
        var showType = 0
        var timeMs = 0L

        while (reader.nextField() != 0) {
            when (reader.currentFieldNumber) {
                1 -> if (reader.currentWireType == ProtoWireCodec.WIRE_LENGTH_DELIMITED) {
                    id = reader.readString()
                } else {
                    reader.skipField()
                }

                2 -> if (reader.currentWireType == ProtoWireCodec.WIRE_LENGTH_DELIMITED) {
                    val userReader = reader.readSlice()
                    while (userReader.nextField() != 0) {
                        when (userReader.currentFieldNumber) {
                            1 -> if (userReader.currentWireType == ProtoWireCodec.WIRE_LENGTH_DELIMITED) {
                                principalId = userReader.readString()
                            } else {
                                userReader.skipField()
                            }

                            2 -> if (userReader.currentWireType == ProtoWireCodec.WIRE_LENGTH_DELIMITED) {
                                userName = userReader.readString()
                            } else {
                                userReader.skipField()
                            }

                            else -> userReader.skipField()
                        }
                    }
                } else {
                    reader.skipField()
                }

                3 -> if (reader.currentWireType == ProtoWireCodec.WIRE_LENGTH_DELIMITED) {
                    content = reader.readString()
                } else {
                    reader.skipField()
                }

                6 -> if (reader.currentWireType == ProtoWireCodec.WIRE_LENGTH_DELIMITED) {
                    colorStr = reader.readString()
                } else {
                    reader.skipField()
                }

                7 -> if (reader.currentWireType == ProtoWireCodec.WIRE_VARINT) {
                    showType = reader.readInt32()
                } else {
                    reader.skipField()
                }

                9 -> if (reader.currentWireType == ProtoWireCodec.WIRE_VARINT) {
                    timeMs = reader.readVarint()
                } else {
                    reader.skipField()
                }

                else -> reader.skipField()
            }
        }

        val trimmedContent = content.trim()
        if (trimmedContent.isEmpty() || showType == FEED_SHOW_HIDDEN) {
            return null
        }

        return CommentFeed(
            id = id.trim(),
            principalId = principalId.trim(),
            userName = userName.trim().ifEmpty { DEFAULT_USER_NAME },
            content = trimmedContent,
            colorRgb = parseHexColorRgb(colorStr),
            showType = showType,
            timestampMs = timeMs
        )
    }

    /**
     * Decodes `SCWebFeedPush` (`payloadType = 310`):
     * `1=displayWatchingCount, 5=repeated WebCommentFeed`.
     */
    fun decodeScWebFeedPush(payload: ByteArray): DecodedWsPacket.FeedPacket {
        val r = ProtoWireReader(payload)
        var watchingRaw = ""
        val comments = ArrayList<CommentFeed>(8)

        while (r.nextField() != 0) {
            when (r.currentFieldNumber) {
                1 -> if (r.currentWireType == ProtoWireCodec.WIRE_LENGTH_DELIMITED) {
                    watchingRaw = r.readString()
                } else {
                    r.skipField()
                }

                5 -> if (r.currentWireType == ProtoWireCodec.WIRE_LENGTH_DELIMITED) {
                    val commentSlice = r.readSlice()
                    decodeWebCommentFeed(commentSlice)?.let { comments.add(it) }
                } else {
                    r.skipField()
                }

                else -> r.skipField()
            }
        }

        val popularity = if (watchingRaw.isNotBlank()) {
            KuaishouInitialStateParser.parseViewerCount(watchingRaw).takeIf { it > 0L }
        } else {
            null
        }
        return DecodedWsPacket.FeedPacket(popularity = popularity, comments = comments)
    }

    private fun decodeScLiveWatchingList(payload: ByteArray): DecodedWsPacket.FeedPacket {
        val r = ProtoWireReader(payload)
        var watchingRaw = ""
        while (r.nextField() != 0) {
            if (r.currentFieldNumber == 2 && r.currentWireType == ProtoWireCodec.WIRE_LENGTH_DELIMITED) {
                watchingRaw = r.readString()
            } else {
                r.skipField()
            }
        }
        val popularity = if (watchingRaw.isNotBlank()) {
            KuaishouInitialStateParser.parseViewerCount(watchingRaw).takeIf { it > 0L }
        } else {
            null
        }
        return DecodedWsPacket.FeedPacket(popularity = popularity, comments = emptyList())
    }

    /**
     * Decodes a complete binary WebSocket frame into a typed [DecodedWsPacket].
     */
    fun decodeWsFrame(frameBytes: ByteArray): DecodedWsPacket {
        if (frameBytes.isEmpty()) return DecodedWsPacket.IgnoredPacket(PAYLOAD_UNKNOWN)
        val env = decodeSocketMessage(frameBytes)
        return when (env.payloadType) {
            PAYLOAD_SC_ENTER_ROOM_ACK ->
                DecodedWsPacket.EnterRoomAckPacket(decodeEnterRoomAck(env.payload))

            PAYLOAD_SC_HEARTBEAT_ACK ->
                DecodedWsPacket.HeartbeatAckPacket(decodeHeartbeatAck(env.payload))

            PAYLOAD_SC_ERROR ->
                DecodedWsPacket.ErrorPacket(decodeWebError(env.payload))

            PAYLOAD_SC_FEED_PUSH ->
                decodeScWebFeedPush(env.payload)

            PAYLOAD_SC_WEB_COMMENT_FEED -> {
                val single = decodeWebCommentFeed(ProtoWireReader(env.payload))
                DecodedWsPacket.FeedPacket(
                    popularity = null,
                    comments = listOfNotNull(single)
                )
            }

            PAYLOAD_SC_LIVE_WATCHING_LIST ->
                decodeScLiveWatchingList(env.payload)

            else ->
                DecodedWsPacket.IgnoredPacket(env.payloadType)
        }
    }

    /**
     * Convenience helper converting a [DecodedWsPacket.FeedPacket] into PureStream [DanmakuEvent]s.
     */
    fun feedPacketToEvents(
        packet: DecodedWsPacket.FeedPacket,
        dedupRing: BoundedFeedKeyRing? = null
    ): List<DanmakuEvent> {
        val out = ArrayList<DanmakuEvent>(packet.comments.size + 1)
        packet.popularity?.takeIf { it > 0L }?.let { count ->
            out.add(DanmakuEvent.Popularity(count))
        }
        val now = System.currentTimeMillis()
        for (comment in packet.comments) {
            if (dedupRing != null && !dedupRing.tryAdd(comment.dedupKey())) {
                continue
            }
            val ts = if (comment.timestampMs in MIN_REASONABLE_EPOCH_MS..MAX_REASONABLE_EPOCH_MS) {
                comment.timestampMs
            } else {
                now
            }
            out.add(
                DanmakuEvent.Message(
                    DanmakuMessage(
                        id = nextDanmakuMessageId(),
                        platform = Platform.KUAISHOU,
                        userName = comment.userName,
                        content = comment.content,
                        colorRgb = comment.colorRgb,
                        type = DanmakuType.SCROLL,
                        timestampMs = ts
                    )
                )
            )
        }
        return out
    }

    /**
     * Parses a 6-digit or 8-digit hex RGB string (`"FF5722"`, `"#FF5722"`, `"0xFF5722"`),
     * defaulting to `0xFFFFFF` when blank, invalid, or all-zero (`0x000000`).
     */
    fun parseHexColorRgb(rawColor: String?): Int {
        if (rawColor.isNullOrBlank()) return DEFAULT_DANMAKU_COLOR_RGB
        val cleaned = rawColor.trim()
            .removePrefix("#")
            .removePrefix("0x")
            .removePrefix("0X")
            .trim()
        if (cleaned.length != 6 && cleaned.length != 8) return DEFAULT_DANMAKU_COLOR_RGB
        val parsed = cleaned.toLongOrNull(16) ?: return DEFAULT_DANMAKU_COLOR_RGB
        val rgb = (parsed.toInt()) and 0xFFFFFF
        return if (rgb == 0) DEFAULT_DANMAKU_COLOR_RGB else rgb
    }

    private const val MIN_REASONABLE_EPOCH_MS = 946_684_800_000L // 2000-01-01
    private const val MAX_REASONABLE_EPOCH_MS = 4_102_444_800_000L // 2100-01-01
}

/**
 * Fixed-capacity FIFO deduplication ring buffer (default 256 entries) preventing duplicate
 * boundary comments across mobile HTTP feed polls or overlapping WebSocket pushes.
 */
class BoundedFeedKeyRing(private val capacity: Int = 256) {
    init {
        require(capacity > 0) { "capacity must be > 0" }
    }

    private val queue = ArrayDeque<String>(capacity)
    private val set = HashSet<String>(capacity * 2)

    @Synchronized
    fun tryAdd(key: String): Boolean {
        if (key.isEmpty()) return true
        if (!set.add(key)) return false
        if (queue.size >= capacity) {
            val evicted = queue.removeFirst()
            set.remove(evicted)
        }
        queue.addLast(key)
        return true
    }

    @Synchronized
    fun clear() {
        queue.clear()
        set.clear()
    }

    @Synchronized
    fun size(): Int = queue.size
}
