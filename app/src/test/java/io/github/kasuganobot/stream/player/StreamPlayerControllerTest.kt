package io.github.kasuganobot.stream.player

import android.content.ContextWrapper
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import io.github.kasuganobot.stream.core.model.DecodeMode
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.model.StreamCandidateUrl
import io.github.kasuganobot.stream.core.model.StreamFormat
import io.github.kasuganobot.stream.core.model.StreamLine
import io.github.kasuganobot.stream.core.model.StreamQuality
import java.lang.reflect.Proxy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalCoroutinesApi::class)
class StreamPlayerControllerTest {

    private class FakeExoPlayerHandle(
        val createdWithMode: DecodeMode
    ) {
        val listeners = ArrayList<Player.Listener>()
        val analyticsListeners = ArrayList<AnalyticsListener>()
        var playWhenReady: Boolean = false
        var playbackState: Int = Player.STATE_IDLE
        var isPlayingFlag: Boolean = false
        var volume: Float = 1.0f
        var boundTextureView: TextureView? = null
        var videoFrameMetadataListener: VideoFrameMetadataListener? = null
        var clearedTextureViewCount: Int = 0
        var setMediaSourceCount: Int = 0
        var prepareCount: Int = 0
        var stopCount: Int = 0
        var clearMediaItemsCount: Int = 0
        var releaseCount: Int = 0

        fun emitPlaybackState(state: Int) {
            playbackState = state
            ArrayList(listeners).forEach { it.onPlaybackStateChanged(state) }
        }

        fun emitIsPlaying(playing: Boolean) {
            isPlayingFlag = playing
            ArrayList(listeners).forEach { it.onIsPlayingChanged(playing) }
        }

        fun emitVideoSize(width: Int, height: Int) {
            val size = VideoSize(width, height)
            ArrayList(listeners).forEach { it.onVideoSizeChanged(size) }
        }

        val proxy: ExoPlayer = Proxy.newProxyInstance(
            ExoPlayer::class.java.classLoader,
            arrayOf(ExoPlayer::class.java)
        ) { self, method, args ->
            when (method.name) {
                "addListener" -> {
                    (args?.getOrNull(0) as? Player.Listener)?.let { listeners.add(it) }
                    null
                }
                "removeListener" -> {
                    (args?.getOrNull(0) as? Player.Listener)?.let { listeners.remove(it) }
                    null
                }
                "addAnalyticsListener" -> {
                    (args?.getOrNull(0) as? AnalyticsListener)?.let { analyticsListeners.add(it) }
                    null
                }
                "removeAnalyticsListener" -> {
                    (args?.getOrNull(0) as? AnalyticsListener)?.let { analyticsListeners.remove(it) }
                    null
                }
                "getPlayWhenReady" -> playWhenReady
                "setPlayWhenReady" -> {
                    playWhenReady = args?.getOrNull(0) as? Boolean ?: false
                    null
                }
                "getPlaybackState" -> playbackState
                "isPlaying" -> isPlayingFlag
                "play" -> {
                    playWhenReady = true
                    isPlayingFlag = true
                    null
                }
                "pause" -> {
                    playWhenReady = false
                    isPlayingFlag = false
                    null
                }
                "getVolume" -> volume
                "setVolume" -> {
                    volume = args?.getOrNull(0) as? Float ?: 1.0f
                    null
                }
                "setVideoTextureView" -> {
                    boundTextureView = args?.getOrNull(0) as? TextureView
                    null
                }
                "clearVideoTextureView" -> {
                    val target = args?.getOrNull(0) as? TextureView
                    if (target == null || boundTextureView === target) {
                        boundTextureView = null
                    }
                    clearedTextureViewCount += 1
                    null
                }
                "setVideoFrameMetadataListener" -> {
                    videoFrameMetadataListener = args?.getOrNull(0) as? VideoFrameMetadataListener
                    null
                }
                "clearVideoFrameMetadataListener" -> {
                    val target = args?.getOrNull(0) as? VideoFrameMetadataListener
                    if (target == null || videoFrameMetadataListener === target) {
                        videoFrameMetadataListener = null
                    }
                    null
                }
                "setMediaSource" -> {
                    setMediaSourceCount += 1
                    null
                }
                "prepare" -> {
                    prepareCount += 1
                    playbackState = Player.STATE_BUFFERING
                    null
                }
                "stop" -> {
                    stopCount += 1
                    isPlayingFlag = false
                    playbackState = Player.STATE_IDLE
                    null
                }
                "clearMediaItems" -> {
                    clearMediaItemsCount += 1
                    null
                }
                "release" -> {
                    releaseCount += 1
                    isPlayingFlag = false
                    playbackState = Player.STATE_IDLE
                    null
                }
                "equals" -> self === args?.getOrNull(0)
                "hashCode" -> System.identityHashCode(this)
                "toString" -> "FakeExoPlayer($createdWithMode)"
                else -> defaultReturnValue(method.returnType, self)
            }
        } as ExoPlayer

        private fun defaultReturnValue(returnType: Class<*>, self: Any): Any? = when {
            returnType == Void.TYPE -> null
            returnType == Boolean::class.javaPrimitiveType -> false
            returnType == Int::class.javaPrimitiveType -> 0
            returnType == Long::class.javaPrimitiveType -> 0L
            returnType == Float::class.javaPrimitiveType -> 0f
            returnType == Double::class.javaPrimitiveType -> 0.0
            returnType == Byte::class.javaPrimitiveType -> 0.toByte()
            returnType == Short::class.javaPrimitiveType -> 0.toShort()
            returnType == Char::class.javaPrimitiveType -> 0.toChar()
            returnType.isAssignableFrom(ExoPlayer::class.java) -> self
            else -> null
        }
    }

