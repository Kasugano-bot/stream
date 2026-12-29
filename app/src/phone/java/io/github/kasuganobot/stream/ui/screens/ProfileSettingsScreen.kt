package io.github.kasuganobot.stream.ui.screens

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Login
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.core.net.toUri
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import io.github.kasuganobot.stream.BuildConfig
import io.github.kasuganobot.stream.core.log.AppLog
import io.github.kasuganobot.stream.core.model.DecodeMode
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlatformAuthHealth
import io.github.kasuganobot.stream.core.model.PlatformAuthStatus
import io.github.kasuganobot.stream.core.model.RecordedVideoItem
import io.github.kasuganobot.stream.core.model.ReleaseUpdateInfo
import io.github.kasuganobot.stream.core.model.ThemeModePreference
import io.github.kasuganobot.stream.core.model.BackupPreview
import io.github.kasuganobot.stream.ui.StreamUiBridge
import io.github.kasuganobot.stream.ui.UiUpdateState
import io.github.kasuganobot.stream.ui.components.ExpressiveMorphChip
import io.github.kasuganobot.stream.ui.components.LiveStatusBadge
import io.github.kasuganobot.stream.ui.components.PlatformAsyncImage
import io.github.kasuganobot.stream.ui.components.PlatformBrandPill
import io.github.kasuganobot.stream.ui.components.UiFormatters
import io.github.kasuganobot.stream.ui.theme.adaptiveBrandColor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BackupRestoreDialog(
    bridge: StreamUiBridge,
    backup: BackupPreview,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var merge by remember(backup) { mutableStateOf(true) }
    var saving by remember(backup) { mutableStateOf(false) }
    var error by remember(backup) { mutableStateOf<String?>(null) }
    val contents = remember(backup) {
        listOfNotNull(
            backup.followedCount?.let { "关注 $it" },
            backup.groupCount?.let { "分组 $it" },
            backup.categoryCount?.let { "收藏分区 $it" },
            backup.historyCount?.let { "观看历史 $it" },
            backup.searchCount?.let { "搜索记录 $it" },
            backup.keywordCount?.let { "关键词 $it" },
            backup.nicknameCount?.let { "昵称 $it" },
            "偏好设置".takeIf { backup.hasSettings }
        ).joinToString(" · ")
    }
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text("恢复备份") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(contents, style = MaterialTheme.typography.bodyMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ExpressiveMorphChip(merge, "合并", { if (!saving) { merge = true; error = null } })
                    ExpressiveMorphChip(!merge, "覆盖", { if (!saving) { merge = false; error = null } })
                }
                Text(
                    if (merge) "合并关注、同名分组、收藏、历史和屏蔽规则。保留本机的主题与播放设置。"
                    else "备份中包含的项目将替换本机对应数据，包括空列表。登录状态和本地录像不受影响。",
                    color = if (merge) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !saving,
                onClick = {
                    if (saving) return@TextButton
                    saving = true
                    error = null
                    scope.launch {
                        val result = try {
                            bridge.restoreBackup(backup, merge)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            Result.failure(t)
                        }
                        result.fold(
                            onSuccess = {
                                Toast.makeText(context, if (merge) "备份已合并" else "备份已恢复", Toast.LENGTH_SHORT).show()
                                onDismiss()
                            },
                            onFailure = { err ->
                                error = (err as? IllegalArgumentException)?.message ?: "无法恢复备份，请检查可用空间"
                                saving = false
                            }
                        )
                    }
                }
            ) {
                Text(if (saving) "恢复中…" else if (merge) "合并到本机" else "覆盖恢复")
            }
        },
        dismissButton = {
            TextButton(enabled = !saving, onClick = onDismiss) { Text("取消") }
        }
    )
}

