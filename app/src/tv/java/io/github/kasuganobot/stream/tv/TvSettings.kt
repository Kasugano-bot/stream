package io.github.kasuganobot.stream.tv

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.github.kasuganobot.stream.BuildConfig
import io.github.kasuganobot.stream.core.media.TV_FULL_HD_RANK
import io.github.kasuganobot.stream.core.model.BackupPreview
import io.github.kasuganobot.stream.core.model.DecodeMode
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.platform.QrPollStatus
import io.github.kasuganobot.stream.ui.StreamUiBridge
import io.github.kasuganobot.stream.ui.screens.QrCodeGenerator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

// Keep the four existing stored values stable across upgrades from tv.1.
internal val tvQualityLabels = listOf("最高画质", "高清晰度", "均衡", "流畅", "性能 · 1080p")

internal fun nextTvQualityRank(rank: Int): Int = if (rank in tvQualityLabels.indices) {
    (rank + 1) % tvQualityLabels.size
} else 2

private fun backupPicker(packages: PackageManager): Intent? {
    for (action in listOf(Intent.ACTION_OPEN_DOCUMENT, Intent.ACTION_GET_CONTENT)) {
        val request = Intent(action).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        // On Android TV the platform can resolve both actions to a stub that just
        // displays "You don't have an app that can do this". Keep vendor pickers.
        val candidates = packages.queryIntentActivities(request, PackageManager.MATCH_DEFAULT_ONLY)
            .mapNotNull { it.activityInfo }.filter { it.exported }
            .map { ComponentName(it.packageName, it.name) }.distinct()
        val stubs = candidates.filter { it.packageName.endsWith(".tv.frameworkpackagestubs") }
        if (candidates.size == stubs.size) continue
        if (action == Intent.ACTION_OPEN_DOCUMENT && Build.VERSION.SDK_INT >= 26) {
            // AOSP 8's empty Recents view can trap D-pad focus. This is just a
            // starting location hint, never a storage permission or a file path.
            val downloads = DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents", "primary:${Environment.DIRECTORY_DOWNLOADS}"
            )
            request.putExtra(DocumentsContract.EXTRA_INITIAL_URI, downloads)
        }
        if (stubs.isEmpty()) return request
        val pickers = candidates - stubs.toSet()
        if (pickers.size == 1 || Build.VERSION.SDK_INT < 24) return request.setComponent(pickers.first())
        return Intent.createChooser(request, "选择备份文件")
            .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, stubs.toTypedArray())
    }
    return null
}

@Composable
private fun Setting(id: String, title: String, value: String, onClick: () -> Unit) {
    TvTarget(id, onClick, Modifier.fillMaxWidth().height(40.dp)) { focused ->
        Row(
            Modifier.fillMaxSize().background(if (focused) Mint else Panel, TvShape).padding(horizontal = 13.dp),
            horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically
        ) {
            TvLabel(title, 16, color = if (focused) Ink else White, bold = focused)
            Spacer(Modifier.weight(1f))
            TvLabel(value, 15, color = if (focused) Ink else Mint)
            TvIcon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(17.dp), if (focused) Ink else Muted)
        }
    }
}

@Composable
internal fun TvModal(initial: String, onDismiss: () -> Unit, content: @Composable () -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        BoxWithConstraints(
            Modifier.fillMaxSize().background(Ink.copy(alpha = 0.86f)), contentAlignment = Alignment.Center
        ) {
            val density = tvWindowDensity(constraints.maxWidth, constraints.maxHeight, LocalDensity.current.fontScale)
            CompositionLocalProvider(
                LocalDensity provides density,
                LocalTvFocus provides remember(initial) { TvFocus(initial) }
            ) {
                content()
            }
        }
    }
}

