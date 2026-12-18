package io.github.kasuganobot.stream.recorder

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import io.github.kasuganobot.stream.core.log.AppLog
import io.github.kasuganobot.stream.core.log.LogSanitizer
import io.github.kasuganobot.stream.core.media.HlsPlaylistParser
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.model.RecordedVideoItem
import io.github.kasuganobot.stream.core.model.RecordingState
import io.github.kasuganobot.stream.core.model.StreamFormat
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.network.readUtf8Limited
import io.github.kasuganobot.stream.core.network.runCatchingCancellable
import io.github.kasuganobot.stream.core.platform.FlvTapAttachment
import io.github.kasuganobot.stream.core.platform.FlvTapBootstrap
import io.github.kasuganobot.stream.core.platform.HlsTapAttachment
import io.github.kasuganobot.stream.core.platform.HlsTappedSegment
import io.github.kasuganobot.stream.core.platform.LiveStreamTapProvider
import io.github.kasuganobot.stream.core.platform.LiveStreamTapSubscription
import io.github.kasuganobot.stream.player.FlvConstants
import io.github.kasuganobot.stream.player.FlvDemuxer
import io.github.kasuganobot.stream.player.FlvTagSplicer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

/**
 * Abstraction over crash-safe recording destinations (`MediaStore.Video.Media` with automatic
 * fallback to `context.getExternalFilesDir(Environment.DIRECTORY_MOVIES)`).
 */
internal interface RecordingOutputSink {
    val fileName: String
    val uriString: String
    val filePath: String
    val outputStream: OutputStream
    fun finalizeSink(sizeBytes: Long, durationSec: Long)
    fun discardSink()
}

internal fun interface RecordingOutputSinkFactory {
    fun create(fileName: String, mimeType: String): RecordingOutputSink
}

/**
 * Crash-safe live stream recorder supporting both:
 * 1. **HTTP-FLV** — including seamless [FlvTagSplicer] keyframe splicing across Douyu `expiresAtEpochSec`
 *    renewals so recordings continue past 5+ minutes without interruption or duplicate FLV headers.
 * 2. **HLS (`.m3u8`)** — polling Multivariant/Media playlists, resolving relative segment URLs and
 *    `#EXT-X-MAP` initialization segments, deduplicating sequence numbers, and writing continuous `.ts` / `.mp4`.
 */
