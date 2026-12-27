package io.github.kasuganobot.stream.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DefaultNetworkValidationTest {
    @Test
    fun revalidationStartsANewPeriodAndAnOldCallbackCannotValidateTheNewDefault() {
        val networks = DefaultNetworkValidation<String>()
        val state = networks.validated
        networks.available("wifi")
        assertTrue(networks.update("wifi", true))
        val first = state.value
        assertNotNull(first)
        networks.available("wifi")
        assertFalse(networks.update("wifi", true))
        assertSame(first, state.value)
        assertTrue(networks.update("wifi", false))
        assertNull(state.value)
        assertTrue(networks.update("wifi", true))
        assertNotSame(first, state.value)
        networks.available("cellular")
        assertNull(state.value)
        assertFalse(networks.update("wifi", true))
        assertNull(state.value)
        assertTrue(networks.update("cellular", true))
        val second = state.value
        networks.lost("wifi")
        assertSame(second, state.value)
        networks.lost("cellular")
        assertNull(state.value)
        assertFalse(networks.update("cellular", true))
        networks.available("wifi")
        assertTrue(networks.update("wifi", true))
        networks.clear()
        assertNull(state.value)
    }
}
