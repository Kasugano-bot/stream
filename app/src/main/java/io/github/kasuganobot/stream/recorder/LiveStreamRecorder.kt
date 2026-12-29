package io.github.kasuganobot.stream.recorder

import android.content.ContentValues
import android.content.Context
import android.net.ConnectivityManager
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
import io.github.kasuganobot.stream.core.platform.HlsTapBootstrap
import io.github.kasuganobot.stream.core.platform.HlsTappedSegment
import io.github.kasuganobot.stream.core.platform.LiveStreamTapProvider
import io.github.kasuganobot.stream.core.platform.LiveStreamTapSubscription
import io.github.kasuganobot.stream.player.FlvConstants
import io.github.kasuganobot.stream.player.FlvDemuxer
import io.github.kasuganobot.stream.player.FlvPrefetchBackoff
import io.github.kasuganobot.stream.player.FlvTagSplicer
import io.github.kasuganobot.stream.player.HlsContainerAdjudication
import io.github.kasuganobot.stream.player.HlsContainerKind
import io.github.kasuganobot.stream.player.HlsStreamTapHub
import io.github.kasuganobot.stream.player.StreamPlayerController
import io.github.kasuganobot.stream.player.flvDeadline
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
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
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Request
import okhttp3.Response
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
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

internal class UnsupportedExternalAudioException(
    message: String = LiveStreamRecorder.UNSUPPORTED_EXTERNAL_AUDIO_MESSAGE
) : IOException(message)

/**
 * Distinguishes intentional user-initiated recording stops from forced teardown caused by
 * confirmed upstream stream unavailability (e.g. broadcaster went offline / replay).
 */
enum class RecordingStopReason {
    USER_STOP,
    STREAM_UNAVAILABLE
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
    private val tapProvider: LiveStreamTapProvider?,
    private val networkUnavailable: () -> Boolean,
    private val onSaved: (RecordedVideoItem) -> Unit,
    recorderDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    constructor(
        context: Context,
        callFactory: Call.Factory = NetworkClientFactory.streamCallFactory,
        tapProvider: LiveStreamTapProvider? = null,
        onSaved: (RecordedVideoItem) -> Unit = {}
    ) : this(
        context = context.applicationContext,
        callFactory = callFactory,
        customSinkFactory = null,
        tapProvider = tapProvider,
        onSaved = onSaved,
        networkUnavailable = defaultNetworkProbe(context.applicationContext)
    )

    internal constructor(
        callFactory: Call.Factory,
        sinkFactory: RecordingOutputSinkFactory,
        tapProvider: LiveStreamTapProvider? = null,
        recorderDispatcher: CoroutineDispatcher = Dispatchers.IO,
        onSaved: (RecordedVideoItem) -> Unit = {},
        networkUnavailable: () -> Boolean = { false }
    ) : this(
        context = null,
        callFactory = callFactory,
        customSinkFactory = sinkFactory,
        tapProvider = tapProvider,
        onSaved = onSaved,
        networkUnavailable = networkUnavailable,
        recorderDispatcher = recorderDispatcher
    )

    private val recorderScope = CoroutineScope(SupervisorJob() + recorderDispatcher)

    private val _state = MutableStateFlow<RecordingState>(RecordingState.Idle)
    val state: StateFlow<RecordingState> = _state.asStateFlow()

    private val sessionLock = Any()
    private var startingRecording: Boolean = false