@Composable
internal fun TvSettings(bridge: StreamUiBridge) {
    val context = LocalContext.current
    val prefs by bridge.preferences.collectAsStateWithLifecycle()
    val health by bridge.platformAuthHealth.collectAsStateWithLifecycle()
    val cookies by bridge.platformCookies.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var login by remember { mutableStateOf<Platform?>(null) }
    var logout by remember { mutableStateOf<Platform?>(null) }
    var preview by remember { mutableStateOf<BackupPreview?>(null) }
    var working by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = result.data?.data?.takeIf { result.resultCode == Activity.RESULT_OK && it.scheme == "content" }
        if (uri != null) scope.launch {
            working = true
            try {
                bridge.previewBackup(uri).fold(
                    onSuccess = { preview = it },
                    onFailure = { message = "无法读取备份，请确认选择的是流光直播导出的 JSON 文件。" }
                )
            } finally {
                working = false
            }
        } else if (result.resultCode == Activity.RESULT_OK) {
            message = "文件选择器没有返回可读取的备份，请尝试其他文件管理器。"
        }
    }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            Column(Modifier.weight(1.1f), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                TvLabel("播放偏好", 20, bold = true)
                Setting("quality", "默认画质", tvQualityLabels.getOrElse(prefs.preferredQualityRank) { tvQualityLabels[2] }) {
                    bridge.updatePreferences { it.copy(preferredQualityRank = nextTvQualityRank(it.preferredQualityRank)) }
                }
                Setting("decode", "视频解码", if (prefs.decodeMode == DecodeMode.HARDWARE_DEFAULT) "硬解优先" else "软件兼容") {
                    bridge.setDecodeMode(if (prefs.decodeMode == DecodeMode.HARDWARE_DEFAULT) {
                        DecodeMode.SOFTWARE_ONLY
                    } else DecodeMode.HARDWARE_DEFAULT)
                }
                if (LocalView.current.isHardwareAccelerated) {
                    Setting("output", "画面输出", if (prefs.tvTextureOutput) "兼容显示" else "系统优先") {
                        bridge.updatePreferences { it.copy(tvTextureOutput = !it.tvTextureOutput) }
                    }
                } else {
                    TvLabel("窗口未启用硬件加速，仅使用系统输出", 14, color = Muted, lines = 2)
                }
                Setting("danmaku", "弹幕", if (prefs.danmakuConfig.enabled) "已开启" else "已关闭") {
                    bridge.updateDanmakuConfig { it.copy(enabled = !it.enabled) }
                }
                Setting("startup", "启动平台", prefs.defaultPlatform.shortName) {
                    bridge.updatePreferences {
                        it.copy(defaultPlatform = Platform.entries[(it.defaultPlatform.ordinal + 1) % Platform.entries.size])
                    }
                }
                Setting("backup", "导入手机备份", if (working) "处理中…" else "选择文件") {
                    if (!working) {
                        message = ""
                        try {
                            val picker = backupPicker(context.packageManager)
                            if (picker != null) importer.launch(picker)
                            else message = "未找到文件选择器。也可在直播间按确定键，选择「关注」。"
                        } catch (_: ActivityNotFoundException) {
                            message = "这台设备没有可用的系统文件选择器。"
                        } catch (_: SecurityException) {
                            message = "系统未允许打开文件选择器。"
                        }
                    }
                }
                val tip = if (prefs.preferredQualityRank == TV_FULL_HD_RANK) {
                    "优先 1080p，没有时选较低画质。播放卡顿可改用均衡。"
                } else if (LocalView.current.isHardwareAccelerated) {
                    "卡顿时可选流畅画质。只有声音没有画面时，尝试兼容显示。"
                } else "卡顿时可选流畅画质。硬解花屏时，尝试软件兼容。"
                TvLabel(tip, 14, color = Muted, lines = 2)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                TvLabel("平台帐号", 20, bold = true)
                Platform.loginSupportedEntries.forEach { platform ->
                    val configured = !cookies[platform].isNullOrBlank()
                    val expired = health[platform]?.hasExpiredAlert == true
                    val status = when {
                        configured && expired -> "已失效"
                        configured -> "退出登录"
                        else -> "扫码登录"
                    }
                    Setting("auth:${platform.id}", platform.displayName, status) {
                        if (configured) logout = platform else login = platform
                    }
                }
                TvLabel("用手机上的平台应用扫码。Twitch 和 Kick 支持游客观看。", 14, color = Muted, lines = 2)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            TvLabel(message, 14, Modifier.weight(1f), Mint, lines = 2)
            TvLabel("流光直播 TV   ${BuildConfig.VERSION_NAME}", 13, color = Muted)
        }
    }

    login?.let { platform ->
        TvModal("close", { login = null }) {
            TvQrLogin(bridge, platform) { login = null }
        }
    }
    logout?.let { platform ->
        val expired = health[platform]?.hasExpiredAlert == true
        TvModal("cancel", { logout = null }) {
            TvConfirmation(
                if (expired) "${platform.displayName}登录已失效" else "退出${platform.displayName}？",
                "仅移除本设备的登录信息，关注列表和历史会保留。退出后可重新扫码。",
                "退出登录", { logout = null }
            ) {
                logout = null
                scope.launch {
                    message = try {
                        bridge.clearPlatformCookie(platform)
                        "已退出${platform.displayName}。"
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        "退出失败，请稍后重试。"
                    }
                }
            }
        }
    }
    preview?.let { backup ->
        TvModal("cancel", { preview = null }) {
            val counts = "关注 ${backup.followedCount ?: 0} 个，历史 ${backup.historyCount ?: 0} 条，分组 ${backup.groupCount ?: 0} 个。"
            TvConfirmation("合并手机备份？", counts + "保留电视上的现有数据和播放设置。登录信息不会导入。", "合并", { preview = null }) {
                preview = null
                scope.launch {
                    working = true
                    try {
                        message = bridge.restoreBackup(backup, merge = true).fold(
                            onSuccess = { "备份已合并，可前往关注或历史查看。" },
                            onFailure = { "合并失败，请检查备份后重试。" }
                        )
                    } finally {
                        working = false
                    }
                }
            }
        }
    }
}

