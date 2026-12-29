package io.github.kasuganobot.stream.tv

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material.icons.filled.HourglassEmpty
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.text.TextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kasuganobot.stream.core.model.DecodeMode
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.PlaybackSleepTimer
import io.github.kasuganobot.stream.core.model.matchesSameRoom
import io.github.kasuganobot.stream.core.media.TV_FULL_HD_UNAVAILABLE
import io.github.kasuganobot.stream.player.StreamPlayerController
import io.github.kasuganobot.stream.player.forVideoOutput
import io.github.kasuganobot.stream.ui.LiveRoomUiState
import io.github.kasuganobot.stream.ui.StreamUiBridge

private val PlayerMint = Color(0xFF65F5D2)
private val PlayerInk = Color(0xFF0B1018)
private val PlayerPanel = Color(0xF9171F2E)
private val PlayerMuted = Color(0xFFD3DDEB)
private val PlayerScrim = Color(0xEF070A10)
private val PlayerTileShape = RoundedCornerShape(12.dp)
private val PlayerHeaderShade = Brush.verticalGradient(listOf(PlayerScrim, Color(0xBB070A10), Color.Transparent))
private val PlayerFooterShade = Brush.verticalGradient(listOf(Color.Transparent, PlayerScrim, PlayerScrim))

@Composable
internal fun TvPlayerPanels(
    bridge: StreamUiBridge,
    live: LiveRoomUiState,
    timer: PlaybackSleepTimer?,
    transport: TvTransport,
    focus: TvPlayerFocus,
    options: List<TvPlayerChoice>,
    canZap: Boolean,
    intro: Boolean,
    nodePanel: TvPlayerNodePanel?,
    onSelect: (TvPlayerFocus) -> Unit
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val side = maxWidth * 0.045f
        val edge = maxHeight * 0.05f
        val control = focus.control
        if (nodePanel != null) {
            PlayerNodePanel(
                nodePanel, compact = maxHeight < 400.dp,
                modifier = Modifier.align(Alignment.CenterEnd).padding(end = side)
                    .width((maxWidth * 0.44f).coerceIn(356.dp, 422.dp))
            ) { onSelect(focus) }
            return@BoxWithConstraints
        }
        val index = options.indexOfFirst { it.id == focus.optionId }
        if (control != null && index >= 0) {
            PlayerOptions(
                control, options, index, maxHeight - edge * 2, onSelect,
                Modifier.align(Alignment.CenterEnd).padding(end = side)
                    .width((maxWidth * 0.38f).coerceIn(306.dp, 380.dp))
            )
            return@BoxWithConstraints
        }
        val details = intro || control != null || transport != TvTransport.STOP
        if (details) {
            PlayerHeader(live, side, edge, Modifier.align(Alignment.TopCenter))
        }
        PlayerNotice(live, transport, Modifier.align(Alignment.Center))
        val zap = if (canZap) "     ↑ ↓ 换台" else ""
        if (control != null) {
            PlayerBar(
                bridge, live, timer, transport, control, "← → 选择     确定 操作$zap     返回 收起",
                side, edge, onSelect, Modifier.align(Alignment.BottomCenter)
            )
        } else if (details) {
            PlayerText(
                "确定  打开控制栏$zap     返回  退出播放", 16,
                Modifier.align(Alignment.BottomCenter).padding(bottom = edge)
                    .background(PlayerPanel, PlayerTileShape).padding(horizontal = 20.dp, vertical = 11.dp)
            )
        }
    }
}

