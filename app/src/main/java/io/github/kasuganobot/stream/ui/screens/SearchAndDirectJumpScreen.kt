package io.github.kasuganobot.stream.ui.screens

import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.ExperimentalAnimationApi
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Login
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.RocketLaunch
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import io.github.kasuganobot.stream.core.model.DirectRoomTarget
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlatformAuthHealth
import io.github.kasuganobot.stream.core.model.RoomInputParser
import io.github.kasuganobot.stream.core.model.buildRoomIdentityIndex
import io.github.kasuganobot.stream.core.model.findMatchingRoom
import io.github.kasuganobot.stream.ui.StreamUiBridge
import io.github.kasuganobot.stream.ui.components.LiveRoomCard
import io.github.kasuganobot.stream.ui.components.PlatformBrandPill
import io.github.kasuganobot.stream.ui.components.PlatformFilterRow
import io.github.kasuganobot.stream.ui.components.RoomQuickActionsSheet
import io.github.kasuganobot.stream.ui.theme.adaptiveBrandColor
import io.github.kasuganobot.stream.ui.theme.brandColor
import io.github.kasuganobot.stream.ui.theme.onBrandContentColor
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class, ExperimentalAnimationApi::class)
@Composable
fun SearchAndDirectJumpScreen(
    bridge: StreamUiBridge,
    onBack: () -> Unit,
    onDirectJumpToRoom: (Platform, String) -> Unit,
    onEnterRoom: (LiveRoom) -> Unit,
    animatedVisibilityScope: AnimatedVisibilityScope? = null
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusRequester = remember { FocusRequester() }
    val scope = rememberCoroutineScope()

    var isExitingSearch by remember { mutableStateOf(false) }
    val isTransitionExiting = animatedVisibilityScope?.transition?.let {
        it.targetState != EnterExitState.Visible
    } == true
    val hideOverlaysForExit = isExitingSearch || isTransitionExiting

    val searchHistory by bridge.searchHistory.collectAsState()
    val followedRooms by bridge.followedRooms.collectAsState()
    val cookies by bridge.platformCookies.collectAsState()
    val authHealthMap by bridge.platformAuthHealth.collectAsState()
    val followedIndex = remember(followedRooms) {
        followedRooms.buildRoomIdentityIndex()
    }

    var query by rememberSaveable { mutableStateOf("") }
    var submittedQuery by rememberSaveable { mutableStateOf("") }
    var selectedPlatformId by rememberSaveable { mutableStateOf("") } // "" = 全部平台
    val selectedPlatform = if (selectedPlatformId.isEmpty()) null else Platform.fromId(selectedPlatformId)
    var onlyLive by rememberSaveable { mutableStateOf(false) }

    var sessionState by remember { mutableStateOf(SearchSessionState()) }
    var searchJob by remember { mutableStateOf<Job?>(null) }
    var quickActionRoom by remember { mutableStateOf<LiveRoom?>(null) }
    var activeLoginPlatform by remember { mutableStateOf<Platform?>(null) }

    val resultsByPlatform = sessionState.resultsByPlatform
    val platformSearchErrors = sessionState.platformSearchErrors
    val searchError = sessionState.searchError
    val effectiveSearching = sessionState.isEffectivelySearching(submittedQuery)

    fun dismissKeyboardAndFocus() {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
    }

    fun cancelActiveSearch() {
        searchJob?.cancel()
        searchJob = null
        sessionState = SearchSessionReducer.cancelActiveSearch(sessionState)
    }

    fun enterSearchRoom(room: LiveRoom) {
        cancelActiveSearch()
        quickActionRoom = null
        dismissKeyboardAndFocus()
        onEnterRoom(room)
    }

    fun exitSearch() {
        if (isExitingSearch) return
        isExitingSearch = true
        cancelActiveSearch()
        quickActionRoom = null
        activeLoginPlatform = null
        dismissKeyboardAndFocus()
        onBack()
    }

    BackHandler(enabled = !isExitingSearch) {
        exitSearch()
    }

    // Smart URL / Prefixed / Pure Room Number Detection
    val parsedDirectTarget: DirectRoomTarget? = remember(query) {
        RoomInputParser.parseUrlOrPrefixed(query)
    }
    val candidatePureRoomId: String? = remember(query, parsedDirectTarget) {
        val trimmed = query.trim()
        if (parsedDirectTarget == null && RoomInputParser.isCandidateRoomId(trimmed)) trimmed else null
    }

    LaunchedEffect(Unit) {
        if (!hideOverlaysForExit && query.isEmpty() && submittedQuery.isEmpty()) {
            val _ = runCatching { focusRequester.requestFocus() }
        }
    }

    fun executeKeywordSearch(rawKeyword: String, recordHistory: Boolean = true) {
        val keyword = rawKeyword.trim()
        if (keyword.isEmpty()) return
        dismissKeyboardAndFocus()

        // If user hit Enter on an unambiguous URL, cancel any active search and jump directly
        val direct = if (recordHistory) RoomInputParser.parseUrlOrPrefixed(keyword) else null
        if (direct != null && keyword.contains("://")) {
            cancelActiveSearch()
            bridge.addSearchQuery(keyword)
            onDirectJumpToRoom(direct.platform, direct.roomId)
            return
        }

        searchJob?.cancel()
        submittedQuery = keyword
        if (recordHistory) {
            bridge.addSearchQuery(keyword)
        }
        val started = SearchSessionReducer.startSearch(sessionState, keyword)
        sessionState = started.state

        var launchedJob: Job? = null
        launchedJob = scope.launch {
            try {
                val outcomes = executeAllPlatformSearch(
                    keyword = keyword,
                    onPreview = { partial ->
                        sessionState = SearchSessionReducer.completeSearch(
                            sessionState, started.requestSeq, partial, isFinal = false
                        )
                    },
                    searchPlatform = bridge::searchPlatform
                )
                sessionState = SearchSessionReducer.completeSearch(
                    state = sessionState,
                    requestSeq = started.requestSeq,
                    outcomes = outcomes
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                sessionState = SearchSessionReducer.failSearch(
                    state = sessionState,
                    requestSeq = started.requestSeq,
                    error = err
                )
            } finally {
                if (searchJob === launchedJob) {
                    searchJob = null
                }
            }
        }
        if (launchedJob.isActive) {
            searchJob = launchedJob
        }
    }

    // Keep the submitted query and filters while in a room. A quick Back can resume this same
    // composition before the outgoing animation disposes it. Restart only incomplete searches.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (!isExitingSearch && sessionState.needsRestoreQuery(submittedQuery)) {
            executeKeywordSearch(submittedQuery, recordHistory = false)
        }
    }

    val interleavedAllResults = remember(resultsByPlatform) {
        val lists = Platform.entries.map { resultsByPlatform[it].orEmpty() }
        val maxLen = lists.maxOfOrNull { it.size } ?: 0
        val seen = HashSet<String>()
        val combined = buildList {
            for (i in 0 until maxLen) {
                for (list in lists) {
                    if (i < list.size) {
                        val r = list[i]
                        if (seen.add(r.uniqueKey.lowercase(Locale.ROOT))) add(r)
                    }
                }
            }
        }
        combined.sortedBy { it.status.ordinal }
    }

    val countsByTab = remember(resultsByPlatform, interleavedAllResults, onlyLive) {
        val filterFn: (LiveRoom) -> Boolean = { !onlyLive || it.status == LiveStatus.LIVE }
        buildMap<Platform?, Int> {
            put(null, interleavedAllResults.count(filterFn))
            resultsByPlatform.forEach { (platform, rooms) ->
                put(platform, rooms.count(filterFn))
            }
        }
    }

    val displayedRooms = remember(selectedPlatform, resultsByPlatform, interleavedAllResults, onlyLive) {
        val raw = if (selectedPlatform == null) {
            interleavedAllResults
        } else {
            resultsByPlatform[selectedPlatform].orEmpty().distinctBy { it.uniqueKey.lowercase(Locale.ROOT) }
        }
        if (onlyLive) raw.filter { it.status == LiveStatus.LIVE } else raw
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.statusBars)
    ) {
        // Top Smart Search & Direct-Jump Input Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            IconButton(onClick = { exitSearch() }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
            }

            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = {
                    Text(
                        text = "搜索七平台主播 / 房间号 / 直播链接",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                singleLine = true,
                shape = RoundedCornerShape(24.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                    unfocusedBorderColor = Color.Transparent
                ),
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Filled.Search,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                },
                trailingIcon = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { query = "" }) {
                                Icon(Icons.Filled.Clear, contentDescription = "清空输入")
                            }
                        } else {
                            IconButton(
                                onClick = {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    val pasted = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim()
                                    if (!pasted.isNullOrEmpty()) {
                                        query = pasted
                                    }
                                }
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.ContentPaste,
                                    contentDescription = "粘贴剪贴板链接",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { executeKeywordSearch(query) }),
                modifier = Modifier
                    .weight(1f)
                    .focusRequester(focusRequester)
            )

            FilledTonalButton(
                onClick = { executeKeywordSearch(query) },
                enabled = query.isNotBlank(),
                shape = RoundedCornerShape(18.dp),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)
            ) {
                Text("搜索", fontWeight = FontWeight.Bold)
            }
        }

        // 1. Instant URL / Prefixed ID "直达直播间" Card
        AnimatedVisibility(visible = parsedDirectTarget != null) {
            parsedDirectTarget?.let { target ->
                val solidBrand = target.platform.brandColor()
                val onSolidBrand = solidBrand.onBrandContentColor()
                val surfaceBrand = target.platform.adaptiveBrandColor()
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = surfaceBrand.copy(alpha = 0.14f),
                    border = BorderStroke(1.4.dp, surfaceBrand.copy(alpha = 0.72f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .clickable {
                            cancelActiveSearch()
                            bridge.addSearchQuery(query.trim())
                            dismissKeyboardAndFocus()
                            onDirectJumpToRoom(target.platform, target.roomId)
                        }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Surface(
                                shape = CircleShape,
                                color = solidBrand,
                                modifier = Modifier.size(40.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Filled.RocketLaunch,
                                        contentDescription = null,
                                        tint = onSolidBrand,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                            Column {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    PlatformBrandPill(platform = target.platform, useFullName = true)
                                    Text(
                                        text = "识别到直播间链接 / 指令",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = formatDirectJumpTargetTitle(target),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        Button(
                            onClick = {
                                cancelActiveSearch()
                                bridge.addSearchQuery(query.trim())
                                dismissKeyboardAndFocus()
                                onDirectJumpToRoom(target.platform, target.roomId)
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = solidBrand,
                                contentColor = onSolidBrand
                            ),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Text("立即直达", color = onSolidBrand, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.width(4.dp))
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                contentDescription = null,
                                tint = onSolidBrand,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }
        }

        // 2. Pure Room Number / Slug Quick Action Chips across all 7 platforms
        AnimatedVisibility(visible = candidatePureRoomId != null) {
            candidatePureRoomId?.let { roomSlug ->
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "按房间号 / 频道 ID 直达「$roomSlug」：",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Platform.entries.forEach { platform ->
                                val brand = platform.adaptiveBrandColor()
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = brand.copy(alpha = 0.16f),
                                    border = BorderStroke(1.dp, brand.copy(alpha = 0.65f)),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(14.dp))
                                        .clickable {
                                            cancelActiveSearch()
                                            bridge.addSearchQuery("${platform.shortName} $roomSlug")
                                            dismissKeyboardAndFocus()
                                            onDirectJumpToRoom(platform, roomSlug)
                                        }
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(8.dp)
                                                .clip(CircleShape)
                                                .background(brand)
                                        )
                                        Text(
                                            text = "${platform.shortName} #$roomSlug",
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.Bold,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // 3. Recent Search History (shown before search submission or while typing empty)
        if (submittedQuery.isEmpty() && !effectiveSearching) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (searchHistory.isNotEmpty()) {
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
                                imageVector = Icons.Filled.History,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = "最近搜索与直达记录",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        TextButton(onClick = { bridge.clearSearchHistory() }) {
                            Icon(Icons.Filled.DeleteSweep, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("清空")
                        }
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        searchHistory.forEach { item ->
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = MaterialTheme.colorScheme.surfaceContainer,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(16.dp))
                                    .clickable {
                                        query = item
                                        val direct = RoomInputParser.parseUrlOrPrefixed(item)
                                        if (direct != null) {
                                            cancelActiveSearch()
                                            dismissKeyboardAndFocus()
                                            onDirectJumpToRoom(direct.platform, direct.roomId)
                                        } else {
                                            executeKeywordSearch(item)
                                        }
                                    }
                            ) {
                                Row(
                                    modifier = Modifier.padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Text(
                                        text = item,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                    Icon(
                                        imageVector = Icons.Filled.Clear,
                                        contentDescription = "移除该条记录",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier
                                            .size(16.dp)
                                            .clip(CircleShape)
                                            .clickable { bridge.removeSearchQuery(item) }
                                            .padding(1.dp)
                                    )
                                }
                            }
                        }
                    }
                } else {
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "支持三种快捷方式：",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "1. 粘贴直播链接或分享口令：live.bilibili.com/6、huya.com/lpl、douyu.com/9999、live.douyin.com/... (或 v.douyin.com/...)、live.kuaishou.com/u/... (或 v.kuaishou.com/...)、twitch.tv/shroud、kick.com/xqc\n" +
                                    "2. 平台前缀 + 房间号 / 频道 ID：b站 6、虎牙 lpl、斗鱼 9999、抖音 <房间号>、快手 <ID>、twitch shroud、kick xqc\n" +
                                    "3. 关键词并发搜索：同时检索 B站 · 虎牙 · 斗鱼 · 抖音 · 快手 · Twitch · Kick 全网七大平台主播",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        } else {
            // Search Results Section: Platform Tabs + "仅看直播中" Switch + Adaptive Grid
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(end = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                PlatformFilterRow(
                    selectedPlatform = selectedPlatform,
                    onSelectPlatform = { p -> selectedPlatformId = p?.id ?: "" },
                    includeAggregated = true,
                    aggregatedLabel = "全部平台",
                    countsByPlatform = if (resultsByPlatform.isEmpty()) null else countsByTab,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                    modifier = Modifier.weight(1f)
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = if (effectiveSearching) {
                        "已返回 ${resultsByPlatform.size}/${Platform.entries.size} 个平台 · 「$submittedQuery」"
                    } else {
                        "关键词「$submittedQuery」搜索结果"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "仅看直播中",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Switch(
                        checked = onlyLive,
                        onCheckedChange = { onlyLive = it }
                    )
                }
            }

            when {
                effectiveSearching && displayedRooms.isEmpty() &&
                    (selectedPlatform == null || selectedPlatform !in resultsByPlatform) -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .weight(1f),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            LoadingIndicator()
                            Text(
                                text = "正在并发检索 B站 · 虎牙 · 斗鱼 · 抖音 · 快手 · Twitch · Kick...",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.padding(horizontal = 24.dp)
                            )
                        }
                    }
                }

                displayedRooms.isEmpty() -> {
                    val activePlatformError = selectedPlatform?.let { platformSearchErrors[it] } ?: searchError
                    val loginPromptPlatform = resolveSearchLoginPromptPlatform(
                        selectedPlatform = selectedPlatform,
                        platformErrors = platformSearchErrors,
                        globalError = searchError,
                        authHealthMap = authHealthMap,
                        isDisplayedResultEmpty = true
                    )
                    val emptyPromptText = when {
                        !activePlatformError.isNullOrBlank() -> activePlatformError
                        selectedPlatform != null &&
                            selectedPlatform.supportsAccountLogin &&
                            authHealthMap[selectedPlatform]?.hasExpiredAlert == true ->
                            "${selectedPlatform.displayName}登录凭证已过期，搜索结果受限，请重新登录后重试"
                        onlyLive -> "未找到正在直播的匹配主播"
                        else -> "未找到相关直播间"
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .weight(1f)
                            .padding(32.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text(
                                text = emptyPromptText,
                                style = MaterialTheme.typography.titleMedium,
                                color = if (loginPromptPlatform != null &&
                                    authHealthMap[loginPromptPlatform]?.hasExpiredAlert == true
                                ) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                                textAlign = TextAlign.Center
                            )
                            if (loginPromptPlatform != null) {
                                val targetHealth = authHealthMap[loginPromptPlatform]
                                val isRelogin = targetHealth?.hasExpiredAlert == true ||
                                    !cookies[loginPromptPlatform].isNullOrBlank()
                                Button(
                                    onClick = { activeLoginPlatform = loginPromptPlatform },
                                    colors = if (targetHealth?.hasExpiredAlert == true) {
                                        ButtonDefaults.buttonColors(
                                            containerColor = MaterialTheme.colorScheme.error,
                                            contentColor = MaterialTheme.colorScheme.onError
                                        )
                                    } else {
                                        ButtonDefaults.buttonColors()
                                    },
                                    shape = RoundedCornerShape(16.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.Login,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = if (isRelogin) {
                                            "重新登录${loginPromptPlatform.displayName}"
                                        } else {
                                            "去登录${loginPromptPlatform.displayName}"
                                        },
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                            if (!activePlatformError.isNullOrBlank() && submittedQuery.isNotBlank()) {
                                FilledTonalButton(
                                    onClick = { executeKeywordSearch(submittedQuery, recordHistory = false) }
                                ) {
                                    Text("重新搜索")
                                }
                            }
                            if (onlyLive) {
                                FilledTonalButton(onClick = { onlyLive = false }) {
                                    Text("显示包含未开播主播")
                                }
                            }
                        }
                    }
                }

                else -> {
                    val expiredSelectedPlatform = selectedPlatform?.takeIf {
                        it.supportsAccountLogin && authHealthMap[it]?.hasExpiredAlert == true
                    }
                    if (expiredSelectedPlatform != null) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.errorContainer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 4.dp)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.ErrorOutline,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = "${expiredSelectedPlatform.displayName}登录已过期，部分搜索结果可能受限",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(
                                    onClick = { activeLoginPlatform = expiredSelectedPlatform },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    modifier = Modifier.height(28.dp)
                                ) {
                                    Text(
                                        text = "重新登录",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.error,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                        }
                    }

                    BoxWithConstraints(
                        modifier = Modifier
                            .fillMaxSize()
                            .weight(1f)
                    ) {
                        val minCell = if (maxWidth >= 680.dp) 216.dp else 164.dp
                        LazyVerticalGrid(
                            columns = GridCells.Adaptive(minSize = minCell),
                            contentPadding = PaddingValues(14.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.fillMaxSize()
                        ) {
                            items(
                                items = displayedRooms,
                                key = { it.uniqueKey.lowercase(Locale.ROOT) }
                            ) { room ->
                                val saved = followedIndex.findMatchingRoom(room)
                                val display = room.copy(
                                    isFollowed = saved != null,
                                    isPinned = saved?.isPinned == true
                                )
                                LiveRoomCard(
                                    room = display,
                                    isFollowed = saved != null,
                                    onClick = { enterSearchRoom(display) },
                                    onLongClick = { quickActionRoom = display }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (!hideOverlaysForExit) {
        quickActionRoom?.let { target ->
            val saved = followedIndex.findMatchingRoom(target)
            val isFollowed = saved != null
            RoomQuickActionsSheet(
                room = target,
                isFollowed = isFollowed,
                isPinned = saved?.isPinned == true,
                onDismiss = { quickActionRoom = null },
                onEnterRoom = { enterSearchRoom(target) },
                onToggleFollow = { bridge.setFollow(target, !isFollowed) },
                onTogglePin = { bridge.togglePinRoom(target.platform, saved?.roomId ?: target.roomId) }
            )
        }

        activeLoginPlatform?.takeIf { it.supportsAccountLogin }?.let { targetPlatform ->
            PlatformLoginSheet(
                platform = targetPlatform,
                existingCookie = cookies[targetPlatform].orEmpty(),
                bridge = bridge,
                authHealth = authHealthMap[targetPlatform],
                onLoginSaved = {
                    if (submittedQuery.isNotBlank()) {
                        executeKeywordSearch(submittedQuery, recordHistory = false)
                    }
                },
                onDismiss = { activeLoginPlatform = null }
            )
        }
    }
}

internal fun resolveSearchLoginPromptPlatform(
    selectedPlatform: Platform?,
    platformErrors: Map<Platform, String>,
    globalError: String?,
    authHealthMap: Map<Platform, PlatformAuthHealth>,
    isDisplayedResultEmpty: Boolean
): Platform? {
    if (selectedPlatform != null) {
        if (!selectedPlatform.supportsAccountLogin) return null
        val err = platformErrors[selectedPlatform] ?: globalError
        if (err?.contains("登录") == true) return selectedPlatform
        if (authHealthMap[selectedPlatform]?.hasExpiredAlert == true &&
            (isDisplayedResultEmpty || !err.isNullOrBlank())
        ) {
            return selectedPlatform
        }
        return null
    }
    if (isDisplayedResultEmpty) {
        Platform.loginSupportedEntries.firstOrNull { p ->
            platformErrors[p]?.contains("登录") == true
        }?.let { return it }
    }
    return null
}

internal fun formatDirectJumpTargetTitle(target: DirectRoomTarget): String {
    val id = target.roomId.trim()
    return when {
        id.startsWith("reflow:", ignoreCase = true) -> {
            val reflowRoomId = id.substringAfter(':').substringBefore(':')
            "直达分享直播间 ($reflowRoomId)"
        }
        id.startsWith("v.douyin.com:", ignoreCase = true) ||
            id.startsWith("v.kuaishou.com:", ignoreCase = true) ||
            id.startsWith("ks_f:", ignoreCase = true) -> {
            "直达分享直播间 (${id.substringAfter(':')})"
        }
        else -> "直达直播间 #$id"
    }
}
