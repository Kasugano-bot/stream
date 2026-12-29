package io.github.kasuganobot.stream.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.kasuganobot.stream.core.model.FollowGroup
import io.github.kasuganobot.stream.core.model.FollowGroups
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.followKey
import io.github.kasuganobot.stream.ui.StreamUiBridge
import io.github.kasuganobot.stream.ui.components.PlatformAsyncImage
import io.github.kasuganobot.stream.ui.components.RoomQuickActionsSheet
import kotlinx.coroutines.launch

@Composable
fun FavoritesScreen(
    bridge: StreamUiBridge,
    onEnterRoom: (LiveRoom) -> Unit,
    onJumpToSearch: () -> Unit
) {
    val preferences by bridge.preferences.collectAsState()
    val followedRooms by bridge.followedRooms.collectAsState()
    val groups by bridge.followGroups.collectAsState()
    var groupId by rememberSaveable { mutableStateOf<String?>(null) }
    var filter by rememberSaveable { mutableStateOf(FavoriteStatusFilter.ALL) }
    var manageGroups by rememberSaveable { mutableStateOf(false) }
    var groupTarget by rememberSaveable { mutableStateOf<String?>(null) }
    var quickTarget by rememberSaveable { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    var refreshing by remember { mutableStateOf(false) }
    val refreshState = rememberPullToRefreshState()
    val rooms = remember(followedRooms) { followedRooms.orderedFavorites() }
    val activeGroup = groupId?.takeIf { id ->
        groups.isNotEmpty() && (id == FollowGroups.UNGROUPED || groups.any { it.id == id })
    }
    val grouped = remember(rooms, groups, activeGroup) { FollowGroups.select(rooms, groups, activeGroup) }
    val choices = remember(grouped, filter) { filter.choices(grouped) }
    val visible = remember(grouped, filter) { filter.select(grouped) }
    val commonStatus = if (choices.isEmpty()) grouped.firstOrNull()?.status else null
    val list = preferences.compactFavorites

    fun selectGroup(id: String?) {
        groupId = id
        filter = FavoriteStatusFilter.ALL
    }

    fun refresh() {
        if (refreshing || rooms.isEmpty()) return
        refreshing = true
        scope.launch {
            try {
                bridge.refreshFollowedRooms(force = true)
            } finally {
                refreshing = false
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.statusBars)
    ) {
        FavoritesHeader(
            groups = groups, activeGroup = activeGroup, hasRooms = rooms.isNotEmpty(),
            commonStatus = commonStatus, groupSize = grouped.size,
            list = list, refreshing = refreshing, onGroup = ::selectGroup, onRefresh = ::refresh,
            onManage = { manageGroups = true },
            onLayout = { bridge.updatePreferences { it.copy(compactFavorites = !it.compactFavorites) } }
        )
        if (rooms.isEmpty()) {
            FavoritesEmpty("还没有关注的主播", "搜索主播", search = true, onClick = onJumpToSearch)
            return@Column
        }
        if (choices.isNotEmpty()) {
            FavoriteFilters(choices, filter) { filter = it }
        }

        PullToRefreshBox(
            isRefreshing = refreshing, onRefresh = ::refresh, state = refreshState,
            modifier = Modifier.fillMaxWidth().weight(1f),
            indicator = {
                PullToRefreshDefaults.LoadingIndicator(
                    state = refreshState, isRefreshing = refreshing, modifier = Modifier.align(Alignment.TopCenter)
                )
            }
        ) {
            when {
                grouped.isEmpty() -> FavoritesEmpty("分组里还没有主播", "查看全部关注") { selectGroup(null) }
                visible.isEmpty() -> FavoritesEmpty("暂无${filter.label}的主播", "查看全部") {
                    filter = FavoriteStatusFilter.ALL
                }
                else -> key(activeGroup, filter, list) {
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(if (list) 320.dp else 152.dp),
                        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 24.dp),
                        horizontalArrangement = Arrangement.spacedBy(if (list) 28.dp else 12.dp),
                        verticalArrangement = Arrangement.spacedBy(if (list) 4.dp else 18.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        items(visible, key = { it.followKey }) { room ->
                            FavoriteRoom(
                                room = room, list = list,
                                showStatus = filter == FavoriteStatusFilter.ALL && commonStatus == null,
                                onEnter = { onEnterRoom(room) }, onManage = { quickTarget = room.followKey }
                            )
                        }
                    }
                }
            }
        }
    }

    quickTarget?.let { target ->
        remember(rooms, target) { rooms.favoriteTarget(target) }?.let { room ->
            RoomQuickActionsSheet(
                room = room, isFollowed = true, isPinned = room.isPinned,
                onDismiss = { quickTarget = null },
                onEnterRoom = null,
                onToggleFollow = { quickTarget = null; bridge.setFollow(room, false) },
                onTogglePin = { quickTarget = null; bridge.togglePinRoom(room.platform, room.roomId) },
                onSetGroups = { groupTarget = room.followKey }
            )
        }
    }
    groupTarget?.let { target ->
        remember(rooms, target) { rooms.favoriteTarget(target) }?.let { room ->
            FollowGroupSheet(groups, rooms, room, bridge::editFollowGroups) { groupTarget = null }
        }
    }
    if (manageGroups) {
        FollowGroupSheet(groups, rooms, null, bridge::editFollowGroups) { manageGroups = false }
    }
}

@Composable
private fun FavoritesHeader(
    groups: List<FollowGroup>,
    activeGroup: String?,
    hasRooms: Boolean,
    commonStatus: LiveStatus?,
    groupSize: Int,
    list: Boolean,
    refreshing: Boolean,
    onGroup: (String?) -> Unit,
    onRefresh: () -> Unit,
    onManage: () -> Unit,
    onLayout: () -> Unit
) {
    var groupMenu by remember { mutableStateOf(false) }
    var actions by remember { mutableStateOf(false) }
    val canFilter = groups.isNotEmpty() && hasRooms
    val title = when {
        !canFilter || activeGroup == null -> "关注"
        activeGroup == FollowGroups.UNGROUPED -> "未分组"
        else -> groups.first { it.id == activeGroup }.name
    }
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 6.dp, top = 6.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.weight(1f)) {
            FlowRow(
                Modifier.heightIn(min = 48.dp)
                    .then(if (canFilter) Modifier.clickable(onClickLabel = "切换分组") { groupMenu = true } else Modifier),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.Center,
                itemVerticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false).semantics { heading() }
                    )
                    if (canFilter) Icon(Icons.Filled.ExpandMore, null, Modifier.padding(start = 4.dp))
                }
                if (commonStatus != null) FavoriteStatus(commonStatus, overlay = false, count = groupSize)
            }
            if (canFilter && groupMenu) {
                DropdownMenu(expanded = true, onDismissRequest = { groupMenu = false }) {
                    val entries = listOf(null to "全部关注") + groups.map { it.id to it.name } +
                        (FollowGroups.UNGROUPED to "未分组")
                    entries.forEach { (id, label) ->
                        DropdownMenuItem(
                            text = { Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                            trailingIcon = { if (id == activeGroup) Icon(Icons.Filled.Check, "已选中") },
                            onClick = { groupMenu = false; onGroup(id) }
                        )
                    }
                }
            }
        }
        if (hasRooms) {
            IconButton(onClick = onLayout) {
                Icon(
                    if (list) Icons.Filled.GridView else Icons.AutoMirrored.Filled.List,
                    if (list) "切换到网格" else "切换到列表"
                )
            }
            Box {
                IconButton(onClick = { actions = true }) { Icon(Icons.Filled.MoreHoriz, "更多操作") }
                DropdownMenu(expanded = actions, onDismissRequest = { actions = false }) {
                    DropdownMenuItem(
                        text = { Text(if (groups.isEmpty()) "新建分组" else "管理分组") },
                        leadingIcon = { Icon(Icons.Filled.FolderOpen, null) },
                        onClick = { actions = false; onManage() }
                    )
                    DropdownMenuItem(
                        text = { Text("刷新状态") }, leadingIcon = { Icon(Icons.Filled.Refresh, null) },
                        enabled = !refreshing, onClick = { actions = false; onRefresh() }
                    )
                }
            }
        } else {
            IconButton(onClick = onManage) {
                Icon(Icons.Filled.FolderOpen, if (groups.isEmpty()) "新建分组" else "管理分组")
            }
        }
    }
}

