package io.github.kasuganobot.stream.ui.screens

import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.ExperimentalAnimationApi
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Login
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.History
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
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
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
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

// A pasted URL can be the only way to enter the room. Keep other shortcuts available
// when editing or when search yielded nothing, without repeating the platform row.
internal fun showRoomShortcuts(
    query: String,
    submitted: String,
    focused: Boolean,
    emptyResults: Boolean
): Boolean = focused || query.trim() != submitted || emptyResults || query.contains("://")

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
    var queryFocused by remember { mutableStateOf(false) }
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

    val showShortcuts = showRoomShortcuts(
        query = query, submitted = submittedQuery, focused = queryFocused,
        emptyResults = !effectiveSearching && displayedRooms.isEmpty()
    )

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
                        text = "主播、房间号或链接",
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
                                    contentDescription = "粘贴",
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
                    .onFocusChanged { queryFocused = it.isFocused }
            )

            // A recognized URL would make Search and the direct-entry row do the same thing.
            // A prefixed room ID can still be searched as a keyword.
            if (parsedDirectTarget == null || !query.contains("://")) {
                FilledTonalButton(
                    onClick = { executeKeywordSearch(query) },
                    enabled = query.isNotBlank(),
                    shape = RoundedCornerShape(18.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)
                ) {
                    Text("搜索", fontWeight = FontWeight.Bold)
                }
            }
        }

        AnimatedVisibility(visible = showShortcuts && parsedDirectTarget != null) {
            parsedDirectTarget?.let { target ->
                Surface(
                    onClick = {
                        cancelActiveSearch()
                        bridge.addSearchQuery(query.trim())
                        dismissKeyboardAndFocus()
                        onDirectJumpToRoom(target.platform, target.roomId)
                    },
                    shape = RoundedCornerShape(16.dp),
                    color = target.platform.adaptiveBrandColor().copy(alpha = 0.12f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        PlatformBrandPill(platform = target.platform)
                        Text(
                            text = formatDirectJumpTargetTitle(target),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }
        }

        AnimatedVisibility(visible = showShortcuts && candidatePureRoomId != null) {
            candidatePureRoomId?.let { roomSlug ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "直达",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .horizontalScroll(rememberScrollState())
                            .padding(start = 12.dp, end = 16.dp, top = 4.dp, bottom = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Platform.entries.forEach { platform ->
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = platform.adaptiveBrandColor().copy(alpha = 0.12f),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(14.dp))
                                    .clickable(
                                        role = Role.Button,
                                        onClickLabel = "进入${platform.shortName}直播间 $roomSlug"
                                    ) {
                                        cancelActiveSearch()
                                        bridge.addSearchQuery("${platform.shortName} $roomSlug")
                                        dismissKeyboardAndFocus()
                                        onDirectJumpToRoom(platform, roomSlug)
                                    }
                            ) {
                                Text(
                                    text = platform.shortName,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        if (submittedQuery.isEmpty() && !effectiveSearching) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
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
                                text = "最近搜索",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        TextButton(onClick = { bridge.clearSearchHistory() }) {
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
                                        modifier = Modifier.weight(1f, fill = false),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Icon(
                                        imageVector = Icons.Filled.Clear,
                                        contentDescription = "移除该条记录",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier
                                            .size(24.dp)
                                            .clip(CircleShape)
                                            .clickable { bridge.removeSearchQuery(item) }
                                            .padding(4.dp)
                                    )
                                }
                            }
                        }
                    }
                } else if (query.isBlank()) {
                    Text(
                        text = "粘贴分享口令，或输入「平台名 房间号」直达",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth().padding(end = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                PlatformFilterRow(
                    selectedPlatform = selectedPlatform,
                    onSelectPlatform = { p -> selectedPlatformId = p?.id ?: "" },
                    includeAggregated = true,
                    aggregatedLabel = "全部",
                    countsByPlatform = if (resultsByPlatform.isEmpty()) null else countsByTab,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                    modifier = Modifier.weight(1f)
                )
                Row(
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .toggleable(value = onlyLive, role = Role.Switch, onValueChange = { onlyLive = it }),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "仅看直播",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Switch(checked = onlyLive, onCheckedChange = null)
                }
            }

            // Keep the previous keyword visible if the user has started editing the next search.
            if (effectiveSearching || query.trim() != submittedQuery) {
                val progress = if (effectiveSearching) "已返回 ${resultsByPlatform.size}/${Platform.entries.size} 个平台" else ""
                Text(
                    text = if (query.trim() == submittedQuery) progress else "「$submittedQuery」的结果 $progress",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                )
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
                        LoadingIndicator()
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
                            "${selectedPlatform.displayName}登录已过期"
                        onlyLive -> "暂无匹配的直播"
                        else -> "未找到相关直播间"
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .weight(1f)
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 24.dp, vertical = 12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text(
                                text = emptyPromptText,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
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
                                    text = "${expiredSelectedPlatform.displayName}登录已过期",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(
                                    onClick = { activeLoginPlatform = expiredSelectedPlatform },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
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
                                    platformFilter = selectedPlatform,
                                    onlyLive = onlyLive,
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
