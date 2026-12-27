package io.github.kasuganobot.stream.ui.screens

import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Rect
import android.media.AudioManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.ExperimentalAnimationApi
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.systemBarsIgnoringVisibility
import androidx.compose.foundation.layout.systemGestures
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.BrightnessHigh
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PictureInPictureAlt
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.ZoomOutMap
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import io.github.kasuganobot.stream.core.model.DanmakuMessage
import io.github.kasuganobot.stream.core.model.DanmakuType
import io.github.kasuganobot.stream.core.model.DecodeMode
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.RecordingState
import io.github.kasuganobot.stream.core.model.matchesRoomId
import io.github.kasuganobot.stream.core.model.matchesSameRoom
import io.github.kasuganobot.stream.player.LocalVideoZoom
import io.github.kasuganobot.stream.player.VideoZoomState
import io.github.kasuganobot.stream.ui.LiveRoomUiState
import io.github.kasuganobot.stream.ui.StreamUiBridge
import io.github.kasuganobot.stream.ui.components.LiveStatusBadge
import io.github.kasuganobot.stream.ui.components.PlatformAsyncImage
import io.github.kasuganobot.stream.ui.components.PlatformBrandPill
import io.github.kasuganobot.stream.ui.components.UiFormatters
import io.github.kasuganobot.stream.ui.snapshotMapped
import io.github.kasuganobot.stream.ui.theme.LocalIsDarkTheme
import io.github.kasuganobot.stream.ui.theme.adaptiveBrandColor
import io.github.kasuganobot.stream.ui.theme.brandColor
import io.github.kasuganobot.stream.ui.theme.findActivity
import io.github.kasuganobot.stream.ui.theme.onBrandContentColor
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

private const val CHAT_RING_BUFFER_CAPACITY = 300

// Width here is after the navigation rail. In a short landscape
// window, stacking a full-width 16:9 player would push chat off the bottom.
internal fun useSideBySideRoom(widthDp: Float, heightDp: Float): Boolean =
    widthDp >= 680f || (widthDp >= 560f && heightDp < 480f) ||
        (widthDp >= 440f && heightDp - widthDp * 9f / 16f < 152f)

// Reserve the channel row and part of the conversation even in short, narrow split-screen windows.
internal fun singlePanePlayerHeightDp(widthDp: Float, heightDp: Float): Float =
    minOf(widthDp * 9f / 16f, (heightDp - 164f).coerceAtLeast(144f))

internal data class GestureGuardZonesPx(
    val topGuardPx: Float,
    val bottomGuardPx: Float,
    val sideGuardPx: Float
)

internal enum class DragActivationDecision {
    WAIT,
    ACTIVATE,
    ABORT
}

internal enum class ViewportDoubleTapAction {
    ENTER_FULLSCREEN,
    NONE
}

/**
 * Pure, unit-testable edge-to-edge gesture exclusion and vertical drag activation guard.
 * Protects top notification-shade pull-down, bottom swipe-up to Home/Recents, left/right
 * system back-swipes, and OS `ACTION_CANCEL` rollbacks from accidentally altering brightness/volume.
 */
internal object PlayerGestureGuard {
    private const val FULLSCREEN_MIN_TOP_DP = 48f
    private const val FULLSCREEN_TOP_INSET_EXTRA_DP = 12f
    private const val FULLSCREEN_MIN_BOTTOM_DP = 48f
    private const val FULLSCREEN_BOTTOM_INSET_EXTRA_DP = 12f
    private const val FULLSCREEN_MIN_SIDE_DP = 28f

    private const val EMBEDDED_TOP_DP = 28f
    private const val EMBEDDED_BOTTOM_DP = 24f
    private const val EMBEDDED_MIN_SIDE_DP = 24f

    private const val ACTIVATION_SLOP_MULTIPLIER = 1.35f
    private const val MIN_ACTIVATION_SLOP_DP = 14f
    private const val VERTICAL_DOMINANCE_RATIO = 1.5f

    fun computeGuardZonesPx(
        isFullscreen: Boolean,
        densityScale: Float,
        systemTopInsetPx: Float,
        systemBottomInsetPx: Float,
        maxSideGestureInsetPx: Float
    ): GestureGuardZonesPx {
        val d = densityScale.coerceAtLeast(0.1f)
        val sysTop = systemTopInsetPx.coerceAtLeast(0f)
        val sysBottom = systemBottomInsetPx.coerceAtLeast(0f)
        val sysSide = maxSideGestureInsetPx.coerceAtLeast(0f)
        return if (isFullscreen) {
            GestureGuardZonesPx(
                topGuardPx = maxOf(FULLSCREEN_MIN_TOP_DP * d, sysTop + FULLSCREEN_TOP_INSET_EXTRA_DP * d),
                bottomGuardPx = maxOf(
                    FULLSCREEN_MIN_BOTTOM_DP * d,
                    sysBottom + FULLSCREEN_BOTTOM_INSET_EXTRA_DP * d
                ),
                sideGuardPx = maxOf(FULLSCREEN_MIN_SIDE_DP * d, sysSide)
            )
        } else {
            GestureGuardZonesPx(
                topGuardPx = EMBEDDED_TOP_DP * d,
                bottomGuardPx = EMBEDDED_BOTTOM_DP * d,
                sideGuardPx = maxOf(EMBEDDED_MIN_SIDE_DP * d, sysSide)
            )
        }
    }

    fun isTouchInSafeGestureZone(
        downX: Float,
        downY: Float,
        viewportWidth: Float,
        viewportHeight: Float,
        topGuardPx: Float,
        bottomGuardPx: Float,
        sideGuardPx: Float
    ): Boolean {
        if (viewportWidth <= 0f || viewportHeight <= 0f) return false
        val top = topGuardPx.coerceAtLeast(0f)
        val bottom = bottomGuardPx.coerceAtLeast(0f)
        val side = sideGuardPx.coerceAtLeast(0f)
        if (top + bottom >= viewportHeight || side * 2f >= viewportWidth) return false
        if (downY < top || downY > viewportHeight - bottom) return false
        if (downX < side || downX > viewportWidth - side) return false
        return true
    }

    fun computeActivationSlopPx(touchSlopPx: Float, densityScale: Float): Float {
        return maxOf(
            touchSlopPx.coerceAtLeast(0f) * ACTIVATION_SLOP_MULTIPLIER,
            MIN_ACTIVATION_SLOP_DP * densityScale.coerceAtLeast(0.1f)
        )
    }

    fun evaluateDragActivation(
        totalDx: Float,
        totalDy: Float,
        activationSlopPx: Float
    ): DragActivationDecision {
        val absDx = abs(totalDx)
        val absDy = abs(totalDy)
        val slop = activationSlopPx.coerceAtLeast(1f)
        if (absDx > slop && absDy <= absDx * VERTICAL_DOMINANCE_RATIO) {
            return DragActivationDecision.ABORT
        }
        if (absDy >= slop) {
            return if (absDy > absDx * VERTICAL_DOMINANCE_RATIO) {
                DragActivationDecision.ACTIVATE
            } else {
                DragActivationDecision.ABORT
            }
        }
        return DragActivationDecision.WAIT
    }

    /**
     * In Compose `SuspendingPointerInputModifierNodeImpl.onCancelPointerInput()`, Android's
     * `MotionEvent.ACTION_CANCEL` synthesizes `pressed = false` with `isConsumed = true`,
     * whereas a genuine finger lift (`ACTION_UP`) arrives with `pressed = false` and `isConsumed = false`.
     */
    fun shouldAbortAndRollbackActiveGesture(
        isPointerConsumedExternally: Boolean,
        activePressedPointerCount: Int
    ): Boolean {
        return isPointerConsumedExternally || activePressedPointerCount > 1
    }

    /**
     * Resolves double-tap behavior on the player viewport:
     * - Portrait layout (not fullscreen, not wide landscape, and not touch-locked): enters landscape fullscreen.
     * - Landscape fullscreen, wide landscape layout, or touch-locked: no-op (never stops playback).
     */
    fun resolveDoubleTapAction(
        isFullscreen: Boolean,
        isWideWindow: Boolean,
        isTouchLocked: Boolean
    ): ViewportDoubleTapAction = when {
        isTouchLocked || isFullscreen || isWideWindow -> ViewportDoubleTapAction.NONE
        else -> ViewportDoubleTapAction.ENTER_FULLSCREEN
    }
}

/**
 * Pure, unit-testable state helper for portrait / 2-pane live chat auto-scrolling and
 * floating "回到底部" button visibility.
 */
internal object ChatAutoScrollLogic {
    const val NEAR_BOTTOM_THRESHOLD_ITEMS = 3
    const val FAST_PREJUMP_DISTANCE_THRESHOLD = 24
    const val FAST_PREJUMP_TAIL_OFFSET = 10

    fun countAfter(messages: List<DanmakuMessage>, lastRead: Long?): Int {
        if (lastRead == null) return 0
        val previous = messages.indexOfLast { it.id <= lastRead }
        return messages.lastIndex - previous
    }

    fun isNearBottom(
        lastVisibleIndex: Int,
        totalItemsCount: Int,
        thresholdItems: Int = NEAR_BOTTOM_THRESHOLD_ITEMS
    ): Boolean {
        if (totalItemsCount <= 1) return true
        return lastVisibleIndex >= totalItemsCount - thresholdItems.coerceAtLeast(1)
    }

    /**
     * Determines updated `isPinnedToBottom` without ever unpinning during programmatic
     * scroll-to-bottom animations or burst message arrivals.
     */
    fun computeNextPinState(
        currentlyPinned: Boolean,
        isNearBottom: Boolean,
        isUserDragging: Boolean,
        hasActiveUserScrollGesture: Boolean,
        isProgrammaticScrollToBottom: Boolean
    ): Boolean {
        if (isProgrammaticScrollToBottom) return true
        if (isNearBottom && !isUserDragging) return true
        if (!isNearBottom && (isUserDragging || hasActiveUserScrollGesture)) return false
        return currentlyPinned
    }

