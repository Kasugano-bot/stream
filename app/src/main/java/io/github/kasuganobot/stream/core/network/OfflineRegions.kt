package io.github.kasuganobot.stream.core.network

import java.io.DataInputStream
import java.io.InputStream
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.Locale
import java.util.zip.InflaterInputStream

internal data class IpRegion(val place: String, val network: String)

/** Read the directory and just two compressed blocks. No hostname resolution or web service. */
internal object OfflineRegions {
    private const val DIRECTORY_HEADER = 16
    private const val RECORDS_PER_LABEL_BLOCK = 256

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
        require(input.readInt() == 0x50534931) // PSI1
        val v4Count = input.readInt()
        val v6Count = input.readInt()
        val labelCount = input.readInt()
        require(v4Count in 1..4096 && v6Count in 1..4096 && labelCount in 1..8192)
        val v6Offset = v4Count * 12
        val labelOffset = v6Offset + v6Count * 24
        val index = ByteArray(labelOffset + labelCount * 8)
        input.readFully(index)
        val directory = ByteBuffer.wrap(index)
        var position = DIRECTORY_HEADER + index.size
        fun block(at: Int): DataInputStream {
            val start = directory.getInt(at)
            val length = directory.getInt(at + 4)
            require(start >= position && length in 1..262144 && start <= Int.MAX_VALUE - length)
            val distance = start - position
            require(input.skipBytes(distance) == distance)
            val bytes = ByteArray(length)
            input.readFully(bytes)
            position = start + length
            return DataInputStream(InflaterInputStream(bytes.inputStream()))
        }

        val base = if (key.size == 4) 0 else v6Offset
        val stride = key.size + 8
        var low = 0
        var high = if (key.size == 4) v4Count else v6Count
        while (low + 1 < high) {
            val mid = (low + high) ushr 1
            if (compare(index, base + mid * stride, key) <= 0) low = mid else high = mid
        }
        val id = block(base + low * stride + key.size).use { ranges ->
            val count = ranges.readUnsignedShort()
            require(count in 1..4096)
            val current = ByteArray(key.size)
            var row = -1
            for (i in 0 until count) {
                val tag = ranges.readUnsignedByte()
                val prefix = tag ushr 4
                val length = (tag and 15) + 1
                require(prefix + length <= key.size)
                ranges.readFully(current, prefix, length)
                current.fill(0, prefix + length)
                if (compare(current, 0, key) <= 0) row = i
            }
            require(row >= 0 && ranges.skipBytes(row * 3) == row * 3)
            (ranges.readUnsignedByte() shl 16) or ranges.readUnsignedShort()
        }
        val labelBlock = id / RECORDS_PER_LABEL_BLOCK
        if (labelBlock >= labelCount) return null
        val label = block(labelOffset + labelBlock * 8).use {
            it.bufferedReader().lineSequence().elementAtOrNull(id % RECORDS_PER_LABEL_BLOCK)
        } ?: return null
        val fields = label.split('|')
        if (fields.size != 4 || fields[0].isEmpty()) return null
        val (iso, province, city, network) = fields
        val country = Locale.Builder().setRegion(iso).build().getDisplayCountry(Locale.SIMPLIFIED_CHINESE)
        val place = listOf(country, province, city).filter(String::isNotBlank).distinct().joinToString(" · ")
        return IpRegion(place, network)
    }

    private fun compare(left: ByteArray, offset: Int, right: ByteArray): Int {
        for (i in right.indices) {
            val diff = (left[offset + i].toInt() and 255) - (right[i].toInt() and 255)
            if (diff != 0) return diff
        }
        return 0
    }
}
