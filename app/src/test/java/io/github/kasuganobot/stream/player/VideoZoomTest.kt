package io.github.kasuganobot.stream.player

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import io.github.kasuganobot.stream.core.model.VideoAspectMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class VideoZoomTest {
    private val viewport = IntSize(1000, 600)
    private val center = Offset(500f, 300f)

    @Test
    fun pinchPreservesTheImagePointUnderTheMovingFingers() {
        val start = Offset(300f, 200f)
        val end = Offset(350f, 178f)
        val zoomed = VideoTransform().transform(viewport, viewport, start, end, 2f)
        val original = start - center
        val after = center + original * zoomed.scale + zoomed.translation(viewport, viewport)
        assertEquals(end.x, after.x, 0.01f)
        assertEquals(end.y, after.y, 0.01f)
        val moved = zoomed.transform(viewport, viewport, end, Offset(250f, 250f), 1f)
        assertEquals(2f, moved.scale)
        assertEquals(150f, moved.translation(viewport, viewport).x, 0.01f)
        assertEquals(150f, moved.translation(viewport, viewport).y, 0.01f)
    }

    @Test
    fun pinchBoundsResetAndNoPanningBeforeZoom() {
        val state = VideoZoomState()
        val other = Offset(-2000f, 5000f)
        assertEquals(VideoTransform(), state.transform.transform(viewport, viewport, center, other, 1f))
        state.transform = state.transform.transform(viewport, viewport, center, other, 50f)
        assertTrue(state.zoomed)
        assertEquals(4f, state.transform.scale)
        assertEquals(Offset(-1500f, 900f), state.transform.translation(viewport, viewport))
        assertEquals(VideoTransform(), state.transform.transform(viewport, viewport, center, center, 0.2f))
        state.reset()
        assertEquals(VideoTransform(), state.transform)
    }

    @Test
    fun allAspectModesClampPanAfterRotationAndRetainExistingLetterboxEdges() {
        for (mode in VideoAspectMode.entries) {
            for (view in listOf(viewport, IntSize(600, 1000), IntSize(900, 350))) {
                val (w, h) = computeVideoViewportDimensions(view.width, view.height, 1920, 1080, mode)
                val picture = IntSize(w, h)
                for (scale in listOf(1.1f, 2f, 4f)) {
                    val transform = VideoTransform(scale, Offset(4f, -3f))
                    val shift = transform.translation(view, picture)
                    assertTrue(abs(shift.x) <= ((w * scale - view.width) / 2f).coerceAtLeast(0f))
                    assertTrue(abs(shift.y) <= ((h * scale - view.height) / 2f).coerceAtLeast(0f))
                }
            }
        }
    }

    @Test
    fun invalidGestureDataDoesNotMoveOrResetTheView() {
        val current = VideoTransform(2f, Offset(0.2f, 0f))
        assertEquals(current, current.transform(IntSize.Zero, viewport, center, center, 1.2f))
        assertEquals(current, current.transform(viewport, viewport, center, center, Float.NaN))
        assertEquals(current, current.transform(viewport, viewport, center, center, 0f))
    }
}
