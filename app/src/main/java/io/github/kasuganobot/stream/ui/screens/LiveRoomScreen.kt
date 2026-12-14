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
import androidx.compose.animation.SharedTransitionScope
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
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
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
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PictureInPictureAlt
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Refresh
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
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.kasuganobot.stream.core.model.DanmakuMessage
import io.github.kasuganobot.stream.core.model.DanmakuType
import io.github.kasuganobot.stream.core.model.DecodeMode
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.RecordingState
import io.github.kasuganobot.stream.ui.LiveRoomUiState
import io.github.kasuganobot.stream.ui.StreamUiBridge
import io.github.kasuganobot.stream.ui.components.LiveStatusBadge
import io.github.kasuganobot.stream.ui.components.PlatformAsyncImage
import io.github.kasuganobot.stream.ui.components.PlatformBrandPill
import io.github.kasuganobot.stream.ui.components.UiFormatters
import io.github.kasuganobot.stream.ui.theme.ExpressiveMotionSpecs
import io.github.kasuganobot.stream.ui.theme.LocalIsDarkTheme
import io.github.kasuganobot.stream.ui.theme.brandColor
import io.github.kasuganobot.stream.ui.theme.findActivity
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private const val CHAT_RING_BUFFER_CAPACITY = 300

private enum class ActivePlayerSheet {
    NONE,
    QUALITY,
    LINE,
    DANMAKU,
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

@OptIn(ExperimentalAnimationApi::class)
@Composable
fun LiveRoomScreen(
    platform: Platform,
    roomId: String,
    bridge: StreamUiBridge,
    onNavigateBack: () -> Unit,
    onFullscreenChanged: (Boolean) -> Unit = {},
    sharedTransitionScope: SharedTransitionScope? = null,
    animatedVisibilityScope: AnimatedVisibilityScope? = null
) {
    val context = LocalContext.current
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current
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
        val activeKey = liveState.room?.uniqueKey ?: currentRoomKey
        followedRooms.firstOrNull { it.uniqueKey == activeKey || (it.platform == platform && it.roomId == roomId) }
    }
    val isFollowed = followedEntry != null
    val isPinned = followedEntry?.isPinned == true

