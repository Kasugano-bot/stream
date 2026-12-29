package io.github.kasuganobot.stream.danmaku

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.res.Configuration
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import io.github.kasuganobot.stream.BuildConfig
import io.github.kasuganobot.stream.PureStreamApp
import io.github.kasuganobot.stream.core.model.DanmakuConfig
import io.github.kasuganobot.stream.core.model.DanmakuMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 120Hz high-refresh-rate Jetpack Compose Danmaku overlay driven by [withFrameNanos] and
 * pre-baked [ImageBitmap] sprites.
 *
 * Performance & Battery Architecture:
 * - Pre-bakes each unique `(text, fillColorRgb)` sprite once at opaque `alpha = 255` inside a
 *   byte-bounded LRU [DanmakuSpriteCache], reducing the 120fps draw phase to a single
 *   GPU texture quad blit (`drawImage`) per active bullet with zero per-frame text shaping.
 * - Suppresses 120Hz VSYNC wakeups whenever only stationary `TOP`/`BOTTOM` bullets are visible
 *   by sleeping until expiry or new input. Parks when idle, paused, or disabled.
 * - Releases 100% of cached sprite and bullet pool references when disabled or disposed so
 *   non-playback memory footprint is 0 bytes.
 */
@Composable
fun DanmakuStage(
    messages: Flow<DanmakuMessage>,
    config: DanmakuConfig,
    modifier: Modifier = Modifier,
    isPaused: Boolean = false,
    isVisible: Boolean = true,
    onActiveStateChanged: ((Boolean) -> Unit)? = null
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val effectiveEnabled = isDanmakuStageEffectiveEnabled(config, isVisible)
    val latestEffectiveEnabled by rememberUpdatedState(effectiveEnabled)
    val latestIsPaused by rememberUpdatedState(isPaused)
    val latestOnActiveStateChanged by rememberUpdatedState(onActiveStateChanged)

    val budget = remember {
        val am = if (BuildConfig.IS_TV) context.getSystemService(ActivityManager::class.java) else null
        val lowRam = BuildConfig.IS_TV && (context.applicationContext as? PureStreamApp)?.lowMemoryTv == true
        danmakuBudget(BuildConfig.IS_TV, lowRam, am?.memoryClass ?: 0)
    }
    val displayConfig = remember(config, budget) { budget.limit(config) }
    val spriteCache = remember { DanmakuSpriteCache(maxCacheBytes = budget.cacheBytes) }
    val allocator = remember { DanmakuLaneAllocator<ImageBitmap>(spriteCache::measureWidth) }
    val wakeSignal = remember { Channel<Unit>(Channel.CONFLATED) }
    val activeStateEmitter = remember { ActiveStateEmitter() }

    var stageSize by remember { mutableStateOf(IntSize.Zero) }
    var frameTick by remember { mutableIntStateOf(0) }

    val clampedFontSp = config.fontSizeSp.coerceIn(10f, 42f)
    val fontSizePx = with(density) { clampedFontSp.sp.toPx() }
    val strokeWidthPx = with(density) { config.strokeWidthDp.coerceAtLeast(0f).dp.toPx() }
    val widthDp = with(density) {
        if (stageSize.width > 0) stageSize.width.toDp().value else DanmakuKinematics.BASE_WIDTH_DP
    }

    val measureBullet: (String, Int) -> DanmakuLaneAllocator.MeasuredGlyph<ImageBitmap> =
        remember(spriteCache) {
            { text: String, fillColorRgb: Int ->
                spriteCache.getOrBake(text = text, fillColorRgb = fillColorRgb)
            }
        }

    // The host may stop delivering frames before Compose sees a visibility change.
    // Clear old bullets and reset the emitter synchronously so the first new bullet
    // can request high refresh again when the app returns.
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        purgeInactiveDanmakuStage(spriteCache, allocator, activeStateEmitter, latestOnActiveStateChanged)
        frameTick += 1
    }

    // Release 100% of sprite RAM on dispose, and trim sprite cache immediately on OS memory pressure
    DisposableEffect(context, spriteCache) {
        val appContext = context.applicationContext
        val trimCallback = object : ComponentCallbacks2 {
            override fun onConfigurationChanged(newConfig: Configuration) = Unit

            @Deprecated("Deprecated in ComponentCallbacks")
            override fun onLowMemory() {
                spriteCache.clear()
            }

            @Suppress("DEPRECATION")
            override fun onTrimMemory(level: Int) {
                when {
                    level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
                        level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> {
                        spriteCache.clear()
                    }
                    level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> {
                        spriteCache.trimToSize(1024 * 1024)
                    }
                }
            }
        }
        val _ = runCatching { appContext.registerComponentCallbacks(trimCallback) }
        onDispose {
            val _ = runCatching { appContext.unregisterComponentCallbacks(trimCallback) }
            purgeInactiveDanmakuStage(
                spriteCache = spriteCache,
                allocator = allocator,
                activeStateEmitter = activeStateEmitter,
                onActiveStateChanged = latestOnActiveStateChanged
            )
        }
    }

    LaunchedEffect(isPaused) {
        if (isPaused) {
            spriteCache.trimToSize(1024 * 1024)
        }
    }

    // Apply live DanmakuConfig, visibility, font/stroke sizing, & viewport updates immediately
    SideEffect {
        if (!effectiveEnabled) {
            purgeInactiveDanmakuStage(
                spriteCache = spriteCache,
                allocator = allocator,
                activeStateEmitter = activeStateEmitter,
                onActiveStateChanged = latestOnActiveStateChanged
            )
        } else {
            spriteCache.configure(
                fontSizePx = fontSizePx,
                strokeWidthPx = strokeWidthPx
            )
            allocator.updateEnvironment(
                viewportWidthPx = stageSize.width.toFloat(),
                viewportHeightPx = stageSize.height.toFloat(),
                widthDp = widthDp,
                fontSizePx = fontSizePx,
                config = displayConfig,
                strokeWidthPx = strokeWidthPx,
                remeasureActive = measureBullet
            )
            if (!isPaused && allocator.hasWork) {
                wakeSignal.trySend(Unit)
            }
        }
    }

    // Collect incoming real-time danmaku stream using monotonic timestamps, dropping while paused/disabled/hidden
    LaunchedEffect(messages) {
        messages.collect { msg ->
            if (shouldAcceptIncomingDanmaku(effectiveEnabled = latestEffectiveEnabled, isPaused = latestIsPaused)) {
                val nowMonoMs = System.nanoTime() / NANOS_PER_MILLI
                allocator.enqueue(msg, nowMonoMs)
                if (allocator.hasWork) {
                    wakeSignal.trySend(Unit)
                }
            }
        }
    }

    // 120Hz VSYNC animation loop with stationary-bullet VSYNC suppression & zero-CPU idle suspension
    LaunchedEffect(effectiveEnabled, isPaused, stageSize) {
        if (!effectiveEnabled) {
            purgeInactiveDanmakuStage(
                spriteCache = spriteCache,
                allocator = allocator,
                activeStateEmitter = activeStateEmitter,
                onActiveStateChanged = latestOnActiveStateChanged
            )
            frameTick += 1
            return@LaunchedEffect
        }
        if (isPaused || stageSize.width <= 0 || stageSize.height <= 0) {
            activeStateEmitter.emit(false, latestOnActiveStateChanged)
            return@LaunchedEffect
        }

        while (isActive) {
            if (!allocator.hasWork) {
                activeStateEmitter.emit(false, latestOnActiveStateChanged)
                wakeSignal.receive()
            }

            var lastFrameNanos = 0L
            var lastStepChanged = true
            while (isActive && allocator.hasWork) {
                if (!allocator.hasScrollingBullets &&
                    (allocator.queuedCount == 0 || !lastStepChanged)
                ) {
                    // Only stationary TOP/BOTTOM bullets are visible: sleep instead of spinning 120Hz VSYNC
                    activeStateEmitter.emit(false, latestOnActiveStateChanged)
                    val sleepStartNanos = if (lastFrameNanos != 0L) lastFrameNanos else System.nanoTime()
                    val woken = waitForStationaryChange(allocator, wakeSignal, sleepStartNanos) { frameTick++ }
                    val nowNanos = System.nanoTime()
                    val dtSec = (nowNanos - sleepStartNanos).coerceAtLeast(0L) /
                        NANOS_PER_SECOND_FLOAT
                    lastFrameNanos = nowNanos
                    val visualChanged = allocator.stepFrame(
                        dtSec = dtSec,
                        nowMs = nowNanos / NANOS_PER_MILLI,
                        maxSpawnsPerFrame = budget.maxSpawnsPerFrame,
                        measurer = measureBullet
                    )
                    lastStepChanged = visualChanged || (woken && allocator.queuedCount > 0)
                    if (visualChanged) {
                        frameTick += 1
                    }
                    if (allocator.hasScrollingBullets) {
                        activeStateEmitter.emit(true, latestOnActiveStateChanged)
                    }
                } else {
                    if (allocator.hasScrollingBullets) {
                        activeStateEmitter.emit(true, latestOnActiveStateChanged)
                    }
                    withFrameNanos { frameTimeNanos ->
                        val dtSec = if (lastFrameNanos == 0L) {
                            0f
                        } else {
                            ((frameTimeNanos - lastFrameNanos).coerceIn(0L, MAX_FRAME_DELTA_NANOS)) /
                                NANOS_PER_SECOND_FLOAT
                        }
                        lastFrameNanos = frameTimeNanos
                        val visualChanged = allocator.stepFrame(
                            dtSec = dtSec,
                            nowMs = frameTimeNanos / NANOS_PER_MILLI,
                            maxSpawnsPerFrame = budget.maxSpawnsPerFrame,
                            measurer = measureBullet
                        )
                        lastStepChanged = visualChanged
                        if (visualChanged) {
                            frameTick += 1
                        }
                    }
                    if (allocator.hasScrollingBullets) {
                        activeStateEmitter.emit(true, latestOnActiveStateChanged)
                    }
                }
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .onSizeChanged { newSize ->
                if (newSize != stageSize) {
                    stageSize = newSize
                }
            }
            .clipToBounds()
    ) {
        if (effectiveEnabled) {
            val effectiveOpacity = config.opacity.coerceIn(0.1f, 1.0f)

            Canvas(modifier = Modifier.fillMaxSize()) {
                val tick = frameTick
                if (tick < 0 || !effectiveEnabled || size.width <= 0f || size.height <= 0f) {
                    return@Canvas
                }

                val bullets = allocator.activeBullets
                if (bullets.isEmpty()) return@Canvas

                val clipBottom = allocator.currentLaneMetrics.maxViewportClipHeightPx
                    .coerceIn(0f, size.height)

                clipRect(
                    left = 0f,
                    top = 0f,
                    right = size.width,
                    bottom = clipBottom
                ) {
                    for (i in 0 until bullets.size) {
                        val bullet = bullets[i]
                        drawImage(
                            image = bullet.payload,
                            topLeft = Offset(bullet.x, bullet.y),
                            alpha = effectiveOpacity
                        )
                    }
                }
            }
        }
    }
}

/** Preserve time already shown if the effect restarts for buffering or resizing. */
internal suspend fun waitForStationaryChange(
    allocator: DanmakuLaneAllocator<*>,
    signal: ReceiveChannel<Unit>,
    startNanos: Long,
    nanoTime: () -> Long = System::nanoTime,
    invalidate: () -> Unit
): Boolean {
    val waitMs = allocator.stationaryWaitMs(startNanos / NANOS_PER_MILLI)
    return try {
        withTimeoutOrNull(waitMs) { signal.receive() } != null
    } catch (cancel: CancellationException) {
        val now = nanoTime()
        val dt = (now - startNanos).coerceAtLeast(0L) / NANOS_PER_SECOND_FLOAT
        if (allocator.finishStationaryWait(dt, now / NANOS_PER_MILLI)) invalidate()
        throw cancel
    }
}

internal fun isDanmakuStageEffectiveEnabled(
    config: DanmakuConfig,
    isVisible: Boolean
): Boolean = config.enabled && isVisible

internal fun shouldAcceptIncomingDanmaku(
    effectiveEnabled: Boolean,
    isPaused: Boolean
): Boolean = effectiveEnabled && !isPaused

internal fun purgeInactiveDanmakuStage(
    spriteCache: DanmakuSpriteCache,
    allocator: DanmakuLaneAllocator<*>,
    activeStateEmitter: ActiveStateEmitter,
    onActiveStateChanged: ((Boolean) -> Unit)?
) {
    spriteCache.clear()
    allocator.clear()
    activeStateEmitter.emit(false, onActiveStateChanged)
}

internal class ActiveStateEmitter {
    private var lastEmitted: Boolean? = null

    fun emit(active: Boolean, callback: ((Boolean) -> Unit)?) {
        if (callback == null) {
            lastEmitted = active
            return
        }
        if (lastEmitted != active) {
            lastEmitted = active
            callback(active)
        }
    }
}

// Active bullets can outlive their cache entries. Limit their count and the number
// of new sprites per frame as well as the LRU, without changing stored preferences.
internal enum class DanmakuBudget(val cacheBytes: Int, val maxSpawnsPerFrame: Int, val maxOnScreen: Int) {
    STANDARD(DanmakuByteLruCache.MAX_CACHE_BYTES, 6, Int.MAX_VALUE),
    LOW_MEMORY_TV(2 * 1024 * 1024, 2, 12);

    fun limit(config: DanmakuConfig): DanmakuConfig =
        if (config.maxOnScreen > maxOnScreen) config.copy(maxOnScreen = maxOnScreen) else config
}

internal fun danmakuBudget(isTv: Boolean, lowRam: Boolean, memoryClassMb: Int): DanmakuBudget =
    if (isTv && (lowRam || memoryClassMb in 1..128)) DanmakuBudget.LOW_MEMORY_TV else DanmakuBudget.STANDARD

private const val NANOS_PER_MILLI: Long = 1_000_000L
private const val MAX_FRAME_DELTA_NANOS: Long = 100_000_000L
private const val NANOS_PER_SECOND_FLOAT: Float = 1_000_000_000f
