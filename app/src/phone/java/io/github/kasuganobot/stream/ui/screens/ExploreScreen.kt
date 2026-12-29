package io.github.kasuganobot.stream.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.buildRoomIdentityIndex
import io.github.kasuganobot.stream.core.model.findMatchingRoom
import io.github.kasuganobot.stream.ui.StreamUiBridge
import io.github.kasuganobot.stream.ui.components.LiveRoomCard
import io.github.kasuganobot.stream.ui.components.PlatformFilterRow
import io.github.kasuganobot.stream.ui.components.RoomQuickActionsSheet
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ExploreScreen(
    bridge: StreamUiBridge,
    onOpenSearch: () -> Unit,
    onEnterRoom: (LiveRoom) -> Unit
) {
    val followedRooms by bridge.followedRooms.collectAsState()
    val followedIndex = remember(followedRooms) {
        followedRooms.buildRoomIdentityIndex()
    }

    // "" = 精选聚合 (null platform), otherwise platform.id
    var selectedFilterId by rememberSaveable { mutableStateOf("") }
    val selectedPlatform = remember(selectedFilterId) {
        if (selectedFilterId.isEmpty()) null else Platform.fromId(selectedFilterId)
    }

    val buckets = remember { mutableStateMapOf<String, PagedRoomFeedState>() }
    val refreshJobs = remember { HashMap<String, Job>() }
    val appendJobs = remember { HashMap<String, Job>() }
    val currentKey = selectedPlatform?.id ?: "all"
    val bucket = buckets[currentKey] ?: PagedRoomFeedState()

    val scope = rememberCoroutineScope()
    val gridState = rememberLazyGridState()
    val pullRefreshState = rememberPullToRefreshState()

    var quickActionRoom by remember { mutableStateOf<LiveRoom?>(null) }

    fun loadRefresh(
        key: String,
        platform: Platform?,
        forceRefresh: Boolean
    ) {
        val existing = buckets[key] ?: PagedRoomFeedState()
        val started = PagedRoomFeedReducer.startRefresh(existing) ?: return
        appendJobs.remove(key)?.cancel()
        refreshJobs.remove(key)?.cancel()
        buckets[key] = started.state

        var launchedJob: Job? = null
        launchedJob = scope.launch {
            try {
                val result = try {
                    bridge.loadExploreRoomPage(
                        platform = platform,
                        page = 1,
                        forceRefresh = forceRefresh,
                        onPreview = { rooms ->
                            buckets[key]?.let { latest ->
                                buckets[key] = PagedRoomFeedReducer.previewPage(
                                    latest, started.state.refreshGeneration, started.token, 1, rooms
                                )
                            }
                        }
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Result.failure(t)
                }
                val latest = buckets[key] ?: return@launch
                buckets[key] = PagedRoomFeedReducer.completeRefreshPage(
                    state = latest,
                    token = started.token,
                    result = result,
                    defaultErrorMessage = "加载热门直播失败，请检查网络连接"
                )
            } finally {
                if (refreshJobs[key] === launchedJob) {
                    refreshJobs.remove(key)
                }
            }
        }
        if (launchedJob.isActive) {
            refreshJobs[key] = launchedJob
        }
    }

    fun loadAppend(
        key: String,
        platform: Platform?,
        page: Int,
        expectedGeneration: Long
    ) {
        val existing = buckets[key] ?: PagedRoomFeedState()
        val started = PagedRoomFeedReducer.startAppend(
            state = existing,
            page = page,
            expectedGeneration = expectedGeneration
        ) ?: return
        appendJobs.remove(key)?.cancel()
        buckets[key] = started.state

        var launchedJob: Job? = null
        launchedJob = scope.launch {
            try {
                val result = try {
                    bridge.loadExploreRoomPage(
                        platform = platform,
                        page = started.page,
                        forceRefresh = false,
                        onPreview = { rooms ->
                            buckets[key]?.let { latest ->
                                buckets[key] = PagedRoomFeedReducer.previewPage(
                                    latest, started.generation, started.token, started.page, rooms
                                )
                            }
                        }
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Result.failure(t)
                }
                val latest = buckets[key] ?: return@launch
                buckets[key] = PagedRoomFeedReducer.completeAppendPage(
                    state = latest,
                    generation = started.generation,
                    token = started.token,
                    page = started.page,
                    result = result,
                    defaultErrorMessage = "加载更多直播失败"
                )
            } finally {
                if (appendJobs[key] === launchedJob) {
                    appendJobs.remove(key)
                }
            }
        }
        if (launchedJob.isActive) {
            appendJobs[key] = launchedJob
        }
    }

    LaunchedEffect(currentKey) {
        val b = buckets[currentKey]
        if (b == null || (b.currentPage == 0 && b.rooms.isEmpty() && !b.isInitialLoading && !b.isRefreshing && !b.isLoadingMore && b.refreshError == null)) {
            loadRefresh(key = currentKey, platform = selectedPlatform, forceRefresh = false)
        }
    }

    val shouldLoadMore by remember(gridState, currentKey) {
        derivedStateOf {
            val currentBucket = buckets[currentKey] ?: PagedRoomFeedState()
            val layoutInfo = gridState.layoutInfo
            val total = layoutInfo.totalItemsCount
            val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            currentBucket.shouldAutoAppendForGrid(total, lastVisible)
        }
    }

    LaunchedEffect(
        currentKey,
        shouldLoadMore,
        bucket.isInitialLoading,
        bucket.isRefreshing,
        bucket.isLoadingMore,
        bucket.hasMore,
        bucket.currentPage,
        bucket.refreshGeneration,
        bucket.appendError,
        bucket.consecutiveEmptyAppends
    ) {
        if (shouldLoadMore && bucket.canAutoLoadMore) {
            loadAppend(
                key = currentKey,
                platform = selectedPlatform,
                page = bucket.nextAppendPage,
                expectedGeneration = bucket.refreshGeneration
            )
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.statusBars)
    ) {
        ExpressiveExploreTopBar(onOpenSearch = onOpenSearch)

        PlatformFilterRow(
            selectedPlatform = selectedPlatform,
            onSelectPlatform = { platform ->
                selectedFilterId = platform?.id ?: ""
                scope.launch { gridState.scrollToItem(0) }
            },
            includeAggregated = true,
            aggregatedLabel = "精选",
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp)
        )

        PullToRefreshBox(
            isRefreshing = bucket.isRefreshing,
            onRefresh = { loadRefresh(key = currentKey, platform = selectedPlatform, forceRefresh = true) },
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
                bucket.isInitialLoading && bucket.displayedRooms.isEmpty() -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        LoadingIndicator()
                    }
                }

                bucket.displayedRooms.isEmpty() && bucket.hasCompletedInitialLoad && bucket.hasMore -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 24.dp, vertical = 12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            if (bucket.refreshError != null) {
                                FeedRefreshErrorBanner(
                                    message = bucket.refreshError,
                                    onRetry = {
                                        loadRefresh(
                                            key = currentKey,
                                            platform = selectedPlatform,
                                            forceRefresh = true
                                        )
                                    }
                                )
                            }
                            when {
                                bucket.isLoadingMore -> {
                                    LoadingIndicator()
                                }

                                bucket.appendError != null -> {
                                    Text(
                                        text = bucket.appendError,
                                        maxLines = 3,
                                        overflow = TextOverflow.Ellipsis,
                                        textAlign = TextAlign.Center,
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    val retryPage = bucket.nextAppendPage
                                    val retryGeneration = bucket.refreshGeneration
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                                        verticalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        OutlinedButton(
                                            onClick = {
                                                loadAppend(
                                                    key = currentKey,
                                                    platform = selectedPlatform,
                                                    page = retryPage,
                                                    expectedGeneration = retryGeneration
                                                )
                                            }
                                        ) {
                                            Text("重试下一页")
                                        }
                                        if (bucket.refreshError == null) {
                                            FilledTonalButton(
                                                onClick = {
                                                    loadRefresh(
                                                        key = currentKey,
                                                        platform = selectedPlatform,
                                                        forceRefresh = true
                                                    )
                                                }
                                            ) {
                                                Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                                                Spacer(Modifier.width(6.dp))
                                                Text("刷新")
                                            }
                                        }
                                    }
                                }

                                bucket.shouldShowManualLoadMoreAction -> {
                                    Text(
                                        text = "本页暂无直播",
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    val nextPage = bucket.nextAppendPage
                                    val nextGeneration = bucket.refreshGeneration
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                                        verticalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        OutlinedButton(
                                            onClick = {
                                                loadAppend(
                                                    key = currentKey,
                                                    platform = selectedPlatform,
                                                    page = nextPage,
                                                    expectedGeneration = nextGeneration
                                                )
                                            }
                                        ) {
                                            Text("加载更多")
                                        }
                                        if (bucket.refreshError == null) {
                                            FilledTonalButton(
                                                onClick = {
                                                    loadRefresh(
                                                        key = currentKey,
                                                        platform = selectedPlatform,
                                                        forceRefresh = true
                                                    )
                                                }
                                            ) {
                                                Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                                                Spacer(Modifier.width(6.dp))
                                                Text("刷新")
                                            }
                                        }
                                    }
                                }

                                else -> {
                                    LoadingIndicator()
                                }
                            }
                        }
                    }
                }

                bucket.displayedRooms.isEmpty() -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 24.dp, vertical = 12.dp),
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
                                text = bucket.refreshError ?: "暂无直播",
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center,
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            FilledTonalButton(
                                onClick = {
                                    loadRefresh(
                                        key = currentKey,
                                        platform = selectedPlatform,
                                        forceRefresh = true
                                    )
                                }
                            ) {
                                Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(if (bucket.refreshError == null) "刷新" else "重试")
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
                            if (bucket.refreshError != null) {
                                item(key = "explore_refresh_error", span = { GridItemSpan(maxLineSpan) }) {
                                    FeedRefreshErrorBanner(
                                        message = bucket.refreshError,
                                        onRetry = {
                                            loadRefresh(
                                                key = currentKey,
                                                platform = selectedPlatform,
                                                forceRefresh = true
                                            )
                                        }
                                    )
                                }
                            }

                            items(
                                items = bucket.displayedRooms,
                                key = { it.uniqueKey.lowercase(Locale.ROOT) }
                            ) { room ->
                                val saved = followedIndex.findMatchingRoom(room)
                                val displayRoom = room.copy(
                                    isFollowed = saved != null,
                                    isPinned = saved?.isPinned == true
                                )
                                LiveRoomCard(
                                    room = displayRoom,
                                    platformFilter = selectedPlatform,
                                    isFollowed = saved != null,
                                    onClick = { onEnterRoom(displayRoom) },
                                    onLongClick = { quickActionRoom = displayRoom }
                                )
                            }

                            if (bucket.isLoadingMore || bucket.isInitialLoading) {
                                item(key = "explore_loading_more", span = { GridItemSpan(maxLineSpan) }) {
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
                                                text = if (bucket.isInitialLoading) "正在加载其他平台" else "加载中",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                            } else if (bucket.appendError != null) {
                                item(key = "explore_append_error", span = { GridItemSpan(maxLineSpan) }) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 12.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        val retryPage = bucket.nextAppendPage
                                        val retryGeneration = bucket.refreshGeneration
                                        OutlinedButton(
                                            onClick = {
                                                loadAppend(
                                                    key = currentKey,
                                                    platform = selectedPlatform,
                                                    page = retryPage,
                                                    expectedGeneration = retryGeneration
                                                )
                                            }
                                        ) {
                                            Text("加载失败，重试")
                                        }
                                    }
                                }
                            } else if (bucket.shouldShowManualLoadMoreAction) {
                                item(key = "explore_manual_load_more", span = { GridItemSpan(maxLineSpan) }) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 12.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        val nextPage = bucket.nextAppendPage
                                        val nextGeneration = bucket.refreshGeneration
                                        OutlinedButton(
                                            onClick = {
                                                loadAppend(
                                                    key = currentKey,
                                                    platform = selectedPlatform,
                                                    page = nextPage,
                                                    expectedGeneration = nextGeneration
                                                )
                                            }
                                        ) {
                                            Text("加载更多")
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
        val saved = followedIndex.findMatchingRoom(target)
        val isFollowed = saved != null
        val isPinned = saved?.isPinned == true
        RoomQuickActionsSheet(
            room = target,
            isFollowed = isFollowed,
            isPinned = isPinned,
            onDismiss = { quickActionRoom = null },
            onEnterRoom = { onEnterRoom(target) },
            onToggleFollow = { bridge.setFollow(target, !isFollowed) },
            onTogglePin = { bridge.togglePinRoom(target.platform, saved?.roomId ?: target.roomId) }
        )
    }
}

@Composable
internal fun FeedRefreshErrorBanner(
    message: String,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.35f)),
        modifier = modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.CloudOff,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(18.dp)
            )
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            TextButton(
                onClick = onRetry,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
            ) {
                Text(
                    text = "重试",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

@Composable
private fun ExpressiveExploreTopBar(
    onOpenSearch: () -> Unit
) {
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
    ) {
        val fontScale = LocalDensity.current.fontScale
        val searchHint = when {
            maxWidth.value >= 104f + 236f * fontScale -> "搜索主播、房间号或链接"
            maxWidth.value >= 104f + 208f * fontScale -> "搜索主播或房间号"
            else -> "搜索"
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(
                        Brush.linearGradient(
                            colors = listOf(MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.secondary)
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
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Surface(
                onClick = onOpenSearch,
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.heightIn(min = 48.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Search,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = searchHint,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
                }
            }
        }
    }
}
