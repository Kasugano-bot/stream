package io.github.kasuganobot.stream.core.log

import java.io.IOException
import java.util.Locale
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
 * - Captures status codes, elapsed latency in milliseconds, content types, small sanitized error
 *   snippets on non-streaming 4xx/5xx API failures, and network failure stacktraces.
 */
class DiagnosticHttpInterceptor(
    private val logger: RollingFileLogger? = null
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val method = request.method
        val sanitizedUrl = LogSanitizer.sanitizeUrl(request.url.toString())
        val startNs = System.nanoTime()

        val response: Response
        try {
            response = chain.proceed(request)
        } catch (e: IOException) {
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            if (isCancellationOrInterrupt(chain.call(), e)) {
                emit(
                    level = LogLevel.DEBUG,
                    message = "<-- CANCELED $method $sanitizedUrl (${elapsedMs}ms)",
                    throwable = null
                )
            } else {
                emit(
                    level = LogLevel.ERROR,
                    message = "<-- FAILED $method $sanitizedUrl (${elapsedMs}ms): ${e.javaClass.simpleName}: ${e.message}",
                    throwable = e
                )
            }
            throw e
        } catch (t: Throwable) {
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            if (isCancellationOrInterrupt(chain.call(), t)) {
                emit(
                    level = LogLevel.DEBUG,
                    message = "<-- CANCELED $method $sanitizedUrl (${elapsedMs}ms)",
                    throwable = null
                )
            } else {
                emit(
                    level = LogLevel.ERROR,
                    message = "<-- ERROR $method $sanitizedUrl (${elapsedMs}ms): ${t.javaClass.simpleName}: ${t.message}",
                    throwable = t
                )
            }
            throw t
        }

        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        val code = response.code
        val rawContentType = response.header("Content-Type").orEmpty()
        val shortContentType = rawContentType.substringBefore(';').trim().ifEmpty { "-" }
        val trafficKind = classifyTraffic(request, shortContentType)

        if (code >= 400) {
            val errorSnippet = if (trafficKind == TrafficKind.API_TEXT) {
                peekSanitizedErrorSnippet(response)
            } else {
                ""
            }
            val bodySuffix = if (errorSnippet.isNotEmpty()) " body=$errorSnippet" else ""
            emit(
                level = LogLevel.WARN,
                message = "<-- $code $method $sanitizedUrl (${elapsedMs}ms, ct=$shortContentType)$bodySuffix",
                throwable = null
            )
            return response
        }

        when (trafficKind) {
            TrafficKind.LIVE_STREAM_OPEN -> {
                emit(
                    level = LogLevel.INFO,
                    message = "<-- $code [STREAM] $method $sanitizedUrl (${elapsedMs}ms, ct=$shortContentType)",
                    throwable = null
                )
            }

            TrafficKind.MEDIA_SEGMENT_OR_ASSET -> {
                emit(
                    level = LogLevel.DEBUG,
                    message = "<-- $code [MEDIA] $method $sanitizedUrl (${elapsedMs}ms, ct=$shortContentType)",
                    throwable = null
                )
            }

            TrafficKind.API_TEXT -> {
                val contentLen = response.header("Content-Length")?.trim().orEmpty().ifEmpty { "-" }
                emit(
                    level = LogLevel.INFO,
                    message = "<-- $code $method $sanitizedUrl (${elapsedMs}ms, ct=$shortContentType, len=$contentLen)",
                    throwable = null
                )
            }
        }

        return response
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

    companion object {
        const val TAG = "Http"
        private const val MAX_ERROR_PEEK_BYTES = 384L

        private val STREAM_OPEN_EXTENSIONS = listOf(".flv", ".m3u8", ".mpd")
        private val SEGMENT_OR_BINARY_EXTENSIONS = listOf(
            ".ts", ".m4s", ".mp4", ".aac", ".m4a",
            ".webp", ".png", ".jpg", ".jpeg", ".gif", ".avif", ".apk", ".bin"
        )

        internal fun isCancellationOrInterrupt(call: okhttp3.Call, error: Throwable): Boolean {
            if (call.isCanceled() || Thread.currentThread().isInterrupted) return true
            val hasInterruptCause = generateSequence(error as Throwable?) { it.cause }
                .take(16)
                .any { cause ->
                    cause is InterruptedException ||
                        (cause is java.io.InterruptedIOException && cause !is java.net.SocketTimeoutException)
                }
            if (hasInterruptCause) return true
            val msgLower = error.message.orEmpty().lowercase(Locale.US)
            return "canceled" in msgLower ||
                "socket closed" in msgLower ||
                "stream was reset: cancel" in msgLower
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
    }
}