@kotlin.OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class LiveStreamRecorder private constructor(
    private val context: Context?,
    private val callFactory: Call.Factory,
    private val customSinkFactory: RecordingOutputSinkFactory?,
    private val tapProvider: LiveStreamTapProvider?
) {
    constructor(
        context: Context,
        callFactory: Call.Factory = NetworkClientFactory.streamCallFactory,
        tapProvider: LiveStreamTapProvider? = null
    ) : this(
        context = context.applicationContext,
        callFactory = callFactory,
        customSinkFactory = null,
        tapProvider = tapProvider
    )

    internal constructor(
        callFactory: Call.Factory,
        sinkFactory: RecordingOutputSinkFactory,
        tapProvider: LiveStreamTapProvider? = null
    ) : this(
        context = null,
        callFactory = callFactory,
        customSinkFactory = sinkFactory,
        tapProvider = tapProvider
    )

    private val recorderScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<RecordingState>(RecordingState.Idle)
    val state: StateFlow<RecordingState> = _state.asStateFlow()

    @Volatile
    private var activeSession: ActiveRecordingSession? = null

    @Volatile
    private var lastStoppingSession: ActiveRecordingSession? = null

    @Volatile
    private var lastCompletedSessionId: String? = null

    val isRecording: Boolean
        get() = activeSession != null

    /** Unique ID of the currently active recording session, or `null` when idle. */
    val activeSessionId: String?
        get() = activeSession?.sessionId

    /** Unique ID of the active or most recently completed (`Saved` / `Failed`) recording session. */
    val currentOrLastSessionId: String?
        get() = activeSession?.sessionId ?: lastCompletedSessionId

    internal val activeBytesWritten: Long
        get() = activeSession?.bytesWritten?.get() ?: 0L

    fun startRecording(
        room: LiveRoom,
        stream: PlayableStream,
        streamRenewer: (suspend () -> PlayableStream?)? = null
    ) {
        if (activeSession != null) return
        lastStoppingSession = null

        val startedAtMs = System.currentTimeMillis()
        val isHls = isHlsStream(stream)
        val baseStem = buildFileStem(room, startedAtMs)

        val flvTapQueue = if (!isHls && tapProvider != null) FlvTapEventQueue() else null
        val flvAttachment = if (flvTapQueue != null) {
            tapProvider?.attachFlvTap(room, stream, flvTapQueue)
        } else {
            null
        }

        val hlsTapQueue = if (isHls && tapProvider != null) HlsTapEventQueue() else null
        val hlsAttachment = if (hlsTapQueue != null) {
            tapProvider?.attachHlsTap(room, stream, hlsTapQueue)
        } else {
            null
        }

        val knownInitialFmp4 = hlsAttachment?.initialBootstrap?.let { boot ->
            !boot.hasIncompatibleExternalAudio && (boot.usesFmp4InitMap || boot.initMapBytes != null)
        } == true
        val initialExt = when {
            !isHls -> "flv"
            knownInitialFmp4 -> "mp4"
            else -> "ts"
        }
        val initialFileName = "$baseStem.$initialExt"

        val session = ActiveRecordingSession(
            room = room,
            initialStream = stream,
            streamRenewer = streamRenewer,
            baseStem = baseStem,
            initialFileName = initialFileName,
            startedAtMs = startedAtMs,
            initialFlvTapQueue = flvTapQueue,
            initialFlvAttachment = flvAttachment,
            initialHlsTapQueue = hlsTapQueue,
            initialHlsAttachment = hlsAttachment
        )
        session.activeTapSubscription = flvAttachment?.subscription ?: hlsAttachment?.subscription
        activeSession = session
        _state.value = RecordingState.Recording(
            fileName = initialFileName,
            startedAtMs = startedAtMs,
            bytesWritten = 0L,
            durationSec = 0L
        )
        AppLog.i(
            LOG_TAG,
            "Recording started: session=${session.sessionId} room=${room.platform.id}/${room.roomId} format=${if (isHls) "HLS" else "FLV"} sharedTap=${session.activeTapSubscription != null}"
        )

        // 1-second reactive progress ticker updating bytesWritten & durationSec via monotonic clock
        session.tickerJob = recorderScope.launch {
            while (isActive && !session.stopRequested.get()) {
                delay(1_000L)
                if (session.stopRequested.get()) break
                val elapsedSec = ((recorderMonotonicMs() - session.startedMonoMs) / 1_000L).coerceAtLeast(0L)
                _state.value = RecordingState.Recording(
                    fileName = session.currentFileName,
                    startedAtMs = startedAtMs,
                    bytesWritten = session.bytesWritten.get(),
                    durationSec = elapsedSec
                )
            }
        }

        // Main network/tap -> disk recording worker
        session.workerJob = recorderScope.launch {
            try {
                if (isHls) {
                    recordHlsUnifiedLoop(session)
                } else if (tapProvider != null) {
                    recordSharedTapFlvLoop(session)
                } else {
                    recordStandaloneFlvLoop(session)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Exception) {
                if (!session.stopRequested.get()) {
                    session.failureReason = t.localizedMessage ?: "录制流中断"
                    AppLog.e(
                        LOG_TAG,
                        "Recording failed: session=${session.sessionId} room=${session.room.platform.id}/${session.room.roomId} err=${LogSanitizer.sanitize(session.failureReason.orEmpty())}",
                        t
                    )
                }
            } finally {
                finalizeSession(session)
            }
        }
    }

    /**
     * Signals the active recording session to stop immediately without blocking the caller thread.
     *
     * Must be invoked before `playerController.stop()` when closing a live room so the recorder
     * knows playback teardown is intentional and never triggers a standalone fallback HTTP pull.
     */
    fun prepareStop() {
        val session = activeSession ?: return
        lastStoppingSession = session
        session.requestStop()
    }

    /**
     * Stops the active recording immediately, flushes and syncs buffered bytes to `MediaStore` / disk,
     * transitions [state] to [RecordingState.Saved], and returns the completed [RecordedVideoItem].
     */
    fun stopRecording(): RecordedVideoItem? {
        val session = activeSession ?: lastStoppingSession
        if (session == null) {
            return (_state.value as? RecordingState.Saved)?.item
        }
        session.requestStop()
        session.doneLatch.await(4, TimeUnit.SECONDS)
        if (lastStoppingSession === session) {
            lastStoppingSession = null
        }
        return session.savedItem ?: (_state.value as? RecordingState.Saved)?.item
    }

    /**
     * Resets terminal [RecordingState.Saved] / [RecordingState.Failed] back to [RecordingState.Idle]
     * when no recording is active.
     *
     * When [expectedSessionId] is provided, the reset is ignored if another recording session has
     * started or completed since [expectedSessionId] finished.
     */
    @JvmOverloads
    fun resetState(expectedSessionId: String? = null) {
        if (activeSession != null) return
        if (expectedSessionId != null) {
            val currentId = (_state.value as? RecordingState.Saved)?.item?.id ?: lastCompletedSessionId
            if (currentId != expectedSessionId) return
        }
        lastStoppingSession = null
        lastCompletedSessionId = null
        _state.value = RecordingState.Idle
    }

    fun release() {
        stopRecording()
        recorderScope.cancel()
    }

    private suspend fun recordSharedTapFlvLoop(session: ActiveRecordingSession) {
        val provider = tapProvider ?: return recordStandaloneFlvLoop(session)
        val fileName = "${session.baseStem}.flv"
        session.currentFileName = fileName
        val sink = createOutputSink(fileName = fileName, mimeType = "video/x-flv")
        session.sink = sink

        val countingWriter = PeriodicFlushCountingStream(
            delegate = BufferedOutputStream(sink.outputStream, 64 * 1024),
            bytesCounter = session.bytesWritten
        )
        session.countingStream = countingWriter

        val muxer = FlvRecordingMuxer()
        var currentStream = session.initialStream
        var tapQueue = session.currentFlvTapQueue ?: FlvTapEventQueue().also { session.currentFlvTapQueue = it }
        var tapAttachment = session.initialFlvAttachment
        if (tapAttachment != null) {
            muxer.onBootstrap(tapAttachment.initialBootstrap)
        }

        val standaloneEvents = Channel<FlvTapEvent>(capacity = 128)
        val standaloneSeedGen = AtomicLong(0L)
        var standaloneBridge: StandaloneFlvBridgeHandle? = null
        var lastTapMediaAtMs = recorderMonotonicMs()
        var detachedSinceMs = if (tapAttachment == null) recorderMonotonicMs() else 0L
        var pendingTapBootstrap: FlvTapBootstrap? = null
        var pendingTapHeader: FlvTapEvent.FlvHeader? = null
        var pendingTapScriptTag: FlvTapEvent.Tag? = null
        var pendingTapVideoSeqTag: FlvTapEvent.Tag? = null
        var pendingTapAudioSeqTag: FlvTapEvent.Tag? = null

        fun clearPendingTapControlState() {
            pendingTapBootstrap = null
            pendingTapHeader = null
            pendingTapScriptTag = null
            pendingTapVideoSeqTag = null
            pendingTapAudioSeqTag = null
        }

        fun stopStandaloneBridge(logHandover: Boolean = false) {
            val active = standaloneBridge
            if (active != null) {
                standaloneBridge = null
                session.standalonePullJob = null
                active.cancelAndClose()
                quietly { countingWriter.flush() }
                if (logHandover && !session.stopRequested.get()) {
                    AppLog.i(
                        LOG_TAG,
                        "Closed standalone FLV bridge and resumed shared tap: session=${session.sessionId}"
                    )
                }
            }
            while (standaloneEvents.tryReceive().isSuccess) {
                // Discard stale standalone tags after player tap takes over
            }
        }

        fun applyTapEventToMuxer(ev: FlvTapEvent) {
            when (ev) {
                is FlvTapEvent.SourceReset -> {
                    muxer.onBootstrap(ev.bootstrap)
                }

                is FlvTapEvent.FlvHeader -> {
                    muxer.onFlvHeader(ev.sourceGeneration, ev.headerBytes)
                }

                is FlvTapEvent.Tag -> {
                    muxer.onFlvTag(
                        sourceGeneration = ev.sourceGeneration,
                        raw = ev.raw,
                        type = ev.type,
                        timestampMs = ev.timestampMs,
                        ptsMs = ev.ptsMs,
                        isKeyframe = ev.isKeyframe,
                        isSequenceHeader = ev.isSequenceHeader,
                        out = countingWriter
                    )
                    countingWriter.maybePeriodicFlush()
                }

                is FlvTapEvent.TapDetached -> Unit
            }
        }

        fun stopStandaloneBridgeAndReplayPendingTapControl() {
            stopStandaloneBridge(logHandover = true)
            pendingTapBootstrap?.let { muxer.onBootstrap(it) }
            pendingTapHeader?.let { muxer.onFlvHeader(it.sourceGeneration, it.headerBytes) }
            pendingTapScriptTag?.let { applyTapEventToMuxer(it) }
            pendingTapVideoSeqTag?.let { applyTapEventToMuxer(it) }
            pendingTapAudioSeqTag?.let { applyTapEventToMuxer(it) }
            clearPendingTapControlState()
        }

        try {
            while (!session.stopRequested.get()) {
                val now = recorderMonotonicMs()
                val attached = tapAttachment != null &&
                    tapAttachment.subscription.isAttached &&
                    !tapQueue.detached.get()
                val playerActivelyStreaming = provider.isActivelyStreamingForTap(session.room, currentStream)

                // Re-attach immediately if previously detached and playback resumed
                if (!attached && playerActivelyStreaming && !session.stopRequested.get()) {
                    val freshQueue = FlvTapEventQueue()
                    val reattached = provider.attachFlvTap(session.room, currentStream, freshQueue)
                    if (reattached != null) {
                        quietly { tapAttachment?.subscription?.close() }
                        session.currentFlvTapQueue = freshQueue
                        session.activeTapSubscription = reattached.subscription
                        tapQueue = freshQueue
                        tapAttachment = reattached
                        detachedSinceMs = 0L
                        lastTapMediaAtMs = recorderMonotonicMs()
                        stopStandaloneBridge(logHandover = true)
                        clearPendingTapControlState()
                        muxer.onBootstrap(reattached.initialBootstrap)
                    }
                }

                // Drain all queued player tap events
                if (tapQueue.consumeOverflowDropped()) {
                    AppLog.w(
                        LOG_TAG,
                        "FLV tap queue overflow drop: session=${session.sessionId} (resyncing at next keyframe)"
                    )
                    if (standaloneBridge == null) {
                        muxer.onOverflowDrop()
                    }
                }
                while (!session.stopRequested.get()) {
                    val ev = tapQueue.channel.tryReceive().getOrNull() ?: break
                    tapQueue.onEventConsumed(ev)
                    when (ev) {
                        is FlvTapEvent.SourceReset -> {
                            detachedSinceMs = 0L
                            lastTapMediaAtMs = recorderMonotonicMs()
                            if (standaloneBridge == null) {
                                clearPendingTapControlState()
                                muxer.onBootstrap(ev.bootstrap)
                            } else {
                                clearPendingTapControlState()
                                pendingTapBootstrap = ev.bootstrap
                            }
                        }

                        is FlvTapEvent.FlvHeader -> {
                            if (standaloneBridge == null) {
                                muxer.onFlvHeader(ev.sourceGeneration, ev.headerBytes)
                            } else {
                                pendingTapHeader = ev
                            }
                        }

                        is FlvTapEvent.Tag -> {
                            val isControl = ev.isSequenceHeader || ev.type == FlvConstants.TAG_SCRIPT
                            if (!isControl) {
                                lastTapMediaAtMs = recorderMonotonicMs()
                                if (standaloneBridge != null) {
                                    stopStandaloneBridgeAndReplayPendingTapControl()
                                }
                                applyTapEventToMuxer(ev)
                            } else if (standaloneBridge == null) {
                                applyTapEventToMuxer(ev)
                            } else {
                                when {
                                    ev.type == FlvConstants.TAG_SCRIPT ->
                                        pendingTapScriptTag = ev
                                    ev.type == FlvConstants.TAG_VIDEO && ev.isSequenceHeader ->
                                        pendingTapVideoSeqTag = ev
                                    ev.type == FlvConstants.TAG_AUDIO && ev.isSequenceHeader ->
                                        pendingTapAudioSeqTag = ev
                                }
                            }
                        }

                        is FlvTapEvent.TapDetached -> {
                            if (detachedSinceMs == 0L) {
                                detachedSinceMs = recorderMonotonicMs()
                            }
                        }
                    }
                }

                if (session.stopRequested.get()) break

                val isCurrentlyAttached = tapAttachment != null &&
                    tapAttachment.subscription.isAttached &&
                    !tapQueue.detached.get()
                if (!isCurrentlyAttached && detachedSinceMs == 0L) {
                    detachedSinceMs = now
                }

                val activelyStreamingNow = provider.isActivelyStreamingForTap(session.room, currentStream)
                val nowMono = recorderMonotonicMs()
                val idleMs = (nowMono - lastTapMediaAtMs).coerceAtLeast(0L)
                val shouldRunStandalone = when {
                    session.stopRequested.get() -> false
                    isCurrentlyAttached -> !activelyStreamingNow && idleMs >= FLV_PAUSE_FALLBACK_IDLE_MS
                    else -> {
                        val detachedElapsed = (nowMono - detachedSinceMs).coerceAtLeast(0L)
                        detachedElapsed >= TAP_DETACH_FALLBACK_GRACE_MS
                    }
                }

                if (shouldRunStandalone && standaloneBridge == null && !session.stopRequested.get()) {
                    AppLog.i(
                        LOG_TAG,
                        "Switching FLV recording to standalone HTTP bridge: session=${session.sessionId} attached=$isCurrentlyAttached idleMs=$idleMs"
                    )
                    val bridgeHandle = launchStandaloneFlvBridge(
                        session = session,
                        initialStream = currentStream,
                        generationAllocator = standaloneSeedGen,
                        outEvents = standaloneEvents,
                        onStreamUpdated = { updated -> currentStream = updated }
                    )
                    standaloneBridge = bridgeHandle
                    session.standalonePullJob = bridgeHandle.job
                } else if (!shouldRunStandalone && standaloneBridge != null && isCurrentlyAttached && activelyStreamingNow) {
                    stopStandaloneBridgeAndReplayPendingTapControl()
                }

                if (standaloneBridge != null) {
                    var processedStandalone = false
                    while (!session.stopRequested.get()) {
                        if (tapQueue.lastMediaArrivalAtMs.get() > lastTapMediaAtMs &&
                            provider.isActivelyStreamingForTap(session.room, currentStream)
                        ) {
                            break
                        }
                        val stEv = standaloneEvents.tryReceive().getOrNull() ?: break
                        processedStandalone = true
                        applyTapEventToMuxer(stEv)
                    }
                    if (!session.stopRequested.get() && !processedStandalone) {
                        if (standaloneBridge?.job?.isCompleted == true && !isCurrentlyAttached) {
                            // Unrecoverable standalone EOF while player is also detached
                            while (true) {
                                val rem = standaloneEvents.tryReceive().getOrNull() ?: break
                                applyTapEventToMuxer(rem)
                            }
                            break
                        }
                        awaitSleepOrStop(session, 40L)
                    }
                } else {
                    val waitMs = if (!isCurrentlyAttached) 50L else 200L
                    val nextEv = withTimeoutOrNull(waitMs) {
                        tapQueue.channel.receive()
                    }
                    if (nextEv != null) {
                        tapQueue.onEventConsumed(nextEv)
                        if (!session.stopRequested.get() || nextEv is FlvTapEvent.Tag || nextEv is FlvTapEvent.FlvHeader || nextEv is FlvTapEvent.SourceReset) {
                            when (nextEv) {
                                is FlvTapEvent.TapDetached -> {
                                    if (detachedSinceMs == 0L) detachedSinceMs = recorderMonotonicMs()
                                }

                                else -> {
                                    if (nextEv is FlvTapEvent.Tag &&
                                        !nextEv.isSequenceHeader &&
                                        nextEv.type != FlvConstants.TAG_SCRIPT
                                    ) {
                                        lastTapMediaAtMs = recorderMonotonicMs()
                                    }
                                    applyTapEventToMuxer(nextEv)
                                }
                            }
                        }
                    }
                }
            }

            // Lossless final drain of any tap tags queued prior to prepareStop()/stopRecording()
            if (standaloneBridge == null) {
                while (true) {
                    val rem = tapQueue.channel.tryReceive().getOrNull() ?: break
                    tapQueue.onEventConsumed(rem)
                    if (rem !is FlvTapEvent.TapDetached) {
                        applyTapEventToMuxer(rem)
                    }
                }
            }
        } finally {
            stopStandaloneBridge()
            quietly { tapAttachment?.subscription?.close() }
            quietly { countingWriter.flush() }
        }
    }

    private class StandaloneFlvBridgeHandle(private val session: ActiveRecordingSession) {
        val aborted = AtomicBoolean(false)
        private val activeConnRef = AtomicReference<OpenedFlvConnection?>(null)

        @Volatile
        var job: Job? = null

        fun setConnection(conn: OpenedFlvConnection?) {
            val prev = activeConnRef.getAndSet(conn)
            if (prev != null && prev !== conn) {
                prev.closeQuietly(session)
            }
            if (aborted.get() && conn != null) {
                activeConnRef.compareAndSet(conn, null)
                conn.closeQuietly(session)
            }
        }

        fun cancelAndClose() {
            if (aborted.compareAndSet(false, true)) {
                activeConnRef.getAndSet(null)?.closeQuietly(session)
                job?.cancel()
            }
        }
    }

    private fun launchStandaloneFlvBridge(
        session: ActiveRecordingSession,
        initialStream: PlayableStream,
        generationAllocator: AtomicLong,
        outEvents: Channel<FlvTapEvent>,
        onStreamUpdated: (PlayableStream) -> Unit
    ): StandaloneFlvBridgeHandle {
        val handle = StandaloneFlvBridgeHandle(session)
        handle.job = recorderScope.launch {
            var currentGen = generationAllocator.decrementAndGet()
            var demuxer = FlvDemuxer()
            var headerSent = false
            try {
                pullStandaloneFlvStream(
                    session = session,
                    initialStream = initialStream,
                    isAborted = { handle.aborted.get() },
                    onConnectionChanged = { handle.setConnection(it) },
                    onStreamUpdated = onStreamUpdated,
                    onContinuationSegment = {
                        currentGen = generationAllocator.decrementAndGet()
                        demuxer = FlvDemuxer()
                        headerSent = false
                    },
                    onChunkRead = { buf, len ->
                        demuxer.push(buf, 0, len)
                        if (!headerSent && demuxer.skipHeader()) {
                            headerSent = true
                            if (demuxer.headerBytes.isNotEmpty()) {
                                outEvents.send(FlvTapEvent.FlvHeader(currentGen, demuxer.headerBytes))
                            }
                        }
                        while (isActive && !handle.aborted.get() && !session.stopRequested.get()) {
                            val tag = demuxer.nextTag() ?: break
                            outEvents.send(
                                FlvTapEvent.Tag(
                                    sourceGeneration = currentGen,
                                    raw = tag.raw,
                                    type = tag.type,
                                    timestampMs = tag.timestampMs,
                                    ptsMs = tag.ptsMs,
                                    isKeyframe = tag.isKeyframe,
                                    isSequenceHeader = tag.isSequenceHeader,
                                    accountedBytes = 0
                                )
                            )
                        }
                    }
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (!handle.aborted.get() && !session.stopRequested.get()) {
                    AppLog.w(
                        LOG_TAG,
                        "Standalone FLV bridge ended: session=${session.sessionId} err=${LogSanitizer.sanitize(e.message.orEmpty())}"
                    )
                }
            } finally {
                handle.setConnection(null)
            }
        }
        return handle
    }

    private suspend fun recordStandaloneFlvLoop(session: ActiveRecordingSession) {
        val fileName = "${session.baseStem}.flv"
        session.currentFileName = fileName
        val sink = createOutputSink(fileName = fileName, mimeType = "video/x-flv")
        session.sink = sink

        val countingWriter = PeriodicFlushCountingStream(
            delegate = BufferedOutputStream(sink.outputStream, 64 * 1024),
            bytesCounter = session.bytesWritten
        )
        session.countingStream = countingWriter

        val splicer = FlvTagSplicer(enableAvSync = false)
        try {
            pullStandaloneFlvStream(
                session = session,
                initialStream = session.initialStream,
                onContinuationSegment = { splicer.beginContinuationSegment() },
                onChunkRead = { buf, len ->
                    splicer.processChunk(buf, 0, len, countingWriter)
                    countingWriter.maybePeriodicFlush()
                }
            )
        } finally {
            quietly { splicer.flushPendingHeader(countingWriter) }
            quietly { countingWriter.flush() }
        }
    }

    /**
     * Unified HTTP-FLV pull, proactive pre-expiry prefetch, multi-CDN candidate failover, and
     * `streamRenewer` reconnect engine shared by [launchStandaloneFlvBridge] and [recordStandaloneFlvLoop].
     */
    private suspend fun pullStandaloneFlvStream(
        session: ActiveRecordingSession,
        initialStream: PlayableStream,
        isAborted: () -> Boolean = { false },
        onConnectionChanged: (OpenedFlvConnection?) -> Unit = {},
        onStreamUpdated: (PlayableStream) -> Unit = {},
        onContinuationSegment: () -> Unit,
        onChunkRead: suspend (ByteArray, Int) -> Unit
    ) {
        val scratch = ByteArray(32 * 1024)
        var currentStream = initialStream
        var opened: OpenedFlvConnection? = null
        var prefetchJob: Deferred<OpenedFlvConnection?>? = null
        var renewFailures = 0

        suspend fun shouldStop(): Boolean =
            !coroutineContext.isActive || isAborted() || session.stopRequested.get()

        try {
            opened = openFlvCandidate(session, currentStream, startIndex = 0)
            onConnectionChanged(opened)

            while (!shouldStop()) {
                val activeConn = opened ?: break
                if (session.streamRenewer != null && prefetchJob == null) {
                    val triggerAtWallMs = computeRecorderProactiveTriggerAtMs(
                        stream = currentStream,
                        startedAtMs = activeConn.startedAtMs
                    )
                    val triggerDelayMs = triggerAtWallMs?.let { (it - activeConn.startedAtMs).coerceAtLeast(0L) }
                    if (triggerDelayMs != null && recorderMonotonicMs() - activeConn.startedMonoMs >= triggerDelayMs) {
                        prefetchJob = recorderScope.async {
                            runCatchingCancellable {
                                val renewed = session.streamRenewer.invoke() ?: return@runCatchingCancellable null
                                if (!isActive || isAborted() || session.stopRequested.get()) {
                                    return@runCatchingCancellable null
                                }
                                val prefetched = openFlvCandidate(session, renewed, startIndex = 0)
                                if (!isActive || isAborted() || session.stopRequested.get()) {
                                    prefetched.closeQuietly(session)
                                    return@runCatchingCancellable null
                                }
                                prefetched
                            }.getOrNull()
                        }
                    }
                }

                if (prefetchJob != null && prefetchJob.isCompleted) {
                    val nextConn = runCatching { prefetchJob.getCompleted() }.getOrNull()
                    prefetchJob = null
                    if (shouldStop()) {
                        nextConn?.closeQuietly(session)
                        break
                    }
                    if (nextConn != null) {
                        activeConn.closeQuietly(session)
                        opened = nextConn
                        onConnectionChanged(nextConn)
                        currentStream = nextConn.stream
                        onStreamUpdated(currentStream)
                        renewFailures = 0
                        onContinuationSegment()
                        continue
                    } else {
                        renewFailures += 1
                    }
                }

                val n = try {
                    activeConn.inputStream.read(scratch)
                } catch (_: IOException) {
                    if (shouldStop()) break
                    -1
                }

                if (n > 0) {
                    renewFailures = 0
                    onChunkRead(scratch, n)
                    continue
                }

                if (shouldStop()) break
                onConnectionChanged(null)
                activeConn.closeQuietly(session)
                opened = null

                val pending = prefetchJob
                prefetchJob = null
                val fromPrefetch = if (pending != null) {
                    runCatchingCancellable { pending.await() }.getOrNull()
                } else {
                    null
                }
                if (shouldStop()) {
                    fromPrefetch?.closeQuietly(session)
                    break
                }
                if (fromPrefetch != null) {
                    opened = fromPrefetch
                    onConnectionChanged(fromPrefetch)
                    currentStream = fromPrefetch.stream
                    onStreamUpdated(currentStream)
                    renewFailures = 0
                    onContinuationSegment()
                    continue
                }

                val elapsedMs = (recorderMonotonicMs() - activeConn.startedMonoMs).coerceAtLeast(0L)
                if (!shouldStop() &&
                    elapsedMs < 45_000L &&
                    activeConn.candidateIndex + 1 < activeConn.candidates.size
                ) {
                    val failover = runCatching {
                        openFlvCandidate(session, currentStream, startIndex = activeConn.candidateIndex + 1)
                    }.getOrNull()
                    if (shouldStop()) {
                        failover?.closeQuietly(session)
                        break
                    }
                    if (failover != null) {
                        opened = failover
                        onConnectionChanged(failover)
                        onContinuationSegment()
                        continue
                    }
                }

                val renewer = session.streamRenewer ?: break
                var recovered = false
                while (!shouldStop() && renewFailures < MAX_RECORDER_RENEW_FAILURES) {
                    if (renewFailures > 0) awaitSleepOrStop(session, 500L)
                    if (shouldStop()) break
                    val fresh = runCatchingCancellable { renewer.invoke() }.getOrNull()
                    val reconnected = if (fresh != null && !shouldStop()) {
                        runCatching { openFlvCandidate(session, fresh, startIndex = 0) }.getOrNull()
                    } else {
                        null
                    }
                    if (shouldStop()) {
                        reconnected?.closeQuietly(session)
                        break
                    }
                    if (reconnected != null) {
                        opened = reconnected
                        onConnectionChanged(reconnected)
                        currentStream = fresh!!
                        onStreamUpdated(currentStream)
                        renewFailures = 0
                        onContinuationSegment()
                        recovered = true
                        break
                    }
                    renewFailures += 1
                }
                if (!recovered) break
            }
        } finally {
            if (prefetchJob != null) {
                prefetchJob.cancel()
                if (prefetchJob.isCompleted) {
                    try {
                        prefetchJob.getCompleted()?.closeQuietly(session)
                    } catch (_: Throwable) {
                    }
                }
            }
            onConnectionChanged(null)
            opened?.closeQuietly(session)
        }
    }

    private suspend fun recordHlsUnifiedLoop(session: ActiveRecordingSession) {
        val provider = tapProvider
        var currentStream = session.initialStream
        var activeHeaders = mergeStreamHeaders(currentStream, emptyMap())
        var mediaPlaylistUrl = currentStream.url

        var tapQueue: HlsTapEventQueue? = if (provider != null) {
            session.currentHlsTapQueue ?: HlsTapEventQueue().also { session.currentHlsTapQueue = it }
        } else {
            null
        }
        var tapAttachment = if (provider != null) session.initialHlsAttachment else null
        val tracker = HlsSegmentTracker()

        var incompatibleExternalAudio = tapAttachment?.initialBootstrap?.hasIncompatibleExternalAudio == true
        if (incompatibleExternalAudio) {
            quietly { tapAttachment?.subscription?.close() }
            tapAttachment = null
        } else if (tapAttachment != null) {
            val boot = tapAttachment.initialBootstrap
            tracker.cacheInitMap(boot.initMapCacheKey, boot.initMapBytes)
        }

        var resolvedIsFmp4: Boolean? = null
        var pendingFirstTapSegment: HlsTappedSegment? = null
        var prefetchedInitialMedia: HlsPlaylistParser.HlsParsedPlaylist.Media? = null

        val boot = tapAttachment?.initialBootstrap
        val initialTapQueue = tapQueue
        if (!incompatibleExternalAudio && boot != null && (boot.playlistKnown || boot.usesFmp4InitMap || boot.initMapBytes != null)) {
            resolvedIsFmp4 = boot.usesFmp4InitMap || boot.initMapBytes != null
        } else if (provider != null &&
            initialTapQueue != null &&
            !incompatibleExternalAudio &&
            tapAttachment != null &&
            tapAttachment.subscription.isAttached &&
            provider.isActivelyStreamingForTap(session.room, currentStream)
        ) {
            val waitDeadlineMonoMs = recorderMonotonicMs() + HLS_FORMAT_RESOLVE_WAIT_MS
            while (!session.stopRequested.get() && resolvedIsFmp4 == null) {
                val remaining = waitDeadlineMonoMs - recorderMonotonicMs()
                if (remaining <= 0L) break
                val ev = withTimeoutOrNull(minOf(remaining, 250L)) {
                    initialTapQueue.channel.receive()
                }
                if (ev == null) {
                    if (!provider.isActivelyStreamingForTap(session.room, currentStream) ||
                        initialTapQueue.detached.get()
                    ) {
                        break
                    }
                    continue
                }
                initialTapQueue.onEventConsumed(ev)
                when (ev) {
                    is HlsTapEvent.PlaylistFormatResolved -> {
                        if (ev.hasIncompatibleExternalAudio) {
                            incompatibleExternalAudio = true
                            quietly { tapAttachment?.subscription?.close() }
                            tapAttachment = null
                            break
                        }
                        resolvedIsFmp4 = ev.usesFmp4InitMap
                    }

                    is HlsTapEvent.InitSegment -> {
                        tracker.cacheInitMap(ev.cacheKey, ev.bytes)
                        resolvedIsFmp4 = true
                    }

                    is HlsTapEvent.MediaSegment -> {
                        resolvedIsFmp4 = ev.segment.usesFmp4InitMap
                        pendingFirstTapSegment = ev.segment
                    }

                    is HlsTapEvent.TapDetached -> {
                        break
                    }
                }
            }
        }

        if (resolvedIsFmp4 == null) {
            if (session.stopRequested.get()) {
                quietly { tapAttachment?.subscription?.close() }
                return
            }
            val initialMedia = fetchResolvedMediaPlaylist(session, mediaPlaylistUrl, activeHeaders)
            mediaPlaylistUrl = initialMedia.baseUrl
            resolvedIsFmp4 = initialMedia.hasInitMap
            prefetchedInitialMedia = initialMedia
        }

        val isFmp4 = resolvedIsFmp4
        val ext = if (isFmp4) "mp4" else "ts"
        val mimeType = if (isFmp4) "video/mp4" else "video/mp2t"
        val fileName = "${session.baseStem}.$ext"
        session.currentFileName = fileName
        if (!session.stopRequested.get()) {
            val elapsedSec = ((recorderMonotonicMs() - session.startedMonoMs) / 1_000L).coerceAtLeast(0L)
            _state.value = RecordingState.Recording(
                fileName = fileName,
                startedAtMs = session.startedAtMs,
                bytesWritten = session.bytesWritten.get(),
                durationSec = elapsedSec
            )
        }

        val sink = createOutputSink(fileName = fileName, mimeType = mimeType)
        session.sink = sink

        val countingWriter = PeriodicFlushCountingStream(
            delegate = BufferedOutputStream(sink.outputStream, 64 * 1024),
            bytesCounter = session.bytesWritten
        )
        session.countingStream = countingWriter

        var lastTapActivityMonoMs = recorderMonotonicMs()
        var detachedSinceMonoMs = if (tapAttachment == null) recorderMonotonicMs() else 0L
        var isFirstStandalonePoll = true
        var consecutiveErrors = 0
        var lastProactiveHlsRenewWallMs = System.currentTimeMillis()
        var lastProactiveHlsRenewMonoMs = recorderMonotonicMs()
        var hasWrittenAnySegments = false
        var standaloneBridgeLogged = false

        fun writeTappedSegment(seg: HlsTappedSegment) {
            val initKey = seg.initMapCacheKey
            if (!initKey.isNullOrEmpty() && initKey != tracker.writtenInitMapKey) {
                val cachedBytes = tracker.getCachedInitMap(initKey)
                if (cachedBytes != null) {
                    countingWriter.write(cachedBytes)
                    tracker.writtenInitMapKey = initKey
                } else if (!seg.initMapUrl.isNullOrBlank()) {
                    val range = seg.initMapByteRange?.let {
                        HlsPlaylistParser.HlsByteRange(length = it.length, offset = it.offset)
                    }
                    val initBytes = downloadHlsBytesBounded(
                        session = session,
                        url = seg.initMapUrl,
                        headers = activeHeaders,
                        byteRange = range
                    ) ?: return
                    tracker.cacheInitMap(initKey, initBytes)
                    countingWriter.write(initBytes)
                    tracker.writtenInitMapKey = initKey
                }
            }

            val dedupKey = normalizeHlsRawUrlAndRangeDedupKey(
                rawUrl = seg.url,
                rangeOffset = seg.byteRange?.offset,
                rangeLength = seg.byteRange?.length
            )
            val partIdx = seg.partIndex
            if (partIdx != null) {
                if (!tracker.shouldWritePartSegment(seg.sequenceNumber, partIdx, dedupKey)) return
                for (i in seg.chunks.indices) {
                    val len = seg.chunkLengths[i]
                    if (len > 0) {
                        countingWriter.write(seg.chunks[i], 0, len)
                    }
                }
                tracker.markPartSegmentWritten(seg.sequenceNumber, partIdx, dedupKey)
            } else {
                if (!tracker.shouldWriteFullSegment(seg.sequenceNumber, dedupKey, enforceMonotonicSequence = false)) {
                    return
                }
                for (i in seg.chunks.indices) {
                    val len = seg.chunkLengths[i]
                    if (len > 0) {
                        countingWriter.write(seg.chunks[i], 0, len)
                    }
                }
                tracker.markFullSegmentWritten(seg.sequenceNumber, dedupKey)
            }
            hasWrittenAnySegments = true
            prefetchedInitialMedia = null
            countingWriter.flush()
        }

        fun handleHlsTapEvent(ev: HlsTapEvent) {
            when (ev) {
                is HlsTapEvent.PlaylistFormatResolved -> {
                    if (ev.hasIncompatibleExternalAudio) {
                        incompatibleExternalAudio = true
                        quietly { tapAttachment?.subscription?.close() }
                        tapAttachment = null
                    } else {
                        lastTapActivityMonoMs = recorderMonotonicMs()
                    }
                }

                is HlsTapEvent.InitSegment -> {
                    tracker.cacheInitMap(ev.cacheKey, ev.bytes)
                    lastTapActivityMonoMs = recorderMonotonicMs()
                }

                is HlsTapEvent.MediaSegment -> {
                    lastTapActivityMonoMs = recorderMonotonicMs()
                    if (standaloneBridgeLogged) {
                        standaloneBridgeLogged = false
                        AppLog.i(
                            LOG_TAG,
                            "Resumed HLS shared tap recording after standalone bridge: session=${session.sessionId}"
                        )
                    }
                    writeTappedSegment(ev.segment)
                }

                is HlsTapEvent.TapDetached -> {
                    if (detachedSinceMonoMs == 0L) {
                        detachedSinceMonoMs = recorderMonotonicMs()
                    }
                }
            }
        }

        try {
            pendingFirstTapSegment?.let { firstSeg ->
                pendingFirstTapSegment = null
                lastTapActivityMonoMs = recorderMonotonicMs()
                writeTappedSegment(firstSeg)
            }

            while (!session.stopRequested.get()) {
                if (provider != null && tapQueue != null) {
                    val activeQueue = tapQueue
                    val attached = !incompatibleExternalAudio &&
                        tapAttachment != null &&
                        tapAttachment!!.subscription.isAttached &&
                        !activeQueue.detached.get()
                    val activelyStreaming = !incompatibleExternalAudio &&
                        provider.isActivelyStreamingForTap(session.room, currentStream)

                    if (!attached && activelyStreaming && !incompatibleExternalAudio && !session.stopRequested.get()) {
                        val freshQueue = HlsTapEventQueue()
                        val reattached = provider.attachHlsTap(session.room, currentStream, freshQueue)
                        if (reattached != null) {
                            quietly { tapAttachment?.subscription?.close() }
                            session.currentHlsTapQueue = freshQueue
                            session.activeTapSubscription = reattached.subscription
                            tapQueue = freshQueue
                            tapAttachment = reattached
                            val rb = reattached.initialBootstrap
                            tracker.cacheInitMap(rb.initMapCacheKey, rb.initMapBytes)
                            if (rb.hasIncompatibleExternalAudio) {
                                incompatibleExternalAudio = true
                                quietly { reattached.subscription.close() }
                                tapAttachment = null
                            } else {
                                detachedSinceMonoMs = 0L
                                lastTapActivityMonoMs = recorderMonotonicMs()
                                prefetchedInitialMedia = null
                                if (standaloneBridgeLogged) {
                                    standaloneBridgeLogged = false
                                    AppLog.i(
                                        LOG_TAG,
                                        "Reattached HLS shared tap after standalone bridge: session=${session.sessionId}"
                                    )
                                }
                            }
                        }
                    }

                    val currentQueue = tapQueue
                    if (currentQueue.consumeOverflowDropped()) {
                        AppLog.w(LOG_TAG, "HLS tap queue overflow drop: session=${session.sessionId}")
                    }
                    while (!session.stopRequested.get()) {
                        val ev = currentQueue.channel.tryReceive().getOrNull() ?: break
                        currentQueue.onEventConsumed(ev)
                        handleHlsTapEvent(ev)
                    }

                    if (session.stopRequested.get()) break

                    val nowAttached = !incompatibleExternalAudio &&
                        tapAttachment != null &&
                        tapAttachment!!.subscription.isAttached &&
                        !currentQueue.detached.get()
                    if (!nowAttached && detachedSinceMonoMs == 0L) {
                        detachedSinceMonoMs = recorderMonotonicMs()
                    }

                    val nowStreaming = !incompatibleExternalAudio &&
                        provider.isActivelyStreamingForTap(session.room, currentStream)
                    val idleMs = (recorderMonotonicMs() - lastTapActivityMonoMs).coerceAtLeast(0L)

                    if (nowAttached && (nowStreaming || idleMs < HLS_PAUSE_FALLBACK_IDLE_MS)) {
                        val ev = withTimeoutOrNull(250L) {
                            currentQueue.channel.receive()
                        }
                        if (ev != null) {
                            currentQueue.onEventConsumed(ev)
                            if (!session.stopRequested.get() || ev is HlsTapEvent.MediaSegment || ev is HlsTapEvent.InitSegment) {
                                handleHlsTapEvent(ev)
                            }
                        }
                        continue
                    }

                    if (!nowAttached && !incompatibleExternalAudio) {
                        val detachedElapsed = (recorderMonotonicMs() - detachedSinceMonoMs).coerceAtLeast(0L)
                        if (detachedElapsed < TAP_DETACH_FALLBACK_GRACE_MS) {
                            awaitSleepOrStop(session, TAP_DETACH_FALLBACK_GRACE_MS - detachedElapsed)
                            continue
                        }
                    }

                    if (session.stopRequested.get()) break

                    if (!standaloneBridgeLogged) {
                        standaloneBridgeLogged = true
                        AppLog.i(
                            LOG_TAG,
                            "Switching HLS recording to standalone playlist polling: session=${session.sessionId} attached=$nowAttached idleMs=$idleMs"
                        )
                    }
                }

                // Standalone .m3u8 polling (used directly when tapProvider == null, or as pause/detach bridge)
                val expiresAt = currentStream.expiresAtEpochSec
                val nowWallMs = System.currentTimeMillis()
                val nowMonoMs = recorderMonotonicMs()
                val baseSec = lastProactiveHlsRenewWallMs / 1000L
                if (expiresAt != null &&
                    session.streamRenewer != null &&
                    expiresAt in (baseSec + 25L)..(baseSec + 30L * 86_400L) &&
                    nowMonoMs - lastProactiveHlsRenewMonoMs >= RECORDER_MIN_SEGMENT_BEFORE_PREFETCH_MS &&
                    nowWallMs >= expiresAt * 1000L - 12_000L
                ) {
                    lastProactiveHlsRenewWallMs = nowWallMs
                    lastProactiveHlsRenewMonoMs = nowMonoMs
                    val renewed = runCatchingCancellable { session.streamRenewer.invoke() }.getOrNull()
                    if (renewed != null) {
                        currentStream = renewed
                        activeHeaders = mergeStreamHeaders(renewed, emptyMap())
                        mediaPlaylistUrl = renewed.url
                        tracker.resetSequenceTrackingKeepDedupKeys()
                    }
                }

                val mediaPlaylist: HlsPlaylistParser.HlsParsedPlaylist.Media =
                    prefetchedInitialMedia?.also { prefetchedInitialMedia = null } ?: try {
                        fetchResolvedMediaPlaylist(session, mediaPlaylistUrl, activeHeaders).also {
                            mediaPlaylistUrl = it.baseUrl
                            consecutiveErrors = 0
                        }
                    } catch (e: IOException) {
                        if (session.stopRequested.get()) break
                        consecutiveErrors += 1
                        val renewer = session.streamRenewer
                        if (renewer != null && consecutiveErrors <= MAX_RECORDER_RENEW_FAILURES) {
                            val renewed = runCatchingCancellable { renewer.invoke() }.getOrNull()
                            if (renewed != null) {
                                currentStream = renewed
                                activeHeaders = mergeStreamHeaders(renewed, emptyMap())
                                mediaPlaylistUrl = renewed.url
                                tracker.resetSequenceTrackingKeepDedupKeys()
                                awaitSleepOrStop(session, 500L)
                                continue
                            }
                        }
                        if (consecutiveErrors >= MAX_RECORDER_RENEW_FAILURES) throw e
                        awaitSleepOrStop(session, 1_000L)
                        continue
                    }

                val playlistMaxSequence = maxOf(
                    mediaPlaylist.segments.lastOrNull()?.sequenceNumber ?: Long.MIN_VALUE,
                    mediaPlaylist.partSegments.lastOrNull()?.parentSequenceNumber ?: Long.MIN_VALUE
                )
                if (playlistMaxSequence != Long.MIN_VALUE) {
                    tracker.handleMediaSequenceResetIfNeeded(playlistMaxSequence)
                }

                val candidates = if (isFirstStandalonePoll &&
                    !hasWrittenAnySegments &&
                    !mediaPlaylist.isEndList &&
                    mediaPlaylist.segments.size > 3
                ) {
                    for (skipped in mediaPlaylist.segments.dropLast(3)) {
                        tracker.rememberSkippedKey(normalizeHlsSegmentDedupKey(skipped))
                    }
                    mediaPlaylist.segments.takeLast(3)
                } else {
                    mediaPlaylist.segments
                }
                isFirstStandalonePoll = false

                for (seg in candidates) {
                    if (session.stopRequested.get()) break
                    if (provider != null && !incompatibleExternalAudio && provider.isActivelyStreamingForTap(session.room, currentStream)) {
                        break
                    }
                    val dedupKey = normalizeHlsSegmentDedupKey(seg)
                    if (!tracker.shouldWriteFullSegment(
                            sequenceNumber = seg.sequenceNumber,
                            dedupKey = dedupKey,
                            enforceMonotonicSequence = true
                        )
                    ) {
                        continue
                    }

                    val initMap = seg.initMap
                    if (initMap != null && initMap.cacheKey != tracker.writtenInitMapKey) {
                        val cached = tracker.getCachedInitMap(initMap.cacheKey)
                        if (cached != null) {
                            countingWriter.write(cached)
                        } else {
                            val downloadedBytes = downloadHlsBytesBounded(
                                session = session,
                                url = initMap.url,
                                headers = activeHeaders,
                                byteRange = initMap.byteRange
                            ) ?: break
                            tracker.cacheInitMap(initMap.cacheKey, downloadedBytes)
                            countingWriter.write(downloadedBytes)
                        }
                        tracker.writtenInitMapKey = initMap.cacheKey
                    }

                    val committed = downloadUrlToStream(
                        session = session,
                        url = seg.url,
                        headers = activeHeaders,
                        byteRange = seg.byteRange,
                        out = countingWriter
                    )
                    if (!committed) break
                    tracker.markFullSegmentWritten(seg.sequenceNumber, dedupKey)
                    hasWrittenAnySegments = true
                    countingWriter.flush()
                }

                // Also bridge completed LL-HLS #EXT-X-PART entries (excluding blocking preload hints)
                for (part in mediaPlaylist.partSegments) {
                    if (part.isPreloadHint) continue
                    if (session.stopRequested.get()) break
                    if (provider != null && !incompatibleExternalAudio && provider.isActivelyStreamingForTap(session.room, currentStream)) {
                        break
                    }
                    val partKey = normalizeHlsRawUrlAndRangeDedupKey(
                        rawUrl = part.url,
                        rangeOffset = part.byteRange?.offset,
                        rangeLength = part.byteRange?.length
                    )
                    if (!tracker.shouldWritePartSegment(
                            parentSequenceNumber = part.parentSequenceNumber,
                            partIndex = part.partIndex,
                            dedupKey = partKey,
                            enforceMonotonicSequence = true
                        )
                    ) {
                        continue
                    }

                    val initMap = part.initMap
                    if (initMap != null && initMap.cacheKey != tracker.writtenInitMapKey) {
                        val cached = tracker.getCachedInitMap(initMap.cacheKey)
                        if (cached != null) {
                            countingWriter.write(cached)
                        } else {
                            val downloadedBytes = downloadHlsBytesBounded(
                                session = session,
                                url = initMap.url,
                                headers = activeHeaders,
                                byteRange = initMap.byteRange
                            ) ?: break
                            tracker.cacheInitMap(initMap.cacheKey, downloadedBytes)
                            countingWriter.write(downloadedBytes)
                        }
                        tracker.writtenInitMapKey = initMap.cacheKey
                    }

                    val committed = downloadUrlToStream(
                        session = session,
                        url = part.url,
                        headers = activeHeaders,
                        byteRange = part.byteRange,
                        out = countingWriter
                    )
                    if (!committed) break
                    tracker.markPartSegmentWritten(part.parentSequenceNumber, part.partIndex, partKey)
                    hasWrittenAnySegments = true
                    countingWriter.flush()
                }

                if (mediaPlaylist.isEndList || session.stopRequested.get()) {
                    break
                }

                val minDelayMs = if (provider != null) 500L else 750L
                val pollDelayMs = (mediaPlaylist.targetDurationSec * 500.0)
                    .toLong()
                    .coerceIn(minDelayMs, 2_500L)
                var waitedMs = 0L
                while (waitedMs < pollDelayMs && !session.stopRequested.get()) {
                    if (provider != null && !incompatibleExternalAudio && provider.isActivelyStreamingForTap(session.room, currentStream)) {
                        break
                    }
                    val step = minOf(150L, pollDelayMs - waitedMs)
                    awaitSleepOrStop(session, step)
                    waitedMs += step
                }
            }

            // Lossless final drain of any segments queued prior to prepareStop()/stopRecording()
            if (tapQueue != null) {
                while (true) {
                    val rem = tapQueue.channel.tryReceive().getOrNull() ?: break
                    tapQueue.onEventConsumed(rem)
                    if (rem is HlsTapEvent.InitSegment || rem is HlsTapEvent.MediaSegment) {
                        handleHlsTapEvent(rem)
                    }
                }
            }
        } finally {
            quietly { tapAttachment?.subscription?.close() }
            quietly { countingWriter.flush() }
        }
    }

    private suspend fun awaitSleepOrStop(session: ActiveRecordingSession, durationMs: Long) {
        if (durationMs <= 0L || session.stopRequested.get()) return
        withTimeoutOrNull(durationMs) {
            session.stopSignal.await()
        }
    }

    @Throws(IOException::class)
    private fun fetchResolvedMediaPlaylist(
        session: ActiveRecordingSession,
        playlistUrl: String,
        headers: Map<String, String>
    ): HlsPlaylistParser.HlsParsedPlaylist.Media {
        val text = fetchText(session, playlistUrl, headers)
        return when (val parsed = HlsPlaylistParser.parse(text, playlistUrl)) {
            is HlsPlaylistParser.HlsParsedPlaylist.Media -> parsed
            is HlsPlaylistParser.HlsParsedPlaylist.Master -> {
                val best = parsed.bestVariant()
                    ?: throw IOException("HLS Master playlist contains no variant streams")
                val subText = fetchText(session, best.url, headers)
                when (val subParsed = HlsPlaylistParser.parse(subText, best.url)) {
                    is HlsPlaylistParser.HlsParsedPlaylist.Media -> subParsed
                    is HlsPlaylistParser.HlsParsedPlaylist.Master ->
                        throw IOException("Nested HLS Master playlist is invalid")
                }
            }
        }
    }

    @Throws(IOException::class)
    private fun fetchText(
        session: ActiveRecordingSession,
        url: String,
        headers: Map<String, String>
    ): String {
        val reqBuilder = Request.Builder().url(url).get()
        for ((k, v) in headers) {
            if (k.isNotBlank() && v.isNotBlank()) reqBuilder.header(k, v)
        }
        val call = callFactory.newCall(reqBuilder.build())
        session.registerCall(call)
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("HTTP ${resp.code} fetching HLS playlist")
                }
                return resp.body.readUtf8Limited(MAX_HLS_PLAYLIST_BYTES, "HLS playlist")
            }
        } finally {
            session.unregisterCall(call)
        }
    }

    /**
     * Downloads a standalone HLS media segment into bounded `64 KiB` memory slabs (capped at
     * [MAX_STANDALONE_HLS_SEGMENT_BYTES] = `16 MiB`) and commits it to [out] **atomically** only
     * when the entire HTTP response reaches clean EOF before user stop.
     *
     * Returns `true` if the complete segment was written to [out], or `false` if user stop aborted
     * the download mid-segment (leaving the recorded `.ts`/`.mp4` cleanly aligned on segment boundaries).
     */
    @Throws(IOException::class)
    private fun downloadUrlToStream(
        session: ActiveRecordingSession,
        url: String,
        headers: Map<String, String>,
        byteRange: HlsPlaylistParser.HlsByteRange?,
        out: PeriodicFlushCountingStream
    ): Boolean {
        var committed = false
        downloadHlsSegmentSlabsBounded(
            session = session,
            url = url,
            headers = headers,
            byteRange = byteRange,
            maxBytes = MAX_STANDALONE_HLS_SEGMENT_BYTES
        ) { slabs, tailSlab, tailLength ->
            for (i in 0 until slabs.size) {
                val slab = slabs[i]
                out.write(slab, 0, slab.size)
            }
            if (tailLength > 0) {
                out.write(tailSlab, 0, tailLength)
            }
            out.maybePeriodicFlush()
            committed = true
        }
        return committed
    }

    @Throws(IOException::class)
    private fun downloadHlsBytesBounded(
        session: ActiveRecordingSession,
        url: String,
        headers: Map<String, String>,
        byteRange: HlsPlaylistParser.HlsByteRange?,
        maxBytes: Int = MAX_STANDALONE_HLS_INIT_MAP_BYTES
    ): ByteArray? {
        var result: ByteArray? = null
        downloadHlsSegmentSlabsBounded(
            session = session,
            url = url,
            headers = headers,
            byteRange = byteRange,
            maxBytes = maxBytes
        ) { slabs, tailSlab, tailLength ->
            val total = slabs.sumOf { it.size } + tailLength
            val out = ByteArrayOutputStream(total)
            for (i in 0 until slabs.size) {
                out.write(slabs[i])
            }
            if (tailLength > 0) {
                out.write(tailSlab, 0, tailLength)
            }
            result = out.toByteArray()
        }
        return result
    }

    @Throws(IOException::class)
    private inline fun downloadHlsSegmentSlabsBounded(
        session: ActiveRecordingSession,
        url: String,
        headers: Map<String, String>,
        byteRange: HlsPlaylistParser.HlsByteRange?,
        maxBytes: Int,
        commitCompleteSegment: (slabs: List<ByteArray>, tailSlab: ByteArray, tailLength: Int) -> Unit
    ) {
        if (session.stopRequested.get()) return
        if (byteRange != null && byteRange.length > maxBytes.toLong()) {
            throw IOException("HLS byte-range exceeds $maxBytes byte cap (${byteRange.length})")
        }
        val reqBuilder = Request.Builder().url(url).get()
        for ((k, v) in headers) {
            if (k.isNotBlank() && v.isNotBlank()) reqBuilder.header(k, v)
        }
        if (byteRange != null) {
            reqBuilder.header("Range", byteRange.httpRangeHeader)
        }
        val call = callFactory.newCall(reqBuilder.build())
        session.registerCall(call)
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("HTTP ${resp.code} downloading HLS segment")
                }
                val declaredLen = resp.body.contentLength()
                if (declaredLen > maxBytes.toLong()) {
                    throw IOException("HLS segment exceeds $maxBytes byte cap ($declaredLen)")
                }
                val input = resp.body.byteStream()
                val slabs = ArrayList<ByteArray>(4)
                var currentSlab = ByteArray(SEGMENT_BUFFER_SLAB_BYTES)
                var slabOffset = 0
                var totalRead = 0
                var reachedEof = false

                while (!session.stopRequested.get()) {
                    if (slabOffset == currentSlab.size) {
                        slabs.add(currentSlab)
                        currentSlab = ByteArray(SEGMENT_BUFFER_SLAB_BYTES)
                        slabOffset = 0
                    }
                    val n = input.read(currentSlab, slabOffset, currentSlab.size - slabOffset)
                    if (n < 0) {
                        reachedEof = true
                        break
                    }
                    if (n == 0) continue
                    slabOffset += n
                    totalRead += n
                    if (totalRead > maxBytes) {
                        throw IOException("HLS segment exceeded $maxBytes byte cap")
                    }
                }

                if (!reachedEof || session.stopRequested.get()) {
                    return
                }
                if (declaredLen >= 0L && totalRead.toLong() != declaredLen) {
                    throw IOException("Truncated HLS segment ($totalRead / $declaredLen bytes)")
                }
                if (byteRange != null && resp.code == 206 && totalRead.toLong() != byteRange.length) {
                    throw IOException("Truncated HLS byte-range segment ($totalRead / ${byteRange.length} bytes)")
                }
                commitCompleteSegment(slabs, currentSlab, slabOffset)
            }
        } catch (e: IOException) {
            if (session.stopRequested.get()) {
                return
            }
            throw e
        } finally {
            session.unregisterCall(call)
        }
    }

    private data class FlvCandidate(
        val url: String,
        val headers: Map<String, String>
    )

    private class OpenedFlvConnection(
        val stream: PlayableStream,
        val candidateIndex: Int,
        val candidates: List<FlvCandidate>,
        val call: Call,
        val response: Response,
        val inputStream: InputStream,
        val startedAtMs: Long = System.currentTimeMillis(),
        val startedMonoMs: Long = recorderMonotonicMs()
    ) {
        fun closeQuietly(session: ActiveRecordingSession) {
            session.unregisterCall(call)
            quietly { inputStream.close() }
            quietly { response.close() }
            quietly { call.cancel() }
        }
    }

    @Throws(IOException::class)
    private fun openFlvCandidate(
        session: ActiveRecordingSession,
        stream: PlayableStream,
        startIndex: Int
    ): OpenedFlvConnection {
        val seen = LinkedHashSet<String>()
        val candidates = ArrayList<FlvCandidate>()
        if (stream.url.isNotBlank() && seen.add(stream.url.trim())) {
            candidates.add(FlvCandidate(stream.url.trim(), mergeStreamHeaders(stream, emptyMap())))
        }
        for (c in stream.candidateUrls) {
            if (c.format == StreamFormat.FLV && c.url.isNotBlank() && seen.add(c.url.trim())) {
                candidates.add(FlvCandidate(c.url.trim(), mergeStreamHeaders(stream, c.headers)))
            }
        }

        var lastErr: IOException? = null
        for (i in startIndex until candidates.size) {
            if (session.stopRequested.get()) throw IOException("Recording stopped")
            val cand = candidates[i]
            val reqBuilder = Request.Builder().url(cand.url).get()
            for ((k, v) in cand.headers) {
                if (k.isNotBlank() && v.isNotBlank()) reqBuilder.header(k, v)
            }
            val call = callFactory.newCall(reqBuilder.build())
            session.registerCall(call)
            try {
                val response = call.execute()
                if (session.stopRequested.get()) {
                    response.close()
                    session.unregisterCall(call)
                    call.cancel()
                    throw IOException("Recording stopped")
                }
                if (!response.isSuccessful) {
                    val code = response.code
                    response.close()
                    session.unregisterCall(call)
                    lastErr = IOException("HTTP $code opening FLV stream")
                    continue
                }
                return OpenedFlvConnection(
                    stream = stream,
                    candidateIndex = i,
                    candidates = candidates,
                    call = call,
                    response = response,
                    inputStream = response.body.byteStream()
                )
            } catch (e: IOException) {
                session.unregisterCall(call)
                call.cancel()
                lastErr = e
            }
        }
        throw lastErr ?: IOException("Unable to connect to FLV stream")
    }

    private fun finalizeSession(session: ActiveRecordingSession) {
        if (!session.finalized.compareAndSet(false, true)) return
        try {
            session.tickerJob?.cancel()
            quietly { session.activeTapSubscription?.close() }
            session.standalonePullJob?.cancel()
            quietly { session.countingStream?.flush() }
            quietly { session.countingStream?.close() }

            val totalBytes = session.bytesWritten.get()
            val durationSec = ((recorderMonotonicMs() - session.startedMonoMs) / 1_000L).coerceAtLeast(1L)
            val sink = session.sink

            if (sink != null && totalBytes > 0L) {
                quietly { sink.finalizeSink(sizeBytes = totalBytes, durationSec = durationSec) }
                val item = RecordedVideoItem(
                    id = session.sessionId,
                    platform = session.room.platform,
                    roomId = session.room.roomId,
                    streamerName = session.room.streamerName,
                    title = session.room.title,
                    fileName = sink.fileName,
                    uriString = sink.uriString,
                    filePath = sink.filePath,
                    sizeBytes = totalBytes,
                    durationSec = durationSec,
                    createdAtMs = session.startedAtMs
                )
                session.savedItem = item
                lastCompletedSessionId = session.sessionId
                _state.value = RecordingState.Saved(item)
                AppLog.i(
                    LOG_TAG,
                    "Recording saved: session=${session.sessionId} file=${sink.fileName} bytes=$totalBytes durationSec=$durationSec"
                )
            } else {
                quietly { sink?.discardSink() }
                val reason = session.failureReason
                if (!reason.isNullOrBlank()) {
                    lastCompletedSessionId = session.sessionId
                    _state.value = RecordingState.Failed(reason)
                    AppLog.w(
                        LOG_TAG,
                        "Recording ended without data: session=${session.sessionId} reason=${LogSanitizer.sanitize(reason)}"
                    )
                } else {
                    lastCompletedSessionId = null
                    _state.value = RecordingState.Idle
                }
            }
        } finally {
            if (activeSession === session) {
                activeSession = null
            }
            session.doneLatch.countDown()
        }
    }

    private fun createOutputSink(fileName: String, mimeType: String): RecordingOutputSink {
        customSinkFactory?.let { return it.create(fileName, mimeType) }
        val ctx = context ?: error("Context required when no customSinkFactory is provided")

        // 1. Primary Android 10–17 MediaStore.Video.Media destination (Movies/PureStream)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = ctx.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Video.Media.MIME_TYPE, mimeType)
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/$RECORDING_SUBDIR")
                put(MediaStore.Video.Media.DATE_ADDED, System.currentTimeMillis() / 1_000L)
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val insertedUri: Uri? = runCatching {
                resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            }.getOrNull()

            if (insertedUri != null) {
                val pfdStream = runCatching {
                    resolver.openOutputStream(insertedUri, "w")
                }.getOrNull()

                if (pfdStream != null) {
                    return object : RecordingOutputSink {
                        override val fileName: String = fileName
                        override val uriString: String = insertedUri.toString()
                        override val filePath: String =
                            "${Environment.DIRECTORY_MOVIES}/$RECORDING_SUBDIR/$fileName"
                        override val outputStream: OutputStream = pfdStream

                        override fun finalizeSink(sizeBytes: Long, durationSec: Long) {
                            quietly { pfdStream.close() }
                            val doneValues = ContentValues().apply {
                                put(MediaStore.Video.Media.IS_PENDING, 0)
                                put(MediaStore.Video.Media.SIZE, sizeBytes)
                                put(MediaStore.Video.Media.DURATION, durationSec * 1_000L)
                            }
                            quietly { resolver.update(insertedUri, doneValues, null, null) }
                        }

                        override fun discardSink() {
                            quietly { pfdStream.close() }
                            quietly { resolver.delete(insertedUri, null, null) }
                        }
                    }
                } else {
                    quietly { resolver.delete(insertedUri, null, null) }
                }
            }
        }

        // 2. Automatic fallback to app-scoped External Movies directory (zero permission required)
        val baseMoviesDir = ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
            ?: File(ctx.filesDir, "Movies")
        val targetDir = File(baseMoviesDir, RECORDING_SUBDIR).apply { mkdirs() }
        val targetFile = File(targetDir, fileName)
        val fos = FileOutputStream(targetFile)

        return object : RecordingOutputSink {
            override val fileName: String = fileName
            override val uriString: String = Uri.fromFile(targetFile).toString()
            override val filePath: String = targetFile.absolutePath
            override val outputStream: OutputStream = fos

            override fun finalizeSink(sizeBytes: Long, durationSec: Long) {
                quietly { fos.fd.sync() }
                quietly { fos.close() }
            }

            override fun discardSink() {
                quietly { fos.close() }
                quietly { targetFile.delete() }
            }
        }
    }

    private class PeriodicFlushCountingStream(
        private val delegate: OutputStream,
        private val bytesCounter: AtomicLong
    ) : OutputStream() {
        private var bytesSinceLastFlush = 0L
        private var lastFlushMonoMs = recorderMonotonicMs()

        override fun write(b: Int) {
            delegate.write(b)
            bytesCounter.incrementAndGet()
            bytesSinceLastFlush += 1L
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len <= 0) return
            delegate.write(b, off, len)
            bytesCounter.addAndGet(len.toLong())
            bytesSinceLastFlush += len.toLong()
        }

        fun maybePeriodicFlush() {
            val now = recorderMonotonicMs()
            if (bytesSinceLastFlush >= FLUSH_BYTE_INTERVAL || now - lastFlushMonoMs >= FLUSH_TIME_INTERVAL_MS) {
                flush()
            }
        }

        override fun flush() {
            delegate.flush()
            bytesSinceLastFlush = 0L
            lastFlushMonoMs = recorderMonotonicMs()
        }

        override fun close() {
            quietly { flush() }
            delegate.close()
        }
    }

    private class ActiveRecordingSession(
        val room: LiveRoom,
        val initialStream: PlayableStream,
        val streamRenewer: (suspend () -> PlayableStream?)?,
        val baseStem: String,
        initialFileName: String,
        val startedAtMs: Long,
        val startedMonoMs: Long = recorderMonotonicMs(),
        val sessionId: String = UUID.randomUUID().toString(),
        initialFlvTapQueue: FlvTapEventQueue? = null,
        val initialFlvAttachment: FlvTapAttachment? = null,
        initialHlsTapQueue: HlsTapEventQueue? = null,
        val initialHlsAttachment: HlsTapAttachment? = null
    ) {
        @Volatile
        var currentFileName: String = initialFileName
        val bytesWritten = AtomicLong(0L)
        val stopRequested = AtomicBoolean(false)
        val finalized = AtomicBoolean(false)
        val doneLatch = CountDownLatch(1)
        val stopSignal = CompletableDeferred<Unit>()
        val usesSharedTap: Boolean = initialFlvTapQueue != null || initialHlsTapQueue != null

        private val activeCalls = Collections.synchronizedSet(HashSet<Call>())

        @Volatile
        var currentFlvTapQueue: FlvTapEventQueue? = initialFlvTapQueue
        @Volatile
        var currentHlsTapQueue: HlsTapEventQueue? = initialHlsTapQueue
        @Volatile
        var activeTapSubscription: LiveStreamTapSubscription? = null
        @Volatile
        var standalonePullJob: Job? = null
        @Volatile
        var tickerJob: Job? = null
        @Volatile
        var workerJob: Job? = null
        @Volatile
        var sink: RecordingOutputSink? = null
        @Volatile
        var countingStream: PeriodicFlushCountingStream? = null
        @Volatile
        var savedItem: RecordedVideoItem? = null
        @Volatile
        var failureReason: String? = null

        fun registerCall(call: Call) {
            activeCalls.add(call)
            if (stopRequested.get()) {
                quietly { call.cancel() }
            }
        }

        fun unregisterCall(call: Call) {
            activeCalls.remove(call)
        }

        fun requestStop() {
            if (stopRequested.compareAndSet(false, true)) {
                tickerJob?.cancel()
                quietly { activeTapSubscription?.close() }
                standalonePullJob?.cancel()
                val snapshot = synchronized(activeCalls) { activeCalls.toList() }
                for (c in snapshot) {
                    quietly { c.cancel() }
                }
                stopSignal.complete(Unit)
                currentFlvTapQueue?.onTapDetached("stop")
                currentHlsTapQueue?.onTapDetached("stop")
                if (!usesSharedTap) {
                    workerJob?.cancel()
                }
            }
        }
    }

    internal class RecentSegmentKeyRing(private val capacity: Int = RECENT_HLS_SEGMENT_DEDUP_CAPACITY) {
        private val ring = ArrayDeque<String>(capacity)
        private val set = HashSet<String>(capacity * 2)

        fun contains(key: String): Boolean = key in set

        fun add(key: String) {
            if (key.isEmpty() || !set.add(key)) return
            if (ring.size >= capacity) {
                val evicted = ring.removeFirst()
                set.remove(evicted)
            }
            ring.addLast(key)
        }

        val size: Int
            get() = set.size
    }

    companion object {
        private const val LOG_TAG = "Recorder"
        private const val MAX_HLS_PLAYLIST_BYTES = 2 * 1024 * 1024
        private const val SEGMENT_BUFFER_SLAB_BYTES = 64 * 1024
        internal const val MAX_STANDALONE_HLS_INIT_MAP_BYTES = 4 * 1024 * 1024
        internal const val MAX_STANDALONE_HLS_SEGMENT_BYTES = 16 * 1024 * 1024

        private inline fun quietly(block: () -> Unit) {
            try {
                block()
            } catch (_: Throwable) {
            }
        }
        const val RECORDING_SUBDIR = "PureStream"
        private const val FLUSH_BYTE_INTERVAL = 512 * 1024L
        private const val FLUSH_TIME_INTERVAL_MS = 1_000L
        private const val MAX_RECORDER_RENEW_FAILURES = 5
        internal const val RECENT_HLS_SEGMENT_DEDUP_CAPACITY = 16
        private val SEGMENT_ID_QUERY_KEYS = listOf("seq", "segment", "part", "num", "index")
        internal const val RECORDER_PROACTIVE_RENEW_LEAD_MS = 15_000L
        internal const val DOUYU_RECORDER_PROACTIVE_SWITCH_MS = 282_000L
        internal const val RECORDER_MIN_SEGMENT_BEFORE_PREFETCH_MS = 30_000L
        internal const val FLV_PAUSE_FALLBACK_IDLE_MS = 1_200L
        internal const val HLS_PAUSE_FALLBACK_IDLE_MS = 2_500L
        internal const val HLS_FORMAT_RESOLVE_WAIT_MS = 2_000L
        internal const val TAP_DETACH_FALLBACK_GRACE_MS = 200L

        internal fun normalizeHlsSegmentDedupKey(segment: HlsPlaylistParser.HlsMediaSegment): String =
            normalizeHlsRawUrlAndRangeDedupKey(
                rawUrl = segment.url,
                rangeOffset = segment.byteRange?.offset,
                rangeLength = segment.byteRange?.length
            )

        internal fun normalizeHlsRawUrlAndRangeDedupKey(
            rawUrl: String,
            rangeOffset: Long?,
            rangeLength: Long?
        ): String {
            val trimmed = rawUrl.trim()
            val parsed = trimmed.toHttpUrlOrNull()
            val basePath = if (parsed != null) {
                val segQueryPart = SEGMENT_ID_QUERY_KEYS.mapNotNull { key ->
                    parsed.queryParameter(key)?.takeIf { it.isNotEmpty() }?.let { "$key=$it" }
                }.joinToString("&")
                if (segQueryPart.isNotEmpty()) "${parsed.encodedPath}?$segQueryPart" else parsed.encodedPath
            } else {
                val withoutQuery = trimmed.substringBefore('?').substringBefore('#')
                val schemeEnd = withoutQuery.indexOf("://")
                val pathStart = if (schemeEnd >= 0) withoutQuery.indexOf('/', schemeEnd + 3) else -1
                if (pathStart >= 0) withoutQuery.substring(pathStart) else withoutQuery
            }
            return if (rangeOffset != null && rangeLength != null) {
                "$basePath#$rangeOffset:$rangeLength"
            } else {
                basePath
            }
        }

        internal fun computeRecorderProactiveTriggerAtMs(
            stream: PlayableStream,
            startedAtMs: Long
        ): Long? {
            val cookie = stream.headers.entries
                .firstOrNull { it.key.equals("Cookie", ignoreCase = true) }
                ?.value
            val isAnonDouyu = stream.platform == Platform.DOUYU && cookie.isNullOrBlank()
            val startedSec = startedAtMs / 1000L
            val validExpiresSec = stream.expiresAtEpochSec
                ?.takeIf { it in (startedSec + 25L)..(startedSec + 30L * 86_400L) }
            val ttlTriggerMs = validExpiresSec?.let { it * 1000L - RECORDER_PROACTIVE_RENEW_LEAD_MS }
            val rawTriggerMs = when {
                isAnonDouyu && ttlTriggerMs != null -> minOf(ttlTriggerMs, startedAtMs + DOUYU_RECORDER_PROACTIVE_SWITCH_MS)
                isAnonDouyu -> startedAtMs + DOUYU_RECORDER_PROACTIVE_SWITCH_MS
                ttlTriggerMs != null -> ttlTriggerMs
                else -> return null
            }
            return rawTriggerMs.coerceAtLeast(startedAtMs + RECORDER_MIN_SEGMENT_BEFORE_PREFETCH_MS)
        }

        internal fun isHlsStream(stream: PlayableStream): Boolean {
            if (stream.format == StreamFormat.HLS) return true
            val cleanPath = stream.url.substringBefore('?').substringBefore('#')
            return cleanPath.endsWith(".m3u8", ignoreCase = true)
        }

        internal fun mergeStreamHeaders(
            stream: PlayableStream,
            extra: Map<String, String>
        ): Map<String, String> {
            val merged = LinkedHashMap<String, String>()
            merged["User-Agent"] = NetworkClientFactory.DESKTOP_CHROME_UA
            merged.putAll(stream.headers)
            merged.putAll(extra)
            return merged
        }

        internal fun buildFileStem(room: LiveRoom, timestampMs: Long): String {
            val dateFmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(timestampMs))
            val rawAnchor = room.streamerName.ifBlank { room.roomId }
            val safeAnchor = rawAnchor
                .replace(Regex("""[\\/:*?"<>|\s]+"""), "_")
                .trim('_')
                .take(20)
                .ifEmpty { room.roomId.take(16) }
            return "PureStream_${room.platform.id}_${safeAnchor}_$dateFmt"
        }
    }
}
