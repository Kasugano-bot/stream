package io.github.kasuganobot.stream.ui

import io.github.kasuganobot.stream.core.model.Platform
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationExitGuardTest {

    @Test
    fun isActiveSearchDestinationMatchesOnlyExactSearchRoute() {
        assertTrue(isActiveSearchDestination(PureStreamRoutes.SEARCH))
        assertTrue(isActiveSearchDestination("search"))

        // Main navigation tabs must never be treated as an active search destination
        for (tab in MainNavTab.entries) {
            assertFalse(
                "Tab route '${tab.route}' must not match search destination",
                isActiveSearchDestination(tab.route)
            )
        }

        // Room route pattern and concrete room routes must not match search destination
        assertFalse(isActiveSearchDestination(PureStreamRoutes.ROOM_PATTERN))
        for (platform in Platform.entries) {
            assertFalse(isActiveSearchDestination("room/${platform.id}/9999"))
        }

        // Null, empty, whitespace, case variants, and sub-paths must not match
        assertFalse(isActiveSearchDestination(null))
        assertFalse(isActiveSearchDestination(""))
        assertFalse(isActiveSearchDestination("   "))
        assertFalse(isActiveSearchDestination("Search"))
        assertFalse(isActiveSearchDestination("SEARCH"))
        assertFalse(isActiveSearchDestination("search/results"))
        assertFalse(isActiveSearchDestination("explore/search"))
    }

    @Test
    fun isActiveRoomDestinationMatchesRoomPatternAndConcretePlatformRoutesOnly() {
        // Navigation Compose NavDestination.route returns the registered route pattern
        assertTrue(isActiveRoomDestination(PureStreamRoutes.ROOM_PATTERN))

        // Concrete room routes across all 7 platforms (numeric, slug, and encoded share tokens)
        for (platform in Platform.entries) {
            assertTrue(
                "Concrete room route for ${platform.id} must match",
                isActiveRoomDestination("room/${platform.id}/10086")
            )
            assertTrue(
                "Encoded share-token room route for ${platform.id} must match",
                isActiveRoomDestination("room/${platform.id}/v.douyin.com%3Aabc123")
            )
        }

        // Main navigation tabs and search route must never be popped by room exit / PiP dismiss
        for (tab in MainNavTab.entries) {
            assertFalse(
                "Tab route '${tab.route}' must never match room destination",
                isActiveRoomDestination(tab.route)
            )
        }
        assertFalse(isActiveRoomDestination(PureStreamRoutes.SEARCH))

        // Null, empty, whitespace, and non-prefix lookalikes must not match
        assertFalse(isActiveRoomDestination(null))
        assertFalse(isActiveRoomDestination(""))
        assertFalse(isActiveRoomDestination("   "))
        assertFalse(isActiveRoomDestination("room"))
        assertFalse(isActiveRoomDestination("rooms/bilibili/6"))
        assertFalse(isActiveRoomDestination("Room/bilibili/6"))
        assertFalse(isActiveRoomDestination("explore/room/bilibili/6"))
    }

    @Test
    fun searchAndRoomDestinationGuardsAreMutuallyExclusiveAcrossAllRoutes() {
        val candidateRoutes = buildList {
            add(null)
            add("")
            add(PureStreamRoutes.SEARCH)
            add(PureStreamRoutes.ROOM_PATTERN)
            MainNavTab.entries.forEach { add(it.route) }
            Platform.entries.forEach { add("room/${it.id}/666") }
        }

        for (route in candidateRoutes) {
            assertFalse(
                "Route '$route' cannot simultaneously be both search and room destination",
                isActiveSearchDestination(route) && isActiveRoomDestination(route)
            )
        }
    }
}
