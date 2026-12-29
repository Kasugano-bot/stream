package io.github.kasuganobot.stream.ui.screens

import android.net.Uri
import android.os.Bundle
import android.view.SurfaceView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import io.github.kasuganobot.stream.core.model.ThemeModePreference
import io.github.kasuganobot.stream.player.RecordingVoiceProcessor
import io.github.kasuganobot.stream.player.ReplayAudioMode
import io.github.kasuganobot.stream.player.createRecordingPlayer
import io.github.kasuganobot.stream.player.probeRecordedFlv
import io.github.kasuganobot.stream.ui.components.UiFormatters
import io.github.kasuganobot.stream.ui.theme.PureStreamExpressiveTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.util.concurrent.atomic.AtomicBoolean

internal fun Uri.isLocalRecording(packageName: String) = scheme == "content" &&
    (authority == "media" || authority == "${packageName}.fileprovider")

/** Private, read-only playback for existing recordings. No network or live-player connection. */
@OptIn(UnstableApi::class)
internal class RecordingReplayActivity : ComponentActivity() {
    private val voice = RecordingVoiceProcessor()
    private var player by mutableStateOf<ExoPlayer?>(null)
    private var error by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent.data
        if (uri == null || !uri.isLocalRecording(packageName)) {
            finish()
            return
        }
        enableEdgeToEdge()
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
        val duration = intent.getLongExtra(DURATION, 0L).coerceIn(0, Int.MAX_VALUE.toLong())
        setContent {
            PureStreamExpressiveTheme(themeMode = ThemeModePreference.DARK) {
                ReplayScreen(player, voice, duration, error, ::finish)
            }
        }
        lifecycleScope.launch {
            try {
                val info = withContext(Dispatchers.IO) {
                    checkNotNull(contentResolver.openInputStream(uri)).use { probeRecordedFlv(it) }
                }
                // Home can arrive before storage responds. Defer decoder allocation and
                // buffering until the replay is visible again.
                lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.STARTED) }
                val videoOnly = AtomicBoolean(false)
                val exo = createRecordingPlayer(this@RecordingReplayActivity, info, voice, videoOnly)
                player = exo
                val item = MediaItem.fromUri(uri)
                var prepared = false
                var retryQueued = false
                fun retryUnconfirmedAudio(): Boolean {
                    if (retryQueued) return true
                    if (info?.unconfirmedAudio != true || prepared || videoOnly.get()) return false
                    retryQueued = true
                    // Always attempt the declared audio first. Its configuration might
                    // simply be farther into the recording than the bounded probe.
                    lifecycleScope.launch {
                        yield() // Let the failed player's callback finish before preparing again.
                        lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.STARTED) }
                        retryQueued = false
                        if (player === exo && !isFinishing && !prepared) {
                            videoOnly.set(true)
                            try {
                                exo.setMediaItem(item)
                                exo.prepare()
                            } catch (_: IllegalStateException) {
                                error = "无法读取录像，请确认文件仍在设备上"
                            }
                        }
                    }
                    return true
                }
                exo.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_READY) prepared = true
                    }

                    override fun onPlayerError(playbackError: PlaybackException) {
                        if (!retryUnconfirmedAudio()) error = "无法解码这段录像，请返回录像库使用「播放」"
                    }
                })
                exo.setMediaItem(item)
                exo.playWhenReady = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                exo.prepare()
                if (info?.unconfirmedAudio == true) {
                    lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                        if (prepared || error != null) return@repeatOnLifecycle
                        delay(8_000)
                        if (!prepared && exo.playbackState == Player.STATE_BUFFERING) {
                            retryUnconfirmedAudio()
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "无法读取录像，请确认文件仍在设备上"
            }
        }
    }

    override fun onStop() {
        player?.pause()
        super.onStop()
    }

    override fun onDestroy() {
        player?.release()
        player = null
        super.onDestroy()
    }

    companion object {
        const val DURATION = "durationSec"
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun ReplayScreen(
    player: ExoPlayer?,
    voice: RecordingVoiceProcessor,
    durationSec: Long,
    error: String?,
    back: () -> Unit
) {
    var controls by remember { mutableStateOf(true) }
    var menu by remember { mutableStateOf(false) }
    var mode by remember { mutableStateOf(voice.mode) }
    var playing by remember { mutableStateOf(false) }
    var hasVideo by remember { mutableStateOf(false) }
    var state by remember { mutableIntStateOf(Player.STATE_IDLE) }
    var channels by remember { mutableIntStateOf(0) }
    var aspect by remember { mutableFloatStateOf(16f / 9f) }
    var interaction by remember { mutableIntStateOf(0) }
    var seeking by remember { mutableStateOf<Float?>(null) }

    DisposableEffect(player) {
        fun update() {
            if (player == null) return
            playing = player.isPlaying
            state = player.playbackState
            hasVideo = player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)
            val count = player.audioFormat?.channelCount ?: 0
            if (channels != count) {
                channels = count
                menu = false
                if (count == 1 && (mode == ReplayAudioMode.LEFT || mode == ReplayAudioMode.RIGHT)) {
                    mode = ReplayAudioMode.ORIGINAL
                    voice.mode = mode
                }
            }
            val size = player.videoSize
            if (size.width > 0 && size.height > 0) {
                aspect = size.width.toFloat() * size.pixelWidthHeightRatio / size.height
            }
            if (!playing || !hasVideo) controls = true
        }
        val events = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) = update()
        }
        update()
        player?.addListener(events)
        onDispose { player?.removeListener(events) }
    }
    LaunchedEffect(playing, controls, menu, interaction, seeking != null, hasVideo) {
        if (controls && playing && hasVideo && !menu && seeking == null) {
            delay(4_000)
            controls = false
        }
    }
    Box(
        Modifier.fillMaxSize().background(Color.Black),
        contentAlignment = Alignment.Center
    ) {
        if (player != null && error == null) {
            AndroidView(
                factory = { context -> SurfaceView(context).also(player::setVideoSurfaceView) },
                modifier = Modifier.aspectRatio(aspect),
                onRelease = { player.clearVideoSurfaceView(it) },
                update = { it.keepScreenOn = playing && hasVideo }
            )
            Box(Modifier.fillMaxSize().clickable(
                interactionSource = null, indication = null, onClickLabel = "显示或隐藏播放控件"
            ) { if (hasVideo) controls = !controls })
        }
        if (error != null) {
            Text(error, Modifier.safeDrawingPadding().padding(24.dp), color = Color.White)
        } else if (player == null || state == Player.STATE_BUFFERING) {
            CircularProgressIndicator()
        } else if (state == Player.STATE_READY && !hasVideo) {
            Text("仅音频", color = Color.White)
        }
        if (controls || error != null) {
            Row(
                Modifier.align(Alignment.TopStart).safeDrawingPadding().padding(8.dp)
                    .background(Color.Black.copy(alpha = 0.62f), RoundedCornerShape(26.dp)),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = back) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回录像库", tint = Color.White)
                }
                Text("人声回放", Modifier.padding(end = 18.dp), color = Color.White)
            }
            if (error == null && player != null) {
                Column(
                    Modifier.align(Alignment.BottomCenter).safeDrawingPadding().padding(8.dp)
                        .widthIn(max = 640.dp).fillMaxWidth()
                        .background(Color.Black.copy(alpha = 0.8f), RoundedCornerShape(24.dp))
                        .padding(horizontal = 8.dp, vertical = 3.dp)
                ) {
                    var position by remember { mutableLongStateOf(player.currentPosition.coerceAtLeast(0)) }
                    LaunchedEffect(playing, state, interaction) {
                        do {
                            position = player.currentPosition.coerceAtLeast(0)
                            if (playing) delay(400)
                        } while (playing)
                    }
                    val duration = player.duration.takeIf { it > 0 } ?: durationSec * 1_000
                    if (duration > 0 && player.isCurrentMediaItemSeekable) {
                        val slider = remember { SliderState() }
                        LaunchedEffect(position, duration) {
                            if (seeking == null) slider.value = (position.toFloat() / duration).coerceIn(0f, 1f)
                        }
                        Slider(
                            state = slider,
                            onValueChange = {
                                slider.value = it
                                seeking = it
                            },
                            onValueChangeFinished = {
                                seeking?.let { player.seekTo((it * duration).toLong()) }
                                seeking = null
                                interaction++
                            },
                            modifier = Modifier.padding(horizontal = 10.dp)
                        )
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        val ended = state == Player.STATE_ENDED
                        IconButton(onClick = {
                            interaction++
                            if (ended) {
                                player.seekTo(0)
                                player.play()
                            } else if (player.playWhenReady) player.pause() else player.play()
                        }) {
                            val pause = !ended && player.playWhenReady
                            Icon(
                                when {
                                    ended -> Icons.Filled.Replay
                                    pause -> Icons.Filled.Pause
                                    else -> Icons.Filled.PlayArrow
                                },
                                when {
                                    ended -> "重新播放"
                                    pause -> "暂停回放"
                                    else -> "继续回放"
                                },
                                tint = Color.White
                            )
                        }
                        val current = seeking?.let { (it * duration).toLong() } ?: position
                        val clock = UiFormatters.formatDurationClock(current / 1_000)
                        val total = if (duration > 0) " / " + UiFormatters.formatDurationClock(duration / 1_000) else ""
                        Text(
                            clock + total, Modifier.weight(1f), color = Color.White,
                            style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                        Box {
                            val supported = channels in 1..2
                            TextButton(onClick = { menu = true }, enabled = supported) {
                                Text(when {
                                    supported -> mode.title
                                    state != Player.STATE_READY -> "音频"
                                    channels <= 0 -> "无可用音轨"
                                    else -> "多声道原声"
                                })
                                if (supported) Icon(Icons.Filled.ArrowDropDown, "切换声道")
                            }
                            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                for (option in ReplayAudioMode.entries) {
                                    if (channels == 1 && (option == ReplayAudioMode.LEFT || option == ReplayAudioMode.RIGHT)) continue
                                    DropdownMenuItem(
                                        text = { Text(option.title) },
                                        trailingIcon = {
                                            if (mode == option) Icon(Icons.Filled.Check, "当前模式")
                                        },
                                        onClick = {
                                            voice.mode = option
                                            mode = option
                                            menu = false
                                            interaction++
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
