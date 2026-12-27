package io.github.kasuganobot.stream.player

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import io.github.kasuganobot.stream.core.model.VideoAspectMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
    fun panAndPinchReverseImmediatelyAfterOvershootingEdges() {
        val pan = VideoPinch(viewport, viewport, 8f, VideoTransform(1.2f))
        assertNull(pan.move(Offset(350f, 300f), 100f))
        val right = checkNotNull(pan.move(Offset(650f, 300f), 100f))
        assertEquals(100f, right.translation(viewport, viewport).x, 0.01f)
        val back = checkNotNull(pan.move(Offset(600f, 300f), 100f))
        assertEquals(50f, back.translation(viewport, viewport).x, 0.01f)

        val pinch = VideoPinch(viewport, viewport, 8f, VideoTransform())
        assertNull(pinch.move(center, 100f))
        assertEquals(4f, checkNotNull(pinch.move(center, 500f)).scale)
        assertEquals(3.6f, checkNotNull(pinch.move(center, 450f)).scale, 0.001f)
        assertEquals(VideoTransform(), pinch.move(center, 100f))
        assertEquals(1.1f, checkNotNull(pinch.move(center, 110f)).scale, 0.001f)
    }

    @Test
    fun movingBothFingersBeforePinchingDoesNotInjectPanAtOriginalSize() {
        val pinch = VideoPinch(viewport, viewport, 8f, VideoTransform())
        val focus = Offset(700f, 300f)
        assertNull(pinch.move(Offset(300f, 300f), 200f))
        assertNull(pinch.move(focus, 200f))
        assertNull(pinch.move(focus, 207f))
        val zoomed = checkNotNull(pinch.move(focus, 220f))
        assertEquals(1.1f, zoomed.scale, 0.001f)
        assertEquals(-20f, zoomed.translation(viewport, viewport).x, 0.01f)
    }

    @Test
    fun jitterDoesNotZoomButSlowPinchesStillAccumulate() {
        val pinch = VideoPinch(viewport, viewport, 10f, VideoTransform(2f))
        assertNull(pinch.move(center, 300f))
        assertNull(pinch.move(center, 303f))
        val moved = center + Offset(40f, 0f)
        assertEquals(2f, checkNotNull(pinch.move(moved, 302f)).scale)
        for (distance in 303..330) pinch.move(moved, distance.toFloat())
        assertEquals(2.2f, checkNotNull(pinch.move(moved, 330f)).scale, 0.001f)

        val fromMinimum = VideoPinch(viewport, viewport, 10f, VideoTransform())
        assertNull(fromMinimum.move(center, 200f))
        assertNull(fromMinimum.move(moved, 100f))
        assertNull(fromMinimum.move(moved, 109f))
        assertEquals(1.2f, checkNotNull(fromMinimum.move(moved, 120f)).scale, 0.001f)
    }

    @Test
    fun cancellationRestoresInitialTransformAndOnlyReleaseSnapsNearOne() {
        val state = VideoZoomState()
        val initial = VideoTransform(1.5f, Offset(0.1f, 0.1f))
        state.inProgress = true
        state.transform = VideoTransform(3.75f)
        assertEquals(375, state.percent)
        state.finish(initial, completed = false)
        assertFalse(state.inProgress)
        assertEquals(initial, state.transform)
        state.inProgress = true
        state.transform = VideoTransform(1.005f)
        assertTrue(state.zoomed)
        state.finish(initial, completed = true)
        assertEquals(VideoTransform(), state.transform)
        state.finish(initial, completed = false)
        assertFalse(state.zoomed)
    }

    @Test
    fun invalidGestureDataDoesNotMoveOrResetTheView() {
        val current = VideoTransform(2f, Offset(0.2f, 0f))
        assertEquals(current, current.transform(IntSize.Zero, viewport, center, center, 1.2f))
        assertEquals(current, current.transform(viewport, viewport, center, center, Float.NaN))
        assertEquals(current, current.transform(viewport, viewport, center, center, 0f))
    }
}
