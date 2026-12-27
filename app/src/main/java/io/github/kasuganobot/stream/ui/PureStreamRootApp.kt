package io.github.kasuganobot.stream.ui

import android.net.Uri
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Category
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.outlined.Category
import androidx.compose.material.icons.outlined.Explore
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material3.Badge
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteDefaults
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteType
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.ThemeModePreference
import io.github.kasuganobot.stream.ui.screens.CategoriesScreen
import io.github.kasuganobot.stream.ui.screens.ExploreScreen
import io.github.kasuganobot.stream.ui.screens.FavoritesScreen
import io.github.kasuganobot.stream.ui.screens.LiveRoomScreen
import io.github.kasuganobot.stream.ui.screens.ProfileSettingsScreen
import io.github.kasuganobot.stream.ui.screens.SearchAndDirectJumpScreen
import io.github.kasuganobot.stream.ui.theme.PureStreamExpressiveTheme
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

enum class MainNavTab(
    val route: String,
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector
) {
    EXPLORE("explore", "发现", Icons.Filled.Explore, Icons.Outlined.Explore),
    FAVORITES("favorites", "关注", Icons.Filled.Favorite, Icons.Outlined.FavoriteBorder),
    CATEGORIES("categories", "分区", Icons.Filled.Category, Icons.Outlined.Category),
    PROFILE("profile", "我的", Icons.Filled.Person, Icons.Outlined.Person)
}

object PureStreamRoutes {
    const val SEARCH = "search"
    const val ROOM_PATTERN = "room/{platformId}/{roomId}"

    fun roomRoute(platform: Platform, roomId: String): String =
        "room/${platform.id}/${Uri.encode(roomId)}"
}

internal fun isActiveSearchDestination(currentRoute: String?): Boolean =
    currentRoute == PureStreamRoutes.SEARCH

internal fun isActiveRoomDestination(currentRoute: String?): Boolean =
    currentRoute?.startsWith("room/") == true

/**
 * Top-level Material 3 Expressive root composable for PureStream (`流光直播`).
 *
 * Mounts:
 * - [PureStreamExpressiveTheme] (`MotionScheme.expressive()`, Dynamic Color, Dark/Light, and `#000000` AMOLED Pure Black)
 * - Adaptive [NavigationSuiteScaffold] (`< 680.dp` bottom bar on phones, `>= 680.dp` side rail + 2-pane player on tablets/foldables)
 * - Predictive-Back finite scale/fade [NavHost] across all 6 screens.
 */
