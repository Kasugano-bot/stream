package io.github.kasuganobot.stream.core.log

import io.github.kasuganobot.stream.core.network.FlvRequestTrace
import io.github.kasuganobot.stream.core.network.IllegalTlsHostnameException
import io.github.kasuganobot.stream.core.network.transportFailureKind
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.channels.ClosedByInterruptException
import java.security.GeneralSecurityException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Locale
import javax.net.ssl.SSLException
import javax.net.ssl.SSLKeyException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.CancellationException
import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response

/**
 * Zero-copy-safe OkHttp diagnostic logging interceptor.
 *
 * - Scrubs credentials and partially redacts ephemeral stream signatures via [LogSanitizer.sanitizeUrl].
 * - Never buffers or peeks streaming video/audio/binary bodies (`.flv`, `.m3u8`, `.ts`, `.m4s`,
 *   `video/` media types, `audio/` media types, `image/` media types, `application/octet-stream`),
 *   preserving 100% zero-copy playback and live recording throughput.
 * - Samples steady-state fast 2xx HLS `.m3u8` playlist refreshes and `.ts`/`.m4s` segment fetches
 *   once per [hlsSteadyStateSampleIntervalMs] per `(host, kind)` after logging the initial connection,
 *   while logging 100% of errors, non-2xx responses, slow requests (`>= 1500ms`), API calls, images,
 *   and `.flv` streams.
 */
