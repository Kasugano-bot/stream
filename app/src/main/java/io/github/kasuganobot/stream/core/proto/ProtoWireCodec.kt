package io.github.kasuganobot.stream.core.proto

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.GZIPInputStream

/**
 * Zero-dependency, zero-reflection, bounds-safe Protobuf binary wire codec shared by
 * Douyin (`PushFrame` / `Response` / `WebcastChatMessage`) and Kuaishou (`SocketMessage` /
 * `CSWebEnterRoom` / `SCWebFeedPush`).
 *
 * Uses zero-copy sub-slices ([ProtoWireReader.readSlice]) and direct UTF-8 range decoding
 * ([ProtoWireReader.readString]) so high-density live danmaku streams incur minimal GC pressure.
 */
object ProtoWireCodec {
    const val WIRE_VARINT = 0
    const val WIRE_FIXED64 = 1
    const val WIRE_LENGTH_DELIMITED = 2
    const val WIRE_START_GROUP = 3
    const val WIRE_END_GROUP = 4
    const val WIRE_FIXED32 = 5

    const val MAX_SAFE_DECOMPRESSED_BYTES = 8 * 1024 * 1024 // 8 MiB bomb guard

    fun makeTag(fieldNumber: Int, wireType: Int): Int {
        require(fieldNumber > 0) { "Protobuf fieldNumber must be > 0, got $fieldNumber" }
        return (fieldNumber shl 3) or (wireType and 0x07)
    }

    fun isGzipPayload(bytes: ByteArray): Boolean =
        bytes.size >= 2 && bytes[0] == 0x1F.toByte() && bytes[1] == 0x8B.toByte()

    /**
     * Bounded GZIP decompression with strict [maxOutputBytes] cap to prevent zip-bomb OOMs.
     */
    fun gunzipBounded(
        compressed: ByteArray,
        maxOutputBytes: Int = MAX_SAFE_DECOMPRESSED_BYTES
    ): ByteArray {
        if (compressed.isEmpty()) return ByteArray(0)
        GZIPInputStream(ByteArrayInputStream(compressed)).use { gis ->
            val out = ByteArrayOutputStream(minOf(compressed.size * 3, 65536).coerceAtLeast(256))
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = gis.read(buf)
                if (n < 0) break
                total += n
                if (total > maxOutputBytes) {
                    throw IOException("GZIP payload exceeded maxOutputBytes ($maxOutputBytes)")
                }
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }
}

class ProtoWireReader(
    private val data: ByteArray,
    private val start: Int = 0,
    private val end: Int = data.size
) {
    init {
        require(start >= 0 && end <= data.size && start <= end) {
            "Invalid slice bounds [$start, $end) for array of size ${data.size}"
        }
    }

    private var pos: Int = start

    var currentFieldNumber: Int = 0
        private set

    var currentWireType: Int = 0
        private set

    val position: Int get() = pos
    val remaining: Int get() = end - pos

    fun hasRemaining(): Boolean = pos < end

    /**
     * Reads the next field tag and populates [currentFieldNumber] and [currentWireType].
     * Returns `0` when the reader reaches the end of the slice.
     */
    fun nextField(): Int {
        if (pos >= end) {
            currentFieldNumber = 0
            currentWireType = 0
            return 0
        }
        val rawTag = readVarint32Unsigned()
        if (rawTag == 0) {
            throw IOException("Invalid zero tag in Protobuf stream at offset $pos")
        }
        val fieldNo = rawTag ushr 3
        if (fieldNo == 0) {
            throw IOException("Invalid zero field number in Protobuf stream at offset $pos")
        }
        currentFieldNumber = fieldNo
        currentWireType = rawTag and 0x07
        return rawTag
    }

    fun readVarint(): Long {
        var result = 0L
        var shift = 0
        while (shift < 64) {
            if (pos >= end) {
                throw IOException("Truncated varint in Protobuf stream")
            }
            val b = data[pos++].toInt()
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) {
                return result
            }
            shift += 7
        }
        throw IOException("Malformed varint (> 10 bytes) in Protobuf stream")
    }

    private fun readVarint32Unsigned(): Int {
        val v = readVarint()
        if ((v and -0x1_0000_0000L) != 0L) {
            // Any tag with non-zero upper 32 bits (negative or > 0xFFFF_FFFF) is invalid in protobuf
            throw IOException("Overflowing 32-bit tag varint: $v")
        }
        return v.toInt()
    }

