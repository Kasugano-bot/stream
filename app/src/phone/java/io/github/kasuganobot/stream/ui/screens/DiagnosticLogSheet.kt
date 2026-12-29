package io.github.kasuganobot.stream.ui.screens

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.net.toUri
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.VerticalAlignBottom
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.kasuganobot.stream.core.log.AppLog
import io.github.kasuganobot.stream.core.log.DebianPasteUploader
import io.github.kasuganobot.stream.core.log.LogEntry
import io.github.kasuganobot.stream.core.log.LogLevel
import io.github.kasuganobot.stream.core.log.PasteUploadResult
import io.github.kasuganobot.stream.core.network.runCatchingCancellable
import io.github.kasuganobot.stream.ui.components.ExpressiveMorphChip
import io.github.kasuganobot.stream.ui.components.UiFormatters
import io.github.kasuganobot.stream.ui.components.copyTextToClipboard
import io.github.kasuganobot.stream.ui.theme.ExpressiveMotionSpecs
import io.github.kasuganobot.stream.ui.theme.LocalIsAmoledTheme
import io.github.kasuganobot.stream.ui.theme.LocalIsDarkTheme
import java.util.Locale
import kotlinx.coroutines.launch

private enum class DiagnosticLevelFilter(val label: String) {
    ALL("全部"),
    INFO("INFO"),
    WARN("WARN"),
    ERROR("ERROR");

    fun matches(level: LogLevel): Boolean = when (this) {
        ALL -> true
        INFO -> level == LogLevel.INFO
        WARN -> level == LogLevel.WARN
        ERROR -> level == LogLevel.ERROR
    }
}

private enum class PasteExpiryOption(val label: String, val seconds: Int) {
    HOURS_24("24 小时", 86_400),
    DAYS_7("7 天", 7 * 86_400),
    DAYS_30("30 天", 30 * 86_400)
}

private sealed interface PasteUploadUiState {
    data object Idle : PasteUploadUiState
    data object Uploading : PasteUploadUiState
    data class Success(val result: PasteUploadResult) : PasteUploadUiState
    data class Error(val message: String) : PasteUploadUiState
}

/**
 * Material 3 Expressive full-height diagnostic console & log exporter sheet:
 * - Real-time 3.00 MB rolling storage progress bar (`X KB / 3 MB`).
 * - Level filter chips (`全部`, `INFO`, `WARN`, `ERROR`), keyword filter, auto-scroll to latest, and `清空日志`.
 * - Monospace color-coded live log viewer (`INFO` cyan/primary, `WARN` amber, `ERROR` coral red).
 * - Zero-permission SAF `.log` file export (`ActivityResultContracts.CreateDocument("text/plain")`).
 * - Direct encrypted `paste.debian.net` REST upload with expiry selector (`24 小时`, `7 天`, `30 天`),
 *   one-tap link copy, and external browser launch.
 */
