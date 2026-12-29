package io.github.kasuganobot.stream.core.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress

class OfflineRegionsTest {
    private fun lookup(ip: String) = OfflineRegions.lookup(InetAddress.getByName(ip)) {
        val path = "src/phone/assets/regions.psip"
        listOf(File(path), File("app/$path")).first(File::isFile).inputStream()
    }

    @Test
    fun readsActualV4AndV6BlocksAtRangeBoundaries() {
        assertTrue(checkNotNull(lookup("1.0.0.255")).place.contains("Queensland"))
        assertEquals(IpRegion("中国 · 福建省 · 福州市", "中国电信"), lookup("1.0.1.0"))
        assertEquals(lookup("1.0.1.0"), lookup("1.0.3.255"))
        assertTrue(checkNotNull(lookup("2.148.163.0")).place.contains("Oslo"))
        assertEquals("深圳第一线通信", lookup("218.97.179.255")?.network)
        assertEquals("WIDE Project", lookup("2001:200::")?.network)
        assertTrue(checkNotNull(lookup("2001:569:10c:ffff:ffff:ffff:ffff:ffff")).place.contains("London"))
        assertTrue(checkNotNull(lookup("2001:569:10d::")).place.contains("Cambridge"))
        assertEquals("Akamai Technologies, Inc.", lookup("2a02:26f7:f6ee:a3d2::1")?.network)
    }

    @Test
    fun compactIndexHandlesUnsignedIdsEmptyNamesAndPageTransitions() {
        assertEquals("TOT Public Company Limited", lookup("1.0.128.0")?.network)
        assertEquals("", lookup("1.0.0.255")?.network)
        assertEquals(IpRegion("中国 · 北京市", "龙腾佳讯"), lookup("121.58.144.0"))
        assertEquals("", lookup("2001:678:120::")?.network)
        assertTrue(checkNotNull(lookup("2001:200:17a::")).place.contains("New York City"))
        assertTrue(checkNotNull(lookup("2001:569:108:ffff:ffff:ffff:ffff:ffff")).place.contains("Edmonton"))
        assertTrue(checkNotNull(lookup("2001:569:109::")).place.contains("London"))
    }

    @Test
    fun rejectsOversizedDirectoriesAndTruncatedPayloads() {
        val address = InetAddress.getByName("1.0.1.0")
        val directory = java.nio.ByteBuffer.allocate(20)
            .putInt(0x50534932).putInt(1).putInt(1).putInt(129).putInt(1).array()
        assertNull(OfflineRegions.lookup(address) { directory.inputStream() })
        val invalid = java.nio.ByteBuffer.allocate(76)
            .putInt(0x50534932).putInt(1).putInt(1).putInt(1).putInt(1)
            .putInt(0).putInt(72).putInt(128)
        invalid.putInt(72, Int.MAX_VALUE)
        assertNull(OfflineRegions.lookup(address) { invalid.array().inputStream() })
        invalid.putInt(72, 128)
        assertNull(OfflineRegions.lookup(address) { invalid.array().inputStream() })
    }

    @Test
    fun privateAndMappedAddressesAvoidGuessesAndCorruptDataDoesNotBreakPlayback() {
        for (ip in listOf("10.1.2.3", "192.168.1.1", "198.18.0.1", "fdff::1", "::1")) {
            val region = OfflineRegions.lookup(InetAddress.getByName(ip)) { error("Unexpected file access") }
            assertTrue(checkNotNull(region).network.isBlank())
        }
        assertNull(lookup("2c10::"))
        assertNull(OfflineRegions.lookup(InetAddress.getByName("1.0.1.0")) { byteArrayOf(1).inputStream() })
    }
}