    fun readInt32(): Int = readVarint().toInt()

    fun readUInt32(): Long = readVarint() and 0xFFFF_FFFFL

    fun readBool(): Boolean = readVarint() != 0L

    fun readFixed32(): Int {
        if (end - pos < 4) {
            throw IOException("Truncated fixed32 in Protobuf stream")
        }
        val p = pos
        pos += 4
        return (data[p].toInt() and 0xFF) or
            ((data[p + 1].toInt() and 0xFF) shl 8) or
            ((data[p + 2].toInt() and 0xFF) shl 16) or
            ((data[p + 3].toInt() and 0xFF) shl 24)
    }

    fun readFixed64(): Long {
        if (end - pos < 8) {
            throw IOException("Truncated fixed64 in Protobuf stream")
        }
        val p = pos
        pos += 8
        return (data[p].toLong() and 0xFFL) or
            ((data[p + 1].toLong() and 0xFFL) shl 8) or
            ((data[p + 2].toLong() and 0xFFL) shl 16) or
            ((data[p + 3].toLong() and 0xFFL) shl 24) or
            ((data[p + 4].toLong() and 0xFFL) shl 32) or
            ((data[p + 5].toLong() and 0xFFL) shl 40) or
            ((data[p + 6].toLong() and 0xFFL) shl 48) or
            ((data[p + 7].toLong() and 0xFFL) shl 56)
    }

    private fun consumeLengthDelimitedRange(): IntRange {
        val rawLen = readVarint()
        if (rawLen < 0L || rawLen > (end - pos).toLong()) {
            throw IOException("Invalid length-delimited size $rawLen (remaining=${end - pos})")
        }
        val len = rawLen.toInt()
        val sliceStart = pos
        pos += len
        return sliceStart until (sliceStart + len)
    }

    /**
     * Returns a zero-copy [ProtoWireReader] bounded to the nested length-delimited message.
     */
    fun readSlice(): ProtoWireReader {
        val range = consumeLengthDelimitedRange()
        return ProtoWireReader(data, range.first, range.last + 1)
    }

    fun readBytes(): ByteArray {
        val range = consumeLengthDelimitedRange()
        val len = range.last - range.first + 1
        if (len <= 0) return ByteArray(0)
        return data.copyOfRange(range.first, range.last + 1)
    }

    fun readString(): String {
        val range = consumeLengthDelimitedRange()
        val len = range.last - range.first + 1
        if (len <= 0) return ""
        return String(data, range.first, len, Charsets.UTF_8)
    }

    fun skipField(wireType: Int = currentWireType, groupDepth: Int = 0) {
        when (wireType) {
            ProtoWireCodec.WIRE_VARINT -> {
                val _ = readVarint()
            }
            ProtoWireCodec.WIRE_FIXED64 -> {
                if (end - pos < 8) throw IOException("Truncated fixed64 skip")
                pos += 8
            }
            ProtoWireCodec.WIRE_LENGTH_DELIMITED -> {
                val _ = consumeLengthDelimitedRange()
            }
            ProtoWireCodec.WIRE_START_GROUP -> {
                if (groupDepth >= 16) {
                    throw IOException("Protobuf group nesting depth exceeded limit")
                }
                val expectedField = currentFieldNumber
                while (true) {
                    val tag = nextField()
                    if (tag == 0) {
                        throw IOException("Unclosed Protobuf group for field $expectedField")
                    }
                    if (currentWireType == ProtoWireCodec.WIRE_END_GROUP) {
                        if (currentFieldNumber != expectedField) {
                            throw IOException("Mismatched Protobuf end-group field $currentFieldNumber != $expectedField")
                        }
                        break
                    }
                    skipField(currentWireType, groupDepth + 1)
                }
            }
            ProtoWireCodec.WIRE_END_GROUP -> {
                throw IOException("Unexpected top-level WIRE_END_GROUP")
            }
            ProtoWireCodec.WIRE_FIXED32 -> {
                if (end - pos < 4) throw IOException("Truncated fixed32 skip")
                pos += 4
            }
            else -> throw IOException("Unknown Protobuf wire type: $wireType")
        }
    }
}

class ProtoWireWriter(initialCapacity: Int = 64) {
    private var buf = ByteArray(initialCapacity.coerceAtLeast(16))
    private var size = 0