class DiagnosticHttpInterceptor @JvmOverloads constructor(
    private val logger: RollingFileLogger? = null,
    private val hlsSteadyStateSampleIntervalMs: Long = DEFAULT_HLS_STEADY_STATE_SAMPLE_INTERVAL_MS,
    private val monotonicClockMs: () -> Long = { System.nanoTime() / 1_000_000L }
) : Interceptor {

    private val hlsSampleLock = Any()
    private val hlsSampleStates = object : LinkedHashMap<HlsSampleKey, HlsSampleState>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<HlsSampleKey, HlsSampleState>?): Boolean {
            return size > MAX_HLS_SAMPLE_BUCKETS
        }
    }

    internal fun trackedHlsBucketCountForTest(): Int = synchronized(hlsSampleLock) {
        hlsSampleStates.size
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val method = request.method
        val trace = request.tag(FlvRequestTrace::class.java)?.let {
            " openId=${it.openId} attempt=${it.attempt}"
        }.orEmpty()
        val startMs = monotonicClockMs()

        val response: Response
        try {
            response = chain.proceed(request)
        } catch (e: IOException) {
            val elapsedMs = (monotonicClockMs() - startMs).coerceAtLeast(0L)
            val sanitizedUrl = LogSanitizer.sanitizeUrl(request.url.toString())
            if (isCancellationOrInterrupt(chain.call(), e)) {
                emit(
                    level = LogLevel.DEBUG,
                    message = "<-- CANCELED $method $sanitizedUrl (${elapsedMs}ms)$trace",
                    throwable = null
                )
            } else if (isTransientTransportFailure(e)) {
                emit(
                    level = LogLevel.WARN,
                    message = "<-- FAILED $method $sanitizedUrl (${elapsedMs}ms)$trace errorType=${transportFailureKind(e)}: ${formatSingleLineDetail(e)}",
                    throwable = null
                )
            } else {
                emit(
                    level = LogLevel.ERROR,
                    message = "<-- FAILED $method $sanitizedUrl (${elapsedMs}ms)$trace errorType=${transportFailureKind(e)}: ${formatSingleLineDetail(e)}",
                    throwable = e
                )
            }
            throw e
        } catch (t: Throwable) {
            val elapsedMs = (monotonicClockMs() - startMs).coerceAtLeast(0L)
            val sanitizedUrl = LogSanitizer.sanitizeUrl(request.url.toString())
            if (isCancellationOrInterrupt(chain.call(), t)) {
                emit(
                    level = LogLevel.DEBUG,
                    message = "<-- CANCELED $method $sanitizedUrl (${elapsedMs}ms)$trace",
                    throwable = null
                )
            } else {
                emit(
                    level = LogLevel.ERROR,
                    message = "<-- ERROR $method $sanitizedUrl (${elapsedMs}ms)$trace: ${t.javaClass.simpleName}: ${t.message}",
                    throwable = t
                )
            }
            throw t
        }

        val nowMs = monotonicClockMs()
        val elapsedMs = (nowMs - startMs).coerceAtLeast(0L)
        val code = response.code
        val rawContentType = response.header("Content-Type").orEmpty()
        val shortContentType = rawContentType.substringBefore(';').trim().ifEmpty { "-" }
        val trafficKind = classifyTraffic(request, shortContentType)

        if (code >= 400) {
            val sanitizedUrl = LogSanitizer.sanitizeUrl(request.url.toString())
            val errorSnippet = if (trafficKind == TrafficKind.API_TEXT) {
                peekSanitizedErrorSnippet(response)
            } else {
                ""
            }
            val bodySuffix = if (errorSnippet.isNotEmpty()) " body=$errorSnippet" else ""
            emit(
                level = LogLevel.WARN,
                message = "<-- $code $method $sanitizedUrl (${elapsedMs}ms, ct=$shortContentType)$trace$bodySuffix",
                throwable = null
            )
            return response
        }

        val sampleDecision = evaluateHlsSampleDecision(
            request = request,
            shortContentType = shortContentType,
            code = code,
            elapsedMs = elapsedMs,
            nowMs = nowMs
        )
        if (!sampleDecision.shouldLog) {
            return response
        }

        val sanitizedUrl = LogSanitizer.sanitizeUrl(request.url.toString())
        val suppressedSuffix = if (sampleDecision.suppressedCount > 0L) {
            ", +${sampleDecision.suppressedCount} similar suppressed"
        } else {
            ""
        }

        when (trafficKind) {
            TrafficKind.LIVE_STREAM_OPEN -> {
                emit(
                    level = LogLevel.INFO,
                    message = "<-- $code [STREAM] $method $sanitizedUrl (${elapsedMs}ms, ct=$shortContentType$suppressedSuffix)$trace",
                    throwable = null
                )
            }

            TrafficKind.MEDIA_SEGMENT_OR_ASSET -> {
                emit(
                    level = LogLevel.DEBUG,
                    message = "<-- $code [MEDIA] $method $sanitizedUrl (${elapsedMs}ms, ct=$shortContentType$suppressedSuffix)$trace",
                    throwable = null
                )
            }

            TrafficKind.API_TEXT -> {
                val contentLen = apiBodyLengthForLog(response)
                emit(
                    level = LogLevel.INFO,
                    message = "<-- $code $method $sanitizedUrl (${elapsedMs}ms, ct=$shortContentType, len=$contentLen$suppressedSuffix)$trace",
                    throwable = null
                )
            }
        }

        return response
    }

    private fun evaluateHlsSampleDecision(
        request: Request,
        shortContentType: String,
        code: Int,
        elapsedMs: Long,
        nowMs: Long
    ): HlsSampleDecision {
        if (code !in 200..299 || hlsSteadyStateSampleIntervalMs <= 0L) {
            return HlsSampleDecision.LOG_IMMEDIATELY
        }
        val hlsKind = classifyHlsSampleKind(request, shortContentType)
            ?: return HlsSampleDecision.LOG_IMMEDIATELY

        val key = HlsSampleKey(
            host = request.url.host.lowercase(Locale.US),
            kind = hlsKind
        )
        val isSlow = elapsedMs >= SLOW_RESPONSE_THRESHOLD_MS

        synchronized(hlsSampleLock) {
            val state = hlsSampleStates[key]
            if (state == null) {
                hlsSampleStates[key] = HlsSampleState(
                    lastLoggedAtMs = nowMs,
                    suppressedCount = 0L
                )
                return HlsSampleDecision.LOG_IMMEDIATELY
            }
            if (isSlow ||
                nowMs < state.lastLoggedAtMs ||
                nowMs - state.lastLoggedAtMs >= hlsSteadyStateSampleIntervalMs
            ) {
                val drained = state.suppressedCount
                state.lastLoggedAtMs = nowMs
                state.suppressedCount = 0L
                return HlsSampleDecision(shouldLog = true, suppressedCount = drained)
            }
            state.suppressedCount += 1L
            return HlsSampleDecision.SUPPRESS
        }
    }

    private fun peekSanitizedErrorSnippet(response: Response): String {
        return runCatching {
            val raw = response.peekBody(MAX_ERROR_PEEK_BYTES).string()
            val singleLine = raw
                .replace('\r', ' ')
                .replace('\n', ' ')
                .trim()
            val limited = if (singleLine.length > 240) "${singleLine.take(240)}..." else singleLine
            LogSanitizer.sanitize(limited)
        }.getOrDefault("")
    }

    private fun emit(level: LogLevel, message: String, throwable: Throwable?) {
        val target = logger
        if (target != null) {
            target.log(level = level, tag = TAG, message = message, throwable = throwable)
        } else {
            when (level) {
                LogLevel.DEBUG -> AppLog.d(TAG, message, throwable)
                LogLevel.INFO -> AppLog.i(TAG, message, throwable)
                LogLevel.WARN -> AppLog.w(TAG, message, throwable)
                LogLevel.ERROR -> AppLog.e(TAG, message, throwable)
            }
        }
    }

    private enum class TrafficKind {
        LIVE_STREAM_OPEN,
        MEDIA_SEGMENT_OR_ASSET,
        API_TEXT
    }

    private enum class HlsSampleKind {
        PLAYLIST,
        SEGMENT
    }

    private data class HlsSampleKey(
        val host: String,
        val kind: HlsSampleKind
    )

    private class HlsSampleState(
        var lastLoggedAtMs: Long,
        var suppressedCount: Long
    )

    private data class HlsSampleDecision(
        val shouldLog: Boolean,
        val suppressedCount: Long
    ) {
        companion object {
            val LOG_IMMEDIATELY = HlsSampleDecision(shouldLog = true, suppressedCount = 0L)
            val SUPPRESS = HlsSampleDecision(shouldLog = false, suppressedCount = 0L)
        }
    }

    companion object {
        const val TAG = "Http"
        const val DEFAULT_HLS_STEADY_STATE_SAMPLE_INTERVAL_MS = 30_000L
        const val SLOW_RESPONSE_THRESHOLD_MS = 1_500L
        internal const val MAX_HLS_SAMPLE_BUCKETS = 64

        private const val MAX_ERROR_PEEK_BYTES = 384L
        private const val MAX_CAUSE_GRAPH_NODES = 64

        private val STREAM_OPEN_EXTENSIONS = listOf(".flv", ".m3u8", ".mpd")
        private val HLS_SEGMENT_EXTENSIONS = listOf(".ts", ".m4s", ".cmfv", ".cmfa", ".aac")
        private val SEGMENT_OR_BINARY_EXTENSIONS = listOf(
            ".ts", ".m4s", ".mp4", ".aac", ".m4a", ".cmfv", ".cmfa",
            ".webp", ".png", ".jpg", ".jpeg", ".gif", ".avif", ".apk", ".bin"
        )

        internal fun isCancellationOrInterrupt(call: Call, error: Throwable): Boolean {
            if (call.isCanceled() || Thread.currentThread().isInterrupted) return true
            return hasCancellationOrInterruptInGraph(error)
        }

        internal fun hasCancellationOrInterruptInGraph(error: Throwable): Boolean {
            val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
            val queue = ArrayDeque<Throwable>()
            queue.add(error)
            while (queue.isNotEmpty() && visited.size < MAX_CAUSE_GRAPH_NODES) {
                val node = queue.removeFirst()
                if (!visited.add(node)) continue
                if (node is InterruptedException ||
                    (node is InterruptedIOException && node !is SocketTimeoutException) ||
                    node is ClosedByInterruptException ||
                    node is CancellationException
                ) {
                    return true
                }
                val msgLower = node.message.orEmpty().lowercase(Locale.US)
                if ("canceled" in msgLower ||
                    "cancelled" in msgLower ||
                    "socket closed" in msgLower ||
                    "stream was reset: cancel" in msgLower
                ) {
                    return true
                }
                node.cause?.let { queue.add(it) }
                for (sup in node.suppressed) {
                    queue.add(sup)
                }
            }
            return false
        }

        internal fun apiBodyLengthForLog(response: Response): String {
            response.header("Content-Length")?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
            val known = response.body.contentLength()
            if (known >= 0L) return known.toString()
            response.networkResponse?.let { networkResp ->
                networkResp.header("Content-Length")?.trim()?.takeIf { it.isNotEmpty() }?.let { wireLen ->
                    val encoding = networkResp.header("Content-Encoding")?.trim().orEmpty()
                    return if (encoding.isNotEmpty()) "${wireLen}B($encoding)" else wireLen
                }
            }
            val isChunked = response.networkResponse?.headers("Transfer-Encoding")
                ?.any { it.contains("chunked", ignoreCase = true) } == true ||
                response.headers("Transfer-Encoding")
                    .any { it.contains("chunked", ignoreCase = true) }
            if (isChunked) return "chunked"
            return "-"
        }

        internal fun isTransientTransportFailure(error: IOException): Boolean {
            val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
            val queue = ArrayDeque<Throwable>()
            queue.add(error)
            var foundTransient = false
            while (queue.isNotEmpty() && visited.size < MAX_CAUSE_GRAPH_NODES) {
                val node = queue.removeFirst()
                if (!visited.add(node)) continue
                if (node is SSLPeerUnverifiedException ||
                    node is SSLKeyException ||
                    node is GeneralSecurityException ||
                    node is SecurityException
                ) {
                    return false
                }
                if (node is SSLException) {
                    if (isTransientSslDisconnect(node)) {
                        foundTransient = true
                    } else {
                        return false
                    }
                } else if (node is IllegalTlsHostnameException ||
                    node is UnknownHostException ||
                    node is SocketTimeoutException ||
                    node is ConnectException ||
                    node is NoRouteToHostException ||
                    node is SocketException
                ) {
                    foundTransient = true
                }
                node.cause?.let { queue.add(it) }
                for (sup in node.suppressed) {
                    queue.add(sup)
                }
            }
            if (queue.isNotEmpty()) return false
            return foundTransient
        }

        internal fun isTransientSslDisconnect(error: SSLException): Boolean {
            if (error is SSLPeerUnverifiedException || error is SSLKeyException) {
                return false
            }
            val msgLower = error.message.orEmpty().lowercase(Locale.US)
            return "connection closed" in msgLower ||
                "connection abort" in msgLower ||
                "connection reset" in msgLower ||
                "broken pipe" in msgLower
        }

        private fun formatSingleLineDetail(error: Throwable): String {
            val name = if (error is IllegalTlsHostnameException) "IllegalTlsHostnameException" else error.javaClass.simpleName
            val cleanMsg = error.message
                ?.replace('\r', ' ')
                ?.replace('\n', ' ')
                ?.trim()
            return if (cleanMsg.isNullOrEmpty()) {
                name
            } else {
                "$name: $cleanMsg"
            }
        }

        internal fun isStreamingOrBinary(request: Request, responseContentType: String?): Boolean {
            return classifyTraffic(request, responseContentType.orEmpty()) != TrafficKind.API_TEXT
        }

        private fun classifyTraffic(request: Request, contentType: String): TrafficKind {
            val pathLower = request.url.encodedPath.lowercase(Locale.US)
            val ctLower = contentType.lowercase(Locale.US)
            val acceptLower = request.header("Accept").orEmpty().lowercase(Locale.US)

            if (STREAM_OPEN_EXTENSIONS.any { pathLower.endsWith(it) } ||
                ctLower.contains("mpegurl") ||
                ctLower.startsWith("flv-") ||
                ctLower.startsWith("video/x-flv")
            ) {
                return TrafficKind.LIVE_STREAM_OPEN
            }

            if (SEGMENT_OR_BINARY_EXTENSIONS.any { pathLower.endsWith(it) } ||
                ctLower.startsWith("video/") ||
                ctLower.startsWith("audio/") ||
                ctLower.startsWith("image/") ||
                ctLower.contains("octet-stream") ||
                ctLower.contains("package-archive") ||
                acceptLower.contains("octet-stream") ||
                acceptLower.startsWith("image/") ||
                acceptLower.startsWith("video/")
            ) {
                return TrafficKind.MEDIA_SEGMENT_OR_ASSET
            }

            return TrafficKind.API_TEXT
        }

        private fun classifyHlsSampleKind(request: Request, contentType: String): HlsSampleKind? {
            val pathLower = request.url.encodedPath.lowercase(Locale.US)
            val ctLower = contentType.lowercase(Locale.US)

            if (pathLower.endsWith(".m3u8") || ctLower.contains("mpegurl")) {
                return HlsSampleKind.PLAYLIST
            }

            if (HLS_SEGMENT_EXTENSIONS.any { pathLower.endsWith(it) } ||
                (pathLower.contains("/segment/") &&
                    (ctLower.startsWith("application/octet-stream") || ctLower.startsWith("video/mp2t")))
            ) {
                return HlsSampleKind.SEGMENT
            }

            return null
        }
    }
}
