package io.github.kasuganobot.stream.player

import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize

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
        if (next <= 1.01f) return VideoTransform()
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

@Stable
internal class VideoZoomState {
    var transform by mutableStateOf(VideoTransform())
    var inProgress by mutableStateOf(false)
    val zoomed by derivedStateOf { transform.scale > 1f }

    fun reset() {
        inProgress = false
        transform = VideoTransform()
    }
}
