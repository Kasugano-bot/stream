package io.github.kasuganobot.stream.tv

import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.LiveTv
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kasuganobot.stream.R
import io.github.kasuganobot.stream.core.model.DirectRoomTarget
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.platform.RoomPageResult
import io.github.kasuganobot.stream.ui.StreamUiBridge
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Hold only the current result page and the cursor while the grid (including Coil) is unmounted. */
internal class TvBrowser(platform: Platform) {
    val focus = TvFocus(platform.id)
    var tab by mutableStateOf(TvTab.EXPLORE)
    var source by mutableStateOf(TvSource(platform))
        private set
    var first by mutableIntStateOf(0)
    var page by mutableStateOf<RoomPageResult?>(null)
        private set
    var failed by mutableStateOf(false)
        private set
    var forceRefresh by mutableStateOf(false)
        private set
    val editor = TextFieldState()
    var query: String
        get() = editor.text.toString()
        set(value) = editor.setTextAndPlaceCursorAtEnd(value)
    var choosingCategory by mutableStateOf(false)
    var editing by mutableStateOf(false)
    var request by mutableIntStateOf(0)
        private set
    var restoreRoom by mutableStateOf<String?>(null)
    var interacted by mutableStateOf(false)
    val searchInput get() = tab == TvTab.SEARCH && source.keyword.isEmpty()

    fun appendSearchKey(key: Char) {
        // Never truncate an existing history entry to make room for a digit.
        if (editor.text.length < TV_QUERY_LIMIT) query += key
    }

    fun eraseSearchKey() {
        val value = query
        if (value.isNotEmpty()) query = value.substring(0, Character.offsetByCodePoints(value, value.length, -1))
    }

    fun applyStartupPlatform(platform: Platform) {
        if (!interacted && request == 0 && platform != source.platform) setSource(TvSource(platform))
    }

    fun reconcileFollows(before: List<LiveRoom>, after: List<LiveRoom>) {
        val active = focus.roomKey ?: return
        if (tab != TvTab.FOLLOWS || focus.pending != null || restoreRoom != null) return
        val original = before.indexOfFirst { it.uniqueKey == active }
        if (original < 0 || after.getOrNull(original)?.uniqueKey == active) return
        restoreRoom = active
        focus.pending = if (after.isEmpty()) tab.name else "room"
    }

    fun setSource(next: TvSource, landing: String = next.platform.id, offset: Int = 0, refresh: Boolean = false) {
        choosingCategory = false
        request++
        page = null
        failed = false
        forceRefresh = refresh
        source = next
        first = offset
        restoreRoom = null
        focus.pending = landing
    }

    fun acceptPage(generation: Int, result: Result<RoomPageResult>) {
        // An earlier response can arrive before Compose cancels its effect on the next frame.
        if (generation != request) return
        failed = result.isFailure
        forceRefresh = false
        page = result.getOrElse { RoomPageResult(emptyList(), false) }
        if (focus.pending == "room" && page?.rooms.isNullOrEmpty()) focus.pending = "status"
    }

    fun select(next: TvTab) {
        if (tab == next && !choosingCategory && source.keyword.isEmpty()) return
        tab = next
        editing = false
        setSource(TvSource(source.platform), landing = when (tab) {
            TvTab.EXPLORE -> source.platform.id
            TvTab.SEARCH -> "key:1"
            else -> tab.name
        })
    }

    fun back(onExit: () -> Unit) {
        when {
            editing -> editing = false
            choosingCategory -> {
                choosingCategory = false
                focus.pending = "categories"
            }
            source.keyword.isNotEmpty() -> select(TvTab.SEARCH)
            source.category != null -> setSource(TvSource(source.platform), "categories")
            tab != TvTab.EXPLORE -> select(TvTab.EXPLORE)
            else -> onExit()
        }
    }
}

// Projectors can report a phone density on a small panel. Each Android window has
// its own constraints and LocalDensity. Base both the activity and dialogs on pixels.
internal fun tvWindowDensity(widthPx: Int, heightPx: Int, fontScale: Float): Density {
    val scale = minOf(widthPx / 760f, heightPx / 540f).coerceAtLeast(0.5f)
    return Density(scale, fontScale.coerceIn(0.95f, 1.15f))
}

@Composable
internal fun TvApp(bridge: StreamUiBridge, onExit: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize().background(Ink)) {
        val density = tvWindowDensity(constraints.maxWidth, constraints.maxHeight, LocalDensity.current.fontScale)
        val browser = remember(bridge) { TvBrowser(bridge.preferences.value.defaultPlatform) }
        CompositionLocalProvider(LocalDensity provides density, LocalTvFocus provides browser.focus) {
            TvContent(bridge, browser, onExit)
        }
    }
}