@Composable
fun DiagnosticLogSheet(
    onDismiss: () -> Unit,
    uploader: DebianPasteUploader = remember { DebianPasteUploader() }
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val isDark = LocalIsDarkTheme.current
    val isAmoled = LocalIsAmoledTheme.current

    val entries by AppLog.entries.collectAsState()
    val totalSizeBytes by AppLog.totalSizeBytes.collectAsState()

    var selectedFilter by remember { mutableStateOf(DiagnosticLevelFilter.ALL) }
    var keywordQuery by remember { mutableStateOf("") }
    var autoScrollLatest by remember { mutableStateOf(true) }

    var selectedExpiryIndex by remember { mutableIntStateOf(0) }
    var showPasteTokenField by remember { mutableStateOf(false) }
    var pasteApiToken by remember { mutableStateOf("") }
    var pasteTokenVisible by remember { mutableStateOf(false) }
    var uploadState by remember { mutableStateOf<PasteUploadUiState>(PasteUploadUiState.Idle) }
    var includeRecentLog by remember { mutableStateOf(false) }
    val isUploading = uploadState is PasteUploadUiState.Uploading
    var isExportingFile by remember { mutableStateOf(false) }
    var copyingPlayback by remember { mutableStateOf(false) }

    val exportFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain")
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            isExportingFile = true
            val res = AppLog.exportToUri(context, uri)
            isExportingFile = false
            res.fold(
                onSuccess = { writtenBytes ->
                    Toast.makeText(
                        context,
                        "诊断日志导出成功 (${UiFormatters.formatByteSize(writtenBytes)})",
                        Toast.LENGTH_SHORT
                    ).show()
                },
                onFailure = { err ->
                    Toast.makeText(
                        context,
                        "导出日志文件失败: ${err.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            )
        }
    }

    val infoCount = remember(entries) { entries.count { it.level == LogLevel.INFO } }
    val warnCount = remember(entries) { entries.count { it.level == LogLevel.WARN } }
    val errorCount = remember(entries) { entries.count { it.level == LogLevel.ERROR } }

    val trimmedKeyword = remember(keywordQuery) { keywordQuery.trim() }
    val filteredEntries = remember(entries, selectedFilter, trimmedKeyword) {
        entries.filter { entry ->
            selectedFilter.matches(entry.level) &&
                (trimmedKeyword.isEmpty() ||
                    entry.tag.contains(trimmedKeyword, ignoreCase = true) ||
                    entry.message.contains(trimmedKeyword, ignoreCase = true) ||
                    entry.threadName.contains(trimmedKeyword, ignoreCase = true) ||
                    entry.level.label.contains(trimmedKeyword, ignoreCase = true))
        }
    }

    val listState = rememberLazyListState()
    LaunchedEffect(filteredEntries.size, autoScrollLatest) {
        if (autoScrollLatest && filteredEntries.isNotEmpty()) {
            listState.scrollToItem(filteredEntries.lastIndex)
        }
    }

    val rawQuotaFraction = (totalSizeBytes.toFloat() / AppLog.MAX_LOG_BYTES.toFloat()).coerceIn(0f, 1f)
    val animatedQuota by animateFloatAsState(
        targetValue = rawQuotaFraction,
        animationSpec = ExpressiveMotionSpecs.smoothEffectsSpring(),
        label = "logQuotaProgress"
    )

    val cyanAccent = if (isDark) Color(0xFF38D4F5) else Color(0xFF006879)
    val amberAccent = if (isDark) Color(0xFFFFB74D) else Color(0xFFB26A00)
    val coralRedAccent = if (isDark) Color(0xFFFF6B81) else Color(0xFFD32F2F)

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
                .padding(horizontal = 18.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 1. Header Row + Clear Action
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier.size(38.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Filled.BugReport,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(21.dp)
                            )
                        }
                    }
                    Column {
                        Text(
                            text = "运行日志",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "循环覆盖，Cookie 和令牌已脱敏",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                TextButton(
                    enabled = !isUploading,
                    onClick = {
                        AppLog.clear()
                        includeRecentLog = false
                        uploadState = PasteUploadUiState.Idle
                        Toast.makeText(context, "已清空诊断日志", Toast.LENGTH_SHORT).show()
                    }
                ) {
                    Icon(
                        imageVector = Icons.Filled.DeleteSweep,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text("清空日志", color = MaterialTheme.colorScheme.error)
                }
            }

            // 2. Real-Time Storage Quota Progress Card
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "${formatQuotaUsed(totalSizeBytes)} / 3 MB",
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        TextButton(
                            enabled = !copyingPlayback,
                            onClick = {
                                copyingPlayback = true
                                scope.launch {
                                    try {
                                        val text = AppLog.playbackDigest()
                                        if (text.isBlank()) {
                                            Toast.makeText(context, "暂无播放摘要，请先观看直播", Toast.LENGTH_SHORT).show()
                                        } else {
                                            copyTextToClipboard(context, "播放摘要", text, "已复制播放摘要，不含房间号和请求地址")
                                        }
                                    } catch (e: kotlinx.coroutines.CancellationException) {
                                        throw e
                                    } catch (_: Exception) {
                                        Toast.makeText(context, "复制失败，请尝试导出为文件", Toast.LENGTH_SHORT).show()
                                    } finally {
                                        copyingPlayback = false
                                    }
                                }
                            }
                        ) {
                            Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(5.dp))
                            Text(if (copyingPlayback) "整理中…" else "复制播放摘要")
                        }
                    }
                    LinearProgressIndicator(
                        progress = { animatedQuota },
                        color = if (rawQuotaFraction > 0.90f) amberAccent else MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(7.dp)
                            .clip(RoundedCornerShape(99.dp))
                    )
                }
            }

            // 3. Level Filter Chips (全部 / INFO / WARN / ERROR) + Auto-scroll toggle
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ExpressiveMorphChip(
                    selected = selectedFilter == DiagnosticLevelFilter.ALL,
                    label = DiagnosticLevelFilter.ALL.label,
                    accentColor = MaterialTheme.colorScheme.primary,
                    trailingBadge = entries.size.toString(),
                    onClick = { selectedFilter = DiagnosticLevelFilter.ALL }
                )
                ExpressiveMorphChip(
                    selected = selectedFilter == DiagnosticLevelFilter.INFO,
                    label = DiagnosticLevelFilter.INFO.label,
                    accentColor = cyanAccent,
                    leadingDotColor = cyanAccent,
                    trailingBadge = infoCount.toString(),
                    onClick = { selectedFilter = DiagnosticLevelFilter.INFO }
                )
                ExpressiveMorphChip(
                    selected = selectedFilter == DiagnosticLevelFilter.WARN,
                    label = DiagnosticLevelFilter.WARN.label,
                    accentColor = amberAccent,
                    leadingDotColor = amberAccent,
                    trailingBadge = warnCount.toString(),
                    onClick = { selectedFilter = DiagnosticLevelFilter.WARN }
                )
                ExpressiveMorphChip(
                    selected = selectedFilter == DiagnosticLevelFilter.ERROR,
                    label = DiagnosticLevelFilter.ERROR.label,
                    accentColor = coralRedAccent,
                    leadingDotColor = coralRedAccent,
                    trailingBadge = errorCount.toString(),
                    onClick = { selectedFilter = DiagnosticLevelFilter.ERROR }
                )
            }

            // 4. Keyword Filter Input + Auto-scroll Toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = keywordQuery,
                    onValueChange = { keywordQuery = it },
                    placeholder = {
                        Text(
                            text = "搜索关键词或状态码",
                            style = MaterialTheme.typography.bodySmall
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Filled.Search,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                    },
                    trailingIcon = if (keywordQuery.isNotEmpty()) {
                        {
                            IconButton(onClick = { keywordQuery = "" }) {
                                Icon(
                                    imageVector = Icons.Filled.Clear,
                                    contentDescription = "清除搜索关键字",
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    } else {
                        null
                    },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodySmall,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.weight(1f)
                )

                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = if (autoScrollLatest) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainer
                    },
                    border = BorderStroke(
                        1.dp,
                        if (autoScrollLatest) {
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)
                        } else {
                            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                        }
                    ),
                    modifier = Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .toggleable(value = autoScrollLatest, role = Role.Switch) { autoScrollLatest = it }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.VerticalAlignBottom,
                            contentDescription = null,
                            tint = if (autoScrollLatest) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "自动滚动",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = if (autoScrollLatest) FontWeight.Bold else FontWeight.Medium,
                            color = if (autoScrollLatest) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                }
            }

            // 5. Monospace Scrollable Log Console Viewer
            val consoleBg = when {
                isAmoled -> Color.Black
                isDark -> Color(0xFF0A0D14)
                else -> Color(0xFFF3F5FC)
            }
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = consoleBg,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(260.dp)
            ) {
                if (filteredEntries.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (entries.isEmpty()) {
                                "暂无日志"
                            } else {
                                "没有匹配的日志"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    LazyColumn(
                        state = listState,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        items(items = filteredEntries, key = { it.id }) { entry ->
                            DiagnosticLogEntryRow(
                                entry = entry,
                                isDark = isDark,
                                cyanAccent = cyanAccent,
                                amberAccent = amberAccent,
                                coralRedAccent = coralRedAccent,
                                onCopy = {
                                    copyTextToClipboard(
                                        context = context,
                                        label = "PureStream Log Entry",
                                        text = entry.formatLine().trimEnd(),
                                        toastMsg = "已复制该条日志"
                                    )
                                }
                            )
                        }
                    }
                }
            }

            // 6. Export & Paste.debian.net Upload Card
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "导出与分享",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "本地导出完整日志。默认只向 paste.debian.net 上传播放摘要，含设备型号，不含房间号和请求地址。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        IconButton(onClick = { showPasteTokenField = !showPasteTokenField }) {
                            Icon(
                                imageVector = Icons.Filled.Key,
                                contentDescription = "可选配置 X-Paste-Token",
                                tint = if (pasteApiToken.isNotBlank()) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.size(19.dp)
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("改为上传最近日志", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "最多 144 KiB，可能含房间号、主播名和请求地址。仅本次有效。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = includeRecentLog,
                            onCheckedChange = { includeRecentLog = it },
                            enabled = !isUploading,
                            modifier = Modifier.semantics { contentDescription = "改为上传最近日志" }
                        )
                    }

                    // Expiry Selector for paste.debian.net
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "链接有效期",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        PasteExpiryOption.entries.forEachIndexed { index, opt ->
                            ExpressiveMorphChip(
                                selected = selectedExpiryIndex == index,
                                label = opt.label,
                                onClick = { selectedExpiryIndex = index }
                            )
                        }
                    }

                    // Optional X-Paste-Token input
                    if (showPasteTokenField) {
                        OutlinedTextField(
                            value = pasteApiToken,
                            onValueChange = { pasteApiToken = it.trim() },
                            label = { Text("X-Paste-Token（留空匿名上传）") },
                            singleLine = true,
                            visualTransformation = if (pasteTokenVisible) {
                                VisualTransformation.None
                            } else {
                                PasswordVisualTransformation()
                            },
                            trailingIcon = {
                                IconButton(onClick = { pasteTokenVisible = !pasteTokenVisible }) {
                                    Icon(
                                        imageVector = if (pasteTokenVisible) {
                                            Icons.Filled.VisibilityOff
                                        } else {
                                            Icons.Filled.Visibility
                                        },
                                        contentDescription = "切换 Token 可见性"
                                    )
                                }
                            },
                            textStyle = MaterialTheme.typography.bodySmall,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    // Primary Dual Export CTA Row
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        FilledTonalButton(
                            onClick = {
                                exportFileLauncher.launch(AppLog.suggestedExportFileName())
                            },
                            enabled = !isExportingFile,
                            shape = RoundedCornerShape(14.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.FileDownload,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(if (isExportingFile) "导出中…" else "导出文件")
                        }

                        Button(
                            onClick = {
                                val expirySec = PasteExpiryOption.entries[selectedExpiryIndex].seconds
                                val sendRecentLog = includeRecentLog
                                val token = pasteApiToken
                                uploadState = PasteUploadUiState.Uploading
                                scope.launch {
                                    val res = runCatchingCancellable {
                                        val reportText = AppLog.onlineShareText(sendRecentLog)
                                        check(reportText.isNotBlank()) {
                                            if (sendRecentLog) "暂无可分享的日志" else "暂无播放摘要，未上传。请先观看直播。"
                                        }
                                        uploader.uploadLog(
                                            logText = reportText,
                                            expireSeconds = expirySec,
                                            poster = "PureStream",
                                            apiToken = token
                                        ).getOrThrow()
                                    }
                                    includeRecentLog = false
                                    uploadState = res.fold(
                                        onSuccess = { PasteUploadUiState.Success(it) },
                                        onFailure = { PasteUploadUiState.Error(it.message ?: "上传失败，请检查网络连接") }
                                    )
                                }
                            },
                            enabled = !isUploading,
                            shape = RoundedCornerShape(14.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                            modifier = Modifier
                                .weight(1.15f)
                                .heightIn(min = 48.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.CloudUpload,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(if (includeRecentLog) "上传最近日志" else "上传摘要")
                        }
                    }

                    // Upload Progress / Result / Error Feedback
                    when (val st = uploadState) {
                        PasteUploadUiState.Idle -> Unit

                        PasteUploadUiState.Uploading -> {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 8.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                LoadingIndicator(modifier = Modifier.size(24.dp))
                                Spacer(Modifier.width(10.dp))
                                Text(
                                    text = "正在上传至 paste.debian.net…",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        is PasteUploadUiState.Success -> {
                            PasteUploadSuccessCard(
                                result = st.result,
                                onCopyLink = {
                                    copyTextToClipboard(
                                        context = context,
                                        label = "PureStream Diagnostic Paste URL",
                                        text = st.result.url,
                                        toastMsg = "诊断日志链接已复制到剪贴板"
                                    )
                                },
                                onOpenBrowser = {
                                    val viewIntent = Intent(Intent.ACTION_VIEW, st.result.url.toUri())
                                    runCatching {
                                        context.startActivity(viewIntent)
                                    }.onFailure {
                                        Toast.makeText(context, "未找到可打开链接的浏览器应用", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            )
                        }

                        is PasteUploadUiState.Error -> {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.errorContainer,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = "${st.message}\n也可点「导出文件」保存完整日志。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.padding(12.dp)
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
private fun DiagnosticLogEntryRow(
    entry: LogEntry,
    isDark: Boolean,
    cyanAccent: Color,
    amberAccent: Color,
    coralRedAccent: Color,
    onCopy: () -> Unit
) {
    val badgeColor = when (entry.level) {
        LogLevel.DEBUG -> if (isDark) Color(0xFF90A4AE) else Color(0xFF546E7A)
        LogLevel.INFO -> cyanAccent
        LogLevel.WARN -> amberAccent
        LogLevel.ERROR -> coralRedAccent
    }

    val messageColor = when (entry.level) {
        LogLevel.ERROR -> coralRedAccent
        LogLevel.WARN -> amberAccent
        else -> MaterialTheme.colorScheme.onSurface
    }

    val shortTime = remember(entry.formattedTime) {
        entry.formattedTime.substringAfter(' ', entry.formattedTime)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onCopy)
            .background(
                if (entry.level == LogLevel.ERROR) {
                    coralRedAccent.copy(alpha = 0.08f)
                } else {
                    Color.Transparent
                }
            )
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(5.dp),
                color = badgeColor.copy(alpha = 0.18f),
                border = BorderStroke(0.8.dp, badgeColor.copy(alpha = 0.55f))
            ) {
                Text(
                    text = entry.level.label,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = badgeColor,
                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                )
            }
            Text(
                text = shortTime,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.5.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = entry.tag,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            Text(
                text = "[${entry.threadName}]",
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        Text(
            text = entry.message,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.5.sp,
            lineHeight = 15.5.sp,
            color = messageColor
        )
    }
}

@Composable
private fun PasteUploadSuccessCard(
    result: PasteUploadResult,
    onCopyLink: () -> Unit,
    onOpenBrowser: () -> Unit
) {
    val emerald = Color(0xFF2EE59D)
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = emerald.copy(alpha = 0.12f),
        border = BorderStroke(1.dp, emerald.copy(alpha = 0.55f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.CheckCircle,
                    contentDescription = null,
                    tint = emerald,
                    modifier = Modifier.size(19.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "已上传至 paste.debian.net",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    val metaNote = buildString {
                        append("大小 ${UiFormatters.formatByteSize(result.uploadedBytes.toLong())}")
                        if (result.wasTruncated) {
                            append(" · 已保留最近的日志")
                        }
                    }
                    Text(
                        text = metaNote,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            HorizontalDivider(color = emerald.copy(alpha = 0.25f))

            SelectionContainer {
                Text(
                    text = result.url,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = onCopyLink,
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Filled.ContentCopy,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("复制链接")
                }

                OutlinedButton(
                    onClick = onOpenBrowser,
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("浏览器打开")
                }
            }
        }
    }
}

private fun formatQuotaUsed(bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L)
    return when {
        safe >= 1_048_576L -> String.format(Locale.US, "%.2f MB", safe / 1_048_576.0)
        safe >= 1024L -> String.format(Locale.US, "%.1f KB", safe / 1024.0)
        else -> "$safe B"
    }
}
