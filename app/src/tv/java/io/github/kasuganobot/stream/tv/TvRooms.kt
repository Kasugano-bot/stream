package io.github.kasuganobot.stream.tv

import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Category
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.platform.RoomPageResult
import io.github.kasuganobot.stream.ui.StreamUiBridge
import io.github.kasuganobot.stream.ui.components.PlatformThumbnail
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

private suspend fun StreamUiBridge.fetch(source: TvSource, refresh: Boolean): Result<RoomPageResult> {
    val (platform, category, keyword, page) = source
    return try {
        when {
            category != null -> loadCategoryRoomPage(category, page, refresh)
            keyword.isNotBlank() -> searchPlatform(platform, keyword, page).map { RoomPageResult(it, null) }
            else -> loadExploreRoomPage(platform, page, refresh)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Result.failure(failure)
    }
}

@Composable
internal fun TvPlatforms(browser: TvBrowser, trailing: (@Composable () -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Platform.entries.forEach { platform ->
            TvButton(
                platform.id, platform.shortName,
                Modifier.tvRowEdges(platform == Platform.entries.first(), trailing == null && platform == Platform.entries.last()),
                compact = true,
                chosen = browser.source.platform == platform, plain = true
            ) {
                if (browser.source.platform != platform || browser.source.category != null) {
                    browser.setSource(browser.source.changePlatform(platform))
                }
            }
        }
        Spacer(Modifier.weight(1f))
        trailing?.invoke()
    }
}

@Composable
internal fun TvRooms(bridge: StreamUiBridge, browser: TvBrowser, columns: Int, play: (TvChannels) -> Unit) {
    val tab = browser.tab
    val source = browser.source
    val remote = tab == TvTab.EXPLORE || tab == TvTab.SEARCH
    val scope = rememberCoroutineScope()
    var refreshing by remember { mutableStateOf(false) }
    var followFailed by remember { mutableStateOf(false) }
    val failed = if (remote) browser.failed else followFailed
    var clear by remember { mutableStateOf(false) }
    val focus = browser.focus

    fun reload() {
        if (tab == TvTab.FOLLOWS) {
            if (!refreshing) scope.launch {
                refreshing = true
                try {
                    followFailed = bridge.refreshFollowedRooms().isFailure
                } finally {
                    refreshing = false
                }
            }
        } else if (browser.page != null) {
            browser.setSource(source, "refresh", refresh = true)
        }
    }

    val request = browser.request
    if (remote) LaunchedEffect(request) {
        if (browser.page != null || browser.request != request) return@LaunchedEffect
        val result = bridge.fetch(source, browser.forceRefresh)
        ensureActive()
        browser.acceptPage(request, result)
    }

    val rooms = when (tab) {
        TvTab.FOLLOWS -> followedRooms(bridge, browser)
        TvTab.HISTORY -> bridge.watchHistory.collectAsStateWithLifecycle().value
        else -> browser.page?.rooms.orEmpty()
    }
    val more = remote && (browser.page?.hasMore ?: rooms.isNotEmpty())
    val restore = browser.restoreRoom
    val restoredIndex = if (restore != null) rooms.indexOfFirst { it.uniqueKey == restore } else -1
    val offset = if (restoredIndex >= 0) restoredIndex else browser.first
    val page = TvPage(rooms.size, 2 * columns, offset, source.page, more)
    val loading = remote && browser.page == null
    if (restore != null && !loading) {
        LaunchedEffect(restore) {
            browser.first = page.start
            browser.restoreRoom = null
            if (rooms.isEmpty()) focus.pending = tab.name
        }
    }

    fun turn(step: Int) {
        val (targetPage, first) = page.turn(step) ?: return
        if (targetPage != source.page) {
            browser.setSource(source.copy(page = targetPage), "room", first)
        } else {
            browser.first = first
            focus.pending = "room"
        }
    }

    if (clear) {
        TvModal("cancel", { clear = false }) {
            TvConfirmation("清空观看历史？", "这台设备上的观看记录将被删除，已关注的主播会保留。", "清空历史", { clear = false }) {
                bridge.clearWatchHistory()
                clear = false
                browser.first = 0
                focus.pending = tab.name
            }
        }
    }

    Column(
        Modifier.fillMaxSize().onPreviewKeyEvent { event ->
            val key = event.nativeKeyEvent
            val step = when (key.keyCode) {
                KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_CHANNEL_UP -> -1
                KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> 1
                else -> return@onPreviewKeyEvent false
            }
            if (!loading && key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) turn(step)
            true
        },
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (remote) {
            TvPlatforms(browser) {
                if (tab == TvTab.SEARCH) {
                    TvButton("query", source.keyword, Modifier.widthIn(max = 122.dp), Icons.Outlined.Search, compact = true) {
                        browser.select(TvTab.SEARCH)
                    }
                } else {
                    TvButton(
                        "categories", source.category?.name ?: "分区", Modifier.widthIn(max = 122.dp),
                        Icons.Outlined.Category, chosen = source.category != null, compact = true
                    ) {
                        browser.choosingCategory = true
                        focus.pending = "categories"
                    }
                }
                TvButton("refresh", "刷新", Modifier.tvRowEdges(false, true), Icons.Outlined.Refresh, compact = true, onClick = ::reload)
            }
        } else {
            Row(Modifier.fillMaxWidth().height(34.dp), verticalAlignment = Alignment.CenterVertically) {
                TvLabel(if (tab == TvTab.FOLLOWS) "我的关注" else "最近观看", 20, bold = true)
                TvLabel("   ${rooms.size} 个直播间", 14, color = Muted)
                Spacer(Modifier.weight(1f))
                if (tab == TvTab.FOLLOWS) {
                    if (failed) TvLabel("刷新失败，已保留原列表   ", 14, color = Muted)
                    TvButton(
                        "refresh", if (refreshing) "刷新中…" else "刷新状态",
                        icon = Icons.Outlined.Refresh, compact = true, onClick = ::reload
                    )
                } else if (rooms.isNotEmpty()) {
                    TvButton("clear", "清空历史", icon = Icons.Outlined.DeleteOutline, compact = true) {
                        clear = true
                    }
                }
            }
        }
        Box(Modifier.weight(1f)) {
            when {
                loading -> TvStatus("正在加载${source.platform.shortName}直播…")
                rooms.isEmpty() && !remote -> TvStatus(
                    if (tab == TvTab.FOLLOWS) "还没有关注主播" else "还没有观看记录",
                    if (tab == TvTab.FOLLOWS) "在直播间按确定键，选择「关注」即可收藏。" else "看过的直播间会出现在这里。",
                    "去发现"
                ) { browser.select(TvTab.EXPLORE) }
                rooms.isEmpty() -> TvStatus(
                    when {
                        failed -> "暂时无法加载${source.platform.shortName}"
                        source.page > 1 -> "已到最后一页"
                        tab == TvTab.SEARCH -> "没有找到相关直播间"
                        else -> "当前暂无直播"
                    },
                    if (failed) "请检查网络，稍后重试或切换平台。" else "可以试试其他平台或分区。",
                    if (failed) "重试" else if (source.page > 1) "返回上一页" else "刷新"
                ) { if (source.page > 1 && !failed) turn(-1) else reload() }
                else -> Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    repeat(2) { row ->
                        Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                            repeat(columns) { col ->
                                val index = page.start + row * columns + col
                                if (index < page.end) {
                                    val room = rooms[index]
                                    val anchor = if (restoredIndex >= 0) restoredIndex else page.start
                                    key(room.uniqueKey, index) {
                                        RoomCard(
                                            if (index == anchor) "room" else "room:$index",
                                            room, Modifier.weight(1f).fillMaxSize()
                                                .tvRowEdges(col == 0, col == columns - 1 || index == page.end - 1)
                                        ) { play(TvChannels(rooms, index)) }
                                    }
                                } else Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().height(34.dp), verticalAlignment = Alignment.CenterVertically) {
            TvLabel("方向键选择    确定进入    数字键直达", 13, color = Muted)
            Spacer(Modifier.weight(1f))
            if (!loading && (page.canGoBack || page.canAdvance)) {
                val count = if (page.size == 0) "" else "${page.start + 1}–${page.end} / ${page.size}"
                TvLabel(if (remote) "第 ${source.page} 页    $count" else count, 13, color = Muted)
                if (page.canGoBack) TvButton("prev", "上一屏", Modifier.padding(start = 10.dp), compact = true) { turn(-1) }
                if (page.canAdvance) TvButton("next", "下一屏", Modifier.padding(start = 10.dp), compact = true) { turn(1) }
            }
        }
    }
}

@Composable
private fun followedRooms(bridge: StreamUiBridge, browser: TvBrowser): List<LiveRoom> {
    val latest by bridge.followedRooms.collectAsStateWithLifecycle()
    var displayed by remember { mutableStateOf(latest) }
    // Commit the order and the return target together. The user may already be
    // several cards away from Refresh when the status requests complete.
    LaunchedEffect(latest) {
        if (latest != displayed) {
            browser.reconcileFollows(displayed, latest)
            displayed = latest
        }
    }
    return displayed
}

@Composable
private fun RoomCard(id: String, room: LiveRoom, modifier: Modifier, onClick: () -> Unit) {
    val shade = remember { Brush.verticalGradient(listOf(Color.Transparent, Color(0xEA05080D))) }
    TvTarget(id, onClick, modifier, roomKey = room.uniqueKey) { focused ->
        Column(
            Modifier.fillMaxSize().clip(TvShape).background(if (focused) Mint else Panel)
                .then(if (focused) Modifier.border(3.dp, Mint, TvShape) else Modifier)
        ) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                PlatformThumbnail(
                    room.coverUrl.ifBlank { room.streamerAvatar }, null, Modifier.fillMaxSize(),
                    room.platform, widthPx = 320
                ) {
                    Box(Modifier.fillMaxSize().background(AccentPanel), contentAlignment = Alignment.Center) {
                        TvLabel(room.streamerName.take(2), 20, bold = true)
                    }
                }
                Row(
                    Modifier.align(Alignment.TopStart).padding(8.dp).background(Color(0xC5090E17), RoundedCornerShape(5.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(Modifier.size(6.dp).background(when (room.status) {
                        LiveStatus.LIVE -> Color(0xFFFF586E)
                        LiveStatus.REPLAY -> Mint
                        LiveStatus.OFFLINE -> Muted
                    }, CircleShape))
                    TvLabel(when (room.status) {
                        LiveStatus.OFFLINE -> "未开播"
                        LiveStatus.REPLAY -> "轮播"
                        LiveStatus.LIVE -> room.platform.shortName
                    }, 12, bold = true)
                }
                Row(
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(shade)
                        .padding(start = 10.dp, end = 10.dp, top = 15.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    TvLabel(room.streamerName, 14, Modifier.weight(1f), White, true)
                    if (room.onlineText.isNotBlank() && room.onlineText != "0" && room.status == LiveStatus.LIVE) {
                        TvIcon(Icons.Outlined.Visibility, null, Modifier.size(13.dp), tint = White)
                        TvLabel(room.onlineText.take(9), 12)
                    }
                }
            }
            TvLabel(
                room.title.ifBlank { room.streamerName }, 14,
                Modifier.padding(horizontal = 10.dp, vertical = 7.dp), if (focused) Ink else White, focused
            )
        }
    }
}