    fun shouldShowScrollToBottomPill(
        messageCount: Int,
        isPinnedToBottom: Boolean,
        unreadCount: Int
    ): Boolean {
        return messageCount > 0 && (!isPinnedToBottom || unreadCount > 0)
    }

    fun formatScrollToBottomPillLabel(unreadCount: Int): String {
        return if (unreadCount > 0) {
            "$unreadCount 条新弹幕 · 回到底部"
        } else {
            "回到底部 · 自动滚动"
        }
    }

    fun computePreJumpIndex(targetLastIndex: Int, currentLastVisibleIndex: Int): Int? {
        if (targetLastIndex <= 0) return null
        val distance = targetLastIndex - currentLastVisibleIndex.coerceAtLeast(0)
        return if (distance > FAST_PREJUMP_DISTANCE_THRESHOLD) {
            (targetLastIndex - FAST_PREJUMP_TAIL_OFFSET).coerceAtLeast(0)
        } else {
            null
        }
    }
}

private enum class ActivePlayerSheet {
    NONE,
    QUALITY,
    LINE,
    DANMAKU,
    FILTERS,
    DETAILS,
    MORE
}

private enum class GestureHudType {
    BRIGHTNESS,
    VOLUME
}

private data class GestureHudState(
    val type: GestureHudType,
    val fraction: Float
)

/**
 * Checks whether this [LiveRoom] corresponds to the navigation route arguments ([routePlatform], [routeRoomId]),
 * accounting for:
 * - permanent `roomId` (`web_rid` / `principalId`) and `realRoomId`,
 * - short-link / share-token aliases stored in `extraData["requestedRoomId"]` (`v.douyin.com:*`, `v.kuaishou.com:*`, `ks_f:*`, `reflow:*`),
 * - case-insensitive Kuaishou `principalId` / custom room slugs.
 */
fun LiveRoom.matchesRouteRoomId(routePlatform: Platform, routeRoomId: String): Boolean =
    matchesRoomId(routePlatform, routeRoomId)

internal fun formatRecordingSavedToast(state: RecordingState.Saved): String {
    val sizeText = UiFormatters.formatByteSize(state.item.sizeBytes)
    val warning = state.warning?.trim().orEmpty().ifEmpty { state.item.warning?.trim().orEmpty() }
    val isPartial = state.isPartial || state.item.isPartial || warning.isNotEmpty()
    return if (isPartial) {
        val reason = warning.ifEmpty { "录制过程出现异常" }
        "${reason}，已保留部分录像：${state.item.fileName} ($sizeText)"
    } else {
        "直播录像已保存：${state.item.fileName} ($sizeText)"
    }
}

