package io.github.kasuganobot.stream.ui.screens

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.ViewAgenda
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.kasuganobot.stream.core.model.FollowGroups
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.buildRoomIdentityIndex
import io.github.kasuganobot.stream.core.model.findMatchingRoom
import io.github.kasuganobot.stream.ui.StreamUiBridge
import io.github.kasuganobot.stream.ui.components.ExpressiveMorphChip
import io.github.kasuganobot.stream.ui.components.LiveRoomCard
import io.github.kasuganobot.stream.ui.components.RoomQuickActionsSheet
import java.util.Locale
import kotlinx.coroutines.launch

private enum class FavoriteStatusFilter(val label: String) {
    ALL("全部"),
    LIVE("直播中"),
    REPLAY("轮播"),
    OFFLINE("未开播")
}

@Composable
fun FavoritesScreen(
    bridge: StreamUiBridge,
    onEnterRoom: (LiveRoom) -> Unit,
    onJumpToExplore: () -> Unit,
    onJumpToSearch: () -> Unit
) {
    val preferences by bridge.preferences.collectAsState()
    val followedRooms by bridge.followedRooms.collectAsState()
    val groups by bridge.followGroups.collectAsState()
    var groupId by rememberSaveable { mutableStateOf<String?>(null) }
    var showGroups by rememberSaveable { mutableStateOf(false) }
    var groupTarget by remember { mutableStateOf<LiveRoom?>(null) }
    val activeGroupId = groupId?.takeIf { id ->
        groups.isNotEmpty() && (id == FollowGroups.UNGROUPED || groups.any { it.id == id })
    }
    val scope = rememberCoroutineScope()

    var selectedFilter by rememberSaveable { mutableStateOf(FavoriteStatusFilter.ALL) }
    var isRefreshing by remember { mutableStateOf(false) }
    var quickActionRoom by remember { mutableStateOf<LiveRoom?>(null) }
    val pullRefreshState = rememberPullToRefreshState()

    val sortedRooms = remember(followedRooms) {
        followedRooms.sortedWith(
            compareByDescending<LiveRoom> { it.isPinned }
                .thenBy { it.status.ordinal }
                .thenByDescending { it.viewerCount }
        )
    }
    val followedIndex = remember(sortedRooms) {
        sortedRooms.buildRoomIdentityIndex()
    }

    val groupedRooms = remember(sortedRooms, groups, activeGroupId) {
        FollowGroups.select(sortedRooms, groups, activeGroupId)
    }
    val liveCount = remember(groupedRooms) { groupedRooms.count { it.status == LiveStatus.LIVE } }
    val replayCount = remember(groupedRooms) { groupedRooms.count { it.status == LiveStatus.REPLAY } }
    val offlineCount = remember(groupedRooms) { groupedRooms.count { it.status == LiveStatus.OFFLINE } }

    val filteredRooms = remember(groupedRooms, selectedFilter) {
        when (selectedFilter) {
            FavoriteStatusFilter.ALL -> groupedRooms
            FavoriteStatusFilter.LIVE -> groupedRooms.filter { it.status == LiveStatus.LIVE }
            FavoriteStatusFilter.REPLAY -> groupedRooms.filter { it.status == LiveStatus.REPLAY }
            FavoriteStatusFilter.OFFLINE -> groupedRooms.filter { it.status == LiveStatus.OFFLINE }
        }
    }

    fun triggerParallelRefresh() {
        if (isRefreshing || followedRooms.isEmpty()) return
        isRefreshing = true
        scope.launch {
            bridge.refreshFollowedRooms(force = true)
            isRefreshing = false
        }
    }

    // Keep the animation clock idle when there is no manual refresh.
    val refreshIcon = if (isRefreshing) {
        val spinAngle by rememberInfiniteTransition(label = "refreshSpin").animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 850, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "refreshAngle"
        )
        Modifier.rotate(spinAngle)
    } else Modifier

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.statusBars)
    ) {
        // Summary Header with Live Count, Compact/Spacious Grid Toggle, and One-Tap Parallel Refresh
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Text(
                        text = "我的关注",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(
                                    if (liveCount > 0) Color(0xFF2EE59D) else MaterialTheme.colorScheme.outline
                                )
                        )
                        Text(
                            text = if (sortedRooms.isEmpty()) {
                                "尚未关注任何主播"
                            } else {
                                "${if (activeGroupId == null) "已关注" else "组内"} ${groupedRooms.size} 位 · $liveCount 位直播中"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    IconButton(onClick = { showGroups = true }) {
                        Icon(
                            Icons.Filled.FolderOpen,
                            contentDescription = "管理关注分组",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(
                        onClick = {
                            bridge.updatePreferences {
                                it.copy(compactFavorites = !it.compactFavorites)
                            }
                        }
                    ) {
                        Icon(
                            imageVector = if (preferences.compactFavorites) {
                                Icons.Filled.ViewAgenda
                            } else {
                                Icons.Filled.GridView
                            },
                            contentDescription = if (preferences.compactFavorites) "切换宽松卡片" else "切换紧凑网格",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    FilledTonalIconButton(
                        onClick = { triggerParallelRefresh() },
                        enabled = sortedRooms.isNotEmpty() && !isRefreshing
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = "并发刷新开播状态",
                            modifier = refreshIcon
                        )
                    }
                }
            }
        }

        // Status Filter Chips: 全部 / 直播中 / 轮播 / 未开播
        if (groups.isNotEmpty()) {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                item {
                    ExpressiveMorphChip(
                        selected = activeGroupId == null,
                        label = "全部关注",
                        onClick = { groupId = null }
                    )
                }
                items(groups, key = { it.id }) { group ->
                    ExpressiveMorphChip(
                        selected = group.id == activeGroupId,
                        label = group.name,
                        trailingBadge = group.roomKeys.size.toString(),
                        onClick = { groupId = group.id }
                    )
                }
                item {
                    ExpressiveMorphChip(
                        selected = activeGroupId == FollowGroups.UNGROUPED,
                        label = "未分组",
                        onClick = { groupId = FollowGroups.UNGROUPED }
                    )
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            ExpressiveMorphChip(
                selected = selectedFilter == FavoriteStatusFilter.ALL,
                label = FavoriteStatusFilter.ALL.label,
                trailingBadge = groupedRooms.size.toString(),
                onClick = { selectedFilter = FavoriteStatusFilter.ALL }
            )
            ExpressiveMorphChip(
                selected = selectedFilter == FavoriteStatusFilter.LIVE,
                label = FavoriteStatusFilter.LIVE.label,
                accentColor = Color(0xFF2EE59D),
                leadingDotColor = Color(0xFF2EE59D),
                trailingBadge = liveCount.toString(),
                onClick = { selectedFilter = FavoriteStatusFilter.LIVE }
            )
            ExpressiveMorphChip(
                selected = selectedFilter == FavoriteStatusFilter.REPLAY,
                label = FavoriteStatusFilter.REPLAY.label,
                accentColor = Color(0xFFFFB74D),
                leadingDotColor = Color(0xFFFFB74D),
                trailingBadge = replayCount.toString(),
                onClick = { selectedFilter = FavoriteStatusFilter.REPLAY }
            )
            ExpressiveMorphChip(
                selected = selectedFilter == FavoriteStatusFilter.OFFLINE,
                label = FavoriteStatusFilter.OFFLINE.label,
                accentColor = MaterialTheme.colorScheme.outline,
                trailingBadge = offlineCount.toString(),
                onClick = { selectedFilter = FavoriteStatusFilter.OFFLINE }
            )
        }

        PullToRefreshBox(
            isRefreshing = isRefreshing,
            onRefresh = { triggerParallelRefresh() },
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
            if (sortedRooms.isEmpty()) {
                FavoritesEmptyIllustration(
                    title = "你的关注列表还是空的",
                    subtitle = "在热门发现、分区或直播间中点击关注，即可在此一键并发刷新 B站 · 虎牙 · 斗鱼 · 抖音 · 快手 · Twitch · Kick 七大平台主播开播状态，并支持置顶常看主播。",
                    onJumpToExplore = onJumpToExplore,
                    onJumpToSearch = onJumpToSearch
                )
            } else if (filteredRooms.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = if (groupedRooms.isEmpty()) "这个分组里还没有主播"
                                else "当前没有「${selectedFilter.label}」状态的主播",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        if (groupedRooms.isEmpty()) {
                            FilledTonalButton(onClick = { showGroups = true }) { Text("管理分组") }
                        }
                        FilledTonalButton(onClick = {
                            selectedFilter = FavoriteStatusFilter.ALL
                            groupId = null
                        }) {
                            Text("查看全部已关注 (${sortedRooms.size})")
                        }
                    }
                }
            } else {
                val compact = preferences.compactFavorites
                BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                    val minCell = when {
                        maxWidth >= 680.dp -> if (compact) 168.dp else 216.dp
                        else -> if (compact) 132.dp else 164.dp
                    }
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(minSize = minCell),
                        contentPadding = PaddingValues(
                            start = 14.dp,
                            end = 14.dp,
                            top = 10.dp,
                            bottom = 24.dp
                        ),
                        horizontalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 10.dp),
                        verticalArrangement = Arrangement.spacedBy(if (compact) 10.dp else 12.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        items(
                            items = filteredRooms.distinctBy { it.uniqueKey.lowercase(Locale.ROOT) },
                            key = { it.uniqueKey.lowercase(Locale.ROOT) }
                        ) { room ->
                            LiveRoomCard(
                                room = room.copy(isFollowed = true),
                                isFollowed = true,
                                compact = compact,
                                onClick = { onEnterRoom(room) },
                                onLongClick = { quickActionRoom = room }
                            )
                        }
                    }
                }
            }
        }
    }

    quickActionRoom?.let { target ->
        val current = followedIndex.findMatchingRoom(target)
        val isFollowed = current != null
        val isPinned = current?.isPinned == true
        RoomQuickActionsSheet(
            room = current ?: target,
            isFollowed = isFollowed,
            isPinned = isPinned,
            onDismiss = { quickActionRoom = null },
            onEnterRoom = { onEnterRoom(current ?: target) },
            onToggleFollow = {
                bridge.setFollow(current ?: target, !isFollowed)
                if (isFollowed) quickActionRoom = null
            },
            onTogglePin = { bridge.togglePinRoom(target.platform, current?.roomId ?: target.roomId) },
            onSetGroups = { groupTarget = current ?: target }
        )
    }

    if (showGroups || groupTarget != null) {
        FollowGroupSheet(
            groups = groups,
            rooms = sortedRooms,
            target = groupTarget,
            onEdit = bridge::editFollowGroups,
            onDismiss = {
                showGroups = false
                groupTarget = null
            }
        )
    }
}

@Composable
private fun FavoritesEmptyIllustration(
    title: String,
    subtitle: String,
    onJumpToExplore: () -> Unit,
    onJumpToSearch: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(28.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Surface(
                    shape = RoundedCornerShape(32.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                    modifier = Modifier.size(104.dp)
                ) {}
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.size(72.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Filled.FavoriteBorder,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(34.dp)
                        )
                    }
                }
            }

            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground,
                textAlign = TextAlign.Center
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )

            Spacer(modifier = Modifier.height(4.dp))

            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = onJumpToExplore,
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Icon(Icons.Filled.Explore, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("去聚合发现")
                }
                FilledTonalButton(
                    onClick = onJumpToSearch,
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Icon(Icons.Filled.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("搜索 / 房间号直达")
                }
            }
        }
    }
}
