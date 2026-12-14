package io.github.kasuganobot.stream.player

import android.content.ContextWrapper
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.MediaSource
import io.github.kasuganobot.stream.core.model.DecodeMode
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlayableStream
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
        var clearedTextureViewCount: Int = 0
        var setMediaSourceCount: Int = 0
        var prepareCount: Int = 0
        var stopCount: Int = 0
        var clearMediaItemsCount: Int = 0
        var releaseCount: Int = 0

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
    }
}
