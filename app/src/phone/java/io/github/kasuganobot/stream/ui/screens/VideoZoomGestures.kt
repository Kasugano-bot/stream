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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.kasuganobot.stream.core.model.VideoAspectMode
import io.github.kasuganobot.stream.player.VideoPinch
import io.github.kasuganobot.stream.player.VideoZoomState
import io.github.kasuganobot.stream.player.computeVideoViewportDimensions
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
        var pinch: VideoPinch? = null
        var completed = false
        var ended = false
        try {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val changes = event.changes
                // Single-finger taps and swipes need neither a list nor a viewport calculation.
                if (pinch == null) {
                    if (changes.size == 1) {
                        if (!changes[0].pressed) break
                        continue
                    }
                    if (changes.none { it.pressed }) break
                    if (changes.count { it.pressed } < 2) continue
                    val (width, height) = computeVideoViewportDimensions(
                        viewport.width, viewport.height, videoSize.first, videoSize.second, mode
                    )
                    pinch = VideoPinch(viewport, IntSize(width, height), viewConfiguration.touchSlop, initial)
                }
                if (changes.any { it.isConsumed }) break
                changes.forEach { it.consume() }
                if (changes.size != 2 || changes.any { !it.pressed } || size != viewport) ended = true
                if (!ended) {
                    val first = changes[0].position
                    val second = changes[1].position
                    pinch.move((first + second) / 2f, (first - second).getDistance())?.let {
                        state.inProgress = true
                        state.transform = it
                    }
                }
                if (changes.none { it.pressed }) {
                    completed = true
                    break
                }
            }
        } finally {
            state.finish(initial, completed)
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
    val percent = state.percent
    val factor = remember(percent) { "${percent / 100}.${(percent % 100).toString().padStart(2, '0')}×" }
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
