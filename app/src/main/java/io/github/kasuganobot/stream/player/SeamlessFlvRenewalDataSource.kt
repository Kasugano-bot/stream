package io.github.kasuganobot.stream.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import io.github.kasuganobot.stream.core.log.AppLog
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.model.StreamFormat
import io.github.kasuganobot.stream.core.model.StreamLine
import io.github.kasuganobot.stream.core.network.FlvRequestTrace
import io.github.kasuganobot.stream.core.network.IllegalTlsHostnameException
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.network.transportFailureKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.nio.channels.ClosedByInterruptException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * In-process Media3 [DataSource] that performs:
 * 1. Per-stream & per-CDN dynamic header injection (`Referer`, `Origin`, `User-Agent`, `Cookie`).
 * 2. Automatic multi-CDN candidate failover (`PlayableStream.candidateUrls`) on HTTP 403/404/5xx or I/O stall.
 * 3. Proactive pre-expiry stream renewal (anonymous Douyu 285s CDN cutoff + token `expiresAtEpochSec` lead)
 *    with timestamp-rebasing keyframe splicing via [FlvTagSplicer], presenting one uninterrupted FLV stream to Media3.
 */
fun interface FlvSplicerReadyCallback {
    fun onReady(sourceGeneration: Long, splicer: FlvTagSplicer)
}

fun interface FlvHeaderTapCallback {
    fun onHeader(sourceGeneration: Long, headerBytes: ByteArray)
}

/**
 * Synchronous FLV tag tap receiving a borrowed slice `[offset, offset + length)` inside [buffer].
 * Callers that enqueue or store the tag asynchronously MUST copy the slice before [onTag] returns.
 */
fun interface FlvTagTapCallback {
    fun onTag(
        sourceGeneration: Long,
        buffer: ByteArray,
        offset: Int,
        length: Int,
        type: Int,
        timestampMs: Long,
        ptsMs: Long,
        isKeyframe: Boolean,
        isSequenceHeader: Boolean,
        segmentIndex: Int
    )
}

