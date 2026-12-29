package io.github.kasuganobot.stream.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DefaultNetworkMonitor23Test {
    private class Fixture {
        var active: String? = null
        val connected = mutableMapOf<String, Boolean>()
        val events = mutableListOf<String>()
        val defaultNetwork = DefaultNetworkValidation<String>()
        val period get() = defaultNetwork.validated.value
        var reads = 0
        var queryFails = false
        val monitor = DefaultNetworkMonitor23<String, Boolean>(
            activeNetwork = {
                reads++
                if (queryFails) throw SecurityException()
                active
            },
            capabilities = { connected[it] },
            onAvailable = {
                events.add("available:$it")
                defaultNetwork.available(it)
            },
            onCapabilitiesChanged = { network, validated ->
                events.add("capabilities:$network:$validated")
                defaultNetwork.update(network, validated)
            },
            onLost = {
                events.add("lost:$it")
                defaultNetwork.lost(it)
            }
        )
    }

    @Test
    fun onlyTheActiveRouteCanOpenOrCloseAValidationPeriod() = with(Fixture()) {
        connected["ethernet"] = true
        monitor.refresh()
        assertTrue(events.isEmpty())
        active = "wifi"
        connected["wifi"] = false
        monitor.refresh()
        assertNull(period)
        connected["wifi"] = true
        monitor.refresh()
        val first = period
        assertNotNull(first)
        connected.remove("ethernet")
        monitor.refresh()
        assertSame(first, period)
        assertEquals(listOf("available:wifi", "capabilities:wifi:false", "capabilities:wifi:true"), events)

        connected["wifi"] = false
        monitor.refresh()
        assertNull(period)
        connected["wifi"] = true
        monitor.refresh()
        assertNotSame(first, period)
        assertNotNull(period)
    }

    @Test
    fun switchingBetweenAlreadyConnectedDefaultsReplaysCapabilitiesEvenWhenEqual() = with(Fixture()) {
        connected["wifi"] = true
        connected["ethernet"] = true
        active = "wifi"
        monitor.refresh()
        val first = period
        active = "ethernet"
        monitor.refresh()
        val second = period
        assertNotNull(second)
        assertNotSame(first, second)
        connected.remove("wifi")
        monitor.refresh()
        assertSame(second, period)
        assertEquals(
            listOf("available:wifi", "capabilities:wifi:true", "available:ethernet", "capabilities:ethernet:true"),
            events
        )
        active = null
        monitor.refresh()
        monitor.refresh()
        assertNull(period)
        assertEquals(1, events.count { it == "lost:ethernet" })
    }

    @Test
    fun missingCapabilitiesClearAStaleRouteAndAReadFailureDoesNotFabricateAnOutage() = with(Fixture()) {
        active = "vpn"
        connected["vpn"] = true
        monitor.refresh()
        val first = period
        queryFails = true
        monitor.refresh()
        assertSame(first, period)
        queryFails = false
        connected.clear()
        monitor.refresh()
        assertNull(period)
        connected["vpn"] = true
        monitor.refresh()
        assertNotNull(period)
        assertNotSame(first, period)
    }

    @Test
    fun releaseDetachesEachSuccessfulListenerOnceAndDropsLateNotifications() = with(Fixture()) {
        val removals = mutableListOf<String>()
        monitor.listen({ throw SecurityException() }, { removals.add("never registered") })
        monitor.listen({}, {
            removals.add("receiver")
            throw IllegalArgumentException("already removed")
        })
        monitor.listen({}, { removals.add("callback") })
        active = "wifi"
        connected["wifi"] = true
        monitor.refresh()
        assertNotNull(period)
        monitor.close()
        defaultNetwork.clear()
        monitor.close()
        monitor.refresh()
        assertEquals(listOf("receiver", "callback"), removals)
        assertEquals(1, reads)
        assertNull(period)
    }
}
