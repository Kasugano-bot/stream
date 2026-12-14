package io.github.kasuganobot.stream.platform.huya

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.math.BigDecimal

/**
 * Pure-Kotlin Tencent JCE / Tars binary codec (all types 0..13) and TUP3 RequestPacket framing.
 *
 * Designed specifically for Huya Live WUP RPC (`getCdnTokenInfoEx`) and WebSocket Danmaku
 * (`wss://cdnws.api.huya.com`), using 64-bit [Long] throughout to avoid 32-bit UID truncation.
 */
object HuyaTarsCodec {
    const val TYPE_BYTE: Int = 0
    const val TYPE_SHORT: Int = 1
    const val TYPE_INT: Int = 2
    const val TYPE_LONG: Int = 3
    const val TYPE_FLOAT: Int = 4
    const val TYPE_DOUBLE: Int = 5
    const val TYPE_STRING1: Int = 6
    const val TYPE_STRING4: Int = 7
    const val TYPE_MAP: Int = 8
    const val TYPE_LIST: Int = 9
    const val TYPE_STRUCT_BEGIN: Int = 10
    const val TYPE_STRUCT_END: Int = 11
    const val TYPE_ZERO_TAG: Int = 12
    const val TYPE_SIMPLE_LIST: Int = 13

    const val TUP_VERSION_2: Short = 2
    const val TUP_VERSION_3: Short = 3

    private const val STATUS_RESULT_CODE = "STATUS_RESULT_CODE"
    private const val STATUS_RESULT_DESC = "STATUS_RESULT_DESC"
    private const val MAX_STRING_BYTES = 16 * 1024 * 1024

    data class Head(val tag: Int, val type: Int)

    data class TupDecodedPacket(
        val version: Short,
        val packetType: Byte,
        val messageType: Int,
        val requestId: Int,
        val servantName: String,
        val funcName: String,
        val retCode: Int,
        val resultDesc: String,
        val rawBuffer: ByteArray,
        val attributes: Map<String, ByteArray>,
        val context: Map<String, String> = emptyMap(),
        val status: Map<String, String> = emptyMap()
    )

    inline fun buildBytes(block: (Writer) -> Unit): ByteArray {
        val writer = Writer()
        block(writer)
        return writer.toByteArray()
    }

    inline fun buildStructPayload(tag: Int = 0, block: (Writer) -> Unit): ByteArray {
        val writer = Writer()
        writer.writeStruct(tag, block)
        return writer.toByteArray()
    }

    /**
     * Parses 64-bit Huya IDs (`lChannelId`, `lSubChannelId`, `lYyid`, `presenterUid`, `gid`, etc.)
     * across plain integers, quoted strings, scientific float notation (e.g. `2.367547387e+09`, `1.0`),
     * and wrapped Tars-JSON value maps (`{"value": "1,2"}`).
     */
    fun parseFlexLong(raw: String?): Long {
        if (raw == null) return 0L
        val cleaned = raw.trim().trim('"').substringBefore(',').trim()
        if (cleaned.isEmpty() || cleaned.equals("null", ignoreCase = true)) return 0L
        cleaned.toLongOrNull()?.let { return it }
        return try {
            BigDecimal(cleaned).toLong()
        } catch (_: NumberFormatException) {
            cleaned.toDoubleOrNull()?.toLong() ?: 0L
        }
    }

    fun parseFlexLong(element: JsonElement?): Long = when (element) {
        null, is JsonNull -> 0L
        is JsonPrimitive -> {
            if (element.content == "true") 1L
            else if (element.content == "false") 0L
            else parseFlexLong(element.content)
        }
        is JsonObject -> parseFlexLong(element["value"])
        is JsonArray -> element.firstOrNull()?.let { parseFlexLong(it) } ?: 0L
    }

    fun parseFlexString(element: JsonElement?): String = when (element) {
        null, is JsonNull -> ""
        is JsonPrimitive -> {
            val text = element.content.trim()
            if (!element.isString && (text.contains('e', ignoreCase = true) || text.endsWith(".0"))) {
                parseFlexLong(text).toString()
            } else {
                text
            }
        }
        is JsonObject -> parseFlexString(element["value"])
        is JsonArray -> element.firstOrNull()?.let { parseFlexString(it) }.orEmpty()
    }

