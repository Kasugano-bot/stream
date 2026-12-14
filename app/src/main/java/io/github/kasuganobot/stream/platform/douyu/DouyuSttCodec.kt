package io.github.kasuganobot.stream.platform.douyu

import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Douyu STT (Serialization-Text-Transport) Binary Frame & Key-Value Codec.
 *
 * Frame layout (Little-Endian):
 * ```
 * [0..3]   uint32 LE : packetLength = utf8Body.size + 9  (excludes these first 4 bytes)
 * [4..7]   uint32 LE : packetLength (repeated)
 * [8..9]   uint16 LE : msgType (689 = client->server, 690 = server->client)
 * [10]     uint8     : encrypt (0)
 * [11]     uint8     : reserved (0)
 * [12..N-2] bytes    : UTF-8 STT payload ("k1@=v1/k2@=v2/")
 * [N-1]    uint8     : 0x00 NUL terminator
 * ```
 * Total frame byte size = `utf8Body.size + 13`.
 */
object DouyuSttCodec {
    const val CLIENT_MSG_TYPE: Short = 689
    const val SERVER_MSG_TYPE: Short = 690
    const val MIN_PACKET_LENGTH: Int = 9
    const val MAX_PACKET_LENGTH: Int = 256 * 1024
    const val DEFAULT_COLOR_RGB: Int = 0xFFFFFF

    /**
     * Official Douyu 7-color danmaku palette (`col` 1..7), defaulting to white (`#FFFFFF`).
     */
    val COLOR_PALETTE: Map<Int, Int> = mapOf(
        1 to 0xFF2E2E, // Red      (#FF2E2E)
        2 to 0x00CCFF, // Cyan     (#00CCFF)
        3 to 0x66FF00, // Green    (#66FF00)
        4 to 0xFF6600, // Orange   (#FF6600)
        5 to 0xCC00FF, // Purple   (#CC00FF)
        6 to 0xF6447F, // Rose     (#F6447F)
        7 to 0xFF84F6  // Pink     (#FF84F6)
    )

    /**
     * Escapes an STT field key or value: `@` -> `@A` first, then `/` -> `@S`.
     */
    fun escape(value: String): String =
        value.replace("@", "@A").replace("/", "@S")

    /**
     * Unescapes an STT field key or value: MUST replace `@S` -> `/` BEFORE `@A` -> `@`
     * so literal `@S` (encoded as `@AS`) unescapes back to `@S` instead of `/`.
     */
    fun unescape(value: String): String =
        value.replace("@S", "/").replace("@A", "@")

    /**
     * Encodes an STT text message into a Little-Endian binary frame using exact UTF-8 byte length.
     */
    fun encodePacket(body: String, msgType: Short = CLIENT_MSG_TYPE): ByteArray {
        val utf8Body = body.toByteArray(Charsets.UTF_8)
        val packetLen = utf8Body.size + 9
        val buffer = ByteBuffer.allocate(utf8Body.size + 13).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(packetLen)
        buffer.putInt(packetLen)
        buffer.putShort(msgType)
        buffer.put(0)
        buffer.put(0)
        buffer.put(utf8Body)
        buffer.put(0)
        return buffer.array()
    }

    /**
     * Reads exactly one framed STT packet from a streaming TCP [InputStream].
     *
     * @return Decoded UTF-8 STT body string (without 12-byte header or trailing NUL),
     *         or `null` if clean EOF occurs before the first length byte.
     */
    fun readPacket(input: InputStream): String? {
        val lenHeader = ByteArray(4)
        val firstByte = input.read()
        if (firstByte == -1) return null
        lenHeader[0] = firstByte.toByte()
        readFully(input, lenHeader, offset = 1, length = 3)

        val packetLen = ByteBuffer.wrap(lenHeader).order(ByteOrder.LITTLE_ENDIAN).int
        if (packetLen < MIN_PACKET_LENGTH || packetLen > MAX_PACKET_LENGTH) {
            throw IOException("Invalid Douyu STT packet length: $packetLen")
        }

        val rest = ByteArray(packetLen)
        readFully(input, rest, offset = 0, length = packetLen)

        // Subheader inside `rest`: [0..3] repeated length, [4..5] msgType, [6] enc, [7] reserved
        val bodyStart = 8
        var bodyEnd = packetLen
        while (bodyEnd > bodyStart && rest[bodyEnd - 1] == 0.toByte()) {
            bodyEnd--
        }
        return String(rest, bodyStart, bodyEnd - bodyStart, Charsets.UTF_8)
    }

    /**
     * Unframes one or more concatenated STT binary packets from a single [ByteArray]
     * (handles TCP coalescing as well as multi-packet WebSocket binary frames).
     */
    fun decodeAllPackets(bytes: ByteArray): List<String> {
        if (bytes.isEmpty()) return emptyList()
        val input = ByteArrayInputStream(bytes)
        val packets = ArrayList<String>(4)
        while (true) {
            val packet = readPacket(input) ?: break
            packets.add(packet)
        }
        return packets
    }

    /**
     * Parses top-level `"k1@=v1/k2@=v2/"` STT payload into an unescaped [Map].
     */
    fun parseMap(sttBody: String): Map<String, String> {
        if (sttBody.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, String>(16)
        for (segment in sttBody.split('/')) {
            if (segment.isEmpty()) continue
            val sepIdx = segment.indexOf("@=")
            if (sepIdx <= 0) continue
            val rawKey = segment.substring(0, sepIdx)
            val rawValue = segment.substring(sepIdx + 2)
            result[unescape(rawKey)] = unescape(rawValue)
        }
        return result
    }

    /**
     * Maps Douyu `col` palette index (`1..7`) to 24-bit RGB integer (`0xRRGGBB`),
     * defaulting to `#FFFFFF` (`0xFFFFFF`). Never maps `0` or unknown indices to black.
     */
    fun mapColorRgb(colRaw: String?): Int {
        val trimmed = colRaw?.trim().orEmpty()
        if (trimmed.isEmpty()) return DEFAULT_COLOR_RGB
        val col = trimmed.toIntOrNull() ?: return DEFAULT_COLOR_RGB
        return mapColorRgb(col)
    }

    fun mapColorRgb(col: Int): Int {
        if (col <= 0) return DEFAULT_COLOR_RGB
        COLOR_PALETTE[col]?.let { return it }
        if (col in 0x010000..0xFFFFFF) return col
        return DEFAULT_COLOR_RGB
    }

    private fun readFully(input: InputStream, target: ByteArray, offset: Int, length: Int) {
        var totalRead = 0
        while (totalRead < length) {
            val read = input.read(target, offset + totalRead, length - totalRead)
            if (read == -1) {
                throw EOFException(
                    "Unexpected EOF reading Douyu STT frame ($totalRead of $length bytes)"
                )
            }
            totalRead += read
        }
    }
}
