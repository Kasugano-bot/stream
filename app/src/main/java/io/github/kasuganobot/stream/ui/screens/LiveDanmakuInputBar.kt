package io.github.kasuganobot.stream.ui.screens

import android.app.Activity
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.kasuganobot.stream.core.model.DanmakuSendCapability
import io.github.kasuganobot.stream.core.model.DanmakuSendResult
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.PlatformAuthHealth
import io.github.kasuganobot.stream.core.model.PlatformAuthStatus
import io.github.kasuganobot.stream.ui.StreamUiBridge
import io.github.kasuganobot.stream.ui.webview.DouyinIsolatedChatActivity
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Isolated leaf composable owning all danmaku draft text, cooldown timer, sending state,
 * and per-platform auth subscription so typing never recomposes [LiveRoomScreen] or video.
 */
@Composable
internal fun BoundDanmakuInputBar(
    room: LiveRoom,
    bridge: StreamUiBridge,
    onRequestRelogin: () -> Unit,
    autoFocus: Boolean = false,
    onSentSuccess: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val platform = room.platform
    if (!platform.supportsAccountLogin) return

    val capability = remember(bridge, platform) { bridge.danmakuSendCapability(platform) }
    val authHealthFlow = remember(bridge, platform) {
        bridge.platformAuthHealth
            .map { it[platform] }
            .distinctUntilChanged()
    }
    val cookieFlow = remember(bridge, platform) {
        bridge.platformCookies
            .map { it[platform].orEmpty() }
            .distinctUntilChanged()
    }
    val authHealth by authHealthFlow.collectAsState(initial = bridge.platformAuthHealth.value[platform])
    val savedCookie by cookieFlow.collectAsState(initial = bridge.platformCookies.value[platform].orEmpty())

    Column(modifier = modifier.fillMaxWidth()) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
        when (capability) {
            is DanmakuSendCapability.Unsupported -> {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Lock,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(15.dp)
                    )
                    Text(
                        text = capability.reason,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            is DanmakuSendCapability.Supported -> {
                val isLoggedIn = isPlatformReadyForDanmakuSend(savedCookie, authHealth)
                val isExpired = authHealth?.hasExpiredAlert == true

                if (!isLoggedIn || isExpired) {
                    LoginToSendDanmakuPrompt(
                        platformName = platform.displayName,
                        isExpired = isExpired,
                        onClick = onRequestRelogin
                    )
                } else {
                    AuthenticatedDanmakuComposer(
                        room = room,
                        bridge = bridge,
                        capability = capability,
                        savedCookie = savedCookie,
                        autoFocus = autoFocus,
                        onRequestRelogin = onRequestRelogin,
                        onSentSuccess = onSentSuccess
                    )
                }
            }
        }
    }
}

internal fun isPlatformReadyForDanmakuSend(
    savedCookie: String,
    authHealth: PlatformAuthHealth?
): Boolean {
    if (savedCookie.isBlank()) return false
    val status = authHealth?.status ?: PlatformAuthStatus.UNVERIFIED
    return status != PlatformAuthStatus.NOT_LOGGED_IN &&
        status != PlatformAuthStatus.INVALID_FORMAT &&
        status != PlatformAuthStatus.EXPIRED
}

@Composable
private fun LoginToSendDanmakuPrompt(
    platformName: String,
    isExpired: Boolean,
    onClick: () -> Unit
) {
    val bgColor = if (isExpired) {
        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f)
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val contentColor = if (isExpired) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = bgColor,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(22.dp))
                .clickable(onClick = onClick)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Edit,
                        contentDescription = null,
                        tint = contentColor,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = if (isExpired) {
                            "$platformName 登录已过期，重新登录后可发弹幕"
                        } else {
                            "登录 $platformName 账号后即可发送弹幕"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = contentColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    text = if (isExpired) "去重登" else "去登录",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = if (isExpired) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}

