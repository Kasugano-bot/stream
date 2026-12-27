package io.github.kasuganobot.stream.core.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress

class OfflineRegionsTest {
    private fun lookup(ip: String) = OfflineRegions.lookup(InetAddress.getByName(ip)) {
        val path = "src/main/assets/regions.psip"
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
    fun privateAndMappedAddressesAvoidGuessesAndCorruptDataDoesNotBreakPlayback() {
        for (ip in listOf("10.1.2.3", "192.168.1.1", "198.18.0.1", "fdff::1", "::1")) {
            val region = OfflineRegions.lookup(InetAddress.getByName(ip)) { error("Unexpected file access") }
            assertTrue(checkNotNull(region).network.isBlank())
        }
        assertNull(lookup("2c10::"))
        assertNull(OfflineRegions.lookup(InetAddress.getByName("1.0.1.0")) { byteArrayOf(1).inputStream() })
    }
}