    fun parseFlexBoolean(element: JsonElement?): Boolean = when (element) {
        null, is JsonNull -> false
        is JsonPrimitive -> {
            val c = element.content.trim()
            c.equals("true", ignoreCase = true) || c == "1" || (c.toDoubleOrNull() ?: 0.0) != 0.0
        }
        else -> false
    }

    /**
     * Encodes a TUP3 `RequestPacket` with 4-byte Big-Endian total packet length header.
     */
    fun encodeTup3Request(
        servantName: String,
        funcName: String,
        attributes: Map<String, ByteArray>,
        requestId: Int = 1,
        packetType: Byte = 0,
        messageType: Int = 0,
        timeout: Int = 0,
        context: Map<String, String> = emptyMap(),
        status: Map<String, String> = emptyMap()
    ): ByteArray {
        require(servantName.isNotBlank()) { "TUP3 servantName must not be blank" }
        require(funcName.isNotBlank()) { "TUP3 funcName must not be blank" }

        val uniBuffer = buildBytes { w ->
            w.writeBytesMap(0, attributes)
        }

        val packetBody = buildBytes { w ->
            w.writeShort(1, TUP_VERSION_3)
            w.writeByte(2, packetType)
            w.writeInt(3, messageType)
            w.writeInt(4, requestId)
            w.writeString(5, servantName)
            w.writeString(6, funcName)
            w.writeBytes(7, uniBuffer)
            w.writeInt(8, timeout)
            w.writeStringMap(9, context)
            w.writeStringMap(10, status)
        }

        val totalSize = packetBody.size + 4
        val framed = ByteArray(totalSize)
        framed[0] = ((totalSize ushr 24) and 0xFF).toByte()
        framed[1] = ((totalSize ushr 16) and 0xFF).toByte()
        framed[2] = ((totalSize ushr 8) and 0xFF).toByte()
        framed[3] = (totalSize and 0xFF).toByte()
        System.arraycopy(packetBody, 0, framed, 4, packetBody.size)
        return framed
    }

    /**
     * Decodes a 4-byte-length-prefixed TUP3 `RequestPacket` or Tars `ResponsePacket`.
     */
    fun decodeTupPacket(framedBytes: ByteArray): TupDecodedPacket {
        require(framedBytes.size >= 4) { "TUP packet too short: ${framedBytes.size} bytes" }

        val declaredSize =
            ((framedBytes[0].toInt() and 0xFF) shl 24) or
                ((framedBytes[1].toInt() and 0xFF) shl 16) or
                ((framedBytes[2].toInt() and 0xFF) shl 8) or
                (framedBytes[3].toInt() and 0xFF)

        val bodyEnd = if (declaredSize in 4..framedBytes.size) declaredSize else framedBytes.size
        val body = framedBytes.copyOfRange(4, bodyEnd)

        // Probe layout 1: TUP3 RequestPacket (tag 5 = sServantName String, tag 7 = sBuffer Bytes)
        val probeReq = Reader(body)
        val version = probeReq.readShort(1, TUP_VERSION_3)
        val packetType = probeReq.readByte(2, 0)
        val messageType = probeReq.readInt(3, 0)
        val requestId = probeReq.readInt(4, 0)

        val tag5Head = probeReq.peekFieldTag(5)
        if (tag5Head != null && (tag5Head.type == TYPE_STRING1 || tag5Head.type == TYPE_STRING4)) {
            val servant = probeReq.readString(5, "")
            val func = probeReq.readString(6, "")
            val sBuffer = probeReq.readBytes(7) ?: ByteArray(0)
            val context = probeReq.readStringMap(9)
            val status = probeReq.readStringMap(10)
            val retCode = status[STATUS_RESULT_CODE]?.toIntOrNull() ?: 0
            val resultDesc = status[STATUS_RESULT_DESC].orEmpty()
            val attrs = decodeUniAttributes(sBuffer, version)
            return TupDecodedPacket(
                version = version,
                packetType = packetType,
                messageType = messageType,
                requestId = requestId,
                servantName = servant,
                funcName = func,
                retCode = retCode,
                resultDesc = resultDesc,
                rawBuffer = sBuffer,
                attributes = attrs,
                context = context,
                status = status
            )
        }

        // Probe layout 2: Standard Tars ResponsePacket (tag 5 = iRet Int, tag 6 = sBuffer Bytes, tag 7 = status, tag 8 = sResultDesc)
        val respReader = Reader(body)
        val respVer = respReader.readShort(1, version)
        val respPktType = respReader.readByte(2, packetType)
        val respReqId = respReader.readInt(3, requestId)
        val respMsgType = respReader.readInt(4, messageType)
        val retCode = respReader.readInt(5, 0)
        val sBuffer = respReader.readBytes(6)
            ?: Reader(body).readBytes(7)
            ?: ByteArray(0)
        val status = respReader.readStringMap(7)
        val resultDesc = respReader.readString(8, status[STATUS_RESULT_DESC].orEmpty())
        val attrs = decodeUniAttributes(sBuffer, respVer)
        return TupDecodedPacket(
            version = respVer,
            packetType = respPktType,
            messageType = respMsgType,
            requestId = respReqId,
            servantName = "",
            funcName = "",
            retCode = retCode,
            resultDesc = resultDesc,
            rawBuffer = sBuffer,
            attributes = attrs,
            status = status
        )
    }