@Composable
private fun PlayerHeader(live: LiveRoomUiState, side: Dp, edge: Dp, modifier: Modifier) {
    val room = live.room ?: return
    Row(
        modifier.fillMaxWidth().background(PlayerHeaderShade)
            .padding(start = side, end = side, top = edge, bottom = 38.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PlayerText(
                    room.platform.shortName, 14,
                    Modifier.background(PlayerMint, RoundedCornerShape(6.dp)).padding(horizontal = 9.dp, vertical = 2.dp),
                    PlayerInk, FontWeight.Bold
                )
                val byline = listOf(room.streamerName, room.areaName).filter { it.isNotBlank() }.joinToString("  ·  ")
                PlayerText(byline, 16, color = PlayerMuted)
            }
            PlayerText(room.title.ifBlank { room.streamerName }, 24, weight = FontWeight.Bold)
        }
        live.stream?.let { stream ->
            Column(Modifier.widthIn(max = 260.dp), horizontalAlignment = Alignment.End) {
                val (width, height) = live.videoSize
                val pixels = if (width > 0 && height > 0) "  ·  ${width}×$height" else ""
                PlayerText(stream.currentQuality.name + pixels, 17, weight = FontWeight.SemiBold)
                PlayerText("${live.displayedLine?.name.orEmpty()}  ·  ${live.decoderBadgeLabel}", 15, color = PlayerMuted)
            }
        }
    }
}

// Only surface a fixed hint. Extractor errors can also include network addresses and credentials.
internal fun LiveRoomUiState.tvRequestLimited(): Boolean {
    val reason = errorMessage ?: return false
    if (!roomDetailFailed && !isResolveError) return false
    return "请求过快" in reason || "请求过于频繁" in reason || "访问过于频繁" in reason ||
        "请求频繁" in reason || "HTTP 429" in reason
}

@Composable
private fun PlayerNotice(live: LiveRoomUiState, transport: TvTransport, modifier: Modifier) {
    val limited = live.openingNetworkWait == null && live.tvRequestLimited()
    val title = when {
        live.openingNetworkWait != null -> "等待网络恢复"
        limited -> "平台暂时限制了请求"
        live.roomDetailFailed -> "无法获取直播间信息"
        live.checkingOfflineRoom -> "正在查询开播状态"
        live.roomRetryAtMs != null -> when (live.room?.status) {
            LiveStatus.OFFLINE -> "主播暂未开播"
            LiveStatus.REPLAY -> "轮播暂不可用"
            else -> "直播源暂不可用"
        }
        live.errorMessage == TV_FULL_HD_UNAVAILABLE -> TV_FULL_HD_UNAVAILABLE
        live.errorMessage == StreamPlayerController.UNSUPPORTED_VIDEO -> StreamPlayerController.UNSUPPORTED_VIDEO
        live.errorMessage != null -> if (live.isResolveError) "无法获取直播源" else "播放遇到问题"
        live.stallRecoveryNotice != null -> "正在恢复播放"
        live.isPlaying -> return
        live.isResolvingStream || live.isLoadingRoom -> "正在连接直播间"
        live.isBuffering -> "正在缓冲"
        transport == TvTransport.PLAY -> "已停止播放"
        else -> "正在准备播放"
    }
    val detail = when {
        limited -> "请稍后重试，或按返回选择其他平台"
        live.errorMessage == TV_FULL_HD_UNAVAILABLE -> "按确定，在「清晰度」中手动选择其他档位"
        live.errorMessage == StreamPlayerController.UNSUPPORTED_VIDEO -> "按确定，选择较低清晰度或切换线路"
        transport == TvTransport.WAIT && (live.roomRetryAtMs != null || live.resolveRetryAtMs != null) ->
            "稍后可在控制栏重试"
        transport == TvTransport.RETRY && live.stream != null -> "可重试或切换线路与解码方式"
        transport == TvTransport.RETRY -> "可在控制栏重新连接"
        transport == TvTransport.PLAY -> "重新播放将回到直播进度"
        else -> null
    }
    val icon = when (transport) {
        TvTransport.PLAY -> Icons.Filled.PlayArrow
        TvTransport.RETRY -> Icons.Filled.Refresh
        TvTransport.WAIT -> if (live.errorMessage != null) Icons.Filled.ErrorOutline else Icons.Filled.LiveTv
        TvTransport.STOP -> Icons.Filled.HourglassEmpty
    }
    Row(
        modifier.background(PlayerPanel, PlayerTileShape).padding(horizontal = 24.dp, vertical = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        TvIcon(icon, contentDescription = null, tint = PlayerMint, modifier = Modifier.size(30.dp))
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            PlayerText(title, 20, weight = FontWeight.SemiBold)
            if (detail != null) PlayerText(detail, 15, color = PlayerMuted)
        }
    }
}