@OptIn(UnstableApi::class)
@kotlin.OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SeamlessFlvRenewalDataSource internal constructor(
    private val callFactory: Call.Factory,
    private val initialStream: PlayableStream,
    private val onRenewStream: (suspend () -> PlayableStream?)? = null,
    private val enableAvSync: Boolean = false,
    private val inPlaceRecoveryActive: AtomicBoolean? = null,
    private val clockMs: () -> Long = DEFAULT_WALL_CLOCK_MS,
    private val isCancelled: (() -> Boolean)? = null,
    private val shouldSuppressRecovery: (() -> Boolean)? = null,
    private val onInPlaceRecoveryStarted: (() -> Unit)? = null,
    private val onNetworkBytesRead: ((Int) -> Unit)? = null,
    private val flvTelemetryCounters: FlvTelemetryCounters? = null,
    private val sourceGeneration: Long = 0L,
    private val onSplicerReady: FlvSplicerReadyCallback? = null,
    private val onFlvHeaderEmitted: FlvHeaderTapCallback? = null,
    private val onFlvTagEmitted: FlvTagTapCallback? = null,
    private val sourceJob: Job? = null,
    private val onUpstreamActivated: ((requested: String, resolved: String, line: StreamLine, stream: PlayableStream) -> Unit)? = null,
    private val routes: FlvSourceRoutes = FlvSourceRoutes(FlvRouteHealth(DEFAULT_MONOTONIC_CLOCK_MS))
) : BaseDataSource(/* isNetwork = */ true) {

    class Factory internal constructor(
        private val callFactory: Call.Factory = NetworkClientFactory.streamCallFactory,
        private val initialStream: PlayableStream,
        private val onRenewStream: (suspend () -> PlayableStream?)? = null,
        private val enableAvSync: Boolean = false,
        private val inPlaceRecoveryActive: AtomicBoolean? = null,
        private val clockMs: () -> Long = DEFAULT_WALL_CLOCK_MS,
        private val isCancelled: (() -> Boolean)? = null,
        private val shouldSuppressRecovery: (() -> Boolean)? = null,
        private val onInPlaceRecoveryStarted: (() -> Unit)? = null,
        private val onNetworkBytesRead: ((Int) -> Unit)? = null,
        private val flvTelemetryCounters: FlvTelemetryCounters? = null,
        private val sourceGeneration: Long = 0L,
        private val onSplicerReady: FlvSplicerReadyCallback? = null,
        private val onFlvHeaderEmitted: FlvHeaderTapCallback? = null,
        private val onFlvTagEmitted: FlvTagTapCallback? = null,
        private val onUpstreamActivated: ((requested: String, resolved: String, line: StreamLine, stream: PlayableStream) -> Unit)? = null,
        private val routes: FlvSourceRoutes = FlvSourceRoutes(FlvRouteHealth(DEFAULT_MONOTONIC_CLOCK_MS))
    ) : DataSource.Factory {
        // ExoPlayer may only call DataSource.close() after its blocked loader returns.
        // Interrupt just this media source's open, read and prefetch from the owner.
        private val sourceJob = SupervisorJob()

        internal fun cancel() = sourceJob.cancel()

        override fun createDataSource(): DataSource =
            SeamlessFlvRenewalDataSource(
                callFactory = callFactory,
                initialStream = initialStream,
                onRenewStream = onRenewStream,
                enableAvSync = enableAvSync,
                inPlaceRecoveryActive = inPlaceRecoveryActive,
                clockMs = clockMs,
                isCancelled = isCancelled,
                shouldSuppressRecovery = shouldSuppressRecovery,
                onInPlaceRecoveryStarted = onInPlaceRecoveryStarted,
                onNetworkBytesRead = onNetworkBytesRead,
                flvTelemetryCounters = flvTelemetryCounters,
                sourceGeneration = sourceGeneration,
                onSplicerReady = onSplicerReady,
                onFlvHeaderEmitted = onFlvHeaderEmitted,
                onFlvTagEmitted = onFlvTagEmitted,
                sourceJob = sourceJob,
                onUpstreamActivated = onUpstreamActivated,
                routes = routes
            )
    }

    internal class ZeroCopySplicedBuffer(
        private val initialCapacity: Int = READ_CHUNK_SIZE * 2
    ) : OutputStream() {
        var buf: ByteArray = ByteArray(initialCapacity)
            private set

        var count: Int = 0
            private set
        private var destination: ByteArray? = null
        private var position = 0
        private var limit = 0

        /** The caller owns the destination. Retain only overflow, never the Media3 buffer. */
        inline fun writeThrough(target: ByteArray, offset: Int, length: Int, emit: () -> Unit): Int {
            check(count == 0 && destination == null)
            destination = target
            position = offset
            limit = offset + length
            try {
                emit()
                return position - offset
            } catch (failure: Throwable) {
                reset()
                throw failure
            } finally {
                destination = null
                position = 0
                limit = 0
            }
        }

        fun reset() {
            count = 0
            if (buf.size > initialCapacity) buf = ByteArray(initialCapacity)
        }

        /** Only a completely delivered tail from the same open stream can reuse GOP storage. */
        fun onDrained() {
            count = 0
            if (buf.size > FlvConstants.REUSABLE_BUFFER_BYTES) reset()
        }

        fun releaseStorage() {
            buf = ByteArray(0)
            count = 0
        }

        override fun write(b: Int) {
            if (position < limit) {
                destination!![position++] = b.toByte()
                return
            }
            ensureCapacity(1)
            buf[count] = b.toByte()
            count += 1
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len <= 0) return
            val direct = minOf(len, limit - position)
            if (direct > 0) {
                System.arraycopy(b, off, destination!!, position, direct)
                position += direct
                if (direct == len) return
            }
            val extra = len - direct
            ensureCapacity(extra)
            System.arraycopy(b, off + direct, buf, count, extra)
            count += extra
        }

        private fun ensureCapacity(extra: Int) {
            if (buf.size - count >= extra) return
            var newCap = buf.size.coerceAtLeast(initialCapacity.coerceAtLeast(64))
            while (newCap - count < extra) {
                newCap = newCap shl 1
            }
            val next = ByteArray(newCap)
            if (count > 0) {
                System.arraycopy(buf, 0, next, 0, count)
            }
            buf = next
        }
    }

    internal data class EndpointCandidate(
        val url: String,
        val headers: Map<String, String>,
        val deadline: Long
    ) {
        val host = hostOnly(url)
    }

    private class OpenedUpstream(
        val stream: PlayableStream,
        val candidateIndex: Int,
        val candidates: List<EndpointCandidate>,
        val network: Any,
        val callJob: CompletableJob,
        val response: Response,
        val bodyStream: InputStream,
        val uri: Uri?,
        val startedAtMs: Long,
        val openedWallMs: Long
    ) {
        val anonymousDouyu = isAnonymousDouyuStream(stream)
        val renewAtWallMs = candidates[candidateIndex].deadline
            .takeIf { it in (openedWallMs / 1000L + 25L)..(openedWallMs / 1000L + 30L * 86_400L) }
            ?.let { it * 1000L - PROACTIVE_RENEW_LEAD_MS }

        fun closeQuietly() {
            callJob.cancel()
            try {
                bodyStream.close()
            } catch (_: Throwable) {
            }
            try {
                response.close()
            } catch (_: Throwable) {
            }
        }
    }

    private val elapsedClockMs: () -> Long =
        if (clockMs === DEFAULT_WALL_CLOCK_MS) DEFAULT_MONOTONIC_CLOCK_MS else clockMs

    private var splicer = createSplicer()

    private fun createSplicer(): FlvTagSplicer = FlvTagSplicer(
        enableAvSync = enableAvSync,
        compactPlaybackGaps = true,
        telemetryCounters = flvTelemetryCounters,
        onHeaderEmitted = onFlvHeaderEmitted?.let { cb ->
            { headerBytes ->
                if (!isCancelledOrInterrupted()) {
                    cb.onHeader(sourceGeneration, headerBytes)
                }
            }
        },
        onTagSliceEmitted = onFlvTagEmitted?.let { cb ->
            FlvTagSliceCallback { buffer, offset, length, type, timestampMs, ptsMs, isKeyframe, isSequenceHeader ->
                if (!isCancelledOrInterrupted()) {
                    cb.onTag(
                        sourceGeneration = sourceGeneration,
                        buffer = buffer,
                        offset = offset,
                        length = length,
                        type = type,
                        timestampMs = timestampMs,
                        ptsMs = ptsMs,
                        isKeyframe = isKeyframe,
                        isSequenceHeader = isSequenceHeader,
                        segmentIndex = splicer.segmentIndex
                    )
                }
            }
        }
    )
    private val readScratch = ByteArray(READ_CHUNK_SIZE)
    internal val splicedBuffer = ZeroCopySplicedBuffer(READ_CHUNK_SIZE * 2)
    private var splicedReadPos: Int = 0

    private val videoCodec = initialStream.currentLine.videoCodec
    private var baseDataSpecHeaders: Map<String, String> = emptyMap()
    private var upstream: OpenedUpstream? = null
    private var opened: Boolean = false
    @Volatile
    private var closed: Boolean = false

    @Volatile
    private var scope: CoroutineScope? = null
    private var prefetchJob: Deferred<OpenedUpstream?>? = null
    private val prefetchBackoff = FlvPrefetchBackoff()
    private var renewalAttempts = 0
    private var lastRecoveryMediaCount = 0L

    private fun isCancelledOrInterrupted(): Boolean =
        closed || sourceJob?.isCancelled == true || Thread.currentThread().isInterrupted || isCancelled?.invoke() == true

    private fun openJob() = scope?.coroutineContext?.get(Job) ?: throw InterruptedIOException("Closed")

    private fun hasInterruptedCause(error: Throwable): Boolean {
        val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        val queue = ArrayDeque<Throwable>()
        queue.add(error)
        while (queue.isNotEmpty() && visited.size < 32) {
            val curr = queue.removeFirst()
            if (!visited.add(curr)) continue
            if (curr is InterruptedException ||
                curr is ClosedByInterruptException ||
                (curr is InterruptedIOException && curr !is SocketTimeoutException)
            ) {
                return true
            }
            curr.cause?.let { queue.add(it) }
            for (sup in curr.suppressed) {
                queue.add(sup)
            }
        }
        return false
    }

    override fun open(dataSpec: DataSpec): Long {
        if (sourceJob?.isCancelled == true || Thread.currentThread().isInterrupted || isCancelled?.invoke() == true) {
            throw InterruptedIOException("Loader thread interrupted before open")
        }
        // A track reselection can close and reopen the same DataSource at byte zero.
        // Its extractor expects a fresh FLV header. Only in-place upstream renewals
        // within one open() may share the timeline and discard duplicate headers.
        if (closed) splicer = createSplicer()
        closed = false
        inPlaceRecoveryActive?.set(false)
        renewalAttempts = 0
        lastRecoveryMediaCount = 0L
        prefetchBackoff.reset()
        splicedReadPos = 0
        splicedBuffer.reset()
        baseDataSpecHeaders = dataSpec.httpRequestHeaders
        if (!isCancelledOrInterrupted()) {
            onSplicerReady?.onReady(sourceGeneration, splicer)
        }

        transferInitializing(dataSpec)
        val dsScope = CoroutineScope(SupervisorJob(sourceJob) + Dispatchers.IO)
        scope = dsScope

        try {
            // Media3 may reuse this DataSource or create another one from the same factory.
            // Rebuild the headers from the current DataSpec, never from a redirect response.
            val latest = routes.active?.stream ?: initialStream
            val openedUpstream = openStreamWithCandidateFailover(latest, reopen = true)
            upstream = openedUpstream
            notifyActivation(openedUpstream)
            opened = true
            transferStarted(dataSpec)
            return C.LENGTH_UNSET.toLong()
        } catch (t: Throwable) {
            dsScope.cancel()
            scope = null
            inPlaceRecoveryActive?.set(false)
            throw t
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (isCancelledOrInterrupted()) {
            inPlaceRecoveryActive?.set(false)
            return C.RESULT_END_OF_INPUT
        }

        // Serve any remaining bytes already emitted by FlvTagSplicer
        val ready = drainSpliced(buffer, offset, length)
        if (ready > 0) {
            if (!splicer.waitingKeyframe) {
                inPlaceRecoveryActive?.set(false)
            }
            bytesTransferred(ready)
            return ready
        }

        while (!isCancelledOrInterrupted()) {
            val active = upstream ?: run {
                inPlaceRecoveryActive?.set(false)
                return C.RESULT_END_OF_INPUT
            }

            // Trigger proactive background renewal (285s for anonymous Douyu; 15s pre-expiry for expiring tokens)
            maybeStartProactivePrefetch(active)

            // Once prefetched continuation stream is connected and ready, switch cleanly before CDN hard-EOF!
            val completedPrefetch = takeCompletedPrefetchIfReady()
            if (completedPrefetch != null) {
                switchToContinuation(active, completedPrefetch)
                AppLog.i(
                    "FlvRenewal",
                    "Proactive FLV renewal spliced on ${completedPrefetch.stream.platform.id}/${completedPrefetch.stream.roomId} " +
                        "(host=${hostOnly(completedPrefetch.candidates[completedPrefetch.candidateIndex].url)}, seg=${splicer.segmentIndex})"
                )
                continue
            }

            val bytesRead = try {
                active.bodyStream.read(readScratch, 0, readScratch.size)
            } catch (interrupted: InterruptedIOException) {
                if (isCancelledOrInterrupted() ||
                    interrupted !is SocketTimeoutException ||
                    hasInterruptedCause(interrupted)
                ) {
                    if (interrupted !is SocketTimeoutException || hasInterruptedCause(interrupted)) {
                        Thread.currentThread().interrupt()
                    }
                    inPlaceRecoveryActive?.set(false)
                    return C.RESULT_END_OF_INPUT
                }
                -1
            } catch (e: IOException) {
                if (isCancelledOrInterrupted() || hasInterruptedCause(e)) {
                    if (hasInterruptedCause(e)) {
                        Thread.currentThread().interrupt()
                    }
                    inPlaceRecoveryActive?.set(false)
                    return C.RESULT_END_OF_INPUT
                }
                -1
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                inPlaceRecoveryActive?.set(false)
                return C.RESULT_END_OF_INPUT
            }

            if (isCancelledOrInterrupted()) {
                inPlaceRecoveryActive?.set(false)
                return C.RESULT_END_OF_INPUT
            }

            if (bytesRead > 0) {
                onNetworkBytesRead?.invoke(bytesRead)
                if (splicer.trimBuffersIfRequested()) splicedBuffer.reset()
                val delivered = splicedBuffer.writeThrough(buffer, offset, length) {
                    splicer.processChunk(readScratch, 0, bytesRead, splicedBuffer)
                }
                inPlaceRecoveryActive?.set(splicer.waitingKeyframe)
                if (delivered > 0) {
                    bytesTransferred(delivered)
                    return delivered
                }
                // Continuation segment may still be skipping header / waiting for next keyframe: keep reading
                continue
            }

            // Upstream reached EOF or mid-stream network error: attempt seamless failover or renewal!
            if (!recoverOrRenewUpstream(active)) {
                active.closeQuietly()
                if (upstream === active) {
                    upstream = null
                }
                if (!isCancelledOrInterrupted()) {
                    splicedReadPos = 0
                    splicedBuffer.reset()
                    splicer.flushPendingHeader(splicedBuffer)
                    if (splicedBuffer.count > 0) {
                        val drained = drainSpliced(buffer, offset, length)
                        if (drained > 0) {
                            inPlaceRecoveryActive?.set(false)
                            bytesTransferred(drained)
                            return drained
                        }
                    }
                }
                inPlaceRecoveryActive?.set(false)
                return C.RESULT_END_OF_INPUT
            }
        }

        inPlaceRecoveryActive?.set(false)
        return C.RESULT_END_OF_INPUT
    }

    override fun getUri(): Uri? = upstream?.uri

    override fun close() {
        closed = true
        inPlaceRecoveryActive?.set(false)
        val job = prefetchJob
        prefetchJob = null
        scope?.cancel()
        scope = null

        if (job != null && job.isCompleted) {
            try {
                job.getCompleted()?.closeQuietly()
            } catch (_: Throwable) {
            }
        }

        val active = upstream
        upstream = null
        active?.closeQuietly()

        splicedReadPos = 0
        splicedBuffer.releaseStorage()
        splicer.releaseTransientBuffers()

        if (opened) {
            opened = false
            transferEnded()
        }
    }

    private fun drainSpliced(target: ByteArray, offset: Int, maxLen: Int): Int {
        val avail = splicedBuffer.count - splicedReadPos
        if (avail <= 0) return 0
        val toCopy = minOf(avail, maxLen)
        System.arraycopy(splicedBuffer.buf, splicedReadPos, target, offset, toCopy)
        splicedReadPos += toCopy
        if (splicedReadPos >= splicedBuffer.count) {
            splicedReadPos = 0
            splicedBuffer.onDrained()
        }
        return toCopy
    }

    private fun maybeStartProactivePrefetch(active: OpenedUpstream) {
        if (onRenewStream == null ||
            prefetchJob != null ||
            (!active.anonymousDouyu && active.renewAtWallMs == null) ||
            isCancelledOrInterrupted()
        ) return
        val nowMs = elapsedClockMs()
        val elapsedMs = (nowMs - active.startedAtMs).coerceAtLeast(0L)
        if (elapsedMs < MIN_SEGMENT_DURATION_BEFORE_PREFETCH_MS || !prefetchBackoff.permits(nowMs)) return

        val douyuSwitchReady = active.anonymousDouyu && elapsedMs >= DOUYU_PROACTIVE_SWITCH_MS
        val ttlSwitchReady = active.renewAtWallMs != null && clockMs() >= active.renewAtWallMs
        if (!douyuSwitchReady && !ttlSwitchReady) return
        if (shouldSuppressRecovery?.invoke() == true) return

        val dsScope = scope ?: return
        prefetchJob = dsScope.async {
            try {
                if (isCancelledOrInterrupted()) return@async null
                val renewed = onRenewStream.invoke() ?: return@async null
                if (isCancelledOrInterrupted()) return@async null
                val openedConn = openStreamWithCandidateFailover(renewed)
                if (isCancelledOrInterrupted()) {
                    openedConn.closeQuietly()
                    return@async null
                }
                openedConn
            } catch (_: Throwable) {
                null
            }
        }
    }

    private fun takeCompletedPrefetchIfReady(): OpenedUpstream? {
        val job = prefetchJob ?: return null
        if (!job.isCompleted) return null
        prefetchJob = null
        val result = runCatching { job.getCompleted() }.getOrNull()
        if (result == null) prefetchBackoff.failed(elapsedClockMs())
        return result
    }

    private fun notifyActivation(opened: OpenedUpstream) {
        val selected = opened.candidates[opened.candidateIndex]
        val requested = selected.url
        routes.health.succeeded(opened.network, opened.stream.platform, selected.host)
        routes.active = FlvSourceRoutes.Active(opened.stream, requested, opened.network)
        val notify = onUpstreamActivated ?: return
        val line = if (opened.stream.url.trim() == requested) opened.stream.currentLine else {
            opened.stream.candidateUrls.firstOrNull { it.url.trim() == requested }?.line
                ?: opened.stream.currentLine
        }
        notify(requested, opened.response.request.url.toString(), line, opened.stream)
    }

    private fun switchToContinuation(
        oldUpstream: OpenedUpstream,
        nextUpstream: OpenedUpstream,
        notifyRecoveryStart: Boolean = true
    ) {
        oldUpstream.closeQuietly()
        upstream = nextUpstream
        notifyActivation(nextUpstream)
        prefetchBackoff.reset()
        splicer.beginContinuationSegment()
        val waiting = splicer.waitingKeyframe
        inPlaceRecoveryActive?.set(waiting)
        if (waiting && notifyRecoveryStart) {
            onInPlaceRecoveryStarted?.invoke()
        }
    }

    private fun recoverOrRenewUpstream(failedUpstream: OpenedUpstream): Boolean {
        if (isCancelledOrInterrupted() || shouldSuppressRecovery?.invoke() == true) {
            inPlaceRecoveryActive?.set(false)
            return false
        }
        inPlaceRecoveryActive?.set(true)
        onInPlaceRecoveryStarted?.invoke()

        if (splicer.emittedMediaTags != lastRecoveryMediaCount) {
            lastRecoveryMediaCount = splicer.emittedMediaTags
            renewalAttempts = 0
        }

        // 1. Check in-flight prefetch first
        val pendingJob = prefetchJob
        if (pendingJob != null) {
            prefetchJob = null
            val prefetched = try {
                runBlocking { pendingJob.await() }
            } catch (t: Throwable) {
                if (hasInterruptedCause(t) || isCancelledOrInterrupted()) {
                    if (hasInterruptedCause(t)) {
                        Thread.currentThread().interrupt()
                    }
                    pendingJob.cancel()
                    if (pendingJob.isCompleted) {
                        try {
                            pendingJob.getCompleted()?.closeQuietly()
                        } catch (_: Throwable) {
                        }
                    }
                    inPlaceRecoveryActive?.set(false)
                    return false
                }
                null
            }
            if (isCancelledOrInterrupted()) {
                prefetched?.closeQuietly()
                pendingJob.cancel()
                inPlaceRecoveryActive?.set(false)
                return false
            }
            if (prefetched != null) {
                switchToContinuation(failedUpstream, prefetched, notifyRecoveryStart = false)
                AppLog.i(
                    "FlvRenewal",
                    "Completed in-flight FLV renewal after upstream EOF on ${prefetched.stream.platform.id}/${prefetched.stream.roomId} " +
                        "(host=${hostOnly(prefetched.candidates[prefetched.candidateIndex].url)}, seg=${splicer.segmentIndex})"
                )
                return true
            }
        }

        // 2. If the stream died very early (not a TTL expiry) and other CDN candidateUrls exist, try next candidate!
        val elapsedMs = (elapsedClockMs() - failedUpstream.startedAtMs).coerceAtLeast(0L)
        val nextCandidateIdx = failedUpstream.candidateIndex + 1
        if (!isCancelledOrInterrupted() &&
            elapsedMs < EARLY_FAILURE_THRESHOLD_MS &&
            nextCandidateIdx < failedUpstream.candidates.size
        ) {
            val failoverOpened = try {
                openCandidates(
                    stream = failedUpstream.stream,
                    candidates = failedUpstream.candidates,
                    startIndex = nextCandidateIdx
                )
            } catch (t: Throwable) {
                if (hasInterruptedCause(t) || isCancelledOrInterrupted()) {
                    if (hasInterruptedCause(t)) {
                        Thread.currentThread().interrupt()
                    }
                    inPlaceRecoveryActive?.set(false)
                    return false
                }
                null
            }
            if (isCancelledOrInterrupted()) {
                failoverOpened?.closeQuietly()
                inPlaceRecoveryActive?.set(false)
                return false
            }
            if (failoverOpened != null) {
                switchToContinuation(failedUpstream, failoverOpened, notifyRecoveryStart = false)
                AppLog.i(
                    "FlvRenewal",
                    "Mid-stream FLV failover succeeded on ${failoverOpened.stream.platform.id}/${failoverOpened.stream.roomId} -> " +
                        "candidate ${failoverOpened.candidateIndex + 1}/${failoverOpened.candidates.size} " +
                        "(host=${hostOnly(failoverOpened.candidates[failoverOpened.candidateIndex].url)})"
                )
                return true
            }
        }

        // 3. Call onRenewStream with bounded retries (up to MAX_RENEW_FAILURES)
        val renewer = onRenewStream
        if (renewer == null) {
            if (!isCancelledOrInterrupted()) {
                AppLog.w(
                    "FlvRenewal",
                    "FLV stream ended with no renewal callback on ${failedUpstream.stream.platform.id}/${failedUpstream.stream.roomId} " +
                        "(host=${hostOnly(failedUpstream.candidates[failedUpstream.candidateIndex].url)})"
                )
            }
            inPlaceRecoveryActive?.set(false)
            return false
        }
        while (!isCancelledOrInterrupted() && renewalAttempts < MAX_RENEW_FAILURES) {
            if (renewalAttempts > 0) {
                try {
                    Thread.sleep(RENEW_RETRY_DELAY_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    inPlaceRecoveryActive?.set(false)
                    return false
                }
                if (isCancelledOrInterrupted()) {
                    inPlaceRecoveryActive?.set(false)
                    return false
                }
            }
            if (shouldSuppressRecovery?.invoke() == true) {
                inPlaceRecoveryActive?.set(false)
                return false
            }
            renewalAttempts++
            val renewedUpstream = try {
                val freshStream = runBlocking(openJob()) { renewer.invoke() }
                    ?: throw IOException("Stream renewal returned null")
                if (isCancelledOrInterrupted()) throw InterruptedIOException("Cancelled")
                openStreamWithCandidateFailover(freshStream)
            } catch (t: Throwable) {
                if (hasInterruptedCause(t) || isCancelledOrInterrupted()) {
                    if (hasInterruptedCause(t)) {
                        Thread.currentThread().interrupt()
                    }
                    inPlaceRecoveryActive?.set(false)
                    return false
                }
                null
            }

            if (isCancelledOrInterrupted()) {
                renewedUpstream?.closeQuietly()
                inPlaceRecoveryActive?.set(false)
                return false
            }
            if (renewedUpstream != null) {
                switchToContinuation(failedUpstream, renewedUpstream, notifyRecoveryStart = false)
                AppLog.i(
                    "FlvRenewal",
                    "FLV stream renewed after upstream disconnect on ${renewedUpstream.stream.platform.id}/${renewedUpstream.stream.roomId} " +
                        "(host=${hostOnly(renewedUpstream.candidates[renewedUpstream.candidateIndex].url)}, seg=${splicer.segmentIndex})"
                )
                return true
            }
        }

        if (!isCancelledOrInterrupted()) {
            AppLog.w(
                "FlvRenewal",
                "FLV stream recovery exhausted on ${failedUpstream.stream.platform.id}/${failedUpstream.stream.roomId} " +
                    "(host=${hostOnly(failedUpstream.candidates[failedUpstream.candidateIndex].url)}, renewFailures=$renewalAttempts)"
            )
        }
        inPlaceRecoveryActive?.set(false)
        return false
    }

    @Throws(IOException::class)
    private fun openStreamWithCandidateFailover(
        stream: PlayableStream,
        reopen: Boolean = false
    ): OpenedUpstream {
        val candidates = buildFlvCandidates(stream, baseDataSpecHeaders, videoCodec)
        val now = clockMs() / 1_000L
        val active = routes.active
        if (reopen && candidates.isNotEmpty() && candidates.none { it.deadline > now } &&
            onRenewStream != null && !isCancelledOrInterrupted() && shouldSuppressRecovery?.invoke() != true &&
            routes.claimExpiryLookup()
        ) {
            // An expired list cannot be made fresh by reordering its members.
            val fresh = try {
                runBlocking(openJob()) { onRenewStream.invoke() }
            } catch (error: Exception) {
                if (error is InterruptedException) Thread.currentThread().interrupt()
                if (error is CancellationException || isCancelledOrInterrupted()) {
                    throw InterruptedIOException("Cancelled").apply { initCause(error) }
                }
                throw IOException("Expired FLV renewal failed", error)
            } ?: throw IOException("Expired FLV addresses could not be refreshed")
            return openStreamWithCandidateFailover(fresh)
        }
        val preferred = active?.takeIf { reopen && it.stream === stream && it.network === routes.health.network }
        val deferred = routes.health.deprioritized(stream.platform)
        val ordered = candidates.sortedBy { candidate ->
            when {
                routes.manualSelection && active == null && candidate.url == stream.url.trim() -> 0
                candidate.deadline <= now + PROACTIVE_RENEW_LEAD_MS / 1_000 -> 3
                candidate.url == preferred?.requested -> 0
                candidate.host in deferred -> 2
                else -> 1
            }
        }
        return openCandidates(stream, ordered, 0)
    }

    @Throws(IOException::class)
    private fun openCandidates(
        stream: PlayableStream,
        candidates: List<EndpointCandidate>,
        startIndex: Int
    ): OpenedUpstream {
        if (isCancelledOrInterrupted()) throw InterruptedIOException("Cancelled")
        var lastError: IOException? = null
        val openId = NEXT_OPEN_ID.incrementAndGet()
        var attempt = 0
        for (idx in startIndex until candidates.size) {
            if (isCancelledOrInterrupted()) throw InterruptedIOException("Cancelled")
            val candidate = candidates[idx]
            if (candidate.deadline <= clockMs() / 1_000L) continue
            val network = routes.health.network
            attempt++
            val trace = "openId=$openId attempt=$attempt platform=${stream.platform.id} host=${candidate.host}"
            val reqBuilder = Request.Builder()
                .url(candidate.url)
                .tag(FlvRequestTrace::class.java, FlvRequestTrace(openId, attempt))
                .get()
            for ((k, v) in candidate.headers) {
                if (k.isNotBlank() && v.isNotBlank()) {
                    reqBuilder.header(k, v)
                }
            }
            val call = callFactory.newCall(reqBuilder.build())
            val callJob = Job(openJob())
            callJob.invokeOnCompletion { if (it != null) call.cancel() }
            var handedOff = false
            try {
                if (!callJob.isActive) throw InterruptedIOException("Cancelled")
                AppLog.d("FlvRenewal", "$trace result=opening")
                val response = call.execute()
                if (isCancelledOrInterrupted()) {
                    response.close()
                    call.cancel()
                    throw InterruptedIOException("Cancelled")
                }
                if (!response.isSuccessful) {
                    val code = response.code
                    response.close()
                    lastError = IOException("HTTP $code from CDN candidate ${idx + 1}/${candidates.size}")
                    AppLog.i("FlvRenewal", "$trace result=failed reason=http status=$code")
                    continue
                }
                val body = response.body
                AppLog.i("FlvRenewal", "$trace result=opened status=${response.code}")
                return OpenedUpstream(
                    stream = stream,
                    candidateIndex = idx,
                    candidates = candidates,
                    network = network,
                    callJob = callJob,
                    response = response,
                    bodyStream = body.byteStream(),
                    uri = runCatching { candidate.url.toUri() }.getOrNull(),
                    startedAtMs = elapsedClockMs(),
                    openedWallMs = clockMs()
                ).also { handedOff = true }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("Cancelled").apply { initCause(e) }
            } catch (e: IOException) {
                if (hasInterruptedCause(e)) {
                    Thread.currentThread().interrupt()
                }
                if (isCancelledOrInterrupted() || hasInterruptedCause(e)) {
                    throw (e as? InterruptedIOException) ?: InterruptedIOException("Cancelled").apply { initCause(e) }
                }
                lastError = e
                val reason = transportFailureKind(e)
                if (e is IllegalTlsHostnameException) routes.health.rejected(network, stream.platform, candidate.host)
                // HTTP owns the warning. These records describe the fate of this particular open.
                AppLog.i("FlvRenewal", "$trace result=failed reason=$reason")
            } finally {
                if (!handedOff) callJob.cancel()
            }
        }
        if (!isCancelledOrInterrupted()) {
            AppLog.i("FlvRenewal", "openId=$openId attempts=$attempt platform=${stream.platform.id} result=exhausted")
        }
        throw lastError ?: IOException("Unable to open live FLV stream from any candidate URL")
    }

    companion object {
        private val NEXT_OPEN_ID = AtomicLong()
        private const val READ_CHUNK_SIZE = 32 * 1024
        internal const val PROACTIVE_RENEW_LEAD_MS = 15_000L
        internal const val DOUYU_PROACTIVE_SWITCH_MS = 285_000L
        internal const val MIN_SEGMENT_DURATION_BEFORE_PREFETCH_MS = 30_000L
        private const val EARLY_FAILURE_THRESHOLD_MS = 45_000L
        private const val RENEW_RETRY_DELAY_MS = 500L
        private const val MAX_RENEW_FAILURES = 5

        private val MONOTONIC_ORIGIN_NANO: Long = System.nanoTime()
        internal val DEFAULT_WALL_CLOCK_MS: () -> Long = { System.currentTimeMillis() }
        internal val DEFAULT_MONOTONIC_CLOCK_MS: () -> Long = {
            (System.nanoTime() - MONOTONIC_ORIGIN_NANO) / 1_000_000L
        }

        private fun hostOnly(url: String): String =
            url.toHttpUrlOrNull()?.host ?: "-"

        internal fun isAnonymousDouyuStream(stream: PlayableStream): Boolean {
            if (stream.platform != Platform.DOUYU) return false
            val cookie = stream.headers.entries
                .firstOrNull { it.key.equals("Cookie", ignoreCase = true) }
                ?.value
            return cookie.isNullOrBlank()
        }

        internal fun computeProactivePrefetchTriggerAtMs(
            stream: PlayableStream,
            startedAtMs: Long
        ): Long? {
            val isAnonDouyu = isAnonymousDouyuStream(stream)
            val startedSec = startedAtMs / 1000L
            val expiresAtSec = stream.expiresAtEpochSec
                ?.takeIf { it in (startedSec + 25L)..(startedSec + 30L * 86_400L) }
            val ttlTriggerMs = expiresAtSec?.let { it * 1000L - PROACTIVE_RENEW_LEAD_MS }
            val rawTriggerMs = when {
                isAnonDouyu && ttlTriggerMs != null -> minOf(ttlTriggerMs, startedAtMs + DOUYU_PROACTIVE_SWITCH_MS)
                isAnonDouyu -> startedAtMs + DOUYU_PROACTIVE_SWITCH_MS
                ttlTriggerMs != null -> ttlTriggerMs
                else -> return null
            }
            return rawTriggerMs.coerceAtLeast(startedAtMs + MIN_SEGMENT_DURATION_BEFORE_PREFETCH_MS)
        }

        internal fun buildFlvCandidates(
            stream: PlayableStream,
            extraHeaders: Map<String, String> = emptyMap(),
            videoCodec: String? = stream.currentLine.videoCodec
        ): List<EndpointCandidate> {
            val seenUrls = LinkedHashSet<String>()
            val out = ArrayList<EndpointCandidate>()

            fun addCandidate(url: String, candidateHeaders: Map<String, String>) {
                val trimmed = url.trim()
                if (trimmed.isEmpty() || !seenUrls.add(trimmed)) return
                val merged = LinkedHashMap<String, String>()
                merged["User-Agent"] = NetworkClientFactory.DESKTOP_CHROME_UA
                merged.putAll(extraHeaders)
                merged.putAll(stream.headers)
                merged.putAll(candidateHeaders)
                out.add(EndpointCandidate(trimmed, merged, flvDeadline(stream, trimmed)))
            }

            // A different codec needs a fresh extractor and decoder. Leave that fallback
            // to the controller rather than splicing AVC and HEVC into the same stream.
            if (stream.format == StreamFormat.FLV && stream.currentLine.videoCodec == videoCodec &&
                !stream.url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)
            ) {
                val primary = stream.candidateUrls.firstOrNull {
                    it.url.trim() == stream.url.trim() && it.format == StreamFormat.FLV && it.line == stream.currentLine
                }
                addCandidate(stream.url, primary?.headers.orEmpty())
            }
            for (cand in stream.candidateUrls) {
                if (cand.format == StreamFormat.FLV && cand.line.videoCodec == videoCodec &&
                    !cand.url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)
                ) {
                    addCandidate(cand.url, cand.headers)
                }
            }
            return out
        }
    }
}