    private fun ensureCapacity(extra: Int) {
        val needed = size + extra
        if (needed <= buf.size) return
        var newCap = buf.size.coerceAtLeast(16)
        while (newCap < needed) {
            newCap = newCap shl 1
        }
        buf = buf.copyOf(newCap)
    }

    fun writeRawByte(b: Int) {
        ensureCapacity(1)
        buf[size++] = b.toByte()
    }

    fun writeRawBytes(src: ByteArray, offset: Int = 0, length: Int = src.size - offset) {
        if (length <= 0) return
        ensureCapacity(length)
        System.arraycopy(src, offset, buf, size, length)
        size += length
    }

    fun writeTag(fieldNumber: Int, wireType: Int) {
        writeVarint(ProtoWireCodec.makeTag(fieldNumber, wireType).toLong() and 0xFFFF_FFFFL)
    }

    fun writeVarint(value: Long) {
        ensureCapacity(10)
        var v = value
        while ((v and -0x80L) != 0L) {
            buf[size++] = ((v.toInt() and 0x7F) or 0x80).toByte()
            v = v ushr 7
        }
        buf[size++] = (v.toInt() and 0x7F).toByte()
    }

    fun writeFixed32(value: Int) {
        ensureCapacity(4)
        buf[size++] = (value and 0xFF).toByte()
        buf[size++] = ((value ushr 8) and 0xFF).toByte()
        buf[size++] = ((value ushr 16) and 0xFF).toByte()
        buf[size++] = ((value ushr 24) and 0xFF).toByte()
    }

    fun writeFixed64(value: Long) {
        ensureCapacity(8)
        for (i in 0 until 8) {
            buf[size++] = ((value ushr (i * 8)) and 0xFFL).toByte()
        }
    }

    fun writeVarintField(fieldNumber: Int, value: Long, includeDefault: Boolean = false) {
        if (!includeDefault && value == 0L) return
        writeTag(fieldNumber, ProtoWireCodec.WIRE_VARINT)
        writeVarint(value)
    }

    fun writeInt32Field(fieldNumber: Int, value: Int, includeDefault: Boolean = false) {
        if (!includeDefault && value == 0) return
        writeTag(fieldNumber, ProtoWireCodec.WIRE_VARINT)
        // Proto3 int32 negative values sign-extend to 10-byte varint
        writeVarint(value.toLong())
    }

    fun writeUInt32Field(fieldNumber: Int, value: Int, includeDefault: Boolean = false) {
        if (!includeDefault && value == 0) return
        writeTag(fieldNumber, ProtoWireCodec.WIRE_VARINT)
        writeVarint(value.toLong() and 0xFFFF_FFFFL)
    }

    fun writeBoolField(fieldNumber: Int, value: Boolean, includeDefault: Boolean = false) {
        if (!includeDefault && !value) return
        writeTag(fieldNumber, ProtoWireCodec.WIRE_VARINT)
        writeRawByte(if (value) 1 else 0)
    }

    fun writeBytesField(fieldNumber: Int, bytes: ByteArray, includeDefault: Boolean = false) {
        if (!includeDefault && bytes.isEmpty()) return
        writeTag(fieldNumber, ProtoWireCodec.WIRE_LENGTH_DELIMITED)
        writeVarint(bytes.size.toLong())
        writeRawBytes(bytes)
    }

    fun writeStringField(fieldNumber: Int, value: String, includeDefault: Boolean = false) {
        if (!includeDefault && value.isEmpty()) return
        val utf8 = value.toByteArray(Charsets.UTF_8)
        writeTag(fieldNumber, ProtoWireCodec.WIRE_LENGTH_DELIMITED)
        writeVarint(utf8.size.toLong())
        writeRawBytes(utf8)
    }

    fun writeMessageField(
        fieldNumber: Int,
        includeEmpty: Boolean = false,
        block: (ProtoWireWriter) -> Unit
    ) {
        val child = ProtoWireWriter(48)
        block(child)
        if (!includeEmpty && child.byteSize == 0) return
        writeTag(fieldNumber, ProtoWireCodec.WIRE_LENGTH_DELIMITED)
        writeVarint(child.byteSize.toLong())
        writeRawBytes(child.buf, 0, child.byteSize)
    }

    val byteSize: Int get() = size

    fun toByteArray(): ByteArray = buf.copyOf(size)
}