    fun decodeUniAttributes(sBuffer: ByteArray, versionHint: Short = TUP_VERSION_3): Map<String, ByteArray> {
        if (sBuffer.isEmpty()) return emptyMap()
        if (versionHint == TUP_VERSION_3) {
            try {
                val map = Reader(sBuffer).readBytesMap(0)
                if (map.isNotEmpty()) return map
            } catch (_: Exception) {
                // Fall through to TUP2 probe
            }
        }
        // Fallback: TUP2 map<string, map<string, bytes>>
        try {
            val nested = Reader(sBuffer).readMap(
                tag = 0,
                keyReader = { r -> r.readString(0) },
                valueReader = { r -> r.readBytesMap(1) }
            )
            if (nested.isNotEmpty()) {
                return nested.mapValues { (_, inner) ->
                    inner.values.firstOrNull() ?: ByteArray(0)
                }
            }
        } catch (_: Exception) {
            // Fall through to direct bytes map fallback
        }
        return runCatching { Reader(sBuffer).readBytesMap(0) }.getOrDefault(emptyMap())
    }

    class Writer(initialCapacity: Int = 128) {
        private val out = ByteArrayOutputStream(initialCapacity)

        fun toByteArray(): ByteArray = out.toByteArray()

        fun size(): Int = out.size()

        fun writeHead(tag: Int, type: Int) {
            require(tag in 0..255) { "Tars tag out of range 0..255: $tag" }
            require(type in 0..15) { "Tars type out of range 0..15: $type" }
            if (tag < 15) {
                out.write((tag shl 4) or type)
            } else {
                out.write(0xF0 or type)
                out.write(tag and 0xFF)
            }
        }

        fun writeBoolean(tag: Int, value: Boolean) {
            writeByte(tag, if (value) 1 else 0)
        }

        fun writeByte(tag: Int, value: Byte) {
            if (value.toInt() == 0) {
                writeHead(tag, TYPE_ZERO_TAG)
            } else {
                writeHead(tag, TYPE_BYTE)
                out.write(value.toInt() and 0xFF)
            }
        }

        fun writeShort(tag: Int, value: Short) {
            val v = value.toInt()
            if (v in Byte.MIN_VALUE..Byte.MAX_VALUE) {
                writeByte(tag, v.toByte())
            } else {
                writeHead(tag, TYPE_SHORT)
                out.write((v ushr 8) and 0xFF)
                out.write(v and 0xFF)
            }
        }

        fun writeInt(tag: Int, value: Int) {
            if (value in Short.MIN_VALUE..Short.MAX_VALUE) {
                writeShort(tag, value.toShort())
            } else {
                writeHead(tag, TYPE_INT)
                writeRawInt32(value)
            }
        }