@Composable
private fun PlayerBar(
    bridge: StreamUiBridge,
    live: LiveRoomUiState,
    timer: PlaybackSleepTimer?,
    transport: TvTransport,
    control: TvPlayerControl,
    guide: String,
    side: Dp,
    edge: Dp,
    onSelect: (TvPlayerFocus) -> Unit,
    modifier: Modifier
) {
    // Collect these only while the bar is visible. Chat and bitrate streams are never subscribed.
    val preferences by bridge.preferences.collectAsStateWithLifecycle()
    val follows by bridge.followedRooms.collectAsStateWithLifecycle()
    val followed = remember(live.room, follows) {
        live.room?.let { room -> follows.any { it.matchesSameRoom(room) } } == true
    }
    val canFollow = live.room != null && !live.isLoadingRoom && !live.roomDetailFailed
    val danmaku = preferences.danmakuConfig.enabled
    val canChooseQuality = live.stream?.qualities?.any { !it.isAudioOnly } == true
    val canChooseLine = !live.stream?.lines.isNullOrEmpty()
    val detail = when (control) {
        TvPlayerControl.HIDE -> "收起控制栏"
        TvPlayerControl.PLAYBACK -> when (transport) {
            TvTransport.PLAY -> "回到直播进度"
            TvTransport.STOP -> "停止播放，保留直播间"
            TvTransport.WAIT -> "稍后可重新连接"
            TvTransport.RETRY -> "重新连接直播间"
        }
        TvPlayerControl.QUALITY -> if (canChooseQuality) "清晰度  ·  ${live.stream.currentQuality.name}" else "暂无可选清晰度"
        TvPlayerControl.LINE -> if (canChooseLine) "线路  ·  ${live.displayedLine?.name}" else "暂无可选线路"
        TvPlayerControl.ASPECT -> "画面比例  ·  ${live.aspectMode.forVideoOutput(LocalView.current.isHardwareAccelerated).displayName}"
        TvPlayerControl.DECODE -> if (live.decodeMode == DecodeMode.HARDWARE_DEFAULT) "硬件解码优先" else "软件解码"
        TvPlayerControl.DANMAKU -> if (danmaku) "关闭弹幕" else "开启弹幕"
        TvPlayerControl.FOLLOW -> when {
            !canFollow -> "获取直播间信息后可关注"
            followed -> "取消关注此主播"
            else -> "关注此主播"
        }
        TvPlayerControl.NODE -> if (live.canShowPlaybackDetails) "查看当前播放节点" else "开始播放后可查看节点"
        TvPlayerControl.TIMER -> if (timer == null) "定时停止播放" else {
            val minutes = (timer.remainingSeconds(SystemClock.elapsedRealtime()) + 59) / 60
            "约 $minutes 分钟后停止播放"
        }
    }
    Column(
        modifier.fillMaxWidth().background(PlayerFooterShade)
            .padding(start = side, end = side, top = 44.dp, bottom = edge),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            PlayerText(detail, 17, Modifier.weight(1f), weight = FontWeight.SemiBold)
            PlayerText(guide, 14, color = PlayerMuted)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            TvPlayerControl.entries.forEach { item ->
                val enabled = when (item) {
                    TvPlayerControl.QUALITY -> canChooseQuality
                    TvPlayerControl.LINE -> canChooseLine
                    TvPlayerControl.FOLLOW -> canFollow
                    TvPlayerControl.NODE -> live.canShowPlaybackDetails
                    TvPlayerControl.PLAYBACK -> transport != TvTransport.WAIT
                    else -> true
                }
                val active = when (item) {
                    TvPlayerControl.DANMAKU -> danmaku
                    TvPlayerControl.FOLLOW -> followed
                    TvPlayerControl.TIMER -> timer != null
                    else -> false
                }
                val label = when (item) {
                    TvPlayerControl.PLAYBACK -> transport.label
                    TvPlayerControl.FOLLOW -> if (followed) "已关注" else "关注"
                    TvPlayerControl.DANMAKU -> if (danmaku) "弹幕开" else "弹幕关"
                    else -> item.title
                }
                val focused = item == control
                val color = when {
                    focused -> PlayerInk
                    !enabled -> Color(0xFF9AA9BD)
                    active -> PlayerMint
                    else -> Color.White
                }
                Column(
                    Modifier.weight(1f).height(70.dp).playerButton(focused, enabled) { onSelect(TvPlayerFocus(item)) },
                    verticalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    TvIcon(item.icon(transport, followed), null, Modifier.size(24.dp), tint = color)
                    PlayerText(label, 16, color = color, weight = FontWeight.SemiBold)
                }
            }
        }
    }
}