@Composable
fun PureStreamRootApp(
    bridge: StreamUiBridge
) {
    val themeConfigFlow = remember(bridge) {
        bridge.preferences
            .map { it.themeMode to it.dynamicColor }
            .distinctUntilChanged()
    }
    val (themeMode, dynamicColor) = themeConfigFlow.collectAsState(
        initial = remember(bridge) {
            bridge.preferences.snapshotMapped { it.themeMode to it.dynamicColor }
        }
    ).value

    val liveFollowedCountFlow = remember(bridge) {
        bridge.followedRooms
            .map { list -> list.count { it.status == LiveStatus.LIVE } }
            .distinctUntilChanged()
    }
    val liveFollowedCount by liveFollowedCountFlow.collectAsState(
        initial = remember(bridge) {
            bridge.followedRooms.snapshotMapped { list -> list.count { it.status == LiveStatus.LIVE } }
        }
    )

    val isInPiPFlow = remember(bridge) {
        bridge.liveRoomState.map { it.isInPictureInPicture }.distinctUntilChanged()
    }
    val isInPictureInPicture by isInPiPFlow.collectAsState(
        initial = remember(bridge) {
            bridge.liveRoomState.snapshotMapped { it.isInPictureInPicture }
        }
    )
    val updateState by bridge.updateState.collectAsState()
    val hasAuthAlertFlow = remember(bridge) {
        bridge.platformAuthHealth
            .map { healthMap ->
                Platform.loginSupportedEntries.any { healthMap[it]?.hasExpiredAlert == true }
            }
            .distinctUntilChanged()
    }
    val hasAuthAlert by hasAuthAlertFlow.collectAsState(
        initial = remember(bridge) {
            bridge.platformAuthHealth.snapshotMapped { healthMap ->
                Platform.loginSupportedEntries.any { healthMap[it]?.hasExpiredAlert == true }
            }
        }
    )

    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route.orEmpty()

    var isPlayerFullscreen by rememberSaveable { mutableStateOf(false) }
    var isRoomSideBySide by remember { mutableStateOf(false) }

    val isInRoomRoute = isActiveRoomDestination(currentRoute)
    val isInSearchRoute = isActiveSearchDestination(currentRoute)
    val hasUpdateBadge = updateState is UiUpdateState.Available || updateState is UiUpdateState.ReadyToInstall

    var wasInRoomRoute by remember { mutableStateOf(false) }
    LaunchedEffect(isInRoomRoute) {
        if (wasInRoomRoute && !isInRoomRoute) {
            isPlayerFullscreen = false
            bridge.closeLiveRoom()
        }
        wasInRoomRoute = isInRoomRoute
    }

    fun navigateToTab(tab: MainNavTab) {
        if (currentRoute == tab.route) return
        if (isInRoomRoute) {
            isPlayerFullscreen = false
            bridge.closeLiveRoom()
            if (isActiveRoomDestination(navController.currentBackStackEntry?.destination?.route)) {
                navController.popBackStack()
            }
            if (navController.currentBackStackEntry?.destination?.route == tab.route) {
                return
            }
        }
        navController.navigate(tab.route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    fun openRoom(room: LiveRoom) {
        bridge.openLiveRoom(platform = room.platform, roomId = room.roomId, initialRoom = room)
        navController.navigate(PureStreamRoutes.roomRoute(room.platform, room.roomId)) {
            launchSingleTop = true
        }
    }

    fun directJumpToRoom(platform: Platform, roomId: String) {
        val cleaned = roomId.trim()
        if (cleaned.isEmpty()) return
        bridge.openLiveRoom(platform = platform, roomId = cleaned, initialRoom = null)
        navController.navigate(PureStreamRoutes.roomRoute(platform, cleaned)) {
            launchSingleTop = true
        }
    }

    LaunchedEffect(bridge) {
        // A notification can recreate a window with no saved navigation stack while
        // the media service still has the room. Attach the UI without re-resolving it.
        val retained = bridge.liveRoomState.value.room
        if (retained != null && !isActiveRoomDestination(navController.currentDestination?.route)) {
            navController.navigate(PureStreamRoutes.roomRoute(retained.platform, retained.roomId)) {
                launchSingleTop = true
            }
        }
        bridge.externalRoomNavigationEvents.collect { target ->
            directJumpToRoom(target.platform, target.roomId)
        }
    }

    LaunchedEffect(bridge) {
        bridge.roomDismissedEvents.collect {
            isPlayerFullscreen = false
            if (isActiveRoomDestination(navController.currentBackStackEntry?.destination?.route)) {
                navController.popBackStack()
            }
        }
    }

    PureStreamExpressiveTheme(
        themeMode = themeMode,
        dynamicColor = dynamicColor,
        // Only the single-pane player and fullscreen video draw black behind the status bar.
        forceDarkStatusBarIcons = if (isInRoomRoute && (isPlayerFullscreen || !isRoomSideBySide)) false else null,
        forceDarkNavigationBarIcons = if (isInRoomRoute && isPlayerFullscreen) false else null
    ) {
        val isAmoled = themeMode == ThemeModePreference.AMOLED
        val navBarContainer = if (isAmoled) {
            Color.Black
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        }

        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val isWideScreen = maxWidth >= 680.dp
            val suiteLayoutType = when {
                isInPictureInPicture || isPlayerFullscreen -> NavigationSuiteType.None
                isWideScreen -> NavigationSuiteType.NavigationRail
                isInRoomRoute || isInSearchRoute -> NavigationSuiteType.None
                else -> NavigationSuiteType.NavigationBar
            }

            NavigationSuiteScaffold(
                modifier = if (isInPictureInPicture || isPlayerFullscreen) Modifier else
                    Modifier.windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)),
                layoutType = suiteLayoutType,
                containerColor = MaterialTheme.colorScheme.background,
                contentColor = MaterialTheme.colorScheme.onBackground,
                navigationSuiteColors = NavigationSuiteDefaults.colors(
                    navigationBarContainerColor = navBarContainer,
                    navigationRailContainerColor = navBarContainer,
                    navigationDrawerContainerColor = navBarContainer
                ),
                navigationSuiteItems = {
                    MainNavTab.entries.forEach { tab ->
                        val selected = currentRoute == tab.route
                        item(
                            selected = selected,
                            onClick = { navigateToTab(tab) },
                            icon = {
                                Icon(
                                    imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                    contentDescription = tab.label
                                )
                            },
                            label = {
                                Text(
                                    text = tab.label,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                                )
                            },
                            badge = {
                                when (tab) {
                                    MainNavTab.FAVORITES -> {
                                        if (liveFollowedCount > 0) {
                                            Badge(
                                                containerColor = Color(0xFF2EE59D),
                                                contentColor = Color(0xFF002114)
                                            ) {
                                                Text(
                                                    text = liveFollowedCount.toString(),
                                                    fontWeight = FontWeight.Bold
                                                )
                                            }
                                        }
                                    }
                                    MainNavTab.PROFILE -> {
                                        if (hasUpdateBadge || hasAuthAlert) {
                                            if (hasAuthAlert) {
                                                Badge(containerColor = MaterialTheme.colorScheme.error)
                                            } else {
                                                Badge()
                                            }
                                        }
                                    }
                                    else -> Unit
                                }
                            }
                        )
                    }
                }
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.background,
                    modifier = Modifier.fillMaxSize()
                ) {
                    NavHost(
                        navController = navController,
                        startDestination = MainNavTab.EXPLORE.route,
                        enterTransition = {
                            fadeIn(
                                animationSpec = tween(durationMillis = 180, easing = LinearOutSlowInEasing)
                            ) + scaleIn(
                                initialScale = 0.96f,
                                animationSpec = tween(durationMillis = 210, easing = FastOutSlowInEasing)
                            )
                        },
                        exitTransition = {
                            fadeOut(
                                animationSpec = tween(durationMillis = 110, easing = FastOutLinearInEasing)
                            ) + scaleOut(
                                targetScale = 0.98f,
                                animationSpec = tween(durationMillis = 150, easing = FastOutLinearInEasing)
                            )
                        },
                        popEnterTransition = {
                            fadeIn(
                                animationSpec = tween(durationMillis = 160, easing = LinearOutSlowInEasing)
                            ) + scaleIn(
                                initialScale = 0.97f,
                                animationSpec = tween(durationMillis = 190, easing = FastOutSlowInEasing)
                            )
                        },
                        popExitTransition = {
                            fadeOut(
                                animationSpec = tween(durationMillis = 110, easing = FastOutLinearInEasing)
                            ) + scaleOut(
                                targetScale = 0.94f,
                                animationSpec = tween(durationMillis = 140, easing = FastOutLinearInEasing)
                            )
                        },
                        modifier = Modifier.fillMaxSize()
                    ) {
                        composable(MainNavTab.EXPLORE.route) {
                            ExploreScreen(
                                bridge = bridge,
                                onOpenSearch = {
                                    navController.navigate(PureStreamRoutes.SEARCH) {
                                        launchSingleTop = true
                                    }
                                },
                                onEnterRoom = { openRoom(it) }
                            )
                        }

                        composable(MainNavTab.FAVORITES.route) {
                            FavoritesScreen(
                                bridge = bridge,
                                onEnterRoom = { openRoom(it) },
                                onJumpToExplore = { navigateToTab(MainNavTab.EXPLORE) },
                                onJumpToSearch = {
                                    navController.navigate(PureStreamRoutes.SEARCH) {
                                        launchSingleTop = true
                                    }
                                }
                            )
                        }

                        composable(MainNavTab.CATEGORIES.route) {
                            CategoriesScreen(
                                bridge = bridge,
                                onEnterRoom = { openRoom(it) }
                            )
                        }

                        composable(MainNavTab.PROFILE.route) {
                            ProfileSettingsScreen(
                                bridge = bridge,
                                onEnterRoom = { openRoom(it) }
                            )
                        }

                        composable(PureStreamRoutes.SEARCH) {
                            SearchAndDirectJumpScreen(
                                bridge = bridge,
                                onBack = {
                                    if (isActiveSearchDestination(navController.currentBackStackEntry?.destination?.route)) {
                                        navController.popBackStack()
                                    }
                                },
                                onDirectJumpToRoom = { platform, roomId ->
                                    directJumpToRoom(platform, roomId)
                                },
                                onEnterRoom = { openRoom(it) },
                                animatedVisibilityScope = this@composable
                            )
                        }

                        composable(
                            route = PureStreamRoutes.ROOM_PATTERN,
                            arguments = listOf(
                                navArgument("platformId") { type = NavType.StringType },
                                navArgument("roomId") { type = NavType.StringType }
                            )
                        ) { entry ->
                            val platformId = entry.arguments?.getString("platformId").orEmpty()
                            val encodedRoomId = entry.arguments?.getString("roomId").orEmpty()
                            val platform = Platform.fromId(platformId) ?: Platform.BILIBILI
                            val roomId = Uri.decode(encodedRoomId)

                            LiveRoomScreen(
                                platform = platform,
                                roomId = roomId,
                                bridge = bridge,
                                onNavigateBack = {
                                    isPlayerFullscreen = false
                                    bridge.closeLiveRoom()
                                    if (isActiveRoomDestination(navController.currentBackStackEntry?.destination?.route)) {
                                        navController.popBackStack()
                                    }
                                },
                                onFullscreenChanged = { isPlayerFullscreen = it },
                                onSideBySideChanged = { isRoomSideBySide = it },
                                animatedVisibilityScope = this@composable
                            )
                        }
                    }
                }
            }
        }
    }
}
