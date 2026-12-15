package io.github.kasuganobot.stream.recorder

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.model.RecordedVideoItem
import io.github.kasuganobot.stream.core.model.RecordingState
import io.github.kasuganobot.stream.core.model.StreamFormat
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.player.FlvTagSplicer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import java.io.BufferedOutputStream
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
    private val customSinkFactory: RecordingOutputSinkFactory?
) {
    constructor(
        context: Context,
        callFactory: Call.Factory = NetworkClientFactory.streamCallFactory
    ) : this(
        context = context.applicationContext,
        callFactory = callFactory,
        customSinkFactory = null
    )

    internal constructor(
        callFactory: Call.Factory,
        sinkFactory: RecordingOutputSinkFactory
    ) : this(
        context = null,
        callFactory = callFactory,
        customSinkFactory = sinkFactory
    )

    private val recorderScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<RecordingState>(RecordingState.Idle)
    val state: StateFlow<RecordingState> = _state.asStateFlow()

    @Volatile
    private var activeSession: ActiveRecordingSession? = null

    val isRecording: Boolean
        get() = activeSession != null

    fun startRecording(
        room: LiveRoom,
        stream: PlayableStream,
        streamRenewer: (suspend () -> PlayableStream?)? = null
    ) {
        if (activeSession != null) return

        val startedAtMs = System.currentTimeMillis()
        val isHls = isHlsStream(stream)
        val baseStem = buildFileStem(room, startedAtMs)
        val initialFileName = "$baseStem.${if (isHls) "ts" else "flv"}"

        val session = ActiveRecordingSession(
            room = room,
            initialStream = stream,
            streamRenewer = streamRenewer,
            baseStem = baseStem,
            initialFileName = initialFileName,
            startedAtMs = startedAtMs
        )
        activeSession = session
        _state.value = RecordingState.Recording(
            fileName = initialFileName,
            startedAtMs = startedAtMs,
            bytesWritten = 0L,
            durationSec = 0L
        )

        // 1-second reactive progress ticker updating bytesWritten & durationSec
        session.tickerJob = recorderScope.launch {
            while (isActive && !session.stopRequested.get()) {
                delay(1_000L)
                if (session.stopRequested.get()) break
                val elapsedSec = ((System.currentTimeMillis() - startedAtMs) / 1_000L).coerceAtLeast(0L)
                _state.value = RecordingState.Recording(
                    fileName = session.currentFileName,
                    startedAtMs = startedAtMs,
                    bytesWritten = session.bytesWritten.get(),
                    durationSec = elapsedSec
                )
            }
        }

        // Main network -> disk recording worker
        session.workerJob = recorderScope.launch {
            try {
                if (isHls) {
                    recordHlsLoop(session)
                } else {
                    recordFlvLoop(session)
                }
            } catch (t: Throwable) {
                if (!session.stopRequested.get()) {
                    session.failureReason = t.localizedMessage ?: "录制流中断"
                }
            } finally {
                finalizeSession(session)
            }
        }
    }

    /**
     * Stops the active recording immediately, flushes and syncs buffered bytes to `MediaStore` / disk,
     * transitions [state] to [RecordingState.Saved], and returns the completed [RecordedVideoItem].
     */
    fun stopRecording(): RecordedVideoItem? {
        val session = activeSession ?: return (_state.value as? RecordingState.Saved)?.item
        session.requestStop()
        session.doneLatch.await(4, TimeUnit.SECONDS)
        return session.savedItem
    }

    fun resetState() {
        if (activeSession == null) {
            _state.value = RecordingState.Idle
        }
    }

    fun release() {
        stopRecording()
        recorderScope.cancel()
    }

    private suspend fun recordFlvLoop(session: ActiveRecordingSession) {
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
        val scratch = ByteArray(32 * 1024)

        var currentStream = session.initialStream
        var opened = openFlvCandidate(session, currentStream, startIndex = 0)
        var prefetchJob: Deferred<OpenedFlvConnection?>? = null
        var renewFailures = 0

        try {
            while (!session.stopRequested.get()) {
                // Proactive pre-expiry prefetch: apply 282s segment switch ONLY to anonymous Douyu;
                // for Huya, Bilibili, and logged-in Douyu, only prefetch near actual expiresAtEpochSec.
                if (session.streamRenewer != null && prefetchJob == null) {
                    val triggerAtMs = computeRecorderProactiveTriggerAtMs(
                        stream = currentStream,
                        startedAtMs = opened.startedAtMs
                    )
                    if (triggerAtMs != null && System.currentTimeMillis() >= triggerAtMs) {
                        prefetchJob = recorderScope.async {
                            runCatching {
                                val renewed = session.streamRenewer.invoke() ?: return@async null
                                if (session.stopRequested.get()) return@async null
                                val prefetchedConn = openFlvCandidate(session, renewed, startIndex = 0)
                                if (session.stopRequested.get()) {
                                    prefetchedConn.closeQuietly(session)
                                    return@async null
                                }
                                prefetchedConn
                            }.getOrNull()
                        }
                    }
                }

                // Switch to prefetched continuation stream as soon as ready!
                if (prefetchJob != null && prefetchJob.isCompleted) {
                    val nextConn = runCatching { prefetchJob.getCompleted() }.getOrNull()
                    prefetchJob = null
                    if (session.stopRequested.get()) {
                        nextConn?.closeQuietly(session)
                        break
                    }
                    if (nextConn != null) {
                        opened.closeQuietly(session)
                        opened = nextConn
                        currentStream = nextConn.stream
                        renewFailures = 0
                        splicer.beginContinuationSegment()
                        continue
                    } else {
                        renewFailures += 1
                    }
                }

                val n = try {
                    opened.inputStream.read(scratch)
                } catch (_: IOException) {
                    if (session.stopRequested.get()) break
                    -1
                }

                if (n > 0) {
                    renewFailures = 0
                    splicer.processChunk(scratch, 0, n, countingWriter)
                    countingWriter.maybePeriodicFlush()
                    continue
                }

                if (session.stopRequested.get()) break

                // Upstream EOF or disconnect: recover via pending prefetch, remaining candidates, or renewer
                opened.closeQuietly(session)

                val pending = prefetchJob
                prefetchJob = null
                val fromPrefetch = if (pending != null) {
                    runCatching { pending.await() }.getOrNull()
                } else {
                    null
                }
                if (session.stopRequested.get()) {
                    fromPrefetch?.closeQuietly(session)
                    break
                }
                if (fromPrefetch != null) {
                    opened = fromPrefetch
                    currentStream = fromPrefetch.stream
                    renewFailures = 0
                    splicer.beginContinuationSegment()
                    continue
                }

                val elapsedMs = (System.currentTimeMillis() - opened.startedAtMs).coerceAtLeast(0L)
                if (!session.stopRequested.get() && elapsedMs < 45_000L && opened.candidateIndex + 1 < opened.candidates.size) {
                    val failover = runCatching {
                        openFlvCandidate(session, currentStream, startIndex = opened.candidateIndex + 1)
                    }.getOrNull()
                    if (session.stopRequested.get()) {
                        failover?.closeQuietly(session)
                        break
                    }
                    if (failover != null) {
                        opened = failover
                        splicer.beginContinuationSegment()
                        continue
                    }
                }

                val renewer = session.streamRenewer ?: break
                var recovered = false
                while (!session.stopRequested.get() && renewFailures < MAX_RECORDER_RENEW_FAILURES) {
                    if (renewFailures > 0) delay(500L)
                    val fresh = runCatching { renewer.invoke() }.getOrNull()
                    val reconnected = if (fresh != null && !session.stopRequested.get()) {
                        runCatching { openFlvCandidate(session, fresh, startIndex = 0) }.getOrNull()
                    } else {
                        null
                    }
                    if (session.stopRequested.get()) {
                        reconnected?.closeQuietly(session)
                        break
                    }
                    if (reconnected != null) {
                        opened = reconnected
                        currentStream = fresh!!
                        renewFailures = 0
                        splicer.beginContinuationSegment()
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
            opened.closeQuietly(session)
            quietly { splicer.flushPendingHeader(countingWriter) }
            quietly { countingWriter.flush() }
        }
    }

    private suspend fun recordHlsLoop(session: ActiveRecordingSession) {
        var currentStream = session.initialStream
        var activeHeaders = mergeStreamHeaders(currentStream, emptyMap())
        var mediaPlaylistUrl = currentStream.url

        // Resolve initial playlist so we know whether it uses #EXT-X-MAP (fMP4 .mp4) or MPEG-TS (.ts)
        var initialMedia = fetchResolvedMediaPlaylist(session, mediaPlaylistUrl, activeHeaders)
        mediaPlaylistUrl = initialMedia.baseUrl

        val isFmp4 = initialMedia.hasInitMap
        val ext = if (isFmp4) "mp4" else "ts"
        val mimeType = if (isFmp4) "video/mp4" else "video/mp2t"
        val fileName = "${session.baseStem}.$ext"
        session.currentFileName = fileName

        val sink = createOutputSink(fileName = fileName, mimeType = mimeType)
        session.sink = sink

        val countingWriter = PeriodicFlushCountingStream(
            delegate = BufferedOutputStream(sink.outputStream, 64 * 1024),
            bytesCounter = session.bytesWritten
        )
        session.countingStream = countingWriter

        val recentSegmentKeys = RecentSegmentKeyRing(capacity = RECENT_HLS_SEGMENT_DEDUP_CAPACITY)
        var writtenInitMapKey: String? = null
        var lastSequence = Long.MIN_VALUE
        var isFirstPoll = true
        var consecutiveErrors = 0
        var lastProactiveHlsRenewAtMs = System.currentTimeMillis()

        try {
            while (!session.stopRequested.get()) {
                // Proactive token renewal before expiresAtEpochSec (with sanity bounds & 30s min interval)
                val expiresAt = currentStream.expiresAtEpochSec
                val nowMs = System.currentTimeMillis()
                val baseSec = lastProactiveHlsRenewAtMs / 1000L
                if (expiresAt != null &&
                    session.streamRenewer != null &&
                    expiresAt in (baseSec + 25L)..(baseSec + 30L * 86_400L) &&
                    nowMs - lastProactiveHlsRenewAtMs >= RECORDER_MIN_SEGMENT_BEFORE_PREFETCH_MS &&
                    nowMs >= expiresAt * 1000L - 12_000L
                ) {
                    lastProactiveHlsRenewAtMs = nowMs
                    val renewed = runCatching { session.streamRenewer.invoke() }.getOrNull()
                    if (renewed != null) {
                        currentStream = renewed
                        activeHeaders = mergeStreamHeaders(renewed, emptyMap())
                        mediaPlaylistUrl = renewed.url
                        lastSequence = Long.MIN_VALUE
                    }
                }

                val mediaPlaylist = if (isFirstPoll) {
                    initialMedia
                } else {
                    try {
                        fetchResolvedMediaPlaylist(session, mediaPlaylistUrl, activeHeaders).also {
                            mediaPlaylistUrl = it.baseUrl
                            consecutiveErrors = 0
                        }
                    } catch (e: IOException) {
                        if (session.stopRequested.get()) break
                        consecutiveErrors += 1
                        val renewer = session.streamRenewer
                        if (renewer != null && consecutiveErrors <= MAX_RECORDER_RENEW_FAILURES) {
                            val renewed = runCatching { renewer.invoke() }.getOrNull()
                            if (renewed != null) {
                                currentStream = renewed
                                activeHeaders = mergeStreamHeaders(renewed, emptyMap())
                                mediaPlaylistUrl = renewed.url
                                lastSequence = Long.MIN_VALUE
                                delay(500L)
                                continue
                            }
                        }
                        if (consecutiveErrors >= MAX_RECORDER_RENEW_FAILURES) throw e
                        delay(1_000L)
                        continue
                    }
                }

                if (mediaPlaylist.segments.isNotEmpty() &&
                    mediaPlaylist.segments.last().sequenceNumber < lastSequence
                ) {
                    lastSequence = Long.MIN_VALUE
                }

                val candidates = if (isFirstPoll && !mediaPlaylist.isEndList && mediaPlaylist.segments.size > 3) {
                    for (skipped in mediaPlaylist.segments.dropLast(3)) {
                        recentSegmentKeys.add(normalizeHlsSegmentDedupKey(skipped))
                    }
                    // Start near the live edge on long sliding windows
                    mediaPlaylist.segments.takeLast(3)
                } else {
                    mediaPlaylist.segments
                }
                isFirstPoll = false

                for (seg in candidates) {
                    if (session.stopRequested.get()) break
                    if (seg.sequenceNumber <= lastSequence) continue
                    val dedupKey = normalizeHlsSegmentDedupKey(seg)
                    if (recentSegmentKeys.contains(dedupKey)) {
                        lastSequence = seg.sequenceNumber
                        continue
                    }

                    // Write #EXT-X-MAP initialization segment first (and on discontinuity changes)
                    val initMap = seg.initMap
                    if (initMap != null && initMap.cacheKey != writtenInitMapKey) {
                        downloadUrlToStream(
                            session = session,
                            url = initMap.url,
                            headers = activeHeaders,
                            byteRange = initMap.byteRange,
                            out = countingWriter
                        )
                        writtenInitMapKey = initMap.cacheKey
                    }

                    downloadUrlToStream(
                        session = session,
                        url = seg.url,
                        headers = activeHeaders,
                        byteRange = seg.byteRange,
                        out = countingWriter
                    )
                    if (!session.stopRequested.get()) {
                        recentSegmentKeys.add(dedupKey)
                        lastSequence = seg.sequenceNumber
                    }
                    countingWriter.flush()
                }

                if (mediaPlaylist.isEndList || session.stopRequested.get()) {
                    break
                }

                val pollDelayMs = (mediaPlaylist.targetDurationSec * 500.0)
                    .toLong()
                    .coerceIn(750L, 2_500L)
                delay(pollDelayMs)
            }
        } finally {
            quietly { countingWriter.flush() }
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
                return resp.body.string()
            }
        } finally {
            session.unregisterCall(call)
        }
    }

    @Throws(IOException::class)
    private fun downloadUrlToStream(
        session: ActiveRecordingSession,
        url: String,
        headers: Map<String, String>,
        byteRange: HlsPlaylistParser.HlsByteRange?,
        out: PeriodicFlushCountingStream
    ) {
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
                val input = resp.body.byteStream()
                val buf = ByteArray(32 * 1024)
                while (!session.stopRequested.get()) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    out.maybePeriodicFlush()
                }
            }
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
        val startedAtMs: Long = System.currentTimeMillis()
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
            quietly { session.countingStream?.flush() }
            quietly { session.countingStream?.close() }

            val totalBytes = session.bytesWritten.get()
            val durationSec = ((System.currentTimeMillis() - session.startedAtMs) / 1_000L).coerceAtLeast(1L)
            val sink = session.sink

            if (sink != null && totalBytes > 0L) {
                quietly { sink.finalizeSink(sizeBytes = totalBytes, durationSec = durationSec) }
                val item = RecordedVideoItem(
                    id = UUID.randomUUID().toString(),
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
                _state.value = RecordingState.Saved(item)
            } else {
                quietly { sink?.discardSink() }
                val reason = session.failureReason
                _state.value = if (!reason.isNullOrBlank()) {
                    RecordingState.Failed(reason)
                } else {
                    RecordingState.Idle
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
        private var lastFlushMs = System.currentTimeMillis()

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
            val now = System.currentTimeMillis()
            if (bytesSinceLastFlush >= FLUSH_BYTE_INTERVAL || now - lastFlushMs >= FLUSH_TIME_INTERVAL_MS) {
                flush()
            }
        }

        override fun flush() {
            delegate.flush()
            bytesSinceLastFlush = 0L
            lastFlushMs = System.currentTimeMillis()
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
        val startedAtMs: Long
    ) {
        @Volatile
        var currentFileName: String = initialFileName
        val bytesWritten = AtomicLong(0L)
        val stopRequested = AtomicBoolean(false)
        val finalized = AtomicBoolean(false)
        val doneLatch = CountDownLatch(1)

        private val activeCalls = Collections.synchronizedSet(HashSet<Call>())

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
                val snapshot = synchronized(activeCalls) { activeCalls.toList() }
                for (c in snapshot) {
                    quietly { c.cancel() }
                }
                workerJob?.cancel()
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

        internal fun normalizeHlsSegmentDedupKey(segment: HlsPlaylistParser.HlsMediaSegment): String {
            val rawUrl = segment.url.trim()
            val parsed = rawUrl.toHttpUrlOrNull()
            val basePath = if (parsed != null) {
                val segQueryPart = SEGMENT_ID_QUERY_KEYS.mapNotNull { key ->
                    parsed.queryParameter(key)?.takeIf { it.isNotEmpty() }?.let { "$key=$it" }
                }.joinToString("&")
                if (segQueryPart.isNotEmpty()) "${parsed.encodedPath}?$segQueryPart" else parsed.encodedPath
            } else {
                val withoutQuery = rawUrl.substringBefore('?').substringBefore('#')
                val schemeEnd = withoutQuery.indexOf("://")
                val pathStart = if (schemeEnd >= 0) withoutQuery.indexOf('/', schemeEnd + 3) else -1
                if (pathStart >= 0) withoutQuery.substring(pathStart) else withoutQuery
            }
            val range = segment.byteRange
            return if (range != null) {
                "$basePath#${range.offset}:${range.length}"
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
