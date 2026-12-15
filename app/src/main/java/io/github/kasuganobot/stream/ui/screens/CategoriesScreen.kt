package io.github.kasuganobot.stream.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Category
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.kasuganobot.stream.core.model.LiveCategory
import io.github.kasuganobot.stream.core.model.LiveCategoryGroup
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.ui.StreamUiBridge
import io.github.kasuganobot.stream.ui.components.ExpressiveMorphChip
import io.github.kasuganobot.stream.ui.components.LiveRoomCard
import io.github.kasuganobot.stream.ui.components.PlatformAsyncImage
import io.github.kasuganobot.stream.ui.components.PlatformBrandPill
import io.github.kasuganobot.stream.ui.components.PlatformFilterRow
import io.github.kasuganobot.stream.ui.components.RoomQuickActionsSheet
import io.github.kasuganobot.stream.ui.theme.ExpressiveMotionSpecs
import io.github.kasuganobot.stream.ui.theme.adaptiveBrandColor
import java.util.Locale
import kotlinx.coroutines.launch

@Composable
fun CategoriesScreen(
    bridge: StreamUiBridge,
    onEnterRoom: (LiveRoom) -> Unit,
    sharedTransitionScope: SharedTransitionScope? = null,
    animatedVisibilityScope: AnimatedVisibilityScope? = null
) {
    val preferences by bridge.preferences.collectAsState()
    val favoriteCategories by bridge.favoriteCategories.collectAsState()
    val favKeySet = remember(favoriteCategories) { favoriteCategories.mapTo(HashSet()) { it.uniqueKey } }

    var selectedPlatformId by rememberSaveable { mutableStateOf(preferences.defaultPlatform.id) }
    val selectedPlatform = Platform.fromId(selectedPlatformId) ?: Platform.BILIBILI

    val groupsCache = remember { mutableStateMapOf<Platform, List<LiveCategoryGroup>>() }
    val loadingMap = remember { mutableStateMapOf<Platform, Boolean>() }
    val errorMap = remember { mutableStateMapOf<Platform, String?>() }
    val selectedGroupIdMap = remember { mutableStateMapOf<Platform, String>() }

    var savedActiveCategory by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    val activeCategory = remember(savedActiveCategory) { decodeSavedCategory(savedActiveCategory) }
    fun setActiveCategory(category: LiveCategory?) {
        savedActiveCategory = encodeSavedCategory(category)
    }
    val scope = rememberCoroutineScope()

    fun fetchPlatformCategories(platform: Platform, force: Boolean = false) {
        if (loadingMap[platform] == true) return
        if (!force && !groupsCache[platform].isNullOrEmpty()) return
        loadingMap[platform] = true
        errorMap[platform] = null
        scope.launch {
            bridge.loadCategories(platform = platform, forceRefresh = force).fold(
                onSuccess = { groups ->
                    groupsCache[platform] = groups
                    if (selectedGroupIdMap[platform] == null && groups.isNotEmpty()) {
                        selectedGroupIdMap[platform] = groups.first().id
                    }
                    loadingMap[platform] = false
                },
                onFailure = { err ->
                    errorMap[platform] = err.message ?: "加载${platform.displayName}分区失败"
                    loadingMap[platform] = false
                }
            )
        }
    }

    LaunchedEffect(selectedPlatform) {
        fetchPlatformCategories(selectedPlatform)
    }

    BackHandler(enabled = activeCategory != null) {
        setActiveCategory(null)
    }

    AnimatedContent(
        targetState = activeCategory,
        transitionSpec = {
            if (targetState != null) {
                (slideInHorizontally(ExpressiveMotionSpecs.bouncySpatialSpring()) { it / 4 } + fadeIn()) togetherWith
                    (slideOutHorizontally { -it / 6 } + fadeOut())
            } else {
                (slideInHorizontally(ExpressiveMotionSpecs.bouncySpatialSpring()) { -it / 4 } + fadeIn()) togetherWith
                    (slideOutHorizontally { it / 4 } + fadeOut())
            }
        },
        label = "categoryTransition"
    ) { openedCategory ->
        if (openedCategory != null) {
            CategoryRoomsScreen(
                category = openedCategory,
                isFavorited = openedCategory.uniqueKey in favKeySet,
                bridge = bridge,
                onBack = { setActiveCategory(null) },
                onToggleFavorite = { bridge.toggleFavoriteCategory(openedCategory) },
                onEnterRoom = onEnterRoom,
                sharedTransitionScope = sharedTransitionScope,
                animatedVisibilityScope = animatedVisibilityScope
            )
        } else {
            val groups = groupsCache[selectedPlatform].orEmpty()
            val isLoading = loadingMap[selectedPlatform] == true
            val errorMsg = errorMap[selectedPlatform]
            val selectedGroupId = selectedGroupIdMap[selectedPlatform] ?: groups.firstOrNull()?.id.orEmpty()
            val activeGroup = groups.firstOrNull { it.id == selectedGroupId } ?: groups.firstOrNull()

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background)
                    .windowInsetsPadding(WindowInsets.statusBars)
            ) {
                // Header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "全网分区",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    IconButton(onClick = { fetchPlatformCategories(selectedPlatform, force = true) }) {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = "刷新分区",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                // Platform Tabs: 哔哩哔哩 / 虎牙直播 / 斗鱼直播 / 抖音直播 / 快手直播 / Twitch / Kick
                PlatformFilterRow(
                    selectedPlatform = selectedPlatform,
                    onSelectPlatform = { p ->
                        if (p != null) selectedPlatformId = p.id
                    },
                    includeAggregated = false,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)
                )

                // Pinned "收藏分区" Row
                if (favoriteCategories.isNotEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp, bottom = 4.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Star,
                                contentDescription = null,
                                tint = Color(0xFFFFB74D),
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = "收藏分区 (${favoriteCategories.size})",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }

                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            items(
                                items = favoriteCategories,
                                key = { "fav-${it.uniqueKey}" }
                            ) { fav ->
                                PinnedCategoryPill(
                                    category = fav,
                                    onClick = { setActiveCategory(fav) },
                                    onUnfavorite = { bridge.toggleFavoriteCategory(fav) }
                                )
                            }
                        }
                    }
                }

                when {
                    isLoading && groups.isEmpty() -> {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .weight(1f),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                LoadingIndicator()
                                Text(
                                    text = "正在加载${selectedPlatform.displayName}全部分区...",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    groups.isEmpty() -> {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .weight(1f)
                                .padding(32.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Category,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(40.dp)
                                )
                                Text(
                                    text = errorMsg ?: "暂未获取到${selectedPlatform.displayName}分区列表",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    textAlign = TextAlign.Center
                                )
                                FilledTonalButton(
                                    onClick = { fetchPlatformCategories(selectedPlatform, force = true) }
                                ) {
                                    Text("重新加载")
                                }
                            }
                        }
                    }

                    else -> {
                        // Horizontally scrollable Parent Category Chips
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            groups.forEach { group ->
                                ExpressiveMorphChip(
                                    selected = activeGroup?.id == group.id,
                                    label = group.name,
                                    accentColor = selectedPlatform.adaptiveBrandColor(),
                                    trailingBadge = group.children.size.toString(),
                                    onClick = { selectedGroupIdMap[selectedPlatform] = group.id }
                                )
                            }
                        }

                        // Sub-Category Icon Cards Grid
                        val subCategories = activeGroup?.children.orEmpty()
                        BoxWithConstraints(
                            modifier = Modifier
                                .fillMaxSize()
                                .weight(1f)
                        ) {
                            val minCell = if (maxWidth >= 680.dp) 132.dp else 104.dp
                            LazyVerticalGrid(
                                columns = GridCells.Adaptive(minSize = minCell),
                                contentPadding = PaddingValues(
                                    start = 14.dp,
                                    end = 14.dp,
                                    top = 6.dp,
                                    bottom = 24.dp
                                ),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.fillMaxSize()
                            ) {
                                items(
                                    items = subCategories,
                                    key = { it.uniqueKey }
                                ) { sub ->
                                    val isFav = sub.uniqueKey in favKeySet
                                    SubCategoryIconCard(
                                        category = sub,
                                        isFavorite = isFav,
                                        onClick = {
                                            setActiveCategory(
                                                if (sub.parentName.isBlank() && activeGroup != null) {
                                                    sub.copy(parentName = activeGroup.name)
                                                } else {
                                                    sub
                                                }
                                            )
                                        },
                                        onToggleFavorite = {
                                            val enriched = if (sub.parentName.isBlank() && activeGroup != null) {
                                                sub.copy(parentName = activeGroup.name)
                                            } else {
                                                sub
                                            }
                                            bridge.toggleFavoriteCategory(enriched)
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PinnedCategoryPill(
    category: LiveCategory,
    onClick: () -> Unit,
    onUnfavorite: () -> Unit
) {
    val brand = category.platform.adaptiveBrandColor()
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, brand.copy(alpha = 0.45f)),
        modifier = Modifier
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(start = 10.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(brand)
            )
            Text(
                text = "${category.platform.shortName} · ${category.name}",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1
            )
            Icon(
                imageVector = Icons.Filled.Star,
                contentDescription = "取消收藏分区",
                tint = Color(0xFFFFB74D),
                modifier = Modifier
                    .size(18.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onUnfavorite)
                    .padding(1.dp)
            )
        }
    }
}

@Composable
private fun SubCategoryIconCard(
    category: LiveCategory,
    isFavorite: Boolean,
    onClick: () -> Unit,
    onToggleFavorite: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(
            width = 1.dp,
            color = if (isFavorite) {
                Color(0xFFFFB74D).copy(alpha = 0.65f)
            } else {
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
            }
        ),
        modifier = Modifier
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onClick)
    ) {
        Box(modifier = Modifier.padding(10.dp)) {
            Icon(
                imageVector = if (isFavorite) Icons.Filled.Star else Icons.Outlined.StarOutline,
                contentDescription = if (isFavorite) "取消收藏" else "收藏分区",
                tint = if (isFavorite) Color(0xFFFFB74D) else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .size(20.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onToggleFavorite)
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp, bottom = 2.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                PlatformAsyncImage(
                    url = category.iconUrl,
                    contentDescription = category.name,
                    platform = category.platform,
                    widthPx = 160,
                    heightPx = 160,
                    fallbackText = category.name,
                    modifier = Modifier
                        .size(46.dp)
                        .clip(RoundedCornerShape(14.dp))
                )
                Text(
                    text = category.name,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

/**
 * Paginated CategoryRoomsScreen showing live rooms inside a selected [LiveCategory].
 */
@Composable
fun CategoryRoomsScreen(
    category: LiveCategory,
    isFavorited: Boolean,
    bridge: StreamUiBridge,
    onBack: () -> Unit,
    onToggleFavorite: () -> Unit,
    onEnterRoom: (LiveRoom) -> Unit,
    sharedTransitionScope: SharedTransitionScope? = null,
    animatedVisibilityScope: AnimatedVisibilityScope? = null
) {
    val followedRooms by bridge.followedRooms.collectAsState()
    val followedMap = remember(followedRooms) {
        followedRooms.associateBy { it.uniqueKey.lowercase(Locale.ROOT) }
    }

    var rooms by remember(category.uniqueKey) { mutableStateOf<List<LiveRoom>>(emptyList()) }
    var currentPage by remember(category.uniqueKey) { mutableIntStateOf(0) }
    var hasMore by remember(category.uniqueKey) { mutableStateOf(true) }
    var isInitialLoading by remember(category.uniqueKey) { mutableStateOf(false) }
    var isRefreshing by remember(category.uniqueKey) { mutableStateOf(false) }
    var isLoadingMore by remember(category.uniqueKey) { mutableStateOf(false) }
    var errorMsg by remember(category.uniqueKey) { mutableStateOf<String?>(null) }

    var quickActionRoom by remember { mutableStateOf<LiveRoom?>(null) }
    val gridState = rememberLazyGridState()
    val pullRefreshState = rememberPullToRefreshState()
    val scope = rememberCoroutineScope()

    fun loadCategoryPage(
        page: Int,
        pullRefresh: Boolean = false,
        forceRefresh: Boolean = pullRefresh
    ) {
        if (page == 1 && (isInitialLoading || isRefreshing)) return
        if (page > 1 && (isLoadingMore || !hasMore)) return

        if (pullRefresh) isRefreshing = true
        else if (page == 1) isInitialLoading = true
        else isLoadingMore = true
        errorMsg = null

        scope.launch {
            bridge.loadCategoryRooms(
                category = category,
                page = page,
                forceRefresh = forceRefresh
            ).fold(
                onSuccess = { fetched ->
                    rooms = if (page == 1) {
                        fetched.distinctBy { it.uniqueKey.lowercase(Locale.ROOT) }
                    } else {
                        val seen = rooms.mapTo(HashSet()) { it.uniqueKey.lowercase(Locale.ROOT) }
                        rooms + fetched.filter { seen.add(it.uniqueKey.lowercase(Locale.ROOT)) }
                    }
                    currentPage = page
                    hasMore = fetched.isNotEmpty()
                    isInitialLoading = false
                    isRefreshing = false
                    isLoadingMore = false
                },
                onFailure = { err ->
                    errorMsg = err.message ?: "加载分区房间失败"
                    isInitialLoading = false
                    isRefreshing = false
                    isLoadingMore = false
                }
            )
        }
    }

    LaunchedEffect(category.uniqueKey) {
        loadCategoryPage(page = 1)
    }

    val shouldLoadMore by remember(gridState) {
        derivedStateOf {
            val info = gridState.layoutInfo
            val total = info.totalItemsCount
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            total >= 6 && last >= total - 4
        }
    }

    LaunchedEffect(shouldLoadMore, currentPage, hasMore, isLoadingMore) {
        if (shouldLoadMore && currentPage >= 1 && hasMore && !isLoadingMore && errorMsg == null) {
            loadCategoryPage(page = currentPage + 1)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.statusBars)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回分区列表")
            }
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    PlatformBrandPill(platform = category.platform)
                    Text(
                        text = category.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (category.parentName.isNotBlank()) {
                    Text(
                        text = "${category.platform.displayName} · ${category.parentName}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            FilledTonalButton(
                onClick = onToggleFavorite,
                shape = RoundedCornerShape(14.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                modifier = Modifier.padding(end = 8.dp)
            ) {
                Icon(
                    imageVector = if (isFavorited) Icons.Filled.Star else Icons.Outlined.StarOutline,
                    contentDescription = null,
                    tint = if (isFavorited) Color(0xFFFFB74D) else MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(4.dp))
                Text(if (isFavorited) "已收藏" else "收藏分区")
            }
        }

        PullToRefreshBox(
            isRefreshing = isRefreshing,
            onRefresh = { loadCategoryPage(page = 1, pullRefresh = true) },
            state = pullRefreshState,
            indicator = {
                PullToRefreshDefaults.LoadingIndicator(
                    state = pullRefreshState,
                    isRefreshing = isRefreshing,
                    modifier = Modifier.align(Alignment.TopCenter)
                )
            },
            modifier = Modifier
                .fillMaxSize()
                .weight(1f)
        ) {
            when {
                isInitialLoading && rooms.isEmpty() -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        LoadingIndicator()
                    }
                }

                rooms.isEmpty() -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(32.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text(
                                text = errorMsg ?: "该分区暂无正在直播的房间",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            FilledTonalButton(
                                onClick = { loadCategoryPage(page = 1, forceRefresh = true) }
                            ) {
                                Text("重试")
                            }
                        }
                    }
                }

                else -> {
                    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                        val minCell = if (maxWidth >= 680.dp) 216.dp else 164.dp
                        LazyVerticalGrid(
                            columns = GridCells.Adaptive(minSize = minCell),
                            state = gridState,
                            contentPadding = PaddingValues(14.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.fillMaxSize()
                        ) {
                            items(
                                items = rooms,
                                key = { it.uniqueKey.lowercase(Locale.ROOT) }
                            ) { room ->
                                val saved = followedMap[room.uniqueKey.lowercase(Locale.ROOT)]
                                val display = room.copy(
                                    isFollowed = saved != null,
                                    isPinned = saved?.isPinned == true
                                )
                                LiveRoomCard(
                                    room = display,
                                    isFollowed = saved != null,
                                    sharedTransitionScope = sharedTransitionScope,
                                    animatedVisibilityScope = animatedVisibilityScope,
                                    onClick = { onEnterRoom(display) },
                                    onLongClick = { quickActionRoom = display }
                                )
                            }

                            if (isLoadingMore) {
                                item(span = { GridItemSpan(maxLineSpan) }) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 16.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        LoadingIndicator(modifier = Modifier.size(28.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    quickActionRoom?.let { target ->
        val saved = followedMap[target.uniqueKey.lowercase(Locale.ROOT)]
        RoomQuickActionsSheet(
            room = target,
            isFollowed = saved != null,
            isPinned = saved?.isPinned == true,
            onDismiss = { quickActionRoom = null },
            onEnterRoom = { onEnterRoom(target) },
            onToggleFollow = { bridge.toggleFollow(target) },
            onTogglePin = { bridge.togglePinRoom(target.platform, target.roomId) }
        )
    }
}

internal fun encodeSavedCategory(category: LiveCategory?): List<String> =
    if (category == null) {
        emptyList()
    } else {
        listOf(
            category.platform.id,
            category.id,
            category.name,
            category.parentId,
            category.parentName,
            category.iconUrl
        )
    }

internal fun decodeSavedCategory(saved: List<String>): LiveCategory? {
    if (saved.size < 6) return null
    val platform = Platform.fromId(saved[0]) ?: return null
    val id = saved[1]
    if (id.isBlank()) return null
    return LiveCategory(
        platform = platform,
        id = id,
        name = saved[2],
        parentId = saved[3],
        parentName = saved[4],
        iconUrl = saved[5]
    )
}