    // Delayed, session-scoped stops only need the result. Never keep a room,
    // signed URLs, stream renewer or recording jobs alive through this history.
    private val completedRecordings =
        object : LinkedHashMap<String, RecordedVideoItem>(16, 0.75f, false) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, RecordedVideoItem>?
            ): Boolean = size > MAX_RECENT_SESSIONS
        }

    @Volatile
    private var activeSession: ActiveRecordingSession? = null

    @Volatile
    private var lastCompletedSessionId: String? = null

    val isRecording: Boolean
        get() = synchronized(sessionLock) { activeSession != null }

    /** Unique ID of the currently active recording session, or `null` when idle. */
    val activeSessionId: String?
        get() = activeSession?.sessionId

    /** Unique ID of the active or most recently completed (`Saved` / `Failed`) recording session. */
    val currentOrLastSessionId: String?
        get() = activeSession?.sessionId ?: lastCompletedSessionId

    internal val activeBytesWritten: Long
        get() = activeSession?.bytesWritten?.get() ?: 0L

    internal var minProactiveHlsRenewIntervalMs: Long = RECORDER_MIN_SEGMENT_BEFORE_PREFETCH_MS
    internal var proactiveHlsRenewLeadMs: Long = 12_000L
    internal var flvTapSilenceTimeoutMs: Long = FLV_TAP_SILENCE_TIMEOUT_MS

    @kotlin.OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    fun startRecording(
        room: LiveRoom,
        stream: PlayableStream,
        streamRenewer: (suspend (PlayableStream) -> PlayableStream?)? = null
    ) {
        synchronized(sessionLock) {
            if (activeSession != null || startingRecording) return
            startingRecording = true
        }

        val startedAtMs = System.currentTimeMillis()
        val isHls = isHlsStream(stream)
        val baseStem = buildFileStem(room, startedAtMs)

        val session: ActiveRecordingSession
        try {
            val flvTapQueue = if (!isHls && tapProvider != null) FlvTapEventQueue() else null
            val flvAttachment = if (flvTapQueue != null) {
                tapProvider?.attachFlvTap(room, stream, flvTapQueue)
            } else {
                null
            }

            val hlsTapQueue = if (isHls && tapProvider != null && !stream.hasExternalDemuxedAudio) {
                HlsTapEventQueue()
            } else {
                null
            }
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

            session = ActiveRecordingSession(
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
            flvTapQueue?.onLateEventAfterClose = {
                if (!session.stopRequested.get()) {
                    session.recordUnrecoverableGap("共享 FLV 分流切换时存在迟到未落盘标签")
                }
            }
            flvTapQueue?.onEventUndelivered = {
                if (!session.stopRequested.get()) {
                    session.recordUnrecoverableGap("共享 FLV 分流队列事件未送达，录制存在画面/音频丢帧")
                }
            }
            hlsTapQueue?.onLateEventAfterClose = {
                if (!session.stopRequested.get()) {
                    session.recordUnrecoverableGap("共享分流切换时存在迟到未落盘分片")
                }
            }
            hlsTapQueue?.onEventUndelivered = { ev ->
                if (!session.stopRequested.get()) {
                    val reason = if (ev is HlsTapEvent.MediaSegmentDropped) {
                        HlsStreamTapHub.parseDropReason(ev.reason).first
                    } else {
                        "共享 HLS 分流队列事件未送达，部分分片未能写入"
                    }
                    session.recordUnrecoverableGap(reason)
                }
            }
            session.activeTapSubscription = flvAttachment?.subscription ?: hlsAttachment?.subscription

            synchronized(sessionLock) {
                activeSession = session
                _state.value = RecordingState.Recording(
                    fileName = initialFileName,
                    startedAtMs = startedAtMs,
                    bytesWritten = 0L,
                    durationSec = 0L
                )
                startingRecording = false
            }
        } catch (t: Throwable) {
            synchronized(sessionLock) {
                startingRecording = false
            }
            throw t
        }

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
                synchronized(sessionLock) {
                    if (activeSession === session && !session.stopRequested.get()) {
                        _state.value = RecordingState.Recording(
                            fileName = session.currentFileName,
                            startedAtMs = startedAtMs,
                            bytesWritten = session.bytesWritten.get(),
                            durationSec = elapsedSec
                        )
                    }
                }
            }
        }

        // Even a Stop before dispatch must enter finally to clear activeSession and
        // release waiters. A shared tap may already have queued media to drain.
        session.workerJob = recorderScope.launch(start = CoroutineStart.ATOMIC) {
            try {
                if (!isActive || (!session.usesSharedTap && session.stopRequested.get())) return@launch
                if (isHls) {
                    recordHlsUnifiedLoop(session)
                } else if (tapProvider != null) {
                    recordSharedTapFlvLoop(session)
                } else {
                    recordStandaloneFlvLoop(session)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (changed: FlvCodecChangedException) {
                session.recordUnrecoverableGap(changed.message.orEmpty())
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
     * Signals the active recording session to stop immediately without blocking the caller thread
     * and returns its unique session ID (or `null` when idle).
     *
     * Pass the returned session ID to [stopRecording] and [resetState] so a delayed stop coroutine
     * for an earlier recording can never stop or reset a newer recording session.
     *
     * Must be invoked before `playerController.stop()` when closing a live room so the recorder
     * knows playback teardown is intentional and never triggers a standalone fallback HTTP pull.
     */
    @JvmOverloads
    fun prepareStop(reason: RecordingStopReason = RecordingStopReason.USER_STOP): String? {
        val session = synchronized(sessionLock) { activeSession } ?: return null
        session.requestStop(reason)
        return session.sessionId
    }

    /**
     * Stops the active (or session-scoped [expectedSessionId]) recording, flushes and syncs
     * buffered bytes to `MediaStore` / disk, transitions [state] to [RecordingState.Saved], and
     * returns the completed [RecordedVideoItem].
     *
     * When [expectedSessionId] is non-null, ONLY that exact session is stopped/awaited — if another
     * recording session has already started, the newer session is never touched and this call
     * returns the saved item belonging to [expectedSessionId] (or `null` if unknown/unsaved).
     */
    @JvmOverloads
    fun stopRecording(expectedSessionId: String? = null): RecordedVideoItem? {
        val session = synchronized(sessionLock) {
            val current = activeSession
            if (expectedSessionId != null && current?.sessionId != expectedSessionId) {
                return completedRecordings[expectedSessionId]
            }
            current ?: return (_state.value as? RecordingState.Saved)?.item
        }
        session.requestStop()
        session.doneLatch.await(4, TimeUnit.SECONDS)
        return session.savedItem
    }

    /**
     * Resets terminal [RecordingState.Saved] / [RecordingState.Failed] back to [RecordingState.Idle]
     * when no recording is active.
     *
     * When [expectedSessionId] is provided, the reset is ignored if another recording session is
     * active or has completed since [expectedSessionId] finished.
     */
    @JvmOverloads
    fun resetState(expectedSessionId: String? = null) {
        synchronized(sessionLock) {
            if (activeSession != null) return
            if (expectedSessionId != null && lastCompletedSessionId != expectedSessionId) {
                return
            }
            lastCompletedSessionId = null
            _state.value = RecordingState.Idle
        }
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
            bytesCounter = session.bytesWritten,
            onWriteError = { session.recordSinkWriteError(it) }
        )
        session.countingStream = countingWriter

        val muxer = FlvRecordingMuxer { gapMs ->
            session.recordUnrecoverableGap("续录时直播时间跳过约 ${gapMs} 毫秒，录像可能不完整")
        }
        session.flvTracks = muxer.tracks
        var currentStream = session.initialStream
        var tapQueue = session.currentFlvTapQueue ?: FlvTapEventQueue().also { session.currentFlvTapQueue = it }
        var tapAttachment = session.initialFlvAttachment
        if (tapAttachment != null) {
            muxer.onBootstrap(tapAttachment.initialBootstrap)
        }

        val standaloneSeedGen = AtomicLong(0L)
        var standaloneBridge: StandaloneFlvBridgeHandle? = null
        var standaloneBridgeCompletedAtMs = 0L
        var lastTapMediaAtMs = recorderMonotonicMs()
        var nextAttachProbeAtMs = 0L
        var detachedSinceMs = if (tapAttachment == null) recorderMonotonicMs() else 0L
        var pendingTapBootstrap: FlvTapBootstrap? = null
        var pendingTapHeader: FlvTapEvent.FlvHeader? = null
        var pendingTapScriptTag: FlvTapEvent.Tag? = null
        var pendingTapVideoSeqTag: FlvTapEvent.Tag? = null
        var pendingTapAudioSeqTag: FlvTapEvent.Tag? = null

        fun adoptActivatedRoute() {
            val route = tapAttachment?.latestStream?.invoke() ?: return
            if (isHlsStream(route) || route.currentQuality.isAudioOnly ||
                route.currentLine.videoCodec != session.initialStream.currentLine.videoCodec ||
                !StreamPlayerController.isSameLiveRoom(route, session.room, session.initialStream)
            ) return
            // A short resume may reuse exactly the same player request after the
            // independent bridge had to fall back to a different CDN.
            currentStream = route
        }

        fun clearPendingTapControlState() {
            pendingTapBootstrap = null
            pendingTapHeader = null
            pendingTapScriptTag = null
            pendingTapVideoSeqTag = null
            pendingTapAudioSeqTag = null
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
                    val before = muxer.emittedMediaBytes
                    muxer.onFlvTag(
                        sourceGeneration = ev.sourceGeneration,
                        raw = ev.raw,
                        type = ev.type,
                        timestampMs = ev.timestampMs,
                        ptsMs = ev.ptsMs,
                        isKeyframe = ev.isKeyframe,
                        isSequenceHeader = ev.isSequenceHeader,
                        segmentIndex = ev.segmentIndex,
                        out = countingWriter
                    )
                    val after = muxer.emittedMediaBytes
                    session.committedMediaBytes.set(after)
                    if (after > before) {
                        ev.attemptCommittedMediaBytes?.addAndGet(after - before)
                    }
                    countingWriter.maybePeriodicFlush()
                }

                is FlvTapEvent.SyncBarrier -> {
                    ev.done.complete(Unit)
                }

                is FlvTapEvent.TapDetached -> Unit
            }
        }

        fun consumeStandalone(bridge: StandaloneFlvBridgeHandle, event: FlvTapEvent) {
            // A speculative independent connection must not invalidate the original
            // GOP just by sending a header. Retain only its latest configuration
            // until the first picture that can actually take over the recording.
            val pending = bridge.preroll
            if (pending != null) {
                if (event is FlvTapEvent.SyncBarrier) {
                    event.done.complete(Unit)
                    return
                }
                if (!pending.ready(event)) return
                bridge.preroll = null
                pending.header?.let { applyTapEventToMuxer(it) }
                pending.script?.let { applyTapEventToMuxer(it) }
                pending.video?.let { applyTapEventToMuxer(it) }
                pending.audio?.let { applyTapEventToMuxer(it) }
            }
            applyTapEventToMuxer(event)
        }

        // Keep each independent pull's backlog separate. A delayed sender from a
        // previous call must never appear in a later pause/resume cycle.
        fun stopStandaloneBridge(handover: Boolean = false, drain: Boolean = true) {
            val active = standaloneBridge ?: return
            standaloneBridge = null
            standaloneBridgeCompletedAtMs = 0L
            session.standalonePullJob = null
            active.cancelAndClose()
            if (drain) {
                active.latestStream?.let { currentStream = it }
                // The producer is sealed. Consume all complete tags that reached
                // the queue before handover or Stop, including the final AAC packet.
                while (true) {
                    val event = active.events.tryReceive().getOrNull() ?: break
                    consumeStandalone(active, event)
                }
                if (active.skippedSharedMedia && active.preroll != null) {
                    // A reset broke continuity and neither source supplied a new
                    // reference picture. This also matters for Stop before handoff.
                    muxer.onOverflowDrop()
                    session.recordUnrecoverableGap("续录交接期间缺少可用关键帧，部分内容未能录入")
                }
            }
            if (handover && !session.stopRequested.get()) {
                AppLog.i(LOG_TAG, "Closed standalone FLV bridge and resumed shared tap: session=${session.sessionId}")
            }
        }

        fun stopStandaloneBridgeAndReplayPendingTapControl(originalContinues: Boolean = false) {
            stopStandaloneBridge(handover = true, drain = !originalContinues)
            pendingTapBootstrap?.let { muxer.onBootstrap(it) }
            pendingTapHeader?.let { muxer.onFlvHeader(it.sourceGeneration, it.headerBytes) }
            pendingTapScriptTag?.let { applyTapEventToMuxer(it) }
            pendingTapVideoSeqTag?.let { applyTapEventToMuxer(it) }
            pendingTapAudioSeqTag?.let { applyTapEventToMuxer(it) }
            clearPendingTapControlState()
        }

        fun consumeShared(queue: FlvTapEventQueue, ev: FlvTapEvent) {
            queue.onEventConsumed(ev)
            when (ev) {
                is FlvTapEvent.SourceReset -> {
                    // Headers and repeated source resets during a reconnect are
                    // not proof that audio or video resumed.
                    detachedSinceMs = 0L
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
                        val bridge = standaloneBridge
                        if (bridge != null) {
                            val originalContinues = bridge.preroll != null && !bridge.skippedSharedMedia &&
                                pendingTapBootstrap == null && pendingTapHeader == null &&
                                muxer.canContinueSource(ev.sourceGeneration, ev.segmentIndex)
                            if (!originalContinues &&
                                (muxer.needsVideoAnchor || pendingTapVideoSeqTag != null ||
                                    pendingTapBootstrap?.hasVideoTrack == true) &&
                                (ev.type != FlvConstants.TAG_VIDEO || !ev.isKeyframe)
                            ) {
                                bridge.skippedSharedMedia = true
                                return
                            }
                            stopStandaloneBridgeAndReplayPendingTapControl(originalContinues)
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

                is FlvTapEvent.SyncBarrier -> {
                    ev.done.complete(Unit)
                }

                is FlvTapEvent.TapDetached -> {
                    if (detachedSinceMs == 0L) {
                        detachedSinceMs = recorderMonotonicMs()
                    }
                }
            }
        }

        fun drainFlvTapQueue(queue: FlvTapEventQueue, finalDrain: Boolean = false) {
            if (queue.consumeOverflowDropped()) {
                session.recordUnrecoverableGap("共享 FLV 分流队列溢出，录制存在画面/音频丢帧")
                AppLog.w(
                    LOG_TAG,
                    "FLV tap queue overflow drop: session=${session.sessionId} (video recovery handled in send order)"
                )
            }
            if (queue.consumeUndeliveredDropped()) {
                session.recordUnrecoverableGap("共享 FLV 分流队列事件未送达，录制存在画面/音频丢帧")
                if (standaloneBridge == null) {
                    muxer.onOverflowDrop()
                }
            }
            while (finalDrain || !session.stopRequested.get()) {
                val ev = queue.channel.tryReceive().getOrNull() ?: break
                consumeShared(queue, ev)
            }
        }

        try {
            while (!session.stopRequested.get()) {
                val now = recorderMonotonicMs()
                drainFlvTapQueue(tapQueue)
                if (session.stopRequested.get()) break

                val attached = tapAttachment != null &&
                    tapAttachment.subscription.isAttached &&
                    !tapQueue.detached.get()
                // A detached standalone pull can deliver hundreds of tags per second.
                // Bound probes independently of the packet rate while keeping an
                // immediate first chance to reattach after a detach.
                val tryAttach = !attached && now >= nextAttachProbeAtMs
                if (tryAttach) nextAttachProbeAtMs = now + FLV_REATTACH_PROBE_MS
                if (tryAttach && !session.stopRequested.get() &&
                    provider.isActivelyStreamingForTap(session.room, currentStream)
                ) {
                    adoptActivatedRoute()
                    quietly { tapAttachment?.subscription?.close() }
                    tapAttachment = null
                    session.activeTapSubscription = null
                    tapQueue.markClosed()
                    drainFlvTapQueue(tapQueue, finalDrain = true)
                    if (session.stopRequested.get()) break
                    val freshQueue = FlvTapEventQueue(
                        onLateEventAfterClose = {
                            if (!session.stopRequested.get()) {
                                session.recordUnrecoverableGap("共享 FLV 分流切换时存在迟到未落盘标签")
                            }
                        },
                        onEventUndelivered = {
                            if (!session.stopRequested.get()) {
                                session.recordUnrecoverableGap("共享 FLV 分流队列事件未送达，录制存在画面/音频丢帧")
                            }
                        }
                    )
                    val reattached = provider.attachFlvTap(session.room, currentStream, freshQueue)
                    if (reattached != null) {
                        session.currentFlvTapQueue = freshQueue
                        session.activeTapSubscription = reattached.subscription
                        tapQueue = freshQueue
                        tapAttachment = reattached
                        nextAttachProbeAtMs = 0L
                        detachedSinceMs = 0L
                        clearPendingTapControlState()
                        if (standaloneBridge == null) muxer.onBootstrap(reattached.initialBootstrap)
                        else pendingTapBootstrap = reattached.initialBootstrap
                    }
                }

                // Drain all queued player tap events
                drainFlvTapQueue(tapQueue)

                if (session.stopRequested.get()) break

                val isCurrentlyAttached = tapAttachment != null &&
                    tapAttachment.subscription.isAttached &&
                    !tapQueue.detached.get()
                if (!isCurrentlyAttached && detachedSinceMs == 0L) {
                    detachedSinceMs = now
                }

                val nowMono = recorderMonotonicMs()
                val idleMs = (nowMono - lastTapMediaAtMs).coerceAtLeast(0L)
                val shouldRunStandalone = when {
                    session.stopRequested.get() || standaloneBridge != null -> false
                    // A player can stay BUFFERING/playWhenReady through several
                    // network retries. Give it a full startup window to deliver data.
                    isCurrentlyAttached -> idleMs >= flvTapSilenceTimeoutMs ||
                        (idleMs >= FLV_PAUSE_FALLBACK_IDLE_MS &&
                            !provider.isActivelyStreamingForTap(session.room, currentStream))
                    else -> {
                        val detachedElapsed = (nowMono - detachedSinceMs).coerceAtLeast(0L)
                        detachedElapsed >= TAP_DETACH_FALLBACK_GRACE_MS
                    }
                }

                if (shouldRunStandalone && standaloneBridge == null && !session.stopRequested.get()) {
                    adoptActivatedRoute()
                    AppLog.i(
                        LOG_TAG,
                        "Switching FLV recording to standalone HTTP bridge: session=${session.sessionId} attached=$isCurrentlyAttached idleMs=$idleMs"
                    )
                    val bridgeHandle = launchStandaloneFlvBridge(
                        session = session,
                        initialStream = currentStream,
                        generationAllocator = standaloneSeedGen
                    )
                    if (muxer.headerEmitted && !muxer.waitingKeyframe && muxer.needsVideoAnchor) {
                        bridgeHandle.preroll = FlvBridgePreroll()
                    }
                    standaloneBridge = bridgeHandle
                    standaloneBridgeCompletedAtMs = 0L
                    session.standalonePullJob = bridgeHandle.job
                }

                val bridge = standaloneBridge
                if (bridge != null) {
                    val standaloneEvents = bridge.events
                    var processedStandalone = false
                    while (!session.stopRequested.get()) {
                        if (tapQueue.lastMediaArrivalAtMs.get() > lastTapMediaAtMs &&
                            provider.isActivelyStreamingForTap(session.room, currentStream)
                        ) {
                            break
                        }
                        val stEv = standaloneEvents.tryReceive().getOrNull() ?: break
                        processedStandalone = true
                        consumeStandalone(bridge, stEv)
                    }
                    if (!session.stopRequested.get() && !processedStandalone) {
                        if (bridge.job?.isCompleted == true) {
                            // Drain any trailing events emitted right before bridge completion
                            while (true) {
                                val rem = standaloneEvents.tryReceive().getOrNull() ?: break
                                consumeStandalone(bridge, rem)
                            }
                            // Never restart an exhausted bridge in a tight loop just
                            // because the stalled player still reports playWhenReady.
                            val tapDeliveringLiveNow = isCurrentlyAttached &&
                                (tapQueue.lastMediaArrivalAtMs.get() > lastTapMediaAtMs ||
                                    (recorderMonotonicMs() - lastTapMediaAtMs < flvTapSilenceTimeoutMs &&
                                        provider.isActivelyStreamingForTap(session.room, currentStream)))
                            if (tapDeliveringLiveNow) {
                                stopStandaloneBridgeAndReplayPendingTapControl()
                            } else {
                                val nowAfterComplete = recorderMonotonicMs()
                                if (isCurrentlyAttached && standaloneBridgeCompletedAtMs == 0L) {
                                    standaloneBridgeCompletedAtMs = nowAfterComplete
                                }
                                val waitElapsed = if (isCurrentlyAttached) {
                                    (nowAfterComplete - standaloneBridgeCompletedAtMs).coerceAtLeast(0L)
                                } else {
                                    TAP_DETACH_FALLBACK_GRACE_MS
                                }
                                if (waitElapsed >= TAP_DETACH_FALLBACK_GRACE_MS) {
                                    // Standalone bridge exhausted retries / ended abnormally while player is
                                    // detached OR remains paused without delivering live FLV frames: clear the
                                    // dead handle and finalize cleanly instead of hanging forever in Recording.
                                    val reason = bridge.failureReason ?: "独立 FLV 续录连接已中断"
                                    standaloneBridge = null
                                    standaloneBridgeCompletedAtMs = 0L
                                    session.standalonePullJob = null
                                    bridge.cancelAndClose()
                                    if (!session.stopRequested.get()) {
                                        if (session.failureReason.isNullOrBlank()) {
                                            session.failureReason = reason
                                        }
                                        if (session.unrecoverableGapCount.get() == 0L) {
                                            session.recordUnrecoverableGap("独立 FLV 续录中断：$reason")
                                        }
                                    }
                                    break
                                } else {
                                    awaitSleepOrStop(session, minOf(40L, TAP_DETACH_FALLBACK_GRACE_MS - waitElapsed))
                                }
                            }
                        } else {
                            // The tap or producer completion wakes us immediately.
                            // Only an unattached player requires a reattach probe.
                            select<Unit> {
                                session.stopSignal.onAwait { }
                                tapQueue.channel.onReceiveCatching { result ->
                                    result.getOrNull()?.let { consumeShared(tapQueue, it) }
                                }
                                standaloneEvents.onReceiveCatching { result ->
                                    result.getOrNull()?.let { consumeStandalone(bridge, it) }
                                }
                                bridge.job?.let { it.onJoin { } }
                                if (!isCurrentlyAttached) onTimeout(FLV_REATTACH_PROBE_MS) { }
                            }
                        }
                    }
                } else {
                    val waitMs = if (isCurrentlyAttached) {
                        (FLV_PAUSE_FALLBACK_IDLE_MS - idleMs).takeIf { it > 0 } ?: 200L
                    } else FLV_REATTACH_PROBE_MS
                    tapQueue.receiveOrTimeout(waitMs)?.let { consumeShared(tapQueue, it) }
                }
            }

            // Lossless final drain of any tap tags queued prior to prepareStop()/stopRecording()
            quietly { tapAttachment?.subscription?.close() }
            tapQueue.markClosed()
            drainFlvTapQueue(tapQueue, finalDrain = true)
            stopStandaloneBridge()
        } finally {
            if (session.sinkWriteError == null) {
                try {
                    muxer.flushPendingKey()
                    session.committedMediaBytes.set(muxer.emittedMediaBytes)
                } catch (error: IOException) {
                    session.recordSinkWriteError(error)
                }
            }
            session.sharedFlvDurationMs = muxer.outputDurationMs
            // On a failed write or incompatible stream, never append further data.
            stopStandaloneBridge(drain = false)
            quietly { tapAttachment?.subscription?.close() }
            tapQueue.markClosed()
        }
    }

    /** Owned solely by the recording worker. Keep at most one header per type. */
    private class FlvBridgePreroll {
        var header: FlvTapEvent.FlvHeader? = null
        var script: FlvTapEvent.Tag? = null
        var video: FlvTapEvent.Tag? = null
        var audio: FlvTapEvent.Tag? = null
        private var generation = 0L

        fun ready(event: FlvTapEvent): Boolean {
            val source = when (event) {
                is FlvTapEvent.FlvHeader -> event.sourceGeneration
                is FlvTapEvent.Tag -> event.sourceGeneration
                else -> return false
            }
            if (generation != source) {
                generation = source
                header = null
                script = null
                video = null
                audio = null
            }
            when (event) {
                is FlvTapEvent.FlvHeader -> header = event
                is FlvTapEvent.Tag -> when {
                    event.type == FlvConstants.TAG_SCRIPT -> script = event
                    event.type == FlvConstants.TAG_VIDEO && event.isSequenceHeader -> video = event
                    event.type == FlvConstants.TAG_AUDIO && event.isSequenceHeader -> audio = event
                    event.type == FlvConstants.TAG_VIDEO && event.isKeyframe -> return true
                }
            }
            return false
        }
    }

    private class StandaloneFlvBridgeHandle(private val session: ActiveRecordingSession) {
        var preroll: FlvBridgePreroll? = null
        var skippedSharedMedia = false
        val aborted = AtomicBoolean(false)
        val events = Channel<FlvTapEvent>(capacity = 128)
        @Volatile var latestStream: PlayableStream? = null
        private val activeConnRef = AtomicReference<OpenedFlvConnection?>(null)

        @Volatile
        var job: Job? = null

        @Volatile
        var failureReason: String? = null

        fun setConnection(conn: OpenedFlvConnection?) {
            if (conn != null) latestStream = conn.activatedStream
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
                job?.cancel()
                // There is at most one independent pull in an FLV session.
                // Include requests still waiting on headers or renewal prefetch.
                session.cancelRegisteredCalls()
                events.close()
                activeConnRef.getAndSet(null)?.closeQuietly(session)
            }
        }
    }

    private fun launchStandaloneFlvBridge(
        session: ActiveRecordingSession,
        initialStream: PlayableStream,
        generationAllocator: AtomicLong
    ): StandaloneFlvBridgeHandle {
        val handle = StandaloneFlvBridgeHandle(session)
        val outEvents = handle.events
        handle.job = recorderScope.launch {
            var currentGen = generationAllocator.decrementAndGet()
            var currentAttemptCommittedMediaBytes = AtomicLong(0L)
            var demuxer = FlvDemuxer()
            var headerSent = false
            var sentMediaTagInAttempt = false
            try {
                pullStandaloneFlvStream(
                    session = session,
                    initialStream = initialStream,
                    isAborted = { handle.aborted.get() },
                    onConnectionChanged = { handle.setConnection(it) },
                    committedMediaBytes = { currentAttemptCommittedMediaBytes.get() },
                    onAttemptEnded = {
                        if (sentMediaTagInAttempt && !handle.aborted.get() && !session.stopRequested.get()) {
                            val barrier = FlvTapEvent.SyncBarrier()
                            outEvents.send(barrier)
                            withTimeoutOrNull(250L) {
                                select<Unit> {
                                    barrier.done.onAwait { }
                                    session.stopSignal.onAwait { }
                                }
                            }
                        }
                    },
                    onContinuationSegment = {
                        currentGen = generationAllocator.decrementAndGet()
                        currentAttemptCommittedMediaBytes = AtomicLong(0L)
                        demuxer = FlvDemuxer()
                        headerSent = false
                        sentMediaTagInAttempt = false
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
                            if (!tag.isSequenceHeader &&
                                (tag.type == FlvConstants.TAG_VIDEO || tag.type == FlvConstants.TAG_AUDIO)
                            ) {
                                sentMediaTagInAttempt = true
                            }
                            outEvents.send(
                                FlvTapEvent.Tag(
                                    sourceGeneration = currentGen,
                                    raw = tag.raw,
                                    type = tag.type,
                                    timestampMs = tag.timestampMs,
                                    ptsMs = tag.ptsMs,
                                    isKeyframe = tag.isKeyframe,
                                    isSequenceHeader = tag.isSequenceHeader,
                                    accountedBytes = 0,
                                    attemptCommittedMediaBytes = currentAttemptCommittedMediaBytes
                                )
                            )
                        }
                    }
                )
                if (!handle.aborted.get() && !session.stopRequested.get() && handle.failureReason == null) {
                    val reason = "独立 FLV 续录流意外结束"
                    handle.failureReason = reason
                    session.recordUnrecoverableGap("独立 FLV 续录中断：$reason")
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (!handle.aborted.get() && !session.stopRequested.get()) {
                    val reason = e.localizedMessage?.takeIf { it.isNotBlank() } ?: "独立 FLV 续录流中断"
                    handle.failureReason = reason
                    session.recordUnrecoverableGap("独立 FLV 续录中断：$reason")
                    AppLog.w(
                        LOG_TAG,
                        "Standalone FLV bridge ended: session=${session.sessionId} err=${LogSanitizer.sanitize(reason)}"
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
            bytesCounter = session.bytesWritten,
            onWriteError = { session.recordSinkWriteError(it) }
        )
        session.countingStream = countingWriter

        val tracks = FlvRecordingTracks()
        session.flvTracks = tracks
        val splicer = FlvTagSplicer(
            enableAvSync = false,
            onHeaderEmitted = tracks::header,
            onTagSliceEmitted = { data, offset, length, type, ts, _, _, isSequenceHeader ->
                tracks.tag(data, offset, length, type, ts, isSequenceHeader)
                if (!isSequenceHeader && (type == FlvConstants.TAG_VIDEO || type == FlvConstants.TAG_AUDIO)) {
                    session.committedMediaBytes.addAndGet(length.toLong())
                }
            }
        )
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
            if (session.sinkWriteError == null) {
                try {
                    splicer.flushPendingHeader(countingWriter)
                } catch (t: Throwable) {
                    session.recordSinkWriteError(t)
                }
            }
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
        committedMediaBytes: () -> Long = { session.committedMediaBytes.get() },
        onAttemptEnded: suspend () -> Unit = {},
        onContinuationSegment: () -> Unit,
        onChunkRead: suspend (ByteArray, Int) -> Unit
    ) {
        val scratch = ByteArray(32 * 1024)
        var currentStream = initialStream
        var renewalSource = initialStream
        var opened: OpenedFlvConnection? = null
        var prefetchJob: Deferred<OpenedFlvConnection?>? = null
        val prefetchBackoff = FlvPrefetchBackoff()
        var renewFailures = 0
        var lastFailure: IOException? = null
        var mediaBytesBeforeAttempt = committedMediaBytes()
        var committedMediaInCurrentAttempt = false

        fun beginAttemptMediaTracking() {
            prefetchBackoff.reset()
            mediaBytesBeforeAttempt = committedMediaBytes()
            committedMediaInCurrentAttempt = false
        }

        fun updateCommittedMediaProgress(): Boolean {
            if (!committedMediaInCurrentAttempt && committedMediaBytes() > mediaBytesBeforeAttempt) {
                committedMediaInCurrentAttempt = true
                renewFailures = 0
                lastFailure = null
            }
            return committedMediaInCurrentAttempt
        }

        suspend fun shouldStop(): Boolean =
            !coroutineContext.isActive || isAborted() || session.stopRequested.get()

        // A shared tap may have played through several URL expirations before the
        // first standalone connection. Its initial URL needs the same recovery as EOF.
        suspend fun renewConnection(): OpenedFlvConnection? {
            while (!shouldStop() && renewFailures < MAX_RECORDER_RENEW_FAILURES) {
                awaitRecordingNetwork(session, flv = true)
                if (shouldStop()) return null
                val renewer = session.streamRenewer
                    ?: throw lastFailure ?: IOException("FLV 直播流意外中断")
                if (renewFailures > 0) awaitSleepOrStop(session, 500L)
                if (shouldStop()) return null
                val next = try {
                    val fresh = renewer(renewalSource)
                    if (fresh != null && !shouldStop()) openFlvCandidate(session, fresh, startIndex = 0, isAborted = isAborted) else null
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    lastFailure = e as? IOException ?: IOException(e.localizedMessage ?: e.javaClass.simpleName, e)
                    null
                }
                if (shouldStop()) {
                    next?.closeQuietly(session)
                    return null
                }
                if (next != null) {
                    // Reset the failure budget only once media reaches the sink.
                    lastFailure = null
                    return next
                }
                renewFailures++
            }
            if (!shouldStop()) throw lastFailure ?: IOException("FLV 直播流中断，重试续流已耗尽")
            return null
        }

        try {
            if (shouldStop()) return
            opened = try {
                openFlvCandidate(session, currentStream, startIndex = 0, isAborted = isAborted)
            } catch (e: IOException) {
                if (shouldStop()) return
                lastFailure = e
                val renewed = renewConnection() ?: return
                currentStream = renewed.stream
                renewed
            }
            onConnectionChanged(opened)
            beginAttemptMediaTracking()

            while (!shouldStop()) {
                val activeConn = opened ?: break
                renewalSource = activeConn.activatedStream
                if (session.streamRenewer != null && prefetchJob == null) {
                    val trigger = activeConn.prefetchAtMonoMs
                    if (trigger != null && recorderMonotonicMs().let { it >= trigger && prefetchBackoff.permits(it) }) {
                        prefetchJob = recorderScope.async {
                            runCatchingCancellable {
                                val renewed = session.streamRenewer.invoke(activeConn.activatedStream)
                                    ?: return@runCatchingCancellable null
                                if (!isActive || isAborted() || session.stopRequested.get()) {
                                    return@runCatchingCancellable null
                                }
                                val prefetched = openFlvCandidate(session, renewed, startIndex = 0, isAborted = isAborted)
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
                        onContinuationSegment()
                        beginAttemptMediaTracking()
                        continue
                    } else {
                        prefetchBackoff.failed(recorderMonotonicMs())
                    }
                }

                val n = try {
                    activeConn.inputStream.read(scratch)
                } catch (e: IOException) {
                    if (shouldStop()) break
                    lastFailure = e
                    -1
                }

                if (n > 0) {
                    onChunkRead(scratch, n)
                    updateCommittedMediaProgress()
                    continue
                }

                if (shouldStop()) break
                onAttemptEnded()
                updateCommittedMediaProgress()
                onConnectionChanged(null)
                activeConn.closeQuietly(session)
                opened = null

                if (!committedMediaInCurrentAttempt) {
                    renewFailures += 1
                    if (lastFailure == null) {
                        lastFailure = IOException("FLV 直播流未输出有效音视频数据即断开")
                    }
                    session.recordUnrecoverableGap("FLV 直播流未输出有效音视频数据即断开")
                }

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
                if (renewFailures >= MAX_RECORDER_RENEW_FAILURES) {
                    fromPrefetch?.closeQuietly(session)
                    if (!shouldStop()) {
                        throw lastFailure ?: IOException("FLV 直播流中断，重试续流已耗尽")
                    }
                    break
                }
                if (fromPrefetch != null) {
                    opened = fromPrefetch
                    onConnectionChanged(fromPrefetch)
                    currentStream = fromPrefetch.stream
                    lastFailure = null
                    onContinuationSegment()
                    beginAttemptMediaTracking()
                    continue
                }

                val elapsedMs = (recorderMonotonicMs() - activeConn.startedMonoMs).coerceAtLeast(0L)
                if (!shouldStop() &&
                    elapsedMs < 45_000L &&
                    activeConn.candidateIndex + 1 < activeConn.candidates.size
                ) {
                    val failover = try {
                        openFlvCandidate(session, currentStream, startIndex = activeConn.candidateIndex + 1, isAborted = isAborted)
                    } catch (e: IOException) {
                        lastFailure = e
                        null
                    }
                    if (shouldStop()) {
                        failover?.closeQuietly(session)
                        break
                    }
                    if (failover != null) {
                        opened = failover
                        onConnectionChanged(failover)
                        lastFailure = null
                        onContinuationSegment()
                        beginAttemptMediaTracking()
                        continue
                    }
                }

                val next = renewConnection() ?: break
                opened = next
                onConnectionChanged(next)
                currentStream = next.stream
                onContinuationSegment()
                beginAttemptMediaTracking()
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

        var tapQueue: HlsTapEventQueue? = if (provider != null && !currentStream.hasExternalDemuxedAudio) {
            session.currentHlsTapQueue ?: HlsTapEventQueue(
                onLateEventAfterClose = {
                    if (!session.stopRequested.get()) {
                        session.recordUnrecoverableGap("共享分流切换时存在迟到未落盘分片")
                    }
                },
                onEventUndelivered = { ev ->
                    if (!session.stopRequested.get()) {
                        val reason = if (ev is HlsTapEvent.MediaSegmentDropped) {
                            HlsStreamTapHub.parseDropReason(ev.reason).first
                        } else {
                            "共享 HLS 分流队列事件未送达，部分分片未能写入"
                        }
                        session.recordUnrecoverableGap(reason)
                    }
                }
            ).also { session.currentHlsTapQueue = it }
        } else {
            null
        }
        var tapAttachment = if (provider != null && !currentStream.hasExternalDemuxedAudio) {
            session.initialHlsAttachment
        } else {
            quietly { session.initialHlsAttachment?.subscription?.close() }
            session.activeTapSubscription = null
            null
        }
        val tracker = HlsSegmentTracker()
        val handoff = if (provider != null) HlsHandoffHistory() else null

        var currentSourceScopeKey: String? = null
        var currentSourceScopeRevision: Long = 0L
        var highestSeenTapGeneration: Long = 0L
        var highestSeenScopeRevision: Long = 0L
        var lastTapSourceGeneration: Long? = null
        var lastTapNormalizedPlaylistUrl: String? = null
        var pendingRenewalPreviousMediaUrl: String? = null
        var standaloneScopeEpoch = 0L

        fun buildLedgerScopeKey(scopeKey: String, scopeRevision: Long): String =
            HlsStreamTapHub.buildRevisionedScopeKey(scopeKey, scopeRevision)

        fun activeLedgerScopeKey(): String =
            buildLedgerScopeKey(currentSourceScopeKey.orEmpty(), currentSourceScopeRevision)

        fun acceptTapScope(sourceGeneration: Long, sourceScopeRevision: Long = 0L): Boolean {
            if (sourceGeneration > 0L && sourceGeneration < highestSeenTapGeneration) {
                return false
            }
            if (sourceScopeRevision > 0L && sourceScopeRevision < highestSeenScopeRevision) {
                return false
            }
            if (sourceGeneration > highestSeenTapGeneration) {
                highestSeenTapGeneration = sourceGeneration
            }
            if (sourceScopeRevision > highestSeenScopeRevision) {
                highestSeenScopeRevision = sourceScopeRevision
            }
            return true
        }

        fun recordObservedTapScope(scopeKey: String) {
            val parsedTap = parseTapSourceScopeKey(scopeKey) ?: return
            if (parsedTap.first > highestSeenTapGeneration) {
                highestSeenTapGeneration = parsedTap.first
            }
            lastTapSourceGeneration = parsedTap.first
            if (parsedTap.second.isNotEmpty()) {
                lastTapNormalizedPlaylistUrl = parsedTap.second
            }
        }

        fun recordDropAlert(rawReason: String) {
            val (displayReason, recoveryKey) = HlsStreamTapHub.parseDropReason(rawReason)
            if (recoveryKey.isNullOrEmpty()) {
                session.recordUnrecoverableGap(displayReason)
            } else {
                if (recoveryKey.startsWith("init:")) {
                    val initKey = recoveryKey.removePrefix("init:")
                    if (tracker.isInitMapSatisfied(initKey)) {
                        return
                    }
                }
                val parsedSeg = parseSegmentRecoveryKey(recoveryKey)
                if (parsedSeg != null) {
                    val segScope = parsedSeg.ledgerScopeKey
                    val matchesActiveScope = segScope.isNullOrEmpty() || segScope == activeLedgerScopeKey()
                    if (matchesActiveScope && tracker.hasAlreadyCommittedDedupKey(
                            parsedSeg.dedupKey, parsedSeg.sequenceNumber, parsedSeg.partIndex
                        )
                    ) {
                        return
                    }
                    val seqNum = parsedSeg.sequenceNumber
                    if (seqNum != null && !segScope.isNullOrEmpty()) {
                        val partIdx = parsedSeg.partIndex
                        val alreadyCovered = if (partIdx != null) {
                            tracker.isPartSegmentAlreadyCovered(
                                sequenceNumber = seqNum,
                                partIndex = partIdx,
                                dedupKey = parsedSeg.dedupKey,
                                sourceScopeKey = segScope
                            )
                        } else {
                            tracker.isFullSegmentAlreadyCovered(
                                sequenceNumber = seqNum,
                                dedupKey = parsedSeg.dedupKey,
                                sourceScopeKey = segScope
                            )
                        }
                        if (alreadyCovered) {
                            return
                        }
                    }
                }
                session.recordRecoverableGap(recoveryKey, displayReason)
            }
        }

        var tapIncompatibleExternalAudio =
            currentStream.hasExternalDemuxedAudio ||
                tapAttachment?.initialBootstrap?.hasIncompatibleExternalAudio == true
        var requireMasterMuxedProof = tapIncompatibleExternalAudio
        if (tapIncompatibleExternalAudio) {
            quietly { tapAttachment?.subscription?.close() }
            tapAttachment = null
            session.activeTapSubscription = null
        } else if (tapAttachment != null) {
            val boot = tapAttachment.initialBootstrap
            acceptTapScope(boot.sourceGeneration, boot.sourceScopeRevision)
            if (boot.sourceScopeKey.isNotEmpty()) {
                currentSourceScopeKey = boot.sourceScopeKey
                currentSourceScopeRevision = boot.sourceScopeRevision
                tracker.setActiveScopeKeyIfUnset(
                    buildLedgerScopeKey(boot.sourceScopeKey, boot.sourceScopeRevision)
                )
                recordObservedTapScope(boot.sourceScopeKey)
            }
            tracker.cacheInitMap(boot.initMapCacheKey, boot.initMapBytes, boot.initMapCommitVersion)
            tracker.recordPublishedSegmentPartSpecs(boot.publishedSegmentPartSpecs)
        }

        var resolvedIsFmp4: Boolean? = null
        val pendingInitialTapSegments = ArrayList<HlsTappedSegment>()
        val pendingStopDrainEvents = ArrayList<HlsTapEvent>()
        var hasRescuedStopMedia = false
        var prefetchedInitialMedia: HlsPlaylistParser.HlsParsedPlaylist.Media? = null
        var pendingEndListProbeMedia: HlsPlaylistParser.HlsParsedPlaylist.Media? = null
        val prefetchedStandaloneInitBytesByRawKey = LinkedHashMap<String, ByteArray>(2)
        val prefetchedStandaloneMediaSlabsByDedupKey = LinkedHashMap<String, StagedHlsBytes>(2)
        val probedConflictingStandaloneDedupKeys =
            object : LinkedHashMap<String, Boolean>(16, 0.75f, true) {
                override fun removeEldestEntry(
                    eldest: MutableMap.MutableEntry<String, Boolean>?
                ): Boolean = size > MAX_COLD_START_CONFLICT_KEYS
            }
        var ambiguousColdStartProbeRounds = 0
        var standaloneMasterDefinedVariables: Map<String, String> = emptyMap()
        var lastStandaloneParsedMediaPlaylist: HlsPlaylistParser.HlsParsedPlaylist.Media? = null
        var triedInitialRenewal = false

        suspend fun renewHlsPlaylist(initial: Boolean = false): Boolean {
            val renewer = session.streamRenewer ?: return false
            if (session.stopRequested.get()) return false
            val fresh = runCatchingCancellable { renewer(currentStream) }.getOrNull() ?: return false
            val renewed = hlsRecordingRoute(currentStream, fresh) ?: return false
            if (session.stopRequested.get()) return false
            // Defer resolving overlap until the final media playlist is known. There is
            // no previous media timeline to reconcile during the initial container probe.
            if (!initial && pendingRenewalPreviousMediaUrl == null) {
                pendingRenewalPreviousMediaUrl = lastTapNormalizedPlaylistUrl?.takeIf { it.isNotEmpty() }
                    ?: mediaPlaylistUrl
            }
            currentStream = renewed
            activeHeaders = mergeStreamHeaders(renewed, emptyMap())
            mediaPlaylistUrl = renewed.url
            standaloneMasterDefinedVariables = emptyMap()
            if (renewed.hasExternalDemuxedAudio) {
                tapIncompatibleExternalAudio = true
                quietly { tapAttachment?.subscription?.close() }
                tapAttachment = null
                session.activeTapSubscription = null
            }
            requireMasterMuxedProof = tapIncompatibleExternalAudio
            return true
        }

        fun clearColdStartProbeCaches() {
            prefetchedStandaloneInitBytesByRawKey.clear()
            prefetchedStandaloneMediaSlabsByDedupKey.clear()
            probedConflictingStandaloneDedupKeys.clear()
        }

        fun putPrefetchedStandaloneInit(rawKey: String, bytes: ByteArray) {
            if (rawKey.isEmpty() || bytes.isEmpty() || bytes.size > MAX_STANDALONE_HLS_INIT_MAP_BYTES) return
            if (prefetchedStandaloneInitBytesByRawKey.size >= MAX_COLD_START_PREFETCHED_INITS &&
                !prefetchedStandaloneInitBytesByRawKey.containsKey(rawKey)
            ) {
                prefetchedStandaloneInitBytesByRawKey.clear()
            }
            prefetchedStandaloneInitBytesByRawKey[rawKey] = bytes
        }

        fun putPrefetchedStandaloneMedia(dedupKey: String, slabs: StagedHlsBytes) {
            if (dedupKey.isEmpty() || slabs.totalBytes <= 0) return
            if (!prefetchedStandaloneMediaSlabsByDedupKey.containsKey(dedupKey)) {
                prefetchedStandaloneMediaSlabsByDedupKey.clear()
            }
            prefetchedStandaloneMediaSlabsByDedupKey[dedupKey] = slabs
        }

        val boot = tapAttachment?.initialBootstrap
        val initialTapQueue = tapQueue

        fun classifyBootstrapIsFmp4(b: HlsTapBootstrap): Boolean {
            if (b.initMapBytes != null || !b.initMapUrl.isNullOrEmpty()) {
                val kind = HlsStreamTapHub.classifySegmentContainer(
                    segmentUrl = null,
                    initMapUrl = b.initMapUrl,
                    initBytes = b.initMapBytes,
                    hasInitMap = true
                )
                if (kind != HlsContainerKind.UNKNOWN) {
                    return kind == HlsContainerKind.FMP4
                }
            }
            return b.usesFmp4InitMap
        }

        fun classifyInitEventIsFmp4(url: String?, bytes: ByteArray?): Boolean {
            val kind = HlsStreamTapHub.classifySegmentContainer(
                segmentUrl = null,
                initMapUrl = url,
                initBytes = bytes,
                hasInitMap = true
            )
            return kind != HlsContainerKind.MPEG_TS
        }

        fun adjudicateTappedSegment(
            seg: HlsTappedSegment,
            overrideInitBytes: ByteArray? = null
        ): HlsContainerAdjudication {
            val initBytes = overrideInitBytes ?: if (seg.minRequiredInitCommitVersion > 0L) {
                tracker.getCachedInitMapAtLeastVersion(seg.initMapCacheKey, seg.minRequiredInitCommitVersion)
            } else {
                tracker.getCachedInitMap(seg.initMapCacheKey)
            }
            return HlsStreamTapHub.adjudicateSegmentContainer(
                segmentUrl = seg.url,
                initMapUrl = seg.initMapUrl,
                initBytes = initBytes,
                mediaChunks = seg.chunks,
                mediaChunkLengths = seg.chunkLengths,
                mediaTotalBytes = seg.totalBytes,
                hasInitMap = seg.usesFmp4InitMap || !seg.initMapCacheKey.isNullOrEmpty()
            )
        }

        fun partitionStopBatchIntoScopeSlices(events: List<HlsTapEvent>): List<List<HlsTapEvent>> {
            if (events.isEmpty()) return emptyList()
            val slices = ArrayList<ArrayList<HlsTapEvent>>()
            var currentSlice = ArrayList<HlsTapEvent>()
            var sliceGen = 0L
            var sliceRev = 0L
            var sliceScopeKey = ""

            fun flushSlice() {
                if (currentSlice.isNotEmpty()) {
                    slices.add(currentSlice)
                    currentSlice = ArrayList()
                }
                sliceGen = 0L
                sliceRev = 0L
                sliceScopeKey = ""
            }

            for (ev in events) {
                val evGen: Long
                val evRev: Long
                val evScopeKey: String
                when (ev) {
                    is HlsTapEvent.SourceScopeChanged -> {
                        evGen = ev.sourceGeneration
                        evRev = ev.sourceScopeRevision
                        evScopeKey = ev.sourceScopeKey
                    }

                    is HlsTapEvent.PlaylistFormatResolved -> {
                        evGen = ev.sourceGeneration
                        evRev = ev.sourceScopeRevision
                        evScopeKey = ""
                    }

                    is HlsTapEvent.InitSegment -> {
                        evGen = ev.sourceGeneration
                        evRev = ev.sourceScopeRevision
                        evScopeKey = ""
                    }

                    is HlsTapEvent.InitSegmentRevoked -> {
                        evGen = ev.sourceGeneration
                        evRev = ev.sourceScopeRevision
                        evScopeKey = ""
                    }

                    is HlsTapEvent.PublishedSegmentPartSpecs -> {
                        evGen = ev.sourceGeneration
                        evRev = ev.sourceScopeRevision
                        evScopeKey = ev.specs.firstOrNull()?.sourceScopeKey.orEmpty()
                    }

                    is HlsTapEvent.MediaSegment -> {
                        evGen = ev.segment.sourceGeneration
                        evRev = ev.segment.sourceScopeRevision
                        evScopeKey = ev.segment.sourceScopeKey
                    }

                    is HlsTapEvent.MediaSegmentDropped -> {
                        evGen = ev.sourceGeneration
                        evRev = ev.sourceScopeRevision
                        evScopeKey = ""
                    }

                    is HlsTapEvent.TapDetached -> {
                        evGen = 0L
                        evRev = 0L
                        evScopeKey = ""
                    }
                }

                val startsNewSlice = currentSlice.isNotEmpty() && (
                    ev is HlsTapEvent.SourceScopeChanged ||
                        (evGen > 0L && sliceGen > 0L && evGen != sliceGen) ||
                        (evRev > 0L && sliceRev > 0L && evRev != sliceRev) ||
                        (evScopeKey.isNotEmpty() && sliceScopeKey.isNotEmpty() && evScopeKey != sliceScopeKey)
                    )
                if (startsNewSlice) {
                    flushSlice()
                }
                currentSlice.add(ev)
                if (sliceGen == 0L && evGen > 0L) sliceGen = evGen
                if (sliceRev == 0L && evRev > 0L) sliceRev = evRev
                if (sliceScopeKey.isEmpty() && evScopeKey.isNotEmpty()) sliceScopeKey = evScopeKey
            }
            flushSlice()
            return slices
        }

        // Returns true ONLY on terminal initial-tap events that must stop draining/waiting
        // immediately (concrete MediaSegment locking in scope+format, TapDetached unless ignored
        // during final stop drain, or incompatible external audio). Metadata/format events return
        // false so callers can keep draining already-queued newer scope/format events before
        // creating the sink.
        fun processInitialTapEvent(ev: HlsTapEvent, ignoreTapDetached: Boolean = false): Boolean {
            when (ev) {
                is HlsTapEvent.PlaylistFormatResolved -> {
                    if (!acceptTapScope(ev.sourceGeneration, ev.sourceScopeRevision)) return false
                    if (ev.hasIncompatibleExternalAudio) {
                        tapIncompatibleExternalAudio = true
                        requireMasterMuxedProof = true
                        mediaPlaylistUrl = currentStream.url
                        standaloneMasterDefinedVariables = emptyMap()
                        lastStandaloneParsedMediaPlaylist = null
                        quietly { tapAttachment?.subscription?.close() }
                        tapAttachment = null
                        session.activeTapSubscription = null
                        if (pendingInitialTapSegments.isEmpty()) {
                            resolvedIsFmp4 = null
                        }
                        return true
                    }
                    resolvedIsFmp4 = ev.usesFmp4InitMap
                    return false
                }

                is HlsTapEvent.SourceScopeChanged -> {
                    if (!acceptTapScope(ev.sourceGeneration, ev.sourceScopeRevision)) return false
                    if (ev.sourceScopeKey.isNotEmpty()) {
                        val scopeOrRevChanged = ev.sourceScopeKey != currentSourceScopeKey ||
                            (ev.sourceScopeRevision > 0L &&
                                currentSourceScopeRevision > 0L &&
                                ev.sourceScopeRevision != currentSourceScopeRevision)
                        if (scopeOrRevChanged) {
                            if (ev.sourceScopeKey == currentSourceScopeKey) {
                                tracker.clearPublishedSpecs()
                            } else {
                                tracker.evictPublishedSpecsNotMatchingScope(ev.sourceScopeKey)
                            }
                            currentSourceScopeKey = ev.sourceScopeKey
                            currentSourceScopeRevision = ev.sourceScopeRevision
                            tracker.updateActiveScopeKey(
                                buildLedgerScopeKey(ev.sourceScopeKey, ev.sourceScopeRevision)
                            )
                            if (pendingInitialTapSegments.isEmpty()) {
                                resolvedIsFmp4 = null
                            }
                        } else if (ev.sourceScopeRevision > currentSourceScopeRevision) {
                            currentSourceScopeRevision = ev.sourceScopeRevision
                            tracker.updateActiveScopeKey(
                                buildLedgerScopeKey(ev.sourceScopeKey, ev.sourceScopeRevision)
                            )
                            if (pendingInitialTapSegments.isEmpty()) {
                                resolvedIsFmp4 = null
                            }
                        }
                        recordObservedTapScope(ev.sourceScopeKey)
                    }
                    return false
                }

                is HlsTapEvent.InitSegment -> {
                    if (!acceptTapScope(ev.sourceGeneration, ev.sourceScopeRevision)) return false
                    if (ev.bytes.isNotEmpty()) {
                        if (tracker.cacheInitMap(ev.cacheKey, ev.bytes, ev.initCommitVersion)) {
                            session.clearRecoverableGapByInitKey(ev.cacheKey)
                            resolvedIsFmp4 = classifyInitEventIsFmp4(ev.url, ev.bytes)
                        }
                    }
                    return false
                }

                is HlsTapEvent.InitSegmentRevoked -> {
                    if (!acceptTapScope(ev.sourceGeneration, ev.sourceScopeRevision)) return false
                    tracker.revokeInitMap(ev.cacheKey, ev.revokedUpToCommitVersion)
                    return false
                }

                is HlsTapEvent.PublishedSegmentPartSpecs -> {
                    if (!acceptTapScope(ev.sourceGeneration, ev.sourceScopeRevision)) return false
                    for (spec in ev.specs) {
                        if (!acceptTapScope(ev.sourceGeneration, spec.sourceScopeRevision)) continue
                        if (spec.sourceScopeKey.isNotEmpty()) {
                            val scopeOrRevChanged = spec.sourceScopeKey != currentSourceScopeKey ||
                                (spec.sourceScopeRevision > 0L &&
                                    currentSourceScopeRevision > 0L &&
                                    spec.sourceScopeRevision != currentSourceScopeRevision)
                            if (scopeOrRevChanged) {
                                if (spec.sourceScopeKey == currentSourceScopeKey) {
                                    tracker.clearPublishedSpecs()
                                } else {
                                    tracker.evictPublishedSpecsNotMatchingScope(spec.sourceScopeKey)
                                }
                                currentSourceScopeKey = spec.sourceScopeKey
                                currentSourceScopeRevision = spec.sourceScopeRevision
                                tracker.updateActiveScopeKey(
                                    buildLedgerScopeKey(spec.sourceScopeKey, spec.sourceScopeRevision)
                                )
                            } else if (spec.sourceScopeRevision > currentSourceScopeRevision) {
                                currentSourceScopeRevision = spec.sourceScopeRevision
                                tracker.updateActiveScopeKey(
                                    buildLedgerScopeKey(spec.sourceScopeKey, spec.sourceScopeRevision)
                                )
                            }
                            recordObservedTapScope(spec.sourceScopeKey)
                        }
                        tracker.recordPublishedSegmentPartSpec(spec)
                    }
                    return false
                }

                is HlsTapEvent.MediaSegment -> {
                    if (!acceptTapScope(ev.segment.sourceGeneration, ev.segment.sourceScopeRevision)) return false
                    if (ev.segment.minRequiredInitCommitVersion > 0L && !ev.segment.initMapCacheKey.isNullOrEmpty()) {
                        tracker.enforceMinimumInitCommitVersion(
                            cacheKey = ev.segment.initMapCacheKey,
                            minRequiredCommitVersion = ev.segment.minRequiredInitCommitVersion
                        )
                    }
                    val adj = adjudicateTappedSegment(ev.segment)
                    if (adj.hasInitMediaConflict) {
                        session.recordUnrecoverableGap(
                            "HLS 初始化段与媒体分片封装格式冲突（init=${adj.initByteKind}, media=${adj.mediaByteKind}），已跳过异常分片"
                        )
                        return false
                    }
                    resolvedIsFmp4 = (adj.kind == HlsContainerKind.FMP4)
                    pendingInitialTapSegments.add(ev.segment)
                    return true
                }

                is HlsTapEvent.MediaSegmentDropped -> {
                    if (!acceptTapScope(ev.sourceGeneration, ev.sourceScopeRevision)) return false
                    recordDropAlert(ev.reason)
                    AppLog.w(
                        LOG_TAG,
                        "HLS tap segment dropped before format resolve: session=${session.sessionId} reason=${HlsStreamTapHub.parseDropReason(ev.reason).first}"
                    )
                    return false
                }

                is HlsTapEvent.TapDetached -> {
                    return !ignoreTapDetached
                }
            }
        }

        fun drainAvailableInitialTapEvents(allowWhenStopRequested: Boolean = false) {
            val queue = initialTapQueue ?: return
            while ((allowWhenStopRequested || !session.stopRequested.get()) &&
                !tapIncompatibleExternalAudio &&
                tapAttachment != null &&
                pendingInitialTapSegments.isEmpty()
            ) {
                val ev = queue.channel.tryReceive().getOrNull() ?: break
                queue.onEventConsumed(ev)
                if (processInitialTapEvent(ev, ignoreTapDetached = allowWhenStopRequested)) {
                    break
                }
            }
        }

        // Stop-close barrier for the pre-probe phase: waits for any in-flight tap producer
        // callbacks to finish via subscription.close(), seals the queue, and drains ALL remaining
        // queued shared tap events into pendingStopDrainEvents (idempotent across repeat calls) so
        // an InitSegment queued AFTER its first MediaSegment within the same scope is rescued and
        // applied before writing that segment with zero post-stop network fetches.
        fun stopDrainInitialTapForPendingMedia(): Boolean {
            quietly { tapAttachment?.subscription?.close() }
            initialTapQueue?.markClosed()
            if (pendingInitialTapSegments.isNotEmpty()) {
                val prepend = ArrayList<HlsTapEvent>(pendingInitialTapSegments.size + pendingStopDrainEvents.size)
                for (seg in pendingInitialTapSegments) {
                    prepend.add(HlsTapEvent.MediaSegment(segment = seg, accountedBytes = 0))
                }
                prepend.addAll(pendingStopDrainEvents)
                pendingStopDrainEvents.clear()
                pendingStopDrainEvents.addAll(prepend)
                pendingInitialTapSegments.clear()
            }
            val queue = initialTapQueue
            if (queue != null) {
                while (true) {
                    val ev = queue.channel.tryReceive().getOrNull() ?: break
                    queue.onEventConsumed(ev)
                    pendingStopDrainEvents.add(ev)
                }
            }
            if (tapIncompatibleExternalAudio) {
                hasRescuedStopMedia = false
                return false
            }
            if (hasRescuedStopMedia && resolvedIsFmp4 != null) {
                return true
            }
            var scanGen = highestSeenTapGeneration
            var scanRev = highestSeenScopeRevision
            fun scanAccept(gen: Long, rev: Long = 0L): Boolean {
                if (gen > 0L && gen < scanGen) return false
                if (rev > 0L && rev < scanRev) return false
                if (gen > scanGen) scanGen = gen
                if (rev > scanRev) scanRev = rev
                return true
            }
            val slices = partitionStopBatchIntoScopeSlices(pendingStopDrainEvents)
            for (slice in slices) {
                for (ev in slice) {
                    when (ev) {
                        is HlsTapEvent.PlaylistFormatResolved -> {
                            if (!scanAccept(ev.sourceGeneration, ev.sourceScopeRevision)) continue
                            if (ev.hasIncompatibleExternalAudio) {
                                tapIncompatibleExternalAudio = true
                                requireMasterMuxedProof = true
                                hasRescuedStopMedia = false
                                return false
                            }
                        }

                        is HlsTapEvent.SourceScopeChanged -> {
                            scanAccept(ev.sourceGeneration, ev.sourceScopeRevision)
                        }

                        is HlsTapEvent.InitSegment -> {
                            scanAccept(ev.sourceGeneration, ev.sourceScopeRevision)
                        }

                        is HlsTapEvent.InitSegmentRevoked -> {
                            scanAccept(ev.sourceGeneration, ev.sourceScopeRevision)
                        }

                        is HlsTapEvent.PublishedSegmentPartSpecs -> {
                            scanAccept(ev.sourceGeneration, ev.sourceScopeRevision)
                        }

                        is HlsTapEvent.MediaSegmentDropped -> {
                            scanAccept(ev.sourceGeneration, ev.sourceScopeRevision)
                        }

                        is HlsTapEvent.MediaSegment -> {
                            if (!scanAccept(ev.segment.sourceGeneration, ev.segment.sourceScopeRevision)) continue
                            val seg = ev.segment
                            val initKey = seg.initMapCacheKey
                            val minRequiredInitVer = seg.minRequiredInitCommitVersion
                            var bestInitInSlice: HlsTapEvent.InitSegment? = null
                            if (!initKey.isNullOrEmpty()) {
                                var maxRevokedInSlice = 0L
                                for (candidate in slice) {
                                    if (candidate is HlsTapEvent.InitSegmentRevoked &&
                                        candidate.cacheKey == initKey &&
                                        candidate.revokedUpToCommitVersion > maxRevokedInSlice
                                    ) {
                                        maxRevokedInSlice = candidate.revokedUpToCommitVersion
                                    }
                                }
                                val effectiveMinInitVer = maxOf(
                                    if (maxRevokedInSlice > 0L) maxRevokedInSlice + 1L else 0L,
                                    minRequiredInitVer
                                )
                                for (candidate in slice) {
                                    if (candidate is HlsTapEvent.InitSegment &&
                                        candidate.cacheKey == initKey &&
                                        candidate.bytes.isNotEmpty()
                                    ) {
                                        val rejectedByFloor = effectiveMinInitVer > 0L &&
                                            candidate.initCommitVersion < effectiveMinInitVer
                                        if (rejectedByFloor) continue
                                        if (bestInitInSlice == null ||
                                            (candidate.initCommitVersion > 0L &&
                                                bestInitInSlice.initCommitVersion < candidate.initCommitVersion) ||
                                            (candidate.initCommitVersion == 0L &&
                                                bestInitInSlice.initCommitVersion == 0L)
                                        ) {
                                            bestInitInSlice = candidate
                                        }
                                    }
                                }
                            }
                            val adj = adjudicateTappedSegment(
                                seg = seg,
                                overrideInitBytes = bestInitInSlice?.bytes
                            )
                            if (adj.hasInitMediaConflict) {
                                continue
                            }
                            resolvedIsFmp4 = (adj.kind == HlsContainerKind.FMP4)
                            hasRescuedStopMedia = true
                            return true
                        }

                        is HlsTapEvent.TapDetached -> Unit
                    }
                }
            }
            hasRescuedStopMedia = false
            return false
        }

        if (!tapIncompatibleExternalAudio && boot != null && (boot.playlistKnown || boot.usesFmp4InitMap || boot.initMapBytes != null)) {
            resolvedIsFmp4 = classifyBootstrapIsFmp4(boot)
            // Drain any already-queued newer scope/format events (e.g., Scope B superseding
            // Scope A's bootstrap format right after attachListener) before sink creation.
            drainAvailableInitialTapEvents()
        }
        if (resolvedIsFmp4 == null &&
            provider != null &&
            initialTapQueue != null &&
            !tapIncompatibleExternalAudio &&
            tapAttachment?.subscription?.isAttached == true &&
            provider.isActivelyStreamingForTap(session.room, currentStream)
        ) {
            val waitDeadlineMonoMs = recorderMonotonicMs() + HLS_FORMAT_RESOLVE_WAIT_MS
            while (!session.stopRequested.get() &&
                resolvedIsFmp4 == null &&
                !tapIncompatibleExternalAudio &&
                tapAttachment != null
            ) {
                val remaining = waitDeadlineMonoMs - recorderMonotonicMs()
                if (remaining <= 0L) break
                val ev = initialTapQueue.receiveOrTimeout(minOf(remaining, 250L))
                if (ev == null) {
                    if (!provider.isActivelyStreamingForTap(session.room, currentStream) ||
                        initialTapQueue.detached.get()
                    ) {
                        break
                    }
                    continue
                }
                initialTapQueue.onEventConsumed(ev)
                if (processInitialTapEvent(ev)) {
                    break
                }
                if (resolvedIsFmp4 != null) {
                    // Drain any already-queued newer scope/format events before exiting the wait loop;
                    // if a newer SourceScopeChanged invalidates resolvedIsFmp4 back to null, keep waiting.
                    drainAvailableInitialTapEvents()
                }
            }
        }

        suspend fun awaitColdStartProbeRetryOrTap(delayMs: Long) {
            val pollDeadlineMonoMs = recorderMonotonicMs() + delayMs
            while (!session.stopRequested.get() && resolvedIsFmp4 == null) {
                val remaining = pollDeadlineMonoMs - recorderMonotonicMs()
                if (remaining <= 0L) break
                val canWaitOnTap = initialTapQueue != null &&
                    tapAttachment != null &&
                    !tapIncompatibleExternalAudio &&
                    !initialTapQueue.detached.get()
                if (canWaitOnTap) {
                    val ev = initialTapQueue.receiveOrTimeout(minOf(remaining, 150L))
                    if (ev != null) {
                        initialTapQueue.onEventConsumed(ev)
                        if (processInitialTapEvent(ev)) {
                            if (resolvedIsFmp4 != null || tapIncompatibleExternalAudio) {
                                break
                            }
                        } else if (resolvedIsFmp4 != null) {
                            drainAvailableInitialTapEvents()
                            if (resolvedIsFmp4 != null) break
                        }
                    }
                } else {
                    drainAvailableInitialTapEvents()
                    if (resolvedIsFmp4 != null) break
                    awaitSleepOrStop(session, remaining)
                    break
                }
            }
        }

        while (true) {
            if (session.stopRequested.get()) {
                clearColdStartProbeCaches()
                pendingEndListProbeMedia = null
                if (stopDrainInitialTapForPendingMedia()) break
                return
            }
            if (resolvedIsFmp4 != null &&
                prefetchedInitialMedia == null &&
                pendingInitialTapSegments.isEmpty()
            ) {
                drainAvailableInitialTapEvents()
            }
            if (resolvedIsFmp4 != null) break
            // Step A: Consume any already-recovered events from the still-attached shared tap
            // BEFORE issuing another standalone HTTP playlist probe.
            drainAvailableInitialTapEvents()
            if (resolvedIsFmp4 != null) {
                clearColdStartProbeCaches()
                pendingEndListProbeMedia = null
                break
            }
            if (session.stopRequested.get()) {
                clearColdStartProbeCaches()
                pendingEndListProbeMedia = null
                if (stopDrainInitialTapForPendingMedia()) break
                return
            }

            if (tapIncompatibleExternalAudio && requireMasterMuxedProof) {
                pendingEndListProbeMedia = null
            }
            val reusedEndListMedia = pendingEndListProbeMedia?.also { pendingEndListProbeMedia = null }
            val initialMedia: HlsPlaylistParser.HlsParsedPlaylist.Media = if (reusedEndListMedia != null) {
                reusedEndListMedia
            } else {
                val hadIncompatibleBeforeFetch = tapIncompatibleExternalAudio
                val initialResolved = try {
                    fetchResolvedMediaPlaylist(
                        session = session,
                        playlistUrl = mediaPlaylistUrl,
                        headers = activeHeaders,
                        requireMasterWithMuxedVariant = requireMasterMuxedProof,
                        inheritedVariables = standaloneMasterDefinedVariables,
                        previousMediaPlaylist = lastStandaloneParsedMediaPlaylist
                    )
                } catch (e: CancellationException) {
                    clearColdStartProbeCaches()
                    if (session.stopRequested.get() && coroutineContext.isActive) {
                        if (stopDrainInitialTapForPendingMedia()) break
                        return
                    }
                    throw e
                } catch (e: UnsupportedExternalAudioException) {
                    clearColdStartProbeCaches()
                    if (session.stopRequested.get()) {
                        if (stopDrainInitialTapForPendingMedia()) break
                        return
                    }
                    drainAvailableInitialTapEvents()
                    val tapRecovered = !tapIncompatibleExternalAudio &&
                        resolvedIsFmp4 != null &&
                        (pendingInitialTapSegments.isNotEmpty() ||
                            (tapAttachment != null &&
                                tapAttachment!!.subscription.isAttached &&
                                initialTapQueue?.detached?.get() != true))
                    if (tapRecovered) {
                        break
                    }
                    if (session.stopRequested.get()) {
                        if (stopDrainInitialTapForPendingMedia()) break
                        return
                    }
                    throw e
                } catch (e: IOException) {
                    clearColdStartProbeCaches()
                    if (session.stopRequested.get()) {
                        if (stopDrainInitialTapForPendingMedia()) break
                        return
                    }
                    drainAvailableInitialTapEvents()
                    if (resolvedIsFmp4 != null) break
                    if (session.stopRequested.get()) {
                        if (stopDrainInitialTapForPendingMedia()) break
                        return
                    }
                    if (!triedInitialRenewal) {
                        triedInitialRenewal = true
                        if (renewHlsPlaylist(initial = true)) continue
                    }
                    throw e
                }
                if (session.stopRequested.get()) {
                    clearColdStartProbeCaches()
                    if (stopDrainInitialTapForPendingMedia()) break
                    return
                }
                drainAvailableInitialTapEvents()
                if (resolvedIsFmp4 != null) {
                    clearColdStartProbeCaches()
                    break
                }
                if (!hadIncompatibleBeforeFetch &&
                    tapIncompatibleExternalAudio &&
                    !initialResolved.resolvedFromMuxedMaster
                ) {
                    continue
                }
                if (initialResolved.resolvedFromMuxedMaster) {
                    requireMasterMuxedProof = false
                }
                standaloneMasterDefinedVariables = initialResolved.masterDefinedVariables
                mediaPlaylistUrl = HlsPlaylistParser.stripHlsSkipQueryParam(initialResolved.media.baseUrl)
                if (initialResolved.media.hasUnverifiedDeltaSkip) {
                    session.recordUnrecoverableGap(
                        "HLS 增量播放列表 (#EXT-X-SKIP) 缺少历史分片上下文，无法安全验证连续性与初始化段"
                    )
                    if (initialResolved.media.isEndList) {
                        clearColdStartProbeCaches()
                        if (session.stopRequested.get() && stopDrainInitialTapForPendingMedia()) break
                        quietly { tapAttachment?.subscription?.close() }
                        return
                    }
                    // Step B: Wait up to pollDelayMs while actively listening to the still-attached
                    // shared tap queue so late tap recovery resolves container format immediately.
                    val pollDelayMs = ((initialResolved.media.targetDurationSec * 500.0).toLong()).coerceIn(500L, 1_500L)
                    awaitColdStartProbeRetryOrTap(pollDelayMs)
                    continue
                }
                initialResolved.media
            }
            val firstWrittenCandidate = if (!initialMedia.isEndList && initialMedia.segments.size > 3) {
                initialMedia.segments.takeLast(3).firstOrNull { !it.isGap }
            } else {
                initialMedia.segments.firstOrNull { !it.isGap }
            }
            val urlHintIsFmp4 = HlsStreamTapHub.classifyPlaylistContainerOrNull(
                media = initialMedia,
                firstSegmentOverride = firstWrittenCandidate
            )
            if (urlHintIsFmp4 != null) {
                clearColdStartProbeCaches()
                resolvedIsFmp4 = urlHintIsFmp4
                prefetchedInitialMedia = initialMedia
            } else {
                // Ambiguous extension-less #EXT-X-MAP: clear any prior round's probe caches so
                // rotating conflicting playlists NEVER retain memory across rounds, then byte-probe
                // playable items (reusing the winning init & media slabs with 0 duplicate downloads)
                // before locking the output container extension (.ts vs .mp4).
                clearColdStartProbeCaches()
                var skippedProbeSeqCutoff = Long.MIN_VALUE
                val probeSegments = if (!initialMedia.isEndList && initialMedia.segments.size > 3) {
                    val skippedList = initialMedia.segments.dropLast(3)
                    for (skipped in skippedList) {
                        if (skipped.sequenceNumber > skippedProbeSeqCutoff) {
                            skippedProbeSeqCutoff = skipped.sequenceNumber
                        }
                    }
                    initialMedia.segments.takeLast(3)
                } else {
                    initialMedia.segments
                }
                val probeFullBySeq = LinkedHashMap<Long, HlsPlaylistParser.HlsMediaSegment>(probeSegments.size * 2)
                for (seg in probeSegments) {
                    if (seg.isGap) continue
                    probeFullBySeq[seg.sequenceNumber] = seg
                }
                val probePartsBySeq = LinkedHashMap<Long, MutableList<HlsPlaylistParser.HlsPartSegment>>()
                for (part in initialMedia.partSegments) {
                    if (part.isPreloadHint || part.isGap) continue
                    if (part.parentSequenceNumber <= skippedProbeSeqCutoff) continue
                    probePartsBySeq.getOrPut(part.parentSequenceNumber) { ArrayList() }.add(part)
                }
                val probeSeqs = (probeFullBySeq.keys + probePartsBySeq.keys).sorted()
                val failedInitKeysThisRound = HashSet<String>(4)
                var sawProbeDownloadFailure = false
                var probeResolved: Boolean? = null

                fun hasLaterCandidateWithInitKey(
                    currentSeqIdx: Int,
                    remainingPartsInSeq: List<HlsPlaylistParser.HlsPartSegment>,
                    currentPartIdx: Int,
                    rawInitCacheKey: String
                ): Boolean {
                    for (nextPartIdx in (currentPartIdx + 1) until remainingPartsInSeq.size) {
                        if (remainingPartsInSeq[nextPartIdx].initMap?.cacheKey == rawInitCacheKey) {
                            return true
                        }
                    }
                    for (nextSeqIdx in (currentSeqIdx + 1) until probeSeqs.size) {
                        val nextSeq = probeSeqs[nextSeqIdx]
                        val nextFull = probeFullBySeq[nextSeq]
                        if (nextFull != null) {
                            if (nextFull.initMap?.cacheKey == rawInitCacheKey) return true
                        } else {
                            val nextParts = probePartsBySeq[nextSeq]
                            if (nextParts != null && nextParts.any { it.initMap?.cacheKey == rawInitCacheKey }) {
                                return true
                            }
                        }
                    }
                    return false
                }

                probeLoop@ for (seqIdx in probeSeqs.indices) {
                    val seq = probeSeqs[seqIdx]
                    if (session.stopRequested.get()) break
                    drainAvailableInitialTapEvents()
                    if (resolvedIsFmp4 != null) break

                    val fullSeg = probeFullBySeq[seq]
                    if (fullSeg != null) {
                        if (fullSeg.hasInvalidByteRange || fullSeg.initMap?.hasInvalidByteRange == true) {
                            probeResolved = HlsStreamTapHub.classifyPlaylistUsesFmp4(initialMedia, fullSeg)
                            break@probeLoop
                        }
                        if (fullSeg.hasUnresolvedInitMap) continue
                        val initMap = fullSeg.initMap
                        val segUrlHint = HlsStreamTapHub.classifySegmentContainerUrlOnlyOrNull(
                            segmentUrl = fullSeg.url,
                            initMapUrl = initMap?.url,
                            hasInitMap = initMap != null,
                            hasDownloadableInitMap = initMap != null
                        )
                        if (segUrlHint != null) {
                            probeResolved = segUrlHint
                            break@probeLoop
                        }
                        if (initMap == null) {
                            probeResolved = false
                            break@probeLoop
                        }
                        if (initMap.cacheKey in failedInitKeysThisRound) {
                            sawProbeDownloadFailure = true
                            continue
                        }
                        val dedupKey = normalizeHlsSegmentDedupKey(fullSeg)
                        val probedInitBytes = prefetchedStandaloneInitBytesByRawKey[initMap.cacheKey] ?: try {
                            downloadHlsBytesBounded(
                                session = session,
                                url = initMap.url,
                                headers = activeHeaders,
                                byteRange = initMap.byteRange
                            )?.takeIf { it.isNotEmpty() }?.also {
                                putPrefetchedStandaloneInit(initMap.cacheKey, it)
                            }
                        } catch (_: IOException) {
                            sawProbeDownloadFailure = true
                            null
                        }
                        if (session.stopRequested.get()) break@probeLoop
                        drainAvailableInitialTapEvents()
                        if (resolvedIsFmp4 != null) break@probeLoop
                        if (probedInitBytes == null) {
                            sawProbeDownloadFailure = true
                            failedInitKeysThisRound.add(initMap.cacheKey)
                            continue
                        }
                        val probedMediaSlabs = prefetchedStandaloneMediaSlabsByDedupKey[dedupKey] ?: try {
                            downloadHlsSlabsBounded(
                                session = session,
                                url = fullSeg.url,
                                headers = activeHeaders,
                                byteRange = fullSeg.byteRange,
                                maxBytes = MAX_STANDALONE_HLS_SEGMENT_BYTES
                            )?.takeIf { it.totalBytes > 0 }?.also {
                                putPrefetchedStandaloneMedia(dedupKey, it)
                            }
                        } catch (_: IOException) {
                            sawProbeDownloadFailure = true
                            null
                        }
                        if (session.stopRequested.get()) break@probeLoop
                        drainAvailableInitialTapEvents()
                        if (resolvedIsFmp4 != null) break@probeLoop
                        if (probedMediaSlabs == null) {
                            sawProbeDownloadFailure = true
                            val initOnlyKind = HlsStreamTapHub.sniffContainerFromBytes(probedInitBytes)
                            if (initOnlyKind != HlsContainerKind.UNKNOWN) {
                                probeResolved = (initOnlyKind == HlsContainerKind.FMP4)
                                break@probeLoop
                            }
                            if (!hasLaterCandidateWithInitKey(seqIdx, emptyList(), -1, initMap.cacheKey)) {
                                prefetchedStandaloneInitBytesByRawKey.remove(initMap.cacheKey)
                            }
                            continue
                        }
                        val adj = HlsStreamTapHub.adjudicateSegmentContainer(
                            segmentUrl = fullSeg.url,
                            initMapUrl = initMap.url,
                            initBytes = probedInitBytes,
                            mediaChunks = probedMediaSlabs.chunks,
                            mediaChunkLengths = probedMediaSlabs.chunkLengths,
                            mediaTotalBytes = probedMediaSlabs.totalBytes,
                            hasInitMap = true
                        )
                        if (adj.hasInitMediaConflict) {
                            prefetchedStandaloneMediaSlabsByDedupKey.remove(dedupKey)
                            if (!hasLaterCandidateWithInitKey(seqIdx, emptyList(), -1, initMap.cacheKey)) {
                                prefetchedStandaloneInitBytesByRawKey.remove(initMap.cacheKey)
                            }
                            probedConflictingStandaloneDedupKeys[dedupKey] = true
                            session.recordUnrecoverableGap(
                                "HLS 初始化段与媒体分片封装格式冲突（init=${adj.initByteKind}, media=${adj.mediaByteKind}），已跳过异常分片"
                            )
                            continue
                        }
                        probeResolved = when {
                            adj.initByteKind == HlsContainerKind.MPEG_TS ||
                                adj.mediaByteKind == HlsContainerKind.MPEG_TS -> false
                            adj.initByteKind == HlsContainerKind.FMP4 ||
                                adj.mediaByteKind == HlsContainerKind.FMP4 -> true
                            else -> true
                        }
                        break@probeLoop
                    } else {
                        val parts = probePartsBySeq[seq].orEmpty().sortedBy { it.partIndex }
                        for (partListIdx in parts.indices) {
                            val part = parts[partListIdx]
                            if (session.stopRequested.get()) break@probeLoop
                            drainAvailableInitialTapEvents()
                            if (resolvedIsFmp4 != null) break@probeLoop
                            if (part.hasInvalidByteRange || part.initMap?.hasInvalidByteRange == true) {
                                probeResolved = HlsStreamTapHub.classifyPlaylistUsesFmp4(initialMedia)
                                break@probeLoop
                            }
                            if (part.hasUnresolvedInitMap) continue
                            val initMap = part.initMap
                            val partUrlHint = HlsStreamTapHub.classifySegmentContainerUrlOnlyOrNull(
                                segmentUrl = part.url,
                                initMapUrl = initMap?.url,
                                hasInitMap = initMap != null,
                                hasDownloadableInitMap = initMap != null
                            )
                            if (partUrlHint != null) {
                                probeResolved = partUrlHint
                                break@probeLoop
                            }
                            if (initMap == null) {
                                probeResolved = false
                                break@probeLoop
                            }
                            if (initMap.cacheKey in failedInitKeysThisRound) {
                                sawProbeDownloadFailure = true
                                continue
                            }
                            val partKey = normalizeHlsRawUrlAndRangeDedupKey(
                                rawUrl = part.url,
                                rangeOffset = part.byteRange?.offset,
                                rangeLength = part.byteRange?.length
                            )
                            val probedInitBytes = prefetchedStandaloneInitBytesByRawKey[initMap.cacheKey] ?: try {
                                downloadHlsBytesBounded(
                                    session = session,
                                    url = initMap.url,
                                    headers = activeHeaders,
                                    byteRange = initMap.byteRange
                                )?.takeIf { it.isNotEmpty() }?.also {
                                    putPrefetchedStandaloneInit(initMap.cacheKey, it)
                                }
                            } catch (_: IOException) {
                                sawProbeDownloadFailure = true
                                null
                            }
                            if (session.stopRequested.get()) break@probeLoop
                            drainAvailableInitialTapEvents()
                            if (resolvedIsFmp4 != null) break@probeLoop
                            if (probedInitBytes == null) {
                                sawProbeDownloadFailure = true
                                failedInitKeysThisRound.add(initMap.cacheKey)
                                continue
                            }
                            val probedPartSlabs = prefetchedStandaloneMediaSlabsByDedupKey[partKey] ?: try {
                                downloadHlsSlabsBounded(
                                    session = session,
                                    url = part.url,
                                    headers = activeHeaders,
                                    byteRange = part.byteRange,
                                    maxBytes = MAX_STANDALONE_HLS_SEGMENT_BYTES
                                )?.takeIf { it.totalBytes > 0 }?.also {
                                    putPrefetchedStandaloneMedia(partKey, it)
                                }
                            } catch (_: IOException) {
                                sawProbeDownloadFailure = true
                                null
                            }
                            if (session.stopRequested.get()) break@probeLoop
                            drainAvailableInitialTapEvents()
                            if (resolvedIsFmp4 != null) break@probeLoop
                            if (probedPartSlabs == null) {
                                sawProbeDownloadFailure = true
                                val initOnlyKind = HlsStreamTapHub.sniffContainerFromBytes(probedInitBytes)
                                if (initOnlyKind != HlsContainerKind.UNKNOWN) {
                                    probeResolved = (initOnlyKind == HlsContainerKind.FMP4)
                                    break@probeLoop
                                }
                                if (!hasLaterCandidateWithInitKey(seqIdx, parts, partListIdx, initMap.cacheKey)) {
                                    prefetchedStandaloneInitBytesByRawKey.remove(initMap.cacheKey)
                                }
                                continue
                            }
                            val adj = HlsStreamTapHub.adjudicateSegmentContainer(
                                segmentUrl = part.url,
                                initMapUrl = initMap.url,
                                initBytes = probedInitBytes,
                                mediaChunks = probedPartSlabs.chunks,
                                mediaChunkLengths = probedPartSlabs.chunkLengths,
                                mediaTotalBytes = probedPartSlabs.totalBytes,
                                hasInitMap = true
                            )
                            if (adj.hasInitMediaConflict) {
                                prefetchedStandaloneMediaSlabsByDedupKey.remove(partKey)
                                if (!hasLaterCandidateWithInitKey(seqIdx, parts, partListIdx, initMap.cacheKey)) {
                                    prefetchedStandaloneInitBytesByRawKey.remove(initMap.cacheKey)
                                }
                                probedConflictingStandaloneDedupKeys[partKey] = true
                                session.recordUnrecoverableGap(
                                    "HLS 初始化段与媒体分片封装格式冲突（init=${adj.initByteKind}, media=${adj.mediaByteKind}），已跳过异常分片"
                                )
                                continue
                            }
                            probeResolved = when {
                                adj.initByteKind == HlsContainerKind.MPEG_TS ||
                                    adj.mediaByteKind == HlsContainerKind.MPEG_TS -> false
                                adj.initByteKind == HlsContainerKind.FMP4 ||
                                    adj.mediaByteKind == HlsContainerKind.FMP4 -> true
                                else -> true
                            }
                            break@probeLoop
                        }
                    }
                }

                if (probeResolved == null &&
                    resolvedIsFmp4 == null &&
                    !session.stopRequested.get() &&
                    probeSeqs.isEmpty() &&
                    initialMedia.latestInitMap != null &&
                    !initialMedia.latestInitMap.hasInvalidByteRange
                ) {
                    val latestInit = initialMedia.latestInitMap
                    val probedInitBytes = prefetchedStandaloneInitBytesByRawKey[latestInit.cacheKey] ?: try {
                        downloadHlsBytesBounded(
                            session = session,
                            url = latestInit.url,
                            headers = activeHeaders,
                            byteRange = latestInit.byteRange
                        )?.takeIf { it.isNotEmpty() }?.also {
                            putPrefetchedStandaloneInit(latestInit.cacheKey, it)
                        }
                    } catch (_: IOException) {
                        sawProbeDownloadFailure = true
                        null
                    }
                    if (probedInitBytes != null) {
                        val initOnlyKind = HlsStreamTapHub.sniffContainerFromBytes(probedInitBytes)
                        probeResolved = (initOnlyKind != HlsContainerKind.MPEG_TS)
                    } else {
                        sawProbeDownloadFailure = true
                    }
                }

                if (session.stopRequested.get()) {
                    clearColdStartProbeCaches()
                    pendingEndListProbeMedia = null
                    if (stopDrainInitialTapForPendingMedia()) break
                    return
                }
                if (resolvedIsFmp4 != null) {
                    clearColdStartProbeCaches()
                    pendingEndListProbeMedia = null
                    break
                }
                if (probeResolved != null) {
                    resolvedIsFmp4 = probeResolved
                    prefetchedInitialMedia = initialMedia
                    pendingEndListProbeMedia = null
                } else {
                    clearColdStartProbeCaches()
                    if (initialMedia.isEndList && !sawProbeDownloadFailure) {
                        if (session.stopRequested.get() && stopDrainInitialTapForPendingMedia()) break
                        quietly { tapAttachment?.subscription?.close() }
                        return
                    }
                    ambiguousColdStartProbeRounds += 1
                    if (ambiguousColdStartProbeRounds >= MAX_AMBIGUOUS_COLD_START_PROBE_ROUNDS) {
                        pendingEndListProbeMedia = null
                        quietly { tapAttachment?.subscription?.close() }
                        throw IOException(
                            "HLS 冷启动容器探测失败：连续 $ambiguousColdStartProbeRounds 轮均未能获取有效的初始化段或兼容媒体分片"
                        )
                    }
                    val retryDelayMs = if (initialMedia.isEndList) {
                        pendingEndListProbeMedia = initialMedia
                        150L
                    } else {
                        pendingEndListProbeMedia = null
                        ((initialMedia.targetDurationSec * 250.0).toLong()).coerceIn(150L, 400L)
                    }
                    awaitColdStartProbeRetryOrTap(retryDelayMs)
                    continue
                }
            }
        }

        if (session.stopRequested.get()) {
            if (!stopDrainInitialTapForPendingMedia()) {
                clearColdStartProbeCaches()
                return
            }
        }

        val isFmp4 = resolvedIsFmp4 ?: run {
            clearColdStartProbeCaches()
            return
        }
        val outputIsFmp4 = isFmp4
        val mp4Timeline = if (outputIsFmp4) Fmp4RecordingTimeline() else null
        session.mp4Timeline = mp4Timeline
        var timelineStopped = false
        var tapCurrentScopeIncompatibleContainer = false
        val probedIncompatibleInitKeys =
            object : LinkedHashMap<String, Boolean>(16, 0.75f, true) {
                override fun removeEldestEntry(
                    eldest: MutableMap.MutableEntry<String, Boolean>?
                ): Boolean = size > MAX_PROBED_INCOMPATIBLE_INIT_KEYS
            }

        fun recordContainerMismatchGap(incomingIsFmp4: Boolean) {
            val openLabel = if (outputIsFmp4) "fMP4" else "TS"
            val incomingLabel = if (incomingIsFmp4) "fMP4" else "TS"
            session.recordUnrecoverableGap(
                "录制中途流封装格式发生变化（当前文件为 $openLabel，收到 $incomingLabel 分片），已跳过不兼容分片并保留已录制的兼容内容"
            )
        }

        fun recordContainerConflictOrMismatchGap(adj: HlsContainerAdjudication) {
            if (adj.hasInitMediaConflict) {
                session.recordUnrecoverableGap(
                    "HLS 初始化段与媒体分片封装格式冲突（init=${adj.initByteKind}, media=${adj.mediaByteKind}），已跳过不兼容分片并保留已录制的兼容内容"
                )
            } else {
                val incomingIsFmp4 = when {
                    adj.mediaByteKind == HlsContainerKind.FMP4 -> true
                    adj.mediaByteKind == HlsContainerKind.MPEG_TS -> false
                    adj.initByteKind == HlsContainerKind.FMP4 -> true
                    adj.initByteKind == HlsContainerKind.MPEG_TS -> false
                    else -> adj.kind == HlsContainerKind.FMP4
                }
                recordContainerMismatchGap(incomingIsFmp4 = incomingIsFmp4)
            }
        }
        val ext = if (isFmp4) "mp4" else "ts"
        val mimeType = if (isFmp4) "video/mp4" else "video/mp2t"
        val fileName = "${session.baseStem}.$ext"
        session.currentFileName = fileName
        if (!session.stopRequested.get()) {
            val elapsedSec = ((recorderMonotonicMs() - session.startedMonoMs) / 1_000L).coerceAtLeast(0L)
            synchronized(sessionLock) {
                if (activeSession === session && !session.stopRequested.get()) {
                    _state.value = RecordingState.Recording(
                        fileName = fileName,
                        startedAtMs = session.startedAtMs,
                        bytesWritten = session.bytesWritten.get(),
                        durationSec = elapsedSec
                    )
                }
            }
        }

        val sink = createOutputSink(fileName = fileName, mimeType = mimeType)
        session.sink = sink

        val countingWriter = PeriodicFlushCountingStream(
            delegate = BufferedOutputStream(sink.outputStream, 64 * 1024),
            bytesCounter = session.bytesWritten,
            onWriteError = { session.recordSinkWriteError(it) }
        )
        session.countingStream = countingWriter

        var lastTapActivityMonoMs = recorderMonotonicMs()
        var tapActivityEvents = 0L
        var detachedSinceMonoMs = if (tapAttachment == null) recorderMonotonicMs() else 0L
        var isFirstStandalonePoll = true
        var consecutiveErrors = 0
        var lastProactiveHlsRenewWallMs = System.currentTimeMillis()
        var lastProactiveHlsRenewMonoMs = recorderMonotonicMs()
        var hasWrittenAnySegments = false
        var standaloneBridgeLogged = false
        var resumeTapAfterFailure = false
        var reloadLiveWindow = false
        var lastExpiredReloadBytes = -1L
        var expiredMedia: ExpiredHlsMedia? = null

        fun settleExpiredMedia(scope: String, seq: Long, key: String? = null) {
            val expired = expiredMedia ?: return
            if (seq < expired.sequence) return
            // A confirmed window jump has its own warning. A replacement in another
            // scope needs both the same sequence and the same normalized resource.
            if (scope == expired.scope || (seq == expired.sequence && key == expired.key)) {
                session.clearRecoverableGapBySegmentKey(
                    expired.key, expired.scope, sequenceNumber = expired.sequence
                )
            }
            expiredMedia = null
        }
        // A URL from the pre-outage playlist can expire while we wait. Give the resumed
        // player first chance to supply data, even if that old URL now returns 404.
        val resumeTapIfReady = {
            resumeTapAfterFailure = provider != null && !tapIncompatibleExternalAudio &&
                ((tapQueue?.currentQueuedMediaBytes ?: 0L) > 0 ||
                    provider.isActivelyStreamingForTap(session.room, currentStream))
            resumeTapAfterFailure
        }

        fun ensureInitMapCached(
            initKey: String?,
            initUrl: String?,
            initRange: HlsPlaylistParser.HlsByteRange?,
            allowNetworkFetch: Boolean,
            minRequiredCommitVersion: Long = 0L
        ): ByteArray? {
            if (initKey.isNullOrEmpty()) return null
            if (minRequiredCommitVersion > 0L) {
                tracker.enforceMinimumInitCommitVersion(initKey, minRequiredCommitVersion)
            }
            tracker.getCachedInitMap(initKey)?.takeIf { it.isNotEmpty() }?.let {
                session.clearRecoverableGapByInitKey(initKey)
                return it
            }
            if (!allowNetworkFetch || initUrl.isNullOrBlank()) return null
            val downloaded = try {
                downloadHlsBytesBounded(
                    session = session,
                    url = initUrl,
                    headers = activeHeaders,
                    byteRange = initRange
                )
            } catch (_: IOException) {
                null
            } ?: return null
            if (downloaded.isEmpty()) return null
            val expectedKind = if (outputIsFmp4) HlsContainerKind.FMP4 else HlsContainerKind.MPEG_TS
            val initByteKind = HlsStreamTapHub.sniffContainerFromBytes(downloaded)
            if (initByteKind != HlsContainerKind.UNKNOWN && initByteKind != expectedKind) {
                // Return without caching so the caller records an unrecoverable container mismatch
                // rather than polluting tracker with an incompatible init or misreporting missing init.
                return downloaded
            }
            tracker.cacheNetworkFetchedInitMap(
                cacheKey = initKey,
                bytes = downloaded,
                satisfiedMinVersion = minRequiredCommitVersion
            )
            if (tracker.hasCachedInitMap(initKey)) {
                session.clearRecoverableGapByInitKey(initKey)
            }
            return downloaded
        }

        fun classifyStandalonePreDownloadDefiniteContainer(
            segUrl: String,
            initMap: HlsPlaylistParser.HlsInitSegment?
        ): HlsContainerKind {
            if (initMap == null) {
                return HlsContainerKind.MPEG_TS
            }
            val segKind = HlsStreamTapHub.classifyContainerFromUrl(segUrl)
            val initKind = HlsStreamTapHub.classifyContainerFromUrl(initMap.url)
            if (segKind == HlsContainerKind.FMP4 || initKind == HlsContainerKind.FMP4) {
                return HlsContainerKind.FMP4
            }
            if (segKind == HlsContainerKind.MPEG_TS || initKind == HlsContainerKind.MPEG_TS) {
                return HlsContainerKind.MPEG_TS
            }
            return HlsContainerKind.UNKNOWN
        }

        fun isStandaloneItemDefinitivelyIncompatiblePreDownload(
            segUrl: String,
            initMap: HlsPlaylistParser.HlsInitSegment?
        ): Boolean {
            if (outputIsFmp4 && initMap == null) return true
            val preKind = classifyStandalonePreDownloadDefiniteContainer(segUrl, initMap)
            return (preKind == HlsContainerKind.FMP4 && !outputIsFmp4) ||
                (preKind == HlsContainerKind.MPEG_TS && outputIsFmp4)
        }

        suspend fun probeOrFetchInitMapForStandalone(
            scopedInitKey: String,
            initMap: HlsPlaylistParser.HlsInitSegment,
            segmentUrl: String,
            needsInit: Boolean
        ): Pair<ByteArray?, Boolean> {
            if (probedIncompatibleInitKeys.containsKey(scopedInitKey)) {
                return null to true
            }
            val existingCached = tracker.getCachedInitMap(scopedInitKey)?.takeIf { it.isNotEmpty() }
                ?: prefetchedStandaloneInitBytesByRawKey.remove(initMap.cacheKey)?.takeIf { it.isNotEmpty() }?.also { prefetched ->
                    val prefetchedAdj = HlsStreamTapHub.adjudicateSegmentContainer(
                        segmentUrl = segmentUrl,
                        initMapUrl = initMap.url,
                        initBytes = prefetched,
                        hasInitMap = true
                    )
                    if (prefetchedAdj.isCompatibleWithOutput(outputIsFmp4)) {
                        tracker.cacheInitMap(scopedInitKey, prefetched)
                    } else {
                        probedIncompatibleInitKeys[scopedInitKey] = true
                    }
                }
            if (probedIncompatibleInitKeys.containsKey(scopedInitKey)) {
                return null to true
            }
            if (existingCached != null) {
                val adj = HlsStreamTapHub.adjudicateSegmentContainer(
                    segmentUrl = segmentUrl,
                    initMapUrl = initMap.url,
                    initBytes = existingCached,
                    hasInitMap = true
                )
                if (!adj.isCompatibleWithOutput(outputIsFmp4)) {
                    probedIncompatibleInitKeys[scopedInitKey] = true
                    return null to true
                }
                session.clearRecoverableGapByInitKey(scopedInitKey)
                return existingCached to false
            }
            if (!needsInit && scopedInitKey == tracker.writtenInitMapKey) {
                // Already verified & written to the open output sink in this scope.
                return null to false
            }
            val downloaded = fetchStagedHls(session, resumeTapIfReady) {
                downloadHlsBytesBounded(session, initMap.url, activeHeaders, initMap.byteRange)
            }
            if (downloaded == null || downloaded.isEmpty()) {
                return null to false
            }
            val adj = HlsStreamTapHub.adjudicateSegmentContainer(
                segmentUrl = segmentUrl,
                initMapUrl = initMap.url,
                initBytes = downloaded,
                hasInitMap = true
            )
            if (!adj.isCompatibleWithOutput(outputIsFmp4)) {
                probedIncompatibleInitKeys[scopedInitKey] = true
                return null to true
            }
            tracker.cacheInitMap(scopedInitKey, downloaded)
            if (tracker.hasCachedInitMap(scopedInitKey)) {
                session.clearRecoverableGapByInitKey(scopedInitKey)
            }
            return downloaded to false
        }

        fun commitInitMapAndMedia(
            initKey: String?,
            initBytes: ByteArray?,
            chunks: List<ByteArray>,
            chunkLengths: IntArray,
            totalBytes: Int,
            durationSec: Double,
            segmentIsFmp4: Boolean,
            fullWriter: HlsHandoffHistory.Writer? = null,
            sequence: Long? = null
        ): CommitMediaOutcome {
            if (totalBytes <= 0) return CommitMediaOutcome.CONTAINER_INCOMPATIBLE
            if (segmentIsFmp4 != outputIsFmp4) {
                recordContainerMismatchGap(incomingIsFmp4 = segmentIsFmp4)
                return CommitMediaOutcome.CONTAINER_INCOMPATIBLE
            }
            val hasInitKey = !initKey.isNullOrEmpty()
            if (outputIsFmp4 && !hasInitKey) {
                recordContainerMismatchGap(incomingIsFmp4 = false)
                return CommitMediaOutcome.CONTAINER_INCOMPATIBLE
            }
            var resolvedInitToWrite: ByteArray? = null
            if (hasInitKey && initKey != tracker.writtenInitMapKey) {
                val effectiveInitBytes = initBytes?.takeIf { it.isNotEmpty() }
                    ?: tracker.getCachedInitMap(initKey)?.takeIf { it.isNotEmpty() }
                if (effectiveInitBytes == null) {
                    return CommitMediaOutcome.MISSING_INIT
                }
                resolvedInitToWrite = effectiveInitBytes
            }
            // Defense-in-depth independent init + media byte adjudication BEFORE writing any bytes
            // so cross-container writes (e.g. TS init + fMP4 moof media or vice versa) are impossible.
            val sniffInitBytes = resolvedInitToWrite
                ?: initBytes?.takeIf { it.isNotEmpty() }
                ?: initKey?.let { tracker.getCachedInitMap(it) }
            val initByteKind = HlsStreamTapHub.sniffContainerFromBytes(sniffInitBytes)
            val mediaByteKind = HlsStreamTapHub.sniffContainerFromChunks(chunks, chunkLengths, totalBytes)
            val expectedKind = if (outputIsFmp4) HlsContainerKind.FMP4 else HlsContainerKind.MPEG_TS
            if (initByteKind != HlsContainerKind.UNKNOWN &&
                mediaByteKind != HlsContainerKind.UNKNOWN &&
                initByteKind != mediaByteKind
            ) {
                recordContainerConflictOrMismatchGap(
                    HlsContainerAdjudication(
                        kind = HlsContainerKind.UNKNOWN,
                        hasInitMediaConflict = true,
                        initByteKind = initByteKind,
                        mediaByteKind = mediaByteKind
                    )
                )
                return CommitMediaOutcome.CONTAINER_INCOMPATIBLE
            }
            if (initByteKind != HlsContainerKind.UNKNOWN && initByteKind != expectedKind) {
                recordContainerMismatchGap(incomingIsFmp4 = (initByteKind == HlsContainerKind.FMP4))
                return CommitMediaOutcome.CONTAINER_INCOMPATIBLE
            }
            if (mediaByteKind != HlsContainerKind.UNKNOWN && mediaByteKind != expectedKind) {
                recordContainerMismatchGap(incomingIsFmp4 = (mediaByteKind == HlsContainerKind.FMP4))
                return CommitMediaOutcome.CONTAINER_INCOMPATIBLE
            }
            val proof = if (fullWriter != null && (!hasInitKey || sniffInitBytes != null)) {
                handoff?.identify(fullWriter, sniffInitBytes, chunks, chunkLengths, sequence)
            } else null
            if (proof != null && handoff != null && handoff.consumeReplayedPrefix(proof)) {
                // These exact bytes (including the init, if any) are already on disk. Let the
                // caller bind the new sequence to its own scope, without counting duration twice.
                if (resolvedInitToWrite != null && hasInitKey) {
                    tracker.markInitMapWritten(initKey)
                    session.clearRecoverableGapByInitKey(initKey)
                }
                return CommitMediaOutcome.COMMITTED
            }
            val adjusted = mp4Timeline?.write(resolvedInitToWrite, chunks, chunkLengths, totalBytes, countingWriter)
            if (adjusted != true) {
                if (resolvedInitToWrite != null) countingWriter.write(resolvedInitToWrite)
                for (i in chunks.indices) {
                    val len = chunkLengths[i]
                    if (len > 0) {
                        countingWriter.write(chunks[i], 0, len)
                    }
                }
            }
            if (resolvedInitToWrite != null && hasInitKey) {
                tracker.markInitMapWritten(initKey)
                session.clearRecoverableGapByInitKey(initKey)
            }
            session.committedMediaBytes.addAndGet(totalBytes.toLong())
            hasWrittenAnySegments = true
            prefetchedInitialMedia = null
            countingWriter.flush()
            handoff?.committed(proof)
            session.addCommittedHlsDuration(durationSec)
            return CommitMediaOutcome.COMMITTED
        }

        // Missing manifest items may still be replaced by the full segment in a later
        // poll. Key by sequence, since servers often reuse one placeholder URL for gaps.
        fun noteManifestGap(seq: Long, part: Int? = null) {
            if (seq <= tracker.lastFullSequence) return
            val ledgerScope = activeLedgerScopeKey()
            if (part != null && tracker.isPartSegmentAlreadyCovered(seq, part, "", ledgerScope)) return
            if (part == null && tracker.isFullSegmentAlreadyCovered(seq, "", ledgerScope)) return
            val key = HlsStreamTapHub.buildSegmentRecoveryKey(
                "manifest-gap-$seq", ledgerScope, 0L, seq, part
            ) ?: return
            session.recordRecoverableGap(key, "直播源标记了不可用的 HLS 分片 #$seq，录像可能不完整")
        }

        fun recordMissingInitGap(
            dedupKey: String,
            ledgerScopeKey: String,
            seqNum: Long?,
            partIndex: Int? = null
        ) {
            val segRecoveryKey = HlsStreamTapHub.buildSegmentRecoveryKey(
                dedupKey = dedupKey,
                sourceScopeKey = ledgerScopeKey,
                sourceScopeRevision = 0L,
                sequenceNumber = seqNum,
                partIndex = partIndex
            )
            val reason = if (session.stopRequested.get()) {
                "停止录像时缺少必需的 fMP4 初始化分片，部分片段未能写入"
            } else {
                "缺少必需的 fMP4 初始化分片，部分录像片段未能写入"
            }
            if (segRecoveryKey != null) {
                session.recordRecoverableGap(segRecoveryKey, reason)
            } else {
                session.recordUnrecoverableGap(reason)
            }
        }

        // A player will never request an EXT-X-GAP segment. Only after all older
        // PARTs have been flushed can a committed forward jump prove a missing parent.
        fun noteSharedSequenceJump(seq: Long, ledgerScope: String) {
            val last = tracker.lastFullSequence
            if (last < 0L || seq <= last || seq - last <= 1L || ledgerScope != activeLedgerScopeKey()) return
            if (parseTapSourceScopeKey(currentSourceScopeKey.orEmpty()) == null) return
            settleExpiredMedia(ledgerScope, seq)
            session.recordUnrecoverableGap("共享 HLS 录像缺少 ${seq - last - 1L} 个分片，录像可能不完整")
        }

        fun commitStagedSequence(
            seq: Long,
            reason: StagedCommitReason,
            allowNetworkInitFetch: Boolean = true
        ) {
            if (session.sinkWriteError != null) return
            val hadPriorCommitted = tracker.hasCommittedAnySequence
            val flush = tracker.takeStagedSequenceForCommit(seq) ?: return
            if (flush.partsToCommit.isEmpty()) return

            when {
                flush.hasInternalGap -> {
                    session.recordUnrecoverableGap("LL-HLS 分片 #$seq 存在部分片段缺失，录像可能不完整")
                }

                flush.missingStartFromZero && hadPriorCommitted -> {
                    session.recordUnrecoverableGap("LL-HLS 分片 #$seq 缺失起始片段，录像可能不完整")
                }

                reason == StagedCommitReason.SERVER_EOF && !flush.isProvablyCompleteByManifest -> {
                    session.recordUnrecoverableGap("直播结束时末尾 LL-HLS 分片未确认完整")
                }

                reason == StagedCommitReason.SOURCE_SCOPE_CHANGED && !flush.isProvablyCompleteByManifest -> {
                    session.recordUnrecoverableGap("切换媒体源时 LL-HLS 分片 #$seq 未确认完整，可能缺失尾部")
                }

                (reason == StagedCommitReason.SEQUENCE_ROLLED_OVER ||
                    reason == StagedCommitReason.MEMORY_BUDGET_EVICTION) &&
                    !flush.isProvablyCompleteByManifest -> {
                    session.recordUnrecoverableGap("LL-HLS 分片 #$seq 仅收到部分数据，可能缺失尾部")
                }
            }

            for (partIdxInFlush in flush.partsToCommit.indices) {
                val part = flush.partsToCommit[partIdxInFlush]
                if (part.minRequiredInitCommitVersion > 0L && !part.initMapCacheKey.isNullOrEmpty()) {
                    tracker.enforceMinimumInitCommitVersion(
                        cacheKey = part.initMapCacheKey,
                        minRequiredCommitVersion = part.minRequiredInitCommitVersion
                    )
                }
                val needsInit = !part.initMapCacheKey.isNullOrEmpty() &&
                    part.initMapCacheKey != tracker.writtenInitMapKey
                val initBytes = if (needsInit) {
                    ensureInitMapCached(
                        initKey = part.initMapCacheKey,
                        initUrl = part.initMapUrl,
                        initRange = part.initMapByteRange,
                        allowNetworkFetch = allowNetworkInitFetch,
                        minRequiredCommitVersion = part.minRequiredInitCommitVersion
                    )
                } else {
                    null
                }
                if (needsInit && initBytes == null) {
                    for (remIdx in partIdxInFlush until flush.partsToCommit.size) {
                        val remPart = flush.partsToCommit[remIdx]
                        val remLedgerScope = buildLedgerScopeKey(remPart.sourceScopeKey, remPart.sourceScopeRevision)
                            .ifEmpty { activeLedgerScopeKey() }
                        recordMissingInitGap(
                            dedupKey = remPart.dedupKey,
                            ledgerScopeKey = remLedgerScope,
                            seqNum = remPart.parentSequenceNumber,
                            partIndex = remPart.partIndex
                        )
                    }
                    break
                }
                val effectivePartInitBytes = initBytes ?: tracker.getCachedInitMap(part.initMapCacheKey)
                val partAdj = HlsStreamTapHub.adjudicateSegmentContainer(
                    segmentUrl = part.dedupKey.substringBefore('#'),
                    initMapUrl = part.initMapUrl,
                    initBytes = effectivePartInitBytes,
                    mediaChunks = part.chunks,
                    mediaChunkLengths = part.chunkLengths,
                    mediaTotalBytes = part.totalBytes,
                    hasInitMap = !part.initMapCacheKey.isNullOrEmpty()
                )
                val partAlreadyWrittenOpaqueInit = !part.initMapCacheKey.isNullOrEmpty() &&
                    effectivePartInitBytes == null &&
                    part.initMapCacheKey == tracker.writtenInitMapKey &&
                    partAdj.initByteKind == HlsContainerKind.UNKNOWN &&
                    partAdj.mediaByteKind == HlsContainerKind.UNKNOWN &&
                    !partAdj.hasInitMediaConflict &&
                    part.segmentIsFmp4 == outputIsFmp4
                if (!partAlreadyWrittenOpaqueInit && !partAdj.isCompatibleWithOutput(outputIsFmp4)) {
                    recordContainerConflictOrMismatchGap(partAdj)
                    continue
                }
                val commitOutcome = commitInitMapAndMedia(
                    initKey = part.initMapCacheKey,
                    initBytes = initBytes,
                    chunks = part.chunks,
                    chunkLengths = part.chunkLengths,
                    totalBytes = part.totalBytes,
                    durationSec = part.durationSec,
                    segmentIsFmp4 = outputIsFmp4
                )
                if (commitOutcome != CommitMediaOutcome.COMMITTED) {
                    if (commitOutcome == CommitMediaOutcome.MISSING_INIT) {
                        for (remIdx in partIdxInFlush until flush.partsToCommit.size) {
                            val remPart = flush.partsToCommit[remIdx]
                            val remLedgerScope = buildLedgerScopeKey(remPart.sourceScopeKey, remPart.sourceScopeRevision)
                                .ifEmpty { activeLedgerScopeKey() }
                            recordMissingInitGap(
                                dedupKey = remPart.dedupKey,
                                ledgerScopeKey = remLedgerScope,
                                seqNum = remPart.parentSequenceNumber,
                                partIndex = remPart.partIndex
                            )
                        }
                        break
                    }
                    continue
                }
                val partLedgerScope = buildLedgerScopeKey(part.sourceScopeKey, part.sourceScopeRevision)
                    .ifEmpty { activeLedgerScopeKey() }
                noteSharedSequenceJump(seq, partLedgerScope)
                tracker.markPartSegmentWritten(
                    parentSequenceNumber = part.parentSequenceNumber,
                    partIndex = part.partIndex,
                    dedupKey = part.dedupKey,
                    sourceScopeKey = partLedgerScope
                )
                session.clearRecoverableGapBySegmentKey(part.dedupKey, partLedgerScope, part.partIndex, seq)
                session.clearCommittedManifestGap(
                    partLedgerScope, seq, part.partIndex,
                    complete = flush.isProvablyCompleteByManifest && partIdxInFlush == flush.partsToCommit.lastIndex
                )
            }
        }

        fun flushStagedSequencesBefore(seq: Long, reason: StagedCommitReason) {
            val older = tracker.stagedSequencesBefore(seq)
            for (stagedSeq in older) {
                commitStagedSequence(stagedSeq, reason, allowNetworkInitFetch = !session.stopRequested.get())
            }
        }

        fun flushProvablyCompleteStagedPrefix(beforeSeqExclusive: Long) {
            val older = tracker.stagedSequencesBefore(beforeSeqExclusive)
            for (stagedSeq in older) {
                if (!tracker.isStagedSequenceProvablyComplete(stagedSeq)) {
                    break
                }
                commitStagedSequence(
                    stagedSeq,
                    StagedCommitReason.SEQUENCE_ROLLED_OVER,
                    allowNetworkInitFetch = !session.stopRequested.get()
                )
            }
        }

        fun enforceStagedSequenceWindow(latestSeq: Long) {
            while (true) {
                val oldest = tracker.oldestStagedSequence() ?: break
                if (latestSeq - oldest < MAX_STAGED_UNCOMMITTED_SEQUENCES) break
                commitStagedSequence(
                    oldest,
                    StagedCommitReason.SEQUENCE_ROLLED_OVER,
                    allowNetworkInitFetch = !session.stopRequested.get()
                )
            }
        }

        fun flushAllStagedSequences(reason: StagedCommitReason, allowNetworkInitFetch: Boolean) {
            val all = tracker.allStagedSequencesAscending()
            for (stagedSeq in all) {
                commitStagedSequence(stagedSeq, reason, allowNetworkInitFetch = allowNetworkInitFetch)
            }
        }

        fun enforceStagedPartMemoryBudget() {
            while (tracker.totalStagedBytes > MAX_STAGED_PART_BYTES) {
                val oldest = tracker.oldestStagedSequence() ?: break
                commitStagedSequence(
                    oldest,
                    StagedCommitReason.MEMORY_BUDGET_EVICTION,
                    allowNetworkInitFetch = !session.stopRequested.get()
                )
            }
        }

        fun transitionSourceScope(newScopeKey: String, sourceScopeRevision: Long = 0L) {
            if (newScopeKey.isEmpty()) return
            val incomingTap = parseTapSourceScopeKey(newScopeKey)
            if (incomingTap != null && incomingTap.first > 0L && incomingTap.first < highestSeenTapGeneration) {
                // Monotonic generation guard: never revert scope backwards for a late callback from an older generation.
                return
            }
            if (sourceScopeRevision > 0L && sourceScopeRevision < highestSeenScopeRevision) {
                // Monotonic intra-generation revision guard: never revert scope backwards for a late rendition callback.
                return
            }
            if (sourceScopeRevision > highestSeenScopeRevision) {
                highestSeenScopeRevision = sourceScopeRevision
            }
            val prevScope = currentSourceScopeKey
            val sameScopeAndRevision = prevScope == newScopeKey &&
                (sourceScopeRevision <= 0L ||
                    currentSourceScopeRevision <= 0L ||
                    sourceScopeRevision == currentSourceScopeRevision)
            if (sameScopeAndRevision) {
                if (sourceScopeRevision > currentSourceScopeRevision) {
                    currentSourceScopeRevision = sourceScopeRevision
                    tracker.updateActiveScopeKey(buildLedgerScopeKey(newScopeKey, sourceScopeRevision))
                }
                recordObservedTapScope(newScopeKey)
                return
            }
            val targetLedgerScopeKey = buildLedgerScopeKey(newScopeKey, sourceScopeRevision)
            if (prevScope != null) {
                val staleSeqs = if (prevScope == newScopeKey) {
                    tracker.allStagedSequencesAscending()
                } else {
                    tracker.stagedSequencesNotMatchingScope(newScopeKey)
                }
                for (staleSeq in staleSeqs) {
                    commitStagedSequence(
                        seq = staleSeq,
                        reason = StagedCommitReason.SOURCE_SCOPE_CHANGED,
                        allowNetworkInitFetch = !session.stopRequested.get()
                    )
                }
                if (prevScope == newScopeKey) {
                    tracker.clearPublishedSpecs()
                } else {
                    tracker.evictPublishedSpecsNotMatchingScope(newScopeKey)
                }
                tracker.resetForNewSourceScope(
                    retainExactPositions = expiredMedia?.scope == activeLedgerScopeKey(),
                    newSourceScopeKey = targetLedgerScopeKey
                )
                // Generations and recorder epochs identify writers, not necessarily different
                // playlists. Keep the sequence clock across a reconnect to the same resource.
                if (!sameHandoffPlaylist(prevScope, newScopeKey)) handoff?.newTimeline()
            } else {
                tracker.setActiveScopeKeyIfUnset(targetLedgerScopeKey)
            }
            currentSourceScopeKey = newScopeKey
            currentSourceScopeRevision = sourceScopeRevision
            lastStandaloneParsedMediaPlaylist = null
            if (incomingTap != null) {
                if (incomingTap.first > highestSeenTapGeneration) {
                    highestSeenTapGeneration = incomingTap.first
                }
                lastTapSourceGeneration = incomingTap.first
                if (incomingTap.second.isNotEmpty()) {
                    lastTapNormalizedPlaylistUrl = incomingTap.second
                }
            } else {
                lastTapSourceGeneration = null
                lastTapNormalizedPlaylistUrl = null
            }
        }

        fun writeTappedSegment(seg: HlsTappedSegment) {
            if (!acceptTapScope(seg.sourceGeneration, seg.sourceScopeRevision)) return
            if (seg.totalBytes <= 0) {
                session.recordUnrecoverableGap("HLS 分片返回空响应体（0 字节）")
                return
            }
            if (seg.minRequiredInitCommitVersion > 0L && !seg.initMapCacheKey.isNullOrEmpty()) {
                tracker.enforceMinimumInitCommitVersion(
                    cacheKey = seg.initMapCacheKey,
                    minRequiredCommitVersion = seg.minRequiredInitCommitVersion
                )
            }
            val effectiveScopeKey = seg.sourceScopeKey.ifEmpty {
                val current = currentSourceScopeKey
                val genBase = "gen:${seg.sourceGeneration}"
                if (current != null && (current == genBase || current.startsWith("$genBase:"))) {
                    current
                } else {
                    genBase
                }
            }
            val initialAdj = adjudicateTappedSegment(seg)
            val preFetchInitBytes = tracker.getCachedInitMap(seg.initMapCacheKey)
            val preFetchAlreadyWrittenOpaque = !seg.initMapCacheKey.isNullOrEmpty() &&
                preFetchInitBytes == null &&
                seg.initMapCacheKey == tracker.writtenInitMapKey &&
                initialAdj.initByteKind == HlsContainerKind.UNKNOWN &&
                initialAdj.mediaByteKind == HlsContainerKind.UNKNOWN &&
                !initialAdj.hasInitMediaConflict
            val preFetchDeferForAmbiguousInit = !seg.initMapCacheKey.isNullOrEmpty() &&
                preFetchInitBytes == null &&
                seg.initMapCacheKey != tracker.writtenInitMapKey &&
                !initialAdj.hasInitMediaConflict &&
                initialAdj.mediaByteKind == HlsContainerKind.UNKNOWN &&
                HlsStreamTapHub.classifySegmentContainerUrlOnlyOrNull(
                    segmentUrl = seg.url,
                    initMapUrl = seg.initMapUrl,
                    hasInitMap = true
                ) == null
            if (!preFetchAlreadyWrittenOpaque &&
                !preFetchDeferForAmbiguousInit &&
                !initialAdj.isCompatibleWithOutput(outputIsFmp4)
            ) {
                val prevScope = currentSourceScopeKey
                val sameScopeAndRevision = prevScope == effectiveScopeKey &&
                    (seg.sourceScopeRevision <= 0L ||
                        currentSourceScopeRevision <= 0L ||
                        seg.sourceScopeRevision == currentSourceScopeRevision)
                if (prevScope != null && effectiveScopeKey.isNotEmpty() && !sameScopeAndRevision) {
                    val staleSeqs = if (prevScope == effectiveScopeKey) {
                        tracker.allStagedSequencesAscending()
                    } else {
                        tracker.stagedSequencesNotMatchingScope(effectiveScopeKey)
                    }
                    for (staleSeq in staleSeqs) {
                        commitStagedSequence(
                            seq = staleSeq,
                            reason = StagedCommitReason.SOURCE_SCOPE_CHANGED,
                            allowNetworkInitFetch = !session.stopRequested.get()
                        )
                    }
                }
                tapCurrentScopeIncompatibleContainer = true
                recordContainerConflictOrMismatchGap(initialAdj)
                return
            }
            tapCurrentScopeIncompatibleContainer = false
            transitionSourceScope(effectiveScopeKey, seg.sourceScopeRevision)
            val initKey = seg.initMapCacheKey
            val initRange = seg.initMapByteRange?.let {
                HlsPlaylistParser.HlsByteRange(length = it.length, offset = it.offset)
            }
            val dedupKey = normalizeHlsRawUrlAndRangeDedupKey(
                rawUrl = seg.url,
                rangeOffset = seg.byteRange?.offset,
                rangeLength = seg.byteRange?.length
            )
            val partIdx = seg.partIndex
            val seqNum = seg.sequenceNumber
            val ledgerScopeKey = activeLedgerScopeKey()

            if (partIdx != null && seqNum != null) {
                // Keep recent unproved parent sequences staged and replaceable when a newer
                // in-progress #EXT-X-PART (e.g. 101.0 while 100.0 is staged) arrives; only commit
                // older sequences that are already provably complete or exceed the sliding window.
                flushProvablyCompleteStagedPrefix(seqNum)
                enforceStagedSequenceWindow(seqNum)
                if (!tracker.shouldWritePartSegment(
                        parentSequenceNumber = seqNum,
                        partIndex = partIdx,
                        dedupKey = dedupKey,
                        enforceMonotonicSequence = true,
                        sourceScopeKey = ledgerScopeKey
                    )
                ) {
                    if (tracker.isPartSegmentAlreadyCovered(seqNum, partIdx, dedupKey, ledgerScopeKey)) {
                        session.clearRecoverableGapBySegmentKey(dedupKey, ledgerScopeKey, partIdx, seqNum)
                    } else {
                        session.recordUnrecoverableGap(
                            "共享 LL-HLS 部分分片 #${seqNum}.$partIdx 晚于更新序号抵达，未能按序写入录像"
                        )
                    }
                    return
                }
                val needsInit = !initKey.isNullOrEmpty() && initKey != tracker.writtenInitMapKey
                var resolvedPartInitBytes: ByteArray? = null
                if (needsInit) {
                    val cached = ensureInitMapCached(
                        initKey = initKey,
                        initUrl = seg.initMapUrl,
                        initRange = initRange,
                        allowNetworkFetch = !session.stopRequested.get(),
                        minRequiredCommitVersion = seg.minRequiredInitCommitVersion
                    )
                    if (cached == null) {
                        recordMissingInitGap(dedupKey, ledgerScopeKey, seqNum, partIdx)
                        return
                    }
                    resolvedPartInitBytes = cached
                }
                val finalPartAdj = adjudicateTappedSegment(seg, overrideInitBytes = resolvedPartInitBytes)
                val partOpaqueAlreadyWritten = !initKey.isNullOrEmpty() &&
                    resolvedPartInitBytes == null &&
                    tracker.getCachedInitMap(initKey) == null &&
                    initKey == tracker.writtenInitMapKey &&
                    finalPartAdj.initByteKind == HlsContainerKind.UNKNOWN &&
                    finalPartAdj.mediaByteKind == HlsContainerKind.UNKNOWN &&
                    !finalPartAdj.hasInitMediaConflict
                if (!partOpaqueAlreadyWritten && !finalPartAdj.isCompatibleWithOutput(outputIsFmp4)) {
                    tapCurrentScopeIncompatibleContainer = true
                    recordContainerConflictOrMismatchGap(finalPartAdj)
                    return
                }
                val staged = tracker.stagePartSegment(
                    StagedHlsPart(
                        parentSequenceNumber = seqNum,
                        partIndex = partIdx,
                        dedupKey = dedupKey,
                        sourceScopeKey = effectiveScopeKey,
                        durationSec = seg.durationSec,
                        targetDurationSec = seg.targetDurationSec,
                        initMapCacheKey = initKey,
                        initMapUrl = seg.initMapUrl,
                        initMapByteRange = initRange,
                        chunks = seg.chunks,
                        chunkLengths = seg.chunkLengths,
                        totalBytes = seg.totalBytes,
                        sourceScopeRevision = currentSourceScopeRevision,
                        segmentIsFmp4 = outputIsFmp4,
                        minRequiredInitCommitVersion = seg.minRequiredInitCommitVersion
                    )
                )
                if (!staged) return
                session.clearRecoverableGapBySegmentKey(dedupKey, ledgerScopeKey, partIdx, seqNum)
                prefetchedInitialMedia = null
                enforceStagedPartMemoryBudget()
            } else if (partIdx != null) {
                if (!tracker.shouldWritePartSegment(null, partIdx, dedupKey, sourceScopeKey = ledgerScopeKey)) {
                    if (tracker.isPartSegmentAlreadyCovered(null, partIdx, dedupKey, ledgerScopeKey)) {
                        session.clearRecoverableGapBySegmentKey(dedupKey, ledgerScopeKey, partIdx)
                    }
                    return
                }
                val needsInit = !initKey.isNullOrEmpty() && initKey != tracker.writtenInitMapKey
                val initBytes = if (needsInit) {
                    ensureInitMapCached(
                        initKey = initKey,
                        initUrl = seg.initMapUrl,
                        initRange = initRange,
                        allowNetworkFetch = !session.stopRequested.get(),
                        minRequiredCommitVersion = seg.minRequiredInitCommitVersion
                    )
                        ?: run {
                            recordMissingInitGap(dedupKey, ledgerScopeKey, null, partIdx)
                            return
                        }
                } else {
                    null
                }
                val finalPartAdj = adjudicateTappedSegment(seg, overrideInitBytes = initBytes)
                val partOpaqueAlreadyWritten = !initKey.isNullOrEmpty() &&
                    initBytes == null &&
                    tracker.getCachedInitMap(initKey) == null &&
                    initKey == tracker.writtenInitMapKey &&
                    finalPartAdj.initByteKind == HlsContainerKind.UNKNOWN &&
                    finalPartAdj.mediaByteKind == HlsContainerKind.UNKNOWN &&
                    !finalPartAdj.hasInitMediaConflict
                if (!partOpaqueAlreadyWritten && !finalPartAdj.isCompatibleWithOutput(outputIsFmp4)) {
                    tapCurrentScopeIncompatibleContainer = true
                    recordContainerConflictOrMismatchGap(finalPartAdj)
                    return
                }
                when (commitInitMapAndMedia(initKey, initBytes, seg.chunks, seg.chunkLengths, seg.totalBytes, seg.durationSec, outputIsFmp4)) {
                    CommitMediaOutcome.COMMITTED -> Unit
                    CommitMediaOutcome.MISSING_INIT -> {
                        recordMissingInitGap(dedupKey, ledgerScopeKey, null, partIdx)
                        return
                    }
                    CommitMediaOutcome.CONTAINER_INCOMPATIBLE -> {
                        tapCurrentScopeIncompatibleContainer = true
                        return
                    }
                }
                tracker.markPartSegmentWritten(null, partIdx, dedupKey, sourceScopeKey = ledgerScopeKey)
                session.clearRecoverableGapBySegmentKey(dedupKey, ledgerScopeKey, partIdx)
            } else {
                if (!tracker.shouldWriteFullSegment(
                        sequenceNumber = seqNum,
                        dedupKey = dedupKey,
                        enforceMonotonicSequence = true,
                        sourceScopeKey = ledgerScopeKey
                    )
                ) {
                    if (tracker.isFullSegmentAlreadyCovered(seqNum, dedupKey, ledgerScopeKey)) {
                        session.clearRecoverableGapBySegmentKey(dedupKey, ledgerScopeKey, sequenceNumber = seqNum)
                        if (seqNum != null) {
                            session.clearRecoverableGapsForSequence(ledgerScopeKey, seqNum)
                        }
                    } else {
                        session.recordUnrecoverableGap(
                            "共享 HLS 分片 #${seqNum ?: "?"} 晚于更新序号抵达，未能按序写入录像"
                        )
                    }
                    if (seqNum != null) {
                        tracker.discardStagedParts(seqNum)
                    }
                    return
                }
                if (seqNum != null) {
                    flushStagedSequencesBefore(seqNum, StagedCommitReason.SEQUENCE_ROLLED_OVER)
                }
                val needsInit = !initKey.isNullOrEmpty() && initKey != tracker.writtenInitMapKey
                val initBytes = if (needsInit) {
                    ensureInitMapCached(
                        initKey = initKey,
                        initUrl = seg.initMapUrl,
                        initRange = initRange,
                        allowNetworkFetch = !session.stopRequested.get(),
                        minRequiredCommitVersion = seg.minRequiredInitCommitVersion
                    )
                        ?: run {
                            recordMissingInitGap(dedupKey, ledgerScopeKey, seqNum)
                            return
                        }
                } else {
                    null
                }
                val finalSegAdj = adjudicateTappedSegment(seg, overrideInitBytes = initBytes)
                val segOpaqueAlreadyWritten = !initKey.isNullOrEmpty() &&
                    initBytes == null &&
                    tracker.getCachedInitMap(initKey) == null &&
                    initKey == tracker.writtenInitMapKey &&
                    finalSegAdj.initByteKind == HlsContainerKind.UNKNOWN &&
                    finalSegAdj.mediaByteKind == HlsContainerKind.UNKNOWN &&
                    !finalSegAdj.hasInitMediaConflict
                if (!segOpaqueAlreadyWritten && !finalSegAdj.isCompatibleWithOutput(outputIsFmp4)) {
                    tapCurrentScopeIncompatibleContainer = true
                    recordContainerConflictOrMismatchGap(finalSegAdj)
                    return
                }
                when (commitInitMapAndMedia(
                    initKey, initBytes, seg.chunks, seg.chunkLengths, seg.totalBytes, seg.durationSec, outputIsFmp4,
                    fullWriter = HlsHandoffHistory.Writer.Player(seg.sourceGeneration, currentSourceScopeRevision),
                    sequence = seqNum
                )) {
                    CommitMediaOutcome.COMMITTED -> Unit
                    CommitMediaOutcome.MISSING_INIT -> {
                        recordMissingInitGap(dedupKey, ledgerScopeKey, seqNum)
                        return
                    }
                    CommitMediaOutcome.CONTAINER_INCOMPATIBLE -> {
                        tapCurrentScopeIncompatibleContainer = true
                        return
                    }
                }
                if (seqNum != null) {
                    noteSharedSequenceJump(seqNum, ledgerScopeKey)
                    settleExpiredMedia(ledgerScopeKey, seqNum, dedupKey)
                }
                tracker.markFullSegmentWritten(seqNum, dedupKey, sourceScopeKey = ledgerScopeKey)
                session.clearRecoverableGapBySegmentKey(dedupKey, ledgerScopeKey, sequenceNumber = seqNum)
                if (seqNum != null) {
                    session.clearRecoverableGapsForSequence(ledgerScopeKey, seqNum)
                }
            }
        }

        fun handleHlsTapEvent(ev: HlsTapEvent) {
            when (ev) {
                is HlsTapEvent.PlaylistFormatResolved -> {
                    if (!acceptTapScope(ev.sourceGeneration, ev.sourceScopeRevision)) return
                    if (ev.hasIncompatibleExternalAudio) {
                        tapIncompatibleExternalAudio = true
                        requireMasterMuxedProof = true
                        mediaPlaylistUrl = currentStream.url
                        standaloneMasterDefinedVariables = emptyMap()
                        lastStandaloneParsedMediaPlaylist = null
                        quietly { tapAttachment?.subscription?.close() }
                        tapAttachment = null
                        session.activeTapSubscription = null
                    } else {
                        if (ev.usesFmp4InitMap != outputIsFmp4) {
                            if (!tapCurrentScopeIncompatibleContainer) {
                                tapCurrentScopeIncompatibleContainer = true
                                recordContainerMismatchGap(incomingIsFmp4 = ev.usesFmp4InitMap)
                            }
                        } else {
                            tapCurrentScopeIncompatibleContainer = false
                        }
                        lastTapActivityMonoMs = recorderMonotonicMs()
                        tapActivityEvents += 1L
                    }
                }

                is HlsTapEvent.SourceScopeChanged -> {
                    if (!acceptTapScope(ev.sourceGeneration, ev.sourceScopeRevision)) return
                    transitionSourceScope(ev.sourceScopeKey, ev.sourceScopeRevision)
                    lastTapActivityMonoMs = recorderMonotonicMs()
                    tapActivityEvents += 1L
                }

                is HlsTapEvent.InitSegment -> {
                    if (!acceptTapScope(ev.sourceGeneration, ev.sourceScopeRevision)) return
                    if (ev.bytes.isNotEmpty()) {
                        if (tracker.isInitCommitVersionStale(ev.cacheKey, ev.initCommitVersion)) {
                            lastTapActivityMonoMs = recorderMonotonicMs()
                            tapActivityEvents += 1L
                            return
                        }
                        val initIsFmp4 = classifyInitEventIsFmp4(ev.url, ev.bytes)
                        if (initIsFmp4 != outputIsFmp4) {
                            tapCurrentScopeIncompatibleContainer = true
                            recordContainerMismatchGap(incomingIsFmp4 = initIsFmp4)
                            lastTapActivityMonoMs = recorderMonotonicMs()
                            tapActivityEvents += 1L
                            return
                        }
                        if (tracker.cacheInitMap(ev.cacheKey, ev.bytes, ev.initCommitVersion)) {
                            tapCurrentScopeIncompatibleContainer = false
                            session.clearRecoverableGapByInitKey(ev.cacheKey)
                        }
                    }
                    lastTapActivityMonoMs = recorderMonotonicMs()
                    tapActivityEvents += 1L
                }

                is HlsTapEvent.InitSegmentRevoked -> {
                    if (!acceptTapScope(ev.sourceGeneration, ev.sourceScopeRevision)) return
                    tracker.revokeInitMap(ev.cacheKey, ev.revokedUpToCommitVersion)
                    lastTapActivityMonoMs = recorderMonotonicMs()
                    tapActivityEvents += 1L
                }

                is HlsTapEvent.PublishedSegmentPartSpecs -> {
                    if (!acceptTapScope(ev.sourceGeneration, ev.sourceScopeRevision)) return
                    for (spec in ev.specs) {
                        if (!acceptTapScope(ev.sourceGeneration, spec.sourceScopeRevision)) continue
                        if (spec.sourceScopeKey.isNotEmpty()) {
                            transitionSourceScope(spec.sourceScopeKey, spec.sourceScopeRevision)
                        }
                        tracker.recordPublishedSegmentPartSpec(spec)
                    }
                    tracker.maxStagedSequence()?.let { maxStaged ->
                        flushProvablyCompleteStagedPrefix(maxStaged)
                    }
                    lastTapActivityMonoMs = recorderMonotonicMs()
                    tapActivityEvents += 1L
                }

                is HlsTapEvent.MediaSegment -> {
                    if (!acceptTapScope(ev.segment.sourceGeneration, ev.segment.sourceScopeRevision)) return
                    lastTapActivityMonoMs = recorderMonotonicMs()
                    tapActivityEvents += 1L
                    if (standaloneBridgeLogged) {
                        standaloneBridgeLogged = false
                        AppLog.i(
                            LOG_TAG,
                            "Resumed HLS shared tap recording after standalone bridge: session=${session.sessionId}"
                        )
                    }
                    writeTappedSegment(ev.segment)
                }

                is HlsTapEvent.MediaSegmentDropped -> {
                    if (!acceptTapScope(ev.sourceGeneration, ev.sourceScopeRevision)) return
                    recordDropAlert(ev.reason)
                    AppLog.w(
                        LOG_TAG,
                        "HLS tap unrecoverable segment drop: session=${session.sessionId} reason=${HlsStreamTapHub.parseDropReason(ev.reason).first}"
                    )
                }

                is HlsTapEvent.TapDetached -> {
                    if (detachedSinceMonoMs == 0L) {
                        detachedSinceMonoMs = recorderMonotonicMs()
                    }
                }
            }
        }

        fun replayStopDrainedBatch(events: List<HlsTapEvent>) {
            if (events.isEmpty()) return
            val slices = partitionStopBatchIntoScopeSlices(events)
            for (slice in slices) {
                val sliceMaxRevokedByKey = HashMap<String, Long>()
                for (ev in slice) {
                    if (ev is HlsTapEvent.InitSegmentRevoked && ev.cacheKey.isNotEmpty()) {
                        val prev = sliceMaxRevokedByKey[ev.cacheKey] ?: 0L
                        if (ev.revokedUpToCommitVersion > prev) {
                            sliceMaxRevokedByKey[ev.cacheKey] = ev.revokedUpToCommitVersion
                        }
                    }
                }
                val appliedInits = HashSet<HlsTapEvent.InitSegment>()
                for (idx in slice.indices) {
                    val ev = slice[idx]
                    when (ev) {
                        is HlsTapEvent.PlaylistFormatResolved -> {
                            if (ev.hasIncompatibleExternalAudio &&
                                acceptTapScope(ev.sourceGeneration, ev.sourceScopeRevision)
                            ) {
                                tapIncompatibleExternalAudio = true
                                requireMasterMuxedProof = true
                                return
                            }
                        }

                        is HlsTapEvent.TapDetached -> Unit

                        is HlsTapEvent.InitSegment -> {
                            if (appliedInits.add(ev)) {
                                handleHlsTapEvent(ev)
                            }
                        }

                        is HlsTapEvent.InitSegmentRevoked -> {
                            handleHlsTapEvent(ev)
                        }

                        is HlsTapEvent.MediaSegment -> {
                            val initKey = ev.segment.initMapCacheKey
                            val minReq = ev.segment.minRequiredInitCommitVersion
                            if (!initKey.isNullOrEmpty() && minReq > 0L) {
                                tracker.enforceMinimumInitCommitVersion(initKey, minReq)
                            }
                            if (!initKey.isNullOrEmpty() && !tracker.isInitMapCurrentlyAvailable(initKey)) {
                                // Only borrow a later queued InitSegment for this media segment if it
                                // arrives BEFORE any intervening higher-sequence segment using a different
                                // init key (otherwise a late init after a newer sequence like FULL12 would
                                // violate causal ordering and mask an out-of-order missing-init gap).
                                val segSeq = ev.segment.sequenceNumber
                                var candidateInit: HlsTapEvent.InitSegment? = null
                                for (j in (idx + 1) until slice.size) {
                                    when (val later = slice[j]) {
                                        is HlsTapEvent.InitSegmentRevoked -> {
                                            if (later.cacheKey == initKey) {
                                                // Do not look past an explicit revocation for initKey.
                                                break
                                            }
                                        }
                                        is HlsTapEvent.InitSegment -> {
                                            if (later.cacheKey == initKey && later.bytes.isNotEmpty()) {
                                                val revokedVer = sliceMaxRevokedByKey[initKey] ?: 0L
                                                val revoked = revokedVer > 0L &&
                                                    (later.initCommitVersion <= 0L || later.initCommitVersion <= revokedVer)
                                                val meetsMinReq = minReq <= 0L || later.initCommitVersion >= minReq
                                                if (!revoked && meetsMinReq) {
                                                    val prev = candidateInit
                                                    if (prev == null ||
                                                        (later.initCommitVersion > 0L && prev.initCommitVersion < later.initCommitVersion) ||
                                                        (later.initCommitVersion == 0L && prev.initCommitVersion == 0L)
                                                    ) {
                                                        candidateInit = later
                                                    }
                                                }
                                            }
                                        }
                                        is HlsTapEvent.MediaSegment -> {
                                            val laterSeq = later.segment.sequenceNumber
                                            if (segSeq != null &&
                                                laterSeq != null &&
                                                laterSeq > segSeq &&
                                                later.segment.initMapCacheKey != initKey
                                            ) {
                                                break
                                            }
                                        }
                                        else -> Unit
                                    }
                                }
                                val deferredInit = candidateInit
                                if (deferredInit != null &&
                                    appliedInits.add(deferredInit)
                                ) {
                                    handleHlsTapEvent(deferredInit)
                                }
                            }
                            handleHlsTapEvent(ev)
                        }

                        is HlsTapEvent.SourceScopeChanged,
                        is HlsTapEvent.PublishedSegmentPartSpecs,
                        is HlsTapEvent.MediaSegmentDropped -> {
                            handleHlsTapEvent(ev)
                        }
                    }
                }
            }
        }

        fun drainHlsTapQueue(queue: HlsTapEventQueue, isFinalDrain: Boolean = false) {
            var sawDropEvent = false
            if (isFinalDrain) {
                val finalEvents = ArrayList<HlsTapEvent>()
                while (true) {
                    val ev = queue.channel.tryReceive().getOrNull() ?: break
                    queue.onEventConsumed(ev)
                    if (ev is HlsTapEvent.MediaSegmentDropped) {
                        sawDropEvent = true
                    }
                    finalEvents.add(ev)
                }
                replayStopDrainedBatch(finalEvents)
            } else {
                while (!session.stopRequested.get()) {
                    val ev = queue.channel.tryReceive().getOrNull() ?: break
                    queue.onEventConsumed(ev)
                    if (ev is HlsTapEvent.MediaSegmentDropped) {
                        sawDropEvent = true
                    }
                    handleHlsTapEvent(ev)
                }
            }
            if (queue.consumeOverflowDropped()) {
                AppLog.w(LOG_TAG, "HLS tap queue overflow drop: session=${session.sessionId}")
                if (!sawDropEvent) {
                    session.recordUnrecoverableGap("共享 HLS 录像缓冲队列溢出，已丢弃部分分片")
                }
            }
            if (queue.consumeUndeliveredDropped()) {
                session.recordUnrecoverableGap("共享 HLS 分流队列事件未送达，部分分片未能写入")
            }
        }

        try {
            if (pendingStopDrainEvents.isNotEmpty()) {
                val batch = ArrayList(pendingStopDrainEvents)
                pendingStopDrainEvents.clear()
                lastTapActivityMonoMs = recorderMonotonicMs()
                tapActivityEvents += batch.size.toLong()
                replayStopDrainedBatch(batch)
            }
            if (pendingInitialTapSegments.isNotEmpty()) {
                lastTapActivityMonoMs = recorderMonotonicMs()
                tapActivityEvents += pendingInitialTapSegments.size.toLong()
                for (initialSeg in pendingInitialTapSegments) {
                    writeTappedSegment(initialSeg)
                }
                pendingInitialTapSegments.clear()
            }

            while (!session.stopRequested.get()) {
                if (provider != null && tapQueue != null) {
                    val activeQueue = tapQueue
                    // Always drain the existing queue BEFORE checking detach/reattach or standalone fallback
                    // so buffered segments and MediaSegmentDropped/overflow alerts are never abandoned.
                    drainHlsTapQueue(activeQueue)
                    if (session.stopRequested.get()) break

                    val attached = !tapIncompatibleExternalAudio &&
                        tapAttachment != null &&
                        tapAttachment!!.subscription.isAttached &&
                        !activeQueue.detached.get()
                    val activelyStreaming = !tapIncompatibleExternalAudio &&
                        provider.isActivelyStreamingForTap(session.room, currentStream)

                    if (!attached && activelyStreaming && !tapIncompatibleExternalAudio && !session.stopRequested.get()) {
                        // Detach old listener first (waits for all in-flight producer callbacks),
                        // seal old queue atomically, then drain every buffered event before replacing tapQueue.
                        quietly { tapAttachment?.subscription?.close() }
                        tapAttachment = null
                        session.activeTapSubscription = null
                        activeQueue.markClosed()
                        drainHlsTapQueue(activeQueue)
                        if (tapIncompatibleExternalAudio || session.stopRequested.get()) {
                            continue
                        }

                        val freshQueue = HlsTapEventQueue(
                            onLateEventAfterClose = {
                                if (!session.stopRequested.get()) {
                                    session.recordUnrecoverableGap("共享分流切换时存在迟到未落盘分片")
                                }
                            },
                            onEventUndelivered = { ev ->
                                if (!session.stopRequested.get()) {
                                    val reason = if (ev is HlsTapEvent.MediaSegmentDropped) {
                                        HlsStreamTapHub.parseDropReason(ev.reason).first
                                    } else {
                                        "共享 HLS 分流队列事件未送达，部分分片未能写入"
                                    }
                                    session.recordUnrecoverableGap(reason)
                                }
                            }
                        )
                        val reattached = provider.attachHlsTap(session.room, currentStream, freshQueue)
                        if (reattached != null) {
                            session.currentHlsTapQueue = freshQueue
                            session.activeTapSubscription = reattached.subscription
                            tapQueue = freshQueue
                            tapAttachment = reattached
                            val rb = reattached.initialBootstrap
                            val acceptedBootGen = acceptTapScope(rb.sourceGeneration, rb.sourceScopeRevision)
                            if (acceptedBootGen && rb.sourceScopeKey.isNotEmpty()) {
                                transitionSourceScope(rb.sourceScopeKey, rb.sourceScopeRevision)
                            }
                            if (acceptedBootGen) {
                                val bootKnownFormat = rb.playlistKnown || rb.usesFmp4InitMap || rb.initMapBytes != null
                                val bootIsFmp4 = classifyBootstrapIsFmp4(rb)
                                if (!rb.hasIncompatibleExternalAudio && bootKnownFormat) {
                                    if (bootIsFmp4 != outputIsFmp4) {
                                        if (!tapCurrentScopeIncompatibleContainer) {
                                            tapCurrentScopeIncompatibleContainer = true
                                            recordContainerMismatchGap(incomingIsFmp4 = bootIsFmp4)
                                        }
                                    } else {
                                        tapCurrentScopeIncompatibleContainer = false
                                    }
                                }
                                if (!rb.hasIncompatibleExternalAudio && bootIsFmp4 == outputIsFmp4) {
                                    tracker.cacheInitMap(rb.initMapCacheKey, rb.initMapBytes, rb.initMapCommitVersion)
                                    val initKey = rb.initMapCacheKey
                                    if (!initKey.isNullOrEmpty() &&
                                        ((rb.initMapBytes != null && rb.initMapBytes.isNotEmpty()) ||
                                            tracker.isInitMapSatisfied(initKey))
                                    ) {
                                        session.clearRecoverableGapByInitKey(initKey)
                                    }
                                }
                                for (spec in rb.publishedSegmentPartSpecs) {
                                    if (!acceptTapScope(rb.sourceGeneration, spec.sourceScopeRevision)) continue
                                    if (spec.sourceScopeKey.isNotEmpty()) {
                                        transitionSourceScope(spec.sourceScopeKey, spec.sourceScopeRevision)
                                    }
                                    tracker.recordPublishedSegmentPartSpec(spec)
                                }
                            }
                            if (rb.hasIncompatibleExternalAudio) {
                                tapIncompatibleExternalAudio = true
                                requireMasterMuxedProof = true
                                mediaPlaylistUrl = currentStream.url
                                standaloneMasterDefinedVariables = emptyMap()
                                lastStandaloneParsedMediaPlaylist = null
                                quietly { reattached.subscription.close() }
                                tapAttachment = null
                                session.activeTapSubscription = null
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
                    drainHlsTapQueue(currentQueue)

                    if (session.stopRequested.get()) break

                    val nowAttached = !tapIncompatibleExternalAudio &&
                        tapAttachment != null &&
                        tapAttachment!!.subscription.isAttached &&
                        !currentQueue.detached.get()
                    if (!nowAttached && detachedSinceMonoMs == 0L) {
                        detachedSinceMonoMs = recorderMonotonicMs()
                    }

                    val nowStreaming = !tapIncompatibleExternalAudio &&
                        provider.isActivelyStreamingForTap(session.room, currentStream)
                    val idleMs = (recorderMonotonicMs() - lastTapActivityMonoMs).coerceAtLeast(0L)

                    if (nowAttached && (nowStreaming || idleMs < HLS_PAUSE_FALLBACK_IDLE_MS)) {
                        // Media, Stop and detach wake the queue directly. During an
                        // active segment, avoid checking pause before it could matter.
                        val waitMs = (HLS_PAUSE_FALLBACK_IDLE_MS - idleMs).coerceIn(250L, 1_000L)
                        val ev = currentQueue.receiveOrTimeout(waitMs)
                        if (ev != null) {
                            currentQueue.onEventConsumed(ev)
                            if (!session.stopRequested.get() ||
                                ev is HlsTapEvent.SourceScopeChanged ||
                                ev is HlsTapEvent.MediaSegment ||
                                ev is HlsTapEvent.InitSegment ||
                                ev is HlsTapEvent.InitSegmentRevoked ||
                                ev is HlsTapEvent.PublishedSegmentPartSpecs ||
                                ev is HlsTapEvent.MediaSegmentDropped
                            ) {
                                handleHlsTapEvent(ev)
                            }
                        }
                        continue
                    }

                    if (!nowAttached && !tapIncompatibleExternalAudio) {
                        val detachedElapsed = (recorderMonotonicMs() - detachedSinceMonoMs).coerceAtLeast(0L)
                        if (detachedElapsed < TAP_DETACH_FALLBACK_GRACE_MS) {
                            awaitSleepOrStop(session, TAP_DETACH_FALLBACK_GRACE_MS - detachedElapsed)
                            continue
                        }
                    }

                    // Drain any final queued events before falling back to standalone polling
                    drainHlsTapQueue(currentQueue)
                    if (session.stopRequested.get()) break

                    if (!standaloneBridgeLogged) {
                        standaloneBridgeLogged = true
                        standaloneScopeEpoch += 1L
                        AppLog.i(
                            LOG_TAG,
                            "Switching HLS recording to standalone playlist polling: session=${session.sessionId} attached=$nowAttached idleMs=$idleMs"
                        )
                    }
                } else if (standaloneScopeEpoch == 0L) {
                    standaloneScopeEpoch = 1L
                }

                // Standalone .m3u8 polling (used directly when tapProvider == null, or as pause/detach bridge)
                val expiresAt = currentStream.expiresAtEpochSec
                val nowWallMs = System.currentTimeMillis()
                val nowMonoMs = recorderMonotonicMs()
                val baseSec = lastProactiveHlsRenewWallMs / 1000L
                if (expiresAt != null &&
                    session.streamRenewer != null &&
                    expiresAt in (baseSec + 25L)..(baseSec + 30L * 86_400L) &&
                    nowMonoMs - lastProactiveHlsRenewMonoMs >= minProactiveHlsRenewIntervalMs &&
                    nowWallMs >= expiresAt * 1000L - proactiveHlsRenewLeadMs
                ) {
                    lastProactiveHlsRenewWallMs = nowWallMs
                    lastProactiveHlsRenewMonoMs = nowMonoMs
                    renewHlsPlaylist()
                }

                val mediaPlaylist: HlsPlaylistParser.HlsParsedPlaylist.Media =
                    prefetchedInitialMedia?.also { prefetchedInitialMedia = null } ?: try {
                        val resolved = fetchResolvedMediaPlaylist(
                            session = session,
                            playlistUrl = mediaPlaylistUrl,
                            headers = activeHeaders,
                            requireMasterWithMuxedVariant = requireMasterMuxedProof,
                            inheritedVariables = standaloneMasterDefinedVariables,
                            previousMediaPlaylist = lastStandaloneParsedMediaPlaylist
                        )
                        if (resolved.resolvedFromMuxedMaster) {
                            requireMasterMuxedProof = false
                        }
                        standaloneMasterDefinedVariables = resolved.masterDefinedVariables
                        mediaPlaylistUrl = HlsPlaylistParser.stripHlsSkipQueryParam(resolved.media.baseUrl)
                        consecutiveErrors = 0
                        resolved.media
                    } catch (e: UnsupportedExternalAudioException) {
                        val activeQueue = tapQueue
                        if (activeQueue != null && !tapIncompatibleExternalAudio && tapAttachment != null) {
                            val prevTapEvents = tapActivityEvents
                            drainHlsTapQueue(activeQueue)
                            val resumedOnTap = !tapIncompatibleExternalAudio &&
                                tapAttachment != null &&
                                tapAttachment!!.subscription.isAttached &&
                                !activeQueue.detached.get() &&
                                tapActivityEvents > prevTapEvents
                            if (resumedOnTap) {
                                continue
                            }
                        }
                        throw e
                    } catch (e: IOException) {
                        if (session.stopRequested.get()) break
                        consecutiveErrors += 1
                        // Return to the outer loop on reconnection so a resumed shared tap
                        // can supply queued segments before opening another HTTP connection.
                        if (consecutiveErrors < MAX_RECORDER_RENEW_FAILURES && awaitRecordingNetwork(session)) continue
                        if (consecutiveErrors <= MAX_RECORDER_RENEW_FAILURES && renewHlsPlaylist()) {
                            awaitSleepOrStop(session, 500L)
                            continue
                        }
                        if (consecutiveErrors >= MAX_RECORDER_RENEW_FAILURES) throw e
                        awaitSleepOrStop(session, 1_000L)
                        continue
                    }

                pendingRenewalPreviousMediaUrl?.let { prevUrl ->
                    pendingRenewalPreviousMediaUrl = null
                    val sameResource = HlsPlaylistParser.isSamePlaylistResource(prevUrl, mediaPlaylist.baseUrl)
                    if (!sameResource) {
                        lastTapSourceGeneration = null
                        lastTapNormalizedPlaylistUrl = null
                        standaloneScopeEpoch += 1L
                    }
                }
                val standaloneScopeKey = resolveStandaloneSourceScopeKey(
                    mediaPlaylistUrl = mediaPlaylist.baseUrl,
                    standaloneEpoch = standaloneScopeEpoch,
                    lastTapGeneration = lastTapSourceGeneration,
                    lastTapNormalizedPlaylistUrl = lastTapNormalizedPlaylistUrl
                )
                val standaloneNonPreloadParts = mediaPlaylist.partSegments.filter { !it.isPreloadHint && !it.isGap }
                val hasStandaloneMediaItems = mediaPlaylist.segments.any { !it.isGap } || standaloneNonPreloadParts.isNotEmpty()
                val allStandaloneItemsDefinitivelyIncompatible = !mediaPlaylist.hasUnverifiedDeltaSkip &&
                    hasStandaloneMediaItems &&
                    mediaPlaylist.segments.all { it.isGap || isStandaloneItemDefinitivelyIncompatiblePreDownload(it.url, it.initMap) } &&
                    standaloneNonPreloadParts.all { isStandaloneItemDefinitivelyIncompatiblePreDownload(it.url, it.initMap) }
                if (allStandaloneItemsDefinitivelyIncompatible) {
                    if (currentSourceScopeKey != null && standaloneScopeKey != currentSourceScopeKey) {
                        val staleSeqs = tracker.stagedSequencesNotMatchingScope(standaloneScopeKey)
                        for (staleSeq in staleSeqs) {
                            commitStagedSequence(
                                seq = staleSeq,
                                reason = StagedCommitReason.SOURCE_SCOPE_CHANGED,
                                allowNetworkInitFetch = !session.stopRequested.get()
                            )
                        }
                    }
                    recordContainerMismatchGap(incomingIsFmp4 = !outputIsFmp4)
                } else {
                    transitionSourceScope(standaloneScopeKey)
                    if (!mediaPlaylist.hasUnverifiedDeltaSkip) {
                        lastStandaloneParsedMediaPlaylist = mediaPlaylist
                    }
                    if (mediaPlaylist.hasUnresolvedVariables) {
                        session.recordUnrecoverableGap("HLS 播放列表包含未解析或非法的 #EXT-X-DEFINE 变量，无法安全解析分片地址")
                    }
                    if (mediaPlaylist.hasUnverifiedDeltaSkip) {
                        session.recordUnrecoverableGap("HLS 增量播放列表 (#EXT-X-SKIP) 缺少历史分片上下文，无法安全验证连续性与初始化段")
                    }
                    if (!mediaPlaylist.hasUnverifiedDeltaSkip) {
                        tracker.recordPublishedSegmentPartSpecs(
                            HlsStreamTapHub.extractPublishedSegmentPartSpecs(mediaPlaylist, standaloneScopeKey)
                        )
                    }

                    val playlistMaxSequence = if (mediaPlaylist.hasUnverifiedDeltaSkip) {
                        Long.MIN_VALUE
                    } else {
                        maxOf(
                            mediaPlaylist.segments.lastOrNull()?.sequenceNumber ?: Long.MIN_VALUE,
                            mediaPlaylist.partSegments.lastOrNull()?.parentSequenceNumber ?: Long.MIN_VALUE
                        )
                    }
                    if (playlistMaxSequence != Long.MIN_VALUE &&
                        tracker.wouldResetForMediaSequence(playlistMaxSequence)
                    ) {
                        flushAllStagedSequences(StagedCommitReason.SOURCE_SCOPE_CHANGED, allowNetworkInitFetch = !session.stopRequested.get())
                        tracker.handleMediaSequenceResetIfNeeded(playlistMaxSequence)
                        handoff?.newTimeline()
                    }

                    var skippedSeqCutoff = Long.MIN_VALUE
                    val candidates = if (mediaPlaylist.hasUnverifiedDeltaSkip) {
                        emptyList()
                    } else if (isFirstStandalonePoll &&
                        !hasWrittenAnySegments &&
                        !tracker.hasAnyStagedParts() &&
                        !mediaPlaylist.isEndList &&
                        mediaPlaylist.segments.size > 3
                    ) {
                        val skippedList = mediaPlaylist.segments.dropLast(3)
                        for (skipped in skippedList) {
                            tracker.rememberSkippedKey(normalizeHlsSegmentDedupKey(skipped), skipped.sequenceNumber)
                            if (skipped.sequenceNumber > skippedSeqCutoff) {
                                skippedSeqCutoff = skipped.sequenceNumber
                            }
                        }
                        mediaPlaylist.segments.takeLast(3)
                    } else {
                        mediaPlaylist.segments
                    }
                    if (!mediaPlaylist.hasUnverifiedDeltaSkip) {
                        isFirstStandalonePoll = false
                    }

                    val fullBySeq = LinkedHashMap<Long, HlsPlaylistParser.HlsMediaSegment>(candidates.size * 2)
                    for (seg in candidates) {
                        fullBySeq[seg.sequenceNumber] = seg
                    }
                    val partsBySeq = LinkedHashMap<Long, MutableList<HlsPlaylistParser.HlsPartSegment>>()
                    if (!mediaPlaylist.hasUnverifiedDeltaSkip) {
                        for (part in mediaPlaylist.partSegments) {
                            if (part.isPreloadHint) continue
                            if (part.parentSequenceNumber <= skippedSeqCutoff) continue
                            partsBySeq.getOrPut(part.parentSequenceNumber) { ArrayList() }.add(part)
                        }
                    }

                    val allSeqs = (fullBySeq.keys + partsBySeq.keys).sorted()
                    val maxPlaylistSeq = allSeqs.lastOrNull() ?: Long.MIN_VALUE
                    if (allSeqs.isNotEmpty()) {
                        val firstSeq = allSeqs.first()
                        flushStagedSequencesBefore(firstSeq, StagedCommitReason.SEQUENCE_ROLLED_OVER)
                        // Compare only in the current source scope, after flushing older parts.
                        // The intentional live-edge skip on first attach has no prior sequence.
                        val last = tracker.lastFullSequence
                        if (last >= 0L && firstSeq > last && firstSeq - last > 1L &&
                            !session.stopRequested.get()
                        ) {
                            settleExpiredMedia(activeLedgerScopeKey(), firstSeq)
                            session.recordUnrecoverableGap("HLS 直播窗口已跳过 ${firstSeq - last - 1L} 个分片，录像可能不完整")
                        }
                    }

                    sequences@ for (seq in allSeqs) {
                        if (session.stopRequested.get()) break
                        if (provider != null && !tapIncompatibleExternalAudio && provider.isActivelyStreamingForTap(session.room, currentStream)) {
                            break
                        }

                        val published = fullBySeq[seq]
                        if (published?.isGap == true) noteManifestGap(seq)
                        val fullSeg = published?.takeUnless { it.isGap }
                        if (fullSeg != null) {
                            if (fullSeg.hasInvalidByteRange || fullSeg.initMap?.hasInvalidByteRange == true) {
                                throw IOException(
                                    "Invalid #EXT-X-BYTERANGE declaration in HLS playlist for segment #${fullSeg.sequenceNumber}"
                                )
                            }
                            if (fullSeg.hasUnresolvedInitMap) {
                                session.recordUnrecoverableGap(
                                    "HLS 初始化段 (#EXT-X-MAP) 无法解析，跳过无头媒体分片 #${fullSeg.sequenceNumber}"
                                )
                                continue
                            }
                            if (isStandaloneItemDefinitivelyIncompatiblePreDownload(fullSeg.url, fullSeg.initMap)) {
                                recordContainerMismatchGap(incomingIsFmp4 = !outputIsFmp4)
                                continue
                            }
                            val dedupKey = normalizeHlsSegmentDedupKey(fullSeg)
                            if (probedConflictingStandaloneDedupKeys.remove(dedupKey) != null) {
                                continue
                            }
                            val standaloneLedgerScopeKey = activeLedgerScopeKey()
                            if (!tracker.shouldWriteFullSegment(
                                    sequenceNumber = fullSeg.sequenceNumber,
                                    dedupKey = dedupKey,
                                    enforceMonotonicSequence = true,
                                    sourceScopeKey = standaloneLedgerScopeKey
                                )
                            ) {
                                if (tracker.isFullSegmentAlreadyCovered(
                                        fullSeg.sequenceNumber,
                                        dedupKey,
                                        standaloneLedgerScopeKey
                                    )
                                ) {
                                    session.clearRecoverableGapBySegmentKey(dedupKey, standaloneLedgerScopeKey, sequenceNumber = fullSeg.sequenceNumber)
                                    session.clearRecoverableGapsForSequence(
                                        standaloneLedgerScopeKey,
                                        fullSeg.sequenceNumber
                                    )
                                }
                                tracker.discardStagedParts(seq)
                                continue
                            }

                            flushStagedSequencesBefore(seq, StagedCommitReason.SEQUENCE_ROLLED_OVER)
                            val initMap = fullSeg.initMap
                            val scopedInitKey = initMap?.let {
                                val initRev = if (parseTapSourceScopeKey(standaloneScopeKey) != null) {
                                    highestSeenScopeRevision
                                } else {
                                    0L
                                }
                                HlsStreamTapHub.buildScopedInitMapCacheKey(
                                    sourceScopeKey = standaloneScopeKey,
                                    sourceScopeRevision = initRev,
                                    rawCacheKey = it.cacheKey
                                )
                            }
                            val needsInit = initMap != null && scopedInitKey != tracker.writtenInitMapKey
                            var verifiedInitBytes: ByteArray? = null
                            if (initMap != null && scopedInitKey != null) {
                                val (probedInit, initMismatch) = probeOrFetchInitMapForStandalone(
                                    scopedInitKey = scopedInitKey,
                                    initMap = initMap,
                                    segmentUrl = fullSeg.url,
                                    needsInit = needsInit
                                )
                                if (resumeTapAfterFailure) break@sequences
                                if (initMismatch) {
                                    recordContainerMismatchGap(incomingIsFmp4 = !outputIsFmp4)
                                    continue
                                }
                                if (needsInit && probedInit == null) {
                                    if (!session.stopRequested.get()) {
                                        recordMissingInitGap(dedupKey, standaloneLedgerScopeKey, fullSeg.sequenceNumber)
                                    }
                                    break
                                }
                                verifiedInitBytes = probedInit
                            }

                            val downloaded = try {
                                prefetchedStandaloneMediaSlabsByDedupKey.remove(dedupKey)
                                    ?: fetchStagedHls(session, resumeTapIfReady) {
                                        downloadHlsSlabsBounded(session, fullSeg.url, activeHeaders, fullSeg.byteRange)
                                    } ?: break
                            } catch (expired: ExpiredHlsSegment) {
                                if (session.stopRequested.get()) break@sequences
                                // A live segment can slide out while disconnected. Re-fetch the
                                // playlist once per committed position, or resume the player's tap.
                                val committed = session.committedMediaBytes.get()
                                val resume = resumeTapIfReady()
                                if (!resume && (mediaPlaylist.isEndList || committed <= 0 || lastExpiredReloadBytes == committed)) {
                                    throw expired
                                }
                                expiredMedia = ExpiredHlsMedia(standaloneLedgerScopeKey, seq, dedupKey)
                                HlsStreamTapHub.buildSegmentRecoveryKey(
                                    dedupKey, standaloneLedgerScopeKey, 0L, seq, null
                                )?.let { session.recordRecoverableGap(it, "HLS 分片 #$seq 已过期，录像可能不完整") }
                                if (resume) break@sequences
                                lastExpiredReloadBytes = committed
                                reloadLiveWindow = true
                                break@sequences
                            }

                            val effectiveInitBytesForAdj = verifiedInitBytes
                                ?: scopedInitKey?.let { tracker.getCachedInitMap(it) }
                            val segAdj = HlsStreamTapHub.adjudicateSegmentContainer(
                                segmentUrl = fullSeg.url,
                                initMapUrl = initMap?.url,
                                initBytes = effectiveInitBytesForAdj,
                                mediaChunks = downloaded.chunks,
                                mediaChunkLengths = downloaded.chunkLengths,
                                mediaTotalBytes = downloaded.totalBytes,
                                hasInitMap = initMap != null
                            )
                            val segOpaqueAlreadyWritten = initMap != null &&
                                effectiveInitBytesForAdj == null &&
                                scopedInitKey == tracker.writtenInitMapKey &&
                                segAdj.initByteKind == HlsContainerKind.UNKNOWN &&
                                segAdj.mediaByteKind == HlsContainerKind.UNKNOWN &&
                                !segAdj.hasInitMediaConflict
                            if (!segOpaqueAlreadyWritten && !segAdj.isCompatibleWithOutput(outputIsFmp4)) {
                                recordContainerConflictOrMismatchGap(segAdj)
                                continue
                            }

                            when (
                                commitInitMapAndMedia(
                                    initKey = scopedInitKey,
                                    initBytes = verifiedInitBytes,
                                    chunks = downloaded.chunks,
                                    chunkLengths = downloaded.chunkLengths,
                                    totalBytes = downloaded.totalBytes,
                                    durationSec = fullSeg.durationSec,
                                    segmentIsFmp4 = outputIsFmp4,
                                    fullWriter = HlsHandoffHistory.Writer.Standalone(standaloneScopeEpoch),
                                    sequence = fullSeg.sequenceNumber
                                )
                            ) {
                                CommitMediaOutcome.COMMITTED -> Unit
                                CommitMediaOutcome.MISSING_INIT -> {
                                    if (!session.stopRequested.get()) {
                                        recordMissingInitGap(dedupKey, standaloneLedgerScopeKey, fullSeg.sequenceNumber)
                                    }
                                    break
                                }
                                CommitMediaOutcome.CONTAINER_INCOMPATIBLE -> {
                                    continue
                                }
                            }
                            tracker.markFullSegmentWritten(
                                sequenceNumber = fullSeg.sequenceNumber,
                                dedupKey = dedupKey,
                                sourceScopeKey = standaloneLedgerScopeKey
                            )
                            settleExpiredMedia(standaloneLedgerScopeKey, fullSeg.sequenceNumber, dedupKey)
                            session.clearRecoverableGapBySegmentKey(dedupKey, standaloneLedgerScopeKey, sequenceNumber = fullSeg.sequenceNumber)
                            session.clearRecoverableGapsForSequence(standaloneLedgerScopeKey, fullSeg.sequenceNumber)
                        } else {
                            flushProvablyCompleteStagedPrefix(seq)
                            enforceStagedSequenceWindow(seq)
                            val standaloneLedgerScopeKey = activeLedgerScopeKey()
                            val parts = partsBySeq[seq].orEmpty().sortedBy { it.partIndex }
                            var abortedPartDownload = false
                            for (part in parts) {
                                if (session.stopRequested.get()) {
                                    abortedPartDownload = true
                                    break
                                }
                                if (provider != null && !tapIncompatibleExternalAudio && provider.isActivelyStreamingForTap(session.room, currentStream)) {
                                    abortedPartDownload = true
                                    break
                                }
                                if (part.isGap) {
                                    noteManifestGap(seq, part.partIndex)
                                    continue
                                }
                                if (part.hasInvalidByteRange || part.initMap?.hasInvalidByteRange == true) {
                                    throw IOException(
                                        "Invalid #EXT-X-BYTERANGE declaration in HLS playlist for part #${part.parentSequenceNumber}.${part.partIndex}"
                                    )
                                }
                                if (part.hasUnresolvedInitMap) {
                                    session.recordUnrecoverableGap(
                                        "HLS 初始化段 (#EXT-X-MAP) 无法解析，跳过无头媒体分片 #${part.parentSequenceNumber}.${part.partIndex}"
                                    )
                                    continue
                                }
                                if (isStandaloneItemDefinitivelyIncompatiblePreDownload(part.url, part.initMap)) {
                                    recordContainerMismatchGap(incomingIsFmp4 = !outputIsFmp4)
                                    continue
                                }
                                val partKey = normalizeHlsRawUrlAndRangeDedupKey(
                                    rawUrl = part.url,
                                    rangeOffset = part.byteRange?.offset,
                                    rangeLength = part.byteRange?.length
                                )
                                if (probedConflictingStandaloneDedupKeys.remove(partKey) != null) {
                                    continue
                                }
                                if (!tracker.shouldWritePartSegment(
                                        parentSequenceNumber = part.parentSequenceNumber,
                                        partIndex = part.partIndex,
                                        dedupKey = partKey,
                                        enforceMonotonicSequence = true,
                                        sourceScopeKey = standaloneLedgerScopeKey
                                    )
                                ) {
                                    if (tracker.isPartSegmentAlreadyCovered(
                                            part.parentSequenceNumber,
                                            part.partIndex,
                                            partKey,
                                            standaloneLedgerScopeKey
                                        )
                                    ) {
                                        session.clearRecoverableGapBySegmentKey(
                                            partKey,
                                            standaloneLedgerScopeKey,
                                            part.partIndex,
                                            part.parentSequenceNumber
                                        )
                                    }
                                    continue
                                }

                                val initMap = part.initMap
                                val scopedInitKey = initMap?.let {
                                    val initRev = if (parseTapSourceScopeKey(standaloneScopeKey) != null) {
                                        highestSeenScopeRevision
                                    } else {
                                        0L
                                    }
                                    HlsStreamTapHub.buildScopedInitMapCacheKey(
                                        sourceScopeKey = standaloneScopeKey,
                                        sourceScopeRevision = initRev,
                                        rawCacheKey = it.cacheKey
                                    )
                                }
                                val needsInit = initMap != null && scopedInitKey != tracker.writtenInitMapKey
                                var verifiedPartInitBytes: ByteArray? = null
                                if (initMap != null && scopedInitKey != null) {
                                    val (probedInit, initMismatch) = probeOrFetchInitMapForStandalone(
                                        scopedInitKey = scopedInitKey,
                                        initMap = initMap,
                                        segmentUrl = part.url,
                                        needsInit = needsInit
                                    )
                                    if (resumeTapAfterFailure) break@sequences
                                    if (initMismatch) {
                                        recordContainerMismatchGap(incomingIsFmp4 = !outputIsFmp4)
                                        continue
                                    }
                                    if (needsInit && probedInit == null) {
                                        if (!session.stopRequested.get()) {
                                            recordMissingInitGap(
                                                partKey,
                                                standaloneLedgerScopeKey,
                                                part.parentSequenceNumber,
                                                part.partIndex
                                            )
                                        }
                                        abortedPartDownload = true
                                        break
                                    }
                                    verifiedPartInitBytes = probedInit
                                }

                                val downloaded = prefetchedStandaloneMediaSlabsByDedupKey.remove(partKey)
                                    ?: fetchStagedHls(session, resumeTapIfReady) {
                                        downloadHlsSlabsBounded(session, part.url, activeHeaders, part.byteRange)
                                    }
                                if (downloaded == null) {
                                    abortedPartDownload = true
                                    break
                                }

                                val effectivePartInitBytes = verifiedPartInitBytes
                                    ?: scopedInitKey?.let { tracker.getCachedInitMap(it) }
                                val partAdj = HlsStreamTapHub.adjudicateSegmentContainer(
                                    segmentUrl = part.url,
                                    initMapUrl = initMap?.url,
                                    initBytes = effectivePartInitBytes,
                                    mediaChunks = downloaded.chunks,
                                    mediaChunkLengths = downloaded.chunkLengths,
                                    mediaTotalBytes = downloaded.totalBytes,
                                    hasInitMap = initMap != null
                                )
                                val partOpaqueAlreadyWritten = initMap != null &&
                                    effectivePartInitBytes == null &&
                                    scopedInitKey == tracker.writtenInitMapKey &&
                                    partAdj.initByteKind == HlsContainerKind.UNKNOWN &&
                                    partAdj.mediaByteKind == HlsContainerKind.UNKNOWN &&
                                    !partAdj.hasInitMediaConflict
                                if (!partOpaqueAlreadyWritten && !partAdj.isCompatibleWithOutput(outputIsFmp4)) {
                                    recordContainerConflictOrMismatchGap(partAdj)
                                    continue
                                }

                                tracker.stagePartSegment(
                                    StagedHlsPart(
                                        parentSequenceNumber = part.parentSequenceNumber,
                                        partIndex = part.partIndex,
                                        dedupKey = partKey,
                                        sourceScopeKey = standaloneScopeKey,
                                        durationSec = part.durationSec,
                                        targetDurationSec = mediaPlaylist.targetDurationSec,
                                        initMapCacheKey = scopedInitKey,
                                        initMapUrl = initMap?.url,
                                        initMapByteRange = initMap?.byteRange,
                                        chunks = downloaded.chunks,
                                        chunkLengths = downloaded.chunkLengths,
                                        totalBytes = downloaded.totalBytes,
                                        sourceScopeRevision = if (standaloneScopeKey == currentSourceScopeKey) {
                                            currentSourceScopeRevision
                                        } else {
                                            0L
                                        },
                                        segmentIsFmp4 = outputIsFmp4
                                    )
                                )
                                session.clearRecoverableGapBySegmentKey(partKey, standaloneLedgerScopeKey, part.partIndex, part.parentSequenceNumber)
                                enforceStagedPartMemoryBudget()
                            }

                            if (abortedPartDownload) break
                            if (tracker.hasStagedPartsForSequence(seq)) {
                                if (seq < maxPlaylistSeq && fullBySeq.containsKey(maxPlaylistSeq)) {
                                    commitStagedSequence(
                                        seq,
                                        StagedCommitReason.SEQUENCE_ROLLED_OVER,
                                        allowNetworkInitFetch = !session.stopRequested.get()
                                    )
                                } else if (mediaPlaylist.isEndList) {
                                    val endListReason = if (session.stopRequested.get() &&
                                        session.stopReason == RecordingStopReason.USER_STOP
                                    ) {
                                        StagedCommitReason.USER_STOP
                                    } else {
                                        StagedCommitReason.SERVER_EOF
                                    }
                                    commitStagedSequence(
                                        seq,
                                        endListReason,
                                        allowNetworkInitFetch = !session.stopRequested.get()
                                    )
                                }
                            }
                        }
                    }
                }

                clearColdStartProbeCaches()
                if (resumeTapAfterFailure || reloadLiveWindow) {
                    resumeTapAfterFailure = false
                    reloadLiveWindow = false
                    continue
                }

                if (mediaPlaylist.isEndList || session.stopRequested.get()) {
                    break
                }

                val minDelayMs = if (provider != null) 500L else 750L
                val pollDelayMs = (mediaPlaylist.targetDurationSec * 500.0)
                    .toLong()
                    .coerceIn(minDelayMs, 2_500L)
                if (provider == null || tapIncompatibleExternalAudio) {
                    awaitSleepOrStop(session, pollDelayMs)
                    continue
                }
                var waitedMs = 0L
                while (waitedMs < pollDelayMs && !session.stopRequested.get()) {
                    if (provider.isActivelyStreamingForTap(session.room, currentStream)) break
                    val step = minOf(150L, pollDelayMs - waitedMs)
                    awaitSleepOrStop(session, step)
                    waitedMs += step
                }
            }
        } catch (changed: Fmp4TimelineChangedException) {
            // Don't let a final queue drain append bytes after an incompatible source.
            timelineStopped = true
            session.recordUnrecoverableGap(changed.message.orEmpty())
        } finally {
            clearColdStartProbeCaches()
            // Detach listener first (waits for in-flight producer callbacks), seal the queue,
            // then drain all remaining buffered events & staged parts before finalizing the sink.
            quietly { tapAttachment?.subscription?.close() }
            tapQueue?.markClosed()
            if (!timelineStopped && session.sinkWriteError == null) {
                try {
                    tapQueue?.let { drainHlsTapQueue(it, isFinalDrain = true) }
                    val finalReason = if (session.stopRequested.get() &&
                        session.stopReason == RecordingStopReason.USER_STOP
                    ) {
                        StagedCommitReason.USER_STOP
                    } else {
                        StagedCommitReason.SERVER_EOF
                    }
                    flushAllStagedSequences(
                        reason = finalReason,
                        allowNetworkInitFetch = false
                    )
                } catch (changed: Fmp4TimelineChangedException) {
                    session.recordUnrecoverableGap(changed.message.orEmpty())
                } catch (t: Throwable) {
                    session.recordSinkWriteError(t)
                }
            }
        }
    }

    // Only enter this path after a failed transfer of an established recording. A
    // disconnected device can exhaust every DNS/URL retry before Android finds a new
    // default network. Keep the tap and sink alive, without polling on the media path.
    private suspend fun awaitRecordingNetwork(session: ActiveRecordingSession, flv: Boolean = false): Boolean {
        if (session.stopRequested.get() || session.committedMediaBytes.get() <= 0L || !networkUnavailable()) {
            return false
        }
        repeat(NETWORK_GRACE_SECONDS) { second ->
            awaitSleepOrStop(session, 1_000L)
            if (session.stopRequested.get() || !networkUnavailable()) return true
            // FLV may restart at zero on a new CDN. The timestamps alone cannot then
            // prove continuity. Prefer an exact muxer gap warning if one is available.
            if (flv && second == 1) session.flvNetworkInterrupted = true
        }
        throw IOException("网络持续断开，未能恢复录制")
    }

    private suspend fun awaitSleepOrStop(session: ActiveRecordingSession, durationMs: Long) {
        if (durationMs <= 0L || session.stopRequested.get()) return
        withTimeoutOrNull(durationMs) {
            session.stopSignal.await()
        }
    }

    private data class FetchedPlaylist(
        val text: String,
        val finalUrl: String
    )

    private class StagedHlsBytes(
        val chunks: List<ByteArray>,
        val chunkLengths: IntArray,
        val totalBytes: Int
    )

    private enum class CommitMediaOutcome {
        COMMITTED,
        MISSING_INIT,
        CONTAINER_INCOMPATIBLE
    }

    private enum class StagedCommitReason {
        SEQUENCE_ROLLED_OVER,
        SOURCE_SCOPE_CHANGED,
        MEMORY_BUDGET_EVICTION,
        USER_STOP,
        SERVER_EOF
    }

    private data class ResolvedMediaPlaylist(
        val media: HlsPlaylistParser.HlsParsedPlaylist.Media,
        val resolvedFromMuxedMaster: Boolean,
        val masterDefinedVariables: Map<String, String> = emptyMap()
    )

    @Throws(IOException::class)
    private fun fetchResolvedMediaPlaylist(
        session: ActiveRecordingSession,
        playlistUrl: String,
        headers: Map<String, String>,
        requireMasterWithMuxedVariant: Boolean = false,
        inheritedVariables: Map<String, String> = emptyMap(),
        previousMediaPlaylist: HlsPlaylistParser.HlsParsedPlaylist.Media? = null
    ): ResolvedMediaPlaylist {
        val sanitizedUrl = HlsPlaylistParser.stripHlsSkipQueryParam(playlistUrl)
        val fetched = fetchPlaylistText(session, sanitizedUrl, headers)
        val prevForFetched = previousMediaPlaylist?.takeIf { prev ->
            HlsPlaylistParser.isSamePlaylistResource(prev.baseUrl, fetched.finalUrl)
        }
        return when (val parsed = HlsPlaylistParser.parse(
            playlistText = fetched.text,
            baseUrl = fetched.finalUrl,
            inheritedVariables = inheritedVariables,
            previousMediaPlaylist = prevForFetched
        )) {
            is HlsPlaylistParser.HlsParsedPlaylist.Media -> {
                if (requireMasterWithMuxedVariant) {
                    throw UnsupportedExternalAudioException()
                }
                val finalMedia = maybeRefetchFullPlaylistOnUnverifiedSkip(
                    session = session,
                    media = parsed,
                    headers = headers,
                    inheritedVariables = inheritedVariables,
                    previousMediaPlaylist = prevForFetched
                )
                ResolvedMediaPlaylist(
                    media = finalMedia,
                    resolvedFromMuxedMaster = false,
                    masterDefinedVariables = inheritedVariables
                )
            }
            is HlsPlaylistParser.HlsParsedPlaylist.Master -> {
                if (parsed.hasUnresolvedVariables) {
                    throw IOException("HLS Master 播放列表包含未解析或非法的 #EXT-X-DEFINE 变量")
                }
                if (parsed.variants.isEmpty()) {
                    throw IOException("HLS Master playlist contains no variant streams")
                }
                val best = parsed.bestMuxedVariant()
                    ?: throw UnsupportedExternalAudioException()
                val sanitizedBestUrl = HlsPlaylistParser.stripHlsSkipQueryParam(best.url)
                val subFetched = fetchPlaylistText(session, sanitizedBestUrl, headers)
                val prevForSub = previousMediaPlaylist?.takeIf { prev ->
                    HlsPlaylistParser.isSamePlaylistResource(prev.baseUrl, subFetched.finalUrl)
                }
                when (val subParsed = HlsPlaylistParser.parse(
                    playlistText = subFetched.text,
                    baseUrl = subFetched.finalUrl,
                    inheritedVariables = parsed.definedVariables,
                    previousMediaPlaylist = prevForSub
                )) {
                    is HlsPlaylistParser.HlsParsedPlaylist.Media -> {
                        val finalMedia = maybeRefetchFullPlaylistOnUnverifiedSkip(
                            session = session,
                            media = subParsed,
                            headers = headers,
                            inheritedVariables = parsed.definedVariables,
                            previousMediaPlaylist = prevForSub
                        )
                        ResolvedMediaPlaylist(
                            media = finalMedia,
                            resolvedFromMuxedMaster = true,
                            masterDefinedVariables = parsed.definedVariables
                        )
                    }
                    is HlsPlaylistParser.HlsParsedPlaylist.Master ->
                        throw IOException("Nested HLS Master playlist is invalid")
                }
            }
        }
    }

    private fun maybeRefetchFullPlaylistOnUnverifiedSkip(
        session: ActiveRecordingSession,
        media: HlsPlaylistParser.HlsParsedPlaylist.Media,
        headers: Map<String, String>,
        inheritedVariables: Map<String, String>,
        previousMediaPlaylist: HlsPlaylistParser.HlsParsedPlaylist.Media?
    ): HlsPlaylistParser.HlsParsedPlaylist.Media {
        if (!media.hasUnverifiedDeltaSkip || session.stopRequested.get()) return media
        val fullUrl = HlsPlaylistParser.stripHlsSkipQueryParam(media.baseUrl)
        if (fullUrl.isEmpty()) return media
        val retryFetched = runCatching {
            fetchPlaylistText(session, fullUrl, headers)
        }.getOrNull() ?: return media
        val prevForRetry = previousMediaPlaylist?.takeIf { prev ->
            HlsPlaylistParser.isSamePlaylistResource(prev.baseUrl, retryFetched.finalUrl)
        }
        val retryParsed = HlsPlaylistParser.parse(
            playlistText = retryFetched.text,
            baseUrl = retryFetched.finalUrl,
            inheritedVariables = inheritedVariables,
            previousMediaPlaylist = prevForRetry
        )
        return (retryParsed as? HlsPlaylistParser.HlsParsedPlaylist.Media) ?: media
    }

    @Throws(IOException::class)
    private fun fetchPlaylistText(
        session: ActiveRecordingSession,
        url: String,
        headers: Map<String, String>
    ): FetchedPlaylist {
        if (session.stopRequested.get()) {
            throw IOException("Recording stopped")
        }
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
                val finalUrl = resp.request.url.toString()
                val text = resp.body.readUtf8Limited(MAX_HLS_PLAYLIST_BYTES, "HLS playlist")
                return FetchedPlaylist(text = text, finalUrl = finalUrl)
            }
        } finally {
            session.unregisterCall(call)
        }
    }

    private class RetryableHlsDownload(message: String, cause: IOException? = null) : IOException(message, cause)
    private class ExpiredHlsSegment(message: String) : IOException(message)
    private data class ExpiredHlsMedia(val scope: String, val sequence: Long, val key: String)

    // Only retry isolated, uncommitted data. The cold-start probe already has its own
    // retry loop, and shared-tap, validation and sink errors must never replay media.
    private suspend fun <T : Any> fetchStagedHls(
        session: ActiveRecordingSession,
        resumeTapIfReady: () -> Boolean,
        download: () -> T?
    ): T? {
        var attempt = 0
        while (coroutineContext.isActive && !session.stopRequested.get()) {
            if (attempt > 0 && resumeTapIfReady()) return null
            try {
                return download()
            } catch (e: IOException) {
                if (session.stopRequested.get() || (attempt > 0 && resumeTapIfReady())) return null
                // DNS may lag briefly after Android reports a new default network.
                val transient = e is RetryableHlsDownload || e is EOFException ||
                    e is SocketTimeoutException || e is SocketException || e is UnknownHostException
                if (!transient || attempt >= 2) throw e
                attempt++
                if (!awaitRecordingNetwork(session)) {
                    awaitSleepOrStop(session, if (attempt == 1) 200L else 500L)
                }
            }
        }
        return null
    }

    private fun InputStream.readHlsBody(bytes: ByteArray, offset: Int, length: Int): Int =
        try {
            read(bytes, offset, length)
        } catch (e: IOException) {
            throw RetryableHlsDownload("HLS 分片传输中断", e)
        }

    /**
     * Downloads a standalone HLS media segment or LL-HLS part into bounded `64 KiB` memory slabs
     * (capped at [maxBytes]) and returns it ONLY when the entire response reaches clean completion
     * before user stop.
     */
    @Throws(IOException::class)
    private fun downloadHlsSlabsBounded(
        session: ActiveRecordingSession,
        url: String,
        headers: Map<String, String>,
        byteRange: HlsPlaylistParser.HlsByteRange?,
        maxBytes: Int = MAX_STANDALONE_HLS_SEGMENT_BYTES
    ): StagedHlsBytes? {
        var result: StagedHlsBytes? = null
        downloadHlsSegmentSlabsBounded(
            session = session,
            url = url,
            headers = headers,
            byteRange = byteRange,
            maxBytes = maxBytes
        ) { slabs, tailSlab, tailLength ->
            val chunkCount = slabs.size + if (tailLength > 0) 1 else 0
            val chunks = ArrayList<ByteArray>(chunkCount)
            val lengths = IntArray(chunkCount)
            var total = 0
            for (i in 0 until slabs.size) {
                val slab = slabs[i]
                chunks.add(slab)
                lengths[i] = slab.size
                total += slab.size
            }
            if (tailLength > 0) {
                chunks.add(tailSlab)
                lengths[slabs.size] = tailLength
                total += tailLength
            }
            if (total <= 0) {
                throw IOException("Empty response body for HLS segment/init map")
            }
            result = StagedHlsBytes(chunks = chunks, chunkLengths = lengths, totalBytes = total)
        }
        return result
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
            if (total <= 0) {
                throw IOException("Empty response body for HLS segment/init map")
            }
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
        if (byteRange != null) {
            if (byteRange.offset < 0L ||
                byteRange.length <= 0L ||
                byteRange.offset > Long.MAX_VALUE - (byteRange.length - 1L)
            ) {
                throw IOException("Invalid or overflowing HLS byte-range (${byteRange.offset}, ${byteRange.length})")
            }
            if (byteRange.length > maxBytes.toLong()) {
                throw IOException("HLS byte-range exceeds $maxBytes byte cap (${byteRange.length})")
            }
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
                    val message = "HTTP ${resp.code} downloading HLS segment"
                    if ((resp.code == 404 || resp.code == 410) && resp.header("Retry-After") == null) {
                        throw ExpiredHlsSegment(message)
                    }
                    if (resp.code in setOf(408, 429, 500, 502, 503, 504) && resp.header("Retry-After") == null) {
                        throw RetryableHlsDownload(message)
                    }
                    throw IOException(message)
                }
                val code = resp.code
                val declaredLen = resp.body.contentLength()
                val input = resp.body.byteStream()
                val slabs = ArrayList<ByteArray>(4)
                var currentSlab = ByteArray(SEGMENT_BUFFER_SLAB_BYTES)
                var slabOffset = 0
                var totalRead = 0

                if (byteRange != null) {
                    when (code) {
                        206 -> {
                            val contentRangeHeaders = resp.headers("Content-Range")
                            val contentRange = contentRangeHeaders.singleOrNull()
                            if (contentRange.isNullOrBlank() ||
                                !validateHttpContentRangeHeader(contentRange, byteRange.offset, byteRange.length)
                            ) {
                                throw IOException(
                                    "HTTP 206 response missing or invalid Content-Range header '${contentRangeHeaders.joinToString(",")}' for ${byteRange.httpRangeHeader}"
                                )
                            }
                            if (declaredLen >= 0L && declaredLen != byteRange.length) {
                                throw IOException(
                                    "Mismatched Content-Length $declaredLen for ${byteRange.httpRangeHeader}"
                                )
                            }
                            var reachedEof = false
                            while (!session.stopRequested.get()) {
                                if (slabOffset == currentSlab.size) {
                                    slabs.add(currentSlab)
                                    currentSlab = ByteArray(SEGMENT_BUFFER_SLAB_BYTES)
                                    slabOffset = 0
                                }
                                val n = input.readHlsBody(currentSlab, slabOffset, currentSlab.size - slabOffset)
                                if (n < 0) {
                                    reachedEof = true
                                    break
                                }
                                if (n == 0) continue
                                slabOffset += n
                                totalRead += n
                                if (totalRead.toLong() > byteRange.length || totalRead > maxBytes) {
                                    throw IOException("HLS byte-range response exceeded expected length (${byteRange.length})")
                                }
                            }
                            if (!reachedEof || session.stopRequested.get()) {
                                return
                            }
                            if (totalRead.toLong() != byteRange.length) {
                                throw EOFException("Truncated HLS byte-range segment ($totalRead / ${byteRange.length} bytes)")
                            }
                        }

                        200 -> {
                            val contentEncoding = resp.header("Content-Encoding")?.trim()
                            if (!contentEncoding.isNullOrEmpty() &&
                                !contentEncoding.equals("identity", ignoreCase = true)
                            ) {
                                throw IOException(
                                    "Unsupported Content-Encoding '$contentEncoding' on HTTP 200 byte-range fallback"
                                )
                            }
                            if (byteRange.offset > Long.MAX_VALUE - byteRange.length) {
                                throw IOException(
                                    "HTTP 200 full-resource fallback byte-range overflow (${byteRange.offset}, ${byteRange.length})"
                                )
                            }
                            val requiredEnd = byteRange.offset + byteRange.length
                            if (requiredEnd > maxBytes.toLong()) {
                                throw IOException(
                                    "HTTP 200 full-resource fallback exceeds $maxBytes byte cap ($requiredEnd)"
                                )
                            }
                            if (declaredLen >= 0L && declaredLen < requiredEnd) {
                                throw IOException(
                                    "HTTP 200 response too short ($declaredLen < $requiredEnd) for ${byteRange.httpRangeHeader}"
                                )
                            }

                            // Skip exactly byteRange.offset bytes cleanly without writing them
                            var remainingToSkip = byteRange.offset
                            if (remainingToSkip > 0L) {
                                val skipBuf = ByteArray(minOf(remainingToSkip, 8L * 1024L).toInt())
                                while (remainingToSkip > 0L && !session.stopRequested.get()) {
                                    val toSkip = minOf(remainingToSkip, skipBuf.size.toLong()).toInt()
                                    val n = input.readHlsBody(skipBuf, 0, toSkip)
                                    if (n < 0) {
                                        throw EOFException(
                                            "Unexpected EOF skipping byte-range offset (${byteRange.offset - remainingToSkip}/${byteRange.offset})"
                                        )
                                    }
                                    if (n == 0) continue
                                    remainingToSkip -= n.toLong()
                                }
                            }
                            if (session.stopRequested.get()) {
                                return
                            }

                            // Read ONLY byteRange.length bytes into bounded slabs
                            var remainingToRead = byteRange.length
                            while (remainingToRead > 0L && !session.stopRequested.get()) {
                                if (slabOffset == currentSlab.size) {
                                    slabs.add(currentSlab)
                                    currentSlab = ByteArray(SEGMENT_BUFFER_SLAB_BYTES)
                                    slabOffset = 0
                                }
                                val toRead = minOf(
                                    (currentSlab.size - slabOffset).toLong(),
                                    remainingToRead
                                ).toInt()
                                val n = input.readHlsBody(currentSlab, slabOffset, toRead)
                                if (n < 0) {
                                    throw EOFException(
                                        "Truncated HLS HTTP 200 byte-range fallback ($totalRead / ${byteRange.length} bytes)"
                                    )
                                }
                                if (n == 0) continue
                                slabOffset += n
                                totalRead += n
                                remainingToRead -= n.toLong()
                            }
                            if (session.stopRequested.get()) {
                                return
                            }
                        }

                        else -> {
                            throw IOException("Unexpected HTTP $code downloading HLS byte-range segment")
                        }
                    }
                } else {
                    if (code != 200) {
                        throw IOException("Unexpected HTTP $code downloading HLS segment")
                    }
                    if (declaredLen > maxBytes.toLong()) {
                        throw IOException("HLS segment exceeds $maxBytes byte cap ($declaredLen)")
                    }
                    var reachedEof = false
                    while (!session.stopRequested.get()) {
                        if (slabOffset == currentSlab.size) {
                            slabs.add(currentSlab)
                            currentSlab = ByteArray(SEGMENT_BUFFER_SLAB_BYTES)
                            slabOffset = 0
                        }
                        val n = input.readHlsBody(currentSlab, slabOffset, currentSlab.size - slabOffset)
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
                    if (declaredLen >= 0L && totalRead.toLong() > declaredLen) {
                        throw IOException("HLS segment exceeded its declared length")
                    }
                    if (totalRead.toLong() < declaredLen) {
                        throw EOFException("Truncated HLS segment ($totalRead / $declaredLen bytes)")
                    }
                }
                if (totalRead <= 0) {
                    throw IOException("Empty response body for HLS segment/init map")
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
        // Keep the original candidate order for failover indexes, but renew the line
        // that supplied the recording even when an independent request needed a backup.
        val activatedStream = activeFlvRecordingRoute(stream, candidates[candidateIndex].url)

        // Expiry and request headers are constant for this connection. Compute
        // the deadline once instead of scanning the headers for each socket read.
        val prefetchAtMonoMs = computeRecorderProactiveTriggerAtMs(activatedStream, startedAtMs)?.let {
            startedMonoMs + (it - startedAtMs).coerceAtLeast(0L)
        }
        private val closed = AtomicBoolean()

        fun closeQuietly(session: ActiveRecordingSession) {
            if (!closed.compareAndSet(false, true)) return
            session.unregisterCall(call)
            quietly { call.cancel() }
            quietly { inputStream.close() }
            quietly { response.close() }
        }
    }

    @Throws(IOException::class)
    private fun openFlvCandidate(
        session: ActiveRecordingSession,
        stream: PlayableStream,
        startIndex: Int,
        isAborted: () -> Boolean
    ): OpenedFlvConnection {
        val codec = session.initialStream.currentLine.videoCodec
        val seen = LinkedHashSet<String>()
        val candidates = ArrayList<FlvCandidate>()
        if (!isHlsStream(stream) && stream.currentLine.videoCodec == codec &&
            stream.url.isNotBlank() && seen.add(stream.url.trim())
        ) {
            val requested = stream.url.trim()
            val selected = stream.candidateUrls.firstOrNull {
                it.format == StreamFormat.FLV && it.url.trim() == requested && it.line.id == stream.currentLine.id
            }
            candidates.add(FlvCandidate(requested, mergeStreamHeaders(stream, selected?.headers.orEmpty())))
        }
        for (c in stream.candidateUrls) {
            if (!StreamPlayerController.isHlsCandidate(c) && c.line.videoCodec == codec &&
                c.url.isNotBlank() && seen.add(c.url.trim())
            ) {
                candidates.add(FlvCandidate(c.url.trim(), mergeStreamHeaders(stream, c.headers)))
            }
        }

        if (candidates.isEmpty()) throw IOException("没有与原录像编码相同的 FLV 线路，无法继续录制")
        var lastErr: IOException? = null
        for (i in startIndex until candidates.size) {
            if (session.stopRequested.get() || isAborted()) throw IOException("Recording stopped")
            val cand = candidates[i]
            if (flvDeadline(stream, cand.url) <= System.currentTimeMillis() / 1000L) {
                lastErr = IOException("录像线路已过期，需要重新获取")
                continue
            }
            val reqBuilder = Request.Builder().url(cand.url).get()
            for ((k, v) in cand.headers) {
                if (k.isNotBlank() && v.isNotBlank()) reqBuilder.header(k, v)
            }
            val call = callFactory.newCall(reqBuilder.build())
            session.registerCall(call)
            try {
                if (isAborted()) throw IOException("Recording handover completed")
                val response = call.execute()
                if (session.stopRequested.get() || isAborted()) {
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
        var terminal: RecordingState = RecordingState.Failed("录像收尾异常")
        try {
            session.tickerJob?.cancel()
            quietly { session.activeTapSubscription?.close() }
            session.standalonePullJob?.cancel()

            val sink = session.sink
            val counting = session.countingStream
            val committedMedia = session.committedMediaBytes.get()
            var finalizeError: Throwable? = session.sinkWriteError
            // The wall clock includes waiting for a keyframe and any gaps removed on handover.
            val durationMs = session.sharedFlvDurationMs ?: session.committedHlsDurationMs
                ?: (recorderMonotonicMs() - session.startedMonoMs)
            val durationSec = (durationMs / 1_000L).coerceAtLeast(1L)

            if (sink != null && committedMedia > 0L && finalizeError == null) {
                try {
                    // Flush buffered wrapper BEFORE sink.finalizeSink() so FileOutputStream.fd.sync()
                    // runs while the underlying FD is still open and fully flushed.
                    counting?.flush()
                    session.flvTracks?.let { tracks ->
                        tracks.finish(sink.outputStream)?.let { session.recordUnrecoverableGap(it) }
                        AppLog.i(LOG_TAG, "FLV recording: session=${session.sessionId} ${tracks.summary()}")
                    }
                    session.mp4Timeline?.let { timeline ->
                        timeline.finish(sink.outputStream)
                        AppLog.i(LOG_TAG, "fMP4 recording: adjusted=${timeline.normalizedFragments} skippedVideoRuns=${timeline.skippedLeadingRuns} openingHoldMs=${timeline.openingHoldMs}")
                    }
                    val totalBytes = session.bytesWritten.get()
                    sink.finalizeSink(sizeBytes = totalBytes, durationSec = durationSec)
                } catch (t: Throwable) {
                    finalizeError = t
                }
            }

            val totalBytes = session.bytesWritten.get()
            if (sink != null && committedMedia > 0L && finalizeError == null) {
                val warningMsg = buildPartialWarningMessage(session)
                val isPartial = warningMsg != null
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
                    createdAtMs = session.startedAtMs,
                    isPartial = isPartial,
                    warning = warningMsg
                )
                session.savedItem = item
                // Completion is an event. The UI StateFlow may legitimately conflate
                // Saved with a room reset or the very next recording.
                try {
                    onSaved(item)
                } catch (error: Exception) {
                    AppLog.e(LOG_TAG, "Recording saved but completion notification failed", error)
                }
                terminal = RecordingState.Saved(item = item, isPartial = isPartial, warning = warningMsg)
                val container = when {
                    session.flvTracks != null -> "flv"
                    session.mp4Timeline != null -> "mp4"
                    else -> "ts"
                }
                AppLog.i(
                    LOG_TAG,
                    "Recording saved: session=${session.sessionId} format=$container bytes=$totalBytes mediaBytes=$committedMedia durationSec=$durationSec partial=$isPartial"
                )
            } else {
                quietly { sink?.discardSink() }
                quietly { counting?.close() }
                session.savedItem = null
                val reason = when {
                    finalizeError != null -> formatSinkFailureReason(finalizeError)
                    !session.failureReason.isNullOrBlank() -> session.failureReason!!
                    !session.partialWarning.isNullOrBlank() -> session.partialWarning!!
                    !session.firstPendingRecoverableWarning().isNullOrBlank() -> session.firstPendingRecoverableWarning()!!
                    session.totalUnresolvedGapCount() > 0L -> "录制过程中分片丢失，未能写入有效视频数据"
                    else -> null
                }
                terminal = if (reason.isNullOrBlank()) RecordingState.Idle else RecordingState.Failed(reason)
                if (!reason.isNullOrBlank()) {
                    AppLog.w(
                        LOG_TAG,
                        "Recording failed: session=${session.sessionId} reason=${LogSanitizer.sanitize(reason)}"
                    )
                }
            }
        } finally {
            session.sink = null
            session.countingStream = null
            session.mp4Timeline = null
            session.currentFlvTapQueue = null
            session.currentHlsTapQueue = null
            session.activeTapSubscription = null
            session.initialFlvAttachment = null
            session.initialHlsAttachment = null
            // Publish after retiring the session so an immediate restart from a
            // Saved/Failed observer sees a free recorder and cannot be overwritten.
            synchronized(sessionLock) {
                if (activeSession === session) {
                    session.savedItem?.let { completedRecordings[session.sessionId] = it }
                    lastCompletedSessionId = session.sessionId.takeUnless { terminal == RecordingState.Idle }
                    activeSession = null
                    _state.value = terminal
                }
            }
            session.doneLatch.countDown()
        }
    }

    private fun buildPartialWarningMessage(session: ActiveRecordingSession): String? {
        val upstreamErr = session.failureReason?.takeIf { it.isNotBlank() }
        val gapWarning = session.partialWarning?.takeIf { it.isNotBlank() }
            ?: session.firstPendingRecoverableWarning()?.takeIf { it.isNotBlank() }
        val gaps = session.totalUnresolvedGapCount()
        return when {
            upstreamErr != null -> "录制因流中断提前结束，已保留此前片段：$upstreamErr"
            gapWarning != null -> if (gaps > 1L) "$gapWarning（共 $gaps 处不连续）" else gapWarning
            gaps > 0L -> "录制过程中有 $gaps 处分片未能写入，已保留其余内容"
            session.flvNetworkInterrupted -> "录制时网络短暂中断，录像可能不完整"
            else -> null
        }
    }

    private fun formatSinkFailureReason(error: Throwable): String {
        val detail = error.localizedMessage?.takeIf { it.isNotBlank() }
            ?: error.javaClass.simpleName
        return "保存录像失败：$detail"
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
                    // Finalization may correct FLV track flags or leading fMP4 video runs.
                    val seekable = if (mimeType == "video/x-flv" || mimeType == "video/mp4") {
                        runCatching { resolver.openOutputStream(insertedUri, "rw") }.getOrNull()
                    } else null
                    seekable ?: resolver.openOutputStream(insertedUri, "w")
                }.getOrNull()

                if (pfdStream != null) {
                    return object : RecordingOutputSink {
                        override val fileName: String = fileName
                        override val uriString: String = insertedUri.toString()
                        override val filePath: String =
                            "${Environment.DIRECTORY_MOVIES}/$RECORDING_SUBDIR/$fileName"
                        override val outputStream: OutputStream = pfdStream

                        override fun finalizeSink(sizeBytes: Long, durationSec: Long) {
                            publishMediaStoreOutput(pfdStream) {
                                val doneValues = ContentValues().apply {
                                    put(MediaStore.Video.Media.IS_PENDING, 0)
                                    put(MediaStore.Video.Media.SIZE, sizeBytes)
                                    put(MediaStore.Video.Media.DURATION, durationSec * 1_000L)
                                }
                                resolver.update(insertedUri, doneValues, null, null)
                            }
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
        val targetFile = reserveRecordingFile(targetDir, fileName)
        val fos = try {
            FileOutputStream(targetFile)
        } catch (e: Exception) {
            quietly { targetFile.delete() }
            throw e
        }

        return object : RecordingOutputSink {
            override val fileName: String = targetFile.name
            override val uriString: String = Uri.fromFile(targetFile).toString()
            override val filePath: String = targetFile.absolutePath
            override val outputStream: OutputStream = fos

            override fun finalizeSink(sizeBytes: Long, durationSec: Long) {
                var firstError: Throwable? = null
                try {
                    fos.flush()
                    fos.fd.sync()
                } catch (t: Throwable) {
                    firstError = t
                }
                try {
                    fos.close()
                } catch (t: Throwable) {
                    if (firstError == null) firstError = t
                }
                if (firstError != null) {
                    throw if (firstError is IOException) firstError else IOException("录像落盘同步失败", firstError)
                }
            }

            override fun discardSink() {
                quietly { fos.close() }
                quietly { targetFile.delete() }
            }
        }
    }

    private class PeriodicFlushCountingStream(
        private val delegate: OutputStream,
        private val bytesCounter: AtomicLong,
        private val onWriteError: (Throwable) -> Unit = {}
    ) : OutputStream() {
        private var bytesSinceLastFlush = 0L
        private var lastFlushMonoMs = recorderMonotonicMs()
        private val closed = AtomicBoolean(false)

        override fun write(b: Int) {
            try {
                delegate.write(b)
                bytesCounter.incrementAndGet()
                bytesSinceLastFlush += 1L
            } catch (t: Throwable) {
                onWriteError(t)
                throw t
            }
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len <= 0) return
            try {
                delegate.write(b, off, len)
                bytesCounter.addAndGet(len.toLong())
                bytesSinceLastFlush += len.toLong()
            } catch (t: Throwable) {
                onWriteError(t)
                throw t
            }
        }

        fun maybePeriodicFlush() {
            val now = recorderMonotonicMs()
            if (bytesSinceLastFlush >= FLUSH_BYTE_INTERVAL || now - lastFlushMonoMs >= FLUSH_TIME_INTERVAL_MS) {
                flush()
            }
        }

        override fun flush() {
            try {
                delegate.flush()
                bytesSinceLastFlush = 0L
                lastFlushMonoMs = recorderMonotonicMs()
            } catch (t: Throwable) {
                onWriteError(t)
                throw t
            }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            var firstError: Throwable? = null
            try {
                flush()
            } catch (t: Throwable) {
                firstError = t
            }
            try {
                delegate.close()
            } catch (t: Throwable) {
                if (firstError == null) firstError = t
            }
            if (firstError != null) {
                onWriteError(firstError)
                throw firstError
            }
        }
    }

    private class ActiveRecordingSession(
        val room: LiveRoom,
        val initialStream: PlayableStream,
        val streamRenewer: (suspend (PlayableStream) -> PlayableStream?)?,
        val baseStem: String,
        initialFileName: String,
        val startedAtMs: Long,
        val startedMonoMs: Long = recorderMonotonicMs(),
        val sessionId: String = UUID.randomUUID().toString(),
        initialFlvTapQueue: FlvTapEventQueue? = null,
        @Volatile var initialFlvAttachment: FlvTapAttachment? = null,
        initialHlsTapQueue: HlsTapEventQueue? = null,
        @Volatile var initialHlsAttachment: HlsTapAttachment? = null
    ) {
        @Volatile
        var currentFileName: String = initialFileName
        val bytesWritten = AtomicLong(0L)
        val committedMediaBytes = AtomicLong(0L)
        @Volatile var sharedFlvDurationMs: Long? = null
        var flvTracks: FlvRecordingTracks? = null
        var mp4Timeline: Fmp4RecordingTimeline? = null

        // Only the recording worker mutates these. Count a PART or its full segment
        // after successful commit, never a manifest entry, init map or discarded retry.
        private var hlsSeconds = 0.0
        private var hasUnknownHlsDuration = false
        val committedHlsDurationMs: Long?
            get() = if (hasUnknownHlsDuration || hlsSeconds <= 0.0 || !hlsSeconds.isFinite()) null
            else kotlin.math.round(hlsSeconds * 1_000.0).toLong()

        fun addCommittedHlsDuration(seconds: Double) {
            if (seconds.isFinite() && seconds > 0) hlsSeconds += seconds
            else hasUnknownHlsDuration = true
        }
        val unrecoverableGapCount = AtomicLong(0L)
        private val recoverableGapLock = Any()
        private val pendingRecoverableGaps = LinkedHashMap<String, String>()
        private val stopReasonRef = AtomicReference<RecordingStopReason?>(null)
        val stopRequested = AtomicBoolean(false)
        val finalized = AtomicBoolean(false)
        val doneLatch = CountDownLatch(1)
        val stopSignal = CompletableDeferred<Unit>()
        val usesSharedTap: Boolean = initialFlvTapQueue != null || initialHlsTapQueue != null

        val stopReason: RecordingStopReason
            get() = stopReasonRef.get() ?: RecordingStopReason.USER_STOP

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
        @Volatile
        var sinkWriteError: Throwable? = null
        @Volatile
        var partialWarning: String? = null
        @Volatile
        var flvNetworkInterrupted = false

        fun recordSinkWriteError(error: Throwable) {
            if (sinkWriteError == null) {
                sinkWriteError = error
            }
        }

        fun recordUnrecoverableGap(reason: String) {
            unrecoverableGapCount.incrementAndGet()
            if (partialWarning.isNullOrBlank() && reason.isNotBlank()) {
                partialWarning = reason
            }
        }

        fun recordRecoverableGap(recoveryKey: String, displayReason: String) {
            synchronized(recoverableGapLock) {
                pendingRecoverableGaps[recoveryKey] = displayReason.ifBlank { "共享 HLS 分片读取失败" }
                if (pendingRecoverableGaps.size > MAX_TRACKED_HLS_GAPS) {
                    val oldest = pendingRecoverableGaps.entries.iterator()
                    recordUnrecoverableGap(oldest.next().value)
                    oldest.remove()
                }
            }
        }

        fun clearRecoverableGapByInitKey(initKey: String) {
            if (initKey.isEmpty()) return
            synchronized(recoverableGapLock) {
                pendingRecoverableGaps.remove("init:$initKey")
            }
        }

        fun clearRecoverableGapBySegmentKey(
            dedupKey: String,
            ledgerScopeKey: String = "",
            partIndex: Int? = null,
            sequenceNumber: Long? = null
        ) {
            if (dedupKey.isEmpty()) return
            synchronized(recoverableGapLock) {
                if (pendingRecoverableGaps.isEmpty()) return
                val iter = pendingRecoverableGaps.entries.iterator()
                while (iter.hasNext()) {
                    val parsed = parseSegmentRecoveryKey(iter.next().key) ?: continue
                    if (parsed.dedupKey != dedupKey) continue
                    val scopeMatches = if (parsed.ledgerScopeKey != null) {
                        ledgerScopeKey.isNotEmpty() && parsed.ledgerScopeKey == ledgerScopeKey
                    } else {
                        true
                    }
                    if (!scopeMatches) continue
                    if (sequenceNumber != null && parsed.sequenceNumber != null && parsed.sequenceNumber != sequenceNumber) {
                        continue
                    }
                    if (partIndex != null && parsed.partIndex != null && parsed.partIndex != partIndex) {
                        continue
                    }
                    iter.remove()
                }
            }
        }

        fun clearCommittedManifestGap(ledgerScope: String, sequence: Long, part: Int, complete: Boolean) {
            synchronized(recoverableGapLock) {
                if (pendingRecoverableGaps.isEmpty()) return
                val placeholder = "manifest-gap-$sequence"
                if (complete) {
                    clearRecoverableGapBySegmentKey(placeholder, ledgerScope)
                } else {
                    val key = HlsStreamTapHub.buildSegmentRecoveryKey(placeholder, ledgerScope, 0L, sequence, part)
                    if (key != null) pendingRecoverableGaps.remove(key)
                }
            }
        }

        fun clearRecoverableGapsForSequence(ledgerScopeKey: String, sequenceNumber: Long) {
            if (ledgerScopeKey.isEmpty()) return
            synchronized(recoverableGapLock) {
                if (pendingRecoverableGaps.isEmpty()) return
                val iter = pendingRecoverableGaps.entries.iterator()
                while (iter.hasNext()) {
                    val parsed = parseSegmentRecoveryKey(iter.next().key) ?: continue
                    if (parsed.ledgerScopeKey == ledgerScopeKey &&
                        parsed.sequenceNumber == sequenceNumber
                    ) {
                        iter.remove()
                    }
                }
            }
        }

        fun totalUnresolvedGapCount(): Long {
            val recoverable = synchronized(recoverableGapLock) { pendingRecoverableGaps.size.toLong() }
            return unrecoverableGapCount.get() + recoverable
        }

        fun firstPendingRecoverableWarning(): String? =
            synchronized(recoverableGapLock) { pendingRecoverableGaps.values.firstOrNull() }

        fun registerCall(call: Call) {
            activeCalls.add(call)
            if (stopRequested.get()) {
                quietly { call.cancel() }
            }
        }

        fun unregisterCall(call: Call) {
            activeCalls.remove(call)
        }

        fun cancelRegisteredCalls() {
            val snapshot = synchronized(activeCalls) { activeCalls.toList() }
            for (c in snapshot) quietly { c.cancel() }
        }

        fun requestStop(reason: RecordingStopReason = RecordingStopReason.USER_STOP) {
            if (stopReasonRef.compareAndSet(null, reason)) {
                stopRequested.set(true)
                tickerJob?.cancel()
                quietly { activeTapSubscription?.close() }
                standalonePullJob?.cancel()
                cancelRegisteredCalls()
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
        private data class Position(val sequence: Long?, val part: Int?)
        private val keys = LinkedHashMap<String, Position>(capacity * 2)

        // A rolling origin can publish #100, #102 and #104 at the same slot0.ts.
        // URL-only matching is needed for an unknown sequence or after renumbering.
        fun contains(key: String, sequence: Long? = null, part: Int? = null): Boolean {
            val known = keys[key] ?: return false
            return sequence == null || known.sequence == null ||
                (sequence == known.sequence && part == known.part)
        }

        fun add(key: String, sequence: Long? = null, part: Int? = null) {
            if (key.isEmpty()) return
            keys.remove(key)
            keys[key] = Position(sequence, part)
            if (keys.size > capacity) keys.remove(keys.keys.first())
        }

        fun forgetPositions() {
            for (entry in keys.entries) entry.setValue(Position(null, null))
        }

        fun retainKnownPositions() {
            keys.entries.removeAll { it.value.sequence == null }
        }

        fun clear() = keys.clear()

        val size: Int
            get() = keys.size
    }

    companion object {
        private const val LOG_TAG = "Recorder"
        private const val MAX_TRACKED_HLS_GAPS = 256
        private const val MAX_HLS_PLAYLIST_BYTES = 2 * 1024 * 1024
        private const val SEGMENT_BUFFER_SLAB_BYTES = 64 * 1024
        internal const val MAX_STANDALONE_HLS_INIT_MAP_BYTES = 4 * 1024 * 1024
        internal const val MAX_STANDALONE_HLS_SEGMENT_BYTES = 16 * 1024 * 1024
        internal const val MAX_AMBIGUOUS_COLD_START_PROBE_ROUNDS = 6
        internal const val MAX_COLD_START_PREFETCHED_INITS = 1
        internal const val MAX_COLD_START_CONFLICT_KEYS = 16
        private const val MAX_PROBED_INCOMPATIBLE_INIT_KEYS = 64
        internal const val MAX_STAGED_PART_BYTES = 16L * 1024L * 1024L
        internal const val MAX_STAGED_UNCOMMITTED_SEQUENCES = 3L
        internal const val UNSUPPORTED_EXTERNAL_AUDIO_MESSAGE =
            "当前 HLS 直播流采用分离音轨，暂不支持完整录制，请切换线路或使用 FLV 线路"

        internal data class ParsedSegmentRecoveryKey(
            val dedupKey: String,
            val ledgerScopeKey: String?,
            val sequenceNumber: Long?,
            val partIndex: Int?
        )

        internal fun parseSegmentRecoveryKey(recoveryKey: String): ParsedSegmentRecoveryKey? {
            if (!recoveryKey.startsWith("seg:")) return null
            var rest = recoveryKey.substring(4)
            var partIndex: Int? = null
            val partMarkerIdx = rest.lastIndexOf("|part:")
            if (partMarkerIdx >= 0) {
                val parsedPart = rest.substring(partMarkerIdx + 6).toIntOrNull()
                if (parsedPart != null && parsedPart >= 0) {
                    partIndex = parsedPart
                    rest = rest.substring(0, partMarkerIdx)
                }
            }
            var ledgerScopeKey: String? = null
            var sequenceNumber: Long? = null
            val dedupKey: String
            val seqMarkerIdx = rest.lastIndexOf("|seq:")
            if (seqMarkerIdx >= 0) {
                val seqPayload = rest.substring(seqMarkerIdx + 5)
                val lastHashIdx = seqPayload.lastIndexOf('#')
                val parsedSeq = if (lastHashIdx > 0) {
                    seqPayload.substring(lastHashIdx + 1).toLongOrNull()
                } else {
                    null
                }
                if (parsedSeq != null) {
                    ledgerScopeKey = seqPayload.substring(0, lastHashIdx).takeIf { it.isNotEmpty() }
                    sequenceNumber = parsedSeq
                    dedupKey = rest.substring(0, seqMarkerIdx)
                } else {
                    dedupKey = rest.substring(0, seqMarkerIdx)
                }
            } else {
                val scopeMarkerIdx = rest.lastIndexOf("|scope:")
                if (scopeMarkerIdx >= 0) {
                    ledgerScopeKey = rest.substring(scopeMarkerIdx + 7).takeIf { it.isNotEmpty() }
                    dedupKey = rest.substring(0, scopeMarkerIdx)
                } else {
                    dedupKey = rest
                }
            }
            if (dedupKey.isEmpty()) return null
            return ParsedSegmentRecoveryKey(
                dedupKey = dedupKey,
                ledgerScopeKey = ledgerScopeKey,
                sequenceNumber = sequenceNumber,
                partIndex = partIndex
            )
        }

        @Throws(IOException::class)
        internal fun publishMediaStoreOutput(
            outputStream: OutputStream,
            updatePendingRow: () -> Int
        ) {
            var closeError: Throwable? = null
            try {
                outputStream.flush()
            } catch (t: Throwable) {
                closeError = t
            }
            try {
                outputStream.close()
            } catch (t: Throwable) {
                if (closeError == null) closeError = t
            }
            if (closeError != null) {
                throw if (closeError is IOException) {
                    closeError
                } else {
                    IOException("关闭录像文件失败: ${closeError.message}", closeError)
                }
            }
            val updatedRows = try {
                updatePendingRow()
            } catch (t: Throwable) {
                throw if (t is IOException) {
                    t
                } else {
                    IOException("发布录像到媒体库失败: ${t.message}", t)
                }
            }
            if (updatedRows <= 0) {
                throw IOException("发布录像到媒体库失败 (updatedRows=$updatedRows)")
            }
        }

        internal fun validateHttpContentRangeHeader(
            headerValue: String,
            expectedOffset: Long,
            expectedLength: Long
        ): Boolean = HlsPlaylistParser.validateByteContentRange(
            header = headerValue,
            expectedOffset = expectedOffset,
            expectedLength = expectedLength
        )

        private inline fun quietly(block: () -> Unit) {
            try {
                block()
            } catch (_: Throwable) {
            }
        }
        const val RECORDING_SUBDIR = "PureStream"
        private const val MAX_RECENT_SESSIONS = 8
        private const val FLUSH_BYTE_INTERVAL = 512 * 1024L
        private const val FLUSH_TIME_INTERVAL_MS = 1_000L
        private fun defaultNetworkProbe(context: Context): () -> Boolean = {
            try {
                val manager = context.getSystemService(ConnectivityManager::class.java)
                manager != null && manager.activeNetwork == null
            } catch (_: SecurityException) {
                false
            }
        }

        internal const val NETWORK_GRACE_SECONDS = 15
        private const val MAX_RECORDER_RENEW_FAILURES = 5
        internal const val RECENT_HLS_SEGMENT_DEDUP_CAPACITY = 16
        internal const val RECORDER_PROACTIVE_RENEW_LEAD_MS = 15_000L
        internal const val DOUYU_RECORDER_PROACTIVE_SWITCH_MS = 282_000L
        internal const val RECORDER_MIN_SEGMENT_BEFORE_PREFETCH_MS = 30_000L
        internal const val FLV_PAUSE_FALLBACK_IDLE_MS = 1_200L
        private const val FLV_TAP_SILENCE_TIMEOUT_MS = 12_000L
        private const val FLV_REATTACH_PROBE_MS = 100L
        internal const val HLS_PAUSE_FALLBACK_IDLE_MS = 2_500L
        internal const val HLS_FORMAT_RESOLVE_WAIT_MS = 2_000L
        internal const val TAP_DETACH_FALLBACK_GRACE_MS = 200L

        internal fun buildStandaloneSourceScopeKey(epoch: Long, mediaPlaylistUrl: String): String {
            val normalized = HlsPlaylistParser.normalizeSegmentDedupKey(mediaPlaylistUrl)
                .ifEmpty { HlsPlaylistParser.normalizePlaylistScopeUrl(mediaPlaylistUrl) }
            return if (normalized.isNotEmpty()) {
                "standalone:$epoch:$normalized"
            } else {
                "standalone:$epoch"
            }
        }

        internal fun sameHandoffPlaylist(previous: String, next: String): Boolean {
            fun resource(scope: String): String {
                if (!scope.startsWith("gen:") && !scope.startsWith("standalone:")) return ""
                return scope.substringAfter(':').substringAfter(':', "")
            }
            val before = resource(previous)
            val after = resource(next)
            return before.isNotEmpty() && after.isNotEmpty() &&
                HlsPlaylistParser.isSamePlaylistResource(before, after)
        }

        internal fun parseTapSourceScopeKey(scopeKey: String): Pair<Long, String>? {
            if (!scopeKey.startsWith("gen:")) return null
            val rest = scopeKey.substring(4)
            val colonIdx = rest.indexOf(':')
            return if (colonIdx < 0) {
                val gen = rest.toLongOrNull() ?: return null
                gen to ""
            } else {
                val gen = rest.substring(0, colonIdx).toLongOrNull() ?: return null
                gen to rest.substring(colonIdx + 1)
            }
        }

        internal fun resolveStandaloneSourceScopeKey(
            mediaPlaylistUrl: String,
            standaloneEpoch: Long,
            lastTapGeneration: Long?,
            lastTapNormalizedPlaylistUrl: String?
        ): String {
            if (lastTapGeneration != null &&
                !lastTapNormalizedPlaylistUrl.isNullOrEmpty() &&
                HlsPlaylistParser.isSamePlaylistResource(lastTapNormalizedPlaylistUrl, mediaPlaylistUrl)
            ) {
                return HlsStreamTapHub.buildTapSourceScopeKey(lastTapGeneration, lastTapNormalizedPlaylistUrl)
            }
            return buildStandaloneSourceScopeKey(standaloneEpoch, mediaPlaylistUrl)
        }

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
        ): String = HlsPlaylistParser.normalizeSegmentDedupKey(
            rawUrl = rawUrl,
            rangeOffset = rangeOffset,
            rangeLength = rangeLength
        )

        internal fun activeFlvRecordingRoute(stream: PlayableStream, requested: String): PlayableStream {
            val expiry = flvDeadline(stream, requested).takeUnless { it == Long.MAX_VALUE }
            if (requested == stream.url.trim()) {
                return if (expiry == stream.expiresAtEpochSec) stream else stream.copy(expiresAtEpochSec = expiry)
            }
            val selected = stream.candidateUrls.firstOrNull {
                it.format == StreamFormat.FLV && it.url.trim() == requested
            } ?: return stream
            return stream.copy(
                url = requested, currentLine = selected.line, format = StreamFormat.FLV, expiresAtEpochSec = expiry
            )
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

        // Huya's resolver can return FLV first even when the active recording has
        // fallen back to the HLS candidate on that very same CDN.
        internal fun hlsRecordingRoute(active: PlayableStream, fresh: PlayableStream): PlayableStream? {
            if (fresh.currentQuality.isAudioOnly) return null
            val primaryHls = fresh.url.isNotBlank() && isHlsStream(fresh)
            val candidates = fresh.candidateUrls.filter {
                it.url.isNotBlank() && StreamPlayerController.isHlsCandidate(it)
            }
            val selected = when {
                primaryHls && fresh.currentLine.id == active.currentLine.id -> null
                else -> candidates.firstOrNull { it.line.id == active.currentLine.id }
                    ?: if (primaryHls) null else candidates.firstOrNull()
            }
            if (selected == null && !primaryHls) return null
            val route = selected ?: candidates.firstOrNull {
                it.line.id == fresh.currentLine.id && it.url.trim() == fresh.url.trim()
            } ?: return fresh
            return fresh.copy(
                currentLine = route.line,
                url = route.url.trim(),
                format = StreamFormat.HLS,
                headers = fresh.headers + route.headers,
                hasExternalDemuxedAudio = route.hasExternalDemuxedAudio ||
                    (route.url.trim() == fresh.url.trim() && fresh.hasExternalDemuxedAudio)
            )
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

        // The human-readable timestamp has one-second precision. Reserve the name
        // atomically, including when an earlier session is still finalizing.
        internal fun reserveRecordingFile(directory: File, fileName: String): File {
            val target = File(directory, fileName)
            if (target.createNewFile()) return target
            return File.createTempFile(target.nameWithoutExtension + "_", "." + target.extension, directory)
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