    private val dummyCallFactory = Call.Factory { _: Request ->
        throw UnsupportedOperationException("Network must not be hit directly in controller unit test")
    }

    private fun fakeMediaSource(): MediaSource = Proxy.newProxyInstance(
        MediaSource::class.java.classLoader,
        arrayOf(MediaSource::class.java)
    ) { self, method, args ->
        when (method.name) {
            "equals" -> self === args?.getOrNull(0)
            "hashCode" -> System.identityHashCode(self)
            "toString" -> "FakeMediaSource"
            else -> null
        }
    } as MediaSource

    private fun sampleStream(
        roomId: String = "7734200",
        url: String = "https://example.com/live/$roomId.flv",
        format: StreamFormat = StreamFormat.FLV,
        expiresAtEpochSec: Long? = null
    ): PlayableStream {
        val quality = StreamQuality(id = "10000", name = "原画")
        val line = StreamLine(id = "line1", name = "线路 1")
        return PlayableStream(
            platform = Platform.BILIBILI,
            roomId = roomId,
            realRoomId = roomId,
            qualities = listOf(quality),
            lines = listOf(line),
            currentQuality = quality,
            currentLine = line,
            url = url,
            format = format,
            expiresAtEpochSec = expiresAtEpochSec
        )
    }

    @Test
    fun `setDecodeMode while stopped updates state without allocating idle ExoPlayer`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val createdPlayers = ArrayList<FakeExoPlayerHandle>()