        fun writeLong(tag: Int, value: Long) {
            if (value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) {
                writeInt(tag, value.toInt())
            } else {
                writeHead(tag, TYPE_LONG)
                writeRawInt64(value)
            }
        }

        fun writeFloat(tag: Int, value: Float) {
            val bits = value.toRawBits()
            if (bits == 0) {
                writeHead(tag, TYPE_ZERO_TAG)
            } else {
                writeHead(tag, TYPE_FLOAT)
                writeRawInt32(bits)
            }
        }

        fun writeDouble(tag: Int, value: Double) {
            val bits = value.toRawBits()
            if (bits == 0L) {
                writeHead(tag, TYPE_ZERO_TAG)
            } else {
                writeHead(tag, TYPE_DOUBLE)
                writeRawInt64(bits)
            }
        }

        fun writeString(tag: Int, value: String) {
            val utf8 = value.toByteArray(Charsets.UTF_8)
            if (utf8.size <= 255) {
                writeHead(tag, TYPE_STRING1)
                out.write(utf8.size and 0xFF)
                out.write(utf8)
            } else {
                writeHead(tag, TYPE_STRING4)
                writeRawInt32(utf8.size)
                out.write(utf8)
            }
        }

        fun writeBytes(tag: Int, value: ByteArray) {
            writeHead(tag, TYPE_SIMPLE_LIST)
            writeHead(0, TYPE_BYTE)
            writeInt(0, value.size)
            out.write(value)
        }

        fun <T> writeList(
            tag: Int,
            items: List<T>,
            elementWriter: (Writer, Int, T) -> Unit
        ) {
            writeHead(tag, TYPE_LIST)
            writeInt(0, items.size)
            for (item in items) {
                elementWriter(this, 0, item)
            }
        }

        fun writeStringList(tag: Int, items: List<String>) {
            writeList(tag, items) { w, elemTag, s -> w.writeString(elemTag, s) }
        }

        fun writeLongList(tag: Int, items: List<Long>) {
            writeList(tag, items) { w, elemTag, n -> w.writeLong(elemTag, n) }
        }

        fun <K, V> writeMap(
            tag: Int,
            map: Map<K, V>,
            keyWriter: (Writer, Int, K) -> Unit,
            valueWriter: (Writer, Int, V) -> Unit
        ) {
            writeHead(tag, TYPE_MAP)
            writeInt(0, map.size)
            for ((k, v) in map) {
                keyWriter(this, 0, k)
                valueWriter(this, 1, v)
            }
        }

        fun writeEmptyMap(tag: Int) {
            writeHead(tag, TYPE_MAP)
            writeInt(0, 0)
        }

        fun writeStringMap(tag: Int, map: Map<String, String>) {
            writeMap(
                tag = tag,
                map = map,
                keyWriter = { w, t, k -> w.writeString(t, k) },
                valueWriter = { w, t, v -> w.writeString(t, v) }
            )
        }

        fun writeBytesMap(tag: Int, map: Map<String, ByteArray>) {
            writeMap(
                tag = tag,
                map = map,
                keyWriter = { w, t, k -> w.writeString(t, k) },
                valueWriter = { w, t, v -> w.writeBytes(t, v) }
            )
        }

        fun writeStructBegin(tag: Int) {
            writeHead(tag, TYPE_STRUCT_BEGIN)
        }

        fun writeStructEnd() {
            writeHead(0, TYPE_STRUCT_END)
        }

        inline fun writeStruct(tag: Int, block: (Writer) -> Unit) {
            writeStructBegin(tag)
            block(this)
            writeStructEnd()
        }

        private fun writeRawInt32(v: Int) {
            out.write((v ushr 24) and 0xFF)
            out.write((v ushr 16) and 0xFF)
            out.write((v ushr 8) and 0xFF)
            out.write(v and 0xFF)
        }

