package io.github.kasuganobot.stream.ui.screens

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.FilterAlt
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.kasuganobot.stream.core.model.DanmakuFilters
import io.github.kasuganobot.stream.core.model.DanmakuMessage
import io.github.kasuganobot.stream.core.model.MutedNickname
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.ui.components.sheetSystemPadding
import io.github.kasuganobot.stream.ui.StreamUiBridge
import io.github.kasuganobot.stream.ui.components.ExpressiveMorphChip
import io.github.kasuganobot.stream.ui.components.copyTextToClipboard
import io.github.kasuganobot.stream.ui.snapshotMapped
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

@Composable
internal fun DanmakuFilterButton(filters: DanmakuFilters, onClick: () -> Unit) {
    val count = filters.keywords.size + filters.nicknames.size
    FilledTonalButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp)
    ) {
        Icon(Icons.Filled.FilterAlt, null)
        Text(
            text = when {
                !filters.enabled -> "弹幕屏蔽 · 已暂停"
                count == 0 -> "弹幕屏蔽"
                else -> "弹幕屏蔽 · $count 条规则"
            },
            modifier = Modifier.padding(start = 6.dp)
        )
    }
}

@Composable
internal fun DanmakuFilterSheet(
    bridge: StreamUiBridge,
    platform: Platform? = null,
    message: DanmakuMessage? = null,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val persistedFiltersFlow = remember(bridge) {
        bridge.preferences.map { it.danmakuFilters }.distinctUntilChanged()
    }
    val filters by persistedFiltersFlow.collectAsState(
        initial = remember(bridge) {
            bridge.preferences.snapshotMapped { it.danmakuFilters }
        }
    )
    var names by rememberSaveable { mutableStateOf(false) }
    var keyword by rememberSaveable(message?.id) { mutableStateOf(message?.content.orEmpty()) }
    var nickname by rememberSaveable(message?.id) { mutableStateOf(message?.userName.orEmpty()) }
    var scope by rememberSaveable(platform) { mutableStateOf(platform) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }

    fun save(next: DanmakuFilters) {
        error = null
        bridge.updatePreferences { it.copy(danmakuFilters = next) }
    }

    fun addRule() {
        val next = try {
            if (names) {
                filters.copy(nicknames = filters.nicknames + MutedNickname(nickname, scope)).normalized()
            } else {
                filters.copy(keywords = filters.keywords + keyword).normalized()
            }
        } catch (e: IllegalArgumentException) {
            error = e.message
            return
        }
        if (next == filters) {
            error = "这条规则已经添加过了"
            return
        }
        save(next)
        if (names) nickname = "" else keyword = ""
        keyboard?.hide()
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            Modifier.fillMaxWidth().sheetSystemPadding().padding(horizontal = 20.dp).padding(bottom = 14.dp)
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("弹幕屏蔽", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold)
                if (message != null) {
                    IconButton(onClick = { copyTextToClipboard(context, "弹幕", message.content) }) {
                        Icon(Icons.Filled.ContentCopy, "复制弹幕")
                    }
                }
                TextButton(onClick = onDismiss) { Text("完成") }
            }
            LazyColumn(
                modifier = Modifier.weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                item {
                    SettingsSwitchRow(
                        title = "启用屏蔽", subtitle = "同时过滤画面和聊天列表，关闭可保留规则",
                        checked = filters.enabled,
                        onCheckedChange = { save(filters.copy(enabled = it)) }
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.horizontalScroll(rememberScrollState())
                    ) {
                        ExpressiveMorphChip(!names, "关键词", { names = false; error = null },
                            trailingBadge = filters.keywords.size.toString())
                        ExpressiveMorphChip(names, "昵称", { names = true; error = null },
                            trailingBadge = filters.nicknames.size.toString())
                    }
                    Text(
                        if (names) "按完整显示名匹配，重名或脱敏后同名的用户也会被屏蔽。"
                        else "屏蔽含关键词的弹幕，忽略英文大小写。长按聊天消息可直接添加。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 10.dp)
                    )
                    if (names) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.horizontalScroll(rememberScrollState())
                        ) {
                            ExpressiveMorphChip(scope == null, "所有平台", { scope = null; error = null })
                            Platform.entries.sortedByDescending { it == platform }.forEach { item ->
                                ExpressiveMorphChip(scope == item, item.shortName, { scope = item; error = null })
                            }
                        }
                    }
                    val input = if (names) nickname else keyword
                    val kind = if (names) "昵称" else "关键词"
                    OutlinedTextField(
                        value = input,
                        onValueChange = { if (names) nickname = it else keyword = it; error = null },
                        label = { Text("屏蔽$kind") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        isError = error != null,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { addRule() }),
                        trailingIcon = {
                            IconButton(onClick = ::addRule, enabled = input.isNotBlank()) {
                                Icon(Icons.Filled.Add, "添加$kind")
                            }
                        }
                    )
                    if (error != null) Text(error.orEmpty(), color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall)
                }
                if (names) {
                    items(
                        items = filters.nicknames.asReversed(),
                        key = { "${it.platform?.id.orEmpty()}:${it.name}" }
                    ) { muted ->
                        FilterRuleRow(muted.name, muted.platform?.shortName ?: "所有平台") {
                            save(filters.copy(nicknames = filters.nicknames - muted))
                        }
                    }
                } else {
                    items(
                        items = filters.keywords.asReversed(),
                        key = { it }
                    ) { word ->
                        FilterRuleRow(word) { save(filters.copy(keywords = filters.keywords - word)) }
                    }
                }
                item {
                    HorizontalDivider(Modifier.padding(top = 6.dp), color = MaterialTheme.colorScheme.outlineVariant)
                    SettingsSwitchRow("隐藏系统弹幕", "仅对平台标记的系统消息生效", filters.hideSystem) {
                        save(filters.copy(hideSystem = it))
                    }
                    SettingsSwitchRow("隐藏醒目留言", "包括平台标记的付费留言", filters.hideSuperChat) {
                        save(filters.copy(hideSuperChat = it))
                    }
                }
            }
        }
    }
}

@Composable
private fun FilterRuleRow(text: String, platform: String? = null, remove: () -> Unit) {
    Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(
            Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(text, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (platform != null) {
                Text(platform, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            }
            IconButton(onClick = remove) { Icon(Icons.Filled.Close, "移除屏蔽规则 $text") }
        }
    }
}
