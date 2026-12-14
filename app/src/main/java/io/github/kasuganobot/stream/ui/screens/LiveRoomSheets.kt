package io.github.kasuganobot.stream.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.kasuganobot.stream.core.model.DanmakuConfig
import io.github.kasuganobot.stream.core.model.DecodeMode
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.model.StreamLine
import io.github.kasuganobot.stream.core.model.StreamQuality
import io.github.kasuganobot.stream.core.model.VideoAspectMode
import io.github.kasuganobot.stream.ui.LiveRoomUiState
import io.github.kasuganobot.stream.ui.components.ExpressiveMorphChip
import io.github.kasuganobot.stream.ui.components.UiFormatters
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
fun QualitySelectorSheet(
    stream: PlayableStream?,
    onSelectQuality: (StreamQuality) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.HighQuality,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = "切换清晰度 / 码率",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
            }

            val qualities = stream?.qualities.orEmpty()
            if (qualities.isEmpty()) {
                Text(
                    text = "当前直播流暂未返回多档清晰度列表",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 12.dp)
                )
            } else {
                qualities.forEach { q ->
                    val isSelected = q.id == stream?.currentQuality?.id
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainer
                        },
                        border = BorderStroke(
                            width = if (isSelected) 1.5.dp else 1.dp,
                            color = if (isSelected) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                            }
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .clickable {
                                onSelectQuality(q)
                                onDismiss()
                            }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column {
                                Text(
                                    text = q.name,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                    color = if (isSelected) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    }
                                )
                                if (q.bitrate > 0) {
                                    Text(
                                        text = "${q.bitrate} kbps",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            if (isSelected) {
                                Icon(
                                    imageVector = Icons.Filled.Check,
                                    contentDescription = "当前选中",
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun LineSelectorSheet(
    stream: PlayableStream?,
    onSelectLine: (StreamLine) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Dns,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = "切换 CDN 线路",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
            }

            val lines = stream?.lines.orEmpty()
            if (lines.isEmpty()) {
                Text(
                    text = "当前仅有默认主干线路可用",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 12.dp)
                )
            } else {
                lines.forEach { line ->
                    val isSelected = line.id == stream?.currentLine?.id
                    val matchedFormat = stream?.candidateUrls
                        ?.firstOrNull { it.line.id == line.id }
                        ?.format
                        ?: stream?.format

                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainer
                        },
                        border = BorderStroke(
                            width = if (isSelected) 1.5.dp else 1.dp,
                            color = if (isSelected) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                            }
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .clickable {
                                onSelectLine(line)
                                onDismiss()
                            }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = line.name,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                    color = if (isSelected) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    }
                                )
                                Text(
                                    text = buildString {
                                        append("节点标识: ")
                                        append(line.cdnTag)
                                        if (matchedFormat != null) {
                                            append(" · ")
                                            append(matchedFormat.name)
                                        }
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (isSelected) {
                                Icon(
                                    imageVector = Icons.Filled.Check,
                                    contentDescription = "当前线路",
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private val AreaPresets = listOf(
    "1/4 屏" to 0.25f,
    "1/2 屏" to 0.50f,
    "3/4 屏" to 0.75f,
    "全屏" to 1.00f
)

/**
 * Real-time 120Hz Danmaku Configuration Bottom Sheet:
 * - 显示区域 1/4, 1/2, 3/4, 全屏 presets + 10%–100% continuous slider
 * - 不透明度 10%–100% slider
 * - 字号, 速度, 描边, 同屏上限, 滚动/顶部/底部开关
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DanmakuConfigSheet(
    config: DanmakuConfig,
    onUpdateConfig: ((DanmakuConfig) -> DanmakuConfig) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text(
                        text = "120Hz 弹幕显示设置",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "所有调节实时生效，无碰撞轨道排布",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = config.enabled,
                    onCheckedChange = { enabled ->
                        onUpdateConfig { it.copy(enabled = enabled) }
                    }
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

            // 1. 显示区域 (Area Fraction): Presets 1/4, 1/2, 3/4, 全屏 + 10%–100% Slider
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "显示区域",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "${(config.areaFraction * 100).roundToInt()}%",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Bold
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AreaPresets.forEach { (label, fraction) ->
                        val selected = abs(config.areaFraction - fraction) < 0.02f
                        ExpressiveMorphChip(
                            selected = selected,
                            label = label,
                            onClick = { onUpdateConfig { it.copy(areaFraction = fraction) } }
                        )
                    }
                }

                Slider(
                    value = config.areaFraction.coerceIn(0.10f, 1.00f),
                    onValueChange = { v ->
                        onUpdateConfig { it.copy(areaFraction = (v * 100).roundToInt() / 100f) }
                    },
                    valueRange = 0.10f..1.00f
                )
            }

            // 2. 不透明度 (Opacity): 10%–100% Slider
            DanmakuSliderRow(
                title = "弹幕不透明度",
                valueText = "${(config.opacity * 100).roundToInt()}%",
                value = config.opacity.coerceIn(0.10f, 1.00f),
                valueRange = 0.10f..1.00f,
                onValueChange = { v ->
                    onUpdateConfig { it.copy(opacity = (v * 100).roundToInt() / 100f) }
                }
            )

            // 3. 字号 (Font Size): 12sp–30sp
            DanmakuSliderRow(
                title = "弹幕字号",
                valueText = "${config.fontSizeSp.roundToInt()} sp",
                value = config.fontSizeSp.coerceIn(12f, 30f),
                valueRange = 12f..30f,
                onValueChange = { v ->
                    onUpdateConfig { it.copy(fontSizeSp = v.roundToInt().toFloat()) }
                }
            )

            // 4. 弹幕速度 (Speed Factor): 0.5x–2.0x
            DanmakuSliderRow(
                title = "滚动速度",
                valueText = String.format(Locale.US, "%.1fx", config.speedFactor),
                value = config.speedFactor.coerceIn(0.5f, 2.0f),
                valueRange = 0.5f..2.0f,
                onValueChange = { v ->
                    onUpdateConfig { it.copy(speedFactor = (v * 10).roundToInt() / 10f) }
                }
            )

            // 5. 描边粗细 (Stroke Width): 0.0dp–3.2dp
            DanmakuSliderRow(
                title = "描边粗细",
                valueText = String.format(Locale.US, "%.1f dp", config.strokeWidthDp),
                value = config.strokeWidthDp.coerceIn(0.0f, 3.2f),
                valueRange = 0.0f..3.2f,
                onValueChange = { v ->
                    onUpdateConfig { it.copy(strokeWidthDp = (v * 10).roundToInt() / 10f) }
                }
            )

            // 6. 同屏弹幕上限 (Max On Screen)
            DanmakuSliderRow(
                title = "同屏数量上限",
                valueText = "${config.maxOnScreen} 条",
                value = config.maxOnScreen.toFloat().coerceIn(20f, 180f),
                valueRange = 20f..180f,
                onValueChange = { v ->
                    onUpdateConfig { it.copy(maxOnScreen = v.roundToInt()) }
                }
            )

            // 7. 弹幕位置开关: 滚动 / 顶部 / 底部
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "弹幕类型开关",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = config.showScroll,
                        onClick = { onUpdateConfig { it.copy(showScroll = !it.showScroll) } },
                        label = { Text("滚动弹幕") }
                    )
                    FilterChip(
                        selected = config.showTop,
                        onClick = { onUpdateConfig { it.copy(showTop = !it.showTop) } },
                        label = { Text("顶部固定") }
                    )
                    FilterChip(
                        selected = config.showBottom,
                        onClick = { onUpdateConfig { it.copy(showBottom = !it.showBottom) } },
                        label = { Text("底部固定") }
                    )
                }
            }

            OutlinedButton(
                onClick = { onUpdateConfig { DanmakuConfig() } },
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Filled.RestartAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("恢复默认弹幕设置")
            }
        }
    }
}

@Composable
private fun DanmakuSliderRow(
    title: String,
    valueText: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = valueText,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Bold
            )
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange
        )
    }
}

/**
 * More Player Settings Bottom Sheet:
 * - 画面比例 5 modes (VideoAspectMode)
 * - 硬解 / 软解实时切换与解码器诊断信息
 * - 定时关闭 (Sleep Timer)
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PlayerMoreSheet(
    liveState: LiveRoomUiState,
    onSelectAspectMode: (VideoAspectMode) -> Unit,
    onSelectDecodeMode: (DecodeMode) -> Unit,
    onSetSleepTimer: (Int?) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                text = "更多播放与画面设置",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )

            // 1. 画面比例 (5 modes)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.AspectRatio,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = "画面比例",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    VideoAspectMode.entries.forEach { mode ->
                        ExpressiveMorphChip(
                            selected = liveState.aspectMode == mode,
                            label = mode.displayName,
                            onClick = { onSelectAspectMode(mode) }
                        )
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

            // 2. 解码模式 & 当前激活解码器信息
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Memory,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = "视频解码引擎",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    DecodeMode.entries.forEach { mode ->
                        ExpressiveMorphChip(
                            selected = liveState.decodeMode == mode,
                            label = mode.displayName,
                            onClick = { onSelectDecodeMode(mode) }
                        )
                    }
                }
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    val (vw, vh) = liveState.videoSize
                    val resText = if (vw > 0 && vh > 0) "${vw}×${vh}" else "自适应"
                    val decText = liveState.activeVideoDecoderName.ifBlank { liveState.decoderBadgeLabel }
                    Text(
                        text = "当前解码器: $decText  ·  分辨率: $resText  ·  封装: ${liveState.stream?.format?.name ?: "AUTO"}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

            // 3. 定时关闭 (Sleep Timer)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Bedtime,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = "定时关闭播放",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    liveState.sleepTimerRemainingSec?.takeIf { it > 0L }?.let { rem ->
                        Text(
                            text = "剩余 ${UiFormatters.formatDurationClock(rem)}",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                val timerOptions = listOf(
                    "不开启" to null,
                    "15 分钟" to 15,
                    "30 分钟" to 30,
                    "60 分钟" to 60,
                    "90 分钟" to 90
                )
                val activeMin = liveState.sleepTimerRemainingSec?.takeIf { it > 0L }?.let { ((it + 59) / 60).toInt() }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    timerOptions.forEach { (label, mins) ->
                        val selected = if (mins == null) {
                            activeMin == null
                        } else {
                            activeMin != null && abs(activeMin - mins) <= 3
                        }
                        ExpressiveMorphChip(
                            selected = selected,
                            label = label,
                            onClick = { onSetSleepTimer(mins) }
                        )
                    }
                }
            }
        }
    }
}