@Composable
private fun TvQrLogin(bridge: StreamUiBridge, platform: Platform, onClose: () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val focus = LocalTvFocus.current
    var nonce by remember { mutableIntStateOf(0) }
    var image by remember { mutableStateOf<ImageBitmap?>(null) }
    var status by remember { mutableStateOf("") }
    var success by remember { mutableStateOf(false) }
    LaunchedEffect(platform, nonce, lifecycle) {
        // No poller survives closing the dialog, switching platforms or leaving the foreground.
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (success) return@repeatOnLifecycle
            image = null
            status = "正在获取二维码…"
            try {
                val finished = withTimeoutOrNull(150_000L) {
                    val session = bridge.createQrLoginSession(platform).getOrThrow()
                    image = withContext(Dispatchers.Default) {
                        QrCodeGenerator.resolveQrImageBitmap(session.qrContentUrl, sizePx = 480)
                    }
                    status = "请用${platform.displayName.removeSuffix("直播")} App 扫码"
                    while (isActive) {
                        delay(2_000L)
                        val result = bridge.pollQrLoginSession(platform, session)
                        ensureActive()
                        when (result.getOrNull()) {
                            QrPollStatus.WaitingScan -> Unit
                            QrPollStatus.ScannedWaitingConfirm -> status = "已扫码，请在手机上确认登录"
                            is QrPollStatus.Success -> {
                                success = true
                                // Refresh may own focus when it disappears. Keep OK actionable.
                                focus.pending = "close"
                                status = "已登录${platform.displayName}"
                                break
                            }
                            is QrPollStatus.Expired -> {
                                status = "二维码已过期，请刷新"
                                break
                            }
                            is QrPollStatus.Error -> {
                                status = "登录失败，请刷新后重试"
                                break
                            }
                            null -> Unit
                        }
                    }
                    true
                }
                if (finished == null) status = "二维码已过期，请刷新"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                status = "暂时无法获取二维码，请稍后重试"
            } finally {
                image = null
            }
        }
    }
    Column(
        Modifier.width(480.dp).background(Panel, TvShape).padding(22.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(15.dp)
    ) {
        TvLabel("${platform.displayName}  ·  扫码登录", 21, bold = true)
        image?.let {
            Image(it, "登录二维码", Modifier.size(224.dp).background(Color.White, TvShape).padding(10.dp))
        }
        TvLabel(status, 17, color = if (success) Mint else White, lines = 2)
        Row(horizontalArrangement = Arrangement.spacedBy(15.dp)) {
            TvButton("close", if (success) "完成" else "返回", chosen = true, onClick = onClose)
            if (!success) TvButton("renew", "刷新二维码", onClick = { nonce++ })
        }
    }
}