@Composable
private fun FavoriteFilters(
    choices: List<Pair<FavoriteStatusFilter, Int>>,
    selected: FavoriteStatusFilter,
    onSelect: (FavoriteStatusFilter) -> Unit
) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).selectableGroup()
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        choices.forEach { (filter, count) ->
            val active = selected == filter
            Box(
                modifier = Modifier.heightIn(min = 48.dp).selectable(
                    selected = active, role = Role.Tab, onClick = { onSelect(filter) }
                ),
                contentAlignment = Alignment.Center
            ) {
                Row(
                    Modifier.background(
                        if (active) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                        CircleShape
                    ).padding(horizontal = 13.dp, vertical = 7.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val ink = if (active) MaterialTheme.colorScheme.onPrimaryContainer
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    Text(
                        filter.label, color = ink, style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium
                    )
                    Text(count.toString(), color = ink, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
private fun FavoriteRoom(
    room: LiveRoom,
    list: Boolean,
    showStatus: Boolean,
    onEnter: () -> Unit,
    onManage: () -> Unit
) {
    val action = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).semantics {
        if (!showStatus) stateDescription = room.status.favoriteLabel
    }.combinedClickable(
        onClickLabel = "进入直播间", onClick = onEnter,
        onLongClickLabel = "管理关注", onLongClick = onManage
    )
    val name = room.favoriteName()
    if (list) {
        Row(
            action.padding(vertical = 9.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            PlatformAsyncImage(
                url = room.streamerAvatar.ifBlank { room.coverUrl }, platform = room.platform,
                contentDescription = null, fallbackText = name, widthPx = 144, heightPx = 144,
                modifier = Modifier.size(48.dp).clip(CircleShape)
            )
            FavoriteCaption(room, name, Modifier.weight(1f))
            if (showStatus) FavoriteStatus(room.status, overlay = false)
        }
    } else {
        Column(action, verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(14.dp))) {
                PlatformAsyncImage(
                    url = room.coverUrl.ifBlank { room.streamerAvatar }, platform = room.platform,
                    contentDescription = null, fallbackText = name, modifier = Modifier.fillMaxSize()
                )
                if (showStatus) Box(Modifier.padding(7.dp)) { FavoriteStatus(room.status, overlay = true) }
            }
            FavoriteCaption(room, name, Modifier.fillMaxWidth().padding(horizontal = 3.dp))
        }
    }
}

@Composable
private fun FavoriteCaption(room: LiveRoom, name: String, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (room.isPinned) Icon(
                Icons.Filled.PushPin, "已置顶", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp)
            )
            Text(
                text = name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis
            )
        }
        Text(
            text = room.favoriteSubtitle(), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis
        )
    }
}