        private fun writeRawInt64(v: Long) {
            out.write(((v ushr 56) and 0xFF).toInt())
            out.write(((v ushr 48) and 0xFF).toInt())
            out.write(((v ushr 40) and 0xFF).toInt())
            out.write(((v ushr 32) and 0xFF).toInt())
            out.write(((v ushr 24) and 0xFF).toInt())
            out.write(((v ushr 16) and 0xFF).toInt())
            out.write(((v ushr 8) and 0xFF).toInt())
            out.write((v and 0xFF).toInt())
        }
    }

    class Reader(
        private val buf: ByteArray,
        startOffset: Int = 0,
        private val limit: Int = buf.size
    ) {
        var position: Int = startOffset
            private set

        val remaining: Int get() = (limit - position).coerceAtLeast(0)

        fun hasRemaining(): Boolean = position < limit

        fun readHead(): Head {
            ensureRemaining(1)
            val b = readUnsignedByte()
            val type = b and 0x0F
            var tag = (b ushr 4) and 0x0F
            if (tag == 15) {
                ensureRemaining(1)
                tag = readUnsignedByte()
            }
            return Head(tag = tag, type = type)
        }

        fun peekHead(): Head? {
            if (position >= limit) return null
            val saved = position
            return try {
                readHead()
            } catch (_: Exception) {
                null
            } finally {
                position = saved
            }
        }

        /**
         * Peeks the head of [tag] inside the current struct scope without advancing [position].
         */
        fun peekFieldTag(tag: Int): Head? {
            val saved = position
            return try {
                findTag(tag)
            } finally {
                position = saved
            }
        }

        /**
         * Locates [tag] within the current struct scope.
         * Never crosses [TYPE_STRUCT_END] of the enclosing struct, and restores [position]
         * if [tag] is absent so subsequent optional tag reads never lose fields.
         */
        fun findTag(tag: Int): Head? {
            val saved = position
            try {
                while (position < limit) {
                    val head = readHead()
                    if (head.type == TYPE_STRUCT_END) {
                        position = saved
                        return null
                    }
                    if (head.tag == tag) {
                        return head
                    }
                    skipField(head.type)
                }
            } catch (_: Exception) {
                position = saved
                return null
            }
            position = saved
            return null
        }

        fun skipField(type: Int) {
            when (type) {
                TYPE_BYTE -> advance(1)
                TYPE_SHORT -> advance(2)
                TYPE_INT, TYPE_FLOAT -> advance(4)
                TYPE_LONG, TYPE_DOUBLE -> advance(8)
                TYPE_ZERO_TAG, TYPE_STRUCT_END -> Unit
                TYPE_STRING1 -> {
                    ensureRemaining(1)
                    val len = readUnsignedByte()
                    advance(len)
                }
                TYPE_STRING4 -> {
                    val len = readRawInt32()
                    if (len < 0 || len > remaining) {
                        throw IllegalArgumentException("Invalid Tars STRING4 length to skip: $len")
                    }
                    advance(len)
                }
                TYPE_SIMPLE_LIST -> {
                    val elemHead = readHead()
                    if (elemHead.type != TYPE_BYTE && elemHead.type != TYPE_ZERO_TAG) {
                        throw IllegalArgumentException("Unsupported Tars SIMPLE_LIST element type: ${elemHead.type}")
                    }
                    val byteLen = readImmediateSize(maxAllowed = remaining)
                    advance(byteLen)
                }
                TYPE_MAP -> {
                    val pairCount = readImmediateSize(maxAllowed = remaining / 2)
                    repeat(pairCount * 2) {
                        val h = readHead()
                        skipField(h.type)
                    }
                }
                TYPE_LIST -> {
                    val count = readImmediateSize(maxAllowed = remaining)
                    repeat(count) {
                        val h = readHead()
                        skipField(h.type)
                    }
                }
                TYPE_STRUCT_BEGIN -> skipToStructEnd()
                else -> throw IllegalArgumentException("Unknown Tars field type: $type")
            }
        }

        fun skipToStructEnd() {
            while (position < limit) {
                val head = readHead()
                if (head.type == TYPE_STRUCT_END) {
                    return
                }
                skipField(head.type)
            }
        }

        fun readBoolean(tag: Int, default: Boolean = false): Boolean {
            val head = findTag(tag) ?: return default
            return readLongByType(head.type) != 0L
        }

        fun readByte(tag: Int, default: Byte = 0): Byte {
            val head = findTag(tag) ?: return default
            return readLongByType(head.type).toByte()
        }

        fun readShort(tag: Int, default: Short = 0): Short {
            val head = findTag(tag) ?: return default
            return readLongByType(head.type).toShort()
        }

        fun readInt(tag: Int, default: Int = 0): Int {
            val head = findTag(tag) ?: return default
            return readLongByType(head.type).toInt()
        }

        fun readLong(tag: Int, default: Long = 0L): Long {
            val head = findTag(tag) ?: return default
            return readLongByType(head.type)
        }

        fun readFloat(tag: Int, default: Float = 0f): Float {
            val head = findTag(tag) ?: return default
            return when (head.type) {
                TYPE_ZERO_TAG -> 0f
                TYPE_FLOAT -> Float.fromBits(readRawInt32())
                TYPE_DOUBLE -> Double.fromBits(readRawInt64()).toFloat()
                else -> throw IllegalArgumentException("Tars tag=$tag expected FLOAT, got type=${head.type}")
            }
        }

        fun readDouble(tag: Int, default: Double = 0.0): Double {
            val head = findTag(tag) ?: return default
            return when (head.type) {
                TYPE_ZERO_TAG -> 0.0
                TYPE_FLOAT -> Float.fromBits(readRawInt32()).toDouble()
                TYPE_DOUBLE -> Double.fromBits(readRawInt64())
                else -> throw IllegalArgumentException("Tars tag=$tag expected DOUBLE, got type=${head.type}")
            }
        }

        fun readString(tag: Int, default: String = ""): String {
            val head = findTag(tag) ?: return default
            return when (head.type) {
                TYPE_ZERO_TAG -> ""
                TYPE_STRING1 -> {
                    ensureRemaining(1)
                    val len = readUnsignedByte()
                    ensureRemaining(len)
                    val s = String(buf, position, len, Charsets.UTF_8)
                    position += len
                    s
                }
                TYPE_STRING4 -> {
                    val len = readRawInt32()
                    if (len < 0 || len > MAX_STRING_BYTES || len > remaining) {
                        throw IllegalArgumentException("Invalid Tars STRING4 length: $len")
                    }
                    val s = String(buf, position, len, Charsets.UTF_8)
                    position += len
                    s
                }
                else -> throw IllegalArgumentException("Tars tag=$tag expected STRING, got type=${head.type}")
            }
        }

        fun readBytes(tag: Int, default: ByteArray? = null): ByteArray? {
            val head = findTag(tag) ?: return default
            return when (head.type) {
                TYPE_ZERO_TAG -> ByteArray(0)
                TYPE_SIMPLE_LIST -> {
                    val elemHead = readHead()
                    if (elemHead.type != TYPE_BYTE && elemHead.type != TYPE_ZERO_TAG) {
                        throw IllegalArgumentException("Unsupported Tars SIMPLE_LIST element type: ${elemHead.type}")
                    }
                    val size = readImmediateSize(maxAllowed = remaining)
                    val out = buf.copyOfRange(position, position + size)
                    position += size
                    out
                }
                TYPE_LIST -> {
                    val size = readImmediateSize(maxAllowed = remaining)
                    val out = ByteArray(size)
                    for (i in 0 until size) {
                        out[i] = readImmediateLongAtTag(0).toByte()
                    }
                    out
                }
                else -> throw IllegalArgumentException("Tars tag=$tag expected SIMPLE_LIST/LIST, got type=${head.type}")
            }
        }

        fun <T> readList(tag: Int, elementReader: (Reader) -> T): List<T> {
            val head = findTag(tag) ?: return emptyList()
            if (head.type != TYPE_LIST) {
                throw IllegalArgumentException("Tars tag=$tag expected LIST, got type=${head.type}")
            }
            val count = readImmediateSize(maxAllowed = remaining)
            if (count == 0) return emptyList()
            val result = ArrayList<T>(count)
            repeat(count) {
                result.add(elementReader(this))
            }
            return result
        }

        fun readStringList(tag: Int): List<String> =
            readList(tag) { r -> r.readString(0) }

        fun readLongList(tag: Int): List<Long> =
            readList(tag) { r -> r.readLong(0) }

        fun <K, V> readMap(
            tag: Int,
            keyReader: (Reader) -> K,
            valueReader: (Reader) -> V
        ): Map<K, V> {
            val head = findTag(tag) ?: return emptyMap()
            if (head.type != TYPE_MAP) {
                throw IllegalArgumentException("Tars tag=$tag expected MAP, got type=${head.type}")
            }
            val count = readImmediateSize(maxAllowed = remaining / 2)
            if (count == 0) return emptyMap()
            val result = LinkedHashMap<K, V>(count)
            repeat(count) {
                val k = keyReader(this)
                val v = valueReader(this)
                result[k] = v
            }
            return result
        }

        fun readStringMap(tag: Int): Map<String, String> =
            readMap(
                tag = tag,
                keyReader = { r -> r.readString(0) },
                valueReader = { r -> r.readString(1) }
            )

        fun readBytesMap(tag: Int): Map<String, ByteArray> =
            readMap(
                tag = tag,
                keyReader = { r -> r.readString(0) },
                valueReader = { r -> r.readBytes(1) ?: ByteArray(0) }
            )

        /**
         * Enters a nested struct at [tag], invokes [block], and guarantees all remaining unread
         * fields inside that struct plus its [TYPE_STRUCT_END] terminator are consumed so outer
         * field tags are never misaligned.
         */
        fun <T> readStruct(tag: Int, block: (Reader) -> T): T? {
            val head = findTag(tag) ?: return null
            if (head.type != TYPE_STRUCT_BEGIN) {
                throw IllegalArgumentException("Tars tag=$tag expected STRUCT_BEGIN, got type=${head.type}")
            }
            val result = block(this)
            skipToStructEnd()
            return result
        }

        private fun readImmediateSize(maxAllowed: Int): Int {
            val size = readImmediateLongAtTag(0)
            if (size < 0L || size > maxAllowed.toLong()) {
                throw IllegalArgumentException("Invalid Tars container size: $size (maxAllowed=$maxAllowed)")
            }
            return size.toInt()
        }

        private fun readImmediateLongAtTag(expectedTag: Int): Long {
            val head = readHead()
            if (head.tag != expectedTag) {
                throw IllegalArgumentException("Expected immediate Tars tag=$expectedTag, got tag=${head.tag}")
            }
            return readLongByType(head.type)
        }

        private fun readLongByType(type: Int): Long = when (type) {
            TYPE_ZERO_TAG -> 0L
            TYPE_BYTE -> {
                ensureRemaining(1)
                buf[position++].toLong()
            }
            TYPE_SHORT -> {
                ensureRemaining(2)
                val hi = readUnsignedByte()
                val lo = readUnsignedByte()
                ((hi shl 8) or lo).toShort().toLong()
            }
            TYPE_INT -> readRawInt32().toLong()
            TYPE_LONG -> readRawInt64()
            else -> throw IllegalArgumentException("Expected Tars integer type, got type=$type")
        }

        private fun readUnsignedByte(): Int = buf[position++].toInt() and 0xFF

        private fun readRawInt32(): Int {
            ensureRemaining(4)
            val b0 = readUnsignedByte()
            val b1 = readUnsignedByte()
            val b2 = readUnsignedByte()
            val b3 = readUnsignedByte()
            return (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
        }

        private fun readRawInt64(): Long {
            ensureRemaining(8)
            var v = 0L
            repeat(8) {
                v = (v shl 8) or (readUnsignedByte().toLong() and 0xFFL)
            }
            return v
        }

        private fun ensureRemaining(needed: Int) {
            if (needed < 0 || position + needed > limit) {
                throw IndexOutOfBoundsException(
                    "Tars buffer underflow: needed=$needed, position=$position, limit=$limit"
                )
            }
        }

        private fun advance(bytes: Int) {
            ensureRemaining(bytes)
            position += bytes
        }
    }
}
