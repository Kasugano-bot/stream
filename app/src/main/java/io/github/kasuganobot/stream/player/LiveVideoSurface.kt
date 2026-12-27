package io.github.kasuganobot.stream.player

import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.viewinterop.AndroidView
import io.github.kasuganobot.stream.core.model.VideoAspectMode
import kotlin.math.roundToInt

/**
 * Hybrid HWC `SurfaceView` + `TextureView(isOpaque = true)` video presentation composable
 * for [StreamPlayerController].
 *
 * - Renders via [SurfaceView] for [VideoAspectMode.CONTAIN], [VideoAspectMode.FILL],
 *   [VideoAspectMode.RATIO_16_9], and [VideoAspectMode.RATIO_4_3] (where viewport dimensions never
 *   exceed container bounds), enabling 0-GPU-copy HWC direct hardware overlay scanout, SoC hardware
 *   polyphase scaling, native `Surface.setFrameRate`, and automatic video-decode suspension when
 *   the screen turns off.
 * - Uses an opaque [TextureView] for COVER and user zoom, where the picture overflows the
 *   container and requires `RenderNode` bounds clipping via [Modifier.clipToBounds].
 * - Overlays an opaque black Compose shutter whenever `!isFirstFrameRendered || activeStream == null`
 *   and synchronously hides (`View.GONE`) surfaces on release/stop so zero uninitialized surface
 *   holes or exit ghost frames ever flash.
 */
@Composable
fun LiveVideoSurface(
    controller: StreamPlayerController,
    modifier: Modifier = Modifier,
    allowZoom: Boolean = true
) {
    val activeStream by controller.currentStream.collectAsState()
    val exoPlayer by controller.exoPlayer.collectAsState()
    val isPlaying by controller.isPlaying.collectAsState()
    val isBuffering by controller.isBuffering.collectAsState()
    val isFirstFrameRendered by controller.isFirstFrameRendered.collectAsState()
    val videoSize by controller.videoSize.collectAsState()
    val aspectMode by controller.aspectMode.collectAsState()

    val hasActiveStream = activeStream != null
    val keepAwake = hasActiveStream && (isPlaying || isBuffering)
    val zoom = if (allowZoom) LocalVideoZoom.current else null
    val useTextureView = aspectMode == VideoAspectMode.COVER || zoom?.zoomed == true || zoom?.inProgress == true

    var surfaceViewRef by remember { mutableStateOf<SurfaceView?>(null) }
    var textureViewRef by remember { mutableStateOf<TextureView?>(null) }

    LaunchedEffect(exoPlayer, surfaceViewRef, textureViewRef, activeStream, useTextureView) {
        if (activeStream == null || exoPlayer == null) {
            surfaceViewRef?.let { sv ->
                sv.keepScreenOn = false
                sv.visibility = View.GONE
                controller.unbindSurfaceView(sv)
            }
            textureViewRef?.let { tv ->
                tv.keepScreenOn = false
                tv.visibility = View.GONE
                controller.unbindTextureView(tv)
            }
        } else if (useTextureView) {
            surfaceViewRef?.let { sv ->
                sv.keepScreenOn = false
                sv.visibility = View.GONE
                controller.unbindSurfaceView(sv)
            }
            val tv = textureViewRef
            if (tv != null) {
                tv.visibility = View.VISIBLE
                controller.bindTextureView(tv)
            }
        } else {
            textureViewRef?.let { tv ->
                tv.keepScreenOn = false
                tv.visibility = View.GONE
                controller.unbindTextureView(tv)
            }
            val sv = surfaceViewRef
            if (sv != null) {
                sv.visibility = View.VISIBLE
                controller.bindSurfaceView(sv)
            }
        }
    }

    DisposableEffect(controller) {
        onDispose {
            surfaceViewRef?.let { sv ->
                sv.keepScreenOn = false
                sv.visibility = View.GONE
                controller.unbindSurfaceView(sv)
            }
            surfaceViewRef = null
            textureViewRef?.let { tv ->
                tv.keepScreenOn = false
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
        if (hasActiveStream) {
            val targetVisibility = if (activeStream != null && exoPlayer != null) View.VISIBLE else View.GONE
            if (!useTextureView) {
                AndroidView(
                    factory = { ctx ->
                        SurfaceView(ctx).also { sv ->
                            sv.visibility = targetVisibility
                            sv.keepScreenOn = keepAwake
                            surfaceViewRef = sv
                            controller.bindSurfaceView(sv)
                        }
                    },
                    update = { sv ->
                        val desiredVisibility = if (activeStream != null && exoPlayer != null) View.VISIBLE else View.GONE
                        if (sv.visibility != desiredVisibility) {
                            sv.visibility = desiredVisibility
                        }
                        if (sv.keepScreenOn != keepAwake) {
                            sv.keepScreenOn = keepAwake
                        }
                    },
                    onRelease = { sv ->
                        sv.keepScreenOn = false
                        sv.visibility = View.GONE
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
            } else {
                AndroidView(
                    factory = { ctx ->
                        TextureView(ctx).also { tv ->
                            tv.isOpaque = true
                            tv.visibility = targetVisibility
                            tv.keepScreenOn = keepAwake
                            textureViewRef = tv
                            controller.bindTextureView(tv)
                        }
                    },
                    update = { tv ->
                        if (!tv.isOpaque) {
                            tv.isOpaque = true
                        }
                        val desiredVisibility = if (activeStream != null && exoPlayer != null) View.VISIBLE else View.GONE
                        if (tv.visibility != desiredVisibility) {
                            tv.visibility = desiredVisibility
                        }
                        if (tv.keepScreenOn != keepAwake) {
                            tv.keepScreenOn = keepAwake
                        }
                    },
                    onRelease = { tv ->
                        tv.keepScreenOn = false
                        tv.visibility = View.GONE
                        controller.unbindTextureView(tv)
                        if (textureViewRef === tv) {
                            textureViewRef = null
                        }
                    },
                    modifier = Modifier.videoAspectLayout(
                        aspectMode = aspectMode,
                        videoWidth = videoSize.first,
                        videoHeight = videoSize.second,
                        zoom = zoom
                    )
                )
            }
        }

        if (!isFirstFrameRendered || activeStream == null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black)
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
    videoHeight: Int,
    zoom: VideoZoomState? = null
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
            if (zoom == null) {
                placeable.placeRelative(offsetX, offsetY)
            } else {
                val viewport = IntSize(maxW, maxH)
                val picture = IntSize(targetW, targetH)
                // Keep the TextureView at its normal buffer size, including at 4×.
                // Only this layer transform changes on each pointer move.
                placeable.placeWithLayer(offsetX, offsetY) {
                    val transform = zoom.transform
                    val shift = transform.translation(viewport, picture)
                    scaleX = transform.scale
                    scaleY = transform.scale
                    translationX = shift.x
                    translationY = shift.y
                }
            }
        }
    }
}
