package io.github.kasuganobot.stream.tv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.delete
import androidx.compose.foundation.text.input.forEachChangeReversed
import androidx.compose.foundation.text.input.maxLength
import androidx.compose.foundation.text.input.then
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Backspace
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Search
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kasuganobot.stream.core.model.DirectRoomTarget
import io.github.kasuganobot.stream.ui.StreamUiBridge

private const val TV_QUERY_LIMIT = 128

// Compose 1.12 rejects a whole oversized IME edit. Keep the start of pasted room links and
// preserve any existing text after the selection, including when the edit contains emoji.
internal val tvSearchInput = InputTransformation {
    if (length <= TV_QUERY_LIMIT) return@InputTransformation
    fun trimRange(start: Int, end: Int) {
        if (length <= TV_QUERY_LIMIT || end <= start) return
        var cut = (end - (length - TV_QUERY_LIMIT)).coerceAtLeast(start)
        val text = asCharSequence()
        if (cut > start && text[cut - 1].isHighSurrogate() && text[cut].isLowSurrogate()) cut--
        delete(cut, end)
    }
    changes.forEachChangeReversed { range, _ -> trimRange(range.min, range.max) }
    // A programmatic history entry may already be longer than the editor's limit.
    trimRange(0, length)
}.then(InputTransformation.maxLength(TV_QUERY_LIMIT))

@Composable
internal fun TvSearch(bridge: StreamUiBridge, browser: TvBrowser, direct: (DirectRoomTarget) -> Unit) {
    val platform = browser.source.platform
    val history by bridge.searchHistory.collectAsStateWithLifecycle()
    var feedback by remember(browser.query) { mutableStateOf("") }
    var upper by remember { mutableStateOf(false) }
    fun search() {
        val term = browser.query.trim()
        if (term.isBlank()) {
            feedback = "请先输入主播名或关键词"
            return
        }
        bridge.addSearchQuery(term)
        browser.setSource(TvSource(platform, keyword = term), "room")
    }
    fun closeEditor() {
        browser.editing = false
        browser.focus.pending = "input"
    }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(15.dp)) {
        TvPlatforms(browser)
        Row(
            Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (browser.editing) {
                val requester = remember { FocusRequester() }
                val keyboard = LocalSoftwareKeyboardController.current
                BackHandler { closeEditor() }
                LaunchedEffect(Unit) {
                    requester.requestFocus()
                    keyboard?.show()
                }
                BasicTextField(
                    state = browser.editor, inputTransformation = tvSearchInput,
                    modifier = Modifier.weight(1f).focusRequester(requester)
                        .background(Panel, TvShape).border(2.dp, Mint, TvShape)
                        .padding(horizontal = 14.dp, vertical = 9.dp),
                    lineLimits = TextFieldLineLimits.SingleLine, textStyle = TextStyle(fontSize = 18.sp, color = White),
                    cursorBrush = SolidColor(Mint),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    onKeyboardAction = { closeEditor() }
                )
                TvButton("done", "完成", onClick = ::closeEditor)
            } else {
                TvTarget("input", { browser.editing = true }, Modifier.weight(1f).height(44.dp)) { focused ->
                    Row(
                        Modifier.fillMaxSize().background(Panel, TvShape)
                            .border(if (focused) 2.dp else 1.dp, if (focused) Mint else Muted.copy(alpha = 0.4f), TvShape)
                            .padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        TvIcon(Icons.Outlined.Keyboard, null, tint = Mint)
                        TvLabel(
                            browser.query.ifBlank { "主播名、房间号或直播链接" }, 16,
                            Modifier.weight(1f), if (browser.query.isEmpty()) Muted else White
                        )
                        TvLabel("系统输入法", 13, color = if (focused) Mint else Muted)
                    }
                }
            }
            TvButton("search", "搜主播", icon = Icons.Outlined.Search) {
                browser.editing = false
                search()
            }
            TvButton("direct", "进房间", icon = Icons.Outlined.PlayArrow, chosen = true) {
                browser.editing = false
                val target = tvDirectTarget(browser.query, platform)
                if (target == null) feedback = "请输入有效的房间号、频道名或直播链接" else direct(target)
            }
        }
        if (browser.editing) {
            TvLabel("输入后选「完成」或按返回，再选「搜主播」或「进房间」。", 15, color = Muted)
            return@Column
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(28.dp)) {
            Column(Modifier.weight(2.3f), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                val keys = "1234567890qwertyuiopasdfghjkl-zxcvbnm_. "
                keys.chunked(10).forEach { row ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        row.forEachIndexed { index, char ->
                            val label = when {
                                char == ' ' -> "空"
                                upper -> char.uppercase()
                                else -> char.toString()
                            }
                            TvButton(
                                "key:$char", label,
                                Modifier.weight(1f).tvRowEdges(index == 0, index == row.lastIndex && history.isEmpty()),
                                compact = true
                            ) {
                                if (browser.query.length < TV_QUERY_LIMIT) browser.query += if (char == ' ') " " else label
                            }
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    TvButton("case", if (upper) "小写 abc" else "大写 ABC", Modifier.weight(1f), compact = true) { upper = !upper }
                    TvButton("clear", "清空", Modifier.weight(1f), compact = true) { browser.query = "" }
                    TvButton("erase", "删除", Modifier.weight(1f), Icons.AutoMirrored.Outlined.Backspace, compact = true) {
                        browser.query = browser.query.dropLast(1)
                    }
                }
                Spacer(Modifier.height(4.dp))
                TvLabel(
                    feedback.ifEmpty { "当前平台为${platform.displayName}。也可直接按遥控器数字键。" },
                    14, color = if (feedback.isEmpty()) Muted else Mint, lines = 2
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TvLabel("最近搜索", 16, bold = true)
                if (history.isEmpty()) TvLabel("还没有搜索记录", 14, color = Muted)
                history.take(4).forEachIndexed { i, term ->
                    TvButton("recent:$i", term, Modifier.fillMaxWidth(), compact = true) {
                        browser.query = term
                        search()
                    }
                }
                if (history.isNotEmpty()) TvButton("forget", "清除搜索记录", plain = true, compact = true) {
                    bridge.clearSearchHistory()
                    browser.focus.pending = "key:1"
                }
            }
        }
    }
}