private enum class ProfileModalSheet {
    NONE,
    RECORDINGS,
    HISTORY,
    UPDATE,
    FILTERS,
    LOGS
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProfileSettingsScreen(
    bridge: StreamUiBridge,
    onEnterRoom: (LiveRoom) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val preferences by bridge.preferences.collectAsState()
    val cookies by bridge.platformCookies.collectAsState()
    val authHealthMap by bridge.platformAuthHealth.collectAsState()
    val followedRooms by bridge.followedRooms.collectAsState()
    val recordings by bridge.recordings.collectAsState()
    val watchHistory by bridge.watchHistory.collectAsState()
    val updateState by bridge.updateState.collectAsState()

    var activeLoginPlatform by remember { mutableStateOf<Platform?>(null) }
    var activeModal by remember { mutableStateOf(ProfileModalSheet.NONE) }
    var isManualAuthChecking by remember { mutableStateOf(false) }
    var manualAuthCheckSummary by remember { mutableStateOf<String?>(null) }

    // SAF Backup Export Launcher (CreateDocument)
    val exportBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            bridge.exportBackup(uri).fold(
                onSuccess = {
                    Toast.makeText(context, "配置与关注列表备份导出成功！", Toast.LENGTH_SHORT).show()
                },
                onFailure = { err ->
                    Toast.makeText(context, "导出备份失败: ${err.message}", Toast.LENGTH_SHORT).show()
                }
            )
        }
    }

    var preview by remember { mutableStateOf<BackupPreview?>(null) }
    var readingBackup by remember { mutableStateOf(false) }
    val importBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null || readingBackup) return@rememberLauncherForActivityResult
        scope.launch {
            readingBackup = true
            try {
                bridge.previewBackup(uri).fold(
                    onSuccess = { preview = it },
                    onFailure = { err ->
                        val message = if (err.javaClass == IllegalArgumentException::class.java) err.message else null
                        Toast.makeText(context, message ?: "无法读取备份，请选择有效的流光直播 JSON 文件", Toast.LENGTH_LONG).show()
                    }
                )
            } finally {
                readingBackup = false
            }
        }
    }
    preview?.let { backup ->
        BackupRestoreDialog(bridge, backup, onDismiss = { preview = null })
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.statusBars)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // 1. Expressive Brand & Stats Hero Card
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(46.dp)
                            .clip(RoundedCornerShape(14.dp))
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
                            modifier = Modifier.size(26.dp)
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "流光直播 PureStream",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "v${BuildConfig.VERSION_NAME} · 轻量 · 120Hz · 零广告纯享聚合",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                // Quick Entry Grid: 直播录像库 / 观看历史 / 应用升级
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    QuickFeatureStatCard(
                        icon = Icons.Filled.VideoLibrary,
                        title = "直播录像",
                        subtitle = "${recordings.size} 个文件",
                        onClick = { activeModal = ProfileModalSheet.RECORDINGS },
                        modifier = Modifier.weight(1f)
                    )
                    QuickFeatureStatCard(
                        icon = Icons.Filled.History,
                        title = "观看历史",
                        subtitle = "${watchHistory.size} 条记录",
                        onClick = { activeModal = ProfileModalSheet.HISTORY },
                        modifier = Modifier.weight(1f)
                    )
                    val hasUpdate = updateState is UiUpdateState.Available || updateState is UiUpdateState.ReadyToInstall
                    QuickFeatureStatCard(
                        icon = Icons.Filled.SystemUpdate,
                        title = "在线升级",
                        subtitle = if (hasUpdate) "发现新版本!" else "v${BuildConfig.VERSION_NAME}",
                        highlight = hasUpdate,
                        onClick = { activeModal = ProfileModalSheet.UPDATE },
                        modifier = Modifier.weight(1f)
                    )
                    DiagnosticLogStatCard(
                        onClick = { activeModal = ProfileModalSheet.LOGS },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        // 2. 五大平台账号登录管理 (Bilibili / Huya / Douyu / Douyin / Kuaishou 扫码 + 网页 + Cookie 登录 + 生命周期巡检；Twitch & Kick 免登录)
        val isAnyPlatformVerifying = isManualAuthChecking ||
            Platform.loginSupportedEntries.any { authHealthMap[it]?.status == PlatformAuthStatus.VERIFYING }
        val expiredPlatforms = remember(authHealthMap) {
            Platform.loginSupportedEntries.filter { authHealthMap[it]?.hasExpiredAlert == true }
        }

        SettingsGroupCard(
            title = "平台账号登录",
            subtitle = "五大平台均支持扫码 / 网页 / Cookie 导入，支持静默自动续期与过期无损降级保护",
            icon = Icons.Filled.AccountCircle,
            headerTrailing = {
                OutlinedButton(
                    onClick = {
                        if (isAnyPlatformVerifying) return@OutlinedButton
                        val hasAnySavedCookie = Platform.loginSupportedEntries.any { !cookies[it].isNullOrBlank() }
                        if (!hasAnySavedCookie) {
                            val msg = "当前尚未登录任何平台账号"
                            manualAuthCheckSummary = msg
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            return@OutlinedButton
                        }
                        scope.launch {
                            isManualAuthChecking = true
                            try {
                                val results = bridge.verifyAllPlatformSessions(force = true)
                                val summary = summarizeManualAuthCheckResults(results)
                                manualAuthCheckSummary = summary
                                Toast.makeText(context, summary, Toast.LENGTH_SHORT).show()
                            } finally {
                                isManualAuthChecking = false
                            }
                        }
                    },
                    enabled = !isAnyPlatformVerifying,
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    modifier = Modifier.height(34.dp)
                ) {
                    if (isAnyPlatformVerifying) {
                        CircularProgressIndicator(
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("检测中...", style = MaterialTheme.typography.labelMedium)
                    } else {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text("立即检测", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        ) {
            if (expiredPlatforms.isNotEmpty()) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 4.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.ErrorOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(20.dp)
                        )
                        Text(
                            text = "检测到 ${expiredPlatforms.joinToString("、") { it.displayName }} 登录已过期，当前已自动降级为游客模式，请重新登录以恢复高画质与完整功能",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }

            manualAuthCheckSummary?.let { summaryText ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 4.dp)
                ) {
                    Text(
                        text = summaryText,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                }
            }

            Platform.loginSupportedEntries.forEachIndexed { idx, platform ->
                val cookie = cookies[platform].orEmpty()
                val hasSavedCookie = cookie.isNotBlank()
                val health = authHealthMap[platform] ?: PlatformAuthHealth(
                    platform = platform,
                    status = if (hasSavedCookie) {
                        PlatformAuthStatus.UNVERIFIED
                    } else {
                        PlatformAuthStatus.NOT_LOGGED_IN
                    }
                )
                val isExpiredOrInvalid = health.hasExpiredAlert
                val isValid = health.status == PlatformAuthStatus.VALID
                val isVerifying = health.status == PlatformAuthStatus.VERIFYING

                if (idx > 0) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 8.dp)
                    ) {
                        val indicatorColor = when {
                            isValid -> Color(0xFF2EE59D)
                            isExpiredOrInvalid -> MaterialTheme.colorScheme.error
                            else -> platform.adaptiveBrandColor()
                        }
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(indicatorColor)
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = platform.displayName,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = formatPlatformAuthPrimaryLine(health),
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = if (isExpiredOrInvalid) FontWeight.SemiBold else FontWeight.Normal,
                                color = when {
                                    isValid -> Color(0xFF2EE59D)
                                    isExpiredOrInvalid -> MaterialTheme.colorScheme.error
                                    isVerifying -> MaterialTheme.colorScheme.primary
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                            if (isValid && (health.lastCheckedAtEpochMs > 0L || health.lastAutoRenewedAtEpochMs > 0L)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    if (health.lastCheckedAtEpochMs > 0L) {
                                        Text(
                                            text = "上次校验 ${formatRelativeCheckTime(health.lastCheckedAtEpochMs)}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    if (health.lastAutoRenewedAtEpochMs > 0L) {
                                        Surface(
                                            shape = RoundedCornerShape(999.dp),
                                            color = Color(0xFF2EE59D).copy(alpha = 0.16f)
                                        ) {
                                            Text(
                                                text = "已自动续期",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = Color(0xFF2EE59D),
                                                fontWeight = FontWeight.SemiBold,
                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 1.dp)
                                            )
                                        }
                                    }
                                }
                            } else if (isExpiredOrInvalid &&
                                health.status == PlatformAuthStatus.EXPIRED &&
                                health.displayAccountSummary.isNotBlank() &&
                                health.statusMessage.isNotBlank()
                            ) {
                                Text(
                                    text = health.statusMessage,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error.copy(alpha = 0.85f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (hasSavedCookie || isExpiredOrInvalid) {
                            IconButton(
                                onClick = {
                                    scope.launch {
                                        try {
                                            bridge.clearPlatformCookie(platform)
                                        } catch (ce: CancellationException) {
                                            throw ce
                                        } catch (_: Exception) {
                                            Toast.makeText(context, "退出登录失败，请稍后重试", Toast.LENGTH_SHORT).show()
                                            return@launch
                                        }
                                        Toast.makeText(
                                            context,
                                            if (isExpiredOrInvalid) {
                                                "已清除${platform.displayName}过期凭证"
                                            } else {
                                                "已退出${platform.displayName}登录"
                                            },
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                }
                            ) {
                                Icon(
                                    imageVector = if (isExpiredOrInvalid) {
                                        Icons.Filled.Delete
                                    } else {
                                        Icons.AutoMirrored.Filled.Logout
                                    },
                                    contentDescription = if (isExpiredOrInvalid) "清除过期凭证" else "退出登录",
                                    tint = MaterialTheme.colorScheme.error
                                )
                            }
                        }

                        if (isExpiredOrInvalid) {
                            Button(
                                onClick = { activeLoginPlatform = platform },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error,
                                    contentColor = MaterialTheme.colorScheme.onError
                                ),
                                shape = RoundedCornerShape(14.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.Login,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text("重新登录", fontWeight = FontWeight.Bold)
                            }
                        } else {
                            FilledTonalButton(
                                onClick = { activeLoginPlatform = platform },
                                shape = RoundedCornerShape(14.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.Login,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(if (hasSavedCookie) "更新登录" else "登录")
                            }
                        }
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
            Text(
                text = "Twitch 与 Kick 免登录即可完整使用最高原画直播、全网搜索与实时弹幕，无需配置账号",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp)
            )
        }

        // 3. 外观与省电主题 (ThemeModePreference + AMOLED #000000 + Dynamic Color)
        SettingsGroupCard(
            title = "主题外观与 AMOLED 省电",
            subtitle = "Material 3 Expressive 动态配色与纯黑像素级省电",
            icon = Icons.Filled.Palette
        ) {
            Text(
                text = "主题色彩模式",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(top = 6.dp, bottom = 10.dp)
            ) {
                ThemeModePreference.entries.forEach { mode ->
                    ExpressiveMorphChip(
                        selected = preferences.themeMode == mode,
                        label = mode.displayName,
                        onClick = {
                            bridge.updatePreferences { it.copy(themeMode = mode) }
                        }
                    )
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                SettingsSwitchRow(
                    title = "Material You 系统动态取色",
                    subtitle = "跟随壁纸主色调生成 Expressive 配色方案",
                    checked = preferences.dynamicColor,
                    onCheckedChange = { enabled ->
                        bridge.updatePreferences { it.copy(dynamicColor = enabled) }
                    }
                )
            }
        }

        // 4. 播放解码与 120Hz 高刷屏幕设置
        SettingsGroupCard(
            title = "播放解码与高刷显示",
            subtitle = "硬件加速解码优先，异常自动无缝回退软解",
            icon = Icons.Filled.Memory
        ) {
            Text(
                text = "默认视频解码引擎",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(top = 6.dp, bottom = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                DecodeMode.entries.forEach { mode ->
                    ExpressiveMorphChip(
                        selected = preferences.decodeMode == mode,
                        label = mode.displayName,
                        onClick = {
                            bridge.setDecodeMode(mode)
                        }
                    )
                }
            }

            Text(
                text = "默认首选清晰度",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            val qualityRanks = listOf(
                0 to "原画 / 最高",
                1 to "蓝光 1080P",
                2 to "超清 720P",
                3 to "流畅省流"
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(top = 6.dp, bottom = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                qualityRanks.forEach { (rank, label) ->
                    ExpressiveMorphChip(
                        selected = preferences.preferredQualityRank == rank,
                        label = label,
                        onClick = {
                            bridge.updatePreferences { it.copy(preferredQualityRank = rank) }
                        }
                    )
                }
            }

            Text(
                text = "分区页默认展示平台",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(top = 6.dp, bottom = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Platform.entries.forEach { p ->
                    val brand = p.adaptiveBrandColor()
                    ExpressiveMorphChip(
                        selected = preferences.defaultPlatform == p,
                        label = p.displayName,
                        accentColor = brand,
                        leadingDotColor = brand,
                        onClick = {
                            bridge.updatePreferences { it.copy(defaultPlatform = p) }
                        }
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

            SettingsSwitchRow(
                title = "120Hz 高刷屏幕适配",
                subtitle = "操作和滚动弹幕优先高刷。竖屏、全屏或小窗静看时，普通帧率视频会尝试降至 60Hz 省电",
                checked = preferences.highRefreshRate,
                onCheckedChange = { enabled ->
                    bridge.updatePreferences { it.copy(highRefreshRate = enabled) }
                    bridge.applyHighRefreshRate(enabled)
                }
            )

            SettingsSwitchRow(
                title = "直播卡顿 2 秒自动刷新恢复",
                subtitle = "检测到缓冲停滞或画面卡住满 2 秒时自动刷新直播流恢复画面",
                checked = preferences.autoRefreshOnStall,
                onCheckedChange = { enabled ->
                    bridge.updatePreferences { it.copy(autoRefreshOnStall = enabled) }
                }
            )

            SettingsSwitchRow(
                title = "后台持续播放",
                subtitle = "切至后台或息屏时保持直播音频不中断",
                checked = preferences.backgroundPlay,
                onCheckedChange = { enabled ->
                    bridge.updatePreferences { it.copy(backgroundPlay = enabled) }
                }
            )

            SettingsSwitchRow(
                title = "返回桌面自动画中画 (PiP)",
                subtitle = "在直播间按 Home 键或上滑回桌面时自动进入悬浮小窗",
                checked = preferences.autoPiP,
                onCheckedChange = { enabled ->
                    bridge.updatePreferences { it.copy(autoPiP = enabled) }
                }
            )
            DanmakuFilterButton(preferences.danmakuFilters) {
                activeModal = ProfileModalSheet.FILTERS
            }
        }

        // 5. 数据备份导出与恢复 + GitHub Release 升级入口
        SettingsGroupCard(
            title = "数据备份与版本升级",
            subtitle = "本地备份含 ${followedRooms.size} 个关注、分组、历史和屏蔽规则，不含登录 Cookie 和 GitHub 令牌",
            icon = Icons.Filled.Speed
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                FilledTonalButton(
                    onClick = {
                        val dateTag = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
                        exportBackupLauncher.launch("PureStream_backup_$dateTag.json")
                    },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Filled.FileDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("导出备份 JSON")
                }

                OutlinedButton(
                    enabled = !readingBackup,
                    onClick = {
                        importBackupLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                    },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Filled.CloudUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (readingBackup) "读取中…" else "恢复备份")
                }
            }

            Spacer(Modifier.height(6.dp))

            FilledTonalButton(
                onClick = { activeModal = ProfileModalSheet.LOGS },
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
            ) {
                Icon(Icons.Filled.BugReport, contentDescription = null, modifier = Modifier.size(19.dp))
                Spacer(Modifier.width(8.dp))
                DiagnosticLogButtonLabel()
            }

            Spacer(Modifier.height(6.dp))

            Button(
                onClick = { activeModal = ProfileModalSheet.UPDATE },
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
            ) {
                Icon(Icons.Filled.SystemUpdate, contentDescription = null, modifier = Modifier.size(19.dp))
                Spacer(Modifier.width(8.dp))
                Text("检查 GitHub Release 在线更新 (当前 v${BuildConfig.VERSION_NAME})")
            }
        }

        Spacer(Modifier.height(16.dp))
    }

    // Platform Login Sheet (QR Code + WebView + Manual Cookie Import)
    activeLoginPlatform?.takeIf { it.supportsAccountLogin }?.let { targetPlatform ->
        PlatformLoginSheet(
            platform = targetPlatform,
            existingCookie = cookies[targetPlatform].orEmpty(),
            bridge = bridge,
            authHealth = authHealthMap[targetPlatform],
            onDismiss = { activeLoginPlatform = null }
        )
    }

    // Recordings, History, and GitHub Release Update Sheets
    when (activeModal) {
        ProfileModalSheet.NONE -> Unit
        ProfileModalSheet.FILTERS -> {
            DanmakuFilterSheet(bridge) { activeModal = ProfileModalSheet.NONE }
        }
        ProfileModalSheet.RECORDINGS -> {
            RecordingsSheet(
                recordings = recordings,
                onDelete = { bridge.deleteRecording(it) },
                onDismiss = { activeModal = ProfileModalSheet.NONE }
            )
        }
        ProfileModalSheet.HISTORY -> {
            HistorySheet(
                history = watchHistory,
                onEnterRoom = { room ->
                    activeModal = ProfileModalSheet.NONE
                    onEnterRoom(room)
                },
                onClearHistory = { bridge.clearWatchHistory() },
                onDismiss = { activeModal = ProfileModalSheet.NONE }
            )
        }
        ProfileModalSheet.UPDATE -> {
            UpdateSheet(
                bridge = bridge,
                onDismiss = { activeModal = ProfileModalSheet.NONE }
            )
        }
        ProfileModalSheet.LOGS -> {
            DiagnosticLogSheet(
                onDismiss = { activeModal = ProfileModalSheet.NONE }
            )
        }
    }
}

internal fun formatAccountLoginSubtitle(
    @Suppress("UNUSED_PARAMETER") platform: Platform,
    loggedIn: Boolean,
    supportsQr: Boolean = true
): String = when {
    loggedIn -> "已登录 · Cookie 凭证已就绪"
    supportsQr -> "未登录 · 支持扫码 / 网页 / Cookie 登录"
    else -> "未登录 · 支持网页 / Cookie 登录"
}

internal fun formatPlatformAuthPrimaryLine(health: PlatformAuthHealth): String = when (health.status) {
    PlatformAuthStatus.VALID -> {
        val summary = health.displayAccountSummary.ifBlank { "Cookie 凭证有效" }
        "已登录 · $summary"
    }
    PlatformAuthStatus.VERIFYING -> "正在校验并尝试自动续期..."
    PlatformAuthStatus.UNVERIFIED -> {
        if (health.statusMessage.isNotBlank()) {
            "已保存凭证 · ${health.statusMessage}"
        } else {
            "已保存凭证 · 待联网校验"
        }
    }
    PlatformAuthStatus.EXPIRED -> {
        val prevAccount = health.displayAccountSummary
        when {
            prevAccount.isNotBlank() -> "登录已过期 · $prevAccount(已降级游客)"
            health.statusMessage.isNotBlank() -> "${health.statusMessage}(已降级游客)"
            else -> "登录已过期(已降级游客)"
        }
    }
    PlatformAuthStatus.INVALID_FORMAT -> {
        val reason = health.statusMessage.ifBlank { "凭证缺少核心字段" }
        "登录已过期 · $reason(已降级游客)"
    }
    PlatformAuthStatus.NOT_LOGGED_IN -> "未登录（部分高码率原画需登录）"
}

internal fun formatRelativeCheckTime(
    checkedAtEpochMs: Long,
    nowEpochMs: Long = System.currentTimeMillis()
): String {
    if (checkedAtEpochMs <= 0L) return ""
    val deltaMs = (nowEpochMs - checkedAtEpochMs).coerceAtLeast(0L)
    return when {
        deltaMs < 60_000L -> "刚刚"
        deltaMs < 3_600_000L -> "${deltaMs / 60_000L}分钟前"
        deltaMs < 86_400_000L -> SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(checkedAtEpochMs))
        else -> SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(checkedAtEpochMs))
    }
}

internal fun summarizeManualAuthCheckResults(
    results: Map<Platform, PlatformAuthHealth>
): String {
    val configured = Platform.loginSupportedEntries.mapNotNull { p ->
        results[p]?.takeIf { it.status != PlatformAuthStatus.NOT_LOGGED_IN }
    }
    if (configured.isEmpty()) return "当前尚未登录任何平台账号"
    val validCount = configured.count { it.status == PlatformAuthStatus.VALID }
    val renewedCount = configured.count {
        it.status == PlatformAuthStatus.VALID && it.lastAutoRenewedAtEpochMs > 0L
    }
    val expiredNames = configured.filter { it.hasExpiredAlert }.map { it.platform.shortName }
    val unverifiedCount = configured.count { it.status == PlatformAuthStatus.UNVERIFIED }
    return when {
        expiredNames.isNotEmpty() ->
            "检测完成：${expiredNames.joinToString("、")} 登录已过期，${validCount} 个平台有效"
        unverifiedCount > 0 ->
            "检测完成：${validCount} 个平台有效，${unverifiedCount} 个平台因网络波动待稍后复核"
        renewedCount > 0 ->
            "检测完成：已登录的 ${validCount} 个平台均有效（${renewedCount} 个已自动续期）"
        else ->
            "检测完成：已登录的 ${validCount} 个平台凭证均有效"
    }
}

@Composable
private fun DiagnosticLogStatCard(
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val logTotalBytes by AppLog.totalSizeBytes.collectAsState()
    QuickFeatureStatCard(
        icon = Icons.Filled.BugReport,
        title = "运行日志",
        subtitle = "${UiFormatters.formatByteSize(logTotalBytes)} / 3M",
        onClick = onClick,
        modifier = modifier
    )
}

@Composable
private fun DiagnosticLogButtonLabel() {
    val logTotalBytes by AppLog.totalSizeBytes.collectAsState()
    Text("运行日志与诊断导出 (${UiFormatters.formatByteSize(logTotalBytes)} / 3MB · 文件 & paste.debian)")
}

@Composable
private fun QuickFeatureStatCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    highlight: Boolean = false
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (highlight) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        },
        border = if (highlight) {
            BorderStroke(1.dp, MaterialTheme.colorScheme.primary)
        } else {
            null
        },
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp)
            )
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = if (highlight) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun SettingsGroupCard(
    title: String,
    subtitle: String,
    icon: ImageVector,
    headerTrailing: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.size(34.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                headerTrailing?.invoke()
            }
            Spacer(Modifier.height(4.dp))
            content()
        }
    }
}

@Composable
internal fun SettingsSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(
                value = checked,
                role = Role.Switch,
                onValueChange = onCheckedChange
            )
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = null
        )
    }
}

internal fun formatPartialRecordingWarning(item: RecordedVideoItem): String? {
    val warning = item.warning?.trim().orEmpty()
    return when {
        warning.isNotEmpty() -> warning
        item.isPartial -> "录制中途中断，已保留部分片段"
        else -> null
    }
}

/**
 * 直播录像库，保留外部播放与分享，另提供只读的本地人声回放。
 */
@Composable
fun RecordingsSheet(
    recordings: List<RecordedVideoItem>,
    onDelete: suspend (RecordedVideoItem) -> Result<Unit>,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    @Suppress("DEPRECATION")
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var pendingDelete by remember { mutableStateOf<RecordedVideoItem?>(null) }

    fun resolveVideoUri(item: RecordedVideoItem): Uri? {
        if (item.uriString.startsWith("content://")) {
            return item.uriString.toUri()
        }
        if (item.filePath.isNotBlank()) {
            val file = File(item.filePath)
            if (file.exists()) {
                return runCatching {
                    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                }.getOrNull()
            }
        }
        return item.uriString.takeIf { it.isNotBlank() }?.toUri()
    }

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
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "直播录像库 (${recordings.size})",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )

            if (recordings.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 36.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "暂无直播录像 · 在直播间右上角点击「● 录像」即可边看边录",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                val dateFmt = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                ) {
                    items(items = recordings, key = { it.id }) { rec ->
                        val partialWarning = formatPartialRecordingWarning(rec)
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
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
                                    PlatformBrandPill(platform = rec.platform)
                                    Text(
                                        text = rec.title.ifBlank { rec.fileName },
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    if (partialWarning != null) {
                                        Surface(
                                            shape = RoundedCornerShape(8.dp),
                                            color = MaterialTheme.colorScheme.errorContainer
                                        ) {
                                            Text(
                                                text = "部分录像",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.SemiBold,
                                                color = MaterialTheme.colorScheme.onErrorContainer,
                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                            )
                                        }
                                    }
                                }

                                Text(
                                    text = "${rec.streamerName} · 时长 ${UiFormatters.formatDurationClock(rec.durationSec)} · ${UiFormatters.formatByteSize(rec.sizeBytes)} · ${dateFmt.format(Date(rec.createdAtMs))}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )

                                if (partialWarning != null) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.ErrorOutline,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.size(14.dp)
                                        )
                                        Text(
                                            text = partialWarning,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.error,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }

                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    itemVerticalAlignment = Alignment.CenterVertically
                                ) {
                                    FilledTonalButton(
                                        onClick = {
                                            val uri = resolveVideoUri(rec)
                                            if (uri == null) {
                                                Toast.makeText(context, "录像文件不存在或已被移除", Toast.LENGTH_SHORT).show()
                                            } else {
                                                val playIntent = Intent(Intent.ACTION_VIEW).apply {
                                                    setDataAndType(uri, "video/*")
                                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                                }
                                                runCatching { context.startActivity(playIntent) }.onFailure {
                                                    Toast.makeText(context, "未找到支持播放该封装格式的视频播放器", Toast.LENGTH_SHORT).show()
                                                }
                                            }
                                        },
                                        shape = RoundedCornerShape(12.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                    ) {
                                        Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("播放")
                                    }

                                    OutlinedButton(
                                        onClick = {
                                            val uri = resolveVideoUri(rec)
                                            if (uri != null && uri.isLocalRecording(context.packageName)) {
                                                context.startActivity(
                                                    Intent(context, RecordingReplayActivity::class.java)
                                                        .setData(uri)
                                                        .putExtra(RecordingReplayActivity.DURATION, rec.durationSec)
                                                )
                                            } else {
                                                Toast.makeText(context, "无法读取这份录像，请检查文件或使用「播放」", Toast.LENGTH_SHORT).show()
                                            }
                                        },
                                        shape = RoundedCornerShape(12.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                    ) {
                                        Text("人声回放")
                                    }

                                    Spacer(Modifier.weight(1f))
                                    IconButton(
                                        onClick = {
                                            val uri = resolveVideoUri(rec) ?: return@IconButton
                                            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                                type = "video/*"
                                                putExtra(Intent.EXTRA_STREAM, uri)
                                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                            }
                                            val _ = runCatching {
                                                context.startActivity(Intent.createChooser(shareIntent, "分享直播录像"))
                                            }
                                        }
                                    ) {
                                        Icon(Icons.Filled.Share, contentDescription = "分享录像", modifier = Modifier.size(20.dp))
                                    }

                                    IconButton(onClick = { pendingDelete = rec }) {
                                        Icon(
                                            imageVector = Icons.Filled.Delete,
                                            contentDescription = "删除录像",
                                            tint = MaterialTheme.colorScheme.error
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

    pendingDelete?.let { item ->
        var isDeleting by remember(item.id) { mutableStateOf(false) }
        var deleteError by remember(item.id) { mutableStateOf<String?>(null) }

        AlertDialog(
            onDismissRequest = {
                if (!isDeleting) {
                    pendingDelete = null
                }
            },
            title = { Text("删除直播录像") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("确定要彻底删除「${item.fileName}」吗？此操作不可撤销。")
                    deleteError?.let { errMsg ->
                        Text(
                            text = errMsg,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !isDeleting,
                    onClick = {
                        if (isDeleting) return@TextButton
                        isDeleting = true
                        deleteError = null
                        scope.launch {
                            val result = try {
                                onDelete(item)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                Result.failure(t)
                            }
                            result.fold(
                                onSuccess = {
                                    isDeleting = false
                                    deleteError = null
                                    pendingDelete = null
                                },
                                onFailure = { err ->
                                    val msg = err.message?.trim().orEmpty().ifEmpty { "删除录像失败" }
                                    isDeleting = false
                                    deleteError = msg
                                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                }
                            )
                        }
                    }
                ) {
                    Text(
                        text = if (isDeleting) "删除中…" else "删除",
                        color = if (isDeleting) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.error
                        }
                    )
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !isDeleting,
                    onClick = { pendingDelete = null }
                ) {
                    Text("取消")
                }
            }
        )
    }
}

/**
 * 观看历史 Bottom Sheet: Lists recently watched rooms with quick re-entry & clear action.
 */
@Composable
fun HistorySheet(
    history: List<LiveRoom>,
    onEnterRoom: (LiveRoom) -> Unit,
    onClearHistory: () -> Unit,
    onDismiss: () -> Unit
) {
    @Suppress("DEPRECATION")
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
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "观看历史 (${history.size})",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                if (history.isNotEmpty()) {
                    TextButton(onClick = onClearHistory) {
                        Icon(Icons.Filled.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("清空历史")
                    }
                }
            }

            if (history.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 36.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "暂无观看记录",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                ) {
                    items(
                        items = history.distinctBy { it.uniqueKey.lowercase(Locale.ROOT) },
                        key = { it.uniqueKey.lowercase(Locale.ROOT) }
                    ) { room ->
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .clickable { onEnterRoom(room) }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                PlatformAsyncImage(
                                    url = room.coverUrl.ifBlank { room.streamerAvatar },
                                    contentDescription = room.title,
                                    platform = room.platform,
                                    widthPx = 280,
                                    fallbackText = room.streamerName,
                                    modifier = Modifier
                                        .width(104.dp)
                                        .aspectRatio(16f / 9f)
                                        .clip(RoundedCornerShape(10.dp))
                                )

                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        PlatformBrandPill(platform = room.platform)
                                    }
                                    Text(
                                        text = room.title.ifBlank { "${room.streamerName} 的直播间" },
                                        style = MaterialTheme.typography.titleSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "${room.streamerName} · #${room.roomId}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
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

/**
 * GitHub Release 内置在线升级 Bottom Sheet:
 * - Current version (`BuildConfig.VERSION_NAME`)
 * - "检查 GitHub Release 更新" button
 * - Optional GitHub Token configuration for private repository releases
 * - Formatted Release Notes changelog
 * - LinearProgressIndicator download progress + "安装更新" CTA
 */
@Composable
fun UpdateSheet(
    bridge: StreamUiBridge,
    onDismiss: () -> Unit
) {
    val preferences by bridge.preferences.collectAsState()
    val updateState by bridge.updateState.collectAsState()
    @Suppress("DEPRECATION")
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var tokenInput by rememberSaveable { mutableStateOf(preferences.githubToken) }
    var showTokenSection by remember { mutableStateOf(preferences.githubToken.isNotBlank()) }
    var tokenVisible by remember { mutableStateOf(false) }

    LaunchedEffect(updateState) {
        val st = updateState
        if (st is UiUpdateState.Error && st.isPrivateOrNotFound) {
            showTokenSection = true
        }
    }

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
                        text = "GitHub Release 在线升级",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "当前版本 v${BuildConfig.VERSION_NAME} · 仓库 ${preferences.githubOwner}/${preferences.githubRepo}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(onClick = { showTokenSection = !showTokenSection }) {
                    Icon(
                        imageVector = Icons.Filled.Key,
                        contentDescription = "配置私有仓库 GitHub Token",
                        tint = if (tokenInput.isNotBlank()) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
            }

            SettingsSwitchRow(
                title = "启动时自动检查新版本",
                subtitle = "通过 GitHub Releases API 检测最新稳定版 APK",
                checked = preferences.autoCheckUpdate,
                onCheckedChange = { enabled ->
                    bridge.updatePreferences { it.copy(autoCheckUpdate = enabled) }
                }
            )

            // Optional GitHub Token section for Private Repository Releases
            if (showTokenSection) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "GitHub 访问令牌 (私有仓库可选)",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "若仓库设为公开 (Public) 无需填写；若为私有仓库 (Private)，可配置只读 Contents Fine-grained Token 以拉取 Release 与 APK。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        @Suppress("DEPRECATION")
                        OutlinedTextField(
                            value = tokenInput,
                            onValueChange = { newVal ->
                                tokenInput = newVal
                                val trimmed = newVal.trim()
                                if (trimmed != preferences.githubToken) {
                                    bridge.updatePreferences { it.copy(githubToken = trimmed) }
                                }
                            },
                            placeholder = { Text("github_pat_... 或 ghp_...") },
                            singleLine = true,
                            visualTransformation = if (tokenVisible) {
                                VisualTransformation.None
                            } else {
                                PasswordVisualTransformation()
                            },
                            trailingIcon = {
                                IconButton(onClick = { tokenVisible = !tokenVisible }) {
                                    Icon(
                                        imageVector = if (tokenVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                        contentDescription = "切换令牌可见性"
                                    )
                                }
                            },
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }

            when (val st = updateState) {
                UiUpdateState.Idle -> {
                    Button(
                        onClick = { bridge.checkForUpdate(githubToken = tokenInput) },
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                    ) {
                        Icon(Icons.Filled.SystemUpdate, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("检查 GitHub Release 更新")
                    }
                }

                UiUpdateState.Checking -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 18.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        LoadingIndicator(modifier = Modifier.size(28.dp))
                        Spacer(Modifier.width(12.dp))
                        Text("正在向 GitHub Releases 查询最新版本...")
                    }
                }

                is UiUpdateState.UpToDate -> {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = Color(0xFF2EE59D).copy(alpha = 0.14f),
                        border = BorderStroke(1.dp, Color(0xFF2EE59D).copy(alpha = 0.55f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.CheckCircle,
                                contentDescription = null,
                                tint = Color(0xFF2EE59D)
                            )
                            Text(
                                text = "当前 v${st.currentVersion} 已是最新版本！",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = { bridge.checkForUpdate(githubToken = tokenInput) },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("重新检查")
                    }
                }

                is UiUpdateState.Available -> {
                    ReleaseChangelogCard(info = st.info)
                    Button(
                        onClick = { bridge.downloadUpdate(st.info, githubToken = tokenInput) },
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                    ) {
                        Icon(Icons.Filled.Download, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        val sizeHint = if (st.info.apkSizeBytes > 0L) {
                            " (${UiFormatters.formatByteSize(st.info.apkSizeBytes)})"
                        } else {
                            ""
                        }
                        Text("下载新版本 v${st.info.latestVersionName}$sizeHint")
                    }
                }

                is UiUpdateState.Downloading -> {
                    ReleaseChangelogCard(info = st.info)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "正在下载更新包...",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold
                            )
                            val pct = (st.progress.coerceIn(0f, 1f) * 100).roundToInt()
                            val bytesLabel = if (st.totalBytes > 0L) {
                                "${UiFormatters.formatByteSize(st.bytesRead)} / ${UiFormatters.formatByteSize(st.totalBytes)} ($pct%)"
                            } else {
                                UiFormatters.formatByteSize(st.bytesRead)
                            }
                            Text(
                                text = bytesLabel,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        val bar = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(99.dp))
                        if (st.totalBytes > 0L) {
                            LinearProgressIndicator(progress = { st.progress.coerceIn(0f, 1f) }, modifier = bar)
                        } else {
                            LinearProgressIndicator(modifier = bar)
                        }
                    }
                }

                is UiUpdateState.ReadyToInstall -> {
                    ReleaseChangelogCard(info = st.info)
                    Button(
                        onClick = { bridge.installUpdate(st.apkFilePath) },
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                    ) {
                        Icon(Icons.Filled.SystemUpdate, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("安装更新 (v${st.info.latestVersionName})")
                    }
                }

                is UiUpdateState.Error -> {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = st.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(14.dp)
                        )
                    }
                    Button(
                        onClick = { bridge.checkForUpdate(githubToken = tokenInput) },
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("重新检查 GitHub Release 更新")
                    }
                }
            }
        }
    }
}

@Composable
private fun ReleaseChangelogCard(info: ReleaseUpdateInfo) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = info.releaseTitle.ifBlank { "PureStream ${info.latestTagName}" },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.primaryContainer
                ) {
                    Text(
                        text = info.latestTagName,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
            }

            if (info.publishedAt.isNotBlank()) {
                Text(
                    text = "发布时间: ${info.publishedAt.take(16).replace('T', ' ')}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

            val notes = info.releaseNotes.ifBlank { "• 性能优化与直播协议兼容性更新" }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                notes.lines().filter { it.isNotBlank() }.forEach { rawLine ->
                    val trimmed = rawLine.trim()
                    when {
                        trimmed.startsWith("### ") || trimmed.startsWith("## ") || trimmed.startsWith("# ") -> {
                            Text(
                                text = trimmed.trimStart('#', ' '),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(top = 4.dp)
                            )
                        }
                        trimmed.startsWith("- ") || trimmed.startsWith("* ") -> {
                            Text(
                                text = "• ${trimmed.drop(2)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        else -> {
                            Text(
                                text = trimmed,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}