private fun TvPlayerControl.icon(transport: TvTransport, followed: Boolean): ImageVector = when (this) {
    TvPlayerControl.HIDE -> Icons.Filled.KeyboardArrowDown
    TvPlayerControl.PLAYBACK -> when (transport) {
        TvTransport.STOP -> Icons.Filled.Stop
        TvTransport.PLAY -> Icons.Filled.PlayArrow
        TvTransport.RETRY -> Icons.Filled.Refresh
        TvTransport.WAIT -> Icons.Filled.HourglassEmpty
    }
    TvPlayerControl.QUALITY -> Icons.Filled.HighQuality
    TvPlayerControl.LINE -> Icons.Filled.Dns
    TvPlayerControl.ASPECT -> Icons.Filled.AspectRatio
    TvPlayerControl.DECODE -> Icons.Filled.Memory
    TvPlayerControl.DANMAKU -> Icons.Filled.Subtitles
    TvPlayerControl.FOLLOW -> if (followed) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder
    TvPlayerControl.NODE -> Icons.Filled.Language
    TvPlayerControl.TIMER -> Icons.Filled.Bedtime
}

@Composable
private fun PlayerNodePanel(
    panel: TvPlayerNodePanel,
    compact: Boolean,
    modifier: Modifier,
    onConfirm: () -> Unit
) {
    val node = panel.node
    val result = panel.result
    val region = (result as? TvNodeLookup.Found)?.region
    val enabled = panel.canQuery
    val action = when {
        node == null -> "暂未获取播放节点"
        node.viaProxy -> "经代理连接，无法查询源节点"
        node.transport == TvNodeTransport.PLAYLIST -> "正在等待视频分片"
        node.address == null -> "尚未获取连接地址"
        result == TvNodeLookup.Loading -> "正在查询…"
        result == TvNodeLookup.Failed -> "查询失败，按确定重试"
        region != null -> "已查询  ·  按返回关闭"
        !enabled -> "此地址不支持在线查询"
        else -> "按确定查询属地和运营商"
    }
    val unknown = when {
        result == TvNodeLookup.Loading -> "查询中"
        region != null -> "未知"
        result == TvNodeLookup.Failed -> "未获取"
        enabled -> "未查询"
        else -> "—"
    }
    val gap = if (compact) 7.dp else 13.dp
    Column(
        modifier.background(PlayerPanel, RoundedCornerShape(14.dp)).padding(if (compact) 14.dp else 19.dp),
        verticalArrangement = Arrangement.spacedBy(gap)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            PlayerText("播放节点", 21, Modifier.weight(1f), weight = FontWeight.Bold)
            PlayerText(node?.transport?.title.orEmpty(), 16, color = PlayerMint)
        }
        Column(verticalArrangement = Arrangement.spacedBy(if (compact) 3.dp else 7.dp)) {
            PlayerNodeRow("线路", node?.lineName.orEmpty().ifBlank { "—" })
            PlayerNodeRow(if (node?.viaProxy == true) "代理 IP" else "连接 IP", node?.addressLabel ?: "—", 2)
            PlayerNodeRow("归属地", region?.place.orEmpty().ifBlank { unknown })
            PlayerNodeRow("运营商", region?.network.orEmpty().ifBlank { unknown })
        }
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            PlayerText("查询服务  ·  ${TvNodeRegions.PROVIDER}", 15, color = PlayerMint)
            PlayerText(
                "按确定查询会向该服务发送节点 IP。\n服务方也能看到本机的网络出口 IP。",
                14, color = PlayerMuted, maxLines = 2
            )
        }
        Box(
            Modifier.fillMaxWidth().height(if (compact) 42.dp else 48.dp)
                .playerButton(focused = enabled, enabled = enabled, background = PlayerInk, onClick = onConfirm),
            contentAlignment = Alignment.Center
        ) {
            PlayerText(action, 16, color = if (enabled) PlayerInk else Color.White, weight = FontWeight.Bold)
        }
    }
}

