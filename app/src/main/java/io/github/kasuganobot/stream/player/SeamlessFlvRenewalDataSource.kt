package io.github.kasuganobot.stream.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.model.StreamFormat
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.nio.channels.ClosedByInterruptException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * In-process Media3 [DataSource] that performs:
 * 1. Per-stream & per-CDN dynamic header injection (`Referer`, `Origin`, `User-Agent`, `Cookie`).
 * 2. Automatic multi-CDN candidate failover (`PlayableStream.candidateUrls`) on HTTP 403/404/5xx or I/O stall.
 * 3. Proactive pre-expiry stream renewal (anonymous Douyu 285s CDN cutoff + token `expiresAtEpochSec` lead)
 *    with timestamp-rebasing keyframe splicing via [FlvTagSplicer], presenting one uninterrupted FLV stream to Media3.
 */
@OptIn(UnstableApi::class)
@kotlin.OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SeamlessFlvRenewalDataSource(
    private val callFactory: Call.Factory,
    initialStream: PlayableStream,
    private val onRenewStream: (suspend () -> PlayableStream?)? = null,
    enableAvSync: Boolean = false,
    private val inPlaceRecoveryActive: AtomicBoolean? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) : BaseDataSource(/* isNetwork = */ true) {

    class Factory(
        private val callFactory: Call.Factory = NetworkClientFactory.streamCallFactory,
        private val initialStream: PlayableStream,
        private val onRenewStream: (suspend () -> PlayableStream?)? = null,
        private val enableAvSync: Boolean = false,
        private val inPlaceRecoveryActive: AtomicBoolean? = null,
        private val clockMs: () -> Long = { System.currentTimeMillis() }
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            SeamlessFlvRenewalDataSource(
                callFactory = callFactory,
                initialStream = initialStream,
                onRenewStream = onRenewStream,
                enableAvSync = enableAvSync,
                inPlaceRecoveryActive = inPlaceRecoveryActive,
                clockMs = clockMs
            )
    }

    internal data class EndpointCandidate(
        val url: String,
        val headers: Map<String, String>
    )

    private class OpenedUpstream(
        val stream: PlayableStream,
        val candidateIndex: Int,
        val candidates: List<EndpointCandidate>,
        val call: Call,
        val response: Response,
        val bodyStream: InputStream,
        val uri: Uri?,
        val startedAtMs: Long
    ) {
        fun closeQuietly() {
            try {
                bodyStream.close()
            } catch (_: Throwable) {
            }
            try {
                response.close()
            } catch (_: Throwable) {
            }
            try {
                call.cancel()
            } catch (_: Throwable) {
            }
        }
    }

    private val splicer = FlvTagSplicer(enableAvSync = enableAvSync)
    private val readScratch = ByteArray(READ_CHUNK_SIZE)
    private val splicedBuffer = ByteArrayOutputStream(READ_CHUNK_SIZE * 2)
    private var splicedBytes: ByteArray = ByteArray(0)
    private var splicedReadPos: Int = 0
    private var splicedWritePos: Int = 0

    private var currentStream: PlayableStream = initialStream
    private var baseDataSpecHeaders: Map<String, String> = emptyMap()
    private var upstream: OpenedUpstream? = null
    private var opened: Boolean = false
    @Volatile
    private var closed: Boolean = false

    private var scope: CoroutineScope? = null
    private var prefetchJob: Deferred<OpenedUpstream?>? = null
    private var consecutiveRenewFailures: Int = 0

    private fun isCancelledOrInterrupted(): Boolean =
        closed || Thread.currentThread().isInterrupted

    private fun hasInterruptedCause(error: Throwable): Boolean =
        generateSequence(error as Throwable?) { it.cause }
            .take(16)
            .any { cause ->
                cause is InterruptedException ||
                    cause is ClosedByInterruptException ||
                    (cause is InterruptedIOException && cause !is SocketTimeoutException)
            }

    override fun open(dataSpec: DataSpec): Long {
        if (Thread.currentThread().isInterrupted) {
            throw InterruptedIOException("Loader thread interrupted before open")
        }
        closed = false
        inPlaceRecoveryActive?.set(false)
        consecutiveRenewFailures = 0
        splicedReadPos = 0
        splicedWritePos = 0
        baseDataSpecHeaders = dataSpec.httpRequestHeaders

        transferInitializing(dataSpec)
        val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = dsScope

        try {
            val openedUpstream = openStreamWithCandidateFailover(currentStream, startCandidateIndex = 0)
            upstream = openedUpstream
            currentStream = openedUpstream.stream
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
                continue
            }

            val bytesRead = try {
                active.bodyStream.read(readScratch, 0, readScratch.size)
            } catch (interrupted: InterruptedIOException) {
                if (isCancelledOrInterrupted() ||
                    interrupted !is SocketTimeoutException ||
                    hasInterruptedCause(interrupted)
                ) {
                    inPlaceRecoveryActive?.set(false)
                    return C.RESULT_END_OF_INPUT
                }
                -1
            } catch (e: IOException) {
                if (isCancelledOrInterrupted() || e.cause is InterruptedException || hasInterruptedCause(e)) {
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
                consecutiveRenewFailures = 0
                splicedBuffer.reset()
                splicer.processChunk(readScratch, 0, bytesRead, splicedBuffer)
                inPlaceRecoveryActive?.set(splicer.waitingKeyframe)
                if (splicedBuffer.size() > 0) {
                    splicedBytes = splicedBuffer.toByteArray()
                    splicedReadPos = 0
                    splicedWritePos = splicedBytes.size
                    val drained = drainSpliced(buffer, offset, length)
                    if (drained > 0) {
                        inPlaceRecoveryActive?.set(splicer.waitingKeyframe)
                        bytesTransferred(drained)
                        return drained
                    }
                }
                // Continuation segment may still be skipping header / waiting for next keyframe: keep reading
                continue
            }

            // Upstream reached EOF or mid-stream network error: attempt seamless failover or renewal!
            if (!recoverOrRenewUpstream(active)) {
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

        splicedBytes = ByteArray(0)
        splicedReadPos = 0
        splicedWritePos = 0

        if (opened) {
            opened = false
            transferEnded()
        }
    }

    private fun drainSpliced(target: ByteArray, offset: Int, maxLen: Int): Int {
        val avail = splicedWritePos - splicedReadPos
        if (avail <= 0) return 0
        val toCopy = minOf(avail, maxLen)
        System.arraycopy(splicedBytes, splicedReadPos, target, offset, toCopy)
        splicedReadPos += toCopy
        if (splicedReadPos >= splicedWritePos) {
            splicedReadPos = 0
            splicedWritePos = 0
        }
        return toCopy
    }

    private fun maybeStartProactivePrefetch(active: OpenedUpstream) {
        if (onRenewStream == null || prefetchJob != null || isCancelledOrInterrupted()) return
        val triggerAtMs = computeProactivePrefetchTriggerAtMs(
            stream = active.stream,
            startedAtMs = active.startedAtMs
        ) ?: return

        val nowMs = clockMs()
        if (nowMs < triggerAtMs) return

        val dsScope = scope ?: return
        prefetchJob = dsScope.async {
            try {
                val renewed = onRenewStream.invoke() ?: return@async null
                if (closed) return@async null
                openStreamWithCandidateFailover(renewed, startCandidateIndex = 0)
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
        if (result == null) {
            consecutiveRenewFailures += 1
        }
        return result
    }

    private fun switchToContinuation(oldUpstream: OpenedUpstream, nextUpstream: OpenedUpstream) {
        oldUpstream.closeQuietly()
        upstream = nextUpstream
        currentStream = nextUpstream.stream
        consecutiveRenewFailures = 0
        splicer.beginContinuationSegment()
        inPlaceRecoveryActive?.set(splicer.waitingKeyframe)
    }

    private fun recoverOrRenewUpstream(failedUpstream: OpenedUpstream): Boolean {
        if (isCancelledOrInterrupted()) {
            inPlaceRecoveryActive?.set(false)
            return false
        }
        inPlaceRecoveryActive?.set(true)

        // 1. Check in-flight prefetch first
        val pendingJob = prefetchJob
        if (pendingJob != null) {
            prefetchJob = null
            val prefetched = runCatching {
                runBlocking { pendingJob.await() }
            }.getOrNull()
            if (isCancelledOrInterrupted()) {
                prefetched?.closeQuietly()
                inPlaceRecoveryActive?.set(false)
                return false
            }
            if (prefetched != null) {
                switchToContinuation(failedUpstream, prefetched)
                return true
            }
        }

        // 2. If the stream died very early (not a TTL expiry) and other CDN candidateUrls exist, try next candidate!
        val elapsedMs = clockMs() - failedUpstream.startedAtMs
        val nextCandidateIdx = failedUpstream.candidateIndex + 1
        if (!isCancelledOrInterrupted() &&
            elapsedMs < EARLY_FAILURE_THRESHOLD_MS &&
            nextCandidateIdx < failedUpstream.candidates.size
        ) {
            val failoverOpened = runCatching {
                openCandidates(
                    stream = failedUpstream.stream,
                    candidates = failedUpstream.candidates,
                    startIndex = nextCandidateIdx
                )
            }.getOrNull()
            if (isCancelledOrInterrupted()) {
                failoverOpened?.closeQuietly()
                inPlaceRecoveryActive?.set(false)
                return false
            }
            if (failoverOpened != null) {
                switchToContinuation(failedUpstream, failoverOpened)
                return true
            }
        }

        // 3. Call onRenewStream with bounded retries (up to MAX_RENEW_FAILURES)
        val renewer = onRenewStream
        if (renewer == null) {
            inPlaceRecoveryActive?.set(false)
            return false
        }
        while (!isCancelledOrInterrupted() && consecutiveRenewFailures < MAX_RENEW_FAILURES) {
            if (consecutiveRenewFailures > 0) {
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
            val renewedUpstream = runCatching {
                val freshStream = runBlocking { renewer.invoke() } ?: throw IOException("Stream renewal returned null")
                if (isCancelledOrInterrupted()) throw InterruptedIOException("Cancelled")
                openStreamWithCandidateFailover(freshStream, startCandidateIndex = 0)
            }.getOrNull()

            if (isCancelledOrInterrupted()) {
                renewedUpstream?.closeQuietly()
                inPlaceRecoveryActive?.set(false)
                return false
            }
            if (renewedUpstream != null) {
                switchToContinuation(failedUpstream, renewedUpstream)
                return true
            }
            consecutiveRenewFailures += 1
        }

        inPlaceRecoveryActive?.set(false)
        return false
    }

    @Throws(IOException::class)
    private fun openStreamWithCandidateFailover(
        stream: PlayableStream,
        startCandidateIndex: Int
    ): OpenedUpstream {
        val candidates = buildFlvCandidates(stream, baseDataSpecHeaders)
        return openCandidates(stream, candidates, startCandidateIndex)
    }

    @Throws(IOException::class)
    private fun openCandidates(
        stream: PlayableStream,
        candidates: List<EndpointCandidate>,
        startIndex: Int
    ): OpenedUpstream {
        if (isCancelledOrInterrupted()) throw InterruptedIOException("Cancelled")
        var lastError: IOException? = null
        for (idx in startIndex until candidates.size) {
            if (isCancelledOrInterrupted()) throw InterruptedIOException("Cancelled")
            val candidate = candidates[idx]
            val reqBuilder = Request.Builder()
                .url(candidate.url)
                .get()
            for ((k, v) in candidate.headers) {
                if (k.isNotBlank() && v.isNotBlank()) {
                    reqBuilder.header(k, v)
                }
            }
            val call = callFactory.newCall(reqBuilder.build())
            try {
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
                    continue
                }
                val body = response.body
                return OpenedUpstream(
                    stream = stream,
                    candidateIndex = idx,
                    candidates = candidates,
                    call = call,
                    response = response,
                    bodyStream = body.byteStream(),
                    uri = runCatching { Uri.parse(candidate.url) }.getOrNull(),
                    startedAtMs = clockMs()
                )
            } catch (e: InterruptedException) {
                call.cancel()
                Thread.currentThread().interrupt()
                throw InterruptedIOException("Cancelled").apply { initCause(e) }
            } catch (e: IOException) {
                call.cancel()
                if (isCancelledOrInterrupted() || e.cause is InterruptedException || hasInterruptedCause(e)) {
                    throw (e as? InterruptedIOException) ?: InterruptedIOException("Cancelled").apply { initCause(e) }
                }
                lastError = e
            }
        }
        throw lastError ?: IOException("Unable to open live FLV stream from any candidate URL")
    }

    companion object {
        private const val READ_CHUNK_SIZE = 32 * 1024
        internal const val PROACTIVE_RENEW_LEAD_MS = 15_000L
        internal const val DOUYU_PROACTIVE_SWITCH_MS = 285_000L
        internal const val MIN_SEGMENT_DURATION_BEFORE_PREFETCH_MS = 30_000L
        private const val EARLY_FAILURE_THRESHOLD_MS = 45_000L
        private const val RENEW_RETRY_DELAY_MS = 500L
        private const val MAX_RENEW_FAILURES = 5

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
            val expiresAtSec = stream.expiresAtEpochSec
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
            extraHeaders: Map<String, String> = emptyMap()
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
                out.add(EndpointCandidate(url = trimmed, headers = merged))
            }

            addCandidate(stream.url, emptyMap())
            for (cand in stream.candidateUrls) {
                if (cand.format == StreamFormat.FLV || !cand.url.contains(".m3u8", ignoreCase = true)) {
                    addCandidate(cand.url, cand.headers)
                }
            }
            return out
        }
    }
}
