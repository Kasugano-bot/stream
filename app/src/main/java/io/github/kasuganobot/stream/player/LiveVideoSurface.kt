package io.github.kasuganobot.stream.player

import android.view.SurfaceView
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
 * Zero-copy hardware Composer (`SurfaceView`) video presentation composable for [StreamPlayerController].
 *
 * - Uses `SurfaceView` rather than `TextureView` so decoded video buffers scan out directly via
 *   Android's Hardware Composer (HWC) overlay plane with minimal GPU bandwidth and battery usage.
 * - Maintains `keepScreenOn` strictly while actively playing or buffering, releasing screen wake lock
 *   immediately when paused or stopped by the sleep timer.
 * - Applies all 5 [VideoAspectMode] layouts instantaneously without re-initializing decoders.
 */
@Composable
fun LiveVideoSurface(
    controller: StreamPlayerController,
    modifier: Modifier = Modifier
) {
    val exoPlayer by controller.exoPlayer.collectAsState()
    val isPlaying by controller.isPlaying.collectAsState()
    val isBuffering by controller.isBuffering.collectAsState()
    val videoSize by controller.videoSize.collectAsState()
    val aspectMode by controller.aspectMode.collectAsState()

    val keepAwake = isPlaying || isBuffering
    var surfaceViewRef by remember { mutableStateOf<SurfaceView?>(null) }

    LaunchedEffect(exoPlayer, surfaceViewRef) {
        val sv = surfaceViewRef
        if (sv != null && exoPlayer != null) {
            controller.bindSurfaceView(sv)
        }
    }

    DisposableEffect(controller) {
        onDispose {
            surfaceViewRef?.let { controller.unbindSurfaceView(it) }
        }
    }

    Box(
        modifier = modifier
            .background(Color.Black)
            .clipToBounds(),
        contentAlignment = Alignment.Center
    ) {
        AndroidView(
            factory = { ctx ->
                SurfaceView(ctx).also { sv ->
                    sv.keepScreenOn = keepAwake
                    surfaceViewRef = sv
                    controller.bindSurfaceView(sv)
                }
            },
            update = { sv ->
                if (sv.keepScreenOn != keepAwake) {
                    sv.keepScreenOn = keepAwake
                }
            },
            onRelease = { sv ->
                sv.keepScreenOn = false
                controller.unbindSurfaceView(sv)
                if (surfaceViewRef === sv) {
                    surfaceViewRef = null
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
