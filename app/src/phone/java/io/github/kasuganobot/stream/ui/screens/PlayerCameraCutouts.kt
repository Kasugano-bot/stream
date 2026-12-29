package io.github.kasuganobot.stream.ui.screens

import android.os.Build
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.cutoutPath
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/** The cutout insets only invalidate the lookup. Never use a whole edge as the camera's shape. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun rememberCameraRects(): List<IntRect> {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return emptyList()
    val view = LocalView.current
    val density = LocalDensity.current
    val cutout = WindowInsets.displayCutout
    return remember(
        view, LocalConfiguration.current, WindowInsets.cutoutPath,
        cutout.getLeft(density, LayoutDirection.Ltr), cutout.getTop(density),
        cutout.getRight(density, LayoutDirection.Ltr), cutout.getBottom(density)
    ) {
        view.rootWindowInsets?.displayCutout?.boundingRects.orEmpty()
            .map { IntRect(it.left, it.top, it.right, it.bottom) }
    }
}

internal data class PlayerCameraCutouts(val viewport: IntRect, val holes: List<IntRect>)

internal data class CameraClearance(
    val left: Int = 0, val top: Int = 0, val right: Int = 0, val bottom: Int = 0
)

/** Both rectangles are in window pixels, including any distance Android already left for us. */
internal fun PlayerCameraCutouts.clearance(target: IntRect, gap: Int): CameraClearance {
    var left = 0
    var right = 0
    var top = 0
    var bottom = 0
    for (hole in holes) {
        if (hole.isEmpty || !target.overlaps(hole)) continue
        // Use the nearest physical edge. Prefer horizontal clearance at a corner so the
        // weighted middle absorbs it without lowering the entire toolbar.
        val toLeft = hole.left - viewport.left
        val toRight = viewport.right - hole.right
        val toTop = hole.top - viewport.top
        val toBottom = viewport.bottom - hole.bottom
        when (minOf(toLeft, toRight, toTop, toBottom)) {
            toLeft -> left = maxOf(left, hole.right + gap - target.left)
            toRight -> right = maxOf(right, target.right - hole.left + gap)
            toTop -> top = maxOf(top, hole.bottom + gap - target.top)
            else -> bottom = maxOf(bottom, target.bottom - hole.top + gap)
        }
    }
    return CameraClearance(left, top, right, bottom)
}

/**
 * Measure the actual control after its regular margins. Always reconstruct its original anchor
 * from the player, so moving a button out of a hole cannot trigger a move back on the next frame.
 */
@Composable
internal fun Modifier.avoidCamera(
    camera: PlayerCameraCutouts,
    anchor: Alignment,
    horizontalMargin: Dp,
    verticalMargin: Dp,
    fullRow: Boolean = false,
    initialHeight: Dp = 0.dp
): Modifier {
    val viewport = camera.viewport
    if (viewport.isEmpty || camera.holes.none { viewport.overlaps(it) }) return this
    val direction = LocalLayoutDirection.current
    val density = LocalDensity.current
    // A square lock button has a known size even on its first frame after auto-hide.
    val initialPx = with(density) { initialHeight.roundToPx() }
    var measured by remember(initialPx) { mutableStateOf(IntSize(initialPx, initialPx)) }
    val padding = with(density) {
        val x = horizontalMargin.roundToPx()
        val y = verticalMargin.roundToPx()
        val space = IntSize((viewport.width - 2 * x).coerceAtLeast(0), (viewport.height - 2 * y).coerceAtLeast(0))
        val size = if (fullRow) IntSize(space.width, measured.height) else measured
        val origin = anchor.align(size, space, direction)
        val start = viewport.left + x + origin.x
        val top = viewport.top + y + origin.y
        val target = IntRect(start, top, start + size.width, top + size.height)
        val extra = if (target.isEmpty) CameraClearance() else camera.clearance(target, 2.dp.roundToPx())
        Modifier.absolutePadding(extra.left.toDp(), extra.top.toDp(), extra.right.toDp(), extra.bottom.toDp())
    }
    // Keep the measured edge anchored even when a full-width (or full-height) panel is constrained.
    return onSizeChanged { measured = it }.then(padding)
}
