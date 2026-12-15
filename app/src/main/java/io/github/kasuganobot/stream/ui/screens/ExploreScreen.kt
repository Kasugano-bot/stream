package io.github.kasuganobot.stream.ui.screens

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.ui.StreamUiBridge
import io.github.kasuganobot.stream.ui.components.LiveRoomCard
import io.github.kasuganobot.stream.ui.components.PlatformFilterRow
import io.github.kasuganobot.stream.ui.components.RoomQuickActionsSheet
import java.util.Locale
import kotlinx.coroutines.launch

private data class FeedBucket(
    val rooms: List<LiveRoom> = emptyList(),
    val currentPage: Int = 0,
    val hasMore: Boolean = true,
    val isInitialLoading: Boolean = false,
    val isRefreshing: Boolean = false,
    val isLoadingMore: Boolean = false,
    val error: String? = null
)

@Composable
fun ExploreScreen(
    bridge: StreamUiBridge,
    onOpenSearch: () -> Unit,
    onEnterRoom: (LiveRoom) -> Unit,
    sharedTransitionScope: SharedTransitionScope? = null,
    animatedVisibilityScope: AnimatedVisibilityScope? = null
) {
    val followedRooms by bridge.followedRooms.collectAsState()
    val followedMap = remember(followedRooms) {
        followedRooms.associateBy { it.uniqueKey.lowercase(Locale.ROOT) }
    }

    // "" = 精选聚合 (null platform), otherwise platform.id
    var selectedFilterId by rememberSaveable { mutableStateOf("") }
    val selectedPlatform = remember(selectedFilterId) {
        if (selectedFilterId.isEmpty()) null else Platform.fromId(selectedFilterId)
    }

    val buckets = remember { mutableStateMapOf<String, FeedBucket>() }
    val currentKey = selectedPlatform?.id ?: "all"
    val bucket = buckets[currentKey] ?: FeedBucket()

    val scope = rememberCoroutineScope()
    val gridState = rememberLazyGridState()
    val pullRefreshState = rememberPullToRefreshState()

    var quickActionRoom by remember { mutableStateOf<LiveRoom?>(null) }

    fun loadPage(
        key: String,
        platform: Platform?,
        page: Int,
        isPullRefresh: Boolean = false,
        forceRefresh: Boolean = isPullRefresh
    ) {
        val existing = buckets[key] ?: FeedBucket()
        if (page == 1 && (existing.isInitialLoading || existing.isRefreshing)) return
        if (page > 1 && (existing.isLoadingMore || !existing.hasMore)) return

        buckets[key] = when {
            isPullRefresh -> existing.copy(isRefreshing = true, error = null)
            page == 1 && existing.rooms.isEmpty() -> existing.copy(isInitialLoading = true, error = null)
            page == 1 -> existing.copy(isRefreshing = true, error = null)
            else -> existing.copy(isLoadingMore = true, error = null)
        }

        scope.launch {
            val result = bridge.loadExploreRooms(
                platform = platform,
                page = page,
                forceRefresh = forceRefresh
            )
            val prev = buckets[key] ?: FeedBucket()
            result.fold(
                onSuccess = { fetched ->
                    val merged = if (page == 1) {
                        fetched.distinctBy { it.uniqueKey.lowercase(Locale.ROOT) }
                    } else {
                        val seen = prev.rooms.mapTo(HashSet()) { it.uniqueKey.lowercase(Locale.ROOT) }
                        prev.rooms + fetched.filter { seen.add(it.uniqueKey.lowercase(Locale.ROOT)) }
                    }
                    buckets[key] = prev.copy(
                        rooms = merged,
                        currentPage = page,
                        hasMore = fetched.isNotEmpty(),
                        isInitialLoading = false,
                        isRefreshing = false,
                        isLoadingMore = false,
                        error = null
                    )
                },
                onFailure = { err ->
                    buckets[key] = prev.copy(
                        isInitialLoading = false,
                        isRefreshing = false,
                        isLoadingMore = false,
                        error = err.message ?: "加载热门直播失败，请检查网络连接"
                    )
                }
            )
        }
    }

    LaunchedEffect(currentKey) {
        val b = buckets[currentKey]
        if (b == null || (b.rooms.isEmpty() && !b.isInitialLoading && b.error == null)) {
            loadPage(key = currentKey, platform = selectedPlatform, page = 1)
        }
    }

    val shouldLoadMore by remember(gridState, currentKey) {
        derivedStateOf {
            val layoutInfo = gridState.layoutInfo
            val total = layoutInfo.totalItemsCount
            val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            total >= 6 && lastVisible >= total - 4
        }
    }

    LaunchedEffect(shouldLoadMore, bucket.currentPage, bucket.hasMore, bucket.isLoadingMore) {
        if (shouldLoadMore && bucket.currentPage >= 1 && bucket.hasMore && !bucket.isLoadingMore && bucket.error == null) {
            loadPage(key = currentKey, platform = selectedPlatform, page = bucket.currentPage + 1)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.statusBars)
    ) {
        // Top Expressive Brand + Search & Direct-Jump Bar
        ExpressiveExploreTopBar(onOpenSearch = onOpenSearch)

        // Platform Filter Row: 精选聚合 / 哔哩哔哩 / 虎牙直播 / 斗鱼直播 / 抖音直播 / 快手直播 / Twitch / Kick
        PlatformFilterRow(
            selectedPlatform = selectedPlatform,
            onSelectPlatform = { platform ->
                selectedFilterId = platform?.id ?: ""
                scope.launch { gridState.scrollToItem(0) }
            },
            includeAggregated = true,
            aggregatedLabel = "精选聚合",
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp)
        )

        PullToRefreshBox(
            isRefreshing = bucket.isRefreshing,
            onRefresh = { loadPage(key = currentKey, platform = selectedPlatform, page = 1, isPullRefresh = true) },
            state = pullRefreshState,
            indicator = {
                PullToRefreshDefaults.LoadingIndicator(
                    state = pullRefreshState,
                    isRefreshing = bucket.isRefreshing,
                    modifier = Modifier.align(Alignment.TopCenter)
                )
            },
            modifier = Modifier
                .fillMaxSize()
                .weight(1f)
        ) {
            when {
                bucket.isInitialLoading && bucket.rooms.isEmpty() -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            LoadingIndicator()
                            Text(
                                text = if (selectedPlatform == null) "正在聚合全平台精选直播..." else "正在加载${selectedPlatform.displayName}热门直播...",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                bucket.rooms.isEmpty() -> {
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
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                modifier = Modifier.size(68.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Filled.CloudOff,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(32.dp)
                                    )
                                }
                            }
                            Text(
                                text = bucket.error ?: "暂无直播房间数据",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "下拉刷新或直接通过顶部搜索栏输入房间号直达",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            FilledTonalButton(
                                onClick = {
                                    loadPage(
                                        key = currentKey,
                                        platform = selectedPlatform,
                                        page = 1,
                                        forceRefresh = true
                                    )
                                }
                            ) {
                                Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("重新加载")
                            }
                        }
                    }
                }

                else -> {
                    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                        val minCellWidth = if (maxWidth >= 680.dp) 216.dp else 164.dp
                        LazyVerticalGrid(
                            columns = GridCells.Adaptive(minSize = minCellWidth),
                            state = gridState,
                            contentPadding = PaddingValues(
                                start = 14.dp,
                                end = 14.dp,
                                top = 8.dp,
                                bottom = 24.dp
                            ),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.fillMaxSize()
                        ) {
                            items(
                                items = bucket.rooms,
                                key = { it.uniqueKey.lowercase(Locale.ROOT) }
                            ) { room ->
                                val saved = followedMap[room.uniqueKey.lowercase(Locale.ROOT)]
                                val displayRoom = room.copy(
                                    isFollowed = saved != null,
                                    isPinned = saved?.isPinned == true
                                )
                                LiveRoomCard(
                                    room = displayRoom,
                                    isFollowed = saved != null,
                                    sharedTransitionScope = sharedTransitionScope,
                                    animatedVisibilityScope = animatedVisibilityScope,
                                    onClick = { onEnterRoom(displayRoom) },
                                    onLongClick = { quickActionRoom = displayRoom }
                                )
                            }

                            if (bucket.isLoadingMore) {
                                item(span = { GridItemSpan(maxLineSpan) }) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 16.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                                        ) {
                                            LoadingIndicator(modifier = Modifier.size(28.dp))
                                            Text(
                                                text = "正在加载更多直播间...",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                            } else if (bucket.error != null) {
                                item(span = { GridItemSpan(maxLineSpan) }) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 12.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        OutlinedButton(
                                            onClick = {
                                                loadPage(
                                                    key = currentKey,
                                                    platform = selectedPlatform,
                                                    page = (bucket.currentPage + 1).coerceAtLeast(1),
                                                    forceRefresh = true
                                                )
                                            }
                                        ) {
                                            Text("加载更多失败 · 点击重试")
                                        }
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
        val isFollowed = saved != null
        val isPinned = saved?.isPinned == true
        RoomQuickActionsSheet(
            room = target,
            isFollowed = isFollowed,
            isPinned = isPinned,
            onDismiss = { quickActionRoom = null },
            onEnterRoom = { onEnterRoom(target) },
            onToggleFollow = { bridge.toggleFollow(target) },
            onTogglePin = { bridge.togglePinRoom(target.platform, target.roomId) }
        )
    }
}

@Composable
private fun ExpressiveExploreTopBar(
    onOpenSearch: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(
                            Brush.linearGradient(
                                colors = listOf(
                                    MaterialTheme.colorScheme.primary,
                                    MaterialTheme.colorScheme.secondary
                                )
                            )
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Filled.Bolt,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(17.dp)
                    )
                }
                Text(
                    text = "流光直播",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 1,
                    softWrap = false
                )
            }

            val fontScale = LocalDensity.current.fontScale
            BoxWithConstraints(
                modifier = Modifier.weight(1f),
                contentAlignment = Alignment.CenterEnd
            ) {
                val badgeLabel = resolveExploreTopBadgeLabel(
                    availableWidthDp = maxWidth.value,
                    fontScale = fontScale
                )
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f)
                ) {
                    Text(
                        text = badgeLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                    )
                }
            }
        }

        // Expressive Pill Search & Direct-Jump Trigger Bar
        Surface(
            shape = RoundedCornerShape(26.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(
                width = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .clip(RoundedCornerShape(26.dp))
                .clickable(onClick = onOpenSearch)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Search,
                    contentDescription = "搜索与房间号直达",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    text = "搜索主播，或粘贴链接 / 房间号直达...",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.primaryContainer
                ) {
                    Text(
                        text = "直达",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }
        }
    }
}

internal fun resolveExploreTopBadgeLabel(
    availableWidthDp: Float,
    fontScale: Float = 1f
): String {
    val scale = fontScale.coerceAtLeast(0.85f)
    return when {
        availableWidthDp >= 276f * scale -> "B站 · 虎牙 · 斗鱼 · 抖音 · 快手 · Twitch · Kick"
        availableWidthDp >= 226f * scale -> "B站·虎牙·斗鱼·抖音·快手·Twitch·Kick"
        else -> "全网七大平台聚合"
    }
}