@OptIn(ExperimentalAnimationApi::class)
@Composable
fun LiveRoomScreen(
    platform: Platform,
    roomId: String,
    bridge: StreamUiBridge,
    onNavigateBack: () -> Unit,
    onFullscreenChanged: (Boolean) -> Unit = {},
    onSideBySideChanged: (Boolean) -> Unit = {},
    animatedVisibilityScope: AnimatedVisibilityScope? = null
) {
    val context = LocalContext.current
    val view = LocalView.current
    val preferences by bridge.preferences.collectAsState()
    val liveState by bridge.liveRoomState.collectAsState()
    val followedRooms by bridge.followedRooms.collectAsState()

    var isExitingRoom by remember(platform, roomId) { mutableStateOf(false) }
    val isTransitionExiting = animatedVisibilityScope?.transition?.let {
        it.targetState != EnterExitState.Visible
    } == true
    val hidePlayerForExit = isExitingRoom || isTransitionExiting || liveState.room == null

    val currentRoomKey = "${platform.id}:$roomId"
    val followedEntry = remember(followedRooms, currentRoomKey, liveState.room) {
        val activeRoom = liveState.room?.takeIf { it.matchesRouteRoomId(platform, roomId) }
        followedRooms.firstOrNull { saved ->
            saved.matchesRoomId(platform, roomId) ||
                (activeRoom != null && saved.matchesSameRoom(activeRoom))
        }
    }
    val isFollowed = followedEntry != null
    val isPinned = followedEntry?.isPinned == true

    // The root handles actual route exits. Nav entries are also destroyed on host eviction,
    // when an active playback service may still own this session.
    LaunchedEffect(platform, roomId) {
        if (!isExitingRoom && !isTransitionExiting) {
            val opened = bridge.liveRoomState.value.room
            if (opened == null && bridge.roomClosedExternally) {
                onNavigateBack()
            } else if (opened == null || !opened.matchesRouteRoomId(platform, roomId)) {
                bridge.openLiveRoom(platform = platform, roomId = roomId)
            }
        }
    }

    // Seamless reparentable video + 120Hz danmaku slot across Portrait <-> Fullscreen <-> 2-Pane <-> PiP
    // (zero TextureView surface destruction, zero black flash, zero flying danmaku reset!)
    val zoom = remember(platform, roomId) { VideoZoomState() }
    LaunchedEffect(liveState.aspectMode) { zoom.reset() }
    LaunchedEffect(liveState.isListening, liveState.wantsPlayback, liveState.stream == null) {
        if (liveState.isListening || !liveState.wantsPlayback || liveState.stream == null) zoom.reset()
    }
    val movableVideoAndDanmaku = remember(platform, roomId, bridge) {
        movableContentOf<Modifier> { mod ->
            CompositionLocalProvider(LocalVideoZoom provides zoom) {
                bridge.videoAndDanmakuContent(mod)
            }
        }
    }

    // Recording saved/failed feedback toast
    LaunchedEffect(liveState.recordingState) {
        when (val rec = liveState.recordingState) {
            is RecordingState.Saved -> {
                Toast.makeText(
                    context,
                    formatRecordingSavedToast(rec),
                    Toast.LENGTH_LONG
                ).show()
            }
            is RecordingState.Failed -> {
                Toast.makeText(
                    context,
                    "录像失败：${rec.reason}",
                    Toast.LENGTH_LONG
                ).show()
            }
            else -> Unit
        }
    }

    // Keep the lock with the room, including across PiP, rotation and window resizing.
    var isTouchLocked by rememberSaveable(platform, roomId) { mutableStateOf(false) }
    var isFullscreen by rememberSaveable { mutableStateOf(false) }
    var activeSheet by remember(platform, roomId) { mutableStateOf(ActivePlayerSheet.NONE) }
    LaunchedEffect(liveState.canShowPlaybackDetails, isTouchLocked, activeSheet) {
        if ((!liveState.canShowPlaybackDetails || isTouchLocked) && activeSheet == ActivePlayerSheet.DETAILS) {
            activeSheet = ActivePlayerSheet.NONE
        }
    }
    var isPlayerChromeIdle by remember { mutableStateOf(false) }
    var isAuthBannerDismissedInSession by remember(platform, roomId) { mutableStateOf(false) }
    var reloginSheetPlatform by remember(platform, roomId) { mutableStateOf<Platform?>(null) }

    val isCinemaVideoOnly = !hidePlayerForExit &&
        liveState.isPlaying &&
        !liveState.isBuffering &&
        liveState.errorMessage == null &&
        (liveState.isInPictureInPicture ||
            (isPlayerChromeIdle && activeSheet == ActivePlayerSheet.NONE && reloginSheetPlatform == null))

    LaunchedEffect(bridge, isCinemaVideoOnly) {
        bridge.setCinemaVideoOnlyState(isCinemaVideoOnly)
    }

    fun applyWindowFullscreenChrome(targetFullscreen: Boolean) {
        onFullscreenChanged(targetFullscreen)
        val activity = context.findActivity() ?: return
        val insetsController = WindowCompat.getInsetsController(activity.window, view)
        if (targetFullscreen) {
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            insetsController.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            insetsController.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            insetsController.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    fun updateFullscreenMode(targetFullscreen: Boolean) {
        isFullscreen = targetFullscreen
        applyWindowFullscreenChrome(targetFullscreen)
    }

    LaunchedEffect(isFullscreen) {
        applyWindowFullscreenChrome(isFullscreen)
    }

    DisposableEffect(bridge) {
        onDispose {
            bridge.setCinemaVideoOnlyState(false)
            bridge.updateVideoBoundsInWindow(null)
            onFullscreenChanged(false)
            val activity = context.findActivity()
            if (activity != null) {
                activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                WindowCompat.getInsetsController(activity.window, view)
                    .show(WindowInsetsCompat.Type.systemBars())
                // Reset per-window brightness override on exit
                val attrs = activity.window.attributes
                if (attrs.screenBrightness >= 0f) {
                    attrs.screenBrightness = -1f
                    activity.window.attributes = attrs
                }
            }
        }
    }

    // PiP Mode: pure edge-to-edge video + 120Hz danmaku with zero chrome & zero chat subscription
    if (liveState.isInPictureInPicture) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
        ) {
            if (!hidePlayerForExit) {
                movableVideoAndDanmaku(Modifier.fillMaxSize())
            }
        }
        return
    }

    fun exitLiveRoom() {
        if (isExitingRoom) return
        isExitingRoom = true
        bridge.closeLiveRoom()
        onNavigateBack()
    }

    BackHandler(enabled = isFullscreen) {
        updateFullscreenMode(false)
    }

    BackHandler(enabled = !isFullscreen) {
        exitLiveRoom()
    }

    val displayRoom = liveState.room ?: LiveRoom(
        platform = platform,
        roomId = roomId,
        title = "${platform.displayName} #$roomId",
        streamerName = "加载中..."
    )

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(if (isFullscreen) Color.Black else MaterialTheme.colorScheme.background)
    ) {
        val isWideWindow = useSideBySideRoom(maxWidth.value, maxHeight.value)
        LaunchedEffect(isWideWindow, isTransitionExiting) {
            if (!isTransitionExiting) onSideBySideChanged(isWideWindow)
        }

        if (isFullscreen) {
            // Fullscreen Cinema Player (0 chat subscriptions & 0 chat recompositions/sec!)
            PlayerViewportWithGesturesAndChrome(
                room = displayRoom,
                liveState = liveState,
                bridge = bridge,
                danmakuEnabled = preferences.danmakuConfig.enabled,
                isFullscreen = true,
                allowDoubleTapFullscreen = false,
                isExiting = hidePlayerForExit,
                activeSheet = activeSheet,
                isTouchLocked = isTouchLocked,
                onTouchLockChanged = { isTouchLocked = it },
                zoom = zoom,
                videoAndDanmakuContent = movableVideoAndDanmaku,
                onChromeIdleChanged = { isPlayerChromeIdle = it },
                onVideoBoundsChanged = { bridge.updateVideoBoundsInWindow(it) },
                onBack = { updateFullscreenMode(false) },
                onTogglePlayStop = { bridge.togglePlayStop() },
                onReload = { bridge.reloadStream() },
                onToggleDanmaku = {
                    bridge.updateDanmakuConfig { it.copy(enabled = !it.enabled) }
                },
                onToggleDecodeMode = {
                    val next = if (liveState.decodeMode == DecodeMode.HARDWARE_DEFAULT) {
                        DecodeMode.SOFTWARE_ONLY
                    } else {
                        DecodeMode.HARDWARE_DEFAULT
                    }
                    bridge.setDecodeMode(next)
                },
                onToggleRecording = { bridge.toggleRecording() },
                onEnterPiP = { bridge.enterPictureInPicture() },
                onOpenSheet = { activeSheet = it },
                onToggleFullscreen = { updateFullscreenMode(false) },
                modifier = Modifier.fillMaxSize()
            )
        } else if (isWideWindow) {
            // Tablet / Foldable / Wide Window 2-Pane Layout (100% Android 17 Resizable Compliant!)
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.statusBars)
            ) {
                Column(
                    modifier = Modifier
                        .weight(0.65f)
                        .fillMaxHeight()
                ) {
                    PlayerViewportWithGesturesAndChrome(
                        room = displayRoom,
                        liveState = liveState,
                        bridge = bridge,
                        danmakuEnabled = preferences.danmakuConfig.enabled,
                        isFullscreen = false,
                        allowDoubleTapFullscreen = false,
                        isExiting = hidePlayerForExit,
                        activeSheet = activeSheet,
                        isTouchLocked = isTouchLocked,
                        onTouchLockChanged = { isTouchLocked = it },
                        zoom = zoom,
                        videoAndDanmakuContent = movableVideoAndDanmaku,
                        onChromeIdleChanged = { isPlayerChromeIdle = it },
                        onVideoBoundsChanged = { bridge.updateVideoBoundsInWindow(it) },
                        onBack = { exitLiveRoom() },
                        onTogglePlayStop = { bridge.togglePlayStop() },
                        onReload = { bridge.reloadStream() },
                        onToggleDanmaku = {
                            bridge.updateDanmakuConfig { it.copy(enabled = !it.enabled) }
                        },
                        onToggleDecodeMode = {
                            val next = if (liveState.decodeMode == DecodeMode.HARDWARE_DEFAULT) {
                                DecodeMode.SOFTWARE_ONLY
                            } else {
                                DecodeMode.HARDWARE_DEFAULT
                            }
                            bridge.setDecodeMode(next)
                        },
                        onToggleRecording = { bridge.toggleRecording() },
                        onEnterPiP = { bridge.enterPictureInPicture() },
                        onOpenSheet = { activeSheet = it },
                        onToggleFullscreen = { updateFullscreenMode(true) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                    )

                    StreamerInfoHeaderBar(
                        room = displayRoom,
                        viewerText = liveState.effectiveViewerText,
                        danmakuConnected = liveState.chatConnection,
                        isFollowed = isFollowed,
                        isPinned = isPinned,
                        onToggleFollow = { bridge.setFollow(displayRoom, !isFollowed) },
                        onTogglePin = {
                            bridge.togglePinRoom(displayRoom.platform, followedEntry?.roomId ?: displayRoom.roomId)
                        }
                    )

                    if (!isAuthBannerDismissedInSession) {
                        BoundRoomAuthExpiredBanner(
                            bridge = bridge,
                            platform = displayRoom.platform,
                            onClickRelogin = { reloginSheetPlatform = displayRoom.platform },
                            onDismissBanner = { isAuthBannerDismissedInSession = true }
                        )
                    }
                }

                VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

                BoundLiveChatPanel(
                    platform = platform,
                    roomId = roomId,
                    bridge = bridge,
                    danmakuConnected = liveState.chatConnection,
                    modifier = Modifier
                        .weight(0.35f)
                        .fillMaxHeight()
                )
            }
        } else {
            // Compact portrait layout, with room for the channel row and chat.
            val playerHeight = singlePanePlayerHeightDp(maxWidth.value, maxHeight.value).dp
            Column(
                modifier = Modifier.fillMaxSize()
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color.Black)
                        .windowInsetsPadding(WindowInsets.statusBars)
                ) {
                    PlayerViewportWithGesturesAndChrome(
                        room = displayRoom,
                        liveState = liveState,
                        bridge = bridge,
                        danmakuEnabled = preferences.danmakuConfig.enabled,
                        isFullscreen = false,
                        allowDoubleTapFullscreen = true,
                        isExiting = hidePlayerForExit,
                        activeSheet = activeSheet,
                        isTouchLocked = isTouchLocked,
                        onTouchLockChanged = { isTouchLocked = it },
                        zoom = zoom,
                        videoAndDanmakuContent = movableVideoAndDanmaku,
                        onChromeIdleChanged = { isPlayerChromeIdle = it },
                        onVideoBoundsChanged = { bridge.updateVideoBoundsInWindow(it) },
                        onBack = { exitLiveRoom() },
                        onTogglePlayStop = { bridge.togglePlayStop() },
                        onReload = { bridge.reloadStream() },
                        onToggleDanmaku = {
                            bridge.updateDanmakuConfig { it.copy(enabled = !it.enabled) }
                        },
                        onToggleDecodeMode = {
                            val next = if (liveState.decodeMode == DecodeMode.HARDWARE_DEFAULT) {
                                DecodeMode.SOFTWARE_ONLY
                            } else {
                                DecodeMode.HARDWARE_DEFAULT
                            }
                            bridge.setDecodeMode(next)
                        },
                        onToggleRecording = { bridge.toggleRecording() },
                        onEnterPiP = { bridge.enterPictureInPicture() },
                        onOpenSheet = { activeSheet = it },
                        onToggleFullscreen = { updateFullscreenMode(true) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(playerHeight)
                    )
                }

                StreamerInfoHeaderBar(
                    room = displayRoom,
                    viewerText = liveState.effectiveViewerText,
                    danmakuConnected = liveState.chatConnection,
                    isFollowed = isFollowed,
                    isPinned = isPinned,
                    onToggleFollow = { bridge.setFollow(displayRoom, !isFollowed) },
                    onTogglePin = {
                        bridge.togglePinRoom(displayRoom.platform, followedEntry?.roomId ?: displayRoom.roomId)
                    }
                )

                if (!isAuthBannerDismissedInSession) {
                    BoundRoomAuthExpiredBanner(
                        bridge = bridge,
                        platform = displayRoom.platform,
                        onClickRelogin = { reloginSheetPlatform = displayRoom.platform },
                        onDismissBanner = { isAuthBannerDismissedInSession = true }
                    )
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

                BoundLiveChatPanel(
                    platform = platform,
                    roomId = roomId,
                    bridge = bridge,
                    danmakuConnected = liveState.chatConnection,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                )
            }
        }
    }

    // Expressive Bottom Sheets
    when (activeSheet) {
        ActivePlayerSheet.NONE, ActivePlayerSheet.DETAILS -> Unit
        ActivePlayerSheet.QUALITY -> {
            QualitySelectorSheet(
                stream = liveState.stream,
                onSelectQuality = { bridge.selectQuality(it) },
                onDismiss = { activeSheet = ActivePlayerSheet.NONE },
                bridge = bridge,
                platform = displayRoom.platform,
                onRequestRelogin = { reloginSheetPlatform = displayRoom.platform },
                allowAudioOnly = liveState.recordingState !is RecordingState.Recording
            )
        }
        ActivePlayerSheet.LINE -> {
            LineSelectorSheet(
                stream = liveState.stream,
                currentLineId = liveState.displayedLine?.id,
                onSelectLine = { bridge.selectLine(it) },
                onDismiss = { activeSheet = ActivePlayerSheet.NONE }
            )
        }
        ActivePlayerSheet.DANMAKU -> {
            DanmakuConfigSheet(
                config = preferences.danmakuConfig,
                filters = preferences.danmakuFilters,
                onOpenFilters = { activeSheet = ActivePlayerSheet.FILTERS },
                onUpdateConfig = { transform -> bridge.updateDanmakuConfig(transform) },
                onDismiss = { activeSheet = ActivePlayerSheet.NONE }
            )
        }
        ActivePlayerSheet.FILTERS -> {
            DanmakuFilterSheet(bridge, displayRoom.platform) { activeSheet = ActivePlayerSheet.NONE }
        }
        ActivePlayerSheet.MORE -> {
            PlayerMoreSheet(
                liveState = liveState,
                backgroundPlay = preferences.backgroundPlay,
                onSetBackgroundPlay = { value -> bridge.updatePreferences { it.copy(backgroundPlay = value) } },
                onSetListenOnly = { enabled ->
                    bridge.setListenOnly(enabled)
                    activeSheet = ActivePlayerSheet.NONE
                },
                onSelectAspectMode = { bridge.setAspectMode(it) },
                onSelectDecodeMode = { mode ->
                    bridge.setDecodeMode(mode)
                },
                onSetSleepTimer = { mins -> bridge.setSleepTimer(mins) },
                onShowDetails = { activeSheet = ActivePlayerSheet.DETAILS },
                onDismiss = { activeSheet = ActivePlayerSheet.NONE }
            )
        }
    }

    reloginSheetPlatform?.takeIf { it.supportsAccountLogin }?.let { targetPlatform ->
        BoundRoomReloginSheetHost(
            platform = targetPlatform,
            bridge = bridge,
            onLoginSaved = { isAuthBannerDismissedInSession = false },
            onDismiss = { reloginSheetPlatform = null }
        )
    }
}