@Composable
private fun TvContent(bridge: StreamUiBridge, browser: TvBrowser, onExit: () -> Unit) {
    // Keep high-frequency playback state out of the top-level composition.
    val roomVisible by remember(bridge) {
        bridge.liveRoomState.map { it.room != null }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = remember(bridge) { bridge.liveRoomState.value.room != null })
    var channels by remember { mutableStateOf<TvChannels?>(null) }
    var session by remember { mutableIntStateOf(0) }

    // The first DataStore read may finish after the 500 ms preload window on
    // slow flash storage. Never steal focus once the viewer has used a key.
    if (!browser.interacted && browser.request == 0 && !roomVisible) LaunchedEffect(bridge) {
        bridge.preferences.map { it.defaultPlatform }.distinctUntilChanged().collect(browser::applyStartupPlatform)
    }

    fun play(list: TvChannels) {
        browser.interacted = true
        channels = list
        val room = list.current
        browser.restoreRoom = room.uniqueKey
        browser.focus.pending = "room"
        bridge.openLiveRoom(room.platform, room.roomId, initialRoom = room)
        session++
    }
    fun direct(target: DirectRoomTarget) {
        browser.interacted = true
        channels = null
        browser.restoreRoom = null
        browser.editing = false
        browser.focus.pending = if (browser.searchInput) "direct" else browser.tab.name
        bridge.openLiveRoom(target.platform, target.roomId)
        session++
    }
    LaunchedEffect(bridge) {
        bridge.externalRoomNavigationEvents.collect { direct(it) }
    }
    if (roomVisible) {
        TvPlayer(
            bridge, session, canZap = channels?.adjacent(1) != null,
            onZap = { step -> channels?.adjacent(step)?.let(::play) },
            onExit = { bridge.closeLiveRoom() }
        )
    } else {
        LaunchedEffect(Unit) { channels = null }
        TvHome(bridge, browser, ::play, ::direct, onExit)
    }
}

@Composable
private fun TvHome(
    bridge: StreamUiBridge,
    browser: TvBrowser,
    play: (TvChannels) -> Unit,
    direct: (DirectRoomTarget) -> Unit,
    onExit: () -> Unit
) {
    BackHandler { browser.back(onExit) }
    val gradient = remember {
        Brush.linearGradient(listOf(Color(0xFF11252F), Ink, Color(0xFF101829)))
    }
    BoxWithConstraints(
        Modifier.fillMaxSize().background(gradient).onPreviewKeyEvent { event ->
            val key = event.nativeKeyEvent
            if (key.action == KeyEvent.ACTION_DOWN) {
                browser.interacted = true
                if (browser.page == null && browser.focus.pending == "room" &&
                    key.keyCode in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT
                ) browser.focus.pending = null
            }
            if (key.keyCode == KeyEvent.KEYCODE_BUTTON_B || key.keyCode == KeyEvent.KEYCODE_ESCAPE) {
                if (key.action == KeyEvent.ACTION_UP && !key.isCanceled) browser.back(onExit)
                return@onPreviewKeyEvent true
            }
            if (browser.editing || browser.tab == TvTab.SETTINGS) return@onPreviewKeyEvent false
            val digit = tvDigit(key.keyCode)
            when {
                digit != null -> {
                    if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) {
                        if (!browser.searchInput) {
                            browser.select(TvTab.SEARCH)
                            browser.query = ""
                        }
                        browser.appendSearchKey(digit.digitToChar())
                        browser.focus.pending = "direct"
                    }
                    true
                }
                key.keyCode == KeyEvent.KEYCODE_SEARCH -> {
                    if (key.action == KeyEvent.ACTION_DOWN) browser.select(TvTab.SEARCH)
                    true
                }
                else -> false
            }
        }
    ) {
        val wide = maxWidth >= 880.dp
        val horizontal = maxWidth * 0.05f
        val vertical = maxHeight * 0.05f
        Column(
            Modifier.fillMaxSize().padding(horizontal = horizontal, vertical = vertical),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (!browser.choosingCategory) TvHeader(browser, wide)
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when {
                    browser.choosingCategory -> TvCategories(bridge, browser)
                    browser.tab == TvTab.SETTINGS -> TvSettings(bridge)
                    browser.searchInput -> TvSearch(bridge, browser, direct)
                    else -> key(browser.tab) { TvRooms(bridge, browser, if (wide) 4 else 3, play) }
                }
            }
        }
    }
}

@Composable
private fun TvHeader(browser: TvBrowser, wide: Boolean) {
    val icons = listOf(
        Icons.Outlined.LiveTv, Icons.Outlined.FavoriteBorder, Icons.Outlined.History,
        Icons.Outlined.Search, Icons.Outlined.Settings
    )
    Row(Modifier.fillMaxWidth().height(42.dp), verticalAlignment = Alignment.CenterVertically) {
        Image(painterResource(R.drawable.ic_launcher_foreground), null, Modifier.size(54.dp))
        TvLabel("流光直播", 21, bold = true)
        if (wide) {
            Spacer(Modifier.width(7.dp))
            TvLabel("TV", 12, color = Mint, bold = true)
        }
        Spacer(Modifier.weight(1f))
        Row(horizontalArrangement = Arrangement.spacedBy(if (wide) 9.dp else 4.dp)) {
            TvTab.entries.forEachIndexed { i, tab ->
                TvButton(
                    tab.name, tab.title, Modifier.tvRowEdges(i == 0, i == TvTab.entries.lastIndex),
                    icon = icons[i], chosen = tab == browser.tab, plain = true
                ) {
                    browser.select(tab)
                }
            }
        }
    }
}
