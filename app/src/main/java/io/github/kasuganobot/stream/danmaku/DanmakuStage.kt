package io.github.kasuganobot.stream.danmaku

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.kasuganobot.stream.core.model.DanmakuConfig
import io.github.kasuganobot.stream.core.model.DanmakuMessage
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.isActive

/**
 * 120Hz high-refresh-rate Jetpack Compose Danmaku overlay driven by [withFrameNanos].
 *
 * Performance & Battery Architecture:
 * - Pre-measures each unique `(text, fontSizeSp)` once via an LRU [TextLayoutResult] cache so the
 *   120fps draw phase performs zero text shaping or Compose subcomposition.
 * - Automatically parks on a conflated wakeup channel with 0% CPU usage whenever no bullets are
 *   active or when [isPaused] / `!config.enabled`, waking on the very next vsync as soon as chat arrives.
 * - Responds instantaneously to live adjustments of [DanmakuConfig.areaFraction], [DanmakuConfig.opacity],
 *   [DanmakuConfig.fontSizeSp], [DanmakuConfig.speedFactor], [DanmakuConfig.strokeWidthDp], mode filters,
 *   and [DanmakuConfig.maxOnScreen].
 */
@Composable
fun DanmakuStage(
    messages: Flow<DanmakuMessage>,
    config: DanmakuConfig,
    isPaused: Boolean = false,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer(cacheSize = 0)
    val latestConfig by rememberUpdatedState(config)

    val allocator = remember { DanmakuLaneAllocator<TextLayoutResult>() }
    val wakeSignal = remember { Channel<Unit>(Channel.CONFLATED) }

    var stageSize by remember { mutableStateOf(IntSize.Zero) }
    var frameTick by remember { mutableIntStateOf(0) }

    val clampedFontSp = config.fontSizeSp.coerceIn(10f, 42f)
    val fontSizePx = with(density) { clampedFontSp.sp.toPx() }
    val strokeWidthPx = with(density) { config.strokeWidthDp.coerceAtLeast(0f).dp.toPx() }
    val widthDp = with(density) {
        if (stageSize.width > 0) stageSize.width.toDp().value else DanmakuKinematics.BASE_WIDTH_DP
    }

    // Bounded LRU cache of pre-measured TextLayoutResults invalidated on fontSize/density change
    val glyphCache = remember(clampedFontSp, density.density, density.fontScale) {
        object : LinkedHashMap<String, DanmakuLaneAllocator.MeasuredGlyph<TextLayoutResult>>(
            256,
            0.75f,
            true
        ) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, DanmakuLaneAllocator.MeasuredGlyph<TextLayoutResult>>?
            ): Boolean = size > MAX_GLYPH_CACHE_ENTRIES
        }
    }

    val measureBullet: (String) -> DanmakuLaneAllocator.MeasuredGlyph<TextLayoutResult> =
        remember(textMeasurer, glyphCache, clampedFontSp) {
            { text: String ->
                glyphCache.getOrPut(text) {
                    val result = textMeasurer.measure(
                        text = AnnotatedString(text),
                        style = TextStyle(
                            fontSize = clampedFontSp.sp,
                            fontWeight = FontWeight.Bold
                        ),
                        maxLines = 1,
                        softWrap = false
                    )
                    DanmakuLaneAllocator.MeasuredGlyph(
                        widthPx = result.size.width.toFloat().coerceAtLeast(1f),
                        heightPx = result.size.height.toFloat().coerceAtLeast(1f),
                        payload = result
                    )
                }
            }
        }

    // Apply live DanmakuConfig & viewport updates immediately
    SideEffect {
        allocator.updateEnvironment(
            viewportWidthPx = stageSize.width.toFloat(),
            viewportHeightPx = stageSize.height.toFloat(),
            widthDp = widthDp,
            fontSizePx = fontSizePx,
            config = config,
            remeasureActive = measureBullet
        )
        if (config.enabled && allocator.hasWork) {
            wakeSignal.trySend(Unit)
        }
    }

    // Collect incoming real-time danmaku stream
    LaunchedEffect(messages) {
        messages.collect { msg ->
            if (latestConfig.enabled) {
                allocator.enqueue(msg, System.currentTimeMillis())
                wakeSignal.trySend(Unit)
            }
        }
    }

    // 120Hz VSYNC animation loop with automatic zero-CPU idle suspension
    LaunchedEffect(config.enabled, isPaused, stageSize) {
        if (!config.enabled) {
            allocator.clear()
            frameTick += 1
            return@LaunchedEffect
        }
        if (isPaused || stageSize.width <= 0 || stageSize.height <= 0) {
            return@LaunchedEffect
        }

        while (isActive) {
            if (!allocator.hasWork) {
                wakeSignal.receive()
            }
            var lastFrameNanos = 0L
            while (isActive && allocator.hasWork) {
                withFrameNanos { frameTimeNanos ->
                    val dtSec = if (lastFrameNanos == 0L) {
                        0f
                    } else {
                        ((frameTimeNanos - lastFrameNanos).coerceIn(0L, 100_000_000L)) / 1_000_000_000f
                    }
                    lastFrameNanos = frameTimeNanos
                    allocator.stepFrame(
                        dtSec = dtSec,
                        nowMs = System.currentTimeMillis(),
                        measurer = measureBullet
                    )
                    frameTick += 1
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
        if (config.enabled) {
            val effectiveOpacity = config.opacity.coerceIn(0.1f, 1.0f)
            val strokeDrawStyle = remember(strokeWidthPx) {
                if (strokeWidthPx > 0.05f) {
                    Stroke(
                        width = strokeWidthPx * 2f,
                        join = StrokeJoin.Round,
                        cap = StrokeCap.Round
                    )
                } else {
                    null
                }
            }

            Canvas(modifier = Modifier.fillMaxSize()) {
                // Subscribe to 120Hz frame ticks
                val tick = frameTick
                if (tick < 0 || size.width <= 0f || size.height <= 0f) return@Canvas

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
                    for (i in bullets.indices) {
                        val bullet = bullets[i]
                        val topLeft = Offset(bullet.x, bullet.y)

                        // 1. Luminance-aware contrast outline pass (alpha matched to config.opacity)
                        if (strokeDrawStyle != null) {
                            val outlineColor = Color(0xFF000000L or (bullet.outlineColorRgb.toLong() and 0xFFFFFFL))
                            drawText(
                                textLayoutResult = bullet.payload,
                                color = outlineColor,
                                topLeft = topLeft,
                                alpha = effectiveOpacity,
                                drawStyle = strokeDrawStyle
                            )
                        }

                        // 2. Crisp glyph fill pass (alpha matched to config.opacity)
                        val fillColor = Color(0xFF000000L or (bullet.fillColorRgb.toLong() and 0xFFFFFFL))
                        drawText(
                            textLayoutResult = bullet.payload,
                            color = fillColor,
                            topLeft = topLeft,
                            alpha = effectiveOpacity,
                            drawStyle = Fill
                        )
                    }
                }
            }
        }
    }
}

private const val MAX_GLYPH_CACHE_ENTRIES = 256