/**
 * Isolated leaf composable subscribing strictly to [StreamUiBridge.platformAuthHealth] for [platform]
 * so [LiveRoomScreen] top-level, Fullscreen mode, and PiP mode incur 0 recompositions.
 */
@Composable
internal fun BoundRoomAuthExpiredBanner(
    bridge: StreamUiBridge,
    platform: Platform,
    onClickRelogin: () -> Unit,
    modifier: Modifier = Modifier,
    onDismissBanner: () -> Unit = {}
) {
    if (!platform.supportsAccountLogin) return
    val hasExpiredFlow = remember(bridge, platform) {
        bridge.platformAuthHealth
            .map { it[platform]?.hasExpiredAlert == true }
            .distinctUntilChanged()
    }
    val hasExpired by hasExpiredFlow.collectAsState(
        initial = remember(bridge, platform) {
            bridge.platformAuthHealth.snapshotMapped {
                it[platform]?.hasExpiredAlert == true
            }
        }
    )
    if (!hasExpired) return

    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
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
                text = "${platform.displayName}登录已过期，已降级游客模式",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            TextButton(
                onClick = onClickRelogin,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                modifier = Modifier.height(30.dp)
            ) {
                Text(
                    text = "重新登录",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error,
                    fontWeight = FontWeight.Bold
                )
            }
            IconButton(
                onClick = onDismissBanner,
                modifier = Modifier.size(28.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = "关闭提示",
                    tint = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.8f),
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

@Composable
private fun BoundRoomReloginSheetHost(
    platform: Platform,
    bridge: StreamUiBridge,
    onLoginSaved: () -> Unit,
    onDismiss: () -> Unit
) {
    val cookies by bridge.platformCookies.collectAsState()
    val authHealthMap by bridge.platformAuthHealth.collectAsState()
    PlatformLoginSheet(
        platform = platform,
        existingCookie = cookies[platform].orEmpty(),
        bridge = bridge,
        authHealth = authHealthMap[platform],
        onLoginSaved = onLoginSaved,
        onDismiss = onDismiss
    )
}

// Keep video, touch targets and gradients in the same viewport, even with transient system bars.
@Composable
private fun PlayerViewportLayers(
    modifier: Modifier,
    video: (@Composable (Modifier) -> Unit)?,
    controls: @Composable BoxWithConstraintsScope.() -> Unit
) {
    Box(modifier) {
        video?.invoke(Modifier.fillMaxSize())
        BoxWithConstraints(Modifier.matchParentSize(), content = controls)
    }
}

@Composable
private fun PlayerClock(compact: Boolean) {
    val clock = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
    var time by remember { mutableStateOf(clock.format(Date())) }
    LaunchedEffect(clock) {
        while (true) {
            val now = System.currentTimeMillis()
            time = clock.format(Date(now))
            delay(60_000L - now % 60_000L)
        }
    }
    Text(
        text = time,
        style = if (compact) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelMedium,
        color = Color.White.copy(alpha = 0.9f),
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
        softWrap = false,
        modifier = if (compact) Modifier else Modifier.padding(end = 6.dp)
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlayerViewportWithGesturesAndChrome(
    room: LiveRoom,
    liveState: LiveRoomUiState,
    bridge: StreamUiBridge,
    danmakuEnabled: Boolean,
    isFullscreen: Boolean,
    activeSheet: ActivePlayerSheet,
    isTouchLocked: Boolean,
    onTouchLockChanged: (Boolean) -> Unit,
    zoom: VideoZoomState,
    videoAndDanmakuContent: @Composable (Modifier) -> Unit,
    onBack: () -> Unit,
    onTogglePlayStop: () -> Unit,
    onReload: () -> Unit,
    onToggleDanmaku: () -> Unit,
    onToggleDecodeMode: () -> Unit,
    onToggleRecording: () -> Unit,
    onEnterPiP: () -> Unit,
    onOpenSheet: (ActivePlayerSheet) -> Unit,
    onToggleFullscreen: () -> Unit,
    modifier: Modifier = Modifier,
    allowDoubleTapFullscreen: Boolean = !isFullscreen,
    isExiting: Boolean = false,
    onChromeIdleChanged: (Boolean) -> Unit = {},
    onVideoBoundsChanged: (Rect) -> Unit = {}
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val audioManager = remember(context) {
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }

    val systemBars = WindowInsets.systemBars
    val systemBarsIgnoringVis = WindowInsets.systemBarsIgnoringVisibility
    val systemGestures = WindowInsets.systemGestures
    val systemTopInsetPx = maxOf(
        systemBars.getTop(density),
        systemBarsIgnoringVis.getTop(density),
        systemGestures.getTop(density)
    ).toFloat()
    val systemBottomInsetPx = maxOf(
        systemBars.getBottom(density),
        systemBarsIgnoringVis.getBottom(density),
        systemGestures.getBottom(density)
    ).toFloat()
    val maxSideGestureInsetPx = maxOf(
        systemGestures.getLeft(density, layoutDirection),
        systemGestures.getRight(density, layoutDirection),
        systemBarsIgnoringVis.getLeft(density, layoutDirection),
        systemBarsIgnoringVis.getRight(density, layoutDirection)
    ).toFloat()

    val guardZones = PlayerGestureGuard.computeGuardZonesPx(
        isFullscreen = isFullscreen,
        densityScale = density.density,
        systemTopInsetPx = systemTopInsetPx,
        systemBottomInsetPx = systemBottomInsetPx,
        maxSideGestureInsetPx = maxSideGestureInsetPx
    )
    val topGuardPx = guardZones.topGuardPx
    val bottomGuardPx = guardZones.bottomGuardPx
    val sideGuardPx = guardZones.sideGuardPx

    var controlsVisible by remember { mutableStateOf(!isTouchLocked) }
    var interactionTick by remember { mutableIntStateOf(0) }
    var gestureHud by remember { mutableStateOf<GestureHudState?>(null) }
    val gestureHudVisible by remember { derivedStateOf { gestureHud != null } }

    BackHandler(enabled = isTouchLocked) {
        controlsVisible = true
        interactionTick++
    }

    val detailsVisible = activeSheet == ActivePlayerSheet.DETAILS && liveState.canShowPlaybackDetails &&
        !isTouchLocked && !isExiting
    LaunchedEffect(zoom.inProgress) {
        if (zoom.inProgress) controlsVisible = false
    }
    val isChromeIdle = !controlsVisible && !gestureHudVisible && !detailsVisible && !zoom.inProgress
    LaunchedEffect(isChromeIdle) {
        onChromeIdleChanged(isChromeIdle)
    }

    // Auto-hide player controls after 4.5s when playing & no sheet open
    LaunchedEffect(controlsVisible, interactionTick, liveState.isPlaying, activeSheet, isTouchLocked) {
        if (controlsVisible && activeSheet == ActivePlayerSheet.NONE && (liveState.isPlaying || isTouchLocked)) {
            delay(if (isTouchLocked) 2_500L else 4_500L)
            controlsVisible = false
        }
    }

    val cameraRects = rememberCameraRects()
    var viewport by remember { mutableStateOf(IntRect.Zero) }
    PlayerViewportLayers(
        video = if (isExiting || liveState.isListening) null else videoAndDanmakuContent,
        modifier = modifier
            .background(Color.Black)
            .onGloballyPositioned { coords ->
                if (!isExiting && coords.isAttached) {
                    val origin = coords.positionInWindow()
                    val x = origin.x.roundToInt()
                    val y = origin.y.roundToInt()
                    viewport = IntRect(x, y, x + coords.size.width, y + coords.size.height)
                    val b = coords.boundsInWindow()
                    val rect = Rect(
                        b.left.roundToInt().coerceAtLeast(0),
                        b.top.roundToInt().coerceAtLeast(0),
                        b.right.roundToInt(),
                        b.bottom.roundToInt()
                    )
                    if (rect.width() >= 32 && rect.height() >= 32) {
                        onVideoBoundsChanged(rect)
                    }
                }
            }
            .videoZoomGestures(
                state = zoom,
                enabled = !isTouchLocked && !isExiting && activeSheet == ActivePlayerSheet.NONE &&
                    liveState.wantsPlayback && !liveState.isListening && liveState.stream != null &&
                    liveState.errorMessage == null,
                videoSize = liveState.videoSize,
                mode = liveState.aspectMode
            )
            .pointerInput(isTouchLocked, isFullscreen, allowDoubleTapFullscreen, detailsVisible) {
                if (detailsVisible) return@pointerInput
                detectTapGestures(
                    onTap = {
                        controlsVisible = !controlsVisible
                        interactionTick++
                    },
                    onDoubleTap = if (allowDoubleTapFullscreen && !isTouchLocked) {
                        {
                            if (PlayerGestureGuard.resolveDoubleTapAction(
                                    isFullscreen = isFullscreen,
                                    isWideWindow = !allowDoubleTapFullscreen,
                                    isTouchLocked = isTouchLocked
                                ) == ViewportDoubleTapAction.ENTER_FULLSCREEN
                            ) {
                                onToggleFullscreen()
                            }
                        }
                    } else {
                        null
                    }
                )
            }
            .pointerInput(isTouchLocked, isFullscreen, topGuardPx, bottomGuardPx, sideGuardPx, detailsVisible) {
                if (isTouchLocked || detailsVisible) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val viewportW = size.width.toFloat()
                    val viewportH = size.height.toFloat()
                    if (!PlayerGestureGuard.isTouchInSafeGestureZone(
                            downX = down.position.x,
                            downY = down.position.y,
                            viewportWidth = viewportW,
                            viewportHeight = viewportH,
                            topGuardPx = topGuardPx,
                            bottomGuardPx = bottomGuardPx,
                            sideGuardPx = sideGuardPx
                        )
                    ) {
                        return@awaitEachGesture
                    }

                    val pointerId = down.id
                    val startX = down.position.x
                    val startY = down.position.y
                    val isLeftSide = startX < viewportW * 0.5f
                    val activationSlopPx = PlayerGestureGuard.computeActivationSlopPx(
                        touchSlopPx = viewConfiguration.touchSlop,
                        densityScale = this.density
                    )

                    // Phase 1: Wait for purposeful vertical drag past activationSlopPx without consuming events
                    var activationPointY = startY
                    var activated = false
                    while (!activated) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        val activePressedCount = event.changes.count { it.pressed }
                        val change = event.changes.firstOrNull { it.id == pointerId } ?: return@awaitEachGesture
                        if (activePressedCount > 1 || change.isConsumed || !change.pressed) {
                            return@awaitEachGesture
                        }

                        val totalDx = change.position.x - startX
                        val totalDy = change.position.y - startY
                        when (PlayerGestureGuard.evaluateDragActivation(totalDx, totalDy, activationSlopPx)) {
                            DragActivationDecision.WAIT -> Unit
                            DragActivationDecision.ABORT -> return@awaitEachGesture
                            DragActivationDecision.ACTIVATE -> {
                                change.consume()
                                activationPointY = change.position.y
                                activated = true
                            }
                        }
                    }

                    // Phase 2: Snapshot initial values (preserving -1f auto brightness!) for OS ACTION_CANCEL rollback
                    val initialWindowBrightness =
                        context.findActivity()?.window?.attributes?.screenBrightness ?: -1f
                    val volume = audioManager.takeUnless { isLeftSide }
                    val maxVol = (volume?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15).coerceAtLeast(1)
                    val initialStreamVolume = volume?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: (maxVol / 2)
                    var appliedVolume = initialStreamVolume
                    var fraction = if (isLeftSide) {
                        if (initialWindowBrightness in 0.01f..1.0f) {
                            initialWindowBrightness
                        } else {
                            val sys = runCatching {
                                Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
                            }.getOrDefault(140)
                            (sys / 255f).coerceIn(0.05f, 1.0f)
                        }
                    } else {
                        (initialStreamVolume.toFloat() / maxVol).coerceIn(0f, 1f)
                    }
                    val hudType = if (isLeftSide) GestureHudType.BRIGHTNESS else GestureHudType.VOLUME
                    gestureHud = GestureHudState(hudType, fraction)

                    var lastY = activationPointY
                    var completedCleanlyWithFingerUp = false
                    try {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Main)
                            val activePressedCount = event.changes.count { it.pressed }
                            val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                            if (PlayerGestureGuard.shouldAbortAndRollbackActiveGesture(
                                    isPointerConsumedExternally = change.isConsumed,
                                    activePressedPointerCount = activePressedCount
                                )
                            ) {
                                // Android MotionEvent.ACTION_CANCEL synthesizes pressed=false + isConsumed=true!
                                break
                            }
                            if (!change.pressed) {
                                // Genuine finger lift (ACTION_UP: pressed=false && !isConsumed)
                                change.consume()
                                completedCleanlyWithFingerUp = true
                                break
                            }

                            val dy = change.position.y - lastY
                            lastY = change.position.y
                            change.consume()

                            val heightPx = size.height.coerceAtLeast(1).toFloat()
                            val delta = (-dy / (heightPx * 0.8f))
                            val next = (fraction + delta).coerceIn(if (isLeftSide) 0.01f else 0f, 1f)
                            if (next == fraction) continue
                            fraction = next
                            if (isLeftSide) {
                                context.findActivity()?.window?.let { win ->
                                    val lp = win.attributes
                                    lp.screenBrightness = fraction
                                    win.attributes = lp
                                }
                                gestureHud = GestureHudState(hudType, fraction)
                            } else {
                                // Keep sub-step movement locally. Only cross Binder when the volume step changes.
                                val target = (fraction * maxVol).roundToInt()
                                if (target != appliedVolume) {
                                    volume?.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
                                    appliedVolume = target
                                    gestureHud = GestureHudState(hudType, target.toFloat() / maxVol)
                                }
                            }
                        }
                    } finally {
                        gestureHud = null
                        if (!completedCleanlyWithFingerUp) {
                            if (isLeftSide) {
                                context.findActivity()?.window?.let { win ->
                                    val lp = win.attributes
                                    lp.screenBrightness = initialWindowBrightness
                                    win.attributes = lp
                                }
                            } else if (appliedVolume != initialStreamVolume) {
                                volume?.setStreamVolume(AudioManager.STREAM_MUSIC, initialStreamVolume, 0)
                            }
                        }
                    }
                }
            }
    ) {
        val camera = PlayerCameraCutouts(viewport, cameraRects)
        if (detailsVisible) {
            PlaybackDetailsOverlay(bridge, liveState, camera) {
                interactionTick++
                onOpenSheet(ActivePlayerSheet.NONE)
            }
            return@PlayerViewportLayers
        }
        if (!isExiting && liveState.isListening) {
            // Unmount both the Surface and the animated overlay. The chat panel remains independent.
            ListenOnlyPanel(
                nativeAudio = liveState.stream?.currentQuality?.isAudioOnly == true,
                showAction = !isTouchLocked && liveState.canToggleListening,
                showStatus = !liveState.showPlaybackProgress && liveState.errorMessage == null,
                onRestore = { bridge.setListenOnly(false) }
            )
        }

        // 2. Buffering / Stream Resolving Center Indicator
        if (!isExiting && liveState.showPlaybackProgress) {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = Color.Black.copy(alpha = 0.52f),
                modifier = Modifier.align(Alignment.Center)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    LoadingIndicator(modifier = Modifier.size(26.dp))
                    Text(
                        text = when {
                            liveState.checkingOfflineRoom -> "正在检查开播状态…"
                            liveState.isResolvingStream -> "正在解析多线路直播流…"
                            else -> "缓冲中…"
                        },
                        style = MaterialTheme.typography.labelLarge,
                        color = Color.White
                    )
                }
            }
        }

        // 2b. Explicit Stopped State Center Pill (one-tap resume)
        val isPlaybackActive = liveState.hasPlaybackRequest()
        if (!isExiting && !isTouchLocked &&
            !liveState.isListening &&
            liveState.stream != null &&
            !isPlaybackActive &&
            liveState.errorMessage == null &&
            liveState.roomRetryAtMs == null
        ) {
            Surface(
                onClick = {
                    interactionTick++
                    onTogglePlayStop()
                },
                shape = RoundedCornerShape(22.dp),
                color = Color.Black.copy(alpha = 0.68f),
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.22f)),
                modifier = Modifier.align(Alignment.Center)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.PlayArrow,
                        contentDescription = "播放",
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = "已停止播放，点击恢复",
                        style = MaterialTheme.typography.labelLarge,
                        color = Color.White
                    )
                }
            }
        }

        // 3. Stream Error Recovery Overlay
        val roomRetryAt = liveState.roomRetryAtMs
        val resolveRetryAt = liveState.resolveRetryAtMs
        val unavailable = roomRetryAt != null
        val retryAt = roomRetryAt ?: resolveRetryAt
        val isReplay = liveState.room?.status == LiveStatus.REPLAY
        val isLiveEmpty = unavailable && liveState.room?.status == LiveStatus.LIVE
        val statusText = when {
            unavailable -> liveState.unavailableMessage
                ?: if (isReplay) "当前轮播暂无可播放地址" else "主播当前未开播"
            else -> liveState.errorMessage
        }
        statusText?.let { errMsg ->
            var allowRetry by remember(retryAt) { mutableStateOf(retryAt == null) }
            LaunchedEffect(retryAt) {
                if (retryAt != null) {
                    delay((retryAt - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L))
                    allowRetry = true
                } else {
                    allowRetry = true
                }
            }
            val tint = if (unavailable) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = Color.Black.copy(alpha = 0.80f),
                border = BorderStroke(1.dp, tint.copy(alpha = 0.6f)),
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(20.dp)
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = if (unavailable) Icons.Filled.Info else Icons.Filled.ErrorOutline,
                        contentDescription = null,
                        tint = tint,
                        modifier = Modifier.size(28.dp)
                    )
                    Text(
                        text = errMsg,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (!isTouchLocked) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = onReload,
                            enabled = allowRetry,
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                        ) {
                            Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(
                                when {
                                    !allowRetry -> "稍后可刷新"
                                    !unavailable -> "重试连接"
                                    isReplay || isLiveEmpty -> "刷新播放状态"
                                    else -> "刷新开播状态"
                                }
                            )
                        }
                        if (liveState.isListening) {
                            FilledTonalButton(onClick = { bridge.setListenOnly(false) }) { Text("恢复画面") }
                        } else if (!unavailable && !liveState.roomDetailFailed && !liveState.isResolveError && liveState.resolveRetryAtMs == null && liveState.decodeMode == DecodeMode.HARDWARE_DEFAULT) {
                            FilledTonalButton(
                                onClick = onToggleDecodeMode,
                                shape = RoundedCornerShape(12.dp),
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                            ) {
                                Text("切换软解重试")
                            }
                        }
                    }
                }
            }
        }

        // 4. Floating Brightness / Volume Gesture HUD
        AnimatedVisibility(
            visible = gestureHudVisible,
            enter = fadeIn(tween(120)),
            exit = fadeOut(tween(220)),
            modifier = Modifier.align(Alignment.Center)
        ) {
            gestureHud?.let { hud ->
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = Color.Black.copy(alpha = 0.72f),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.16f))
                ) {
                    Column(
                        modifier = Modifier
                            .width(172.dp)
                            .padding(horizontal = 18.dp, vertical = 14.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            val icon = when {
                                hud.type == GestureHudType.BRIGHTNESS -> Icons.Filled.BrightnessHigh
                                hud.fraction <= 0.01f -> Icons.AutoMirrored.Filled.VolumeOff
                                else -> Icons.AutoMirrored.Filled.VolumeUp
                            }
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(20.dp)
                            )
                            Text(
                                text = "${if (hud.type == GestureHudType.BRIGHTNESS) "屏幕亮度" else "媒体音量"} ${(hud.fraction * 100).roundToInt()}%",
                                style = MaterialTheme.typography.labelLarge,
                                color = Color.White,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        LinearProgressIndicator(
                            progress = { hud.fraction.coerceIn(0f, 1f) },
                            color = MaterialTheme.colorScheme.primary,
                            trackColor = Color.White.copy(alpha = 0.22f),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(99.dp))
                        )
                    }
                }
            }
        }

        // 5. Persistent Recording Pill Indicator in Top-Right even when controls auto-hide
        val recState = liveState.recordingState
        if ((!controlsVisible || isTouchLocked) && recState is RecordingState.Recording) {
            RecordingStatusPill(
                recordingState = recState,
                onClick = {
                    controlsVisible = true
                    interactionTick++
                },
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(12.dp)
                    .avoidCamera(camera, Alignment.TopEnd, 12.dp, 12.dp)
            )
        }

        // 5b. Subtle Floating Stall Auto-Refresh Recovery Pill Badge near Top-Center
        var lastStallNoticeText by remember { mutableStateOf("") }
        if (liveState.stallRecoveryNotice != null) {
            lastStallNoticeText = liveState.stallRecoveryNotice
        }
        AnimatedVisibility(
            visible = !isExiting && liveState.stallRecoveryNotice != null && liveState.errorMessage == null,
            enter = slideInVertically { -it / 2 } + fadeIn(tween(180)),
            exit = slideOutVertically { -it / 2 } + fadeOut(tween(240)),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(
                    top = if (controlsVisible && !isTouchLocked) {
                        if (isFullscreen) 56.dp else 76.dp
                    } else {
                        12.dp
                    },
                    start = 16.dp,
                    end = 16.dp
                )
        ) {
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = Color.Black.copy(alpha = 0.72f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.68f))
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(15.dp)
                    )
                    Text(
                        text = liveState.stallRecoveryNotice ?: lastStallNoticeText,
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.White,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        // Lock immediately hides the controls. A tap or Back reveals just the unlock icon.
        if (controlsVisible) {
            IconButton(
                onClick = {
                    controlsVisible = isTouchLocked
                    onTouchLockChanged(!isTouchLocked)
                    interactionTick++
                },
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 10.dp)
                    .avoidCamera(camera, Alignment.CenterEnd, 10.dp, 0.dp, initialHeight = 48.dp)
                    .size(48.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .background(Color.Black.copy(alpha = 0.62f), CircleShape)
                        .border(1.dp, Color.White.copy(alpha = 0.25f), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (isTouchLocked) Icons.Filled.Lock else Icons.Filled.LockOpen,
                        contentDescription = if (isTouchLocked) "点击解锁屏幕" else "锁屏防误触",
                        tint = Color.White,
                        modifier = Modifier.size(19.dp)
                    )
                }
            }
        }
        // Remove touch targets synchronously, including during their normal exit animations.
        if (isTouchLocked) return@PlayerViewportLayers
        val canRestoreZoom = !isExiting && !liveState.isListening && liveState.errorMessage == null
        // In very short viewports the floating chip would overlap the telemetry row.
        val inlineRestore = canRestoreZoom && zoom.zoomed && !zoom.inProgress && controlsVisible &&
            maxHeight < (188f + 22f * density.fontScale).dp
        if (canRestoreZoom) VideoZoomControls(zoom, controlsVisible, inlineRestore)

        // 7. Top Overlay Bar (hidden when touch-locked; unmounts BoundStreamTelemetryPill for 0.0 recomps/sec)
        AnimatedVisibility(
            visible = controlsVisible,
            enter = slideInVertically { -it / 2 } + fadeIn(),
            exit = slideOutVertically { -it / 2 } + fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color.Black.copy(alpha = 0.80f), Color.Transparent)
                        )
                    )
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            start = 8.dp,
                            end = 8.dp,
                            top = if (isFullscreen) 8.dp else 6.dp,
                            bottom = if (isFullscreen) 8.dp else 2.dp
                        )
                        .avoidCamera(
                            camera, Alignment.TopCenter, 8.dp, if (isFullscreen) 8.dp else 6.dp,
                            fullRow = true, initialHeight = 48.dp
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "返回",
                            tint = Color.White
                        )
                    }

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = room.title.ifBlank { "${room.streamerName} 的直播间" },
                            style = MaterialTheme.typography.titleSmall,
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "${room.platform.shortName} · ${room.streamerName} · 🔥 ${liveState.effectiveViewerText}",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White.copy(alpha = 0.78f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    // Fullscreen: 5s-average real bitrate & network speed pill on the same row
                    if (isFullscreen) {
                        BoundStreamTelemetryPill(
                            bridge = bridge,
                            onOpenDetails = { onOpenSheet(ActivePlayerSheet.DETAILS) },
                            detailsEnabled = liveState.canShowPlaybackDetails,
                            playbackRequested = liveState.hasPlaybackRequest(),
                            compact = false
                        )
                    }

                    if (!liveState.isListening) {
                        // Active Decoder Pill (硬解 vs 软解 + codec name)
                        val isSoftware = liveState.isSoftwareDecodingActive || liveState.decodeMode == DecodeMode.SOFTWARE_ONLY
                        val decoderAccent = if (isSoftware) Color(0xFFFFB74D) else Color(0xFF2EE59D)
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = Color.Black.copy(alpha = 0.55f),
                            border = BorderStroke(1.dp, decoderAccent.copy(alpha = 0.75f)),
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .clickable {
                                    interactionTick++
                                    onToggleDecodeMode()
                                }
                        ) {
                            Text(
                                text = liveState.decoderBadgeLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = decoderAccent,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                            )
                        }
                    }

                    if (liveState.stream?.currentQuality?.isAudioOnly != true) {
                        // Live Recording Button (● 录像 -> pulsing ● 01:24 · 18.4 MB)
                        RecordingStatusPill(
                            recordingState = liveState.recordingState,
                            onClick = {
                                interactionTick++
                                onToggleRecording()
                            }
                        )
                    }

                    if (liveState.canEnterPiP) {
                        // PiP Button
                        IconButton(
                            onClick = {
                                interactionTick++
                                onEnterPiP()
                            },
                            modifier = Modifier.size(34.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.PictureInPictureAlt,
                                contentDescription = "开启画中画",
                                tint = Color.White,
                                modifier = Modifier.size(19.dp)
                            )
                        }
                    }

                    // Fullscreen Live Clock (HH:mm)
                    if (isFullscreen) {
                        PlayerClock(compact = false)
                    }
                }

                // Portrait / 2-Pane: compact telemetry row right under 硬解 / 录像 so room title stays spacious on 360dp phones
                if (!isFullscreen) {
                    Row(
                        modifier = Modifier
                            .align(Alignment.End)
                            .padding(start = 12.dp, end = 12.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        BoundStreamTelemetryPill(
                            bridge = bridge,
                            onOpenDetails = { onOpenSheet(ActivePlayerSheet.DETAILS) },
                            detailsEnabled = liveState.canShowPlaybackDetails,
                            playbackRequested = liveState.hasPlaybackRequest(),
                            compact = true
                        )
                        PlayerClock(compact = true)
                    }
                }
            }
        }

        // 8. Bottom Overlay Bar & Expressive Sheet Triggers (hidden when touch-locked)
        AnimatedVisibility(
            visible = controlsVisible,
            enter = slideInVertically { it / 2 } + fadeIn(),
            exit = slideOutVertically { it / 2 } + fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.82f))
                        )
                    )
                    .padding(horizontal = 6.dp, vertical = 6.dp)
                    .avoidCamera(camera, Alignment.BottomCenter, 6.dp, 6.dp, fullRow = true, initialHeight = 38.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = {
                        interactionTick++
                        onTogglePlayStop()
                    },
                    enabled = !liveState.checkingOfflineRoom,
                    modifier = Modifier.size(38.dp)
                ) {
                    Icon(
                        imageVector = if (isPlaybackActive) Icons.Filled.Stop else Icons.Filled.PlayArrow,
                        contentDescription = if (isPlaybackActive) "停止" else "播放",
                        tint = Color.White
                    )
                }

                if (inlineRestore) {
                    IconButton(
                        onClick = { zoom.reset(); interactionTick++ },
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(Icons.Filled.ZoomOutMap, contentDescription = "还原画面", tint = Color(0xFF75E6F7))
                    }
                }

                IconButton(
                    onClick = {
                        interactionTick++
                        onReload()
                    },
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = "刷新重连直播流",
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                }

                Row(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (!liveState.isListening) {
                        // Danmaku Quick Toggle ("弹")
                        OverlayControlChip(
                            label = if (danmakuEnabled) "弹 · 开" else "弹 · 关",
                            highlighted = danmakuEnabled,
                            onClick = {
                                interactionTick++
                                onToggleDanmaku()
                            }
                        )
                    }

                    // Quality / Bitrate Chip
                    OverlayControlChip(
                        label = liveState.stream?.currentQuality?.name ?: "原画",
                        onClick = {
                            interactionTick++
                            onOpenSheet(ActivePlayerSheet.QUALITY)
                        }
                    )

                    // CDN Line Chip
                    OverlayControlChip(
                        label = liveState.displayedLine?.name ?: "线路 1",
                        maxWidth = 104.dp,
                        onClick = {
                            interactionTick++
                            onOpenSheet(ActivePlayerSheet.LINE)
                        }
                    )

                    if (!liveState.isListening) {
                        // Decoder Quick Toggle ("硬解/软解")
                        val isSoft = liveState.decodeMode == DecodeMode.SOFTWARE_ONLY || liveState.isSoftwareDecodingActive
                        OverlayControlChip(
                            label = if (isSoft) "软解" else "硬解",
                            onClick = {
                                interactionTick++
                                onToggleDecodeMode()
                            }
                        )
                    }
                }

                // Danmaku Settings Sheet Trigger
                IconButton(
                    onClick = {
                        interactionTick++
                        onOpenSheet(ActivePlayerSheet.DANMAKU)
                    },
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Tune,
                        contentDescription = "弹幕显示区域与透明度设置",
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                }

                // More Sheet Trigger (Aspect Ratio 5 modes + Sleep Timer)
                IconButton(
                    onClick = {
                        interactionTick++
                        onOpenSheet(ActivePlayerSheet.MORE)
                    },
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.MoreVert,
                        contentDescription = "更多播放设置、只听声音与定时关闭",
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                }

                // Fullscreen Toggle Button
                IconButton(
                    onClick = onToggleFullscreen,
                    modifier = Modifier.size(38.dp)
                ) {
                    Icon(
                        imageVector = if (isFullscreen) Icons.Filled.FullscreenExit else Icons.Filled.Fullscreen,
                        contentDescription = if (isFullscreen) "退出全屏" else "全屏播放",
                        tint = Color.White
                    )
                }
            }
        }
    }
}

