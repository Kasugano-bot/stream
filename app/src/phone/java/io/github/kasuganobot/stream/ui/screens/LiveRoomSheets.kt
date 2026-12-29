package io.github.kasuganobot.stream.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Login
import androidx.compose.material.icons.filled.Analytics
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.kasuganobot.stream.core.model.PlaybackSleepTimer
import io.github.kasuganobot.stream.core.model.DanmakuConfig
import io.github.kasuganobot.stream.core.model.DanmakuFilters
import io.github.kasuganobot.stream.core.model.DecodeMode
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.model.StreamLine
import io.github.kasuganobot.stream.core.model.StreamQuality
import io.github.kasuganobot.stream.core.model.VideoAspectMode
import io.github.kasuganobot.stream.ui.LiveRoomUiState
import io.github.kasuganobot.stream.ui.StreamUiBridge
import io.github.kasuganobot.stream.ui.components.ExpressiveMorphChip
import io.github.kasuganobot.stream.ui.components.UiFormatters
import io.github.kasuganobot.stream.ui.snapshotMapped
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal object SelectorSheetScrollLogic {
    private const val HEIGHT_FRACTION = 0.56f
    const val MIN_LIST_HEIGHT_DP = 180
    const val MAX_LIST_HEIGHT_DP = 440

    /**
     * Computes a responsive max height (in dp) for the quality/line selector [LazyColumn] so that
     * in both portrait (~850–920dp -> 440dp) and landscape fullscreen (~360–430dp -> ~201–240dp)
     * the pinned header stays visible and the list scrolls smoothly down to the very last item.
     */
    fun computeMaxListHeightDp(screenHeightDp: Int): Int {
        return (screenHeightDp * HEIGHT_FRACTION).toInt()
            .coerceIn(MIN_LIST_HEIGHT_DP, MAX_LIST_HEIGHT_DP)
    }

    /**
     * Returns the initial first visible item index so opening the sheet keeps the currently
     * selected quality or CDN line in view with one item of context above when available.
     */
    fun computeInitialScrollIndex(selectedIndex: Int, totalCount: Int): Int {
        return if (selectedIndex in 1 until totalCount) {
            (selectedIndex - 1).coerceAtLeast(0)
        } else {
            0
        }
    }

    /**
     * Formats the subtle count pill text on the right side of the selector sheet header.
     */
    fun formatCountSubtitle(count: Int, unit: String, compact: Boolean = false): String {
        if (count <= 0) return ""
        return if (count > 3 && !compact) {
            "共 $count $unit · 上下滑动选择"
        } else {
            "共 $count $unit"
        }
    }
}

