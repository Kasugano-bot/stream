package io.github.kasuganobot.stream.player

import android.view.TextureView
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.viewinterop.AndroidView
import io.github.kasuganobot.stream.core.model.VideoAspectMode
import kotlin.math.roundToInt

/**
 * Zero-copy GPU `SurfaceTexture` (`TextureView`) video presentation composable for [StreamPlayerController].
 *
 * - Uses `TextureView` rather than `SurfaceView` so hardware-decoded `MediaCodec` GPU buffers composite
 *   directly inside Android's `RenderThread` / Compose `RenderNode` alpha, scale, and clip hierarchy,
 *   eliminating `SurfaceFlinger` `SurfaceControl` punch-through frame ghosting during Back transitions.
 * - Immediately hides and unmounts `TextureView` whenever `currentStream == null`.
 * - Maintains `keepScreenOn` strictly while actively playing or buffering, releasing screen wake lock
 *   immediately when paused or stopped by the sleep timer.
 * - Applies all 5 [VideoAspectMode] layouts instantaneously without re-initializing decoders.
 */
@Composable
fun LiveVideoSurface(
    controller: StreamPlayerController,
    modifier: Modifier = Modifier
) {
    val currentStream by controller.currentStream.collectAsState()
    val exoPlayer by controller.exoPlayer.collectAsState()
    val isPlaying by controller.isPlaying.collectAsState()
    val isBuffering by controller.isBuffering.collectAsState()
    val videoSize by controller.videoSize.collectAsState()
    val aspectMode by controller.aspectMode.collectAsState()

    val keepAwake = currentStream != null && (isPlaying || isBuffering)
    var textureViewRef by remember { mutableStateOf<TextureView?>(null) }

    LaunchedEffect(exoPlayer, textureViewRef, currentStream) {
        val tv = textureViewRef ?: return@LaunchedEffect
        if (currentStream == null) {
            tv.keepScreenOn = false
            tv.alpha = 0f
            tv.visibility = View.GONE
            controller.unbindTextureView(tv)
        } else if (exoPlayer != null) {
            tv.alpha = 1f
            tv.visibility = View.VISIBLE
            controller.bindTextureView(tv)
        }
    }

    DisposableEffect(controller) {
        onDispose {
            textureViewRef?.let { tv ->
                tv.keepScreenOn = false
                tv.alpha = 0f
                tv.visibility = View.GONE
                controller.unbindTextureView(tv)
            }
            textureViewRef = null
        }
    }

    Box(
        modifier = modifier
            .background(Color.Black)
            .clipToBounds(),
        contentAlignment = Alignment.Center
    ) {
        if (currentStream != null) {
            AndroidView(
                factory = { ctx ->
                    TextureView(ctx).also { tv ->
                        tv.isOpaque = false
                        tv.alpha = 1f
                        tv.visibility = View.VISIBLE
                        tv.keepScreenOn = keepAwake
                        textureViewRef = tv
                        controller.bindTextureView(tv)
                    }
                },
                update = { tv ->
                    if (tv.alpha != 1f) {
                        tv.alpha = 1f
                    }
                    if (tv.visibility != View.VISIBLE) {
                        tv.visibility = View.VISIBLE
                    }
                    if (tv.keepScreenOn != keepAwake) {
                        tv.keepScreenOn = keepAwake
                    }
                },
                onRelease = { tv ->
                    tv.keepScreenOn = false
                    tv.alpha = 0f
                    tv.visibility = View.GONE
                    controller.unbindTextureView(tv)
                    if (textureViewRef === tv) {
                        textureViewRef = null
                    }
                },
                modifier = Modifier.videoAspectLayout(
                    aspectMode = aspectMode,
                    videoWidth = videoSize.first,
                    videoHeight = videoSize.second
                )
            )
        }
    }
}

internal fun computeVideoViewportDimensions(
    containerWidth: Int,
    containerHeight: Int,
    videoWidth: Int,
    videoHeight: Int,
    aspectMode: VideoAspectMode
): Pair<Int, Int> {
    if (containerWidth <= 0 || containerHeight <= 0) return 0 to 0

    val naturalRatio = if (videoWidth > 0 && videoHeight > 0) {
        (videoWidth.toFloat() / videoHeight.toFloat()).coerceIn(0.2f, 5.0f)
    } else {
        16f / 9f
    }

    val containerRatio = containerWidth.toFloat() / containerHeight.toFloat()

    return when (aspectMode) {
        VideoAspectMode.FILL -> containerWidth to containerHeight

        VideoAspectMode.CONTAIN -> fitInside(containerWidth, containerHeight, containerRatio, naturalRatio)

        VideoAspectMode.RATIO_16_9 -> fitInside(containerWidth, containerHeight, containerRatio, 16f / 9f)

        VideoAspectMode.RATIO_4_3 -> fitInside(containerWidth, containerHeight, containerRatio, 4f / 3f)

        VideoAspectMode.COVER -> {
            if (containerRatio > naturalRatio) {
                val targetHeight = (containerWidth / naturalRatio).roundToInt().coerceAtLeast(containerHeight)
                containerWidth to targetHeight
            } else {
                val targetWidth = (containerHeight * naturalRatio).roundToInt().coerceAtLeast(containerWidth)
                targetWidth to containerHeight
            }
        }
    }
}

private fun fitInside(
    containerWidth: Int,
    containerHeight: Int,
    containerRatio: Float,
    targetRatio: Float
): Pair<Int, Int> {
    return if (containerRatio > targetRatio) {
        val width = (containerHeight * targetRatio).roundToInt().coerceIn(1, containerWidth)
        width to containerHeight
    } else {
        val height = (containerWidth / targetRatio).roundToInt().coerceIn(1, containerHeight)
        containerWidth to height
    }
}

private fun Modifier.videoAspectLayout(
    aspectMode: VideoAspectMode,
    videoWidth: Int,
    videoHeight: Int
): Modifier = this.layout { measurable, constraints ->
    val maxW = if (constraints.hasBoundedWidth) constraints.maxWidth else 0
    val maxH = if (constraints.hasBoundedHeight) constraints.maxHeight else 0

    if (maxW <= 0 || maxH <= 0) {
        val placeable = measurable.measure(constraints)
        layout(placeable.width, placeable.height) {
            placeable.placeRelative(0, 0)
        }
    } else {
        val (targetW, targetH) = computeVideoViewportDimensions(
            containerWidth = maxW,
            containerHeight = maxH,
            videoWidth = videoWidth,
            videoHeight = videoHeight,
            aspectMode = aspectMode
        )
        val placeable = measurable.measure(Constraints.fixed(targetW, targetH))
        layout(maxW, maxH) {
            val offsetX = (maxW - targetW) / 2
            val offsetY = (maxH - targetH) / 2
            placeable.placeRelative(offsetX, offsetY)
        }
    }
}