        val controller = StreamPlayerController(
            context = ContextWrapper(null),
            callFactory = dummyCallFactory,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            exoPlayerFactory = { mode ->
                FakeExoPlayerHandle(mode).also { createdPlayers.add(it) }.proxy
            },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() }
        )

        assertNull(controller.exoPlayer.value)
        assertNull(controller.currentStream.value)
        assertEquals(0, createdPlayers.size)

        // Switching decode mode before any room is opened must NOT allocate an ExoPlayer
        controller.setDecodeMode(DecodeMode.SOFTWARE_ONLY)
        assertEquals(DecodeMode.SOFTWARE_ONLY, controller.decodeMode.value)
        assertEquals(DecodeMode.SOFTWARE_ONLY, controller.codecSelector.mode)
        assertTrue(controller.isSoftwareDecodingActive.value)
        assertNull(controller.exoPlayer.value)
        assertEquals(0, createdPlayers.size)

        // Calling play/togglePlayPause while stopped must also not allocate an idle ExoPlayer
        controller.play()
        controller.togglePlayPause()
        assertNull(controller.exoPlayer.value)
        assertEquals(0, createdPlayers.size)

        // Opening a stream allocates a player with the chosen SOFTWARE_ONLY mode
        val stream = sampleStream()
        controller.playStream(stream)
        assertEquals(1, createdPlayers.size)
        assertEquals(DecodeMode.SOFTWARE_ONLY, createdPlayers.single().createdWithMode)
        assertNotNull(controller.exoPlayer.value)
        assertEquals(stream, controller.currentStream.value)

        // Stopping releases the ExoPlayer; changing decode mode afterwards still allocates zero players
        controller.stop()
        assertNull(controller.exoPlayer.value)
        assertNull(controller.currentStream.value)
        assertEquals(1, createdPlayers.single().releaseCount)
        assertEquals(1, createdPlayers.single().stopCount)
        assertEquals(1, createdPlayers.single().clearMediaItemsCount)
        assertFalse(createdPlayers.single().playWhenReady)
        assertTrue(createdPlayers.single().listeners.isEmpty())
        assertTrue(createdPlayers.single().analyticsListeners.isEmpty())

        controller.setDecodeMode(DecodeMode.HARDWARE_DEFAULT)
        assertEquals(DecodeMode.HARDWARE_DEFAULT, controller.decodeMode.value)
        assertFalse(controller.isSoftwareDecodingActive.value)
        assertNull(controller.exoPlayer.value)
        assertEquals(1, createdPlayers.size)
    }

    @Test
    fun `stop cancels in-flight reload renewal so completing after stop never resurrects playback`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val createdPlayers = ArrayList<FakeExoPlayerHandle>()
        val controller = StreamPlayerController(
            context = ContextWrapper(null),
            callFactory = dummyCallFactory,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            exoPlayerFactory = { mode ->
                FakeExoPlayerHandle(mode).also { createdPlayers.add(it) }.proxy
            },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() }
        )

        val initial = sampleStream(url = "https://example.com/live/initial.flv")
        val renewed = sampleStream(url = "https://example.com/live/renewed.flv")
        val renewStarted = CompletableDeferred<Unit>()
        val renewGate = CompletableDeferred<PlayableStream?>()

        controller.playStream(
            stream = initial,
            onRenewStream = {
                renewStarted.complete(Unit)
                // Simulate a network extractor catching internal exceptions and returning a stream anyway
                runCatching { renewGate.await() }.getOrDefault(renewed)
            }
        )
        assertEquals(1, createdPlayers.size)

        // Trigger async reload and let it enter onRenewStream
        controller.reload()
        runCurrent()
        assertTrue(renewStarted.isCompleted)

        // User exits live room while renewal network call is still in-flight
        controller.stop()
        assertNull(controller.currentStream.value)
        assertNull(controller.exoPlayer.value)
        assertEquals(1, createdPlayers[0].releaseCount)

        // Network call finishes AFTER stop()
        renewGate.complete(renewed)
        advanceUntilIdle()

        // Playback and _currentStream must remain completely null / stopped!
        assertNull(controller.currentStream.value)
        assertNull(controller.exoPlayer.value)
        assertFalse(controller.isPlaying.value)
        assertFalse(controller.isBuffering.value)
        assertEquals(1, createdPlayers.size)
    }

    @Test
    fun `stop cancels in-flight error recovery and EOF renewals without resurrecting audio or video`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val createdPlayers = ArrayList<FakeExoPlayerHandle>()
        val controller = StreamPlayerController(
            context = ContextWrapper(null),
            callFactory = dummyCallFactory,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            exoPlayerFactory = { mode ->
                FakeExoPlayerHandle(mode).also { createdPlayers.add(it) }.proxy
            },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() }
        )

        val initial = sampleStream(url = "https://example.com/live/err_initial.flv")
        val renewed = sampleStream(url = "https://example.com/live/err_renewed.flv")
        val errorRenewGate = CompletableDeferred<PlayableStream?>()
        var renewInvocations = 0

        controller.playStream(
            stream = initial,
            onRenewStream = {
                renewInvocations += 1
                runCatching { errorRenewGate.await() }.getOrDefault(renewed)
            }
        )
        val firstPlayer = createdPlayers.single()
        val listener = firstPlayer.listeners.single()

        // Simulate HTTP 403 / expired stream error triggering 400ms backoff + async onRenewStream
        val ioError = PlaybackException(
            "HTTP 403",
            null,
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
        )
        listener.onPlayerError(ioError)

        // Advance past the 400ms backoff so onRenewStream is actively awaiting network IO
        advanceTimeBy(450L)
        runCurrent()
        assertEquals(1, renewInvocations)

        // User presses Back -> stop() runs while error-recovery renewal is in-flight
        controller.stop()
        errorRenewGate.complete(renewed)
        advanceUntilIdle()

        assertNull(controller.currentStream.value)
        assertNull(controller.exoPlayer.value)
        assertNull(controller.playerError.value)
        assertFalse(controller.isPlaying.value)
        assertFalse(controller.isBuffering.value)
        assertEquals(1, createdPlayers.size)

        // Now open a second stream, trigger STATE_ENDED renewal, and stop() mid-renewal
        val eofGate = CompletableDeferred<PlayableStream?>()
        controller.playStream(
            stream = initial,
            onRenewStream = {
                runCatching { eofGate.await() }.getOrDefault(renewed)
            }
        )
        assertEquals(2, createdPlayers.size)
        val secondListener = createdPlayers[1].listeners.single()
        secondListener.onPlaybackStateChanged(Player.STATE_ENDED)
        runCurrent()

        controller.stop()
        eofGate.complete(renewed)
        advanceUntilIdle()

        assertNull(controller.currentStream.value)
        assertNull(controller.exoPlayer.value)
        assertEquals(2, createdPlayers.size)
        assertEquals(1, createdPlayers[1].releaseCount)
    }

    @Test
    fun `stop cancels proactive HLS renewal and detaches bound TextureView cleanly`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val createdPlayers = ArrayList<FakeExoPlayerHandle>()
        val controller = StreamPlayerController(
            context = ContextWrapper(null),
            callFactory = dummyCallFactory,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            exoPlayerFactory = { mode ->
                FakeExoPlayerHandle(mode).also { createdPlayers.add(it) }.proxy
            },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() }
        )

        val textureView = TextureView(ContextWrapper(null))
        controller.bindTextureView(textureView)

        val hlsInitial = sampleStream(
            url = "https://example.com/live/playlist.m3u8",
            format = StreamFormat.HLS,
            expiresAtEpochSec = (System.currentTimeMillis() / 1000L) + 10L
        )
        val hlsRenewed = sampleStream(
            url = "https://example.com/live/playlist_fresh.m3u8",
            format = StreamFormat.HLS,
            expiresAtEpochSec = (System.currentTimeMillis() / 1000L) + 300L
        )
        val hlsGate = CompletableDeferred<PlayableStream?>()

        controller.playStream(
            stream = hlsInitial,
            onRenewStream = {
                runCatching { hlsGate.await() }.getOrDefault(hlsRenewed)
            }
        )

        val playerHandle = createdPlayers.single()
        assertSame(textureView, playerHandle.boundTextureView)

        // Advance 15s minimum HLS proactive renewal delay so renewal coroutine enters onRenewStream
        advanceTimeBy(15_500L)
        runCurrent()

        // Stop before HLS renewal returns
        controller.stop()
        assertNull(playerHandle.boundTextureView)
        assertTrue(playerHandle.clearedTextureViewCount >= 1)
        assertEquals(1, playerHandle.releaseCount)

        hlsGate.complete(hlsRenewed)
        advanceUntilIdle()

        assertNull(controller.currentStream.value)
        assertNull(controller.exoPlayer.value)
        assertEquals(1, createdPlayers.size)

        // Starting a fresh stream later re-attaches the still-mounted TextureView to the new ExoPlayer
        controller.playStream(hlsRenewed)
        assertEquals(2, createdPlayers.size)
        assertSame(textureView, createdPlayers[1].boundTextureView)
        controller.release()
    }

    @Test
    fun `mid-playback STATE_BUFFERING for 1500ms recovering to STATE_READY does not trigger stall refresh`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val createdPlayers = ArrayList<FakeExoPlayerHandle>()
        var renewInvocations = 0

        val controller = StreamPlayerController(
            context = ContextWrapper(null),
            callFactory = dummyCallFactory,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            exoPlayerFactory = { mode ->
                FakeExoPlayerHandle(mode).also { createdPlayers.add(it) }.proxy
            },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() },
            clockMs = { testScheduler.currentTime }
        )

        val initial = sampleStream(url = "https://example.com/live/room_buf_ok.flv")
        controller.playStream(
            stream = initial,
            onRenewStream = {
                renewInvocations += 1
                sampleStream(url = "https://example.com/live/room_buf_renewed.flv")
            }
        )
        val player = createdPlayers.single()
        assertNotNull(player.videoFrameMetadataListener)

        // Stream enters STATE_READY and starts playing normally
        advanceTimeBy(300L)
        player.emitPlaybackState(Player.STATE_READY)
        player.emitIsPlaying(true)
        runCurrent()

        // Mid-playback rebuffer lasts 1,500 ms (< 2,000 ms threshold), then recovers to STATE_READY
        player.emitPlaybackState(Player.STATE_BUFFERING)
        runCurrent()
        advanceTimeBy(1_500L)
        runCurrent()
        assertEquals(0, controller.stallRecoveryCount.value)
        assertNull(controller.stallRecoveryNotice.value)

        player.emitPlaybackState(Player.STATE_READY)
        runCurrent()

        // Advance well past 2,000 ms after recovery; no stall recovery must fire
        advanceTimeBy(3_000L)
        runCurrent()
        assertEquals(0, controller.stallRecoveryCount.value)
        assertEquals(0, renewInvocations)
        assertNull(controller.stallRecoveryNotice.value)
        assertEquals(1, player.prepareCount)

        controller.release()
        assertNull(player.videoFrameMetadataListener)
    }

    @Test
    fun `mid-playback STATE_BUFFERING for 2000ms triggers auto-refresh and invokes onRenewStream`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val createdPlayers = ArrayList<FakeExoPlayerHandle>()
        val preparedUrls = ArrayList<String>()
        var renewInvocations = 0

        val controller = StreamPlayerController(
            context = ContextWrapper(null),
            callFactory = dummyCallFactory,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            exoPlayerFactory = { mode ->
                FakeExoPlayerHandle(mode).also { createdPlayers.add(it) }.proxy
            },
            mediaSourceBuilder = { _, candidate ->
                preparedUrls.add(candidate.url)
                fakeMediaSource()
            },
            clockMs = { testScheduler.currentTime }
        )

        val initial = sampleStream(url = "https://cdn1.example.com/live/stall.flv?token=1")
        val renewed = sampleStream(url = "https://cdn1.example.com/live/stall.flv?token=2")

        controller.playStream(
            stream = initial,
            onRenewStream = {
                renewInvocations += 1
                renewed
            }
        )
        val player = createdPlayers.single()
        assertEquals(listOf("https://cdn1.example.com/live/stall.flv?token=1"), preparedUrls)

        // Reach STATE_READY first so subsequent buffering is mid-playback
        advanceTimeBy(200L)
        player.emitPlaybackState(Player.STATE_READY)
        player.emitIsPlaying(true)
        runCurrent()

        // Enter mid-playback STATE_BUFFERING
        player.emitPlaybackState(Player.STATE_BUFFERING)
        runCurrent()

        // At 1,999 ms: still waiting for full 2,000 ms window
        advanceTimeBy(1_999L)
        runCurrent()
        assertEquals(0, controller.stallRecoveryCount.value)
        assertEquals(0, renewInvocations)

        // At 2,000 ms: stall auto-refresh triggers!
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(1, controller.stallRecoveryCount.value)
        assertEquals(1, renewInvocations)
        assertEquals(StreamPlayerController.STALL_RECOVERY_NOTICE_TEXT, controller.stallRecoveryNotice.value)
        assertEquals(renewed, controller.currentStream.value)
        assertEquals(
            listOf(
                "https://cdn1.example.com/live/stall.flv?token=1",
                "https://cdn1.example.com/live/stall.flv?token=2"
            ),
            preparedUrls
        )
        assertEquals(2, player.prepareCount)

        controller.release()
    }

    @Test
    fun `silent frozen video frame in STATE_READY for 2000ms triggers auto-refresh and auto-clears notice on recovery`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val createdPlayers = ArrayList<FakeExoPlayerHandle>()
        val preparedUrls = ArrayList<String>()
        var renewInvocations = 0

        val controller = StreamPlayerController(
            context = ContextWrapper(null),
            callFactory = dummyCallFactory,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            exoPlayerFactory = { mode ->
                FakeExoPlayerHandle(mode).also { createdPlayers.add(it) }.proxy
            },
            mediaSourceBuilder = { _, candidate ->
                preparedUrls.add(candidate.url)
                fakeMediaSource()
            },
            clockMs = { testScheduler.currentTime }
        )

        val line1 = StreamLine(id = "cdn1", name = "线路 1")
        val line2 = StreamLine(id = "cdn2", name = "线路 2")
        val quality = StreamQuality(id = "10000", name = "原画")
        val multiCdnInitial = PlayableStream(
            platform = Platform.HUYA,
            roomId = "880205",
            realRoomId = "880205",
            qualities = listOf(quality),
            lines = listOf(line1, line2),
            currentQuality = quality,
            currentLine = line1,
            url = "https://cdn1.huya.com/live/880205.flv?sig=old",
            candidateUrls = listOf(
                StreamCandidateUrl(line1, "https://cdn1.huya.com/live/880205.flv?sig=old", StreamFormat.FLV),
                StreamCandidateUrl(line2, "https://cdn2.huya.com/live/880205.flv?sig=old", StreamFormat.FLV)
            ),
            format = StreamFormat.FLV
        )
        val multiCdnRenewed = multiCdnInitial.copy(
            url = "https://cdn1.huya.com/live/880205.flv?sig=fresh",
            candidateUrls = listOf(
                StreamCandidateUrl(line1, "https://cdn1.huya.com/live/880205.flv?sig=fresh", StreamFormat.FLV),
                StreamCandidateUrl(line2, "https://cdn2.huya.com/live/880205.flv?sig=fresh", StreamFormat.FLV)
            )
        )

        controller.playStream(
            stream = multiCdnInitial,
            onRenewStream = {
                renewInvocations += 1
                multiCdnRenewed
            }
        )
        val player = createdPlayers.single()

        // Active video playback: STATE_READY + isPlaying = true + 1920x1080 + initial rendered frame
        player.emitPlaybackState(Player.STATE_READY)
        player.emitIsPlaying(true)
        player.emitVideoSize(1920, 1080)
        controller.onVideoFrameRendered()
        runCurrent()

        // Zero new frames for 1,999 ms -> not yet stalled
        advanceTimeBy(1_999L)
        runCurrent()
        assertEquals(0, controller.stallRecoveryCount.value)
        assertNull(controller.stallRecoveryNotice.value)

        // Reaching 2,000 ms with 0 new frames triggers silent frozen-frame stall recovery & rotates CDN!
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(1, controller.stallRecoveryCount.value)
        assertEquals(1, renewInvocations)
        assertEquals(StreamPlayerController.STALL_RECOVERY_NOTICE_TEXT, controller.stallRecoveryNotice.value)
        assertEquals("https://cdn2.huya.com/live/880205.flv?sig=fresh", preparedUrls.last())

        // Recovered stream resumes smooth frame rendering -> notice auto-clears after ~2.5s
        player.emitPlaybackState(Player.STATE_READY)
        player.emitIsPlaying(true)
        player.emitVideoSize(1920, 1080)
        controller.onVideoFrameRendered()
        runCurrent()

        repeat(13) {
            advanceTimeBy(200L)
            controller.onVideoFrameRendered()
            runCurrent()
        }
        // 13 * 200ms = 2,600ms >= 2,500ms smooth playback -> notice auto-cleared and no extra refreshes
        assertNull(controller.stallRecoveryNotice.value)
        assertEquals(1, controller.stallRecoveryCount.value)

        controller.release()
    }

    @Test
    fun `continuous video frame rendering every 200ms for 6000ms never triggers stall refresh`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val createdPlayers = ArrayList<FakeExoPlayerHandle>()
        var renewInvocations = 0

        val controller = StreamPlayerController(
            context = ContextWrapper(null),
            callFactory = dummyCallFactory,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            exoPlayerFactory = { mode ->
                FakeExoPlayerHandle(mode).also { createdPlayers.add(it) }.proxy
            },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() },
            clockMs = { testScheduler.currentTime }
        )

        controller.playStream(
            stream = sampleStream(url = "https://example.com/live/smooth_60fps.flv"),
            onRenewStream = {
                renewInvocations += 1
                sampleStream(url = "https://example.com/live/unexpected.flv")
            }
        )
        val player = createdPlayers.single()
        player.emitPlaybackState(Player.STATE_READY)
        player.emitIsPlaying(true)
        player.emitVideoSize(1920, 1080)
        controller.onVideoFrameRendered()
        runCurrent()

        repeat(30) {
            advanceTimeBy(200L)
            controller.onVideoFrameRendered()
            runCurrent()
        }

        assertEquals(6_000L, testScheduler.currentTime)
        assertEquals(0, controller.stallRecoveryCount.value)
        assertEquals(0, renewInvocations)
        assertNull(controller.stallRecoveryNotice.value)
        assertEquals(1, player.prepareCount)

        controller.release()
    }

    @Test
    fun `pause stop or setAutoRefreshOnStall false prevents stall watchdog from firing after 10000ms`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val createdPlayers = ArrayList<FakeExoPlayerHandle>()
        var renewInvocations = 0

        val controller = StreamPlayerController(
            context = ContextWrapper(null),
            callFactory = dummyCallFactory,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            exoPlayerFactory = { mode ->
                FakeExoPlayerHandle(mode).also { createdPlayers.add(it) }.proxy
            },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() },
            clockMs = { testScheduler.currentTime }
        )

        val stream = sampleStream(url = "https://example.com/live/guard_checks.flv")

        // 1. User pause() during active playback must never trigger stall refresh even after 10,000 ms
        controller.playStream(
            stream = stream,
            onRenewStream = {
                renewInvocations += 1
                stream
            }
        )
        val firstPlayer = createdPlayers.single()
        firstPlayer.emitPlaybackState(Player.STATE_READY)
        firstPlayer.emitIsPlaying(true)
        firstPlayer.emitVideoSize(1920, 1080)
        controller.onVideoFrameRendered()
        runCurrent()

        controller.pause()
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(0, controller.stallRecoveryCount.value)
        assertEquals(0, renewInvocations)
        assertNull(controller.stallRecoveryNotice.value)

        // 2. setAutoRefreshOnStall(false) disables both frozen-frame and mid-playback buffering auto-refresh
        controller.setAutoRefreshOnStall(false)
        assertFalse(controller.autoRefreshOnStall.value)
        controller.play()
        firstPlayer.emitPlaybackState(Player.STATE_READY)
        firstPlayer.emitIsPlaying(true)
        firstPlayer.emitVideoSize(1920, 1080)
        controller.onVideoFrameRendered()
        runCurrent()

        // Frozen frames for 10,000 ms while setting is disabled -> 0 recoveries
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(0, controller.stallRecoveryCount.value)
        assertEquals(0, renewInvocations)

        // Mid-playback buffering for 10,000 ms while setting is disabled -> 0 recoveries
        firstPlayer.emitPlaybackState(Player.STATE_BUFFERING)
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(0, controller.stallRecoveryCount.value)
        assertEquals(0, renewInvocations)

        // 3. Re-enable setting, then user calls stop() -> 0 recoveries even after 10,000 ms
        controller.setAutoRefreshOnStall(true)
        assertTrue(controller.autoRefreshOnStall.value)
        controller.stop()
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(0, controller.stallRecoveryCount.value)
        assertEquals(0, renewInvocations)
        assertNull(controller.stallRecoveryNotice.value)

        controller.release()
    }

    @Test
    fun `initial connect buffering hang waits 6000ms and consecutive stall cap halts infinite loops`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val createdPlayers = ArrayList<FakeExoPlayerHandle>()
        val preparedUrls = ArrayList<String>()

        val controller = StreamPlayerController(
            context = ContextWrapper(null),
            callFactory = dummyCallFactory,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            exoPlayerFactory = { mode ->
                FakeExoPlayerHandle(mode).also { createdPlayers.add(it) }.proxy
            },
            mediaSourceBuilder = { _, candidate ->
                preparedUrls.add(candidate.url)
                fakeMediaSource()
            },
            clockMs = { testScheduler.currentTime }
        )

        val line1 = StreamLine(id = "cdn1", name = "线路 1")
        val line2 = StreamLine(id = "cdn2", name = "线路 2")
        val quality = StreamQuality(id = "10000", name = "原画")
        val deadRoomStream = PlayableStream(
            platform = Platform.DOUYU,
            roomId = "9999",
            realRoomId = "9999",
            qualities = listOf(quality),
            lines = listOf(line1, line2),
            currentQuality = quality,
            currentLine = line1,
            url = "https://cdn1.douyu.com/live/9999.flv",
            candidateUrls = listOf(
                StreamCandidateUrl(line1, "https://cdn1.douyu.com/live/9999.flv", StreamFormat.FLV),
                StreamCandidateUrl(line2, "https://cdn2.douyu.com/live/9999.flv", StreamFormat.FLV)
            ),
            format = StreamFormat.FLV
        )

        // No onRenewStream callback: verifies candidate rotation & cap safety
        controller.playStream(deadRoomStream, onRenewStream = null)

        // Normal 2.5s initial TLS/FLV handshake must NOT be interrupted
        advanceTimeBy(2_500L)
        runCurrent()
        assertEquals(0, controller.stallRecoveryCount.value)

        // Reaching 6,000 ms in initial STATE_BUFFERING triggers recovery #1 and rotates to cdn2
        advanceTimeBy(3_500L)
        runCurrent()
        assertEquals(1, controller.stallRecoveryCount.value)
        assertEquals("https://cdn2.douyu.com/live/9999.flv", preparedUrls.last())

        // Remaining dead connect attempts cap out cleanly at MAX_CONSECUTIVE_STALL_RECOVERIES (5)
        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals(StreamPlayerController.MAX_CONSECUTIVE_STALL_RECOVERIES, controller.stallRecoveryCount.value)
        assertNotNull(controller.playerError.value)
        assertNull(controller.stallRecoveryNotice.value)
        assertFalse(controller.isBuffering.value)

        controller.release()
    }

    @Test
    fun `smooth video rendering for 8000ms resets consecutive stall counter so long sessions keep recovering`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val createdPlayers = ArrayList<FakeExoPlayerHandle>()

        val controller = StreamPlayerController(
            context = ContextWrapper(null),
            callFactory = dummyCallFactory,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            exoPlayerFactory = { mode ->
                FakeExoPlayerHandle(mode).also { createdPlayers.add(it) }.proxy
            },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() },
            clockMs = { testScheduler.currentTime }
        )

        val stream = sampleStream(url = "https://example.com/live/long_session.flv")
        controller.playStream(stream, onRenewStream = { stream })
        val player = createdPlayers.single()

        // Trigger 4 consecutive mid-playback stalls (just below cap of 5)
        repeat(4) {
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            runCurrent()
            player.emitPlaybackState(Player.STATE_BUFFERING)
            advanceTimeBy(2_000L)
            runCurrent()
        }
        assertEquals(4, controller.stallRecoveryCount.value)

        // Now render smooth frames every 200 ms for 8,200 ms (>= 8,000 ms reset window)
        player.emitPlaybackState(Player.STATE_READY)
        player.emitIsPlaying(true)
        player.emitVideoSize(1920, 1080)
        controller.onVideoFrameRendered()
        runCurrent()
        repeat(41) {
            advanceTimeBy(200L)
            controller.onVideoFrameRendered()
            runCurrent()
        }

        // Because consecutiveStallRecoveries reset to 0, 2 more stalls weeks/minutes later still auto-recover!
        repeat(2) {
            player.emitPlaybackState(Player.STATE_BUFFERING)
            advanceTimeBy(2_000L)
            runCurrent()
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            runCurrent()
        }
        assertEquals(6, controller.stallRecoveryCount.value)
        assertNull(controller.playerError.value)

        controller.release()
    }

    @Test
    fun `flvInPlaceRecoveryActive extends stall watchdog grace to 5500ms while normal stall stays 2000ms`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val createdPlayers = ArrayList<FakeExoPlayerHandle>()
        var renewInvocations = 0

        val controller = StreamPlayerController(
            context = ContextWrapper(null),
            callFactory = dummyCallFactory,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            exoPlayerFactory = { mode ->
                FakeExoPlayerHandle(mode).also { createdPlayers.add(it) }.proxy
            },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() },
            clockMs = { testScheduler.currentTime }
        )

        val stream = sampleStream(url = "https://example.com/live/inplace_splice.flv")
        controller.playStream(
            stream = stream,
            onRenewStream = {
                renewInvocations += 1
                sampleStream(url = "https://example.com/live/reloaded.flv")
            }
        )
        val player = createdPlayers.single()
        player.emitPlaybackState(Player.STATE_READY)
        player.emitIsPlaying(true)
        player.emitVideoSize(1920, 1080)
        controller.onVideoFrameRendered()
        runCurrent()

        // Simulate SeamlessFlvRenewalDataSource starting an in-place FLV continuation splice
        controller.flvInPlaceRecoveryActive.set(true)
        player.emitPlaybackState(Player.STATE_BUFFERING)
        runCurrent()

        // At 2,000 ms and 4,000 ms: in-place splice is still waiting for keyframe -> watchdog MUST NOT reset decoder!
        advanceTimeBy(4_000L)
        runCurrent()
        assertEquals(0, controller.stallRecoveryCount.value)
        assertEquals(0, renewInvocations)
        assertEquals(1, player.prepareCount)

        // Spliced keyframe arrives at 4,000 ms -> inPlaceRecoveryActive clears & playback resumes smoothly
        controller.flvInPlaceRecoveryActive.set(false)
        player.emitPlaybackState(Player.STATE_READY)
        player.emitIsPlaying(true)
        controller.onVideoFrameRendered()
        runCurrent()

        // Now with flvInPlaceRecoveryActive == false, a normal 2,000 ms frozen-frame stall still triggers at exact 2,000 ms!
        advanceTimeBy(1_999L)
        runCurrent()
        assertEquals(0, controller.stallRecoveryCount.value)

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(1, controller.stallRecoveryCount.value)
        assertEquals(1, renewInvocations)

        controller.release()
    }

    @Test
    fun `playbackError after 20s healthy playback skips stale cached candidates and renews directly`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val createdPlayers = ArrayList<FakeExoPlayerHandle>()
        val preparedUrls = ArrayList<String>()
        var renewInvocations = 0

        val controller = StreamPlayerController(
            context = ContextWrapper(null),
            callFactory = dummyCallFactory,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            exoPlayerFactory = { mode ->
                FakeExoPlayerHandle(mode).also { createdPlayers.add(it) }.proxy
            },
            mediaSourceBuilder = { _, candidate ->
                preparedUrls.add(candidate.url)
                fakeMediaSource()
            },
            clockMs = { testScheduler.currentTime }
        )

        val line1 = StreamLine(id = "tx", name = "腾讯 CDN")
        val line2 = StreamLine(id = "al", name = "阿里 CDN")
        val quality = StreamQuality(id = "0", name = "原画")
        val initial = PlayableStream(
            platform = Platform.HUYA,
            roomId = "60066",
            realRoomId = "60066",
            qualities = listOf(quality),
            lines = listOf(line1, line2),
            currentQuality = quality,
            currentLine = line1,
            url = "https://tx.flv.huya.com/src/60066.flv?seqid=old_tx",
            candidateUrls = listOf(
                StreamCandidateUrl(line1, "https://tx.flv.huya.com/src/60066.flv?seqid=old_tx", StreamFormat.FLV),
                StreamCandidateUrl(line2, "https://al.flv.huya.com/src/60066.flv?seqid=old_al", StreamFormat.FLV)
            ),
            format = StreamFormat.FLV
        )
        val freshRenewed = initial.copy(
            url = "https://tx.flv.huya.com/src/60066.flv?seqid=fresh_tx",
            candidateUrls = listOf(
                StreamCandidateUrl(line1, "https://tx.flv.huya.com/src/60066.flv?seqid=fresh_tx", StreamFormat.FLV),
                StreamCandidateUrl(line2, "https://al.flv.huya.com/src/60066.flv?seqid=fresh_al", StreamFormat.FLV)
            )
        )

        controller.playStream(
            stream = initial,
            onRenewStream = {
                renewInvocations += 1
                freshRenewed
            }
        )
        val player = createdPlayers.single()
        val listener = player.listeners.single()

        // Stream enters STATE_READY and plays healthily for 25,000 ms (> 20,000 ms threshold)
        player.emitPlaybackState(Player.STATE_READY)
        player.emitIsPlaying(true)
        player.emitVideoSize(1920, 1080)
        repeat(125) {
            advanceTimeBy(200L)
            controller.onVideoFrameRendered()
            runCurrent()
        }

        // Now an unrecoverable IO error occurs: must skip stale old_al candidate and renew directly!
        listener.onPlayerError(
            PlaybackException("EOF", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        )
        advanceTimeBy(450L)
        runCurrent()

        assertEquals(1, renewInvocations)
        assertFalse(
            "Must NOT try stale cached al.flv.huya.com candidate after >20s healthy playback",
            preparedUrls.contains("https://al.flv.huya.com/src/60066.flv?seqid=old_al")
        )
        assertEquals("https://tx.flv.huya.com/src/60066.flv?seqid=fresh_tx", preparedUrls.last())

        controller.release()
    }
}