/**
 * Leaf composable subscribing to 5-second rolling-average stream telemetry ONLY while top player
 * chrome is visible. Unmounted when controls auto-hide or in PiP -> 0.0 recompositions/sec!
 */
@Composable
private fun BoundStreamTelemetryPill(
    bridge: StreamUiBridge,
    onOpenDetails: () -> Unit,
    detailsEnabled: Boolean,
    playbackRequested: Boolean,
    compact: Boolean,
    modifier: Modifier = Modifier
) {
    val telemetry by bridge.streamTelemetry.collectAsState()
    val hasActiveSample = detailsEnabled && playbackRequested &&
        (telemetry.hasSample || telemetry.mediaBitrateBps > 0L || telemetry.networkBytesPerSec > 0L)

    val label = when {
        hasActiveSample -> UiFormatters.formatStreamTelemetryLabel(
            mediaBitrateBps = telemetry.mediaBitrateBps,
            networkBytesPerSec = telemetry.networkBytesPerSec
        )
        !playbackRequested || !detailsEnabled -> "码率 -- · 网速 --"
        else -> "测速中..."
    }

    val cyanAccent = Color(0xFF4DD0E1)
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = Color.Black.copy(alpha = 0.55f),
        border = BorderStroke(
            width = 1.dp,
            color = if (hasActiveSample) cyanAccent.copy(alpha = 0.62f) else Color.White.copy(alpha = 0.28f)
        ),
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .clickable(enabled = detailsEnabled, onClickLabel = "查看播放详细信息", onClick = onOpenDetails)
    ) {
        Row(
            modifier = Modifier.padding(
                horizontal = if (compact) 8.dp else 9.dp,
                vertical = if (compact) 2.5.dp else 4.dp
            ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(5.dp)
                    .clip(CircleShape)
                    .background(if (hasActiveSample) cyanAccent else Color.White.copy(alpha = 0.48f))
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = Color.White.copy(alpha = 0.94f),
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

@Composable
private fun OverlayControlChip(
    label: String,
    highlighted: Boolean = false,
    maxWidth: androidx.compose.ui.unit.Dp = 96.dp,
    onClick: () -> Unit
) {
    val borderColor = if (highlighted) {
        MaterialTheme.colorScheme.primary.copy(alpha = 0.85f)
    } else {
        Color.White.copy(alpha = 0.28f)
    }
    val bgColor = if (highlighted) {
        MaterialTheme.colorScheme.primary.copy(alpha = 0.30f)
    } else {
        Color.Black.copy(alpha = 0.48f)
    }
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = bgColor,
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier
            .widthIn(max = maxWidth)
            .clip(RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = Color.White,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp)
        )
    }
}

@Composable
private fun ListenOnlyPanel(
    nativeAudio: Boolean,
    showAction: Boolean,
    showStatus: Boolean,
    onRestore: () -> Unit
) {
    val tint = MaterialTheme.colorScheme.primary
    Box(
        Modifier.fillMaxSize().background(
            Brush.verticalGradient(listOf(tint.copy(alpha = 0.22f), Color.Transparent))
        ),
        contentAlignment = Alignment.Center
    ) {
        if (showStatus) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Filled.Headphones, null, Modifier.size(22.dp), tint = Color.White)
                    Text(
                        if (nativeAudio) "只听声音 · 独立音频" else "只听声音 · 原线路",
                        color = Color.White,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                if (showAction) {
                    FilledTonalButton(onClick = onRestore, shape = RoundedCornerShape(16.dp)) {
                        Text("恢复画面")
                    }
                }
            }
        }
    }
}