@Composable
private fun AuthenticatedDanmakuComposer(
    room: LiveRoom,
    bridge: StreamUiBridge,
    capability: DanmakuSendCapability.Supported,
    savedCookie: String,
    autoFocus: Boolean,
    onRequestRelogin: () -> Unit,
    onSentSuccess: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusRequester = remember { FocusRequester() }

    var draft by rememberSaveable(room.platform.id, room.roomId) { mutableStateOf("") }
    var isSending by remember(room.platform.id, room.roomId) { mutableStateOf(false) }
    var cooldownSec by remember(room.platform.id, room.roomId) { mutableIntStateOf(0) }
    var errorNotice by remember(room.platform.id, room.roomId) { mutableStateOf<String?>(null) }
    var needsManualVerification by remember(room.platform.id, room.roomId) { mutableStateOf(false) }

    LaunchedEffect(cooldownSec) {
        if (cooldownSec > 0) {
            delay(1_000L)
            cooldownSec = (cooldownSec - 1).coerceAtLeast(0)
        }
    }

    LaunchedEffect(autoFocus) {
        if (autoFocus) {
            delay(120L)
            runCatching { focusRequester.requestFocus() }
            keyboardController?.show()
        }
    }

    val douyinIsolatedLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { activityResult ->
        isSending = false
        val data = activityResult.data
        val status = data?.getStringExtra(DouyinIsolatedChatActivity.EXTRA_RESULT_STATUS).orEmpty()
        val msg = data?.getStringExtra(DouyinIsolatedChatActivity.EXTRA_RESULT_MESSAGE).orEmpty()
        val sentText = data?.getStringExtra(DouyinIsolatedChatActivity.EXTRA_DANMAKU_TEXT).orEmpty()
            .ifBlank { draft.trim() }
        val updatedCookie = data?.getStringExtra(DouyinIsolatedChatActivity.EXTRA_UPDATED_COOKIE)

        when (status) {
            DouyinIsolatedChatActivity.STATUS_SENT -> {
                draft = ""
                errorNotice = null
                needsManualVerification = false
                cooldownSec = ((capability.cooldownMs + 999L) / 1_000L).toInt().coerceAtLeast(1)
                bridge.notifyExternalDanmakuSent(sentText, updatedCookie)
                Toast.makeText(context, "验证通过，弹幕已发出", Toast.LENGTH_SHORT).show()
                onSentSuccess()
            }
            DouyinIsolatedChatActivity.STATUS_AUTH_EXPIRED -> {
                val reason = msg.ifBlank { "抖音登录态已失效，请重新登录" }
                errorNotice = reason
                needsManualVerification = false
                bridge.notifyExternalDanmakuAuthExpired(reason)
                onRequestRelogin()
            }
            DouyinIsolatedChatActivity.STATUS_REJECTED -> {
                errorNotice = msg.ifBlank { "抖音弹幕发送未通过，请稍后重试" }
                needsManualVerification = false
            }
            else -> {
                // Cancelled by user: keep draft intact
            }
        }
    }

    fun launchManualDouyinVerification() {
        val text = draft.trim()
        if (text.isEmpty() || isSending) return
        isSending = true
        needsManualVerification = false
        keyboardController?.hide()
        val targetWebRid = room.roomId.ifBlank { room.realRoomId }
        douyinIsolatedLauncher.launch(
            DouyinIsolatedChatActivity.createIntent(
                context = context,
                webRid = targetWebRid,
                roomTitle = room.streamerName.ifBlank { room.title },
                cookie = savedCookie,
                danmakuText = text
            )
        )
    }

    fun submitDanmaku() {
        val text = draft.trim()
        if (text.isEmpty() || isSending || cooldownSec > 0) return
        if (text.length > capability.maxLength) {
            errorNotice = "弹幕最多 ${capability.maxLength} 个字符"
            return
        }
        errorNotice = null
        needsManualVerification = false
        isSending = true
        scope.launch {
            try {
                when (val result = bridge.sendLiveDanmaku(text)) {
                    is DanmakuSendResult.Success -> {
                        draft = ""
                        errorNotice = null
                        needsManualVerification = false
                        cooldownSec = ((capability.cooldownMs + 999L) / 1_000L).toInt().coerceAtLeast(1)
                        onSentSuccess()
                    }
                    is DanmakuSendResult.AuthRequired -> {
                        errorNotice = result.message
                        onRequestRelogin()
                    }
                    is DanmakuSendResult.AuthExpired -> {
                        errorNotice = result.message
                        onRequestRelogin()
                    }
                    is DanmakuSendResult.RateLimited -> {
                        errorNotice = result.message
                        cooldownSec = ((result.retryAfterMs + 999L) / 1_000L).toInt().coerceAtLeast(2)
                    }
                    is DanmakuSendResult.Rejected -> {
                        errorNotice = result.message
                        needsManualVerification = result.requiresManualVerification && capability.requiresIsolatedWebView
                    }
                    is DanmakuSendResult.Unsupported -> {
                        errorNotice = result.message
                    }
                    is DanmakuSendResult.NetworkError -> {
                        errorNotice = result.message
                    }
                }
            } finally {
                isSending = false
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (!errorNotice.isNullOrBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = errorNotice!!,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (needsManualVerification && draft.trim().isNotEmpty()) {
                    Text(
                        text = "去验证",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(enabled = !isSending, onClick = ::launchManualDouyinVerification)
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
        }

        val canSubmit = draft.trim().isNotEmpty() && !isSending && cooldownSec == 0
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(22.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                border = BorderStroke(
                    1.dp,
                    if (errorNotice != null) {
                        MaterialTheme.colorScheme.error.copy(alpha = 0.6f)
                    } else {
                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                    }
                ),
                modifier = Modifier.weight(1f)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(modifier = Modifier.weight(1f)) {
                        if (draft.isEmpty()) {
                            Text(
                                text = "发条弹幕互动吧...",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        BasicTextField(
                            value = draft,
                            onValueChange = { incoming ->
                                val cleaned = incoming.replace('\n', ' ').replace('\r', ' ')
                                draft = if (cleaned.length > capability.maxLength) {
                                    cleaned.take(capability.maxLength)
                                } else {
                                    cleaned
                                }
                                if (errorNotice != null) {
                                    errorNotice = null
                                    needsManualVerification = false
                                }
                            },
                            singleLine = true,
                            enabled = !isSending,
                            textStyle = MaterialTheme.typography.bodyMedium.copy(
                                color = MaterialTheme.colorScheme.onSurface
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                            keyboardActions = KeyboardActions(onSend = { submitDanmaku() }),
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(focusRequester)
                                .onFocusChanged { focusState ->
                                    if (focusState.isFocused && capability.requiresIsolatedWebView) {
                                        bridge.prewarmDanmakuSender()
                                    }
                                }
                        )
                    }

                    if (draft.length >= capability.maxLength - 10) {
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "${draft.length}/${capability.maxLength}",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (draft.length >= capability.maxLength) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                }
            }

            Surface(
                shape = CircleShape,
                color = if (canSubmit) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHighest
                },
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .clickable(enabled = canSubmit, onClick = ::submitDanmaku)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    when {
                        isSending -> {
                            CircularProgressIndicator(
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        cooldownSec > 0 -> {
                            Text(
                                text = "${cooldownSec}s",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        else -> {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.Send,
                                contentDescription = "发送弹幕",
                                tint = if (canSubmit) {
                                    MaterialTheme.colorScheme.onPrimary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                                },
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Fullscreen danmaku composer hosted inside a lightweight [ModalBottomSheet] so the underlying
 * video SurfaceView never resizes, flickers, or recomposes while typing in landscape fullscreen.
 */
@Composable
internal fun FullscreenDanmakuInputSheet(
    room: LiveRoom,
    bridge: StreamUiBridge,
    onRequestRelogin: () -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        dragHandle = null
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(top = 6.dp, bottom = 6.dp)
        ) {
            BoundDanmakuInputBar(
                room = room,
                bridge = bridge,
                onRequestRelogin = onRequestRelogin,
                autoFocus = true,
                onSentSuccess = onDismiss
            )
        }
    }
}