@Composable
fun QualitySelectorSheet(
    stream: PlayableStream?,
    onSelectQuality: (StreamQuality) -> Unit,
    onDismiss: () -> Unit,
    bridge: StreamUiBridge? = null,
    platform: Platform? = stream?.platform,
    onRequestRelogin: (() -> Unit)? = null,
    allowAudioOnly: Boolean = true
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val density = LocalDensity.current
    val containerSize = LocalWindowInfo.current.containerSize
    val screenWidthDp = with(density) { containerSize.width.toDp().value.toInt() }
    val screenHeightDp = with(density) { containerSize.height.toDp().value.toInt() }
    val maxListHeightDp = SelectorSheetScrollLogic.computeMaxListHeightDp(screenHeightDp)
    val isCompactWidth = screenWidthDp < 380
    val isCompactHeight = screenHeightDp < 480
    val qualities = stream?.qualities.orEmpty().filter { allowAudioOnly || !it.isAudioOnly }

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
                .padding(bottom = if (isCompactHeight) 12.dp else 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.weight(1f),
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
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (qualities.isNotEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        border = BorderStroke(
                            width = 1.dp,
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                        )
                    ) {
                        Text(
                            text = SelectorSheetScrollLogic.formatCountSubtitle(
                                count = qualities.size,
                                unit = "档",
                                compact = isCompactWidth
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            if (bridge != null && platform != null && onRequestRelogin != null) {
                BoundQualityAuthExpiredPromptCard(
                    bridge = bridge,
                    platform = platform,
                    onClickRelogin = {
                        onDismiss()
                        onRequestRelogin()
                    }
                )
            }

            if (qualities.isEmpty()) {
                Text(
                    text = "当前直播流暂未返回多档清晰度列表",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 12.dp)
                )
            } else {
                val currentQualityId = stream?.currentQuality?.id
                val selectedIndex = if (currentQualityId != null) {
                    qualities.indexOfFirst { it.id == currentQualityId }
                } else {
                    -1
                }
                val listState = rememberLazyListState(
                    initialFirstVisibleItemIndex = SelectorSheetScrollLogic.computeInitialScrollIndex(
                        selectedIndex = selectedIndex,
                        totalCount = qualities.size
                    )
                )

                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = maxListHeightDp.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(top = 2.dp, bottom = 12.dp)
                ) {
                    itemsIndexed(
                        items = qualities,
                        key = { index, q -> "quality_${index}_${q.id}" }
                    ) { _, q ->
                        val isSelected = q.id == currentQualityId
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
                                Column(modifier = Modifier.weight(1f)) {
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
}

@Composable
private fun BoundQualityAuthExpiredPromptCard(
    bridge: StreamUiBridge,
    platform: Platform,
    onClickRelogin: () -> Unit
) {
    if (!platform.supportsAccountLogin) return
    val hasExpiredFlow = remember(bridge, platform) {
        bridge.platformAuthHealth
            .map { it[platform]?.hasExpiredAlert == true }
            .distinctUntilChanged()
    }
    val hasExpired by hasExpiredFlow.collectAsState(
        initial = remember(bridge, platform) {
            bridge.platformAuthHealth.snapshotMapped { it[platform]?.hasExpiredAlert == true }
        }
    )
    if (!hasExpired) return

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.ErrorOutline,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(20.dp)
            )
            Text(
                text = "${platform.displayName}登录凭证已过期，重新登录即可解锁原画 / 4K 高码率",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f)
            )
            Button(
                onClick = onClickRelogin,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError
                ),
                shape = RoundedCornerShape(12.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.Login,
                    contentDescription = null,
                    modifier = Modifier.size(15.dp)
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = "立即登录",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

@Composable
fun LineSelectorSheet(
    stream: PlayableStream?,
    onSelectLine: (StreamLine) -> Unit,
    currentLineId: String? = stream?.currentLine?.id,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val density = LocalDensity.current
    val containerSize = LocalWindowInfo.current.containerSize
    val screenWidthDp = with(density) { containerSize.width.toDp().value.toInt() }
    val screenHeightDp = with(density) { containerSize.height.toDp().value.toInt() }
    val maxListHeightDp = SelectorSheetScrollLogic.computeMaxListHeightDp(screenHeightDp)
    val isCompactWidth = screenWidthDp < 380
    val isCompactHeight = screenHeightDp < 480
    val lines = stream?.lines.orEmpty()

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
                .padding(bottom = if (isCompactHeight) 12.dp else 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.weight(1f),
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
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (lines.isNotEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        border = BorderStroke(
                            width = 1.dp,
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                        )
                    ) {
                        Text(
                            text = SelectorSheetScrollLogic.formatCountSubtitle(
                                count = lines.size,
                                unit = "条",
                                compact = isCompactWidth
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            if (lines.isEmpty()) {
                Text(
                    text = "当前仅有默认主干线路可用",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 12.dp)
                )
            } else {
                val selectedIndex = if (currentLineId != null) {
                    lines.indexOfFirst { it.id == currentLineId }
                } else {
                    -1
                }
                val listState = rememberLazyListState(
                    initialFirstVisibleItemIndex = SelectorSheetScrollLogic.computeInitialScrollIndex(
                        selectedIndex = selectedIndex,
                        totalCount = lines.size
                    )
                )

                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = maxListHeightDp.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(top = 2.dp, bottom = 12.dp)
                ) {
                    itemsIndexed(
                        items = lines,
                        key = { index, line -> "line_${index}_${line.id}" }
                    ) { _, line ->
                        val isSelected = line.id == currentLineId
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
    filters: DanmakuFilters,
    onOpenFilters: () -> Unit,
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
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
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

            DanmakuFilterButton(filters, onOpenFilters)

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

                var areaDraft by remember(config.areaFraction) {
                    mutableFloatStateOf(config.areaFraction.coerceIn(0.10f, 1.00f))
                }
                Slider(
                    value = areaDraft,
                    onValueChange = { v -> areaDraft = (v * 100).roundToInt() / 100f },
                    onValueChangeFinished = {
                        onUpdateConfig { it.copy(areaFraction = areaDraft) }
                    },
                    valueRange = 0.10f..1.00f
                )
            }

            // 2. 不透明度 (Opacity): 10%–100% Slider
            DanmakuSliderRow(
                title = "弹幕不透明度",
                formatValue = { "${(it * 100).roundToInt()}%" },
                value = config.opacity.coerceIn(0.10f, 1.00f),
                valueRange = 0.10f..1.00f,
                onCommitValue = { v ->
                    onUpdateConfig { it.copy(opacity = (v * 100).roundToInt() / 100f) }
                }
            )

            // 3. 字号 (Font Size): 12sp–30sp
            DanmakuSliderRow(
                title = "弹幕字号",
                formatValue = { "${it.roundToInt()} sp" },
                value = config.fontSizeSp.coerceIn(12f, 30f),
                valueRange = 12f..30f,
                onCommitValue = { v ->
                    onUpdateConfig { it.copy(fontSizeSp = v.roundToInt().toFloat()) }
                }
            )

            // 4. 弹幕速度 (Speed Factor): 0.5x–2.0x
            DanmakuSliderRow(
                title = "滚动速度",
                formatValue = { String.format(Locale.US, "%.1fx", it) },
                value = config.speedFactor.coerceIn(0.5f, 2.0f),
                valueRange = 0.5f..2.0f,
                onCommitValue = { v ->
                    onUpdateConfig { it.copy(speedFactor = (v * 10).roundToInt() / 10f) }
                }
            )

            // 5. 描边粗细 (Stroke Width): 0.0dp–3.2dp
            DanmakuSliderRow(
                title = "描边粗细",
                formatValue = { String.format(Locale.US, "%.1f dp", it) },
                value = config.strokeWidthDp.coerceIn(0.0f, 3.2f),
                valueRange = 0.0f..3.2f,
                onCommitValue = { v ->
                    onUpdateConfig { it.copy(strokeWidthDp = (v * 10).roundToInt() / 10f) }
                }
            )

            // 6. 同屏弹幕上限 (Max On Screen)
            DanmakuSliderRow(
                title = "同屏数量上限",
                formatValue = { "${it.roundToInt()} 条" },
                value = config.maxOnScreen.toFloat().coerceIn(20f, 180f),
                valueRange = 20f..180f,
                onCommitValue = { v ->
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
    formatValue: (Float) -> String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onCommitValue: (Float) -> Unit
) {
    var draft by remember(value) { mutableFloatStateOf(value) }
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
                text = formatValue(draft),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Bold
            )
        }
        Slider(
            value = draft,
            onValueChange = { draft = it },
            onValueChangeFinished = { onCommitValue(draft) },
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
    timerState: StateFlow<PlaybackSleepTimer?>,
    backgroundPlay: Boolean,
    onSetBackgroundPlay: (Boolean) -> Unit,
    onSetListenOnly: (Boolean) -> Unit,
    onSelectAspectMode: (VideoAspectMode) -> Unit,
    onSelectDecodeMode: (DecodeMode) -> Unit,
    onSetSleepTimer: (Int?) -> Unit,
    onShowDetails: () -> Unit,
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "播放设置",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
                TextButton(enabled = liveState.canShowPlaybackDetails, onClick = onShowDetails) {
                    Icon(Icons.Filled.Analytics, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("详细信息")
                }
            }

            Column {
                if (liveState.canToggleListening) {
                    val listenHint = when {
                        liveState.stream?.currentQuality?.isAudioOnly == true -> "正在使用独立音频流，关闭可恢复视频画质"
                        liveState.videoTrackDisabled -> "已停用视频解码，仍接收原直播流"
                        liveState.dedicatedAudio != null -> "优先使用独立音频流，减少流量消耗"
                        else -> "停用视频解码，仍接收原直播流，不影响正在进行的录像"
                    }
                    SettingsSwitchRow(
                        title = "只听声音",
                        subtitle = listenHint,
                        checked = liveState.isListening,
                        onCheckedChange = onSetListenOnly
                    )
                }
                SettingsSwitchRow(
                    title = "后台播放",
                    subtitle = "离开应用或锁屏后继续播放，适用于所有直播间",
                    checked = backgroundPlay,
                    onCheckedChange = onSetBackgroundPlay
                )
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

            if (!liveState.isListening) {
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
            }

            // Only this sheet needs the timer, and only the label updates every second.
            val timer by timerState.collectAsStateWithLifecycle()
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
                    timer?.let { SleepTimerCountdown(it) }
                }

                val timerOptions = listOf(
                    "不开启" to null,
                    "15 分钟" to 15,
                    "30 分钟" to 30,
                    "60 分钟" to 60,
                    "90 分钟" to 90
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    timerOptions.forEach { (label, mins) ->
                        val selected = timer?.minutes == mins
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

@Composable
private fun SleepTimerCountdown(timer: PlaybackSleepTimer) {
    val countdown = remember(timer) {
        flow {
            while (true) {
                val now = android.os.SystemClock.elapsedRealtime()
                val seconds = timer.remainingSeconds(now)
                emit(seconds)
                if (seconds == 0L) break
                delay(timer.deadlineMs - now - (seconds - 1L) * 1_000L)
            }
        }
    }
    val remaining by countdown.collectAsStateWithLifecycle(
        initialValue = timer.remainingSeconds(android.os.SystemClock.elapsedRealtime())
    )
    Text(
        text = "剩余 ${UiFormatters.formatDurationClock(remaining)}",
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        fontWeight = FontWeight.Bold
    )
}
