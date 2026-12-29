package io.github.kasuganobot.stream.tv

import android.view.KeyEvent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.text.TextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal val Mint = Color(0xFF65F5D2)
internal val Ink = Color(0xFF0B1018)
internal val Panel = Color(0xFF192332)
internal val Muted = Color(0xFFB5C1D4)
internal val White = Color(0xFFF6F8FC)
internal val AccentPanel = Color(0xFF17443F)
internal val TvShape = RoundedCornerShape(11.dp)

/** Let Android handle spatial navigation. Request focus only at screen or page transitions. */
internal class TvFocus(initial: String) {
    var pending by mutableStateOf<String?>(initial)
    // Read only when a followed-room list is replaced. Moving around the grid must
    // not recompose the entire page.
    var activeId: String? = null
    var roomKey: String? = null
}
internal val LocalTvFocus = staticCompositionLocalOf<TvFocus> { error("TV focus owner missing") }

// Spatial focus search can jump diagonally from the end of a row to a different
// row. Require an explicit vertical direction when leaving a horizontal strip.
internal fun Modifier.tvRowEdges(first: Boolean, last: Boolean) = focusProperties {
    if (first) left = FocusRequester.Cancel
    if (last) right = FocusRequester.Cancel
}

@Composable
internal fun TvTarget(
    id: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    roomKey: String? = null,
    content: @Composable BoxScope.(Boolean) -> Unit
) {
    val focus = LocalTvFocus.current
    val requester = remember { FocusRequester() }
    var active by remember { mutableStateOf(false) }
    if (focus.pending == id) {
        val input = LocalInputModeManager.current
        val windowFocused = LocalWindowInfo.current.isWindowFocused
        LaunchedEffect(id, windowFocused) {
            if (!windowFocused) return@LaunchedEffect
            // Generic projectors can start in touch mode even when the only input is a remote.
            input.requestInputMode(InputMode.Keyboard)
            if (focus.pending == id && requester.requestFocus()) focus.pending = null
        }
    }
    Box(
        modifier.focusRequester(requester)
            .onFocusChanged {
                active = it.isFocused
                if (it.isFocused) {
                    focus.activeId = id
                    focus.roomKey = roomKey
                }
            }
            .onPreviewKeyEvent {
                val key = it.nativeKeyEvent
                if (key.keyCode == KeyEvent.KEYCODE_BUTTON_A) {
                    if (key.action == KeyEvent.ACTION_UP && !key.isCanceled) onClick()
                    true
                } else false
            }
            .clickable(interactionSource = null, indication = null, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center
    ) { content(active) }
}

@Composable
internal fun TvIcon(
    icon: ImageVector,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    tint: Color
) {
    Image(icon, contentDescription, modifier.size(24.dp), colorFilter = ColorFilter.tint(tint))
}

@Composable
internal fun TvLabel(
    text: String,
    size: Int,
    modifier: Modifier = Modifier,
    color: Color = White,
    bold: Boolean = false,
    lines: Int = 1
) {
    BasicText(
        text, modifier, style = TextStyle(
            fontSize = size.sp, lineHeight = (size + 5).sp, color = color,
            fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal
        ),
        maxLines = lines, overflow = TextOverflow.Ellipsis
    )
}

@Composable
internal fun TvButton(
    id: String,
    text: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    chosen: Boolean = false,
    plain: Boolean = false,
    compact: Boolean = false,
    onClick: () -> Unit
) {
    TvTarget(
        id, onClick, modifier.height(if (compact) 34.dp else 40.dp)
            .semantics { selected = chosen }
    ) { focused ->
        val foreground = if (focused) Ink else if (chosen) Mint else White
        val background = when {
            focused -> Mint
            chosen -> AccentPanel
            plain -> Color.Transparent
            else -> Panel
        }
        Box(Modifier.matchParentSize().clip(TvShape).background(background))
        Row(
            modifier = Modifier.padding(horizontal = if (compact) 10.dp else 13.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)
        ) {
            if (icon != null) TvIcon(icon, if (text.isEmpty()) id else null, Modifier.size(18.dp), tint = foreground)
            if (text.isNotEmpty()) TvLabel(text, if (compact) 14 else 16, color = foreground, bold = chosen || focused)
        }
    }
}

@Composable
internal fun TvStatus(
    title: String,
    description: String = "",
    action: String = "",
    onClick: () -> Unit = {}
) {
    Column(
        Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        TvLabel(title, 23, bold = true)
        if (description.isNotEmpty()) TvLabel(description, 16, color = Muted, modifier = Modifier.widthIn(max = 580.dp), lines = 3)
        if (action.isNotEmpty()) TvButton("status", action, onClick = onClick)
    }
}

@Composable
internal fun TvConfirmation(title: String, body: String, action: String, onCancel: () -> Unit, onAccept: () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 580.dp).background(Panel, TvShape).padding(30.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            TvLabel(title, 23, bold = true)
            TvLabel(body, 17, color = Muted, lines = 5)
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                TvButton("cancel", "取消", chosen = true, onClick = onCancel)
                TvButton("accept", action, Modifier.border(1.dp, Muted, TvShape), onClick = onAccept)
            }
        }
    }
}
