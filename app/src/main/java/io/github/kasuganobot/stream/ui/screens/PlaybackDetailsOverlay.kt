package io.github.kasuganobot.stream.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kasuganobot.stream.player.diagnostics.PlaybackDetails
import io.github.kasuganobot.stream.ui.LiveRoomUiState
import io.github.kasuganobot.stream.ui.StreamUiBridge
import io.github.kasuganobot.stream.ui.components.UiFormatters
import java.util.Locale

private val Ice = Color(0xFF75E6F7)
private val Hint = Color(0xFFC3CED9)
private val Good = Color(0xFF78EEB5)

@Composable
internal fun PlaybackDetailsOverlay(
    bridge: StreamUiBridge,
    state: LiveRoomUiState,
    dismiss: () -> Unit
) {
    val flow = remember(bridge) { bridge.playbackDetails() }
    val sample by flow.collectAsStateWithLifecycle(initialValue = null)
    val currentDismiss by rememberUpdatedState(dismiss)
    BackHandler { dismiss() }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compact = maxHeight < 280.dp || maxWidth < 390.dp
        Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { currentDismiss() } })
        Surface(
            modifier = Modifier
                .padding(if (compact) 5.dp else 10.dp)
                .widthIn(max = 464.dp)
                .fillMaxWidth(),
            shape = RoundedCornerShape(9.dp),
            color = Color(0xE510151C),
            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.16f))
        ) {
            val data = sample
            var expanded by remember(data?.generation) { mutableStateOf(false) }
            LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { expanded = false }
            // Changing address visibility can add dozens of lines above the viewport.
            // Keep live samples stable, but always reveal the start of a newly expanded URL.
            val scroll = remember(data?.generation, expanded) { ScrollState(0) }
            Column {
                Row(
                    Modifier.fillMaxWidth().padding(start = 12.dp, end = 3.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("详细信息", fontSize = 14.sp, color = Color.White, fontWeight = FontWeight.Bold)
                    Text(
                        when {
                            state.isBuffering || state.isResolvingStream -> "连接中"
                            state.isPlaying -> if (state.isListening) "仅音频" else "播放中"
                            state.errorMessage != null -> "播放异常"
                            state.wantsPlayback -> "等待播放"
                            else -> "已暂停"
                        },
                        modifier = Modifier.weight(1f).padding(horizontal = 9.dp),
                        color = if (state.isPlaying) Good else Hint,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (data != null) {
                        TextButton(
                            onClick = { expanded = !expanded },
                            colors = ButtonDefaults.textButtonColors(contentColor = Ice)
                        ) { Text(if (expanded) "收起地址" else "完整地址", fontSize = 12.sp) }
                    }
                    IconButton(onClick = dismiss) {
                        Icon(Icons.Filled.Close, "关闭详细信息", Modifier.size(20.dp), tint = Color.White)
                    }
                }
                HorizontalDivider(color = Color.White.copy(alpha = 0.14f))
                Column(
                    Modifier.weight(1f, fill = false).drawWithContent {
                        drawContent()
                        val range = scroll.maxValue
                        if (range in 1 until Int.MAX_VALUE) {
                            val height = size.height
                            val thumb = (height * height / (height + range)).coerceAtLeast(10.dp.toPx()).coerceAtMost(height)
                            val y = (height - thumb) * scroll.value / range
                            val x = size.width - 3.dp.toPx()
                            drawLine(Ice, Offset(x, y), Offset(x, y + thumb), 1.5.dp.toPx(), StrokeCap.Round)
                        }
                    }.verticalScroll(scroll)
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalArrangement = Arrangement.spacedBy(if (compact) 1.dp else 3.dp)
                ) {
                    if (data == null) {
                        Text(
                            if (state.wantsPlayback) "正在获取播放信息…" else "开始播放后可查看实时信息",
                            color = Hint, fontSize = 12.sp
                        )
                    } else {
                        PlaybackDetailRows(data, state, expanded, compact)
                    }
                }
                if (scroll.maxValue in 1 until Int.MAX_VALUE) {
                    HorizontalDivider(color = Color.White.copy(alpha = 0.14f))
                    Text(
                        if (scroll.canScrollForward) "上滑查看更多" else "下滑返回顶部",
                        color = Hint, fontSize = 10.sp, lineHeight = 13.sp,
                        modifier = Modifier.align(Alignment.CenterHorizontally).padding(vertical = 1.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun PlaybackDetailRows(
    data: PlaybackDetails,
    state: LiveRoomUiState,
    expanded: Boolean,
    compact: Boolean
) {
    val endpoint = data.transport
    val platform = state.room?.platform
    val cdn = remember(endpoint.url, platform, data.line.cdnTag, data.network) {
        cdnAttribution(endpoint.url, platform, data.line.cdnTag, data.network)
    }
    val current = data.speeds.lastOrNull()?.let(UiFormatters::formatNetworkSpeed) ?: "采样中"
    val bitrate = data.mediaBitrateBps?.let(UiFormatters::formatMediaBitrate) ?: "—"
    val font = if (compact) 11 else 12
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("实时网速", Modifier.width(70.dp), color = Hint, fontSize = font.sp)
        Text(current, fontSize = font.sp, color = Ice, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
        SpeedGraph(data.speeds, Modifier.weight(1f).padding(start = 10.dp).height(16.dp))
    }
    DetailLine("播放 URL", visibleStreamUrl(data.playback.url, expanded), font, selectable = expanded)
    if (data.media != null) {
        DetailLine("分片 URL", visibleStreamUrl(data.media.url, expanded), font, selectable = expanded)
    }
    if (expanded) {
        Text("完整地址可能包含临时凭证，请勿分享", color = Color(0xFFFFD294), fontSize = 11.sp)
    }
    DetailLine("CDN 归属", cdn, font)
    DetailLine(if (endpoint.viaProxy) "代理 IP" else "连接 IP", peerLabel(endpoint), font, color = Ice)
    DetailLine(
        "IP 属地",
        if (endpoint.viaProxy) "经代理连接，源站地址未知" else
            listOf(data.location.ifBlank { "未知" }, data.network).filter { it.isNotBlank() }.joinToString(" · "),
        font
    )
    if (!state.isListening) {
        val codec = data.videoCodec.ifBlank { "待识别" }
        val (fallbackWidth, fallbackHeight) = state.videoSize
        val width = data.width.takeIf { it > 0 } ?: fallbackWidth
        val height = data.height.takeIf { it > 0 } ?: fallbackHeight
        val size = if (width > 0 && height > 0) "${width}×$height" else "—"
        val fps = data.sourceFps?.let { " @ ${decimal(it)} fps" }.orEmpty()
        val decode = if (state.activeVideoDecoderName.isBlank()) "等待解码器"
            else (if (state.isSoftwareDecodingActive) "软解" else "硬解") + " · " + state.activeVideoDecoderName
        DetailLine("视频编码", listOf(codec, data.videoProfile).filter { it.isNotBlank() }.joinToString(" · "), font)
        DetailLine("解码器", decode, font)
        DetailLine("视频规格", "$size$fps", font)
        val rendered = data.renderedFps?.let { "${decimal(it)} fps" } ?: "—"
        val frames = if (data.rendered != null && data.dropped != null) {
            " · 丢 ${data.dropped} / ${data.rendered.toLong() + data.dropped} 帧"
        } else ""
        DetailLine("实际渲染", rendered + frames, font)
    }
    val transport = listOfNotNull(
        if (data.isHls) "HLS" else "FLV",
        endpoint.protocol.takeIf { it.isNotBlank() }?.uppercase(Locale.ROOT),
        endpoint.tls.takeIf { it.isNotBlank() },
        endpoint.responseCode?.toString(),
        endpoint.headerTimeMs?.let { "响应 ${it}ms" }
    ).joinToString(" · ")
    val quality = state.stream?.currentQuality?.name.orEmpty()
    DetailLine("传输协议", transport, font)
    DetailLine("画质 / 线路", listOf(quality, data.line.name).filter { it.isNotBlank() }.joinToString(" · "), font)
    DetailLine("码率 / 流量", "$bitrate · ${UiFormatters.formatByteSize(data.totalBytes)}", font)
    DetailLine("音频", listOfNotNull(
        data.audioCodec.ifEmpty { null }, data.sampleRate?.let { "$it Hz" }, data.channels?.let { "$it 声道" }
    ).joinToString(" · ").ifBlank { "—" }, font)
    val buffer = decimal(data.bufferMs / 1000f)
    val offset = data.liveOffsetMs?.let { " · 距直播 ${decimal(it / 1000f)} s" }.orEmpty()
    DetailLine("缓冲时长", "$buffer s$offset", font)
    DetailLine("播放速度", "${String.format(Locale.ROOT, "%.2f", data.speed)}× · 卡顿恢复 ${data.recoveries} 次", font)
    Text("属地为 ip2region 离线估算，可能与实际机房不同", color = Hint, fontSize = 10.sp, lineHeight = 14.sp)
}

private fun decimal(number: Float): String = String.format(Locale.ROOT, "%.1f", number)

@Composable
private fun DetailLine(label: String, value: String, font: Int, selectable: Boolean = false, color: Color = Color.White) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Text(label, Modifier.width(70.dp), color = Hint, fontSize = font.sp, lineHeight = (font + 4).sp)
        val content: @Composable () -> Unit = {
            Text(
                value, color = color, fontSize = font.sp, lineHeight = (font + 4).sp,
                fontFamily = FontFamily.Monospace
            )
        }
        Box(Modifier.weight(1f)) {
            if (selectable) key(value) { SelectionContainer(content = content) } else content()
        }
    }
}

@Composable
private fun SpeedGraph(samples: List<Long>, modifier: Modifier) {
    Canvas(modifier) {
        val max = (samples.maxOrNull() ?: 1L).coerceAtLeast(1L)
        val step = size.width / 24f
        drawLine(Ice.copy(alpha = 0.25f), Offset(0f, size.height), Offset(size.width, size.height))
        samples.forEachIndexed { index, bytes ->
            val x = size.width - (samples.size - index - 0.5f) * step
            val y = size.height * (1f - bytes.toFloat() / max)
            drawLine(Ice, Offset(x, size.height - 1f), Offset(x, y), step * 0.55f, StrokeCap.Round)
        }
    }
}
