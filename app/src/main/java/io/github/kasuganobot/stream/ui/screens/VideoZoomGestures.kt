package io.github.kasuganobot.stream.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ZoomOutMap
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.kasuganobot.stream.core.model.VideoAspectMode
import io.github.kasuganobot.stream.player.VideoZoomState
import io.github.kasuganobot.stream.player.computeVideoViewportDimensions
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.delay

/** Only take the gesture once a second finger arrives. The last finger must not become a tap. */
internal fun Modifier.videoZoomGestures(
    state: VideoZoomState,
    enabled: Boolean,
    videoSize: Pair<Int, Int>,
    mode: VideoAspectMode
): Modifier = pointerInput(state, enabled, videoSize, mode) {
    if (!enabled) return@pointerInput
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        val initial = state.transform
        val viewport = size
        val (width, height) = computeVideoViewportDimensions(
            viewport.width, viewport.height, videoSize.first, videoSize.second, mode
        )
        val picture = IntSize(width, height)
        var claimed = false
        var completed = false
        var ended = false
        var focus = Offset.Zero
        var span = 0f
        try {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val pressed = event.changes.filter { it.pressed }
                if (pressed.size >= 2) claimed = true
                if (claimed) {
                    if (event.changes.any { it.isConsumed }) break
                    event.changes.forEach { it.consume() }
                    if (pressed.size != 2 || size != viewport) ended = true
                    if (!ended) {
                        val first = pressed[0].position
                        val second = pressed[1].position
                        val midpoint = (first + second) / 2f
                        val distance = (first - second).getDistance()
                        if (span == 0f) {
                            if (distance >= viewConfiguration.touchSlop) {
                                span = distance
                                focus = midpoint
                            }
                        } else {
                            val slop = viewConfiguration.touchSlop
                            val pinch = abs(distance - span) > slop && (distance > span || initial.scale > 1f)
                            val pan = initial.scale > 1f && (midpoint - focus).getDistance() > slop
                            if (state.inProgress || pinch || pan) {
                                state.inProgress = true
                                val ratio = if (initial.scale > 1f && abs(distance - span) < slop * 0.4f) {
                                    1f
                                } else {
                                    distance.coerceAtLeast(1f) / span
                                }
                                state.transform = initial.transform(viewport, picture, focus, midpoint, ratio)
                            }
                        }
                    }
                }
                if (pressed.isEmpty()) {
                    completed = true
                    break
                }
            }
        } finally {
            if (state.inProgress) {
                if (!completed) state.transform = initial
                state.inProgress = false
            }
        }
    }
}

@Composable
internal fun BoxScope.VideoZoomControls(state: VideoZoomState, controlsVisible: Boolean, inlineRestore: Boolean) {
    val active = state.inProgress
    val zoomed = state.zoomed
    var showAfterPinch by remember(state) { mutableStateOf(false) }
    LaunchedEffect(active, zoomed) {
        showAfterPinch = zoomed && !active
        if (showAfterPinch) {
            delay(3_500L)
            showAfterPinch = false
        }
    }
    if (inlineRestore || (!active && (!zoomed || !(controlsVisible || showAfterPinch)))) return
    val factor = String.format(Locale.ROOT, "%.2f×", state.transform.scale)
    if (active) {
        Surface(
            modifier = Modifier.align(Alignment.Center),
            color = Color.Black.copy(alpha = 0.72f),
            shape = CircleShape
        ) {
            Text(factor, Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        }
    } else {
        Surface(
            onClick = state::reset,
            modifier = Modifier.align(Alignment.BottomCenter)
                .padding(bottom = if (controlsVisible) 62.dp else 10.dp),
            color = Color.Black.copy(alpha = 0.75f),
            shape = CircleShape,
            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.32f))
        ) {
            Row(Modifier.padding(horizontal = 14.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.ZoomOutMap, contentDescription = null, Modifier.size(17.dp), tint = Color.White)
                Text("还原画面", Modifier.padding(horizontal = 7.dp), color = Color.White, fontSize = 13.sp)
                Text(factor, color = Color(0xFF75E6F7), fontSize = 12.sp)
            }
        }
    }
}