@Composable
private fun PlayerNodeRow(label: String, value: String, lines: Int = 1) {
    Row(Modifier.fillMaxWidth()) {
        PlayerText(label, 16, Modifier.width(74.dp), color = PlayerMuted)
        PlayerText(value, 16, Modifier.weight(1f), maxLines = lines)
    }
}

@Composable
private fun PlayerOptions(
    control: TvPlayerControl,
    options: List<TvPlayerChoice>,
    index: Int,
    available: Dp,
    onSelect: (TvPlayerFocus) -> Unit,
    modifier: Modifier
) {
    val heading = when (control) {
        TvPlayerControl.ASPECT -> "画面比例"
        TvPlayerControl.DECODE -> "解码方式"
        TvPlayerControl.TIMER -> "定时停止播放"
        else -> "选择${control.title}"
    }
    // A bounded window avoids offscreen composition and scroll animations on older TV hardware.
    val rows = ((available - 122.dp) / 52.dp).toInt().coerceIn(1, options.size)
    val first = (index - rows / 2).coerceIn(0, options.size - rows)
    Column(modifier.background(PlayerPanel, RoundedCornerShape(14.dp)).padding(18.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            PlayerText(heading, 21, Modifier.weight(1f), weight = FontWeight.Bold)
            PlayerText("${index + 1} / ${options.size}", 15, color = PlayerMint)
        }
        Spacer(Modifier.height(14.dp))
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (position in first until first + rows) {
                val item = options[position]
                val focused = position == index
                Row(
                    Modifier.fillMaxWidth().height(46.dp)
                        .playerButton(focused, background = PlayerInk) { onSelect(TvPlayerFocus(control, item.id)) }
                        .padding(horizontal = 13.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    PlayerText(item.label, 17, Modifier.weight(1f), if (focused) PlayerInk else Color.White, FontWeight.Medium)
                    if (item.selected) {
                        TvIcon(Icons.Filled.Check, "当前设置", Modifier.size(21.dp), tint = if (focused) PlayerInk else PlayerMint)
                    }
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        PlayerText("↑ ↓ 选择     确定 应用     返回 上一层", 14, color = PlayerMuted)
    }
}

// One real focus target owns the remote. These buttons also accept an air mouse or accessibility click.
private fun Modifier.playerButton(
    focused: Boolean,
    enabled: Boolean = true,
    background: Color = PlayerPanel,
    onClick: () -> Unit
): Modifier = clip(PlayerTileShape)
    .background(if (focused) PlayerMint else background)
    .semantics { selected = focused }
    .focusProperties { canFocus = false }
    .clickable(enabled = enabled, role = Role.Button, onClick = onClick)

@Composable
private fun PlayerText(
    text: String,
    size: Int,
    modifier: Modifier = Modifier,
    color: Color = Color.White,
    weight: FontWeight = FontWeight.Medium,
    maxLines: Int = 1
) {
    BasicText(
        text, modifier, style = TextStyle(
            color = color, fontSize = size.sp, lineHeight = (size + 6).sp, fontWeight = weight
        ),
        maxLines = maxLines, overflow = TextOverflow.Ellipsis
    )
}