@Composable
private fun RecordingStatusPill(
    recordingState: RecordingState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isRecording = recordingState is RecordingState.Recording
    val dotAlpha = if (isRecording) {
        rememberInfiniteTransition(label = "recPulse").animateFloat(
            initialValue = 1f,
            targetValue = 0.22f,
            animationSpec = infiniteRepeatable(animation = tween(650), repeatMode = RepeatMode.Reverse),
            label = "recDotAlpha"
        )
    } else null

    val redColor = Color(0xFFFF4D4F)
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (isRecording) redColor.copy(alpha = 0.25f) else Color.Black.copy(alpha = 0.52f),
        border = BorderStroke(
            width = 1.dp,
            color = if (isRecording) redColor else Color.White.copy(alpha = 0.30f)
        ),
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(
                imageVector = if (isRecording) Icons.Filled.StopCircle else Icons.Filled.FiberManualRecord,
                contentDescription = null,
                tint = redColor,
                modifier = Modifier
                    .size(13.dp)
                    .graphicsLayer { alpha = dotAlpha?.value ?: 1f }
            )
            val text = if (recordingState is RecordingState.Recording) {
                "${UiFormatters.formatDurationClock(recordingState.durationSec)} · ${UiFormatters.formatByteSize(recordingState.bytesWritten)}"
            } else {
                "录像"
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelSmall,
                color = Color.White,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
private fun StreamerInfoHeaderBar(
    room: LiveRoom,
    viewerText: String,
    danmakuConnected: Boolean?,
    isFollowed: Boolean,
    isPinned: Boolean,
    onToggleFollow: () -> Unit,
    onTogglePin: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            PlatformAsyncImage(
                url = room.streamerAvatar,
                contentDescription = room.streamerName,
                platform = room.platform,
                widthPx = 140,
                heightPx = 140,
                fallbackText = room.streamerName,
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .border(1.5.dp, room.platform.adaptiveBrandColor(), CircleShape)
            )

            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = room.streamerName.ifBlank { "房间 #${room.roomId}" },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    PlatformBrandPill(platform = room.platform)
                    if (danmakuConnected != null || room.status != LiveStatus.LIVE) {
                        LiveStatusBadge(status = room.status, isPinned = isPinned)
                    }
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    text = buildString {
                        append("房间 #")
                        append(room.roomId)
                        if (room.areaName.isNotBlank()) {
                            append(" · ")
                            append(room.areaName)
                        }
                        if (danmakuConnected != null) {
                            append(" · 人气 ")
                            append(viewerText)
                            append(if (danmakuConnected) " · 弹幕已连接" else " · 弹幕连接中")
                        }
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (isFollowed) {
                IconButton(
                    onClick = onTogglePin,
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(
                        imageVector = if (isPinned) Icons.Filled.PushPin else Icons.Outlined.PushPin,
                        contentDescription = if (isPinned) "取消置顶" else "置顶主播",
                        tint = if (isPinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            val followSolidBrand = room.platform.brandColor()
            val onFollowSolidBrand = followSolidBrand.onBrandContentColor()
            Button(
                onClick = onToggleFollow,
                shape = RoundedCornerShape(14.dp),
                colors = if (isFollowed) {
                    ButtonDefaults.filledTonalButtonColors()
                } else {
                    ButtonDefaults.buttonColors(
                        containerColor = followSolidBrand,
                        contentColor = onFollowSolidBrand
                    )
                },
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Icon(
                    imageVector = if (isFollowed) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                    contentDescription = null,
                    tint = if (isFollowed) MaterialTheme.colorScheme.primary else onFollowSolidBrand,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = if (isFollowed) "已关注" else "关注",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (isFollowed) MaterialTheme.colorScheme.onSecondaryContainer else onFollowSolidBrand
                )
            }
        }
    }
}

/**
 * Leaf composable owning all live chat `StateFlow` collection, auto-scroll, and unread counter state.
 * Mounted ONLY in 2-pane (`isWideWindow`) and portrait branches so Fullscreen & PiP have 0 chat subscriptions!
 */
@Composable
private fun BoundLiveChatPanel(
    platform: Platform,
    roomId: String,
    bridge: StreamUiBridge,
    danmakuConnected: Boolean?,
    modifier: Modifier = Modifier
) {
    if (danmakuConnected == null) {
        Box(
            modifier = modifier.navigationBarsPadding().padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                "暂无实时弹幕",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall
            )
        }
        return
    }
    var selectedMessage by remember(platform, roomId) { mutableStateOf<DanmakuMessage?>(null) }
    selectedMessage?.let { message ->
        DanmakuFilterSheet(bridge, platform, message) { selectedMessage = null }
    }
    val messages by bridge.liveChatMessages.collectAsState()
    val currentMessages = rememberUpdatedState(messages)

    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val isUserDragging by listState.interactionSource.collectIsDraggedAsState()

    var unreadAfter by remember(platform, roomId) { mutableStateOf<Long?>(null) }
    var isPinnedToBottom by remember(platform, roomId) { mutableStateOf(true) }
    var hasActiveUserScrollGesture by remember(platform, roomId) { mutableStateOf(false) }
    var isProgrammaticScrollToBottom by remember(platform, roomId) { mutableStateOf(false) }
    var programmaticScrollJob by remember(platform, roomId) { mutableStateOf<Job?>(null) }
    var lastObservedTailId by remember(platform, roomId) { mutableStateOf<Long?>(null) }

    val isNearChatBottom by remember {
        derivedStateOf {
            val layout = listState.layoutInfo
            val total = layout.totalItemsCount
            val lastVisible = layout.visibleItemsInfo.lastOrNull()?.index ?: 0
            ChatAutoScrollLogic.isNearBottom(
                lastVisibleIndex = lastVisible,
                totalItemsCount = total
            )
        }
    }

    // Distinguish genuine human finger drag + coasting fling from programmatic scrollToItem/animateScrollToItem
    LaunchedEffect(isUserDragging) {
        if (isUserDragging) {
            programmaticScrollJob?.cancel()
            programmaticScrollJob = null
            isProgrammaticScrollToBottom = false
            hasActiveUserScrollGesture = true
        } else if (!listState.isScrollInProgress) {
            hasActiveUserScrollGesture = false
        }
    }

    LaunchedEffect(listState.isScrollInProgress, isUserDragging) {
        if (!listState.isScrollInProgress && !isUserDragging) {
            hasActiveUserScrollGesture = false
            if (isPinnedToBottom && !isProgrammaticScrollToBottom && currentMessages.value.isNotEmpty()) {
                val targetIdx = currentMessages.value.lastIndex
                val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
                if (lastVisible < targetIdx) {
                    listState.animateScrollToItem(targetIdx)
                }
            }
        }
    }

    LaunchedEffect(isNearChatBottom, isUserDragging, hasActiveUserScrollGesture, isProgrammaticScrollToBottom) {
        val nextPinned = ChatAutoScrollLogic.computeNextPinState(
            currentlyPinned = isPinnedToBottom,
            isNearBottom = isNearChatBottom,
            isUserDragging = isUserDragging,
            hasActiveUserScrollGesture = hasActiveUserScrollGesture,
            isProgrammaticScrollToBottom = isProgrammaticScrollToBottom
        )
        if (isPinnedToBottom && !nextPinned) unreadAfter = currentMessages.value.lastOrNull()?.id
        isPinnedToBottom = nextPinned
        if (nextPinned) unreadAfter = null
    }

    val latestMessageId = messages.lastOrNull()?.id
    LaunchedEffect(latestMessageId) {
        if (latestMessageId == null) {
            lastObservedTailId = null
            unreadAfter = null
            isPinnedToBottom = true
            return@LaunchedEffect
        }
        val prevTailId = lastObservedTailId
        if (prevTailId == latestMessageId) return@LaunchedEffect
        lastObservedTailId = latestMessageId
        val newlyArrivedCount = ChatAutoScrollLogic.countAfter(messages, prevTailId)

        if (isPinnedToBottom) {
            unreadAfter = null
            if (!isProgrammaticScrollToBottom && !isUserDragging) {
                if (newlyArrivedCount == 1 && isNearChatBottom) {
                    listState.animateScrollToItem(messages.lastIndex)
                } else {
                    listState.scrollToItem(messages.lastIndex)
                }
            }
        }
    }

    LiveChatPanel(
        messages = messages,
        onMessageAction = { selectedMessage = it },
        listState = listState,
        isPinnedToBottom = isPinnedToBottom,
        unreadCount = ChatAutoScrollLogic.countAfter(messages, unreadAfter),
        danmakuConnected = danmakuConnected,
        onScrollToBottom = {
            programmaticScrollJob?.cancel()
            hasActiveUserScrollGesture = false
            isPinnedToBottom = true
            unreadAfter = null
            if (currentMessages.value.isNotEmpty()) {
                isProgrammaticScrollToBottom = true
                programmaticScrollJob = scope.launch {
                    try {
                        val initialTarget = currentMessages.value.lastIndex
                        if (initialTarget >= 0) {
                            val currentLastVisible =
                                listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                            ChatAutoScrollLogic.computePreJumpIndex(
                                targetLastIndex = initialTarget,
                                currentLastVisibleIndex = currentLastVisible
                            )?.let { preJumpIdx ->
                                listState.scrollToItem(preJumpIdx)
                            }
                            val animTarget = currentMessages.value.lastIndex
                            if (animTarget >= 0) {
                                listState.animateScrollToItem(animTarget)
                            }
                            // Catch any new danmaku that arrived while animateScrollToItem was in flight
                            val finalTarget = currentMessages.value.lastIndex
                            if (finalTarget >= 0) {
                                val settledLastVisible =
                                    listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
                                if (settledLastVisible < finalTarget) {
                                    listState.scrollToItem(finalTarget)
                                }
                            }
                        }
                        isPinnedToBottom = true
                        unreadAfter = null
                    } finally {
                        isProgrammaticScrollToBottom = false
                    }
                }
            }
        },
        modifier = modifier.navigationBarsPadding()
    )
}

/**
 * Ring-buffered smooth Live Chat Panel supporting regular danmaku, SuperChat cards,
 * auto-scrolling at bottom, and a floating "↓ 回到底部" pill whenever scrolled up.
 */
@Composable
private fun LiveChatPanel(
    messages: List<DanmakuMessage>,
    onMessageAction: (DanmakuMessage) -> Unit,
    listState: androidx.compose.foundation.lazy.LazyListState,
    isPinnedToBottom: Boolean,
    unreadCount: Int,
    danmakuConnected: Boolean,
    onScrollToBottom: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isDark = LocalIsDarkTheme.current

    Box(
        modifier = modifier
            .background(MaterialTheme.colorScheme.background)
    ) {
        if (messages.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (danmakuConnected) "弹幕通道已就绪，等待实时弹幕..." else "正在接入实时弹幕服务器...",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(
                    items = messages,
                    key = { "${it.id}_${it.timestampMs}" }
                ) { msg ->
                    Box(
                        Modifier.fillMaxWidth()
                            .pointerInput(msg) { detectTapGestures(onLongPress = { onMessageAction(msg) }) }
                            .semantics(mergeDescendants = true) {
                                onLongClick("设置弹幕屏蔽") {
                                    onMessageAction(msg)
                                    true
                                }
                            }
                    ) {
                        when (msg.type) {
                            DanmakuType.SUPER_CHAT -> SuperChatMessageCard(msg = msg)
                            DanmakuType.SYSTEM -> {
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainer
                                ) {
                                    Text(
                                        text = msg.content,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.secondary,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                    )
                                }
                            }
                            else -> {
                                val textColor = UiFormatters.readableDanmakuColor(
                                    colorRgb = msg.colorRgb,
                                    isDarkSurface = isDark
                                )
                                Text(
                                    text = buildAnnotatedString {
                                        if (msg.userName.isNotBlank()) {
                                            withStyle(
                                                SpanStyle(
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    fontWeight = FontWeight.SemiBold
                                                )
                                            ) {
                                                append(msg.userName)
                                                append(": ")
                                            }
                                        }
                                        withStyle(
                                            SpanStyle(
                                                color = textColor,
                                                fontWeight = FontWeight.Normal
                                            )
                                        ) {
                                            append(msg.content)
                                        }
                                    },
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            }
                        }
                    }
                }
            }
        }

        // Floating "↓ 回到底部" Pill whenever user scrolls up / unpins auto-scroll
        AnimatedVisibility(
            visible = ChatAutoScrollLogic.shouldShowScrollToBottomPill(
                messageCount = messages.size,
                isPinnedToBottom = isPinnedToBottom,
                unreadCount = unreadCount
            ),
            enter = slideInVertically { it } + fadeIn(),
            exit = slideOutVertically { it } + fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 14.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = MaterialTheme.colorScheme.primary,
                shadowElevation = 6.dp,
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .clickable(onClick = onScrollToBottom)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.ArrowDownward,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(15.dp)
                    )
                    Text(
                        text = ChatAutoScrollLogic.formatScrollToBottomPillLabel(unreadCount),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onPrimary,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

@Composable
private fun SuperChatMessageCard(msg: DanmakuMessage) {
    val accent = Color(0xFFFF7043)
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = accent.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.65f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = msg.userName.ifBlank { "醒目留言" },
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = accent
                ) {
                    Text(
                        text = msg.priceText?.ifBlank { "SC" } ?: "SC",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                    )
                }
            }
            Text(
                text = msg.content,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}