private val LiveStatus.favoriteLabel: String
    get() = when (this) {
        LiveStatus.LIVE -> FavoriteStatusFilter.LIVE.label
        LiveStatus.REPLAY -> FavoriteStatusFilter.REPLAY.label
        LiveStatus.OFFLINE -> FavoriteStatusFilter.OFFLINE.label
    }

@Composable
private fun FavoriteStatus(status: LiveStatus, overlay: Boolean, count: Int? = null) {
    val style = if (overlay) Modifier.background(Color.Black.copy(alpha = 0.68f), CircleShape)
        .padding(horizontal = 8.dp, vertical = 3.dp) else Modifier
    Row(style, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (status == LiveStatus.LIVE) {
            Box(Modifier.size(6.dp).background(if (overlay) Color(0xFF49E6AD) else Color(0xFF12AB7A), CircleShape))
        }
        Text(
            text = if (count == null) status.favoriteLabel else "$count 位${status.favoriteLabel}",
            style = if (overlay) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelMedium,
            color = if (overlay) Color.White else MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1
        )
    }
}

@Composable
private fun FavoritesEmpty(title: String, action: String, search: Boolean = false, onClick: () -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically)
    ) {
        Icon(
            imageVector = if (search) Icons.Filled.FavoriteBorder else Icons.Filled.FolderOpen,
            contentDescription = null, tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.background(MaterialTheme.colorScheme.primaryContainer, CircleShape)
                .padding(20.dp).size(34.dp)
        )
        Text(
            title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center
        )
        Button(onClick = onClick) {
            if (search) {
                Icon(Icons.Filled.Search, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
            }
            Text(action)
        }
    }
}
