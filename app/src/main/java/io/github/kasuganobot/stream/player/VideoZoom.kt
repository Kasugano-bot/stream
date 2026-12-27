package io.github.kasuganobot.stream.player

import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import kotlin.math.abs
import kotlin.math.roundToInt

internal val LocalVideoZoom = staticCompositionLocalOf<VideoZoomState?> { null }

/** Pan is stored in viewport fractions so rotating or resizing never leaves the picture off-screen. */
internal data class VideoTransform(
    val scale: Float = 1f,
    val pan: Offset = Offset.Zero
) {
    fun translation(viewport: IntSize, picture: IntSize): Offset {
        if (scale <= 1f) return Offset.Zero
        val limitX = ((picture.width * scale - viewport.width) / 2f).coerceAtLeast(0f)
        val limitY = ((picture.height * scale - viewport.height) / 2f).coerceAtLeast(0f)
        return Offset(
            (pan.x * viewport.width).coerceIn(-limitX, limitX),
            (pan.y * viewport.height).coerceIn(-limitY, limitY)
        )
    }

    fun transform(
        viewport: IntSize,
        picture: IntSize,
        previousFocus: Offset,
        currentFocus: Offset,
        factor: Float
    ): VideoTransform {
        if (viewport.width <= 0 || viewport.height <= 0 || picture.width <= 0 || picture.height <= 0 ||
            !factor.isFinite() || factor <= 0f ||
            !previousFocus.x.isFinite() || !previousFocus.y.isFinite() ||
            !currentFocus.x.isFinite() || !currentFocus.y.isFinite()
        ) return this
        val next = (scale * factor).coerceIn(1f, MAX_SCALE)
        if (next <= 1f) return VideoTransform()
        val center = Offset(viewport.width / 2f, viewport.height / 2f)
        val relative = previousFocus - center - translation(viewport, picture)
        // Keep the pixel under the original midpoint beneath the moving midpoint.
        val offset = currentFocus - center - relative * (next / scale)
        val proposal = VideoTransform(next, offset.normalized(viewport))
        return proposal.copy(pan = proposal.translation(viewport, picture).normalized(viewport))
    }

    private fun Offset.normalized(size: IntSize) = Offset(x / size.width, y / size.height)

    companion object { const val MAX_SCALE = 4f }
}

/**
 * Apply each pointer delta to the last clamped picture. Overshooting a boundary
 * must never create a dead zone when the user reverses direction.
 */
internal class VideoPinch(
    private val viewport: IntSize,
    private val picture: IntSize,
    private val slop: Float,
    initial: VideoTransform
) {
    private var transform = initial
    private var focus = Offset.Zero
    private var span = 0f
    private var active = false
    private var scaling = false

    fun move(midpoint: Offset, distance: Float): VideoTransform? {
        if (!distance.isFinite() || !midpoint.x.isFinite() || !midpoint.y.isFinite()) return null
        val nextSpan = distance.coerceAtLeast(slop.coerceAtLeast(1f))
        if (span == 0f || (transform.scale == 1f && nextSpan < span)) {
            if (span != 0f || distance >= slop) {
                focus = midpoint
                span = nextSpan
            }
            return null
        }
        val delta = abs(nextSpan - span)
        if (!active) {
            val pan = transform.scale > 1f && (midpoint - focus).getDistance() > slop
            if (delta <= slop && !pan) {
                if (transform.scale == 1f) focus = midpoint
                return null
            }
            active = true
        }
        // Ignore finger jitter on a pure pan. Retain its span anchor until a
        // deliberate pinch starts so small, slow increments are never lost.
        if (delta > slop * 0.4f) scaling = true
        val factor = if (scaling) nextSpan / span else 1f
        transform = transform.transform(viewport, picture, focus, midpoint, factor)
        focus = midpoint
        if (scaling) span = nextSpan
        return transform
    }
}

@Stable
internal class VideoZoomState {
    var transform by mutableStateOf(VideoTransform())
    var inProgress by mutableStateOf(false)
    val zoomed by derivedStateOf { transform.scale > 1f }
    val percent by derivedStateOf { (transform.scale * 100f).roundToInt() }

    fun finish(initial: VideoTransform, completed: Boolean) {
        if (!inProgress) return
        if (!completed) transform = initial
        else if (transform.scale <= 1.01f) transform = VideoTransform()
        inProgress = false
    }

    fun reset() {
        inProgress = false
        transform = VideoTransform()
    }
}
