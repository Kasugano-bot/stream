package io.github.kasuganobot.stream.core.network

import java.io.DataInputStream
import java.io.InputStream
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.Locale
import java.util.zip.InflaterInputStream

internal data class IpRegion(val place: String, val network: String)

/** Read the directory and just one range block and two small dictionaries. No hostname resolution or web service. */
internal object OfflineRegions {
    private const val DIRECTORY_HEADER = 20
    private const val RECORDS_PER_LABEL_BLOCK = 512

    fun lookup(address: InetAddress, open: () -> InputStream): IpRegion? {
        if (address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress ||
            address.isAnyLocalAddress || address.isMulticastAddress
        ) return IpRegion("本地或保留地址", "")
        val key = address.address
        if (key.size == 16 && (key[0].toInt() and 0xfe) == 0xfc) return IpRegion("本地地址", "")
        if (key.size == 4 && (key[0].toInt() and 255) == 198 && (key[1].toInt() and 254) == 18) {
            return IpRegion("保留地址，可能由代理映射", "")
        }
        return try {
            DataInputStream(open()).use { read(it, key) }
        } catch (_: Exception) {
            // Diagnostics must never interrupt playback, even if the optional asset is missing.
            null
        }
    }

    private fun read(input: DataInputStream, key: ByteArray): IpRegion? {
        require(input.readInt() == 0x50534932) // PSI2
        val v4Count = input.readInt()
        val v6Count = input.readInt()
        val places = input.readInt()
        val networks = input.readInt()
        require(v4Count in 1..4096 && v6Count in 1..4096 && places in 1..128 && networks in 1..128)
        val v6Offset = v4Count * 12
        val placeOffset = v6Offset + v6Count * 24
        val networkOffset = placeOffset + places * 8
        val index = ByteArray(networkOffset + networks * 8)
        input.readFully(index)
        val directory = ByteBuffer.wrap(index)
        var position = DIRECTORY_HEADER + index.size
        fun block(at: Int): ByteArray {
            val start = directory.getInt(at)
            val length = directory.getInt(at + 4)
            require(start >= position && length in 5..262144 && start <= Int.MAX_VALUE - length)
            val distance = start - position
            require(input.skipBytes(distance) == distance)
            val size = input.readInt()
            require(size in 1..131072)
            val bytes = ByteArray(length - 4)
            input.readFully(bytes)
            position = start + length
            val raw = ByteArray(size)
            DataInputStream(InflaterInputStream(bytes.inputStream())).use {
                it.readFully(raw)
                require(it.read() == -1)
            }
            return raw
        }

        // Decode only the requested UTF-8 string, including a possible empty network.
        fun label(id: Int, offset: Int, count: Int): String {
            val page = id / RECORDS_PER_LABEL_BLOCK
            require(page < count)
            val raw = block(offset + page * 8)
            var remaining = id % RECORDS_PER_LABEL_BLOCK
            var start = 0
            for (i in raw.indices) {
                if (raw[i] != '\n'.code.toByte()) continue
                if (remaining-- == 0) return String(raw, start, i - start, Charsets.UTF_8)
                start = i + 1
            }
            error("Missing region label")
        }

        val base = if (key.size == 4) 0 else v6Offset
        val stride = key.size + 8
        var low = 0
        var high = if (key.size == 4) v4Count else v6Count
        while (low + 1 < high) {
            val mid = (low + high) ushr 1
            if (compare(index, base + mid * stride, key) <= 0) low = mid else high = mid
        }
        val entry = base + low * stride
        val ranges = block(entry + key.size)
        val data = ByteBuffer.wrap(ranges)
        val count = data.short.toInt()
        require(count in 1..4096)
        val ids = ranges.size - count * 4
        require(ids >= 2)
        val row = findRow(ranges, count, index.copyOfRange(entry, entry + key.size), key)
        val placeId = data.getShort(ids + row * 2).toInt() and 65535
        val fields = label(placeId, placeOffset, places).split('|')
        if (fields.size != 3 || fields[0].isEmpty()) return null
        val (iso, province, city) = fields
        val networkId = data.getShort(ids + (count + row) * 2).toInt() and 65535
        val network = label(networkId, networkOffset, networks)
        val country = Locale.Builder().setRegion(iso).build().getDisplayCountry(Locale.SIMPLIFIED_CHINESE)
        val place = listOf(country, province, city).filter(String::isNotBlank).distinct().joinToString(" · ")
        return IpRegion(place, network)
    }

    private fun findRow(ranges: ByteArray, count: Int, current: ByteArray, key: ByteArray): Int {
        require(compare(current, 0, key) <= 0)
        val ids = ranges.size - count * 4
        var cursor = 2
        for (row in 1 until count) {
            // The high nibble counts trailing zero bytes, the low nibble counts
            // significant bytes minus one. Add from the right with unsigned carry.
            val tag = ranges[cursor++].toInt() and 255
            val length = (tag and 15) + 1
            var dest = current.lastIndex - (tag ushr 4)
            require(length <= dest + 1 && cursor + length <= ids && ranges[cursor] != 0.toByte())
            var carry = 0
            for (i in cursor + length - 1 downTo cursor) {
                val sum = (current[dest].toInt() and 255) + (ranges[i].toInt() and 255) + carry
                current[dest--] = sum.toByte()
                carry = sum ushr 8
            }
            while (carry != 0) {
                require(dest >= 0)
                val sum = (current[dest].toInt() and 255) + carry
                current[dest--] = sum.toByte()
                carry = sum ushr 8
            }
            if (compare(current, 0, key) > 0) return row - 1
            cursor += length
        }
        require(cursor == ids)
        return count - 1
    }

    private fun compare(left: ByteArray, offset: Int, right: ByteArray): Int {
        for (i in right.indices) {
            val diff = (left[offset + i].toInt() and 255) - (right[i].toInt() and 255)
            if (diff != 0) return diff
        }
        return 0
    }
}
