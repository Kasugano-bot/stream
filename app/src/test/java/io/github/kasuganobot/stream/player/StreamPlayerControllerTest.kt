package io.github.kasuganobot.stream.player

import android.content.ContextWrapper
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import io.github.kasuganobot.stream.core.model.DecodeMode
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.model.StreamCandidateUrl
import io.github.kasuganobot.stream.core.model.StreamFormat
import io.github.kasuganobot.stream.core.model.StreamLine
import io.github.kasuganobot.stream.core.model.StreamQuality
import io.github.kasuganobot.stream.core.platform.FlvStreamTapListener
import io.github.kasuganobot.stream.player.diagnostics.HlsLoadListener
import java.io.IOException
import java.lang.reflect.Proxy
import sun.misc.Unsafe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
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
        var playbackSuppressionReason: Int = Player.PLAYBACK_SUPPRESSION_REASON_NONE
        var isPlayingFlag: Boolean = false
        var currentTracks: Tracks = Tracks.EMPTY
        var parameters: TrackSelectionParameters? = null
        var volume: Float = 1.0f
        var totalBufferedDurationMs: Long = 0L
        var playbackParameters: PlaybackParameters = PlaybackParameters.DEFAULT
        var setPlaybackParametersCount: Int = 0
        var boundSurfaceView: SurfaceView? = null
        var boundTextureView: TextureView? = null
        var videoFrameMetadataListener: VideoFrameMetadataListener? = null
        var clearedSurfaceViewCount: Int = 0
        var clearedTextureViewCount: Int = 0
        var setSurfaceViewCount = 0
        var setTextureViewCount = 0
        var setMediaSourceCount: Int = 0
        var prepareCount: Int = 0
        var stopCount: Int = 0
        var clearMediaItemsCount: Int = 0
        var releaseCount: Int = 0
        var stalePlaybackResumedCount: Int = 0
        var timeline: Timeline = Timeline.EMPTY
        var positionMs = 0L
        var defaultSeeks = 0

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

        fun eventTime() = AnalyticsListener.EventTime(
                /* realtimeMs = */ 0L,
                /* currentTimeline = */ Timeline.EMPTY,
                /* windowIndex = */ 0,
                /* mediaPeriodId = */ null,
                /* eventPlaybackPositionMs = */ 0L,
                /* currentTimeline = */ Timeline.EMPTY,
                /* currentWindowIndex = */ 0,
                /* currentMediaPeriodId = */ null,
                /* currentPlaybackPositionMs = */ 0L,
                /* totalBufferedDurationMs = */ totalBufferedDurationMs
            )

        fun emitVideoInputFormat(frameRate: Float) {
            val eventTime = eventTime()
            val format = Format.Builder().setFrameRate(frameRate).build()
            ArrayList(analyticsListeners).forEach {
                it.onVideoInputFormatChanged(eventTime, format, null)
            }
        }

        fun emitSurfaceSizeChanged(width: Int, height: Int) {
            ArrayList(listeners).forEach { it.onSurfaceSizeChanged(width, height) }
        }

        fun emitPlaybackSuppressionReason(reason: Int) {
            playbackSuppressionReason = reason
            if (reason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
                val wasPlaying = isPlayingFlag
                isPlayingFlag = false
                ArrayList(listeners).forEach { it.onPlaybackSuppressionReasonChanged(reason) }
                if (wasPlaying) {
                    ArrayList(listeners).forEach { it.onIsPlayingChanged(false) }
                }
            } else {
                ArrayList(listeners).forEach { it.onPlaybackSuppressionReasonChanged(reason) }
                // Real Media3 ExoPlayerImpl: if playWhenReady remained true and player stayed in
                // STATE_READY without synchronous stop(), pre-call buffered frames would play!
                if (playWhenReady && playbackState == Player.STATE_READY) {
                    stalePlaybackResumedCount += 1
                    isPlayingFlag = true
                    ArrayList(listeners).forEach { it.onIsPlayingChanged(true) }
                }
            }
        }

        fun emitPlayWhenReadyChanged(newPlayWhenReady: Boolean, reason: Int) {
            playWhenReady = newPlayWhenReady
            if (!newPlayWhenReady) {
                isPlayingFlag = false
            }
            ArrayList(listeners).forEach { it.onPlayWhenReadyChanged(newPlayWhenReady, reason) }
            if (!newPlayWhenReady) {
                ArrayList(listeners).forEach { it.onIsPlayingChanged(false) }
            }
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
                "getTrackSelectionParameters" -> parameters ?: TrackSelectionParameters.DEFAULT
                "setTrackSelectionParameters" -> {
                    parameters = args!![0] as TrackSelectionParameters
                    null
                }
                "getPlayWhenReady" -> playWhenReady
                "setPlayWhenReady" -> {
                    playWhenReady = args?.getOrNull(0) as? Boolean ?: false
                    null
                }
                "getPlaybackState" -> playbackState
                "getCurrentTracks" -> currentTracks
                "getCurrentTimeline" -> timeline
                "isCurrentMediaItemLive" -> !timeline.isEmpty
                "getCurrentPosition" -> positionMs
                "seekToDefaultPosition" -> {
                    defaultSeeks++
                    null
                }
                "getPlaybackSuppressionReason" -> playbackSuppressionReason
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
                "getTotalBufferedDuration" -> totalBufferedDurationMs
                "getPlaybackParameters" -> playbackParameters
                "getAvailableCommands" -> Player.Commands.Builder().addAllCommands().build()
                "isCommandAvailable" -> true
                "setPlaybackParameters" -> {
                    val next = (args?.getOrNull(0) as? PlaybackParameters) ?: PlaybackParameters.DEFAULT
                    playbackParameters = next
                    setPlaybackParametersCount += 1
                    ArrayList(listeners).forEach { it.onPlaybackParametersChanged(next) }
                    null
                }
                "setPlaybackSpeed" -> {
                    val speed = args?.getOrNull(0) as? Float ?: 1.0f
                    val next = playbackParameters.withSpeed(speed)
                    playbackParameters = next
                    setPlaybackParametersCount += 1
                    ArrayList(listeners).forEach { it.onPlaybackParametersChanged(next) }
                    null
                }
                "setVideoSurfaceView" -> {
                    setSurfaceViewCount++
                    boundSurfaceView = args?.getOrNull(0) as? SurfaceView
                    if (boundSurfaceView != null) {
                        boundTextureView = null
                    }
                    null
                }
                "clearVideoSurfaceView" -> {
                    val target = args?.getOrNull(0) as? SurfaceView
                    if (target == null || boundSurfaceView === target) {
                        boundSurfaceView = null
                    }
                    clearedSurfaceViewCount += 1
                    null
                }
                "setVideoTextureView" -> {
                    setTextureViewCount++
                    boundTextureView = args?.getOrNull(0) as? TextureView
                    if (boundTextureView != null) {
                        boundSurfaceView = null
                    }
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

    @Suppress("DEPRECATION")
    private fun emitHlsMediaLoadCompleted(
        listener: HlsLoadListener,
        bytesLoaded: Long,
        mediaStartTimeMs: Long,
        mediaEndTimeMs: Long,
        trackType: Int = C.TRACK_TYPE_DEFAULT,
        dataType: Int = C.DATA_TYPE_MEDIA
    ) {
        val unsafeField = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = unsafeField.get(null) as Unsafe
        val loadEventInfo = unsafe.allocateInstance(LoadEventInfo::class.java) as LoadEventInfo
        val bytesLoadedField = LoadEventInfo::class.java.getDeclaredField("bytesLoaded")
        unsafe.putLong(loadEventInfo, unsafe.objectFieldOffset(bytesLoadedField), bytesLoaded)
        val mediaLoadData = MediaLoadData(
            /* dataType = */ dataType,
            /* trackType = */ trackType,
            /* trackFormat = */ null,
            /* trackSelectionReason = */ C.SELECTION_REASON_INITIAL,
            /* trackSelectionData = */ null,
            /* mediaStartTimeMs = */ mediaStartTimeMs,
            /* mediaEndTimeMs = */ mediaEndTimeMs
        )
        listener.onLoadCompleted(0, null, loadEventInfo, mediaLoadData)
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

    private fun videoTracks(support: Int, selected: Boolean = false): Tracks {
        val video = Format.Builder().setSampleMimeType("video/hevc").build()
        return Tracks(listOf(Tracks.Group(TrackGroup(video), false, intArrayOf(support), booleanArrayOf(selected))))
    }

    private fun mixedCodecs(
        version: Int,
        backups: List<Pair<String, String?>> = listOf("a" to "avc1.4D401F"),
        format: StreamFormat = StreamFormat.FLV
    ): PlayableStream {
        val extension = if (format == StreamFormat.HLS) "m3u8" else "flv"
        fun url(id: String) = "https://example.test/$id.$extension?sig=$version"
        return sampleStream(url = url("main"), format = format).copy(
            currentLine = StreamLine("main", "HEVC", videoCodec = "hevc"),
            candidateUrls = backups.map { (id, codec) ->
                StreamCandidateUrl(StreamLine(id, id, videoCodec = codec), url(id), format)
            }
        )
    }

    private fun TestScope.withAvcFallback(
        initial: PlayableStream,
        renew: (suspend () -> PlayableStream?)? = null,
        verify: (StreamPlayerController, FakeExoPlayerHandle, List<String>) -> Unit
    ) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
        val prepared = mutableListOf<String>()
        val controller = StreamPlayerController(
            ContextWrapper(null), dummyCallFactory, dispatcher, dispatcher,
            exoPlayerFactory = { player.proxy },
            mediaSourceBuilder = { _, candidate ->
                prepared += candidate.line.id + candidate.url.substringAfter("?sig=")
                fakeMediaSource()
            },
            clockMs = { testScheduler.currentTime }
        )
        try {
            controller.playStream(initial, onRenewStream = renew)
            player.currentTracks = videoTracks(C.FORMAT_UNSUPPORTED_SUBTYPE)
            player.emitPlaybackState(Player.STATE_READY)
            controller.checkUnsupportedVideo(player.proxy)
            advanceTimeBy(1_001)
            player.currentTracks = Tracks.EMPTY
            assertEquals(listOf("main0", "a0"), prepared)
            verify(controller, player, prepared)
        } finally {
            controller.release()
        }
    }

    private fun FakeExoPlayerHandle.failNetwork() {
        listeners.single().onPlayerError(
            PlaybackException("offline", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        )
    }

    @Test
    fun tvAvcSurvivesNetworkRenewalAndDecoderRebuildUntilNewPlayRequest() = runTest {
        withAvcFallback(mixedCodecs(0), { mixedCodecs(1) }) { controller, player, prepared ->
            player.failNetwork()
            advanceTimeBy(401)
            assertEquals(listOf("main0", "a0", "a1"), prepared)
            controller.setDecodeMode(DecodeMode.SOFTWARE_ONLY)
            assertEquals("a1", prepared.last())
            assertEquals("a", controller.activePlaybackLine.value?.id)
            controller.playStream(mixedCodecs(2))
            assertEquals("main2", prepared.last())
            player.currentTracks = videoTracks(C.FORMAT_UNSUPPORTED_TYPE)
            player.emitPlaybackState(Player.STATE_READY)
            controller.checkUnsupportedVideo(player.proxy)
            advanceTimeBy(1_001)
            assertEquals("a2", prepared.last())
        }
    }

    @Test
    fun tvAvcNetworkErrorsExhaustOnlyCompatibleBackupsAndBoundedRenewalsThenRestore() = runTest {
        val lines = listOf("unmarked" to null, "a" to "AVC", "other" to "hevc", "b" to "h264")
        var calls = 0
        withAvcFallback(mixedCodecs(0, lines), { mixedCodecs(++calls, lines) }) { controller, player, prepared ->
            repeat(3) {
                player.failNetwork()
                player.failNetwork()
                advanceTimeBy(801)
            }
            assertEquals(2, calls)
            assertEquals(listOf("main0", "a0", "b0", "a1", "b1", "a2", "b2"), prepared)
            assertNotNull(controller.playerError.value)
            controller.onNetworkRestored()
            runCurrent()
            assertEquals("b3", prepared.last())
            assertEquals("b", controller.activePlaybackLine.value?.id)
            assertNull(controller.playerError.value)
        }
    }

    @Test
    fun tvAvcEofAndStallsRotateWithinRenewedOrReusedAvcLines() = runTest {
        val lines = listOf("a" to "avc", "b" to "avc3.64001E")
        var calls = 0
        withAvcFallback(mixedCodecs(0, lines), {
            if (++calls == 3) null else mixedCodecs(calls, lines)
        }) { controller, player, prepared ->
            player.emitPlaybackState(Player.STATE_ENDED)
            runCurrent()
            repeat(2) {
                player.emitPlaybackState(Player.STATE_READY)
                player.emitPlaybackState(Player.STATE_BUFFERING)
                advanceTimeBy(2_001)
            }
            assertEquals(listOf("main0", "a0", "a1", "b2", "a2"), prepared)
            assertEquals(2, controller.stallRecoveryCount.value)
        }
    }

    @Test
    fun tvAvcLocalStallRotationCannotWrapBackToHevcOrExceedRetryCap() = runTest {
        withAvcFallback(mixedCodecs(0)) { controller, _, prepared ->
            advanceTimeBy(36_001)
            assertEquals(listOf("main0") + List(6) { "a0" }, prepared)
            assertEquals(5, controller.stallRecoveryCount.value)
            assertNotNull(controller.playerError.value)
            assertFalse(controller.isBuffering.value)
        }
    }

    @Test
    fun tvExpiredAvcStillGetsOneGuardedRefreshWithoutReopeningHevc() = runTest {
        val expired = mixedCodecs(1, listOf("unmarked" to null, "a" to "avc")).copy(expiresAtEpochSec = 1L)
        assertEquals("main", StreamPlayerController.buildOrderedCandidates(expired).single().line.id)
        var renewals = 0
        withAvcFallback(mixedCodecs(0), { renewals++; expired }) { controller, player, prepared ->
            player.emitPlaybackState(Player.STATE_ENDED)
            runCurrent()
            assertEquals(listOf("main0", "a0", "a1"), prepared)
            assertNull(controller.playerError.value)
            val factory = controller.buildFlvDataSourceFactory(
                expired, expired.candidateUrls.last(),
                controller.currentPlaybackGeneration, controller.currentMediaSourceGeneration
            )
            repeat(2) {
                // The dummy client rejects any real request. No expired address may reach it.
                assertTrue(runCatching { openControllerSource(factory) }.exceptionOrNull() is IOException)
            }
            assertEquals(2, renewals) // One EOF renewal and one expiry lookup across both opens.
        }
    }

    @Test
    fun tvExpiredAvcUsesLiveUnmarkedVideoBeforeRefreshingStaleAddresses() = runTest {
        val next = mixedCodecs(1, listOf("a" to "avc", "u" to null))
        val expired = next.candidateUrls.first().let { it.copy(url = it.url + "&expires=1") }
        val renewed = next.copy(candidateUrls = listOf(expired, next.candidateUrls.last()))
        withAvcFallback(mixedCodecs(0), { renewed }) { _, player, prepared ->
            player.emitPlaybackState(Player.STATE_ENDED)
            runCurrent()
            assertEquals(listOf("main0", "a0", "u1"), prepared)
        }
    }

    @Test
    fun tvLongFlvBurstPromotesTheFreshBackupAndRetainsOnlyCompatibleFailoverLines() = runTest {
        val lines = listOf("a" to "avc", "other" to "hevc", "b" to "avc")
        var renewals = 0
        withAvcFallback(mixedCodecs(0, lines), { mixedCodecs(++renewals, lines) }) { controller, player, prepared ->
            fun rebuffer() {
                player.emitIsPlaying(false)
                player.emitPlaybackState(Player.STATE_BUFFERING)
                runCurrent()
                controller.recordSimulatedNetworkBytesForTest(64 * 1024L)
            }
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            advanceTimeBy(60_000)
            controller.onVideoFrameRendered()
            repeat(2) {
                rebuffer()
                advanceTimeBy(1_500)
                player.emitPlaybackState(Player.STATE_READY)
                player.emitIsPlaying(true)
                controller.onVideoFrameRendered()
                advanceTimeBy(1_000)
            }
            rebuffer()
            advanceTimeBy(1_201)
            assertEquals(listOf("main0", "a0", "b1"), prepared)
            assertEquals(1, controller.stallRecoveryCount.value)
            player.failNetwork()
            assertEquals(listOf("main0", "a0", "b1", "a1"), prepared)
            assertEquals(1, renewals)
        }
    }

    @Test
    fun tvAvcProactiveHlsRenewalHandlesRenamedLinesAndChangedListIndices() = runTest {
        val initial = mixedCodecs(0, format = StreamFormat.HLS)
            .copy(expiresAtEpochSec = System.currentTimeMillis() / 1000L + 30)
        val next = mixedCodecs(1, listOf("c" to "avc", "d" to "avc"), StreamFormat.HLS)
        withAvcFallback(initial, { next }) { controller, player, prepared ->
            controller.setAutoRefreshOnStall(false)
            advanceTimeBy(20_000)
            player.failNetwork()
            assertEquals(listOf("main0", "a0", "c1", "d1"), prepared)
        }
    }

    @Test
    fun tvProactiveHlsRefreshDoesNotInterruptAvcForAnIncompatibleOrExpiredReplacement() = runTest {
        val initial = mixedCodecs(0, format = StreamFormat.HLS)
            .copy(expiresAtEpochSec = System.currentTimeMillis() / 1000L + 30)
        val incompatible = mixedCodecs(1, emptyList(), StreamFormat.HLS)
        val expired = mixedCodecs(1).copy(expiresAtEpochSec = 1L)
        for (replacement in listOf(incompatible, expired)) {
            var calls = 0
            withAvcFallback(initial, { calls++; replacement }) { controller, player, prepared ->
                player.emitPlaybackState(Player.STATE_READY)
                advanceTimeBy(20_000)
                assertEquals(1, calls)
                assertEquals(listOf("main0", "a0"), prepared)
                assertTrue(player.playWhenReady)
                assertNull(controller.playerError.value)
            }
        }
    }

    @Test
    fun tvInPlaceFlvRenewalKeepsTheServingUnmarkedLineBeforeNewAvcBackups() = runTest {
        val unknown = mixedCodecs(1, listOf("u" to null))
        val renewed = mixedCodecs(2, listOf("u" to null, "a" to "avc", "b" to "avc"))
        withAvcFallback(mixedCodecs(0), { unknown }) { controller, player, prepared ->
            player.emitPlaybackState(Player.STATE_ENDED)
            runCurrent()
            val factory = controller.buildFlvDataSourceFactory(
                unknown, unknown.candidateUrls.single(),
                controller.currentPlaybackGeneration, controller.currentMediaSourceGeneration
            )
            // The FLV splicer keeps using the same codec and reports the endpoint
            // it actually opened, which can differ from the extractor's primary.
            @Suppress("UNCHECKED_CAST")
            val activated = factory.javaClass.getDeclaredField("onUpstreamActivated")
                .apply { isAccessible = true }.get(factory) as (String, String, StreamLine, PlayableStream) -> Unit
            val serving = renewed.candidateUrls.first()
            activated(serving.url, serving.url, serving.line, renewed)
            runCurrent()
            assertEquals(serving.line, controller.activePlaybackLine.value)
            player.failNetwork()
            player.failNetwork()
            assertEquals(listOf("main0", "a0", "u1", "a2", "b2"), prepared)
        }
    }

    @Test
    fun tvRenewalAfterAvcCanTryUnmarkedVideoButStopsWhenOnlyIncompatibleFormatsRemain() = runTest {
        val unknown = mixedCodecs(1, listOf("unmarked" to null))
        var calls = 0
        withAvcFallback(mixedCodecs(0), {
            if (++calls == 1) unknown else mixedCodecs(2, emptyList())
        }) { controller, player, prepared ->
            player.emitPlaybackState(Player.STATE_ENDED)
            runCurrent()
            assertEquals("unmarked1", prepared.last())
            player.emitPlaybackState(Player.STATE_ENDED)
            advanceTimeBy(20_000)
            assertEquals(2, calls)
            assertEquals(listOf("main0", "a0", "unmarked1"), prepared)
            assertEquals(StreamPlayerController.UNSUPPORTED_VIDEO, controller.playerError.value)
            assertFalse(controller.isBuffering.value)
            assertFalse(player.playWhenReady)
        }
    }

    @Test
    fun tvUnselectedUnsupportedVideoTriesOnlyOneAdvertisedAvcThenStopsWithAdvice() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
        val tried = mutableListOf<String>()
        val controller = StreamPlayerController(
            context = ContextWrapper(null), callFactory = dummyCallFactory,
            mainDispatcher = dispatcher, ioDispatcher = dispatcher, exoPlayerFactory = { player.proxy },
            mediaSourceBuilder = { _, candidate -> tried += candidate.line.id; fakeMediaSource() },
            clockMs = { testScheduler.currentTime }
        )
        val source = sampleStream().copy(
            currentLine = StreamLine("hevc", "主线路", videoCodec = "hevc"),
            candidateUrls = listOf("unknown" to null, "avc1" to "AVC", "avc2" to "h264").map { (id, codec) ->
                StreamCandidateUrl(StreamLine(id, id, videoCodec = codec), "https://example.com/$id.flv", StreamFormat.FLV)
            }
        )
        try {
            controller.playStream(source)
            player.currentTracks = videoTracks(C.FORMAT_UNSUPPORTED_SUBTYPE)
            player.emitPlaybackState(Player.STATE_READY)
            controller.checkUnsupportedVideo(player.proxy)
            advanceTimeBy(999)
            assertEquals(listOf("hevc"), tried)
            advanceTimeBy(2)
            assertEquals(listOf("hevc", "avc1"), tried)
            assertNull(controller.playerError.value)
            player.currentTracks = videoTracks(C.FORMAT_EXCEEDS_CAPABILITIES)
            player.emitPlaybackState(Player.STATE_READY)
            controller.checkUnsupportedVideo(player.proxy)
            advanceTimeBy(1_100)
            assertEquals(StreamPlayerController.UNSUPPORTED_VIDEO, controller.playerError.value)
            assertFalse(player.playWhenReady)
            assertEquals(listOf("hevc", "avc1"), tried)
        } finally {
            controller.release()
        }
    }

    @Test
    fun tvNeverInterruptsPendingSelectionsSupportedVideoOrAReplacementStream() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
        val controller = StreamPlayerController(
            context = ContextWrapper(null), callFactory = dummyCallFactory,
            mainDispatcher = dispatcher, ioDispatcher = dispatcher, exoPlayerFactory = { player.proxy },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() }, clockMs = { testScheduler.currentTime }
        )
        try {
            controller.playStream(sampleStream())
            player.emitPlaybackState(Player.STATE_READY)
            for (tracks in listOf(Tracks.EMPTY, videoTracks(C.FORMAT_HANDLED),
                videoTracks(C.FORMAT_EXCEEDS_CAPABILITIES, true))
            ) {
                player.currentTracks = tracks
                controller.checkUnsupportedVideo(player.proxy)
                advanceTimeBy(1_100)
                assertNull(controller.playerError.value)
            }
            player.currentTracks = videoTracks(C.FORMAT_UNSUPPORTED_TYPE)
            controller.checkUnsupportedVideo(player.proxy)
            player.currentTracks = videoTracks(C.FORMAT_HANDLED, true)
            advanceTimeBy(1_100)
            assertTrue(player.playWhenReady)
            player.currentTracks = videoTracks(C.FORMAT_UNSUPPORTED_TYPE)
            controller.checkUnsupportedVideo(player.proxy)
            controller.playStream(sampleStream("next"))
            player.emitPlaybackState(Player.STATE_READY)
            advanceTimeBy(1_100)
            assertNull(controller.playerError.value)
            assertTrue(player.playWhenReady)
            controller.checkUnsupportedVideo(player.proxy)
            controller.setHostForegroundState(false)
            advanceTimeBy(1_100)
            assertNull(controller.playerError.value)
        } finally {
            controller.release()
        }
    }

    @Test
    fun reuseOnLineSwitchKeepsTheSelectedDecoderUntilItsReleaseEvent() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
        val controller = StreamPlayerController(
            context = ContextWrapper(null), callFactory = dummyCallFactory,
            mainDispatcher = dispatcher, ioDispatcher = dispatcher, exoPlayerFactory = { player.proxy },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() }
        )
        try {
            controller.playStream(sampleStream())
            val codec = "c2.example.avc.decoder"
            player.analyticsListeners.forEach { it.onVideoDecoderInitialized(player.eventTime(), codec, 0, 0) }
            val line = StreamLine("line2", "线路 2")
            val next = sampleStream(url = "https://example.org/main.m3u8", format = StreamFormat.HLS)
                .copy(lines = listOf(line), currentLine = line, candidateUrls = emptyList())
            controller.playStream(next)
            assertEquals(line, controller.activePlaybackLine.value)
            assertEquals(codec, controller.activeVideoDecoderName.value)
            player.analyticsListeners.forEach { it.onVideoDecoderReleased(player.eventTime(), "older") }
            assertEquals(codec, controller.activeVideoDecoderName.value)
            player.analyticsListeners.forEach { it.onVideoDecoderReleased(player.eventTime(), codec) }
            assertEquals("", controller.activeVideoDecoderName.value)
            controller.stop()
            assertNull(controller.activePlaybackLine.value)
        } finally {
            controller.release()
        }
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
    fun hlsExpiryDuringPauseWaitsForResumeWithoutDuplicateOrStaleRequests() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        for (phase in listOf("deadline", "response", "long", "replace")) {
            val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
            val controller = StreamPlayerController(
                ContextWrapper(null), dummyCallFactory, dispatcher, dispatcher,
                exoPlayerFactory = { player.proxy }, mediaSourceBuilder = { _, _ -> fakeMediaSource() },
                clockMs = { testScheduler.currentTime }
            )
            val initial = sampleStream(
                url = "https://example.org/live.m3u8", format = StreamFormat.HLS,
                expiresAtEpochSec = System.currentTimeMillis() / 1000L + 30L
            )
            val renewed = initial.copy(url = "https://example.org/new.m3u8", expiresAtEpochSec = null)
            val gate = CompletableDeferred<PlayableStream>()
            var calls = 0
            try {
                controller.setAutoRefreshOnStall(false)
                controller.playStream(initial, onRenewStream = { calls++; gate.await() })
                player.emitPlaybackState(Player.STATE_READY)
                player.emitIsPlaying(true)
                advanceTimeBy(if (phase == "response") 19_000L else 16_000L)
                controller.setPlaybackFromMediaControl(false)
                gate.complete(renewed)
                advanceTimeBy(if (phase == "long") 6_000L else 3_000L)
                runCurrent()
                assertEquals(phase, if (phase == "response") 1 else 0, calls)
                assertEquals(phase, initial, controller.currentStream.value)
                assertEquals(phase, 1, player.prepareCount)
                if (phase == "replace") {
                    val other = sampleStream(roomId = "other")
                    controller.playStream(other)
                    runCurrent()
                    assertEquals(0, calls)
                    assertEquals(other, controller.currentStream.value)
                } else {
                    controller.setPlaybackFromMediaControl(true)
                    runCurrent()
                    assertEquals(phase, 1, calls)
                    assertEquals(phase, 2, player.prepareCount)
                    assertEquals(phase, renewed, controller.currentStream.value)
                }
            } finally {
                controller.release()
            }
        }
    }

    @Test
    fun hlsErrorOrEndTakesOwnershipOfAnInFlightProactiveRenewal() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        for (eof in listOf(false, true)) for (oldFirst in listOf(false, true)) {
            val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
            val controller = StreamPlayerController(
                ContextWrapper(null), dummyCallFactory, dispatcher, dispatcher,
                exoPlayerFactory = { player.proxy }, mediaSourceBuilder = { _, _ -> fakeMediaSource() },
                clockMs = { testScheduler.currentTime }
            )
            val initial = sampleStream(
                url = "https://example.org/initial.m3u8", format = StreamFormat.HLS,
                expiresAtEpochSec = System.currentTimeMillis() / 1000L + 30L
            )
            val renewed = initial.copy(url = "https://example.org/retry.m3u8", expiresAtEpochSec = null)
            val proactive = CompletableDeferred<StreamRenewResult>()
            val retry = CompletableDeferred<StreamRenewResult>()
            var requests = 0
            var cancelled = false
            var oldReturned = false
            try {
                controller.setAutoRefreshOnStall(false)
                controller.playStream(initial, onRenewStreamResult = {
                    if (++requests == 1) {
                        try {
                            proactive.await()
                        } catch (_: CancellationException) {
                            cancelled = true
                            // Simulate a provider whose reply races cancellation in either order.
                            withContext(NonCancellable) { proactive.await() }.also { oldReturned = true }
                        }
                    } else retry.await()
                })
                player.emitPlaybackState(Player.STATE_READY)
                player.emitIsPlaying(true)
                advanceTimeBy(19_000)
                assertEquals(1, requests)
                if (eof) {
                    player.emitPlaybackState(Player.STATE_ENDED)
                } else {
                    player.listeners.single().onPlayerError(
                        PlaybackException("HTTP 403", null, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)
                    )
                }
                advanceTimeBy(450)
                runCurrent()
                assertEquals(2, requests)
                assertTrue(cancelled)
                assertFalse(oldReturned)
                if (oldFirst) {
                    proactive.complete(StreamRenewResult.Success(initial))
                    runCurrent()
                    assertTrue(oldReturned)
                    assertEquals(1, player.prepareCount)
                }
                retry.complete(StreamRenewResult.Success(renewed))
                runCurrent()
                assertEquals(renewed, controller.currentStream.value)
                assertEquals(oldFirst, oldReturned)
                if (!oldFirst) proactive.complete(StreamRenewResult.Unavailable(LiveStatus.OFFLINE))
                runCurrent()
                assertTrue(oldReturned)
                assertEquals(renewed, controller.currentStream.value)
                assertNull(controller.playerError.value)
                assertEquals(2, player.prepareCount)
            } finally {
                proactive.cancel()
                controller.release()
            }
        }
    }

    @Test
    fun renewedCandidatePrefersTheSameBackupEvenWhenMultipleUrlsShareALine() {
        val line = StreamLine("same", "同线路")
        val previous = StreamCandidateUrl(line, "https://example.org/b.flv?s=old", StreamFormat.FLV)
        val options = listOf(
            previous.copy(url = "https://example.org/a.flv?s=new"),
            previous.copy(url = "https://example.org/b.flv?s=new")
        )
        assertEquals(1, StreamPlayerController.selectPreservedCandidateIndex(options, previous, sampleStream()))
        assertEquals(2, StreamPlayerController.selectPreservedCandidateIndex(options + previous, previous, sampleStream()))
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
            expiresAtEpochSec = (System.currentTimeMillis() / 1000L) + 30L
        )
        val hlsRenewed = sampleStream(
            url = "https://example.com/live/playlist_fresh.m3u8",
            format = StreamFormat.HLS,
            expiresAtEpochSec = (System.currentTimeMillis() / 1000L) + 300L
        )
        val hlsGate = CompletableDeferred<PlayableStream?>()
        var entered = false
        controller.setAutoRefreshOnStall(false)

        controller.playStream(
            stream = hlsInitial,
            onRenewStream = {
                entered = true
                runCatching { hlsGate.await() }.getOrDefault(hlsRenewed)
            }
        )

        val playerHandle = createdPlayers.single()
        assertSame(textureView, playerHandle.boundTextureView)

        // An expiry 30s away passes the scheduling threshold. The 12s lead is due by 18s.
        advanceTimeBy(19_000L)
        runCurrent()
        assertTrue(entered)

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
    fun rebufferRecoveryCancelsLateRenewalWithoutReopeningOrDisablingWatchdog() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        for (format in listOf(StreamFormat.HLS, StreamFormat.FLV)) {
            val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
            val controller = StreamPlayerController(
                ContextWrapper(null), dummyCallFactory, dispatcher, dispatcher,
                exoPlayerFactory = { player.proxy },
                mediaSourceBuilder = { _, _ -> fakeMediaSource() },
                clockMs = { testScheduler.currentTime }
            )
            val initial = sampleStream(url = "https://cdn.example/live." +
                if (format == StreamFormat.HLS) "m3u8" else "flv", format = format)
            var attempts = 0
            var canceled = false
            try {
                controller.playStream(initial, onRenewStream = {
                    attempts++
                    if (attempts == 1) {
                        try {
                            kotlinx.coroutines.delay(10_000L)
                        } finally {
                            canceled = true
                        }
                    }
                    initial.copy(url = initial.url + "?renewed")
                })
                val generation = controller.currentPlaybackGeneration
                val source = controller.currentMediaSourceGeneration
                player.emitPlaybackState(Player.STATE_READY)
                player.emitIsPlaying(true)
                player.emitIsPlaying(false)
                player.emitPlaybackState(Player.STATE_BUFFERING)
                advanceTimeBy(6_500)
                assertEquals(1, attempts)
                player.emitPlaybackState(Player.STATE_READY)
                runCurrent()
                assertFalse(canceled)
                player.emitIsPlaying(true)
                runCurrent()
                assertTrue(canceled)
                advanceTimeBy(6_000)
                assertEquals(1, player.prepareCount)
                assertEquals(initial, controller.currentStream.value)
                assertEquals(generation, controller.currentPlaybackGeneration)
                assertEquals(source, controller.currentMediaSourceGeneration)
                assertFalse(controller.isBuffering.value)
                assertNull(controller.stallRecoveryNotice.value)
                // A later genuine stall still rotates after 2s, not the 6s initial timeout.
                player.emitIsPlaying(false)
                player.emitPlaybackState(Player.STATE_BUFFERING)
                advanceTimeBy(2_001)
                assertEquals(2, attempts)
                assertEquals(2, player.prepareCount)
            } finally {
                controller.release()
            }
        }
    }

    @Test
    fun pendingRebufferRefreshRechecksPlayerAndPreferenceBeforeReplacingTheSource() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        for (disableWatchdog in listOf(false, true)) {
            val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
            val controller = StreamPlayerController(
                ContextWrapper(null), dummyCallFactory, dispatcher, dispatcher,
                exoPlayerFactory = { player.proxy },
                mediaSourceBuilder = { _, _ -> fakeMediaSource() },
                clockMs = { testScheduler.currentTime }
            )
            val initial = sampleStream(url = "https://cdn.example/live.m3u8", format = StreamFormat.HLS)
            val renewal = CompletableDeferred<PlayableStream>()
            var requested = false
            var received = false
            try {
                controller.playStream(initial, onRenewStream = {
                    requested = true
                    renewal.await().also { received = true }
                })
                player.emitPlaybackState(Player.STATE_READY)
                player.emitIsPlaying(true)
                player.emitIsPlaying(false)
                player.emitPlaybackState(Player.STATE_BUFFERING)
                advanceTimeBy(6_500)
                assertTrue(requested)
                val generation = controller.currentMediaSourceGeneration
                if (disableWatchdog) {
                    controller.setAutoRefreshOnStall(false)
                } else {
                    // The player has resumed but its listener events are still queued.
                    player.playbackState = Player.STATE_READY
                    player.isPlayingFlag = true
                }
                renewal.complete(initial.copy(url = initial.url + "?renewed"))
                runCurrent()
                assertEquals(!disableWatchdog, received)
                assertEquals(1, player.prepareCount)
                assertEquals(generation, controller.currentMediaSourceGeneration)
                assertEquals(initial, controller.currentStream.value)
                assertEquals(disableWatchdog, controller.isBuffering.value)
                assertNull(controller.stallRecoveryNotice.value)
                player.emitPlaybackState(Player.STATE_READY)
                player.emitIsPlaying(true)
                assertTrue(controller.isPlaying.value)
                assertFalse(controller.isBuffering.value)
            } finally {
                controller.release()
            }
        }
    }

    @Test
    fun twitchReconnectsAllowLongerPlaylistLoadsWithoutRemovingTheRetryCap() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        for (platform in listOf(Platform.TWITCH, Platform.KICK)) {
            val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
            val controller = StreamPlayerController(
                ContextWrapper(null), dummyCallFactory, dispatcher, dispatcher,
                exoPlayerFactory = { player.proxy }, mediaSourceBuilder = { _, _ -> fakeMediaSource() },
                clockMs = { testScheduler.currentTime }
            )
            try {
                val stream = sampleStream(url = "https://cdn.example/live.m3u8", format = StreamFormat.HLS)
                    .copy(platform = platform)
                controller.playStream(stream, onRenewStream = null)
                val timeouts = if (platform == Platform.TWITCH) {
                    listOf(6_000L, 9_000L, 12_000L, 15_000L, 15_000L, 15_000L)
                } else List(6) { 6_000L }
                for ((attempt, wait) in timeouts.withIndex()) {
                    advanceTimeBy(wait - 1)
                    runCurrent()
                    assertEquals(attempt, controller.stallRecoveryCount.value)
                    assertNull(controller.playerError.value)
                    advanceTimeBy(1)
                    runCurrent()
                }
                assertEquals(5, controller.stallRecoveryCount.value)
                assertNotNull(controller.playerError.value)
                assertFalse(controller.isBuffering.value)
            } finally {
                controller.release()
            }
        }
    }

    @Test
    fun startupThatFinishesDuringRenewalKeepsItsSourceAndStillDetectsLaterStalls() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
        val controller = StreamPlayerController(
            ContextWrapper(null), dummyCallFactory, dispatcher, dispatcher,
            exoPlayerFactory = { player.proxy }, mediaSourceBuilder = { _, _ -> fakeMediaSource() },
            clockMs = { testScheduler.currentTime }
        )
        val stream = sampleStream(url = "https://cdn.example/live.m3u8", format = StreamFormat.HLS)
            .copy(platform = Platform.TWITCH)
        var lookups = 0
        try {
            controller.playStream(stream, onRenewStream = {
                lookups++
                if (lookups == 1) kotlinx.coroutines.delay(4_000)
                stream.copy(url = stream.url + "?fresh")
            })
            advanceTimeBy(6_500)
            assertEquals(1, lookups)
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            advanceTimeBy(4_000)
            runCurrent()
            assertEquals(1, player.prepareCount)
            assertEquals(stream, controller.currentStream.value)
            assertNull(controller.stallRecoveryNotice.value)
            player.emitIsPlaying(false)
            player.emitPlaybackState(Player.STATE_BUFFERING)
            advanceTimeBy(2_000)
            runCurrent()
            assertEquals(2, lookups)
            assertEquals(2, player.prepareCount)
        } finally {
            controller.release()
        }
    }

    @Test
    fun twitchSkipsExpiringSegmentsOnlyOnASevereRebufferAndFallsBackIfStillStuck() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
        val controller = StreamPlayerController(
            ContextWrapper(null), dummyCallFactory, dispatcher, dispatcher,
            exoPlayerFactory = { player.proxy }, mediaSourceBuilder = { _, _ -> fakeMediaSource() },
            clockMs = { testScheduler.currentTime }
        )
        val stream = sampleStream(url = "https://cdn.example/live.m3u8", format = StreamFormat.HLS)
            .copy(platform = Platform.TWITCH)
        var renewals = 0
        try {
            controller.playStream(stream, onRenewStream = { renewals++; stream })
            val original = controller.currentMediaSourceGeneration
            player.timeline = SinglePeriodTimeline(
                30_000_000L, 30_000_000L, 0L, 24_000_000L, true, true, true, null, MediaItem.EMPTY
            )
            player.positionMs = 6_000
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            advanceTimeBy(5_000)
            assertEquals(0, player.defaultSeeks)
            player.emitIsPlaying(false)
            player.emitPlaybackState(Player.STATE_BUFFERING)
            advanceTimeBy(2_001)
            assertEquals(1, player.defaultSeeks)
            assertEquals(0, renewals)
            assertEquals(1, player.prepareCount)
            assertEquals(original, controller.currentMediaSourceGeneration)
            advanceTimeBy(2_001)
            assertEquals(1, player.defaultSeeks)
            assertEquals(1, renewals)
            assertEquals(2, player.prepareCount)
        } finally {
            controller.release()
        }
    }

    @Test
    fun windowExpiryRequiresBothLowHeadroomAndASubstantialForwardJump() {
        assertFalse(StreamPlayerController.nearExpiredHlsSegment(13_000, 38_000))
        assertFalse(StreamPlayerController.nearExpiredHlsSegment(7_000, 18_999))
        assertFalse(StreamPlayerController.nearExpiredHlsSegment(4_000, C.TIME_UNSET))
        assertFalse(StreamPlayerController.nearExpiredHlsSegment(C.TIME_UNSET, 24_000))
        assertTrue(StreamPlayerController.nearExpiredHlsSegment(12_000, 24_000))
        assertTrue(StreamPlayerController.nearExpiredHlsSegment(0, 24_000))
    }

    @Test
    fun behindLiveWindowRetriesLocallyOnceThenRenewsAndRespectsPauseAndRoomChange() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
        val controller = StreamPlayerController(
            ContextWrapper(null), dummyCallFactory, dispatcher, dispatcher,
            exoPlayerFactory = { player.proxy }, mediaSourceBuilder = { _, _ -> fakeMediaSource() },
            clockMs = { testScheduler.currentTime }
        )
        val stream = sampleStream(url = "https://cdn.example/live.m3u8", format = StreamFormat.HLS)
        val error = PlaybackException("expired", null, PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW)
        var renewals = 0
        try {
            controller.playStream(stream, onRenewStream = { renewals++; stream })
            val original = controller.currentMediaSourceGeneration
            val listener = player.listeners.single()
            player.emitPlaybackState(Player.STATE_READY)
            player.playbackState = Player.STATE_IDLE
            listener.onPlayerError(error)
            assertEquals(1, player.defaultSeeks)
            assertEquals(2, player.prepareCount)
            assertEquals(1, player.setMediaSourceCount)
            assertEquals(original, controller.currentMediaSourceGeneration)
            assertEquals(0, renewals)
            listener.onPlayerError(error)
            advanceTimeBy(450)
            assertEquals(1, player.defaultSeeks)
            assertEquals(1, renewals)
            assertEquals(2, player.setMediaSourceCount)
            controller.playStream(stream.copy(roomId = "another", realRoomId = "another"))
            listener.onPlayerError(error)
            assertEquals(2, player.defaultSeeks)
            controller.pause()
            advanceTimeBy(31_000)
            listener.onPlayerError(error)
            assertEquals(2, player.defaultSeeks)
            assertFalse(player.playWhenReady)
        } finally {
            controller.release()
        }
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

        val txLine = StreamLine(id = "tx", name = "腾讯 CDN")
        val alLine = StreamLine(id = "al", name = "阿里 CDN")
        val quality = StreamQuality(id = "10000", name = "原画")
        val stream = PlayableStream(
            platform = Platform.BILIBILI,
            roomId = "7734200",
            realRoomId = "7734200",
            qualities = listOf(quality),
            lines = listOf(txLine, alLine),
            currentQuality = quality,
            currentLine = txLine,
            url = "https://tx.example.com/live/guard_checks.flv?seq=1",
            candidateUrls = listOf(
                StreamCandidateUrl(txLine, "https://tx.example.com/live/guard_checks.flv?seq=1", StreamFormat.FLV),
                StreamCandidateUrl(alLine, "https://al.example.com/live/guard_checks.flv?seq=1", StreamFormat.FLV)
            ),
            format = StreamFormat.FLV
        )
        val freshStream = stream.copy(
            url = "https://tx.example.com/live/guard_checks.flv?seq=2",
            candidateUrls = listOf(
                StreamCandidateUrl(txLine, "https://tx.example.com/live/guard_checks.flv?seq=2", StreamFormat.FLV),
                StreamCandidateUrl(alLine, "https://al.example.com/live/guard_checks.flv?seq=2", StreamFormat.FLV)
            )
        )

        // 1. User pause() during active playback must never trigger stall refresh even after 10,000 ms
        controller.playStream(
            stream = stream,
            onRenewStream = {
                renewInvocations += 1
                freshStream
            }
        )
        val firstPlayer = createdPlayers.single()
        firstPlayer.emitPlaybackState(Player.STATE_READY)
        firstPlayer.emitIsPlaying(true)
        firstPlayer.emitVideoSize(1920, 1080)
        controller.onVideoFrameRendered()
        runCurrent()

        controller.pause()
        assertFalse(controller.wantsActivePlayback.value)
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(0, controller.stallRecoveryCount.value)
        assertEquals(0, renewInvocations)
        assertNull(controller.stallRecoveryNotice.value)

        // 2. Resuming via play() after a 10s (>= 4.5s) pause performs a clean live-edge resync
        //    (stallRecoveryCount stays 0, no stall notice, primary TX line preserved!)
        controller.setAutoRefreshOnStall(false)
        assertFalse(controller.autoRefreshOnStall.value)
        controller.play()
        assertTrue(controller.wantsActivePlayback.value)
        assertEquals(1, firstPlayer.stopCount)
        assertEquals(1, firstPlayer.clearMediaItemsCount)
        runCurrent()
        assertEquals(1, renewInvocations)
        assertEquals(0, controller.stallRecoveryCount.value)
        assertNull(controller.stallRecoveryNotice.value)
        assertEquals("https://tx.example.com/live/guard_checks.flv?seq=2", preparedUrls.last())

        // setAutoRefreshOnStall(false) disables both frozen-frame and mid-playback buffering auto-refresh
        firstPlayer.emitPlaybackState(Player.STATE_READY)
        firstPlayer.emitIsPlaying(true)
        firstPlayer.emitVideoSize(1920, 1080)
        controller.onVideoFrameRendered()
        runCurrent()

        // Frozen frames for 10,000 ms while setting is disabled -> 0 stall recoveries
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(0, controller.stallRecoveryCount.value)
        assertEquals(1, renewInvocations)

        // Mid-playback buffering for 10,000 ms while setting is disabled -> 0 stall recoveries
        firstPlayer.emitPlaybackState(Player.STATE_BUFFERING)
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(0, controller.stallRecoveryCount.value)
        assertEquals(1, renewInvocations)

        // 3. Re-enable setting, then user calls stop() -> 0 recoveries even after 10,000 ms
        controller.setAutoRefreshOnStall(true)
        assertTrue(controller.autoRefreshOnStall.value)
        controller.stop()
        assertFalse(controller.wantsActivePlayback.value)
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(0, controller.stallRecoveryCount.value)
        assertEquals(1, renewInvocations)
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

    @Test
    fun `phone call transient audio focus loss for 120s prevents watchdogs and resyncs live edge immediately on hangup preserving TX line`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val createdPlayers = ArrayList<FakeExoPlayerHandle>()
        val preparedUrls = ArrayList<String>()
        val renewGate = CompletableDeferred<PlayableStream?>()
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

        val txLine = StreamLine(id = "tx", name = "腾讯 CDN")
        val alLine = StreamLine(id = "al", name = "阿里 CDN")
        val quality = StreamQuality(id = "0", name = "原画")
        val initial = PlayableStream(
            platform = Platform.HUYA,
            roomId = "880205",
            realRoomId = "880205",
            qualities = listOf(quality),
            lines = listOf(txLine, alLine),
            currentQuality = quality,
            currentLine = txLine,
            url = "https://tx.flv.huya.com/src/880205.flv?seqid=pre_call_tx",
            candidateUrls = listOf(
                StreamCandidateUrl(txLine, "https://tx.flv.huya.com/src/880205.flv?seqid=pre_call_tx", StreamFormat.FLV),
                StreamCandidateUrl(alLine, "https://al.flv.huya.com/src/880205.flv?seqid=pre_call_al", StreamFormat.FLV)
            ),
            format = StreamFormat.FLV
        )
        val postCallFresh = initial.copy(
            url = "https://tx.flv.huya.com/src/880205.flv?seqid=post_call_live_tx",
            candidateUrls = listOf(
                StreamCandidateUrl(txLine, "https://tx.flv.huya.com/src/880205.flv?seqid=post_call_live_tx", StreamFormat.FLV),
                StreamCandidateUrl(alLine, "https://al.flv.huya.com/src/880205.flv?seqid=post_call_live_al", StreamFormat.FLV)
            )
        )

        controller.playStream(
            stream = initial,
            onRenewStream = {
                renewInvocations += 1
                renewGate.await()
            }
        )
        val player = createdPlayers.single()
        val listener = player.listeners.single()

        // Active healthy playback before incoming phone call
        player.emitPlaybackState(Player.STATE_READY)
        player.emitIsPlaying(true)
        player.emitVideoSize(1920, 1080)
        controller.onVideoFrameRendered()
        runCurrent()
        assertTrue(controller.isPlaying.value)
        assertTrue(controller.wantsActivePlayback.value)
        assertFalse(controller.isAudioFocusInterrupted.value)

        // Incoming phone call: transient audio focus loss suppresses playback
        player.emitPlaybackSuppressionReason(Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS)
        runCurrent()

        // ExoPlayer must remain suspended (NOT stopped!) so Media3 AudioFocusManager keeps its AudioFocusRequest
        assertTrue(controller.isAudioFocusInterrupted.value)
        assertTrue(controller.wantsActivePlayback.value)
        assertFalse(controller.isPlaying.value)
        assertEquals(0, player.stopCount)

        // 45s into the 120s phone call, even if CDN socket drops with IO error / EOF, controller must NOT retry mid-call!
        advanceTimeBy(45_000L)
        runCurrent()
        listener.onPlayerError(
            PlaybackException("Socket timeout during call", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)
        )
        advanceTimeBy(75_000L)
        runCurrent()

        assertEquals(0, renewInvocations)
        assertEquals(0, controller.stallRecoveryCount.value)
        assertNull(controller.stallRecoveryNotice.value)
        assertNull(controller.playerError.value)
        assertFalse(controller.isBuffering.value)
        assertEquals(0, player.stopCount)

        // Phone call hangs up after 120s -> AUDIOFOCUS_GAIN (PLAYBACK_SUPPRESSION_REASON_NONE)
        player.emitPlaybackSuppressionReason(Player.PLAYBACK_SUPPRESSION_REASON_NONE)

        // Synchronously upon hangup (even BEFORE async onRenewStream completes!):
        // ExoPlayer is stopped & cleared immediately so 0 ms of the 15s stale pre-call buffer plays!
        assertEquals(0, player.stalePlaybackResumedCount)
        assertEquals(1, player.stopCount)
        assertEquals(1, player.clearMediaItemsCount)
        assertFalse(player.playWhenReady)
        assertFalse(controller.isAudioFocusInterrupted.value)
        assertFalse(controller.isPlaying.value)
        assertTrue(controller.isBuffering.value)

        runCurrent()
        assertEquals(1, renewInvocations)
        renewGate.complete(postCallFresh)
        runCurrent()

        // Fresh live-edge stream prepared on primary TX line with playWhenReady = true, 0 stall count!
        assertEquals(0, controller.stallRecoveryCount.value)
        assertNull(controller.stallRecoveryNotice.value)
        assertEquals("https://tx.flv.huya.com/src/880205.flv?seqid=post_call_live_tx", preparedUrls.last())
        assertTrue(player.playWhenReady)
        assertEquals(2, player.prepareCount)

        controller.release()
    }

    @Test
    fun `brief transient audio focus dip under 4500ms resumes seamlessly without stream reload`() = runTest {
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

        val stream = sampleStream(url = "https://example.com/live/brief_focus_dip.flv")
        controller.playStream(
            stream = stream,
            onRenewStream = {
                renewInvocations += 1
                stream
            }
        )
        val player = createdPlayers.single()
        player.emitPlaybackState(Player.STATE_READY)
        player.emitIsPlaying(true)
        player.emitVideoSize(1920, 1080)
        controller.onVideoFrameRendered()
        runCurrent()

        // 1.5s notification audio dip (< 4.5s LIVE_PAUSE_RESYNC_THRESHOLD_MS)
        player.emitPlaybackSuppressionReason(Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS)
        runCurrent()
        assertTrue(controller.isAudioFocusInterrupted.value)

        advanceTimeBy(1_500L)
        runCurrent()
        player.emitPlaybackSuppressionReason(Player.PLAYBACK_SUPPRESSION_REASON_NONE)
        runCurrent()

        // Must resume seamlessly without stopping or reloading stream
        assertFalse(controller.isAudioFocusInterrupted.value)
        assertTrue(controller.isPlaying.value)
        assertTrue(controller.wantsActivePlayback.value)
        assertEquals(0, renewInvocations)
        assertEquals(0, player.stopCount)
        assertEquals(1, player.prepareCount)
        assertEquals(0, controller.stallRecoveryCount.value)

        // Subsequent smooth rendering continues with 0 false stall recoveries
        repeat(10) {
            advanceTimeBy(200L)
            controller.onVideoFrameRendered()
            runCurrent()
        }
        assertEquals(0, controller.stallRecoveryCount.value)
        assertEquals(0, renewInvocations)

        controller.release()
    }

    @Test
    fun `permanent audio focus loss and audio becoming noisy clear wantsActivePlayback without auto-resuming`() = runTest {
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

        val txLine = StreamLine(id = "tx", name = "腾讯 CDN")
        val alLine = StreamLine(id = "al", name = "阿里 CDN")
        val quality = StreamQuality(id = "10000", name = "原画")
        val initial = PlayableStream(
            platform = Platform.DOUYU,
            roomId = "9999",
            realRoomId = "9999",
            qualities = listOf(quality),
            lines = listOf(txLine, alLine),
            currentQuality = quality,
            currentLine = txLine,
            url = "https://tx.douyu.com/live/9999.flv?wsTime=1",
            candidateUrls = listOf(
                StreamCandidateUrl(txLine, "https://tx.douyu.com/live/9999.flv?wsTime=1", StreamFormat.FLV),
                StreamCandidateUrl(alLine, "https://al.douyu.com/live/9999.flv?wsTime=1", StreamFormat.FLV)
            ),
            format = StreamFormat.FLV
        )
        val renewed = initial.copy(
            url = "https://tx.douyu.com/live/9999.flv?wsTime=2",
            candidateUrls = listOf(
                StreamCandidateUrl(txLine, "https://tx.douyu.com/live/9999.flv?wsTime=2", StreamFormat.FLV),
                StreamCandidateUrl(alLine, "https://al.douyu.com/live/9999.flv?wsTime=2", StreamFormat.FLV)
            )
        )

        controller.playStream(
            stream = initial,
            onRenewStream = {
                renewInvocations += 1
                renewed
            }
        )
        val player = createdPlayers.single()
        player.emitPlaybackState(Player.STATE_READY)
        player.emitIsPlaying(true)
        player.emitVideoSize(1920, 1080)
        controller.onVideoFrameRendered()
        runCurrent()
        assertTrue(controller.wantsActivePlayback.value)

        val commands = mutableListOf<Boolean>()
        controller.onMediaPlaybackRequest = { commands.add(it) }
        // 1. Another media app takes permanent AUDIOFOCUS_LOSS
        player.emitPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS)
        runCurrent()
        assertFalse(controller.wantsActivePlayback.value)
        assertFalse(controller.isPlaying.value)
        assertFalse(controller.isAudioFocusInterrupted.value)

        // Advancing 30s and receiving PLAYBACK_SUPPRESSION_REASON_NONE must NOT auto-resume or fire watchdogs
        advanceTimeBy(30_000L)
        player.emitPlaybackSuppressionReason(Player.PLAYBACK_SUPPRESSION_REASON_NONE)
        runCurrent()
        assertFalse(controller.wantsActivePlayback.value)
        assertFalse(controller.isPlaying.value)
        assertEquals(0, renewInvocations)
        assertEquals(0, controller.stallRecoveryCount.value)

        // 2. Bluetooth headset sends REMOTE resume after 30s pause -> resyncs live edge preserving TX line!
        player.emitPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE)
        runCurrent()
        assertTrue(controller.wantsActivePlayback.value)
        assertEquals(1, renewInvocations)
        assertEquals(0, controller.stallRecoveryCount.value)
        assertEquals("https://tx.douyu.com/live/9999.flv?wsTime=2", preparedUrls.last())

        // 3. Headphone unplug (AUDIO_BECOMING_NOISY) also pauses cleanly without auto-resume
        player.emitPlaybackState(Player.STATE_READY)
        player.emitIsPlaying(true)
        controller.onVideoFrameRendered()
        runCurrent()

        player.emitPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)
        runCurrent()
        assertFalse(controller.wantsActivePlayback.value)
        assertFalse(controller.isPlaying.value)
        advanceTimeBy(15_000L)
        runCurrent()
        assertEquals(1, renewInvocations)
        assertEquals(0, controller.stallRecoveryCount.value)
        assertEquals(listOf(false, true, false), commands)
        controller.release()
    }

    @Test
    fun externalPauseCancelsPendingResyncAndRoomLookupWithoutBlockingExplicitReplay() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
        val renew = CompletableDeferred<PlayableStream>()
        val controller = StreamPlayerController(
            ContextWrapper(null), dummyCallFactory, dispatcher, dispatcher,
            exoPlayerFactory = { player.proxy },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() },
            clockMs = { testScheduler.currentTime }
        )
        val commands = mutableListOf<Boolean>()
        controller.onMediaPlaybackRequest = { commands.add(it) }
        try {
            controller.playStream(sampleStream(), onRenewStream = { renew.await() })
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            player.emitPlaybackSuppressionReason(Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS)
            player.emitPlaybackSuppressionReason(Player.PLAYBACK_SUPPRESSION_REASON_NONE)
            controller.resyncLiveEdgePreservingSelection("test")
            runCurrent()
            player.emitPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            assertTrue(commands.isEmpty())
            assertTrue(controller.isBuffering.value)
            player.emitPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)
            renew.complete(sampleStream(url = "https://example.com/renewed.flv"))
            runCurrent()
            player.emitPlaybackState(Player.STATE_BUFFERING)
            assertFalse(controller.isBuffering.value)
            assertFalse(controller.wantsActivePlayback.value)
            assertEquals(1, player.setMediaSourceCount)
            assertEquals(listOf(false), commands)
            controller.setPlaybackFromMediaControl(true)
            assertTrue(controller.wantsActivePlayback.value)
            assertTrue(controller.isBuffering.value)
            assertEquals(listOf(false, true), commands)
        } finally {
            controller.release()
        }
    }

    @Test
    fun foregroundHeadsetPauseRetainsMediaControlsOnlyUntilTimeoutOrStop() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
        val controller = StreamPlayerController(
            ContextWrapper(null), dummyCallFactory, dispatcher, dispatcher,
            exoPlayerFactory = { player.proxy },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() },
            clockMs = { testScheduler.currentTime }
        )
        val service = LivePlaybackServiceController(
            ContextWrapper(null), controller, initialBackgroundPlay = true,
            initialRoomActive = true, scope = backgroundScope
        )
        try {
            controller.playStream(sampleStream())
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            runCurrent()
            controller.setPlaybackFromMediaControl(false)
            assertTrue(service.shouldKeepServiceRunning())
            assertFalse(LivePlaybackService.computeNotificationPlaybackActive(controller))
            advanceTimeBy(1_000L)
            controller.setPlaybackFromMediaControl(true)
            assertTrue(player.playWhenReady)
            assertFalse(controller.mediaResumeWindow.value)
            controller.setPlaybackFromMediaControl(false)
            advanceTimeBy(StreamPlayerController.MEDIA_RESUME_WINDOW_MS - 1)
            assertTrue(service.shouldKeepServiceRunning())
            advanceTimeBy(1L)
            runCurrent()
            assertFalse(service.shouldKeepServiceRunning())
            controller.setPlaybackFromMediaControl(true)
            player.emitPlaybackState(Player.STATE_READY)
            controller.setPlaybackFromMediaControl(false)
            assertTrue(service.shouldKeepServiceRunning())
            controller.stopPlayback()
            assertFalse(service.shouldKeepServiceRunning())
            assertFalse(controller.mediaResumeWindow.value)
        } finally {
            service.release()
            controller.release()
        }
    }

    @Test
    fun `screen-off background audio suppresses frozen-frame loop while bufferingStallJob still recovers real network stalls`() = runTest {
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

        val stream = sampleStream(url = "https://example.com/live/screen_off_audio.flv")
        controller.playStream(
            stream = stream,
            onRenewStream = {
                renewInvocations += 1
                sampleStream(url = "https://example.com/live/screen_off_audio_recovered.flv")
            }
        )
        val player = createdPlayers.single()
        player.emitPlaybackState(Player.STATE_READY)
        player.emitIsPlaying(true)
        player.emitVideoSize(1920, 1080)
        controller.onVideoFrameRendered()
        runCurrent()

        // User locks screen for background audio listening -> no UI Surface renders video frames
        controller.setHostForegroundState(false)
        assertFalse(controller.isHostInForeground.value)

        // 30,000 ms of zero video frames while audio plays smoothly -> 0 false frozen-frame stall refreshes!
        advanceTimeBy(30_000L)
        runCurrent()
        assertEquals(0, controller.stallRecoveryCount.value)
        assertEquals(0, renewInvocations)
        assertNull(controller.stallRecoveryNotice.value)

        // Real network stall (STATE_BUFFERING >= 2,000 ms) while screen is off STILL auto-recovers!
        player.emitPlaybackState(Player.STATE_BUFFERING)
        runCurrent()
        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals(1, controller.stallRecoveryCount.value)
        assertEquals(1, renewInvocations)

        // Recovered background audio plays another 20s with screen off -> 0 extra stall refreshes
        player.emitPlaybackState(Player.STATE_READY)
        player.emitIsPlaying(true)
        runCurrent()
        advanceTimeBy(20_000L)
        runCurrent()
        assertEquals(1, controller.stallRecoveryCount.value)

        // User unlocks screen -> host returns to foreground cleanly without false misfire on old frame timestamp
        controller.onHostForegrounded()
        assertTrue(controller.isHostInForeground.value)
        advanceTimeBy(1_500L)
        controller.onVideoFrameRendered()
        runCurrent()
        assertEquals(1, controller.stallRecoveryCount.value)

        controller.release()
    }

    @Test
    fun backgroundVideoRestoresStallBudgetOnlyAfterUninterruptedPlayback() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val limit = StreamPlayerController.MAX_CONSECUTIVE_STALL_RECOVERIES
        val windowMs = StreamPlayerController.SMOOTH_PLAYBACK_RESET_MS
        for (playingMs in listOf(windowMs - 1, windowMs)) {
            val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
            val controller = StreamPlayerController(
                ContextWrapper(null), dummyCallFactory, dispatcher, dispatcher,
                exoPlayerFactory = { player.proxy },
                mediaSourceBuilder = { _, _ -> fakeMediaSource() },
                clockMs = { testScheduler.currentTime }
            )
            try {
                controller.playStream(sampleStream())
                controller.setHostForegroundState(false)
                repeat(limit + 1) { attempt ->
                    player.emitPlaybackState(Player.STATE_READY)
                    if (attempt > 0) {
                        // READY alone cannot establish a successful recovery.
                        advanceTimeBy(windowMs)
                        runCurrent()
                        assertNotNull(controller.stallRecoveryNotice.value)
                    }
                    player.emitIsPlaying(true)
                    assertNull(controller.stallRecoveryNotice.value)
                    advanceTimeBy(playingMs)
                    runCurrent()
                    player.emitIsPlaying(false)
                    player.emitPlaybackState(Player.STATE_BUFFERING)
                    advanceTimeBy(StreamPlayerController.STALL_AUTO_REFRESH_TIMEOUT_MS)
                    runCurrent()
                }
                if (playingMs < windowMs) {
                    assertEquals(limit, controller.stallRecoveryCount.value)
                    assertNotNull(controller.playerError.value)
                } else {
                    assertEquals(limit + 1, controller.stallRecoveryCount.value)
                    assertNull(controller.playerError.value)
                }
            } finally {
                controller.release()
            }
        }
    }

    @Test
    fun foregroundFrameWatchdogReplacesPendingBackgroundResetImmediately() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
        val controller = StreamPlayerController(
            ContextWrapper(null), dummyCallFactory, dispatcher, dispatcher,
            exoPlayerFactory = { player.proxy },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() },
            clockMs = { testScheduler.currentTime }
        )
        try {
            controller.playStream(sampleStream())
            advanceTimeBy(StreamPlayerController.INITIAL_CONNECT_STALL_TIMEOUT_MS)
            runCurrent()
            assertEquals(1, controller.stallRecoveryCount.value)
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            player.emitVideoSize(1920, 1080)
            controller.onVideoFrameRendered()
            runCurrent()
            controller.setHostForegroundState(false)
            assertNull(controller.stallRecoveryNotice.value)
            advanceTimeBy(3_000L)
            controller.onHostForegrounded()
            advanceTimeBy(StreamPlayerController.STALL_AUTO_REFRESH_TIMEOUT_MS - 1)
            runCurrent()
            assertEquals(1, controller.stallRecoveryCount.value)
            advanceTimeBy(1L)
            runCurrent()
            assertEquals(2, controller.stallRecoveryCount.value)
        } finally {
            controller.release()
        }
    }

    @Test
    fun `os cgroup freeze clock jump resyncs live edge without incrementing stallRecoveryCount or rotating CDN line`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val createdPlayers = ArrayList<FakeExoPlayerHandle>()
        val preparedUrls = ArrayList<String>()
        var cgroupFrozenClockOffsetMs = 0L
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
            clockMs = { testScheduler.currentTime + cgroupFrozenClockOffsetMs }
        )

        val txLine = StreamLine(id = "tx", name = "腾讯 CDN")
        val alLine = StreamLine(id = "al", name = "阿里 CDN")
        val quality = StreamQuality(id = "10000", name = "原画")
        val initial = PlayableStream(
            platform = Platform.HUYA,
            roomId = "520",
            realRoomId = "520",
            qualities = listOf(quality),
            lines = listOf(txLine, alLine),
            currentQuality = quality,
            currentLine = txLine,
            url = "https://tx.flv.huya.com/src/520.flv?seq=1",
            candidateUrls = listOf(
                StreamCandidateUrl(txLine, "https://tx.flv.huya.com/src/520.flv?seq=1", StreamFormat.FLV),
                StreamCandidateUrl(alLine, "https://al.flv.huya.com/src/520.flv?seq=1", StreamFormat.FLV)
            ),
            format = StreamFormat.FLV
        )
        var seq = 1
        controller.playStream(
            stream = initial,
            onRenewStream = {
                renewInvocations += 1
                seq += 1
                initial.copy(
                    url = "https://tx.flv.huya.com/src/520.flv?seq=$seq",
                    candidateUrls = listOf(
                        StreamCandidateUrl(txLine, "https://tx.flv.huya.com/src/520.flv?seq=$seq", StreamFormat.FLV),
                        StreamCandidateUrl(alLine, "https://al.flv.huya.com/src/520.flv?seq=$seq", StreamFormat.FLV)
                    )
                )
            }
        )
        val player = createdPlayers.single()

        // 1. OS cgroup freeze during active frame watchdog poll (250ms expected delay jumps by +15,000ms)
        player.emitPlaybackState(Player.STATE_READY)
        player.emitIsPlaying(true)
        player.emitVideoSize(1920, 1080)
        controller.onVideoFrameRendered()
        runCurrent()

        cgroupFrozenClockOffsetMs += 15_000L
        advanceTimeBy(StreamPlayerController.STALL_WATCHDOG_POLL_INTERVAL_MS)
        runCurrent()

        assertEquals(1, renewInvocations)
        assertEquals(0, controller.stallRecoveryCount.value)
        assertNull(controller.stallRecoveryNotice.value)
        assertEquals("https://tx.flv.huya.com/src/520.flv?seq=2", preparedUrls.last())

        // 2. OS cgroup freeze during mid-playback STATE_BUFFERING timer (2000ms expected delay jumps by +8,000ms)
        player.emitPlaybackState(Player.STATE_READY)
        player.emitIsPlaying(true)
        runCurrent()
        player.emitPlaybackState(Player.STATE_BUFFERING)
        runCurrent()

        cgroupFrozenClockOffsetMs += 8_000L
        advanceTimeBy(StreamPlayerController.STALL_AUTO_REFRESH_TIMEOUT_MS)
        runCurrent()

        assertEquals(2, renewInvocations)
        assertEquals(0, controller.stallRecoveryCount.value)
        assertNull(controller.stallRecoveryNotice.value)
        assertEquals("https://tx.flv.huya.com/src/520.flv?seq=3", preparedUrls.last())

        controller.release()
    }

    @Test
    fun `onNetworkRestored recovers terminal network error preserving CDN line and LiveSessionForwardingPlayer strips seek commands`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val createdPlayers = ArrayList<FakeExoPlayerHandle>()
        val preparedUrls = ArrayList<String>()
        var isNetworkOnline = false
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

        controller.updateRoomMetadata(
            title = "LPL 春季赛官方直播",
            subtitle = "虎牙 · 英雄联盟赛事"
        )
        assertEquals("LPL 春季赛官方直播", controller.buildCurrentMediaMetadata().title.toString())
        assertEquals("虎牙 · 英雄联盟赛事", controller.buildCurrentMediaMetadata().artist.toString())

        val txLine = StreamLine(id = "tx", name = "腾讯 CDN")
        val initial = sampleStream(url = "https://tx.example.com/live/lpl.flv?token=1").copy(currentLine = txLine)
        val recovered = initial.copy(url = "https://tx.example.com/live/lpl.flv?token=restored")

        controller.playStream(
            stream = initial,
            onRenewStream = {
                renewInvocations += 1
                if (isNetworkOnline) recovered else null
            }
        )
        val player = createdPlayers.single()
        val listener = player.listeners.single()

        player.emitPlaybackState(Player.STATE_READY)
        player.emitIsPlaying(true)
        runCurrent()

        // Verify LiveSessionForwardingPlayer strips COMMAND_SEEK_* and routes play/pause/stop cleanly
        var closeRoomCalled = 0
        val forwarding = LiveSessionForwardingPlayer(
            delegateExoPlayer = player.proxy,
            playerController = controller,
            onCloseRoom = { closeRoomCalled += 1 }
        )
        assertFalse(forwarding.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM))
        assertFalse(forwarding.isCommandAvailable(Player.COMMAND_SEEK_BACK))
        assertFalse(forwarding.isCommandAvailable(Player.COMMAND_SEEK_FORWARD))
        assertTrue(forwarding.isCommandAvailable(Player.COMMAND_PLAY_PAUSE))
        assertTrue(forwarding.isCommandAvailable(Player.COMMAND_STOP))
        assertFalse(forwarding.isCurrentMediaItemSeekable)
        assertTrue(forwarding.isCurrentMediaItemLive)

        // Network drops completely -> error renewal fails while offline -> enters playerError with wantsActivePlayback == true
        listener.onPlayerError(
            PlaybackException("Offline", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        )
        advanceTimeBy(1_000L)
        runCurrent()
        assertNotNull(controller.playerError.value)
        assertTrue(controller.wantsActivePlayback.value)

        // Wi-Fi / 5G comes back online -> onNetworkRestored() automatically resyncs live edge!
        isNetworkOnline = true
        controller.onNetworkRestored()
        runCurrent()

        assertNull(controller.playerError.value)
        assertEquals(0, controller.stallRecoveryCount.value)
        assertEquals("https://tx.example.com/live/lpl.flv?token=restored", preparedUrls.last())

        val commands = mutableListOf<Boolean>()
        controller.onMediaPlaybackRequest = { commands.add(it) }
        forwarding.pause()
        forwarding.play()
        assertEquals(listOf(false, true), commands)
        controller.discardStream()
        forwarding.play()
        assertNull(controller.currentStream.value)
        assertEquals(listOf(false, true), commands)

        // ForwardingPlayer stop() invokes onCloseRoom callback
        forwarding.stop()
        assertEquals(1, closeRoomCalled)

        controller.release()
    }

    private class RecordingSurfaceView : SurfaceView(ContextWrapper(null)) {
        private var recordedVisibility: Int = View.VISIBLE
        private var recordedKeepScreenOn: Boolean = true

        override fun setVisibility(visibility: Int) {
            recordedVisibility = visibility
        }

        override fun getVisibility(): Int = recordedVisibility

        override fun setKeepScreenOn(keepScreenOn: Boolean) {
            recordedKeepScreenOn = keepScreenOn
        }

        override fun getKeepScreenOn(): Boolean = recordedKeepScreenOn
    }

    private class RecordingTextureView : TextureView(ContextWrapper(null)) {
        private var recordedVisibility: Int = View.VISIBLE
        private var recordedKeepScreenOn: Boolean = true

        override fun setVisibility(visibility: Int) {
            recordedVisibility = visibility
        }

        override fun getVisibility(): Int = recordedVisibility

        override fun setKeepScreenOn(keepScreenOn: Boolean) {
            recordedKeepScreenOn = keepScreenOn
        }

        override fun getKeepScreenOn(): Boolean = recordedKeepScreenOn
    }

    @Test
    fun `SurfaceView bind unbind COVER TextureView handoff and synchronous View GONE on stop prevent exit ghosting`() = runTest {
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

        val surfaceView = RecordingSurfaceView()
        val coverTextureView = RecordingTextureView()

        // 1. Bind SurfaceView and start stream -> bound directly to ExoPlayer
        controller.bindSurfaceView(surfaceView)
        controller.playStream(sampleStream(url = "https://example.com/live/hwc_overlay.flv"))
        val firstPlayer = createdPlayers.single()
        assertSame(surfaceView, firstPlayer.boundSurfaceView)
        assertNull(firstPlayer.boundTextureView)
        assertEquals(View.VISIBLE, surfaceView.visibility)
        controller.bindSurfaceView(surfaceView)
        assertEquals(1, firstPlayer.setSurfaceViewCount)

        // 2. Switching to COVER TextureView detaches SurfaceView cleanly; switching back detaches TextureView
        controller.bindTextureView(coverTextureView)
        assertNull(firstPlayer.boundSurfaceView)
        assertEquals(1, firstPlayer.clearedSurfaceViewCount)
        assertSame(coverTextureView, firstPlayer.boundTextureView)
        controller.bindTextureView(coverTextureView)
        assertEquals(1, firstPlayer.setTextureViewCount)

        controller.bindSurfaceView(surfaceView)
        assertNull(firstPlayer.boundTextureView)
        assertEquals(1, firstPlayer.clearedTextureViewCount)
        assertSame(surfaceView, firstPlayer.boundSurfaceView)

        // 3. Rebuilding ExoPlayer on decode-mode switch preserves SurfaceView attachment
        controller.setDecodeMode(DecodeMode.SOFTWARE_ONLY)
        assertEquals(2, createdPlayers.size)
        val secondPlayer = createdPlayers[1]
        assertSame(surfaceView, secondPlayer.boundSurfaceView)
        controller.bindSurfaceView(surfaceView)
        assertEquals(1, secondPlayer.setSurfaceViewCount)

        // 4. Explicit unbindSurfaceView detaches SurfaceView from active ExoPlayer
        controller.unbindSurfaceView(surfaceView)
        assertNull(secondPlayer.boundSurfaceView)
        assertEquals(1, secondPlayer.clearedSurfaceViewCount)

        // 5. Re-bind SurfaceView with keepScreenOn = true, then call stop():
        //    must synchronously hide SurfaceView (View.GONE, keepScreenOn = false) and clearVideoSurfaceView!
        surfaceView.keepScreenOn = true
        surfaceView.visibility = View.VISIBLE
        controller.bindSurfaceView(surfaceView)
        assertSame(surfaceView, secondPlayer.boundSurfaceView)

        controller.stop()
        assertFalse(surfaceView.keepScreenOn)
        assertEquals(View.GONE, surfaceView.visibility)
        assertNull(secondPlayer.boundSurfaceView)
        assertEquals(2, secondPlayer.clearedSurfaceViewCount)
        assertEquals(1, secondPlayer.releaseCount)

        controller.release()
    }

    @Test
    fun `isFirstFrameRendered and videoFrameRate track lifecycle transitions and ForwardingPlayer locks speed command`() = runTest {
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

        assertFalse(controller.isFirstFrameRendered.value)
        assertEquals(0f, controller.videoFrameRate.value, 0.001f)

        // Open Room A: shutter stays closed (isFirstFrameRendered == false) until first frame renders
        val roomA = sampleStream(roomId = "1001", url = "https://example.com/live/1001_orig.flv")
        controller.playStream(roomA, onRenewStream = { roomA })
        val player = createdPlayers.single()
        assertFalse(controller.isFirstFrameRendered.value)

        // Valid 60fps format updates videoFrameRate; bogus 1000fps FLV metadata is sanitized to 0f
        player.emitVideoInputFormat(60f)
        assertEquals(60f, controller.videoFrameRate.value, 0.001f)
        player.emitVideoInputFormat(1000f)
        assertEquals(0f, controller.videoFrameRate.value, 0.001f)
        player.emitVideoInputFormat(59.94f)
        assertEquals(59.94f, controller.videoFrameRate.value, 0.001f)

        // Verify LiveSessionForwardingPlayer strips COMMAND_SET_SPEED_AND_PITCH and ignores external speed changes
        val forwarding = LiveSessionForwardingPlayer(
            delegateExoPlayer = player.proxy,
            playerController = controller,
            onCloseRoom = {}
        )
        assertFalse(forwarding.isCommandAvailable(Player.COMMAND_SET_SPEED_AND_PITCH))
        assertFalse(forwarding.availableCommands.contains(Player.COMMAND_SET_SPEED_AND_PITCH))
        forwarding.setPlaybackSpeed(2.0f)
        forwarding.setPlaybackParameters(PlaybackParameters(1.5f, 1.0f))
        assertEquals(1.0f, player.playbackParameters.speed, 0.001f)

        // First video frame arrives -> shutter opens
        player.emitPlaybackState(Player.STATE_READY)
        player.emitIsPlaying(true)
        controller.onVideoFrameRendered()
        assertTrue(controller.isFirstFrameRendered.value)

        // Same-room quality/line switch keeps isFirstFrameRendered true (no black flash)
        val roomABluRay = roomA.copy(
            currentQuality = StreamQuality(id = "400", name = "蓝光"),
            url = "https://example.com/live/1001_bluray.flv"
        )
        controller.playStream(roomABluRay, onRenewStream = { roomABluRay })
        assertTrue(controller.isFirstFrameRendered.value)

        // Cross-room switch to Room B immediately resets isFirstFrameRendered to false & videoFrameRate to 0f
        val roomB = sampleStream(roomId = "2002", url = "https://example.com/live/2002.flv")
        controller.playStream(roomB, onRenewStream = { roomB })
        assertFalse(controller.isFirstFrameRendered.value)
        assertEquals(0f, controller.videoFrameRate.value, 0.001f)

        player.emitPlaybackState(Player.STATE_READY)
        player.emitIsPlaying(true)
        player.emitVideoInputFormat(120f)
        controller.onVideoFrameRendered()
        assertTrue(controller.isFirstFrameRendered.value)
        assertEquals(120f, controller.videoFrameRate.value, 0.001f)

        // Long pause (>= 4.5s) -> play() triggers live-edge resync, resetting isFirstFrameRendered to false
        controller.pause()
        advanceTimeBy(5_000L)
        controller.play()
        assertFalse(controller.isFirstFrameRendered.value)
        runCurrent()

        player.emitPlaybackState(Player.STATE_READY)
        player.emitIsPlaying(true)
        controller.onVideoFrameRendered()
        assertTrue(controller.isFirstFrameRendered.value)

        // stop() resets both isFirstFrameRendered and videoFrameRate synchronously
        controller.stop()
        assertFalse(controller.isFirstFrameRendered.value)
        assertEquals(0f, controller.videoFrameRate.value, 0.001f)

        controller.release()
    }

    @Test
    fun `HTTP-FLV live-edge catch-up hysteresis engages 1_04x settles at 3000ms and resets immediately on buffering or splice`() = runTest {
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

        controller.playStream(sampleStream(url = "https://example.com/live/catchup_test.flv", format = StreamFormat.FLV))
        val player = createdPlayers.single()
        player.emitPlaybackState(Player.STATE_READY)
        player.emitIsPlaying(true)
        runCurrent()
        assertEquals(1.0f, controller.activePlaybackSpeed.value, 0.001f)

        // 1. During 5s post-buffer cooldown (t = 1s..4s), even 4 samples >= 6,500ms must NOT engage 1.04f
        player.totalBufferedDurationMs = 7_200L
        advanceTimeBy(4_000L)
        runCurrent()
        assertEquals(1.0f, controller.activePlaybackSpeed.value, 0.001f)
        assertEquals(1.0f, player.playbackParameters.speed, 0.001f)

        // Drop buffer to normal 4,000ms at t = 5,000ms so cooldown completes with 0 consecutive high samples
        player.totalBufferedDurationMs = 4_000L
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(1.0f, controller.activePlaybackSpeed.value, 0.001f)

        // 2. After 5s post-buffer cooldown, require 3 consecutive 1s samples >= 6,500ms to engage 1.04x
        player.totalBufferedDurationMs = 7_000L
        advanceTimeBy(1_000L) // Sample 1
        runCurrent()
        assertEquals(1.0f, controller.activePlaybackSpeed.value, 0.001f)

        advanceTimeBy(1_000L) // Sample 2
        runCurrent()
        assertEquals(1.0f, controller.activePlaybackSpeed.value, 0.001f)

        advanceTimeBy(1_000L) // Sample 3 -> engages 1.04x pitch-preserved (1.0f)!
        runCurrent()
        assertEquals(1.04f, controller.activePlaybackSpeed.value, 0.001f)
        assertEquals(1.04f, player.playbackParameters.speed, 0.001f)
        assertEquals(1.0f, player.playbackParameters.pitch, 0.001f)

        // 3. Hysteresis band: draining through 5,000ms and 3,500ms (> 3,000ms) keeps 1.04f active
        player.totalBufferedDurationMs = 5_000L
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(1.04f, controller.activePlaybackSpeed.value, 0.001f)

        player.totalBufferedDurationMs = 3_500L
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(1.04f, controller.activePlaybackSpeed.value, 0.001f)

        // 4. Reaching <= 3,000ms settles cleanly back to 1.0f (PlaybackParameters.DEFAULT)
        player.totalBufferedDurationMs = 3_000L
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(1.0f, controller.activePlaybackSpeed.value, 0.001f)
        assertEquals(PlaybackParameters.DEFAULT, player.playbackParameters)

        // 5. Re-engage 1.04f (3 samples >= 6,500ms), then verify 0ms synchronous reset on STATE_BUFFERING
        player.totalBufferedDurationMs = 7_500L
        advanceTimeBy(3_000L)
        runCurrent()
        assertEquals(1.04f, controller.activePlaybackSpeed.value, 0.001f)

        player.emitPlaybackState(Player.STATE_BUFFERING)
        // Synchronously reset in 0ms before advancing virtual clock!
        assertEquals(1.0f, controller.activePlaybackSpeed.value, 0.001f)
        assertEquals(PlaybackParameters.DEFAULT, player.playbackParameters)

        // 6. Recover to STATE_READY, wait 5s post-rebuffer hold + 3s high buffer -> 1.04f,
        //    then verify immediate 0ms reset when flvInPlaceRecoveryActive == true!
        advanceTimeBy(500L)
        player.emitPlaybackState(Player.STATE_READY)
        player.emitIsPlaying(true)
        player.totalBufferedDurationMs = 4_000L
        advanceTimeBy(5_000L)
        runCurrent()

        player.totalBufferedDurationMs = 8_000L
        advanceTimeBy(3_000L)
        runCurrent()
        assertEquals(1.04f, controller.activePlaybackSpeed.value, 0.001f)

        controller.flvInPlaceRecoveryActive.set(true)
        controller.onVideoFrameRendered()
        assertEquals(1.0f, controller.activePlaybackSpeed.value, 0.001f)
        assertEquals(PlaybackParameters.DEFAULT, player.playbackParameters)

        // While Douyu 285s in-place splice is active, catch-up must stay suppressed even with 8,000ms buffer
        advanceTimeBy(4_000L)
        runCurrent()
        assertEquals(1.0f, controller.activePlaybackSpeed.value, 0.001f)

        // Once splice completes (flvInPlaceRecoveryActive = false), catch-up resumes without state transition
        controller.flvInPlaceRecoveryActive.set(false)
        advanceTimeBy(3_000L)
        runCurrent()
        assertEquals(1.04f, controller.activePlaybackSpeed.value, 0.001f)

        // Emergency < 2,500ms buffer resets to 1.0f immediately
        player.totalBufferedDurationMs = 2_200L
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(1.0f, controller.activePlaybackSpeed.value, 0.001f)

        // 7. HLS streams delegate speed control exclusively to Media3 (manual FLV catch-up stays inactive)
        val paramsCountBeforeHls = player.setPlaybackParametersCount
        controller.playStream(
            sampleStream(
                url = "https://example.com/live/hls_room.m3u8",
                format = StreamFormat.HLS
            )
        )
        player.emitPlaybackState(Player.STATE_READY)
        player.emitIsPlaying(true)
        player.totalBufferedDurationMs = 9_500L
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(paramsCountBeforeHls, player.setPlaybackParametersCount)
        assertEquals(1.0f, controller.activePlaybackSpeed.value, 0.001f)

        controller.release()
    }

    @Test
    fun `streamTelemetry computes 1_5s warmup and 5s average bitrate and speed freezes to 0 on 0 frames and resets on stop`() = runTest {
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

        try {
            // Disable stall auto-refresh so we can also deterministically test a full 5s frozen-frame window
            controller.setAutoRefreshOnStall(false)
            assertEquals(PlayerStreamTelemetry(), controller.streamTelemetry.value)

            // 1. Start HTTP-FLV playback -> initial 1.5s warmup window
            controller.playStream(sampleStream(url = "https://tx.flv.huya.com/src/60066.flv", format = StreamFormat.FLV))
            val player = createdPlayers.single()
            player.emitVideoSize(1920, 1080)
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            runCurrent()

            var ptsUs = 0L
            // Over 1,500ms: receive 1,875,000 socket bytes (= 1,250,000 B/s),
            // demux 90 frames * 16,000 bytes/frame (= 1,440,000 elementary bytes), and render 90 frames at 60fps
            controller.recordSimulatedNetworkBytesForTest(1_875_000L)
            controller.recordSimulatedFlvDemuxForTest(mediaBytes = 1_440_000L, videoFrames = 90L, mediaDurationMs = 1_500L)
            repeat(90) {
                controller.onVideoFrameRendered(presentationTimeUs = ptsUs)
                ptsUs += 16_667L
            }

            // Before 1,500ms warmup completes, hasSample must still be false
            advanceTimeBy(1_499L)
            runCurrent()
            assertFalse(controller.streamTelemetry.value.hasSample)

            // At 1,500ms warmup tick: first sample emitted!
            advanceTimeBy(1L)
            runCurrent()
            val warmupSample = controller.streamTelemetry.value
            assertTrue(warmupSample.hasSample)
            assertEquals(1_250_000L, warmupSample.networkBytesPerSec)
            assertTrue("Warmup FPS should be ~60fps, got ${warmupSample.renderedFps}", warmupSample.renderedFps in 59.0f..61.5f)
            // 16,000 bytes/frame * ~60.67 fps * 8 ≈ 7.68..7.77 Mbps
            assertTrue(
                "Warmup media bitrate should be ~7.68 Mbps, got ${warmupSample.mediaBitrateBps}",
                warmupSample.mediaBitrateBps in 7_550_000L..7_850_000L
            )

            // 2. Next window strictly refreshes every 5,000ms (NOT before 5s!) and decouples mediaBitrateBps from CDN burst!
            // Simulate CDN burst: 15,000,000 socket bytes over 5s (= 3,000,000 B/s network speed),
            // 450 demuxed frames * 20,000 bytes/frame (= 9,000,000 bytes, 7.5s of burst media),
            // while screen renders 300 frames at exact 60.0fps (300 * 16,667us = 5,000,100us = 5,000ms)!
            controller.recordSimulatedNetworkBytesForTest(15_000_000L)
            controller.recordSimulatedFlvDemuxForTest(mediaBytes = 9_000_000L, videoFrames = 450L, mediaDurationMs = 7_500L)
            repeat(300) {
                controller.onVideoFrameRendered(presentationTimeUs = ptsUs)
                ptsUs += 16_667L
            }

            advanceTimeBy(4_999L)
            runCurrent()
            assertEquals("Telemetry must NOT refresh before full 5,000ms interval", warmupSample, controller.streamTelemetry.value)

            advanceTimeBy(1L)
            runCurrent()
            val fiveSecSample = controller.streamTelemetry.value
            assertTrue(fiveSecSample.hasSample)
            assertEquals(3_000_000L, fiveSecSample.networkBytesPerSec)
            assertEquals(60.0f, fiveSecSample.renderedFps, 0.05f)
            // avgBytesPerFrame = 20,000 * 60.0 fps * 8 = 9,600,000 bps (unaffected by 7.5s CDN burst!)
            assertEquals(9_600_000L, fiveSecSample.mediaBitrateBps)

            // A one-second freeze still leaves 60 frames per media second, but only
            // 48 per elapsed second. Encoded bitrate should not decrease with it.
            controller.recordSimulatedFlvDemuxForTest(mediaBytes = 4_800_000L, videoFrames = 240L, mediaDurationMs = 4_000L)
            repeat(240) {
                controller.onVideoFrameRendered(presentationTimeUs = ptsUs)
                ptsUs += 16_667L
            }
            advanceTimeBy(5_000L)
            runCurrent()
            assertEquals(48f, controller.streamTelemetry.value.renderedFps, 0.01f)
            assertEquals(9_600_000L, controller.streamTelemetry.value.mediaBitrateBps)

            // 3. Picture freeze in foreground: 0 frames rendered over next 5s -> mediaBitrateBps drops to 0L & renderedFps to 0f!
            controller.recordSimulatedNetworkBytesForTest(500_000L) // socket still trickling 100 KB/s
            advanceTimeBy(5_000L)
            runCurrent()
            val frozenSample = controller.streamTelemetry.value
            assertTrue(frozenSample.hasSample)
            assertEquals(100_000L, frozenSample.networkBytesPerSec)
            assertEquals(0L, frozenSample.mediaBitrateBps)
            assertEquals(0f, frozenSample.renderedFps, 0.001f)

            // 4. HLS bitrate comes from the media segment duration.
            controller.playStream(sampleStream(url = "https://d1.bilivideo.com/live/6.m3u8", format = StreamFormat.HLS))
            assertEquals("playStream must reset streamTelemetry immediately", PlayerStreamTelemetry(), controller.streamTelemetry.value)
            player.emitVideoSize(1920, 1080)
            player.emitVideoInputFormat(60f)
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            runCurrent()

            // Complete a 2,000ms HLS media segment of 2,500,000 bytes (= 10,000,000 bps = 10 Mbps) during 1.5s warmup
            controller.recordSimulatedNetworkBytesForTest(2_550_000L)
            emitHlsMediaLoadCompleted(controller.hlsLoadListener()!!, bytesLoaded = 2_500_000L, mediaStartTimeMs = 0L, mediaEndTimeMs = 2_000L)
            var hlsPtsUs = 0L
            repeat(91) { // 90 intervals * 16,667us = 1,500ms -> ~60fps
                controller.onVideoFrameRendered(presentationTimeUs = hlsPtsUs)
                hlsPtsUs += 16_667L
            }
            advanceTimeBy(1_500L)
            runCurrent()
            val hlsSample = controller.streamTelemetry.value
            assertTrue(hlsSample.hasSample)
            assertEquals(1_700_000L, hlsSample.networkBytesPerSec)
            assertTrue("HLS bitrate should be ~10 Mbps, got ${hlsSample.mediaBitrateBps}", hlsSample.mediaBitrateBps in 9_900_000L..10_500_000L)

            emitHlsMediaLoadCompleted(controller.hlsLoadListener()!!, bytesLoaded = 2_500_000L, mediaStartTimeMs = 2_000L, mediaEndTimeMs = 4_000L)
            repeat(150) {
                controller.onVideoFrameRendered(presentationTimeUs = hlsPtsUs)
                hlsPtsUs += 16_667L
            }
            advanceTimeBy(5_000L)
            runCurrent()
            assertEquals(30f, controller.streamTelemetry.value.renderedFps, 0.01f)
            assertEquals(10_000_000L, controller.streamTelemetry.value.mediaBitrateBps)
            controller.stopPlayback()
            assertEquals(PlayerStreamTelemetry(), controller.streamTelemetry.value)
            assertEquals(0L, controller.streamTotals(testScheduler.currentTime).networkBytes)

            // 5. stop() synchronously resets streamTelemetry to PlayerStreamTelemetry()
            controller.stop()
            assertEquals(PlayerStreamTelemetry(), controller.streamTelemetry.value)
        } finally {
            controller.release()
        }
    }

    @Test
    fun `streamTelemetry does not double-count duration or overwrite segment bitrate on demuxed audio HLS tracks while preserving pure audio streams`() = runTest {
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

        try {
            controller.setAutoRefreshOnStall(false)

            // 1. Demuxed Video + Audio HLS stream (active video 1920x1080):
            //    Video segment: 2,000,000 bytes over 2,000ms (= 8,000,000 bps)
            //    Separate Audio rendition: 32,000 bytes over 2,000ms (= 128,000 bps)
            //    Total media bitrate MUST be ~8.128 Mbps (NOT halved to ~4.064 Mbps, and fallback NOT overwritten by 128 kbps!)
            controller.playStream(
                sampleStream(
                    url = "https://video-weaver.sjc05.hls.ttvnw.net/v1/playlist/demuxed.m3u8",
                    format = StreamFormat.HLS
                )
            )
            val player = createdPlayers.single()
            player.emitVideoSize(1920, 1080)
            player.emitVideoInputFormat(60f)
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            runCurrent()

            controller.recordSimulatedNetworkBytesForTest(2_032_000L)
            emitHlsMediaLoadCompleted(controller.hlsLoadListener()!!,
                bytesLoaded = 2_000_000L,
                mediaStartTimeMs = 0L,
                mediaEndTimeMs = 2_000L,
                trackType = C.TRACK_TYPE_VIDEO
            )
            emitHlsMediaLoadCompleted(controller.hlsLoadListener()!!,
                bytesLoaded = 32_000L,
                mediaStartTimeMs = 0L,
                mediaEndTimeMs = 2_000L,
                trackType = C.TRACK_TYPE_AUDIO
            )

            var ptsUs = 0L
            repeat(91) {
                controller.onVideoFrameRendered(presentationTimeUs = ptsUs)
                ptsUs += 16_667L
            }
            advanceTimeBy(1_500L)
            runCurrent()

            val demuxedVideoSample = controller.streamTelemetry.value
            assertTrue(demuxedVideoSample.hasSample)
            assertTrue(
                "Demuxed Video+Audio HLS bitrate must remain ~8.128 Mbps (never halved), got ${demuxedVideoSample.mediaBitrateBps}",
                demuxedVideoSample.mediaBitrateBps in 7_900_000L..8_550_000L
            )

            // Next 5s window with 0 new network bytes / segments completed while buffered frames still render:
            // fallback lastHlsSegmentBitrateBps must retain 8,000,000 bps (video), NOT 128,000 bps (audio)!
            repeat(300) {
                controller.onVideoFrameRendered(presentationTimeUs = ptsUs)
                ptsUs += 16_667L
            }
            advanceTimeBy(5_000L)
            runCurrent()
            val fallbackSample = controller.streamTelemetry.value
            assertEquals(8_000_000L, fallbackSample.mediaBitrateBps)

            // Playlist bytes reflect an HTTP burst but cannot replace the last media bitrate.
            controller.recordSimulatedNetworkBytesForTest(15_000L)
            repeat(300) {
                controller.onVideoFrameRendered(presentationTimeUs = ptsUs)
                ptsUs += 16_667L
            }
            advanceTimeBy(5_000L)
            runCurrent()
            val playlistSample = controller.streamTelemetry.value
            assertEquals(8_000_000L, playlistSample.mediaBitrateBps)
            assertEquals(3_000L, playlistSample.networkBytesPerSec)

            // Listen mode keeps the previous video size. The audio now provides the only timeline.
            controller.setVideoTrackDisabled(true)
            emitHlsMediaLoadCompleted(controller.hlsLoadListener()!!,
                bytesLoaded = 32_000L, mediaStartTimeMs = 2_000L, mediaEndTimeMs = 4_000L,
                trackType = C.TRACK_TYPE_AUDIO
            )
            advanceTimeBy(5_000L)
            runCurrent()
            assertEquals(128_000L, controller.streamTelemetry.value.mediaBitrateBps)
            assertEquals(0f, controller.streamTelemetry.value.renderedFps, 0.001f)

            // 2. Pure audio HLS stream (videoSize == 0x0): C.TRACK_TYPE_AUDIO must still accumulate duration & bitrate
            controller.stop()
            controller.playStream(
                sampleStream(
                    url = "https://video-weaver.sjc05.hls.ttvnw.net/v1/playlist/audio_only.m3u8",
                    format = StreamFormat.HLS
                )
            )
            val audioPlayer = createdPlayers.last()
            audioPlayer.emitPlaybackState(Player.STATE_READY)
            audioPlayer.emitIsPlaying(true)
            runCurrent()

            controller.recordSimulatedNetworkBytesForTest(32_000L)
            emitHlsMediaLoadCompleted(controller.hlsLoadListener()!!,
                bytesLoaded = 32_000L,
                mediaStartTimeMs = 0L,
                mediaEndTimeMs = 2_000L,
                trackType = C.TRACK_TYPE_AUDIO
            )
            advanceTimeBy(1_500L)
            runCurrent()

            val pureAudioSample = controller.streamTelemetry.value
            assertTrue(pureAudioSample.hasSample)
            assertEquals(128_000L, pureAudioSample.mediaBitrateBps)
        } finally {
            controller.release()
        }
    }

    private class ControllableTextureView(
        var available: Boolean = true
    ) : TextureView(ContextWrapper(null)) {
        override fun isAvailable(): Boolean = available
    }

    @Test
    fun `switching a native audio variant preserves pause until explicit play or room change`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
        val controller = StreamPlayerController(
            context = ContextWrapper(null),
            callFactory = dummyCallFactory,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            exoPlayerFactory = { player.proxy },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() },
            clockMs = { testScheduler.currentTime }
        )
        val video = sampleStream(url = "https://example.org/video.m3u8", format = StreamFormat.HLS)
        val audio = video.copy(
            currentQuality = StreamQuality("audio_only", "仅音频"),
            url = "https://example.org/audio.m3u8"
        )
        try {
            controller.playStream(video)
            controller.playStream(audio)
            assertTrue(player.playWhenReady)
            controller.pause()
            controller.playStream(video)
            player.emitPlaybackState(Player.STATE_READY)
            assertFalse(player.playWhenReady)
            assertFalse(controller.wantsActivePlayback.value)
            controller.togglePlayPause()
            assertTrue(player.playWhenReady)

            controller.pause()
            controller.playStream(audio)
            assertFalse(player.playWhenReady)
            controller.playStream(sampleStream("another"))
            assertTrue(player.playWhenReady)
        } finally {
            controller.release()
        }
    }

    @Test
    fun backgroundPlaybackTemporarilyDisablesOnlyTheVideoAndRestoresItsView() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
        val controller = StreamPlayerController(
            context = ContextWrapper(null), callFactory = dummyCallFactory,
            mainDispatcher = dispatcher, ioDispatcher = dispatcher, exoPlayerFactory = { player.proxy },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() }, clockMs = { testScheduler.currentTime }
        )
        val grace = StreamPlayerController.BACKGROUND_VIDEO_GRACE_MS
        try {
            controller.playStream(sampleStream())
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            controller.onSelectedTracksChanged(audio = true, video = true, hasVideoTrack = true)
            controller.onVideoFrameRendered()
            controller.setHostForegroundState(false)
            advanceTimeBy(grace - 1)
            controller.setHostForegroundState(true) // PiP becomes visible.
            advanceTimeBy(grace)
            assertNull(player.parameters)
            controller.setHostForegroundState(false)
            advanceTimeBy(grace)
            runCurrent()
            assertEquals(setOf(C.TRACK_TYPE_VIDEO), player.parameters!!.disabledTrackTypes)
            assertFalse(controller.videoTrackDisabled.value)
            assertTrue(controller.videoDisabled)
            assertTrue(player.playWhenReady)
            controller.onSelectedTracksChanged(audio = true, video = false, hasVideoTrack = true)
            controller.onVideoFrameRendered()
            assertFalse(controller.isFirstFrameRendered.value)
            val view = RecordingTextureView()
            controller.bindTextureView(view)
            assertNull(player.boundTextureView)
            controller.onHostForegrounded()
            assertTrue(player.parameters!!.disabledTrackTypes.isEmpty())
            assertFalse(controller.videoDisabled)
            assertSame(view, player.boundTextureView)
            assertEquals(1, player.setMediaSourceCount)
            assertEquals(1, player.prepareCount)
            controller.onVideoFrameRendered()
            assertTrue(controller.isFirstFrameRendered.value)
            assertEquals(0, controller.stallRecoveryCount.value)
        } finally {
            controller.release()
        }
    }

    @Test
    fun quickAppSwitchKeepsVideoButScreenOffShortensTheSameDeadline() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
        val controller = StreamPlayerController(
            ContextWrapper(null), dummyCallFactory, dispatcher, dispatcher,
            exoPlayerFactory = { player.proxy }, mediaSourceBuilder = { _, _ -> fakeMediaSource() },
            clockMs = { testScheduler.currentTime }
        )
        try {
            controller.playStream(sampleStream())
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            controller.onSelectedTracksChanged(true, true, true)
            controller.onVideoFrameRendered()
            controller.setHostForegroundState(false)
            advanceTimeBy(6_530)
            controller.onHostForegrounded()
            assertNull(player.parameters)
            assertTrue(controller.isFirstFrameRendered.value)
            assertEquals(1, player.prepareCount)

            controller.setHostForegroundState(false)
            advanceTimeBy(4_000)
            controller.onScreenInteractiveChanged(false)
            advanceTimeBy(999)
            assertFalse(controller.videoDisabled)
            controller.onScreenInteractiveChanged(false)
            advanceTimeBy(1)
            runCurrent()
            assertTrue(controller.videoDisabled)
            assertTrue(player.playWhenReady)
            controller.onScreenInteractiveChanged(true)
            assertTrue(controller.videoDisabled) // Screen is on but playback is still hidden.
            controller.onHostForegrounded()
            assertFalse(controller.videoDisabled)
            assertEquals(1, player.setMediaSourceCount)
        } finally {
            controller.release()
        }
    }

    @Test
    fun wakeBeforeLockDeadlineAndRepeatedTrackEventsDoNotRestartBrightGrace() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
        val controller = StreamPlayerController(
            ContextWrapper(null), dummyCallFactory, dispatcher, dispatcher,
            exoPlayerFactory = { player.proxy }, mediaSourceBuilder = { _, _ -> fakeMediaSource() },
            clockMs = { testScheduler.currentTime }
        )
        try {
            controller.playStream(sampleStream())
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            controller.onSelectedTracksChanged(true, true, true)
            controller.onScreenInteractiveChanged(false)
            controller.setHostForegroundState(false)
            advanceTimeBy(4_500)
            controller.onScreenInteractiveChanged(true)
            advanceTimeBy(3_000)
            controller.onSelectedTracksChanged(true, true, true)
            advanceTimeBy(4_499)
            assertFalse(controller.videoDisabled)
            advanceTimeBy(1)
            runCurrent()
            assertTrue(controller.videoDisabled)
            controller.onHostForegrounded()
            controller.onScreenInteractiveChanged(false)
            controller.setHostForegroundState(false)
            advanceTimeBy(4_999)
            assertFalse(controller.videoDisabled)
            advanceTimeBy(1)
            runCurrent()
            assertTrue(controller.videoDisabled)
        } finally {
            controller.release()
        }
    }

    @Test
    fun restoredVideoGetsOneGraceWindowForItsFirstFrameWhileAudioKeepsPlaying() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        for (outcome in listOf("no-frame", "late-frame", "pause", "hidden", "no-video")) {
            val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
            val controller = StreamPlayerController(
                ContextWrapper(null), dummyCallFactory, dispatcher, dispatcher,
                exoPlayerFactory = { player.proxy }, mediaSourceBuilder = { _, _ -> fakeMediaSource() },
                clockMs = { testScheduler.currentTime }
            )
            try {
                controller.playStream(sampleStream())
                player.emitPlaybackState(Player.STATE_READY)
                player.emitIsPlaying(true)
                player.emitVideoSize(1920, 1080)
                controller.onSelectedTracksChanged(true, true, true)
                controller.onVideoFrameRendered(1000L)
                controller.setHostForegroundState(false)
                advanceTimeBy(StreamPlayerController.BACKGROUND_VIDEO_GRACE_MS + 1)
                controller.onSelectedTracksChanged(true, false, true)
                controller.onHostForegrounded()
                assertFalse(controller.videoDisabled)
                if (outcome != "no-video") controller.onSelectedTracksChanged(true, true, true)
                advanceTimeBy(StreamPlayerController.RESTORED_FRAME_TIMEOUT_MS - 1)
                assertEquals(0, controller.stallRecoveryCount.value)
                when (outcome) {
                    "late-frame" -> controller.onVideoFrameRendered(2000L)
                    "pause" -> controller.pause()
                    "hidden" -> controller.setHostForegroundState(false)
                }
                advanceTimeBy(100)
                assertEquals(outcome, if (outcome == "no-frame") 1 else 0, controller.stallRecoveryCount.value)
            } finally {
                controller.release()
            }
        }
    }

    @Test
    fun backgroundGraceRespectsMissingAudioRecordingAndExplicitListeningOrStop() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
        val controller = StreamPlayerController(
            context = ContextWrapper(null), callFactory = dummyCallFactory,
            mainDispatcher = dispatcher, ioDispatcher = dispatcher, exoPlayerFactory = { player.proxy },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() }, clockMs = { testScheduler.currentTime }
        )
        val wait = StreamPlayerController.BACKGROUND_VIDEO_GRACE_MS + 1
        try {
            controller.playStream(sampleStream())
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            controller.onSelectedTracksChanged(audio = false, video = true, hasVideoTrack = true)
            controller.setHostForegroundState(false)
            advanceTimeBy(wait)
            assertNull(player.parameters)
            controller.onSelectedTracksChanged(audio = true, video = true, hasVideoTrack = true)
            advanceTimeBy(500)
            controller.onRecordingChanged(true)
            advanceTimeBy(wait)
            assertNull(player.parameters)
            controller.onRecordingChanged(false)
            advanceTimeBy(wait)
            assertTrue(C.TRACK_TYPE_VIDEO in player.parameters!!.disabledTrackTypes)
            controller.onSelectedTracksChanged(audio = false, video = false, hasVideoTrack = true)
            assertTrue(player.parameters!!.disabledTrackTypes.isEmpty())
            controller.onSelectedTracksChanged(audio = true, video = true, hasVideoTrack = true)
            advanceTimeBy(wait)
            controller.setVideoTrackDisabled(true)
            controller.onHostForegrounded()
            assertTrue(controller.videoTrackDisabled.value)
            assertTrue(C.TRACK_TYPE_VIDEO in player.parameters!!.disabledTrackTypes)
            controller.setVideoTrackDisabled(false)
            controller.setHostForegroundState(false)
            controller.pause()
            advanceTimeBy(wait)
            controller.onHostForegrounded()
            assertFalse(controller.wantsActivePlayback.value)
            assertTrue(player.parameters!!.disabledTrackTypes.isEmpty())
        } finally {
            controller.release()
        }
    }

    @Test
    fun hiddenVideoSelectionCannotLeakIntoANewRoom() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
        val controller = StreamPlayerController(
            context = ContextWrapper(null), callFactory = dummyCallFactory,
            mainDispatcher = dispatcher, ioDispatcher = dispatcher, exoPlayerFactory = { player.proxy },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() }, clockMs = { testScheduler.currentTime }
        )
        try {
            controller.playStream(sampleStream())
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            controller.setHostForegroundState(false)
            controller.onSelectedTracksChanged(audio = true, video = true, hasVideoTrack = true)
            advanceTimeBy(StreamPlayerController.BACKGROUND_VIDEO_GRACE_MS + 1)
            assertTrue(C.TRACK_TYPE_VIDEO in player.parameters!!.disabledTrackTypes)
            controller.playStream(sampleStream("new-room"))
            assertTrue(player.parameters!!.disabledTrackTypes.isEmpty())
            controller.onHostForegrounded()
            assertFalse(controller.videoTrackDisabled.value)
        } finally {
            controller.release()
        }
    }

    @Test
    fun `listen mode stops only video and keeps buffering recovery across refresh and decoder rebuild`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val players = mutableListOf<FakeExoPlayerHandle>()
        val controller = StreamPlayerController(
            context = ContextWrapper(null),
            callFactory = dummyCallFactory,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            exoPlayerFactory = { mode -> FakeExoPlayerHandle(mode).also { players.add(it) }.proxy },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() },
            clockMs = { testScheduler.currentTime }
        )
        val stream = sampleStream()
        try {
            controller.playStream(stream, onRenewStream = { stream })
            val player = players.single()
            player.emitPlaybackState(Player.STATE_READY)
            player.emitVideoSize(1920, 1080)
            player.emitIsPlaying(true)
            controller.onVideoFrameRendered()
            runCurrent()
            controller.setVideoTrackDisabled(true)
            assertTrue(controller.videoTrackDisabled.value)
            assertEquals(setOf(C.TRACK_TYPE_VIDEO), player.parameters!!.disabledTrackTypes)
            assertEquals(1, player.setMediaSourceCount)
            assertTrue(player.playWhenReady)
            controller.onVideoFrameRendered()
            controller.recordSimulatedNetworkBytesForTest(48_000L)
            advanceTimeBy(1_500L)
            runCurrent()
            assertEquals(256_000L, controller.streamTelemetry.value.mediaBitrateBps)
            advanceTimeBy(10_500L)
            assertFalse(controller.isFirstFrameRendered.value)
            assertEquals(0, controller.stallRecoveryCount.value)
            player.emitPlaybackState(Player.STATE_BUFFERING)
            advanceTimeBy(2_000L)
            runCurrent()
            assertEquals(1, controller.stallRecoveryCount.value)
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            assertNull(controller.stallRecoveryNotice.value)
            val deferredView = RecordingTextureView()
            controller.bindTextureView(deferredView)
            assertNull(player.boundTextureView)
            controller.setDecodeMode(DecodeMode.SOFTWARE_ONLY)
            val rebuilt = players.last()
            assertEquals(setOf(C.TRACK_TYPE_VIDEO), rebuilt.parameters!!.disabledTrackTypes)
            assertNull(rebuilt.boundTextureView)
            controller.setVideoTrackDisabled(false)
            controller.bindTextureView(deferredView)
            assertSame(deferredView, rebuilt.boundTextureView)
            assertEquals(1, rebuilt.setTextureViewCount)
            assertTrue(rebuilt.parameters!!.disabledTrackTypes.isEmpty())
            controller.onVideoFrameRendered()
            assertTrue(controller.isFirstFrameRendered.value)
            controller.setVideoTrackDisabled(true)
            controller.playStream(sampleStream("2"))
            assertFalse(controller.videoTrackDisabled.value)
            assertTrue(rebuilt.parameters!!.disabledTrackTypes.isEmpty())
            controller.setVideoTrackDisabled(true)
            controller.stop()
            assertFalse(controller.videoTrackDisabled.value)
        } finally {
            controller.release()
        }
    }

    @Test
    fun stoppedMixedStreamCanLeaveListenModeWithoutRestartingPlayback() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val players = mutableListOf<FakeExoPlayerHandle>()
        val controller = StreamPlayerController(
            ContextWrapper(null), dummyCallFactory, dispatcher, dispatcher,
            exoPlayerFactory = { mode -> FakeExoPlayerHandle(mode).also { players.add(it) }.proxy },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() },
            clockMs = { testScheduler.currentTime }
        )
        try {
            controller.playStream(sampleStream())
            controller.setVideoTrackDisabled(true)
            controller.stopPlayback()
            assertTrue(controller.videoTrackDisabled.value)
            assertEquals(1, players.single().releaseCount)

            controller.setVideoTrackDisabled(false)
            assertFalse(controller.videoTrackDisabled.value)
            assertFalse(controller.wantsActivePlayback.value)
            assertNull(controller.exoPlayer.value)
            assertEquals(1, players.size)

            controller.play()
            assertEquals(2, players.size)
            assertTrue(players.last().playWhenReady)
            assertFalse(C.TRACK_TYPE_VIDEO in players.last().proxy.trackSelectionParameters.disabledTrackTypes)
            controller.onVideoFrameRendered()
            assertTrue(controller.isFirstFrameRendered.value)
        } finally {
            controller.release()
        }
    }

    @Test
    fun backgroundSleepDeadlinePreventsNetworkOrFocusAutoResumeBeforeUnlock() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        for (network in listOf(true, false)) {
            val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
            var suspended = 0L
            var expired = 0
            var renewals = 0
            val controller = StreamPlayerController(
                ContextWrapper(null), dummyCallFactory, dispatcher, dispatcher,
                exoPlayerFactory = { player.proxy }, mediaSourceBuilder = { _, _ -> fakeMediaSource() },
                clockMs = { testScheduler.currentTime + suspended }
            )
            controller.onSleepTimerExpired = { expired++ }
            try {
                val stream = sampleStream(url = "https://example.com/live/bg.m3u8", format = StreamFormat.HLS)
                controller.playStream(stream, onRenewStreamResult = {
                    renewals++
                    StreamRenewResult.TransientError(message = "offline", isNetworkError = true)
                })
                player.emitPlaybackState(Player.STATE_READY)
                player.emitIsPlaying(true)
                controller.setHostForegroundState(false)
                if (network) {
                    player.emitIsPlaying(false)
                    player.emitPlaybackState(Player.STATE_ENDED)
                    advanceUntilIdle()
                    assertTrue(controller.isAwaitingNetworkRestore.value)
                } else {
                    player.emitPlaybackSuppressionReason(Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS)
                }
                val attempts = renewals
                controller.setSleepTimer(1)
                runCurrent()
                suspended = 65_000L
                if (network) controller.onNetworkRestored()
                else player.emitPlaybackSuppressionReason(Player.PLAYBACK_SUPPRESSION_REASON_NONE)
                runCurrent()
                assertEquals(1, expired)
                assertFalse(player.playWhenReady)
                assertFalse(controller.wantsActivePlayback.value)
                assertFalse(controller.isAwaitingNetworkRestore.value)
                controller.onHostForegrounded()
                advanceTimeBy(65_000)
                assertEquals(1, expired)
                assertEquals(attempts, renewals)
                assertEquals(1, player.prepareCount)
            } finally {
                controller.release()
            }
        }
    }

    @Test
    fun sleepDeadlineDuringPendingRenewalBlocksPreparationUntilManualPlay() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
        var suspended = 0L
        val controller = StreamPlayerController(
            ContextWrapper(null), dummyCallFactory, dispatcher, dispatcher,
            exoPlayerFactory = { player.proxy }, mediaSourceBuilder = { _, _ -> fakeMediaSource() },
            clockMs = { testScheduler.currentTime + suspended }
        )
        val renewed = CompletableDeferred<PlayableStream>()
        var attempts = 0
        try {
            controller.playStream(sampleStream(), onRenewStream = { attempts++; renewed.await() })
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            controller.setHostForegroundState(false)
            controller.setSleepTimer(1)
            controller.pause()
            advanceTimeBy(5_000)
            controller.play()
            runCurrent()
            assertEquals(1, attempts)
            suspended = 60_000L
            renewed.complete(sampleStream())
            runCurrent()
            assertEquals(1, player.prepareCount)
            assertFalse(controller.wantsActivePlayback.value)
            assertFalse(player.playWhenReady)
            assertNull(controller.sleepTimer.value)
            controller.setPlaybackFromMediaControl(true)
            runCurrent()
            assertTrue(player.playWhenReady)
            assertEquals(2, player.prepareCount)
        } finally {
            controller.release()
        }
    }

    @Test
    fun explicitMediaPlayAfterSleepingPastAnOldDeadlineStartsANewPlaybackIntent() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        for (remote in listOf(false, true)) {
            val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
            var suspended = 0L
            val controller = StreamPlayerController(
                ContextWrapper(null), dummyCallFactory, dispatcher, dispatcher,
                exoPlayerFactory = { player.proxy }, mediaSourceBuilder = { _, _ -> fakeMediaSource() },
                clockMs = { testScheduler.currentTime + suspended }
            )
            val intents = mutableListOf<Boolean>()
            controller.onMediaPlaybackRequest = { intents += it }
            controller.onSleepTimerExpired = { error("An expired timer must not override a new request") }
            try {
                controller.playStream(sampleStream())
                player.emitPlaybackState(Player.STATE_READY)
                player.emitIsPlaying(true)
                controller.setHostForegroundState(false)
                controller.setSleepTimer(1)
                controller.setPlaybackFromMediaControl(false)
                runCurrent()
                suspended = 70_000L
                if (remote) player.emitPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE)
                else controller.setPlaybackFromMediaControl(true)
                runCurrent()
                assertNull(controller.sleepTimer.value)
                assertEquals(listOf(false, true), intents)
                player.emitPlaybackState(Player.STATE_READY)
                player.emitIsPlaying(true)
                advanceTimeBy(61_000L)
                assertTrue(controller.wantsActivePlayback.value)
                assertTrue(player.playWhenReady)
            } finally {
                controller.release()
            }
        }
    }

    @Test
    fun wakeWithoutForegroundOnlySchedulesTheRemainingSleepTime() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
        var suspended = 0L
        val controller = StreamPlayerController(
            ContextWrapper(null), dummyCallFactory, dispatcher, dispatcher,
            exoPlayerFactory = { player.proxy }, mediaSourceBuilder = { _, _ -> fakeMediaSource() },
            clockMs = { testScheduler.currentTime + suspended }
        )
        try {
            controller.playStream(sampleStream())
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            controller.setHostForegroundState(false)
            controller.setSleepTimer(1)
            runCurrent()
            suspended = 58_000L
            controller.onNetworkRestored()
            advanceTimeBy(1_999)
            assertTrue(player.playWhenReady)
            advanceTimeBy(1)
            runCurrent()
            assertFalse(player.playWhenReady)
            assertNull(controller.sleepTimer.value)
        } finally {
            controller.release()
        }
    }

    @Test
    fun sleepTimerUsesElapsedTimeAfterDeepSleepWithoutResumingOrFiringTwice() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
        var suspendedMs = 0L
        val controller = StreamPlayerController(
            ContextWrapper(null), dummyCallFactory, dispatcher, dispatcher,
            exoPlayerFactory = { player.proxy },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() },
            clockMs = { testScheduler.currentTime + suspendedMs }
        )
        var expired = 0
        controller.onSleepTimerExpired = { expired++ }
        try {
            controller.playStream(sampleStream())
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            repeat(2) { controller.setSleepTimer(30) }
            controller.setHostForegroundState(false)
            runCurrent()
            suspendedMs = 29 * 60_000L + 59_999L
            controller.onHostForegrounded()
            assertEquals(1L, controller.sleepTimer.value!!.remainingSeconds(suspendedMs))
            assertTrue(controller.wantsActivePlayback.value)
            controller.setHostForegroundState(false)
            suspendedMs += 2
            controller.onHostForegrounded()
            assertNull(controller.sleepTimer.value)
            assertFalse(controller.wantsActivePlayback.value)
            assertEquals(1, expired)
            advanceTimeBy(31 * 60_000L)
            assertEquals(1, expired)
        } finally {
            controller.release()
        }
    }

    @Test
    fun sleepTimerNotifiesOnlyOnExpiryEvenWhenAlreadyPausedInBackground() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
        val controller = StreamPlayerController(
            ContextWrapper(null), dummyCallFactory, dispatcher, dispatcher,
            exoPlayerFactory = { player.proxy },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() },
            clockMs = { testScheduler.currentTime }
        )
        var expirations = 0
        controller.onSleepTimerExpired = {
            assertNull(controller.sleepTimer.value)
            assertFalse(controller.wantsActivePlayback.value)
            expirations++
        }
        try {
            controller.playStream(sampleStream())
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            controller.setSleepTimer(1)
            val timer = checkNotNull(controller.sleepTimer.value)
            assertEquals(1, timer.minutes)
            assertEquals(60L, timer.remainingSeconds(testScheduler.currentTime))
            controller.setHostForegroundState(false)
            controller.pause()
            advanceTimeBy(30_000L)
            assertSame(timer, controller.sleepTimer.value)
            assertEquals(30L, timer.remainingSeconds(testScheduler.currentTime))
            controller.setSleepTimer(1)
            advanceTimeBy(59_999L)
            assertEquals(0, expirations)
            advanceTimeBy(1L)
            runCurrent()
            assertEquals(1, expirations)

            controller.setSleepTimer(1)
            controller.cancelSleepTimer()
            advanceTimeBy(61_000L)
            assertEquals(1, expirations)
            controller.onHostForegrounded()
            assertFalse(controller.wantsActivePlayback.value)

            controller.play()
            assertTrue(controller.wantsActivePlayback.value)
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            controller.setSleepTimer(1)
            advanceTimeBy(60_000L)
            runCurrent()
            assertEquals(2, expirations)
            assertFalse(player.playWhenReady)
        } finally {
            controller.release()
        }
    }

    @Test
    fun kickStartupKeepsShortReloadsLowAndHandlesAgeAndClockSkew() {
        assertEquals(4_500L, KickLiveOffsetSource.startupTargetMs(4_500, 2_000, 3_500))
        assertEquals(4_500L, KickLiveOffsetSource.startupTargetMs(4_500, C.TIME_UNSET, 5_000))
        assertEquals(9_052L, KickLiveOffsetSource.startupTargetMs(4_500, 6_000, 2_052))
        assertEquals(7_000L, KickLiveOffsetSource.startupTargetMs(4_500, 6_000, -8_800))
        assertEquals(7_000L, KickLiveOffsetSource.startupTargetMs(4_500, 6_000, 180_000))
        assertEquals(9_052L, KickLiveOffsetSource.startupTargetMs(9_052, 6_000, 200))
        assertEquals(10_000L, KickLiveOffsetSource.startupTargetMs(4_500, 8_000, 2_500))
    }

    @Test
    fun kickStartupCannotAskForMediaOutsideThePlaylistWindow() {
        assertEquals(3_000L, KickLiveOffsetSource.initialOffset(4_500, 6_000, 0, 3_000_000))
        assertEquals(6_000L, KickLiveOffsetSource.initialOffset(4_500, 6_000, 1_000, 5_000_000))
        assertEquals(5_000L, KickLiveOffsetSource.initialOffset(4_500, 6_000, 100_000, 5_000_000))
        assertEquals(9_052L, KickLiveOffsetSource.initialOffset(4_500, 6_000, 2_052, 60_000_000))
    }

    @Test
    fun delayedLoadsCannotPolluteTheNextSourceOrItsWatchdog() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
        val controller = StreamPlayerController(
            ContextWrapper(null), dummyCallFactory, dispatcher, dispatcher,
            exoPlayerFactory = { player.proxy },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() },
            clockMs = { testScheduler.currentTime }
        )
        try {
            val hls = sampleStream(url = "https://cdn.example/a.m3u8", format = StreamFormat.HLS)
            controller.playStream(hls)
            val old = controller.hlsLoadListener()!!
            controller.playStream(sampleStream())
            assertNull(controller.hlsLoadListener())
            controller.playStream(hls)
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            player.emitIsPlaying(false)
            player.emitPlaybackState(Player.STATE_BUFFERING)
            advanceTimeBy(1_990L)
            emitHlsMediaLoadCompleted(old, 500_000_000, 0L, 274_516L)
            emitHlsMediaLoadCompleted(old, 4_000L, 0, 0, dataType = C.DATA_TYPE_MANIFEST)
            assertEquals(0L, controller.streamTotals(testScheduler.currentTime).mediaBytes)
            advanceTimeBy(11)
            assertEquals(1, controller.stallRecoveryCount.value)
            emitHlsMediaLoadCompleted(controller.hlsLoadListener()!!, 100_000, 0, 2_000)
            assertEquals(100_000L, controller.streamTotals(testScheduler.currentTime).mediaBytes)
        } finally {
            controller.release()
        }
    }

    @Test
    fun hlsRecoveryRespectsReloadIntervalWithoutRaisingLatencyOnShortPlaylists() {
        val baseline = StreamPlayerController.HLS_LIVE_TARGET_OFFSET_MS
        fun target(refresh: Long, age: Long, current: Long = baseline) =
            StreamPlayerController.hlsRecoveryOffsetMs(current, refresh, age)
        assertEquals(baseline, target(2_000, 500))
        assertEquals(baseline, target(C.TIME_UNSET, 3_000))
        // 2 s Kick chunks, 6 s playlist refresh, 2.5 s of program timestamp lag.
        assertEquals(9_500L, target(6_000, 2_500))
        assertEquals(9_500L, target(6_000, 200, current = 9_500))
        assertEquals(7_000L, target(6_000, -1_000))
        assertEquals(7_000L, target(6_000, 60_000))
        assertEquals(10_000L, target(6_000, 3_500))
        assertEquals(10_000L, target(Long.MAX_VALUE, 0))
    }

    @Test
    fun `recent playlist grants just one short grace and stall count belongs to the room`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
        val controller = StreamPlayerController(
            context = ContextWrapper(null),
            callFactory = dummyCallFactory,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            exoPlayerFactory = { player.proxy },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() },
            clockMs = { testScheduler.currentTime }
        )
        val stream = sampleStream(url = "https://video.example/x.m3u8", format = StreamFormat.HLS)
        fun rebuffer() {
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            player.emitPlaybackState(Player.STATE_BUFFERING)
        }
        fun playlist() = emitHlsMediaLoadCompleted(controller.hlsLoadListener()!!,
            2_000, C.TIME_UNSET, C.TIME_UNSET, dataType = C.DATA_TYPE_MANIFEST
        )
        try {
            controller.playStream(stream, onRenewStream = { stream })
            rebuffer()
            advanceTimeBy(1_973L)
            playlist()
            advanceTimeBy(500L)
            assertEquals(0, controller.stallRecoveryCount.value)
            playlist()
            advanceTimeBy(527L)
            runCurrent()
            assertEquals(1, controller.stallRecoveryCount.value)
            controller.playStream(stream, onRenewStream = { stream })
            assertEquals(1, controller.stallRecoveryCount.value)
            controller.playStream(stream.copy(roomId = "2", realRoomId = "2"), onRenewStream = { null })
            assertEquals(0, controller.stallRecoveryCount.value)
            rebuffer()
            advanceTimeBy(2_000L)
            runCurrent()
            assertEquals(1, controller.stallRecoveryCount.value)
            controller.stop()
            assertEquals(0, controller.stallRecoveryCount.value)
        } finally {
            controller.release()
        }
    }

    @Test
    fun recurringSlowFlvRotatesAfterTwoSecondsAndNewSourceGetsItsOwnGrace() =
        checkRecurringRebuffer(expectedDeadline = 2_000)

    @Test
    fun recoveringDuringRenewalStillCountsAsASlowFlvRecovery() {
        checkRecurringRebuffer(expectedDeadline = 2_000, firstStallMs = 4_655, playMs = 1_510)
        checkRecurringRebuffer(expectedDeadline = 4_500, firstStallMs = 4_655, sameLine = true)
        checkRecurringRebuffer(expectedDeadline = 4_500, firstStallMs = 4_655, recording = true)
    }

    @Test
    fun fourSecondsOfPlaybackRestoresTheFullTransferGrace() =
        checkRecurringRebuffer(expectedDeadline = 4_500, playMs = 4_000)

    @Test
    fun shortRebufferDoesNotExhaustTheNextTransferGrace() =
        checkRecurringRebuffer(expectedDeadline = 4_500, firstStallMs = 1_950)

    @Test
    fun singleSourceAndHlsKeepTheFullTransferGrace() {
        checkRecurringRebuffer(expectedDeadline = 4_500, alternate = false)
        checkRecurringRebuffer(expectedDeadline = 4_500, format = StreamFormat.HLS)
    }

    @Test
    fun backupAddressOnTheSameLineDoesNotShortenTheGrace() {
        checkRecurringRebuffer(expectedDeadline = 4_500, sameLine = true)
        checkRecurringRebuffer(expectedDeadline = 4_500, sameLine = true, fallback = StreamFormat.HLS)
    }

    @Test
    fun hlsFallbackOnADifferentLineDoesNotShortenTheFlvGrace() =
        checkRecurringRebuffer(expectedDeadline = 4_500, fallback = StreamFormat.HLS)

    @Test
    fun recurringFlvKeepsRecordingAndInPlaceSpliceDeadlines() {
        checkRecurringRebuffer(expectedDeadline = 4_500, recording = true)
        checkRecurringRebuffer(expectedDeadline = 5_500, splicing = true)
    }

    @Test
    fun thirdVisibleFlvRebufferGetsAnEarlyCheckAfterTwoRecoveredShortStalls() {
        // Reproduce the 20 Mbps feed: the first two interruptions both resolved
        // before the ordinary 2 s watchdog, with about five seconds of play between.
        checkRecurringRebuffer(1_200, firstStallMs = 1_528, playMs = 5_115, secondStallMs = 1_189)
        checkRecurringRebuffer(4_500, firstStallMs = 999, secondStallMs = 1_189)
        checkRecurringRebuffer(4_500, firstStallMs = 1_528, playMs = 9_000, secondStallMs = 1_189)
        checkRecurringRebuffer(4_500, firstStallMs = 1_528, secondStallMs = 1_189, sameLine = true)
        checkRecurringRebuffer(4_500, firstStallMs = 1_528, secondStallMs = 1_189, fallback = StreamFormat.HLS)
        checkRecurringRebuffer(4_500, firstStallMs = 1_528, secondStallMs = 1_189, recording = true)
        checkRecurringRebuffer(4_500, firstStallMs = 1_528, secondStallMs = 1_189, expiresAt = 1, expectBackup = false)
        checkRecurringRebuffer(4_500, firstStallMs = 1_528, secondStallMs = 1_189, otherCodec = true)
        // The list becomes stale between arming the early check and its deadline.
        checkRecurringRebuffer(4_500, firstStallMs = 1_528, playMs = 8_250, secondStallMs = 1_189)
    }

    @Test
    fun recordingBackgroundAndSpliceDuringBurstWaitKeepTheirNormalDeadline() {
        checkRecurringRebuffer(4_500, firstStallMs = 1_528, secondStallMs = 1_189) { it.onRecordingChanged(true) }
        checkRecurringRebuffer(4_500, firstStallMs = 1_528, secondStallMs = 1_189) { it.setHostForegroundState(false) }
        checkRecurringRebuffer(5_500, firstStallMs = 1_528, secondStallMs = 1_189) { it.flvInPlaceRecoveryActive.set(true) }
    }

    @Test
    fun delayedBurstCheckStillUsesTheOriginalTransferDeadline() {
        for (lateMs in listOf(600L, 1_050L)) {
            checkRecurringRebuffer(
                4_500, firstStallMs = 1_528, secondStallMs = 1_189, callbackDelayMs = lateMs
            ) { it.onRecordingChanged(true) }
        }
    }

    @Test
    fun delayedBurstCheckWithoutIncomingDataDoesNotRestartTheOrdinaryWait() {
        checkRecurringRebuffer(
            2_000, firstStallMs = 1_528, secondStallMs = 1_189, callbackDelayMs = 600, finalTransfer = false
        ) { it.onRecordingChanged(true) }
        checkRecurringRebuffer(
            2_250, firstStallMs = 1_528, secondStallMs = 1_189, callbackDelayMs = 1_050, finalTransfer = false
        ) { it.onRecordingChanged(true) }
    }

    @Test
    fun expiredBackupAndFailedReloadOfAnOldListNeverQualifyForEarlyFlvRotation() {
        checkRecurringRebuffer(4_500, firstStallMs = 1_528, secondStallMs = 1_189, backupSuffix = "?expires=1", expectBackup = false)
        checkRecurringRebuffer(4_500, firstStallMs = 1_528, secondStallMs = 1_189, staleReload = true)
    }

    private fun checkRecurringRebuffer(
        expectedDeadline: Long, firstStallMs: Long = 3_157, playMs: Long = 1_684,
        format: StreamFormat = StreamFormat.FLV, alternate: Boolean = true,
        sameLine: Boolean = false, fallback: StreamFormat = format,
        recording: Boolean = false, splicing: Boolean = false,
        secondStallMs: Long? = null, expiresAt: Long? = null,
        otherCodec: Boolean = false, callbackDelayMs: Long = 0L, finalTransfer: Boolean = true,
        backupSuffix: String = "", staleReload: Boolean = false, expectBackup: Boolean = alternate,
        duringFinalStall: ((StreamPlayerController) -> Unit)? = null
    ) = runTest {
        var extraElapsedMs = 0L
        var renewals = 0
        val dispatcher = StandardTestDispatcher(testScheduler)
        val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
        val controller = StreamPlayerController(
            ContextWrapper(null), dummyCallFactory, dispatcher, dispatcher,
            exoPlayerFactory = { player.proxy },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() },
            clockMs = { testScheduler.currentTime + extraElapsedMs }
        )
        val extension = if (format == StreamFormat.HLS) "m3u8" else "flv"
        val initial = sampleStream(url = "https://first.example/live.$extension", format = format, expiresAtEpochSec = expiresAt)
        val second = if (sameLine) initial.currentLine else StreamLine("line2", "线路 2", videoCodec = if (otherCodec) "hevc" else null)
        val backup = if (fallback == StreamFormat.HLS) "https://second.example/live.m3u8" else "https://second.example/live.flv$backupSuffix"
        val stream = if (!alternate) initial else initial.copy(
            lines = if (sameLine) initial.lines else initial.lines + second,
            candidateUrls = listOf(StreamCandidateUrl(
                second, backup, fallback, headers = mapOf("X-Route" to "B"),
                hasExternalDemuxedAudio = fallback == StreamFormat.HLS
            ))
        )
        fun ready() {
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            runCurrent()
        }
        fun rebuffer(transfer: Boolean = true) {
            player.emitIsPlaying(false)
            player.emitPlaybackState(Player.STATE_BUFFERING)
            runCurrent()
            if (transfer) controller.recordSimulatedNetworkBytesForTest(64 * 1024L)
        }
        fun playBetweenStalls() {
            var remaining = playMs
            while (remaining > 0L) {
                val step = minOf(1_000L, remaining)
                advanceTimeBy(step)
                remaining -= step
                if (secondStallMs != null) controller.onVideoFrameRendered()
            }
        }
        val pending = CompletableDeferred<PlayableStream>()
        val priorRefreshes = if (firstStallMs > 4_500L) 1 else 0
        try {
            controller.playStream(stream, onRenewStream = {
                renewals++
                when {
                    staleReload && renewals == 1 -> null
                    priorRefreshes == 1 && controller.stallRecoveryCount.value == 1 -> pending.await()
                    else -> stream
                }
            })
            ready()
            if (staleReload) {
                advanceTimeBy(60_000)
                controller.reload()
                runCurrent()
                assertEquals(1, renewals)
                ready()
            }
            val initialPrepares = if (staleReload) 2 else 1
            if (secondStallMs != null) {
                controller.onVideoFrameRendered()
                runCurrent()
            }
            rebuffer()
            advanceTimeBy(firstStallMs)
            assertEquals(priorRefreshes, controller.stallRecoveryCount.value)
            ready()
            pending.complete(stream)
            runCurrent()
            assertEquals(initialPrepares, player.prepareCount)
            playBetweenStalls()
            if (secondStallMs != null) {
                rebuffer()
                advanceTimeBy(secondStallMs)
                ready()
                playBetweenStalls()
                assertEquals(initialPrepares, player.prepareCount)
            }
            if (recording) {
                val room = LiveRoom(stream.platform, stream.roomId, title = "Test", streamerName = "Test")
                val type = FlvStreamTapListener::class.java
                val tap = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, _, _ -> null }
                assertNotNull(controller.attachFlvTap(room, stream, tap as FlvStreamTapListener))
            }
            controller.flvInPlaceRecoveryActive.set(splicing)
            rebuffer(transfer = finalTransfer)
            val startMs = testScheduler.currentTime
            if (duringFinalStall != null) {
                advanceTimeBy(750)
                duringFinalStall(controller)
                extraElapsedMs = callbackDelayMs
            }
            val elapsed = testScheduler.currentTime - startMs + extraElapsedMs
            advanceTimeBy(expectedDeadline - elapsed - 1)
            runCurrent()
            assertEquals(priorRefreshes, controller.stallRecoveryCount.value)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(priorRefreshes + 1, controller.stallRecoveryCount.value)
            assertEquals(initialPrepares + 1, player.prepareCount)
            if (expectedDeadline == 1_200L) assertEquals(0, renewals)
            assertEquals(if (expectBackup) second else initial.currentLine, controller.activePlaybackLine.value)
            ready()
            if (alternate && fallback == StreamFormat.HLS) {
                val room = LiveRoom(stream.platform, stream.roomId, title = "Test", streamerName = "Test")
                val source = controller.recordingSource(room, stream)
                assertEquals(backup, source.url)
                assertEquals(StreamFormat.HLS, source.format)
                assertEquals(second, source.currentLine)
                assertEquals("B", source.headers["X-Route"])
                assertTrue(source.hasExternalDemuxedAudio)
                assertTrue(controller.isActivelyStreamingForTap(room, source))
            }
            rebuffer()
            advanceTimeBy(3_000)
            assertEquals(priorRefreshes + 1, controller.stallRecoveryCount.value)
        } finally {
            controller.release()
        }
    }

    @Test
    fun `active network bytes extend mid-playback buffering stall to 4500ms while zero bytes trigger at 2000ms`() = runTest {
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

        val initial = sampleStream(url = "https://cdn1.huya.com/live/998_50m.flv?token=1")
        val renewed = sampleStream(url = "https://cdn1.huya.com/live/998_50m.flv?token=2")

        try {
            assertEquals(500, StreamPlayerController.LOAD_CONTROL_BUFFER_FOR_PLAYBACK_MS)
            assertEquals(10 * 1024 * 1024, StreamPlayerController.LOAD_CONTROL_TARGET_BUFFER_BYTES)

            controller.playStream(
                stream = initial,
                onRenewStream = {
                    renewInvocations += 1
                    renewed
                }
            )
            val player = createdPlayers.single()
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            runCurrent()

            // 1. Mid-playback rebuffer where >= 64 KiB actively pours in, recovering to STATE_READY at 3,000 ms:
            //    must NOT trigger stall auto-refresh!
            player.emitPlaybackState(Player.STATE_BUFFERING)
            runCurrent()
            advanceTimeBy(1_000L)
            controller.recordSimulatedNetworkBytesForTest(64 * 1024L)
            advanceTimeBy(2_000L) // t = 3,000 ms into buffering
            runCurrent()
            assertEquals(0, controller.stallRecoveryCount.value)
            assertEquals(0, renewInvocations)

            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            runCurrent()
            advanceTimeBy(5_000L)
            runCurrent()
            assertEquals(0, controller.stallRecoveryCount.value)

            // 2. Mid-playback rebuffer with >= 64 KiB arriving that stays stuck in STATE_BUFFERING past 4,500 ms:
            //    waits past 4,499 ms and triggers at exact 4,500 ms!
            player.emitPlaybackState(Player.STATE_BUFFERING)
            runCurrent()
            advanceTimeBy(500L)
            controller.recordSimulatedNetworkBytesForTest(64 * 1024L)
            advanceTimeBy(3_999L) // total 4,499 ms
            runCurrent()
            assertEquals(0, controller.stallRecoveryCount.value)

            advanceTimeBy(1L) // total 4,500 ms
            runCurrent()
            assertEquals(1, controller.stallRecoveryCount.value)
            assertEquals(1, renewInvocations)

            // 3. Subsequent mid-playback rebuffer with 0 bytes arriving triggers immediately at 2,000 ms!
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            runCurrent()
            player.emitPlaybackState(Player.STATE_BUFFERING)
            runCurrent()

            advanceTimeBy(1_999L)
            runCurrent()
            assertEquals(1, controller.stallRecoveryCount.value)

            advanceTimeBy(1L)
            runCurrent()
            assertEquals(2, controller.stallRecoveryCount.value)
            assertEquals(2, renewInvocations)
        } finally {
            controller.release()
        }
    }

    @Test
    fun `frozen-frame watchdog extends to 3500ms on active network bytes and suspends when bound surface becomes unavailable`() = runTest {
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

        val textureView = ControllableTextureView(available = true)
        controller.bindTextureView(textureView)

        try {
            controller.playStream(
                stream = sampleStream(url = "https://video-edge.hls.ttvnw.net/live/paul.m3u8", format = StreamFormat.HLS),
                onRenewStream = { sampleStream(url = "https://video-edge.hls.ttvnw.net/live/paul_2.m3u8", format = StreamFormat.HLS) }
            )
            val player = createdPlayers.single()
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            player.emitVideoSize(1920, 1080)
            controller.onVideoFrameRendered()
            runCurrent()

            // 1. Surface becomes unavailable during navigation/backgrounding while segments keep downloading ->
            //    frozen-frame watchdog must NOT fire even after 10,000 ms!
            textureView.available = false
            controller.recordSimulatedNetworkBytesForTest(128 * 1024L)
            advanceTimeBy(10_000L)
            runCurrent()
            assertEquals(0, controller.stallRecoveryCount.value)

            // 2. Bind new TextureView while surface is NOT yet created (AndroidView factory order),
            //    then surface attaches and Media3 emits onSurfaceSizeChanged (without re-calling bindTextureView!) ->
            //    watchdog revives automatically, waits 3,500 ms on active network bytes, then triggers!
            controller.bindTextureView(textureView)
            runCurrent()
            textureView.available = true
            player.emitSurfaceSizeChanged(1080, 1920)
            runCurrent()

            controller.recordSimulatedNetworkBytesForTest(64 * 1024L)
            advanceTimeBy(2_500L)
            runCurrent()
            assertEquals(0, controller.stallRecoveryCount.value)

            advanceTimeBy(1_000L) // 3,500 ms total
            runCurrent()
            assertEquals(1, controller.stallRecoveryCount.value)
        } finally {
            controller.release()
        }
    }

    @Test
    fun `audio focus suppression while already paused is ignored and never flips isAudioFocusInterrupted`() = runTest {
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

        try {
            controller.playStream(sampleStream(url = "https://tx.flv.huya.com/src/60066.flv"))
            val player = createdPlayers.single()
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            runCurrent()

            controller.pause()
            runCurrent()
            assertFalse(controller.wantsActivePlayback.value)
            assertFalse(controller.isAudioFocusInterrupted.value)

            // Overnight alarm triggers transient audio focus suppression while already paused
            advanceTimeBy(60_000L)
            player.emitPlaybackSuppressionReason(Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS)
            runCurrent()
            assertFalse("Paused player must ignore transient suppression", controller.isAudioFocusInterrupted.value)
            assertFalse(controller.wantsActivePlayback.value)

            // Alarm ends -> clearing suppression must NOT auto-resume paused player
            advanceTimeBy(10_000L)
            player.emitPlaybackSuppressionReason(Player.PLAYBACK_SUPPRESSION_REASON_NONE)
            runCurrent()
            assertFalse(controller.isAudioFocusInterrupted.value)
            assertFalse(controller.wantsActivePlayback.value)
            assertEquals(1, player.prepareCount)
        } finally {
            controller.release()
        }
    }

    @Test
    fun `suspendPausedPlayer releases ExoPlayer while preserving room session and play resyncs live edge`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val createdPlayers = ArrayList<FakeExoPlayerHandle>()
        val preparedUrls = ArrayList<String>()
        var renewCalls = 0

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

        val txLine = StreamLine(id = "tx", name = "腾讯 TX")
        val alLine = StreamLine(id = "al", name = "阿里 AL")
        val quality = StreamQuality(id = "20000", name = "蓝光20M")
        val initialStream = PlayableStream(
            platform = Platform.HUYA,
            roomId = "60066",
            realRoomId = "60066",
            qualities = listOf(quality),
            lines = listOf(txLine, alLine),
            currentQuality = quality,
            currentLine = txLine,
            url = "https://tx.flv.huya.com/src/60066.flv?sig=old",
            candidateUrls = listOf(
                StreamCandidateUrl(txLine, "https://tx.flv.huya.com/src/60066.flv?sig=old", StreamFormat.FLV),
                StreamCandidateUrl(alLine, "https://al.flv.huya.com/src/60066.flv?sig=old", StreamFormat.FLV)
            ),
            format = StreamFormat.FLV
        )
        val renewedStream = initialStream.copy(
            url = "https://tx.flv.huya.com/src/60066.flv?sig=fresh",
            candidateUrls = listOf(
                StreamCandidateUrl(txLine, "https://tx.flv.huya.com/src/60066.flv?sig=fresh", StreamFormat.FLV),
                StreamCandidateUrl(alLine, "https://al.flv.huya.com/src/60066.flv?sig=fresh", StreamFormat.FLV)
            )
        )

        try {
            controller.playStream(
                stream = initialStream,
                onRenewStream = {
                    renewCalls += 1
                    renewedStream
                },
                roomTitle = "虎牙测试房",
                roomSubtitle = "虎牙 · 蓝光20M"
            )
            val firstPlayer = createdPlayers.single()
            firstPlayer.emitPlaybackState(Player.STATE_READY)
            firstPlayer.emitIsPlaying(true)
            firstPlayer.emitVideoSize(2560, 1440)
            controller.onVideoFrameRendered()
            runCurrent()

            // Active playback must refuse hibernation
            assertFalse(controller.suspendPausedPlayer("while_playing"))
            assertNotNull(controller.player)
            assertEquals(0, firstPlayer.releaseCount)

            // Pause and suspend -> releases ExoPlayer + decoder while retaining room metadata & stream context
            controller.pause()
            runCurrent()
            assertTrue(controller.suspendPausedPlayer("app_backgrounded_paused"))
            assertNull(controller.player)
            assertEquals(1, firstPlayer.releaseCount)
            assertEquals(initialStream, controller.currentStream.value)
            assertEquals("虎牙测试房", controller.roomMetadata.value.title)
            assertEquals(2560 to 1440, controller.videoSize.value)
            assertFalse(controller.isFirstFrameRendered.value)

            // Idempotent second call returns false
            assertFalse(controller.suspendPausedPlayer("already_suspended"))

            // Changing decode mode while suspended updates mode without waking ExoPlayer
            controller.setDecodeMode(DecodeMode.SOFTWARE_ONLY)
            assertEquals(DecodeMode.SOFTWARE_ONLY, controller.decodeMode.value)
            assertNull(controller.player)
            assertEquals(1, createdPlayers.size)

            // Pressing play() rebuilds fresh ExoPlayer, renews live-edge URL, and preserves TX line
            advanceTimeBy(60_000L)
            controller.play()
            runCurrent()
            assertEquals(1, renewCalls)
            assertEquals(2, createdPlayers.size)
            assertEquals(DecodeMode.SOFTWARE_ONLY, createdPlayers.last().createdWithMode)
            assertNotNull(controller.player)
            assertEquals("https://tx.flv.huya.com/src/60066.flv?sig=fresh", preparedUrls.last())
        } finally {
            controller.release()
        }
    }

    @Test
    fun `togglePlayStop releases ExoPlayer immediately on stop and resumes fresh live edge on play`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val createdPlayers = ArrayList<FakeExoPlayerHandle>()
        val preparedUrls = ArrayList<String>()
        var renewCalls = 0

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

        val txLine = StreamLine(id = "tx", name = "腾讯 TX")
        val quality = StreamQuality(id = "20000", name = "蓝光20M")
        val initialStream = PlayableStream(
            platform = Platform.HUYA,
            roomId = "60066",
            realRoomId = "60066",
            qualities = listOf(quality),
            lines = listOf(txLine),
            currentQuality = quality,
            currentLine = txLine,
            url = "https://tx.flv.huya.com/src/60066.flv?sig=first",
            candidateUrls = listOf(
                StreamCandidateUrl(txLine, "https://tx.flv.huya.com/src/60066.flv?sig=first", StreamFormat.FLV)
            ),
            format = StreamFormat.FLV
        )
        val renewedStream = initialStream.copy(
            url = "https://tx.flv.huya.com/src/60066.flv?sig=restarted",
            candidateUrls = listOf(
                StreamCandidateUrl(txLine, "https://tx.flv.huya.com/src/60066.flv?sig=restarted", StreamFormat.FLV)
            )
        )

        try {
            controller.playStream(
                stream = initialStream,
                onRenewStream = {
                    renewCalls += 1
                    renewedStream
                },
                roomTitle = "停止按钮测试房"
            )
            val firstPlayer = createdPlayers.single()
            firstPlayer.emitPlaybackState(Player.STATE_READY)
            firstPlayer.emitIsPlaying(true)
            controller.onVideoFrameRendered()
            runCurrent()

            // Explicit Stop button releases ExoPlayer & clears first frame while keeping room context
            controller.togglePlayStop()
            runCurrent()
            assertNull(controller.player)
            assertEquals(1, firstPlayer.releaseCount)
            assertFalse(controller.wantsActivePlayback.value)
            assertFalse(controller.isPlaying.value)
            assertFalse(controller.isBuffering.value)
            assertFalse(controller.isFirstFrameRendered.value)
            assertEquals(initialStream, controller.currentStream.value)
            assertEquals("停止按钮测试房", controller.roomMetadata.value.title)

            // Pressing Play resumes immediately at the renewed live edge
            controller.togglePlayStop()
            runCurrent()
            assertEquals(1, renewCalls)
            assertEquals(2, createdPlayers.size)
            assertNotNull(controller.player)
            assertTrue(controller.wantsActivePlayback.value)
            assertEquals("https://tx.flv.huya.com/src/60066.flv?sig=restarted", preparedUrls.last())

            // Pressing Stop while still buffering also cleanly halts & releases ExoPlayer
            createdPlayers.last().emitPlaybackState(Player.STATE_BUFFERING)
            runCurrent()
            controller.togglePlayStop()
            runCurrent()
            assertNull(controller.player)
            assertEquals(1, createdPlayers.last().releaseCount)
            assertFalse(controller.wantsActivePlayback.value)
            assertFalse(controller.isBuffering.value)
        } finally {
            controller.release()
        }
    }

    @Test
    fun `FLV 1_04x catch-up stays engaged during steady-state FLV reads and resets only on real recovery`() = runTest {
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

        try {
            val stream = sampleStream(url = "https://tx.flv.huya.com/src/60066.flv", format = StreamFormat.FLV)
            controller.playStream(stream, onRenewStream = { stream })
            val player = createdPlayers.single()
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            runCurrent()

            // Advance past 5s post-buffer cooldown + 3 high-buffer samples -> engages 1.04x
            player.totalBufferedDurationMs = 8_500L
            advanceTimeBy(5_000L)
            runCurrent()
            advanceTimeBy(3_000L)
            runCurrent()
            assertEquals(1.04f, controller.activePlaybackSpeed.value, 0.001f)
            assertEquals(1.04f, player.playbackParameters.speed, 0.001f)

            // Build real FLV DataSource via controller factory and verify steady-state reads keep 1.04x intact!
            val candidate = StreamCandidateUrl(stream.currentLine, stream.url, StreamFormat.FLV)
            val flvFactory = controller.buildFlvDataSourceFactory(
                baseStream = stream,
                candidate = candidate,
                playbackGen = controller.currentPlaybackGeneration,
                sourceGen = controller.currentMediaSourceGeneration
            )
            // Reflectively invoke shouldSuppressRecovery (must be pure predicate without resetting 1.04x)
            val suppressField = SeamlessFlvRenewalDataSource.Factory::class.java
                .getDeclaredField("shouldSuppressRecovery").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val shouldSuppress = suppressField.get(flvFactory) as (() -> Boolean)
            assertFalse(shouldSuppress())
            runCurrent()
            assertEquals(
                "Evaluating shouldSuppressRecovery must NOT cancel active 1.04x FLV catch-up",
                1.04f,
                controller.activePlaybackSpeed.value,
                0.001f
            )

            // Invoking onInPlaceRecoveryStarted (real splice/recovery) resets 1.04x back to 1.0f
            val recoveryField = SeamlessFlvRenewalDataSource.Factory::class.java
                .getDeclaredField("onInPlaceRecoveryStarted").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val onRecoveryStarted = recoveryField.get(flvFactory) as (() -> Unit)
            onRecoveryStarted()
            runCurrent()
            assertEquals(1.0f, controller.activePlaybackSpeed.value, 0.001f)
            assertEquals(PlaybackParameters.DEFAULT, player.playbackParameters)
        } finally {
            controller.release()
        }
    }

    @Test
    fun `isNetworkOrIoPlaybackError returns false for non-IO audio container and decoder errors and true for 2xxx or IOException causes`() = runTest {
        // 1. Non-IO / non-2xxx errors without an IOException cause MUST return false
        val audioInitError = PlaybackException(
            "AudioTrack init failed",
            IllegalStateException("AudioTrack state=0"),
            PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED
        )
        val audioWriteError = PlaybackException(
            "AudioTrack write failed",
            null,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED
        )
        val malformedContainerNoIo = PlaybackException(
            "Malformed container",
            IllegalArgumentException("bad box size"),
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
        )
        val unspecifiedError = PlaybackException(
            "Unexpected runtime error",
            RuntimeException("boom"),
            PlaybackException.ERROR_CODE_UNSPECIFIED
        )
        assertFalse(StreamPlayerController.isNetworkOrIoPlaybackError(audioInitError))
        assertFalse(StreamPlayerController.isNetworkOrIoPlaybackError(audioWriteError))
        assertFalse(StreamPlayerController.isNetworkOrIoPlaybackError(malformedContainerNoIo))
        assertFalse(StreamPlayerController.isNetworkOrIoPlaybackError(unspecifiedError))

        // 2. 2000..2999 IO error codes and nested IOException causes MUST return true
        val badHttpStatus = PlaybackException(
            "HTTP 403",
            null,
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
        )
        val netTimeout = PlaybackException(
            "Network timeout",
            null,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
        )
        val ioCausedParseError = PlaybackException(
            "Truncated container",
            IllegalStateException("parse aborted", IOException("unexpected EOF")),
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
        )
        assertTrue(StreamPlayerController.isNetworkOrIoPlaybackError(badHttpStatus))
        assertTrue(StreamPlayerController.isNetworkOrIoPlaybackError(netTimeout))
        assertTrue(StreamPlayerController.isNetworkOrIoPlaybackError(ioCausedParseError))

        // 3. Decoder errors MUST return false (handled by hardware->software fallback path)
        val decoderInitError = PlaybackException(
            "Decoder init failed",
            IOException("codec resource error"),
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
        )
        val decodingFailedError = PlaybackException(
            "Decoding failed",
            null,
            PlaybackException.ERROR_CODE_DECODING_FAILED
        )
        assertFalse(StreamPlayerController.isNetworkOrIoPlaybackError(decoderInitError))
        assertFalse(StreamPlayerController.isNetworkOrIoPlaybackError(decodingFailedError))

        // 4. End-to-end controller check: AudioTrack init failure surfaces playerError immediately
        //    instead of entering the 5-attempt network/IO renewal loop
        val dispatcher = StandardTestDispatcher(testScheduler)
        val createdPlayers = ArrayList<FakeExoPlayerHandle>()
        var renewCalls = 0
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
        try {
            val stream = sampleStream(url = "https://example.com/live/audio_err.flv")
            controller.playStream(stream, onRenewStream = {
                renewCalls += 1
                stream.copy(url = "https://example.com/live/should_not_renew.flv")
            })
            createdPlayers.single().listeners.single().onPlayerError(audioInitError)
            advanceUntilIdle()

            assertEquals("Non-IO audio error must not trigger stream renewal loop", 0, renewCalls)
            assertNotNull(controller.playerError.value)
        } finally {
            controller.release()
        }
    }

    @Test
    fun `reload propagates CancellationException from onRenewStream without falling back to stale URL`() = runTest {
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
            mediaSourceBuilder = { candidate, _ ->
                preparedUrls.add(candidate.url)
                fakeMediaSource()
            }
        )

        try {
            val initial = sampleStream(url = "https://example.com/live/stale_initial.flv")
            controller.playStream(
                stream = initial,
                onRenewStream = {
                    throw CancellationException("Renewal cancelled")
                }
            )
            assertEquals(listOf("https://example.com/live/stale_initial.flv"), preparedUrls)

            controller.reload()
            advanceUntilIdle()

            assertEquals(
                "Cancelled renewal must NOT fall back to re-preparing stale initial URL",
                listOf("https://example.com/live/stale_initial.flv"),
                preparedUrls
            )
            assertEquals(1, createdPlayers.single().prepareCount)
        } finally {
            controller.release()
        }
    }

    @Test
    fun `P2-4 EOF with renewal returning null or TransientError retries bounded times then terminates cleanly`() = runTest {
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

        try {
            // Case A: Legacy onRenewStream returning null
            var legacyCalls = 0
            val streamA = sampleStream(url = "https://example.com/live/eof_null.m3u8", format = StreamFormat.HLS)
            controller.playStream(
                stream = streamA,
                onRenewStream = {
                    legacyCalls += 1
                    null
                }
            )
            val playerA = createdPlayers.single()
            playerA.emitPlaybackState(Player.STATE_READY)
            playerA.emitIsPlaying(true)
            runCurrent()

            playerA.emitPlaybackState(Player.STATE_ENDED)
            // Attempt 0 runs immediately; should be buffering while retrying
            runCurrent()
            assertEquals(1, legacyCalls)
            assertTrue("Should stay buffering while waiting for backoff retry", controller.isBuffering.value)
            assertNull(controller.playerError.value)

            // Advance past 1500ms retry backoff -> attempt 1 runs and exhausts bounded retries
            advanceTimeBy(1_600L)
            runCurrent()
            assertEquals(StreamPlayerController.MAX_EOF_RENEW_RETRIES, legacyCalls)
            assertFalse(controller.wantsActivePlayback.value)
            assertFalse(controller.isPlaying.value)
            assertFalse(controller.isBuffering.value)
            assertNotNull("Exhausted EOF renewal must surface retryable playerError", controller.playerError.value)
            assertEquals(Player.STATE_IDLE, playerA.playbackState)
            assertFalse(playerA.playWhenReady)
            assertTrue(playerA.stopCount >= 1)

            // Case B: Typed onRenewStreamResult returning TransientError
            var transientCalls = 0
            val streamB = sampleStream(roomId = "2002", url = "https://example.com/live/eof_transient.m3u8", format = StreamFormat.HLS)
            controller.playStream(
                stream = streamB,
                onRenewStreamResult = {
                    transientCalls += 1
                    StreamRenewResult.TransientError(message = "网络波动导致续流失败", isNetworkError = true)
                }
            )
            val playerB = createdPlayers.last()
            playerB.emitPlaybackState(Player.STATE_READY)
            playerB.emitIsPlaying(true)
            runCurrent()

            playerB.emitPlaybackState(Player.STATE_ENDED)
            advanceUntilIdle()

            assertEquals(StreamPlayerController.MAX_EOF_RENEW_RETRIES, transientCalls)
            assertFalse(controller.wantsActivePlayback.value)
            assertFalse(controller.isPlaying.value)
            assertFalse(controller.isBuffering.value)
            assertEquals("网络波动导致续流失败", controller.playerError.value)
            assertEquals(Player.STATE_IDLE, playerB.playbackState)
        } finally {
            controller.release()
        }
    }

    @Test
    fun `P2-4 EOF with renewal returning Unavailable terminates immediately without retries and invokes callback`() = runTest {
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

        try {
            var renewCalls = 0
            val unavailableStatuses = ArrayList<LiveStatus>()
            val stream = sampleStream(url = "https://example.com/live/offline_eof.m3u8", format = StreamFormat.HLS)
            controller.playStream(
                stream = stream,
                onRenewStreamResult = {
                    renewCalls += 1
                    StreamRenewResult.Unavailable(LiveStatus.OFFLINE)
                },
                onStreamUnavailable = { status ->
                    unavailableStatuses.add(status)
                }
            )
            val player = createdPlayers.single()
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            runCurrent()

            player.emitPlaybackState(Player.STATE_ENDED)
            advanceUntilIdle()

            assertEquals("Unavailable must terminate immediately with zero extra retries", 1, renewCalls)
            assertEquals(listOf(LiveStatus.OFFLINE), unavailableStatuses)
            assertFalse(controller.wantsActivePlayback.value)
            assertFalse(controller.isPlaying.value)
            assertFalse(controller.isBuffering.value)
            assertNotNull(controller.playerError.value)
            assertEquals(Player.STATE_IDLE, player.playbackState)
            assertFalse(player.playWhenReady)
        } finally {
            controller.release()
        }
    }

    @Test
    fun `P2-4 EOF with null renewer terminates cleanly with playerError and wantsActivePlayback false`() = runTest {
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

        try {
            val stream = sampleStream(url = "https://example.com/live/no_renewer.m3u8", format = StreamFormat.HLS)
            controller.playStream(stream = stream, onRenewStream = null)
            val player = createdPlayers.single()
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            runCurrent()

            player.emitPlaybackState(Player.STATE_ENDED)
            runCurrent()

            assertFalse(controller.wantsActivePlayback.value)
            assertFalse(controller.isPlaying.value)
            assertFalse(controller.isBuffering.value)
            assertNotNull(controller.playerError.value)
            assertEquals(Player.STATE_IDLE, player.playbackState)
            assertFalse(player.playWhenReady)
        } finally {
            controller.release()
        }
    }

    @Test
    fun `P2-4 LivePlaybackServiceController stops keeping service alive and notification drops active state after EOF or playerError`() = runTest {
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
        val serviceController = LivePlaybackServiceController(
            context = ContextWrapper(null),
            playerController = controller,
            initialBackgroundPlay = true,
            initialRoomActive = true,
            scope = backgroundScope
        )

        try {
            val stream = sampleStream(url = "https://example.com/live/fgs_eof.m3u8", format = StreamFormat.HLS)
            controller.playStream(stream = stream, onRenewStream = { null })
            val player = createdPlayers.single()
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            runCurrent()

            assertTrue(serviceController.shouldKeepServiceRunning())
            assertTrue(LivePlaybackService.computeNotificationPlaybackActive(controller))

            // Simulate background screen-off playback before EOF hits
            controller.setHostForegroundState(false)
            runCurrent()
            assertTrue(serviceController.shouldKeepServiceRunning())

            // Simulate ended state without buffering even before renewal terminates
            player.playbackState = Player.STATE_ENDED
            player.emitIsPlaying(false)
            runCurrent()
            assertFalse(
                "STATE_ENDED without active buffering/playing must not keep FGS alive",
                serviceController.shouldKeepServiceRunning()
            )
            assertFalse(
                "STATE_ENDED without active buffering/playing must not show Pause / ongoing notification",
                LivePlaybackService.computeNotificationPlaybackActive(controller)
            )

            // Trigger full EOF handling -> retries exhaust -> playerError set, wantsActivePlayback=false
            player.emitPlaybackState(Player.STATE_ENDED)
            advanceUntilIdle()

            assertNotNull(controller.playerError.value)
            assertFalse(controller.wantsActivePlayback.value)
            assertFalse(
                "Background FGS must stop once playerError is set after EOF",
                serviceController.shouldKeepServiceRunning()
            )
            assertFalse(
                "Notification must never show active/ongoing state when playerError != null",
                LivePlaybackService.computeNotificationPlaybackActive(controller)
            )
        } finally {
            serviceController.release()
            controller.release()
        }
    }

    @Test
    fun `Round2 Finding8A mid-call background EOF keeps LivePlaybackService alive until AUDIOFOCUS_GAIN resync`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val createdPlayers = ArrayList<FakeExoPlayerHandle>()
        val preparedUrls = ArrayList<String>()
        var renewInvocations = 0
        val renewGate = CompletableDeferred<PlayableStream?>()

        val initialStream = sampleStream(
            url = "https://example.com/live/mid_call_eof.m3u8",
            format = StreamFormat.HLS
        )
        val postCallStream = initialStream.copy(
            url = "https://example.com/live/post_call_resynced.m3u8"
        )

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
        val serviceController = LivePlaybackServiceController(
            context = ContextWrapper(null),
            playerController = controller,
            initialBackgroundPlay = true,
            initialRoomActive = true,
            scope = backgroundScope
        )

        try {
            controller.playStream(
                stream = initialStream,
                onRenewStream = {
                    renewInvocations += 1
                    renewGate.await()
                }
            )
            val player = createdPlayers.single()
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            runCurrent()

            // Move host to background (screen-off audio playback)
            controller.setHostForegroundState(false)
            runCurrent()
            assertFalse(controller.isAwaitingAudioFocusResume.value)
            assertTrue(serviceController.shouldKeepServiceRunning())
            assertTrue(LivePlaybackService.computeNotificationPlaybackActive(controller))

            // Incoming phone call (AUDIOFOCUS_LOSS_TRANSIENT)
            player.emitPlaybackSuppressionReason(Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS)
            runCurrent()
            assertTrue(controller.isAudioFocusInterrupted.value)
            assertTrue(controller.isAwaitingAudioFocusResume.value)
            assertTrue(serviceController.shouldKeepServiceRunning())
            assertFalse(LivePlaybackService.computeNotificationPlaybackActive(controller))

            // Mid-call live stream EOF (STATE_ENDED while audio focus is transiently lost)
            advanceTimeBy(20_000L)
            player.emitPlaybackState(Player.STATE_ENDED)
            runCurrent()

            assertEquals(Player.STATE_ENDED, player.playbackState)
            assertFalse(controller.isPlaying.value)
            assertFalse(controller.isBuffering.value)
            assertNull(controller.playerError.value)
            assertEquals(0, renewInvocations)
            assertTrue(
                "Mid-call EOF must keep isAwaitingAudioFocusResume == true",
                controller.isAwaitingAudioFocusResume.value
            )
            assertTrue(
                "Mid-call background EOF must keep LivePlaybackService alive so playback resumes after call",
                serviceController.shouldKeepServiceRunning()
            )
            assertFalse(
                "Notification must NOT show active Pause state while audio focus is interrupted",
                LivePlaybackService.computeNotificationPlaybackActive(controller)
            )

            // Phone call ends (AUDIOFOCUS_GAIN -> PLAYBACK_SUPPRESSION_REASON_NONE) -> triggers live-edge resync!
            player.emitPlaybackSuppressionReason(Player.PLAYBACK_SUPPRESSION_REASON_NONE)
            assertEquals(1, player.stopCount)
            assertEquals(Player.STATE_IDLE, player.playbackState)
            assertFalse(controller.isAudioFocusInterrupted.value)
            assertFalse(controller.isAwaitingAudioFocusResume.value)
            assertTrue(
                "LivePlaybackService must stay alive across AUDIOFOCUS_GAIN resync handoff",
                serviceController.shouldKeepServiceRunning()
            )

            runCurrent()
            assertEquals(1, renewInvocations)
            renewGate.complete(postCallStream)
            runCurrent()

            assertEquals("https://example.com/live/post_call_resynced.m3u8", preparedUrls.last())
            assertTrue(player.playWhenReady)
            assertEquals(2, player.prepareCount)

            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            runCurrent()
            assertTrue(serviceController.shouldKeepServiceRunning())
            assertTrue(LivePlaybackService.computeNotificationPlaybackActive(controller))

            // Verify that permanent audio-focus loss during mid-call EOF DOES clear isAwaitingAudioFocusResume & stop FGS
            player.emitPlaybackSuppressionReason(Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS)
            player.emitPlaybackState(Player.STATE_ENDED)
            runCurrent()
            assertTrue(controller.isAwaitingAudioFocusResume.value)
            assertTrue(serviceController.shouldKeepServiceRunning())

            player.emitPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS)
            runCurrent()
            assertFalse(controller.isAwaitingAudioFocusResume.value)
            assertFalse(
                "Permanent focus loss while STATE_ENDED must allow LivePlaybackService to stop",
                serviceController.shouldKeepServiceRunning()
            )
        } finally {
            serviceController.release()
            controller.release()
        }
    }

    @Test
    fun `Round5 Finding8A CDN 404 and post-call audio-focus resume receiving Unavailable terminate cleanly and invoke callback`() = runTest {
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

        try {
            // Subcase A: CDN 404 (ERROR_CODE_IO_BAD_HTTP_STATUS) -> typed renewer returns Unavailable(OFFLINE)
            val unavailableStatusesA = ArrayList<LiveStatus>()
            val streamA = sampleStream(roomId = "cdn404", url = "https://example.com/live/cdn404.m3u8", format = StreamFormat.HLS)
            controller.playStream(
                stream = streamA,
                onRenewStreamResult = { StreamRenewResult.Unavailable(LiveStatus.OFFLINE) },
                onStreamUnavailable = { unavailableStatusesA.add(it) }
            )
            val playerA = createdPlayers.single()
            playerA.emitPlaybackState(Player.STATE_READY)
            playerA.emitIsPlaying(true)
            runCurrent()

            val http404Error = PlaybackException("HTTP 404", null, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)
            playerA.listeners.single().onPlayerError(http404Error)
            advanceTimeBy(500L)
            runCurrent()

            assertEquals(listOf(LiveStatus.OFFLINE), unavailableStatusesA)
            assertFalse(controller.wantsActivePlayback.value)
            assertFalse(controller.isPlaying.value)
            assertFalse(controller.isBuffering.value)
            assertFalse(controller.isAwaitingNetworkRestore.value)
            assertNotNull(controller.playerError.value)
            assertEquals(Player.STATE_IDLE, playerA.playbackState)
            assertFalse(playerA.playWhenReady)

            // Subcase B: Post-call audio-focus resume -> typed renewer returns Unavailable(OFFLINE)
            val unavailableStatusesB = ArrayList<LiveStatus>()
            val streamB = sampleStream(roomId = "call_offline", url = "https://example.com/live/call_offline.m3u8", format = StreamFormat.HLS)
            controller.playStream(
                stream = streamB,
                onRenewStreamResult = { StreamRenewResult.Unavailable(LiveStatus.OFFLINE) },
                onStreamUnavailable = { unavailableStatusesB.add(it) }
            )
            val playerB = createdPlayers.last()
            val preparesBeforeCall = playerB.prepareCount
            playerB.emitPlaybackState(Player.STATE_READY)
            playerB.emitIsPlaying(true)
            runCurrent()

            playerB.emitPlaybackSuppressionReason(Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS)
            advanceTimeBy(10_000L)
            playerB.emitPlaybackSuppressionReason(Player.PLAYBACK_SUPPRESSION_REASON_NONE)
            runCurrent()

            assertEquals(listOf(LiveStatus.OFFLINE), unavailableStatusesB)
            assertEquals(
                "Post-call Unavailable must terminate cleanly without re-preparing stale URL",
                preparesBeforeCall,
                playerB.prepareCount
            )
            assertFalse(controller.wantsActivePlayback.value)
            assertFalse(controller.isAwaitingNetworkRestore.value)
            assertFalse(controller.isAwaitingAudioFocusResume.value)
            assertNotNull(controller.playerError.value)
            assertEquals(Player.STATE_IDLE, playerB.playbackState)
        } finally {
            controller.release()
        }
    }

    @Test
    fun `Round5 Finding8B rapid READY-to-EOF cycles do not reset retry budget while stable playback resets it`() = runTest {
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

        try {
            // Case A: Rapid READY (< 15s) -> EOF loop MUST terminate after bounded retries (no infinite loop!)
            var renewCountA = 0
            val streamA = sampleStream(roomId = "flapping", url = "https://example.com/live/flap0.m3u8", format = StreamFormat.HLS)
            controller.playStream(
                stream = streamA,
                onRenewStreamResult = {
                    renewCountA += 1
                    StreamRenewResult.Success(streamA.copy(url = "https://example.com/live/flap$renewCountA.m3u8"))
                }
            )
            val playerA = createdPlayers.single()

            // Cycle 1: READY for 2s (< 15s) -> EOF -> renews (attempt 1)
            playerA.emitPlaybackState(Player.STATE_READY)
            playerA.emitIsPlaying(true)
            advanceTimeBy(2_000L)
            playerA.emitIsPlaying(false)
            playerA.emitPlaybackState(Player.STATE_ENDED)
            runCurrent()
            assertEquals(1, renewCountA)
            assertTrue(controller.wantsActivePlayback.value)

            // Cycle 2: READY for 2s (< 15s) -> EOF -> renews (attempt 2, budget now full)
            playerA.emitPlaybackState(Player.STATE_READY)
            playerA.emitIsPlaying(true)
            advanceTimeBy(2_000L)
            playerA.emitIsPlaying(false)
            playerA.emitPlaybackState(Player.STATE_ENDED)
            runCurrent()
            assertEquals(2, renewCountA)
            assertTrue(controller.wantsActivePlayback.value)

            // Cycle 3: READY for 2s (< 15s) -> EOF -> MUST NOT renew again, terminates cleanly!
            playerA.emitPlaybackState(Player.STATE_READY)
            playerA.emitIsPlaying(true)
            advanceTimeBy(2_000L)
            playerA.emitIsPlaying(false)
            playerA.emitPlaybackState(Player.STATE_ENDED)
            runCurrent()
            assertEquals("Rapid READY->EOF cycles must NOT reset retry budget", 2, renewCountA)
            assertFalse(controller.wantsActivePlayback.value)
            assertNotNull(controller.playerError.value)
            assertEquals(Player.STATE_IDLE, playerA.playbackState)

            // Case B: Stable playback (>= 15s) DOES reset retry budget!
            var renewCountB = 0
            val streamB = sampleStream(roomId = "stable", url = "https://example.com/live/stable0.m3u8", format = StreamFormat.HLS)
            controller.playStream(
                stream = streamB,
                onRenewStreamResult = {
                    renewCountB += 1
                    StreamRenewResult.Success(streamB.copy(url = "https://example.com/live/stable$renewCountB.m3u8"))
                }
            )
            val playerB = createdPlayers.last()

            // 1st EOF consumes budget 1
            playerB.emitPlaybackState(Player.STATE_READY)
            playerB.emitIsPlaying(true)
            advanceTimeBy(2_000L)
            playerB.emitIsPlaying(false)
            playerB.emitPlaybackState(Player.STATE_ENDED)
            runCurrent()
            assertEquals(1, renewCountB)

            // 2nd EOF consumes budget 2
            playerB.emitPlaybackState(Player.STATE_READY)
            playerB.emitIsPlaying(true)
            advanceTimeBy(2_000L)
            playerB.emitIsPlaying(false)
            playerB.emitPlaybackState(Player.STATE_ENDED)
            runCurrent()
            assertEquals(2, renewCountB)

            // Now play stably for >= 15s -> budget resets to 0!
            playerB.emitPlaybackState(Player.STATE_READY)
            playerB.emitIsPlaying(true)
            advanceTimeBy(StreamPlayerController.STABLE_PLAYBACK_RESET_MS + 1_000L)
            runCurrent()

            // Next EOF succeeds with attempt #3 because budget reset after stable playback!
            playerB.emitIsPlaying(false)
            playerB.emitPlaybackState(Player.STATE_ENDED)
            runCurrent()
            assertEquals("Stable playback >= 15s must reset retry budget", 3, renewCountB)
            assertTrue(controller.wantsActivePlayback.value)
            assertNull(controller.playerError.value)
        } finally {
            controller.release()
        }
    }

    @Test
    fun `Round5 Finding8C recoverable background network error keeps FGS alive with inactive notification while terminal EOF stops FGS`() = runTest {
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
        val serviceController = LivePlaybackServiceController(
            context = ContextWrapper(null),
            playerController = controller,
            initialBackgroundPlay = true,
            initialRoomActive = true,
            scope = backgroundScope
        )

        try {
            var nextRenewResult: StreamRenewResult = StreamRenewResult.TransientError(isNetworkError = true)
            val stream = sampleStream(url = "https://example.com/live/bg_net.m3u8", format = StreamFormat.HLS)
            controller.playStream(
                stream = stream,
                onRenewStreamResult = { nextRenewResult }
            )
            val player = createdPlayers.single()
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            runCurrent()

            // Move to background (screen-off)
            controller.setHostForegroundState(false)
            runCurrent()
            assertTrue(serviceController.shouldKeepServiceRunning())
            assertTrue(LivePlaybackService.computeNotificationPlaybackActive(controller))

            // Trigger recoverable network outage in background -> renewal returns TransientError
            val netError = PlaybackException("network lost", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
            player.playbackState = Player.STATE_IDLE
            player.emitIsPlaying(false)
            player.listeners.single().onPlayerError(netError)
            advanceTimeBy(500L)
            runCurrent()

            assertNotNull(controller.playerError.value)
            assertTrue(controller.wantsActivePlayback.value)
            assertTrue(
                "Recoverable background network error MUST set isAwaitingNetworkRestore == true",
                controller.isAwaitingNetworkRestore.value
            )
            assertTrue(
                "Background recoverable network error MUST keep LivePlaybackService alive for network-restore recovery",
                serviceController.shouldKeepServiceRunning()
            )
            assertFalse(
                "Notification MUST NOT show active Pause state during recoverable network outage",
                LivePlaybackService.computeNotificationPlaybackActive(controller)
            )

            // Network restores -> resyncs and clears isAwaitingNetworkRestore!
            nextRenewResult = StreamRenewResult.Success(stream.copy(url = "https://example.com/live/bg_net_restored.m3u8"))
            controller.onNetworkRestored()
            runCurrent()
            assertFalse(controller.isAwaitingNetworkRestore.value)
            assertTrue(serviceController.shouldKeepServiceRunning())

            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            runCurrent()
            assertTrue(LivePlaybackService.computeNotificationPlaybackActive(controller))

            // Contrast: Confirmed terminal EOF (Unavailable / OFFLINE) -> isAwaitingNetworkRestore == false AND FGS MUST stop!
            nextRenewResult = StreamRenewResult.Unavailable(LiveStatus.OFFLINE)
            player.emitIsPlaying(false)
            player.emitPlaybackState(Player.STATE_ENDED)
            advanceUntilIdle()

            assertFalse(controller.wantsActivePlayback.value)
            assertFalse(
                "Confirmed terminal EOF (Unavailable) MUST keep isAwaitingNetworkRestore == false",
                controller.isAwaitingNetworkRestore.value
            )
            assertFalse(
                "Confirmed terminal EOF (Unavailable) MUST stop LivePlaybackService",
                serviceController.shouldKeepServiceRunning()
            )
            assertFalse(LivePlaybackService.computeNotificationPlaybackActive(controller))
        } finally {
            serviceController.release()
            controller.release()
        }
    }

    @Test
    fun `background service never stops between an early isPlaying callback and network recovery`() =
        checkServiceDuringEof(fromBuffering = false)

    @Test
    fun `background service never stops when buffering goes directly to a recoverable EOF`() =
        checkServiceDuringEof(fromBuffering = true)

    private fun checkServiceDuringEof(fromBuffering: Boolean) = runTest {
        val main = StandardTestDispatcher(testScheduler)
        val immediate = UnconfinedTestDispatcher(testScheduler)
        val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
        val controller = StreamPlayerController(
            context = ContextWrapper(null), callFactory = dummyCallFactory,
            mainDispatcher = main, ioDispatcher = main,
            exoPlayerFactory = { player.proxy },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() },
            clockMs = { testScheduler.currentTime }
        )
        val service = LivePlaybackServiceController(
            ContextWrapper(null), controller, initialBackgroundPlay = true,
            initialRoomActive = true, scope = backgroundScope
        )
        val stops = mutableListOf<String>()
        var reads = 0
        val updates = PlaybackServiceUpdates(this, main) {
            reads++
            service.stopCause()?.let(stops::add)
        }
        val observers = mutableListOf<kotlinx.coroutines.Job>()
        try {
            val stream = sampleStream(url = "https://example.com/restore.flv", format = StreamFormat.FLV)
            val firstAttempt = CompletableDeferred<StreamRenewResult>()
            var attempts = 0
            var result: StreamRenewResult = StreamRenewResult.TransientError("offline", isNetworkError = true)
            controller.playStream(stream, onRenewStreamResult = {
                if (++attempts == 1) firstAttempt.await() else result
            })
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            controller.setHostForegroundState(false)
            if (fromBuffering) {
                player.emitPlaybackState(Player.STATE_BUFFERING)
                player.emitIsPlaying(false)
            }
            runCurrent()
            listOf(controller.isPlaying, controller.isBuffering, controller.isAwaitingNetworkRestore,
                controller.wantsActivePlayback, controller.playerError, controller.exoPlayer).forEach { flow ->
                observers += backgroundScope.launch(immediate) { flow.collect { updates.request() } }
            }
            runCurrent()
            assertEquals("One read for simultaneous observer starts", 1, reads)
            // Media3 exposes the new playbackState before delivering individual callbacks.
            player.playbackState = Player.STATE_ENDED
            if (!fromBuffering) {
                player.emitIsPlaying(false)
                assertEquals("A synchronous decision here would kill playback", "ended", service.stopCause())
            }
            player.emitPlaybackState(Player.STATE_ENDED)
            runCurrent()
            assertEquals(1, attempts)
            assertTrue(stops.toString(), stops.isEmpty())
            firstAttempt.complete(result)
            runCurrent()
            advanceTimeBy(1_501)
            runCurrent()
            assertEquals(2, attempts)
            assertTrue(controller.isAwaitingNetworkRestore.value)
            assertTrue(stops.toString(), stops.isEmpty())

            result = StreamRenewResult.Success(stream)
            controller.onNetworkRestored()
            runCurrent()
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            runCurrent()
            assertTrue(player.playWhenReady)
            assertFalse(controller.isAwaitingNetworkRestore.value)
            assertTrue(stops.toString(), stops.isEmpty())

            result = StreamRenewResult.Unavailable(LiveStatus.OFFLINE)
            player.emitPlaybackState(Player.STATE_ENDED)
            runCurrent()
            assertEquals("Only a confirmed end should stop the service", listOf("playbackFailed"), stops)
            val beforeCancel = reads
            updates.request()
            updates.cancel()
            runCurrent()
            assertEquals("Destroy cancels pending notification work", beforeCancel, reads)
        } finally {
            observers.forEach { it.cancel() }
            updates.cancel()
            service.release()
            controller.release()
        }
    }

    @Test
    fun `Round6 Finding8A transient network EOF preserves background network-restore eligibility and auto-resumes on onNetworkRestored`() = runTest {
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
        val serviceController = LivePlaybackServiceController(
            context = ContextWrapper(null),
            playerController = controller,
            initialBackgroundPlay = true,
            initialRoomActive = true,
            scope = backgroundScope
        )

        try {
            var nextRenewResult: StreamRenewResult =
                StreamRenewResult.TransientError(message = "网络断开导致续流失败", isNetworkError = true)
            val stream = sampleStream(url = "https://example.com/live/eof_net_bg.m3u8", format = StreamFormat.HLS)
            controller.playStream(
                stream = stream,
                onRenewStreamResult = { nextRenewResult }
            )
            val player = createdPlayers.single()
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            runCurrent()

            // Move to background (screen-off)
            controller.setHostForegroundState(false)
            runCurrent()
            assertTrue(serviceController.shouldKeepServiceRunning())
            assertTrue(LivePlaybackService.computeNotificationPlaybackActive(controller))

            // Transient network EOF exhausts immediate retries -> exits STATE_ENDED, sets playerError,
            // preserves isAwaitingNetworkRestore == true and background FGS eligibility with inactive notification!
            player.emitIsPlaying(false)
            player.emitPlaybackState(Player.STATE_ENDED)
            advanceUntilIdle()

            assertEquals(Player.STATE_IDLE, player.playbackState)
            assertFalse(player.playWhenReady)
            assertEquals("网络断开导致续流失败", controller.playerError.value)
            assertTrue(
                "Transient network EOF exhaustion MUST preserve isAwaitingNetworkRestore == true",
                controller.isAwaitingNetworkRestore.value
            )
            assertTrue(
                "Background FGS MUST stay alive when backgroundPlay=true && !isHostInForeground && isAwaitingNetworkRestore",
                serviceController.shouldKeepServiceRunning()
            )
            assertFalse(
                "Notification MUST NOT show active Pause state while awaiting network restore with playerError",
                LivePlaybackService.computeNotificationPlaybackActive(controller)
            )

            // backgroundPlay=false MUST NOT keep FGS alive while errored/awaiting network restore!
            serviceController.setBackgroundPlayEnabled(false)
            runCurrent()
            assertFalse(
                "backgroundPlay=false MUST NOT keep FGS alive",
                serviceController.shouldKeepServiceRunning()
            )
            serviceController.setBackgroundPlayEnabled(true)
            runCurrent()
            assertTrue(serviceController.shouldKeepServiceRunning())

            // Foregrounding opens a bounded recovery cycle; if still offline and that foreground cycle
            // terminates with error + awaiting network restore, foreground host MUST NOT keep FGS alive!
            controller.setHostForegroundState(true)
            runCurrent()
            assertTrue("Foregrounding while awaiting network restore must start bounded recovery", controller.wantsActivePlayback.value)
            player.emitIsPlaying(false)
            player.emitPlaybackState(Player.STATE_ENDED)
            advanceUntilIdle()
            assertTrue(controller.isAwaitingNetworkRestore.value)
            assertNotNull(controller.playerError.value)
            assertFalse(
                "Foreground host MUST NOT keep FGS alive while awaiting network restore with error",
                serviceController.shouldKeepServiceRunning()
            )
            controller.setHostForegroundState(false)
            runCurrent()
            assertTrue(serviceController.shouldKeepServiceRunning())

            // Calling onNetworkRestored() automatically restores playback in background!
            nextRenewResult = StreamRenewResult.Success(
                stream.copy(url = "https://example.com/live/eof_net_restored.m3u8")
            )
            controller.onNetworkRestored()
            runCurrent()

            assertTrue("onNetworkRestored MUST restore wantsActivePlayback == true", controller.wantsActivePlayback.value)
            assertFalse(controller.isAwaitingNetworkRestore.value)
            assertNull(controller.playerError.value)
            assertEquals("https://example.com/live/eof_net_restored.m3u8", preparedUrls.last())
            assertTrue(player.playWhenReady)

            // Explicit pause() clears isAwaitingNetworkRestore immediately
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            advanceTimeBy(StreamPlayerController.STABLE_PLAYBACK_RESET_MS + 1_000L)
            runCurrent()
            nextRenewResult = StreamRenewResult.TransientError(message = "再次断网", isNetworkError = true)
            player.emitIsPlaying(false)
            player.emitPlaybackState(Player.STATE_ENDED)
            advanceUntilIdle()
            assertTrue(controller.isAwaitingNetworkRestore.value)
            controller.pause()
            runCurrent()
            assertFalse("Explicit pause() MUST clear isAwaitingNetworkRestore", controller.isAwaitingNetworkRestore.value)
            assertFalse(serviceController.shouldKeepServiceRunning())

            // Contrast 1: Non-network TransientError(isNetworkError = false) on EOF -> isAwaitingNetworkRestore == false & FGS stops
            nextRenewResult = StreamRenewResult.TransientError(message = "服务端非网络错误", isNetworkError = false)
            controller.playStream(stream = stream, onRenewStreamResult = { nextRenewResult })
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            controller.setHostForegroundState(false)
            runCurrent()
            player.emitIsPlaying(false)
            player.emitPlaybackState(Player.STATE_ENDED)
            advanceUntilIdle()
            assertFalse(
                "Non-network EOF MUST keep isAwaitingNetworkRestore == false",
                controller.isAwaitingNetworkRestore.value
            )
            assertFalse(
                "Non-network EOF MUST NOT keep FGS alive",
                serviceController.shouldKeepServiceRunning()
            )

            // Contrast 2: onRenewStream == null on EOF -> isAwaitingNetworkRestore == false & FGS stops
            controller.playStream(stream = stream, onRenewStream = null)
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            controller.setHostForegroundState(false)
            runCurrent()
            player.emitIsPlaying(false)
            player.emitPlaybackState(Player.STATE_ENDED)
            advanceUntilIdle()
            assertFalse(controller.isAwaitingNetworkRestore.value)
            assertFalse(serviceController.shouldKeepServiceRunning())

            // Contrast 3: Unavailable(OFFLINE) on EOF -> isAwaitingNetworkRestore == false & FGS stops
            controller.playStream(
                stream = stream,
                onRenewStreamResult = { StreamRenewResult.Unavailable(LiveStatus.OFFLINE) }
            )
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            controller.setHostForegroundState(false)
            runCurrent()
            player.emitIsPlaying(false)
            player.emitPlaybackState(Player.STATE_ENDED)
            advanceUntilIdle()
            assertFalse(controller.isAwaitingNetworkRestore.value)
            assertFalse(serviceController.shouldKeepServiceRunning())
        } finally {
            serviceController.release()
            controller.release()
        }
    }

    @Test
    fun `Round7 Finding8 second transient network EOF before STABLE_PLAYBACK_RESET_MS after onNetworkRestored preserves FGS and recovers on second restore`() = runTest {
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
        val serviceController = LivePlaybackServiceController(
            context = ContextWrapper(null),
            playerController = controller,
            initialBackgroundPlay = true,
            initialRoomActive = true,
            scope = backgroundScope
        )

        try {
            var nextRenewResult: StreamRenewResult =
                StreamRenewResult.TransientError(message = "第一次断网", isNetworkError = true)
            var renewCount = 0
            val stream = sampleStream(url = "https://example.com/live/r7_f8_v0.m3u8", format = StreamFormat.HLS)
            controller.playStream(
                stream = stream,
                onRenewStreamResult = {
                    renewCount += 1
                    nextRenewResult
                }
            )
            val player = createdPlayers.single()
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            controller.setHostForegroundState(false)
            runCurrent()
            assertTrue(serviceController.shouldKeepServiceRunning())

            // 1. First transient network EOF exhausts the 2 immediate retries -> preserves isAwaitingNetworkRestore == true & FGS
            player.emitIsPlaying(false)
            player.emitPlaybackState(Player.STATE_ENDED)
            advanceUntilIdle()

            assertEquals(2, renewCount)
            assertTrue(
                "First transient network EOF MUST preserve isAwaitingNetworkRestore == true",
                controller.isAwaitingNetworkRestore.value
            )
            assertTrue(
                "First transient network EOF MUST keep background FGS alive",
                serviceController.shouldKeepServiceRunning()
            )
            assertFalse(LivePlaybackService.computeNotificationPlaybackActive(controller))

            // 2. First onNetworkRestored() fires -> prepares fresh URL -> enters STATE_READY
            nextRenewResult = StreamRenewResult.Success(
                stream.copy(url = "https://example.com/live/r7_f8_v1.m3u8")
            )
            controller.onNetworkRestored()
            runCurrent()

            assertEquals("https://example.com/live/r7_f8_v1.m3u8", preparedUrls.last())
            assertFalse(controller.isAwaitingNetworkRestore.value)
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            runCurrent()

            // 3. Advance ONLY 2s (< STABLE_PLAYBACK_RESET_MS = 15s) -> SECOND transient network EOF arrives!
            advanceTimeBy(2_000L)
            nextRenewResult = StreamRenewResult.TransientError(message = "第二次断网", isNetworkError = true)
            player.emitIsPlaying(false)
            player.emitPlaybackState(Player.STATE_ENDED)
            advanceUntilIdle()

            assertEquals(Player.STATE_IDLE, player.playbackState)
            assertEquals("第二次断网", controller.playerError.value)
            assertTrue(
                "Second transient network EOF before STABLE_PLAYBACK_RESET_MS MUST preserve isAwaitingNetworkRestore == true",
                controller.isAwaitingNetworkRestore.value
            )
            assertTrue(
                "Second transient network EOF MUST keep background FGS alive when backgroundPlay=true && !isHostInForeground",
                serviceController.shouldKeepServiceRunning()
            )
            assertFalse(LivePlaybackService.computeNotificationPlaybackActive(controller))

            // 4. Second onNetworkRestored() MUST STILL recover and resume playback cleanly!
            nextRenewResult = StreamRenewResult.Success(
                stream.copy(url = "https://example.com/live/r7_f8_v2.m3u8")
            )
            controller.onNetworkRestored()
            runCurrent()

            assertTrue("Second onNetworkRestored MUST restore wantsActivePlayback", controller.wantsActivePlayback.value)
            assertFalse(controller.isAwaitingNetworkRestore.value)
            assertNull(controller.playerError.value)
            assertEquals("https://example.com/live/r7_f8_v2.m3u8", preparedUrls.last())
            assertTrue(player.playWhenReady)

            // 5. Contrast: rapid READY -> EOF loop WITHOUT a new onNetworkRestored() MUST still stop after bounded retries!
            var flapSeq = 0
            val renewBeforeFlap = renewCount
            nextRenewResult = StreamRenewResult.Success(stream.copy(url = "https://example.com/live/r7_f8_flap1.m3u8"))
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            advanceTimeBy(2_000L)
            player.emitIsPlaying(false)
            player.emitPlaybackState(Player.STATE_ENDED)
            runCurrent()
            flapSeq += 1

            nextRenewResult = StreamRenewResult.Success(stream.copy(url = "https://example.com/live/r7_f8_flap2.m3u8"))
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            advanceTimeBy(2_000L)
            player.emitIsPlaying(false)
            player.emitPlaybackState(Player.STATE_ENDED)
            runCurrent()
            flapSeq += 1

            // 3rd rapid READY -> EOF without onNetworkRestored() MUST terminate cleanly without renewing again!
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            advanceTimeBy(2_000L)
            player.emitIsPlaying(false)
            player.emitPlaybackState(Player.STATE_ENDED)
            runCurrent()

            assertEquals(
                "Rapid READY->EOF cycles without onNetworkRestored MUST remain bounded at 2 retries",
                renewBeforeFlap + flapSeq,
                renewCount
            )
            assertFalse(controller.wantsActivePlayback.value)
            assertFalse(
                "Non-network rapid READY->EOF loop exhaustion MUST NOT keep isAwaitingNetworkRestore == true",
                controller.isAwaitingNetworkRestore.value
            )
            assertFalse(serviceController.shouldKeepServiceRunning())
            assertNotNull(controller.playerError.value)
        } finally {
            serviceController.release()
            controller.release()
        }
    }

    @Test
    fun `Round6 Finding8B automatic resyncLiveEdgePreservingSelection does not reset networkRenewAttempts before stable playback`() = runTest {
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

        try {
            var renewCount = 0
            val stream = sampleStream(roomId = "resync_budget", url = "https://example.com/live/rb0.m3u8", format = StreamFormat.HLS)
            controller.playStream(
                stream = stream,
                onRenewStreamResult = {
                    renewCount += 1
                    StreamRenewResult.Success(stream.copy(url = "https://example.com/live/rb$renewCount.m3u8"))
                }
            )
            val player = createdPlayers.single()

            // Consume 1st renew attempt via rapid EOF (< 15s)
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            advanceTimeBy(1_000L)
            player.emitIsPlaying(false)
            player.emitPlaybackState(Player.STATE_ENDED)
            runCurrent()
            assertEquals(1, renewCount)

            // Consume 2nd renew attempt (budget now at MAX_CONTROLLER_RENEW_ATTEMPTS = 2)
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            advanceTimeBy(1_000L)
            player.emitIsPlaying(false)
            player.emitPlaybackState(Player.STATE_ENDED)
            runCurrent()
            assertEquals(2, renewCount)

            // Trigger automatic resyncLiveEdgePreservingSelection (e.g. post-call audio-focus gain)
            // BEFORE STABLE_PLAYBACK_RESET_MS has elapsed: this calls renewer once for the resync,
            // but MUST NOT reset networkRenewAttempts back to 0!
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            advanceTimeBy(2_000L)
            controller.resyncLiveEdgePreservingSelection("test_audio_focus_gain")
            runCurrent()
            assertEquals(3, renewCount)

            // Rapid READY (2s < 15s) -> EOF immediately after automatic resync:
            // Because networkRenewAttempts was NOT reset, EOF MUST NOT trigger another renewal!
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            advanceTimeBy(2_000L)
            player.emitIsPlaying(false)
            player.emitPlaybackState(Player.STATE_ENDED)
            runCurrent()
            assertEquals(
                "Automatic resyncLiveEdgePreservingSelection MUST NOT reset networkRenewAttempts before STABLE_PLAYBACK_RESET_MS",
                3,
                renewCount
            )
            assertFalse(controller.wantsActivePlayback.value)
            assertNotNull(controller.playerError.value)
            assertEquals(Player.STATE_IDLE, player.playbackState)

            // Contrast: explicit user reload() DOES reset networkRenewAttempts!
            controller.reload()
            runCurrent()
            assertEquals(4, renewCount)
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            advanceTimeBy(1_000L)
            player.emitIsPlaying(false)
            player.emitPlaybackState(Player.STATE_ENDED)
            runCurrent()
            assertEquals("Explicit user reload() must reset retry budget", 5, renewCount)
        } finally {
            controller.release()
        }
    }

    @Test
    fun `Round8 Finding8 onHostForegrounded resumes pendingResyncAfterNetworkRestore without onNetworkRestored while pause and stopPlayback stay stopped`() = runTest {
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

        try {
            var renewCount = 0
            val stream = sampleStream(
                roomId = "r8_f8_fg",
                url = "https://example.com/live/r8_f8_initial.m3u8",
                format = StreamFormat.HLS
            )
            var nextRenewResult: StreamRenewResult = StreamRenewResult.TransientError(
                message = "网络断开",
                isNetworkError = true
            )
            controller.playStream(
                stream = stream,
                onRenewStreamResult = {
                    renewCount += 1
                    nextRenewResult
                }
            )
            val player = createdPlayers.single()
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            runCurrent()

            // Background the host, then exhaust immediate EOF retries due to transient network error
            controller.setHostForegroundState(false)
            player.emitIsPlaying(false)
            player.emitPlaybackState(Player.STATE_ENDED)
            advanceUntilIdle()

            assertEquals(2, renewCount)
            assertFalse("Exhausted transient EOF clears wantsActivePlayback", controller.wantsActivePlayback.value)
            assertTrue("Exhausted transient EOF keeps isAwaitingNetworkRestore == true", controller.isAwaitingNetworkRestore.value)
            assertEquals("网络断开", controller.playerError.value)
            assertEquals(Player.STATE_IDLE, player.playbackState)

            // 1. User brings app back to foreground WITHOUT onNetworkRestored():
            //    controller MUST open a bounded foreground recovery cycle, resolve & prepare fresh URL!
            val recoveredUrl = "https://example.com/live/r8_f8_foreground_recovered.m3u8"
            nextRenewResult = StreamRenewResult.Success(stream.copy(url = recoveredUrl))
            controller.onHostForegrounded()
            runCurrent()

            assertEquals(3, renewCount)
            assertTrue("onHostForegrounded MUST restore wantsActivePlayback", controller.wantsActivePlayback.value)
            assertFalse("onHostForegrounded MUST clear isAwaitingNetworkRestore", controller.isAwaitingNetworkRestore.value)
            assertNull("onHostForegrounded MUST clear playerError", controller.playerError.value)
            assertEquals(recoveredUrl, preparedUrls.last())
            assertTrue(player.playWhenReady)

            // Verify foreground recovery cycle remains strictly bounded (2 retries on rapid EOF without new foreground/network event)
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            advanceTimeBy(1_000L)
            nextRenewResult = StreamRenewResult.TransientError(message = "二次断网", isNetworkError = true)
            player.emitIsPlaying(false)
            player.emitPlaybackState(Player.STATE_ENDED)
            advanceUntilIdle()
            assertEquals("Foreground recovery retry budget MUST remain bounded at 2 attempts", 5, renewCount)
            assertFalse(controller.wantsActivePlayback.value)
            assertTrue(controller.isAwaitingNetworkRestore.value)

            // 2. Control A: User explicitly calls pause() while awaiting network restore ->
            //    subsequent onHostForegrounded() MUST stay paused (never auto-play)!
            controller.pause()
            assertFalse(controller.wantsActivePlayback.value)
            assertFalse(controller.isAwaitingNetworkRestore.value)
            val renewsBeforePausedFg = renewCount
            val urlsBeforePausedFg = preparedUrls.size
            controller.setHostForegroundState(false)
            nextRenewResult = StreamRenewResult.Success(stream.copy(url = "https://example.com/live/must_not_prepare_after_pause.m3u8"))
            controller.onHostForegrounded()
            runCurrent()

            assertEquals("pause() + onHostForegrounded() must NOT invoke renewer", renewsBeforePausedFg, renewCount)
            assertEquals("pause() + onHostForegrounded() must NOT prepare any URL", urlsBeforePausedFg, preparedUrls.size)
            assertFalse(controller.wantsActivePlayback.value)
            assertFalse(player.playWhenReady)

            // 3. Control B: Active playback -> user calls stopPlayback() -> onHostForegrounded() MUST stay stopped!
            controller.play()
            runCurrent()
            assertTrue(controller.wantsActivePlayback.value)
            controller.stopPlayback("user_stop")
            assertFalse(controller.wantsActivePlayback.value)
            assertFalse(controller.isAwaitingNetworkRestore.value)
            assertNull(controller.exoPlayer.value)

            val renewsBeforeStoppedFg = renewCount
            val urlsBeforeStoppedFg = preparedUrls.size
            controller.setHostForegroundState(false)
            nextRenewResult = StreamRenewResult.Success(stream.copy(url = "https://example.com/live/must_not_prepare_after_stop.m3u8"))
            controller.onHostForegrounded()
            runCurrent()

            assertEquals("stopPlayback() + onHostForegrounded() must NOT invoke renewer", renewsBeforeStoppedFg, renewCount)
            assertEquals("stopPlayback() + onHostForegrounded() must NOT prepare any URL", urlsBeforeStoppedFg, preparedUrls.size)
            assertFalse(controller.wantsActivePlayback.value)
            assertNull(controller.exoPlayer.value)
        } finally {
            controller.release()
        }
    }

    @Test
    fun `initial connect active download extends past 6s and 9s then triggers at 12s cap`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
        var renewInvocations = 0
        val controller = StreamPlayerController(
            context = ContextWrapper(null),
            callFactory = dummyCallFactory,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            exoPlayerFactory = { player.proxy },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() },
            clockMs = { testScheduler.currentTime }
        )
        val stream = sampleStream(url = "https://cdn.example/live/slow_start.flv", format = StreamFormat.FLV)
        try {
            controller.playStream(
                stream = stream,
                onRenewStream = {
                    renewInvocations += 1
                    stream.copy(url = "https://cdn.example/live/slow_start.flv?retry=$renewInvocations")
                }
            )

            // Active media bytes at 5s keep startup alive past the 6s initial timeout -> extended to 9s.
            advanceTimeBy(5_000L)
            controller.recordSimulatedNetworkBytesForTest(48 * 1024L)
            runCurrent()
            advanceTimeBy(1_000L) // t = 6,000 ms
            runCurrent()
            assertEquals(0, controller.stallRecoveryCount.value)
            assertEquals(0, renewInvocations)

            // Continued download at 8s extends past 9s to the 12s hard cap.
            advanceTimeBy(2_000L) // t = 8,000 ms
            controller.recordSimulatedNetworkBytesForTest(32 * 1024L)
            runCurrent()
            advanceTimeBy(1_000L) // t = 9,000 ms
            runCurrent()
            assertEquals(0, controller.stallRecoveryCount.value)
            assertEquals(0, renewInvocations)

            // More bytes at 11s cannot extend past the 12s hard cap.
            advanceTimeBy(2_000L) // t = 11,000 ms
            controller.recordSimulatedNetworkBytesForTest(32 * 1024L)
            runCurrent()
            advanceTimeBy(999L) // t = 11,999 ms
            runCurrent()
            assertEquals(0, controller.stallRecoveryCount.value)
            assertEquals(0, renewInvocations)

            advanceTimeBy(1L) // t = 12,000 ms
            runCurrent()
            assertEquals(1, controller.stallRecoveryCount.value)
            assertEquals(1, renewInvocations)
        } finally {
            controller.release()
        }
    }

    @Test
    fun `initial connect tiny header bytes followed by silence still triggers recovery at 6000ms`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
        var renewInvocations = 0
        val controller = StreamPlayerController(
            context = ContextWrapper(null),
            callFactory = dummyCallFactory,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            exoPlayerFactory = { player.proxy },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() },
            clockMs = { testScheduler.currentTime }
        )
        val stream = sampleStream(url = "https://cdn.example/live/tiny_header.flv", format = StreamFormat.FLV)
        try {
            controller.playStream(
                stream = stream,
                onRenewStream = {
                    renewInvocations += 1
                    stream.copy(url = "https://cdn.example/live/tiny_header.flv?retry=$renewInvocations")
                }
            )

            // Tiny 500 B header/manifest at 100 ms must not falsely extend the 6,000 ms timeout.
            advanceTimeBy(100L)
            controller.recordSimulatedNetworkBytesForTest(500L)
            runCurrent()

            advanceTimeBy(5_899L) // t = 5,999 ms
            runCurrent()
            assertEquals(0, controller.stallRecoveryCount.value)
            assertEquals(0, renewInvocations)

            advanceTimeBy(1L) // t = 6,000 ms
            runCurrent()
            assertEquals(1, controller.stallRecoveryCount.value)
            assertEquals(1, renewInvocations)
        } finally {
            controller.release()
        }
    }

    @Test
    fun `initial connect early large burst followed by 5s silence still triggers recovery at 6000ms`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
        var renewInvocations = 0
        val controller = StreamPlayerController(
            context = ContextWrapper(null),
            callFactory = dummyCallFactory,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            exoPlayerFactory = { player.proxy },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() },
            clockMs = { testScheduler.currentTime }
        )
        val stream = sampleStream(url = "https://cdn.example/live/early_burst.flv", format = StreamFormat.FLV)
        try {
            controller.playStream(
                stream = stream,
                onRenewStream = {
                    renewInvocations += 1
                    stream.copy(url = "https://cdn.example/live/early_burst.flv?retry=$renewInvocations")
                }
            )

            // Large early burst at 1,000 ms followed by 5 s of silence is stale by 6,000 ms.
            advanceTimeBy(1_000L)
            controller.recordSimulatedNetworkBytesForTest(64 * 1024L)
            runCurrent()

            advanceTimeBy(4_999L) // t = 5,999 ms
            runCurrent()
            assertEquals(0, controller.stallRecoveryCount.value)
            assertEquals(0, renewInvocations)

            advanceTimeBy(1L) // t = 6,000 ms
            runCurrent()
            assertEquals(1, controller.stallRecoveryCount.value)
            assertEquals(1, renewInvocations)
        } finally {
            controller.release()
        }
    }

    @Test
    fun `initial connect HLS playlist load grants one-shot grace to 9000ms and ignores repeated empty reloads`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
        var renewInvocations = 0
        val controller = StreamPlayerController(
            context = ContextWrapper(null),
            callFactory = dummyCallFactory,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            exoPlayerFactory = { player.proxy },
            mediaSourceBuilder = { _, _ -> fakeMediaSource() },
            clockMs = { testScheduler.currentTime }
        )
        val stream = sampleStream(url = "https://cdn.example/live/cold_hls.m3u8", format = StreamFormat.HLS)
        try {
            controller.playStream(
                stream = stream,
                onRenewStream = {
                    renewInvocations += 1
                    stream.copy(url = "https://cdn.example/live/cold_hls.m3u8?retry=$renewInvocations")
                }
            )
            val hlsListener = controller.hlsLoadListener()!!

            // Playlist arrives at 5,000 ms -> grants one-shot grace past 6,000 ms to 9,000 ms.
            advanceTimeBy(5_000L)
            emitHlsMediaLoadCompleted(
                listener = hlsListener,
                bytesLoaded = 2_000L,
                mediaStartTimeMs = C.TIME_UNSET,
                mediaEndTimeMs = C.TIME_UNSET,
                dataType = C.DATA_TYPE_MANIFEST
            )
            runCurrent()

            advanceTimeBy(1_000L) // t = 6,000 ms
            runCurrent()
            assertEquals(0, controller.stallRecoveryCount.value)
            assertEquals(0, renewInvocations)

            // Another playlist reload at 8,000 ms with zero media bytes must NOT extend again to 12,000 ms.
            advanceTimeBy(2_000L) // t = 8,000 ms
            controller.recordSimulatedPlaylistLoadedForTest()
            runCurrent()

            advanceTimeBy(999L) // t = 8,999 ms
            runCurrent()
            assertEquals(0, controller.stallRecoveryCount.value)
            assertEquals(0, renewInvocations)

            advanceTimeBy(1L) // t = 9,000 ms
            runCurrent()
            assertEquals(1, controller.stallRecoveryCount.value)
            assertEquals(1, renewInvocations)
        } finally {
            controller.release()
        }
    }

    @Test
    fun longRunningFlvRefreshesAfterRepeatedShortStallsAndUsesOnlyNewCompatibleAddresses() {
        checkLongFlvBurst(BurstResult.NEW)
        checkLongFlvBurst(BurstResult.REUSED)
        checkLongFlvBurst(BurstResult.REORDERED)
        checkLongFlvBurst(BurstResult.EXPIRED)
        checkLongFlvBurst(BurstResult.OTHER_CODEC)
        checkLongFlvBurst(BurstResult.HLS)
    }

    @Test
    fun longRunningFlvLeavesRecoveredBackgroundSplicingAndRecordingSourcesAlone() {
        checkLongFlvBurst(BurstResult.RECOVERED)
        checkLongFlvBurst(BurstResult.BACKGROUND)
        checkLongFlvBurst(BurstResult.SPLICING)
        checkLongFlvBurst(BurstResult.RECORDING)
    }

    private enum class BurstResult {
        NEW, REUSED, REORDERED, EXPIRED, OTHER_CODEC, HLS, RECOVERED, BACKGROUND, SPLICING, RECORDING
    }

    private fun checkLongFlvBurst(outcome: BurstResult) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val player = FakeExoPlayerHandle(DecodeMode.HARDWARE_DEFAULT)
        val prepared = mutableListOf<StreamCandidateUrl>()
        val calls = mutableListOf<Request>()
        val controller = StreamPlayerController(
            ContextWrapper(null), if (outcome == BurstResult.REORDERED) rejectFirstRequest(calls) else dummyCallFactory,
            dispatcher, dispatcher,
            exoPlayerFactory = { player.proxy },
            mediaSourceBuilder = { _, candidate -> prepared += candidate; fakeMediaSource() },
            clockMs = { testScheduler.currentTime }
        )
        val initial = sampleStream(url = "https://one.example/live.flv?old")
        val backup = StreamCandidateUrl(StreamLine("two", "Two"), "https://two.example/live.flv?old", StreamFormat.FLV)
        val stream = initial.copy(lines = initial.lines + backup.line, candidateUrls = listOf(backup))
        val fresh = backup.copy(
            line = if (outcome == BurstResult.OTHER_CODEC) backup.line.copy(videoCodec = "hevc") else backup.line,
            url = when (outcome) {
                BurstResult.REUSED -> backup.url
                BurstResult.EXPIRED -> "https://two.example/live.flv?expires=1"
                else -> "https://two.example/live.flv?fresh"
            },
            headers = mapOf("X-Line" to "new"),
            format = if (outcome == BurstResult.HLS) StreamFormat.HLS else StreamFormat.FLV
        )
        val pending = CompletableDeferred<PlayableStream>()
        var lookups = 0
        fun ready() {
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            controller.onVideoFrameRendered()
            runCurrent()
        }
        fun rebuffer() {
            player.emitIsPlaying(false)
            player.emitPlaybackState(Player.STATE_BUFFERING)
            runCurrent()
            controller.recordSimulatedNetworkBytesForTest(64 * 1024L)
        }
        try {
            controller.playStream(stream, onRenewStream = { lookups++; pending.await() })
            player.emitPlaybackState(Player.STATE_READY)
            player.emitIsPlaying(true)
            advanceTimeBy(60_000)
            controller.onVideoFrameRendered()
            repeat(2) {
                rebuffer()
                advanceTimeBy(1_500)
                ready()
                advanceTimeBy(1_000)
            }
            rebuffer()
            advanceTimeBy(1_199)
            runCurrent()
            assertEquals(outcome.name, 0, lookups)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(outcome.name, 1, lookups)
            assertEquals(1, prepared.size)
            when (outcome) {
                BurstResult.RECORDING -> controller.onRecordingChanged(true)
                BurstResult.BACKGROUND -> controller.setHostForegroundState(false)
                BurstResult.SPLICING -> controller.flvInPlaceRecoveryActive.set(true)
                BurstResult.RECOVERED -> ready()
                else -> Unit
            }
            val renewedUrl = "https://one.example/live.flv?fresh"
            val resolved = if (outcome == BurstResult.REORDERED) {
                stream.copy(
                    currentLine = backup.line, url = backup.url,
                    candidateUrls = listOf(StreamCandidateUrl(initial.currentLine, renewedUrl, StreamFormat.FLV))
                )
            } else stream.copy(url = renewedUrl, candidateUrls = listOf(fresh))
            pending.complete(resolved)
            runCurrent()
            if (outcome == BurstResult.NEW) {
                assertEquals(2, prepared.size)
                assertEquals(fresh.url, prepared.last().url)
                assertEquals("new", prepared.last().headers["X-Line"])
                assertEquals(1, controller.stallRecoveryCount.value)
            } else {
                assertEquals(outcome.name, 1, prepared.size)
                assertEquals(outcome.name, 0, controller.stallRecoveryCount.value)
                if (outcome == BurstResult.RECOVERED) {
                    rebuffer()
                    advanceTimeBy(1_500)
                    assertEquals(1, lookups)
                    assertEquals(1, prepared.size)
                }
                if (outcome in listOf(BurstResult.REUSED, BurstResult.REORDERED, BurstResult.EXPIRED)) {
                    advanceTimeBy(3_299)
                    runCurrent()
                    assertEquals(1, prepared.size)
                    advanceTimeBy(1)
                    runCurrent()
                    assertEquals(2, prepared.size)
                    assertEquals(1, lookups)
                    assertEquals(renewedUrl, prepared.last().url)
                    if (outcome == BurstResult.REORDERED) {
                        openControllerSource(controller.buildFlvDataSourceFactory(
                            resolved, prepared.last(), controller.currentPlaybackGeneration, controller.currentMediaSourceGeneration
                        ))
                        assertEquals(listOf(renewedUrl, backup.url), calls.map { it.url.toString() })
                    }
                }
            }
        } finally {
            controller.release()
        }
    }

    @Test
    fun controllerFactoryKeepsLineHeadersPrivateAndRecordsTheActivatedBackupDeadline() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val expiry = System.currentTimeMillis() / 1_000L + 600L
        val base = sampleStream(url = "https://a.example/live.flv?expires=$expiry", expiresAtEpochSec = expiry)
        val a = StreamCandidateUrl(base.currentLine, base.url, StreamFormat.FLV, headers = mapOf("X-A" to "a"))
        val b = StreamCandidateUrl(
            StreamLine("two", "Two"), "https://b.example/live.flv?expires=${expiry + 300L}",
            StreamFormat.FLV, headers = mapOf("X-B" to "b")
        )
        val stream = base.copy(
            lines = base.lines + b.line, candidateUrls = listOf(a, b), headers = mapOf("X-Common" to "common")
        )
        val calls = mutableListOf<Request>()
        val client = rejectFirstRequest(calls)
        lateinit var factory: SeamlessFlvRenewalDataSource.Factory
        lateinit var controller: StreamPlayerController
        controller = StreamPlayerController(
            ContextWrapper(null), client, dispatcher, dispatcher,
            exoPlayerFactory = { FakeExoPlayerHandle(it).proxy },
            mediaSourceBuilder = { original, candidate ->
                factory = controller.buildFlvDataSourceFactory(
                    original, candidate, controller.currentPlaybackGeneration, controller.currentMediaSourceGeneration
                )
                fakeMediaSource()
            },
            clockMs = { testScheduler.currentTime }
        )
        try {
            controller.playStream(stream)
            openControllerSource(factory)
            runCurrent()
            assertEquals(listOf(a.url, b.url), calls.map { it.url.toString() })
            assertEquals("a", calls.first().header("X-A"))
            assertNull(calls.last().header("X-A"))
            assertEquals("b", calls.last().header("X-B"))
            assertTrue(calls.all { it.header("X-Common") == "common" && it.header("X-Spec") == "shared" })
            val room = LiveRoom(stream.platform, stream.roomId, title = "Test", streamerName = "Test")
            val recording = controller.recordingSource(room, stream)
            assertEquals(b.url, recording.url)
            assertEquals(expiry + 300L, recording.expiresAtEpochSec)
        } finally {
            controller.release()
        }
    }

    private fun rejectFirstRequest(calls: MutableList<Request>) =
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            calls += request
            Response.Builder().protocol(Protocol.HTTP_1_1).request(request)
                .code(if (calls.size == 1) 503 else 200)
                .message("test").body(ByteArray(0).toResponseBody()).build()
        }.build()

    private fun openControllerSource(factory: SeamlessFlvRenewalDataSource.Factory) {
        val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe
        val spec = unsafe.allocateInstance(DataSpec::class.java) as DataSpec
        val field = DataSpec::class.java.getDeclaredField("httpRequestHeaders")
        unsafe.putObject(spec, unsafe.objectFieldOffset(field), mapOf("X-Spec" to "shared"))
        val source = factory.createDataSource()
        try {
            source.open(spec)
        } finally {
            source.close()
        }
    }
}