    // Final lifecycle safety net: when NavBackStackEntry is popped & destroyed (not a config change), ensure room session closes
    DisposableEffect(lifecycleOwner, platform, roomId) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_DESTROY) {
                val activity = context.findActivity()
                if (activity?.isChangingConfigurations != true) {
                    val active = bridge.liveRoomState.value.room
                    if (active != null &&
                        active.platform == platform &&
                        (active.roomId == roomId || active.realRoomId == roomId)
                    ) {
                        bridge.closeLiveRoom()
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    // Ensure bridge opens the target room if not already opened (and not currently exiting)
    LaunchedEffect(platform, roomId) {
        if (!isExitingRoom && !isTransitionExiting) {
            val opened = liveState.room
            if (opened == null || opened.platform != platform || (opened.roomId != roomId && opened.realRoomId != roomId)) {
                bridge.openLiveRoom(platform = platform, roomId = roomId)
            }
        }
    }

    // Seamless reparentable video + 120Hz danmaku slot across Portrait <-> Fullscreen <-> 2-Pane <-> PiP
    // (zero TextureView surface destruction, zero black flash, zero flying danmaku reset!)
    val movableVideoAndDanmaku = remember(platform, roomId, bridge) {
        movableContentOf<Modifier> { mod ->
            bridge.videoAndDanmakuContent(mod)
        }
    }

    // Recording saved/failed feedback toast
    LaunchedEffect(liveState.recordingState) {
        when (val rec = liveState.recordingState) {
            is RecordingState.Saved -> {
                Toast.makeText(
                    context,
                    "直播录像已保存：${rec.item.fileName} (${UiFormatters.formatByteSize(rec.item.sizeBytes)})",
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

    var isFullscreen by rememberSaveable { mutableStateOf(false) }
    var activeSheet by remember { mutableStateOf(ActivePlayerSheet.NONE) }
    var isPlayerChromeIdle by remember { mutableStateOf(false) }

    val isCinemaVideoOnly = !hidePlayerForExit &&
        liveState.isPlaying &&
        !liveState.isBuffering &&
        liveState.errorMessage == null &&
        (liveState.isInPictureInPicture ||
            (isFullscreen && isPlayerChromeIdle && activeSheet == ActivePlayerSheet.NONE))

    LaunchedEffect(bridge, isCinemaVideoOnly) {
        bridge.setCinemaVideoOnlyState(isCinemaVideoOnly)
    }

    fun updateFullscreenMode(targetFullscreen: Boolean) {
        isFullscreen = targetFullscreen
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

    val roomForShareKey = liveState.room?.uniqueKey ?: currentRoomKey
    val sharedVideoModifier = if (!hidePlayerForExit && sharedTransitionScope != null && animatedVisibilityScope != null) {
        with(sharedTransitionScope) {
            Modifier.sharedBounds(
                sharedContentState = rememberSharedContentState(key = "room-container-$roomForShareKey"),
                animatedVisibilityScope = animatedVisibilityScope,
                boundsTransform = { _, _ -> ExpressiveMotionSpecs.bouncySpatialSpring() }
            )
        }
    } else {
        Modifier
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
        val isWideWindow = maxWidth >= 680.dp

        if (isFullscreen) {
            // Fullscreen Cinema Player (0 chat subscriptions & 0 chat recompositions/sec!)
            PlayerViewportWithGesturesAndChrome(
                room = displayRoom,
                liveState = liveState,
                danmakuEnabled = preferences.danmakuConfig.enabled,
                isFullscreen = true,
                isExiting = hidePlayerForExit,
                activeSheet = activeSheet,
                videoAndDanmakuContent = movableVideoAndDanmaku,
                onChromeIdleChanged = { isPlayerChromeIdle = it },
                onVideoBoundsChanged = { bridge.updateVideoBoundsInWindow(it) },
                onBack = { updateFullscreenMode(false) },
                onTogglePlayPause = { bridge.togglePlayPause() },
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
                modifier = Modifier
                    .fillMaxSize()
                    .then(sharedVideoModifier)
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
                        danmakuEnabled = preferences.danmakuConfig.enabled,
                        isFullscreen = false,
                        isExiting = hidePlayerForExit,
                        activeSheet = activeSheet,
                        videoAndDanmakuContent = movableVideoAndDanmaku,
                        onChromeIdleChanged = { isPlayerChromeIdle = it },
                        onVideoBoundsChanged = { bridge.updateVideoBoundsInWindow(it) },
                        onBack = { exitLiveRoom() },
                        onTogglePlayPause = { bridge.togglePlayPause() },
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
                            .then(sharedVideoModifier)
                    )

                    StreamerInfoHeaderBar(
                        room = displayRoom,
                        viewerText = liveState.effectiveViewerText,
                        danmakuConnected = liveState.danmakuConnected,
                        isFollowed = isFollowed,
                        isPinned = isPinned,
                        onToggleFollow = { bridge.toggleFollow(displayRoom) },
                        onTogglePin = { bridge.togglePinRoom(displayRoom.platform, displayRoom.roomId) }
                    )
                }

                VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

                BoundLiveChatPanel(
                    platform = platform,
                    roomId = roomId,
                    bridge = bridge,
                    fallbackMessages = liveState.chatMessages,
                    danmakuConnected = liveState.danmakuConnected,
                    modifier = Modifier
                        .weight(0.35f)
                        .fillMaxHeight()
                )
            }
        } else {
            // Phone / Compact Portrait Layout: 16:9 Top Video + Streamer Bar + Leaf BoundLiveChatPanel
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
                        danmakuEnabled = preferences.danmakuConfig.enabled,
                        isFullscreen = false,
                        isExiting = hidePlayerForExit,
                        activeSheet = activeSheet,
                        videoAndDanmakuContent = movableVideoAndDanmaku,
                        onChromeIdleChanged = { isPlayerChromeIdle = it },
                        onVideoBoundsChanged = { bridge.updateVideoBoundsInWindow(it) },
                        onBack = { exitLiveRoom() },
                        onTogglePlayPause = { bridge.togglePlayPause() },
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
                            .aspectRatio(16f / 9f)
                            .then(sharedVideoModifier)
                    )
                }

                StreamerInfoHeaderBar(
                    room = displayRoom,
                    viewerText = liveState.effectiveViewerText,
                    danmakuConnected = liveState.danmakuConnected,
                    isFollowed = isFollowed,
                    isPinned = isPinned,
                    onToggleFollow = { bridge.toggleFollow(displayRoom) },
                    onTogglePin = { bridge.togglePinRoom(displayRoom.platform, displayRoom.roomId) }
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

                BoundLiveChatPanel(
                    platform = platform,
                    roomId = roomId,
                    bridge = bridge,
                    fallbackMessages = liveState.chatMessages,
                    danmakuConnected = liveState.danmakuConnected,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                )
            }
        }
    }

    // Expressive Bottom Sheets
    when (activeSheet) {
        ActivePlayerSheet.NONE -> Unit
        ActivePlayerSheet.QUALITY -> {
            QualitySelectorSheet(
                stream = liveState.stream,
                onSelectQuality = { bridge.selectQuality(it) },
                onDismiss = { activeSheet = ActivePlayerSheet.NONE }
            )
        }
        ActivePlayerSheet.LINE -> {
            LineSelectorSheet(
                stream = liveState.stream,
                onSelectLine = { bridge.selectLine(it) },
                onDismiss = { activeSheet = ActivePlayerSheet.NONE }
            )
        }
        ActivePlayerSheet.DANMAKU -> {
            DanmakuConfigSheet(
                config = preferences.danmakuConfig,
                onUpdateConfig = { transform -> bridge.updateDanmakuConfig(transform) },
                onDismiss = { activeSheet = ActivePlayerSheet.NONE }
            )
        }
        ActivePlayerSheet.MORE -> {
            PlayerMoreSheet(
                liveState = liveState,
                onSelectAspectMode = { bridge.setAspectMode(it) },
                onSelectDecodeMode = { mode ->
                    bridge.setDecodeMode(mode)
                    bridge.updatePreferences { it.copy(decodeMode = mode) }
                },
                onSetSleepTimer = { mins -> bridge.setSleepTimer(mins) },
                onDismiss = { activeSheet = ActivePlayerSheet.NONE }
            )
        }
    }
}

@Composable
private fun PlayerViewportWithGesturesAndChrome(
    room: LiveRoom,
    liveState: LiveRoomUiState,
    danmakuEnabled: Boolean,
    isFullscreen: Boolean,
    isExiting: Boolean = false,
    activeSheet: ActivePlayerSheet,
    videoAndDanmakuContent: @Composable (Modifier) -> Unit,
    onChromeIdleChanged: (Boolean) -> Unit = {},
    onVideoBoundsChanged: (Rect) -> Unit = {},
    onBack: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onReload: () -> Unit,
    onToggleDanmaku: () -> Unit,
    onToggleDecodeMode: () -> Unit,
    onToggleRecording: () -> Unit,
    onEnterPiP: () -> Unit,
    onOpenSheet: (ActivePlayerSheet) -> Unit,
    onToggleFullscreen: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val audioManager = remember(context) {
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }

    var controlsVisible by remember { mutableStateOf(true) }
    var isTouchLocked by remember { mutableStateOf(false) }
    var interactionTick by remember { mutableIntStateOf(0) }
    var gestureHud by remember { mutableStateOf<GestureHudState?>(null) }
    var dragBrightness by remember { mutableFloatStateOf(0.55f) }
    var dragVolumeFraction by remember { mutableFloatStateOf(0.5f) }

    val isChromeIdle = !controlsVisible && gestureHud == null
    LaunchedEffect(isChromeIdle) {
        onChromeIdleChanged(isChromeIdle)
    }

    // Live HH:mm Clock for Fullscreen Top Overlay
    var currentClockText by remember {
        mutableStateOf(SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date()))
    }
    LaunchedEffect(isFullscreen) {
        while (isFullscreen) {
            currentClockText = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
            delay(15_000L)
        }
    }

    // Auto-hide player controls after 4.5s when playing & no sheet open
    LaunchedEffect(controlsVisible, interactionTick, liveState.isPlaying, activeSheet, isTouchLocked) {
        if (controlsVisible && activeSheet == ActivePlayerSheet.NONE && (liveState.isPlaying || isTouchLocked)) {
            delay(if (isTouchLocked) 2_500L else 4_500L)
            controlsVisible = false
        }
    }

    Box(
        modifier = modifier
            .background(Color.Black)
            .onGloballyPositioned { coords ->
                if (!isExiting && coords.isAttached) {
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
            .pointerInput(isTouchLocked) {
                detectTapGestures(
                    onTap = {
                        controlsVisible = !controlsVisible
                        interactionTick++
                    },
                    onDoubleTap = {
                        if (!isTouchLocked) {
                            onTogglePlayPause()
                            controlsVisible = true
                            interactionTick++
                        }
                    }
                )
            }
            .pointerInput(isTouchLocked) {
                if (isTouchLocked) return@pointerInput
                var isLeftSide = true
                detectVerticalDragGestures(
                    onDragStart = { startOffset ->
                        isLeftSide = startOffset.x < size.width * 0.5f
                        if (isLeftSide) {
                            val winBrightness = context.findActivity()?.window?.attributes?.screenBrightness ?: -1f
                            dragBrightness = if (winBrightness in 0.01f..1.0f) {
                                winBrightness
                            } else {
                                val sys = runCatching {
                                    Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
                                }.getOrDefault(140)
                                (sys / 255f).coerceIn(0.05f, 1.0f)
                            }
                            gestureHud = GestureHudState(GestureHudType.BRIGHTNESS, dragBrightness)
                        } else {
                            val maxVol = (audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15)
                                .coerceAtLeast(1)
                            val curVol = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: (maxVol / 2)
                            dragVolumeFraction = (curVol.toFloat() / maxVol.toFloat()).coerceIn(0f, 1f)
                            gestureHud = GestureHudState(GestureHudType.VOLUME, dragVolumeFraction)
                        }
                    },
                    onVerticalDrag = { change, dragAmount ->
                        change.consume()
                        val heightPx = size.height.coerceAtLeast(1).toFloat()
                        val delta = (-dragAmount / (heightPx * 0.8f))
                        if (isLeftSide) {
                            dragBrightness = (dragBrightness + delta).coerceIn(0.01f, 1.0f)
                            context.findActivity()?.window?.let { win ->
                                val lp = win.attributes
                                lp.screenBrightness = dragBrightness
                                win.attributes = lp
                            }
                            gestureHud = GestureHudState(GestureHudType.BRIGHTNESS, dragBrightness)
                        } else {
                            dragVolumeFraction = (dragVolumeFraction + delta).coerceIn(0f, 1f)
                            audioManager?.let { am ->
                                val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                                val targetVol = (dragVolumeFraction * maxVol).roundToInt().coerceIn(0, maxVol)
                                am.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
                            }
                            gestureHud = GestureHudState(GestureHudType.VOLUME, dragVolumeFraction)
                        }
                    },
                    onDragEnd = { gestureHud = null },
                    onDragCancel = { gestureHud = null }
                )
            }
    ) {
        // 1. Underlying Zero-Copy GPU SurfaceTexture Video + 120Hz Danmaku Stage (immediately unmounted on room exit)
        if (!isExiting) {
            videoAndDanmakuContent(Modifier.fillMaxSize())
        }

        // 2. Buffering / Stream Resolving Center Indicator
        if (!isExiting &&
            (liveState.isLoadingRoom || liveState.isResolvingStream || liveState.isBuffering) &&
            liveState.errorMessage == null
        ) {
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
                        text = if (liveState.isResolvingStream) "正在解析多线路直播流..." else "缓冲中...",
                        style = MaterialTheme.typography.labelLarge,
                        color = Color.White
                    )
                }
            }
        }

        // 3. Stream Error Recovery Overlay
        liveState.errorMessage?.let { errMsg ->
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = Color.Black.copy(alpha = 0.80f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.6f)),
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
                        imageVector = Icons.Filled.ErrorOutline,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(28.dp)
                    )
                    Text(
                        text = errMsg,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = onReload,
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                        ) {
                            Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("重试连接")
                        }
                        if (liveState.decodeMode == DecodeMode.HARDWARE_DEFAULT) {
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
            visible = gestureHud != null,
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
        if (!controlsVisible && recState is RecordingState.Recording) {
            RecordingStatusPill(
                recordingState = recState,
                onClick = {
                    controlsVisible = true
                    interactionTick++
                },
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(12.dp)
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
                    top = if (controlsVisible && !isTouchLocked) 56.dp else 12.dp,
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

        // 6. Middle-Right Screen Touch Lock ("锁屏防误触") Button
        AnimatedVisibility(
            visible = controlsVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(end = 14.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = Color.Black.copy(alpha = 0.62f),
                border = BorderStroke(
                    width = 1.dp,
                    color = if (isTouchLocked) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.25f)
                ),
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .clickable {
                        isTouchLocked = !isTouchLocked
                        controlsVisible = true
                        interactionTick++
                    }
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = if (isTouchLocked) Icons.Filled.Lock else Icons.Filled.LockOpen,
                        contentDescription = if (isTouchLocked) "点击解锁屏幕" else "锁屏防误触",
                        tint = if (isTouchLocked) MaterialTheme.colorScheme.primary else Color.White,
                        modifier = Modifier.size(18.dp)
                    )
                    if (isTouchLocked) {
                        Text(
                            text = "已锁定 · 点击解锁",
                            style = MaterialTheme.typography.labelMedium,
                            color = Color.White,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }

        // 7. Top Overlay Bar (hidden when touch-locked)
        AnimatedVisibility(
            visible = controlsVisible && !isTouchLocked,
            enter = slideInVertically { -it / 2 } + fadeIn(),
            exit = slideOutVertically { -it / 2 } + fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color.Black.copy(alpha = 0.78f), Color.Transparent)
                        )
                    )
                    .padding(horizontal = 8.dp, vertical = 8.dp),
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
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                    )
                }

                // Live Recording Button (● 录像 -> pulsing ● 01:24 · 18.4 MB)
                RecordingStatusPill(
                    recordingState = liveState.recordingState,
                    onClick = {
                        interactionTick++
                        onToggleRecording()
                    }
                )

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

                // Fullscreen Live Clock (HH:mm)
                if (isFullscreen) {
                    Text(
                        text = currentClockText,
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.White.copy(alpha = 0.9f),
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(end = 6.dp)
                    )
                }
            }
        }

        // 8. Bottom Overlay Bar & Expressive Sheet Triggers (hidden when touch-locked)
        AnimatedVisibility(
            visible = controlsVisible && !isTouchLocked,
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
                    .padding(horizontal = 6.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = {
                        interactionTick++
                        onTogglePlayPause()
                    },
                    modifier = Modifier.size(38.dp)
                ) {
                    Icon(
                        imageVector = if (liveState.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = if (liveState.isPlaying) "暂停" else "播放",
                        tint = Color.White
                    )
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
                    // Danmaku Quick Toggle ("弹")
                    OverlayControlChip(
                        label = if (danmakuEnabled) "弹 · 开" else "弹 · 关",
                        highlighted = danmakuEnabled,
                        onClick = {
                            interactionTick++
                            onToggleDanmaku()
                        }
                    )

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
                        label = liveState.stream?.currentLine?.name ?: "线路 1",
                        maxWidth = 104.dp,
                        onClick = {
                            interactionTick++
                            onOpenSheet(ActivePlayerSheet.LINE)
                        }
                    )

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
                        contentDescription = "画面比例与定时关闭",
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
private fun RecordingStatusPill(
    recordingState: RecordingState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isRecording = recordingState is RecordingState.Recording
    val pulseTransition = rememberInfiniteTransition(label = "recPulse")
    val dotAlpha by pulseTransition.animateFloat(
        initialValue = 1f,
        targetValue = 0.22f,
        animationSpec = infiniteRepeatable(
            animation = tween(650),
            repeatMode = RepeatMode.Reverse
        ),
        label = "recDotAlpha"
    )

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
                tint = if (isRecording) redColor.copy(alpha = dotAlpha) else redColor,
                modifier = Modifier.size(13.dp)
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
    danmakuConnected: Boolean,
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
                    .border(1.5.dp, room.platform.brandColor(), CircleShape)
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
                    LiveStatusBadge(status = room.status, isPinned = isPinned)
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
                        append(" · 人气 ")
                        append(viewerText)
                        append(if (danmakuConnected) " · 弹幕已连接" else " · 弹幕连接中")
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

            Button(
                onClick = onToggleFollow,
                shape = RoundedCornerShape(14.dp),
                colors = if (isFollowed) {
                    ButtonDefaults.filledTonalButtonColors()
                } else {
                    ButtonDefaults.buttonColors(containerColor = room.platform.brandColor())
                },
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Icon(
                    imageVector = if (isFollowed) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                    contentDescription = null,
                    tint = if (isFollowed) MaterialTheme.colorScheme.primary else Color.White,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = if (isFollowed) "已关注" else "关注",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (isFollowed) MaterialTheme.colorScheme.onSecondaryContainer else Color.White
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
    fallbackMessages: List<DanmakuMessage>,
    danmakuConnected: Boolean,
    modifier: Modifier = Modifier
) {
    val liveChat by bridge.liveChatMessages.collectAsState()
    val messages = if (liveChat.isNotEmpty()) {
        liveChat
    } else {
        fallbackMessages.takeLast(CHAT_RING_BUFFER_CAPACITY)
    }

    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var unreadWhileScrolledUp by remember(platform, roomId) { mutableIntStateOf(0) }
    var isPinnedToBottom by remember(platform, roomId) { mutableStateOf(true) }
    var lastObservedTailId by remember(platform, roomId) { mutableStateOf<Long?>(null) }

    val isNearChatBottom by remember {
        derivedStateOf {
            val layout = listState.layoutInfo
            val total = layout.totalItemsCount
            if (total <= 1) {
                true
            } else {
                val lastVisible = layout.visibleItemsInfo.lastOrNull()?.index ?: 0
                lastVisible >= total - 3
            }
        }
    }

    // Track user-initiated upward/downward scrolling cleanly without false unpinning on burst arrivals
    LaunchedEffect(listState.isScrollInProgress, isNearChatBottom) {
        if (isNearChatBottom) {
            isPinnedToBottom = true
            unreadWhileScrolledUp = 0
        } else if (listState.isScrollInProgress) {
            isPinnedToBottom = false
        }
    }

    val latestMessageId = messages.lastOrNull()?.id
    LaunchedEffect(latestMessageId) {
        if (latestMessageId == null) {
            lastObservedTailId = null
            unreadWhileScrolledUp = 0
            isPinnedToBottom = true
            return@LaunchedEffect
        }
        val prevTailId = lastObservedTailId
        lastObservedTailId = latestMessageId
        if (prevTailId == latestMessageId) return@LaunchedEffect

        val newlyArrivedCount = if (prevTailId == null) {
            0
        } else {
            val prevIdx = messages.indexOfLast { it.id == prevTailId }
            if (prevIdx >= 0) (messages.lastIndex - prevIdx).coerceAtLeast(1) else messages.size
        }

        if (isPinnedToBottom) {
            unreadWhileScrolledUp = 0
            if (newlyArrivedCount in 1..2) {
                listState.animateScrollToItem(messages.lastIndex)
            } else {
                listState.scrollToItem(messages.lastIndex)
            }
        } else if (newlyArrivedCount > 0) {
            unreadWhileScrolledUp += newlyArrivedCount
        }
    }

    LiveChatPanel(
        messages = messages,
        listState = listState,
        unreadCount = unreadWhileScrolledUp,
        danmakuConnected = danmakuConnected,
        onScrollToBottom = {
            isPinnedToBottom = true
            unreadWhileScrolledUp = 0
            if (messages.isNotEmpty()) {
                scope.launch { listState.animateScrollToItem(messages.lastIndex) }
            }
        },
        modifier = modifier
    )
}

/**
 * Ring-buffered smooth Live Chat Panel supporting regular danmaku, SuperChat cards,
 * auto-scrolling at bottom, and a floating "↓ 新弹幕 · 回到底部" pill when scrolled up.
 */
@Composable
private fun LiveChatPanel(
    messages: List<DanmakuMessage>,
    listState: androidx.compose.foundation.lazy.LazyListState,
    unreadCount: Int,
    danmakuConnected: Boolean,
    onScrollToBottom: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isDark = LocalIsDarkTheme.current

    Box(
        modifier = modifier
            .background(MaterialTheme.colorScheme.background)
            .navigationBarsPadding()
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

        // Floating "↓ 新弹幕 · 回到底部" Pill when paused while user scrolls up
        AnimatedVisibility(
            visible = unreadCount > 0,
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
                        text = "$unreadCount 条新弹幕 · 回到底部",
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
