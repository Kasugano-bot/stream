package io.github.kasuganobot.stream.core.log

import io.github.kasuganobot.stream.core.network.FlvRequestTrace
import io.github.kasuganobot.stream.core.network.IllegalTlsHostnameException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.channels.ClosedByInterruptException
import java.security.cert.CertPathValidatorException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLKeyException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.CancellationException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DiagnosticHttpInterceptorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Suppress("UNCHECKED_CAST")
    private fun <T : Throwable> sneakyThrow(t: Throwable): Nothing = throw (t as T)

    @Test
    fun classifiesAllCancellationAndInterruptVariantsAcrossCauseAndSuppressedGraphsWithCycleGuard() {
        val logDir = tempFolder.newFolder("diag_cancel_graph")
        val logger = RollingFileLogger(logDir = logDir, asyncDiskWrites = false)

        try {
            val client = OkHttpClient.Builder()
                .addInterceptor(DiagnosticHttpInterceptor(logger = logger))
                .addInterceptor { chain ->
                    when (chain.request().url.encodedPath) {
                        "/closed-by-interrupt" -> throw IOException("Wrapper I/O").apply {
                            initCause(ClosedByInterruptException())
                        }
                        "/coroutine-cancelled-suppressed" -> {
                            val outer = IOException("Transport aborted")
                            outer.addSuppressed(CancellationException("Job was cancelled"))
                            throw outer
                        }
                        "/uk-cancelled-msg" -> throw IOException("Request CANCELLED by caller")
                        "/ssl-socket-closed" -> throw SSLException("Read error during TLS record").apply {
                            initCause(SocketException("Socket closed"))
                        }
                        "/http2-stream-reset-cancel" -> throw IOException("stream was reset: CANCEL")
                        "/interrupted-io" -> throw InterruptedIOException("thread interrupted")
                        "/cyclic-suppressed-cancel" -> {
                            val a = IOException("Outer wrapper A")
                            val b = IOException("Inner wrapper B")
                            a.initCause(b)
                            b.addSuppressed(a) // intentional cycle a -> b -> a
                            b.addSuppressed(IOException("Canceled"))
                            throw a
                        }
                        else -> sneakyThrow<RuntimeException>(InterruptedException("lockInterruptibly"))
                    }
                }
                .build()

            val paths = listOf(
                "/closed-by-interrupt",
                "/coroutine-cancelled-suppressed",
                "/uk-cancelled-msg",
                "/ssl-socket-closed",
                "/http2-stream-reset-cancel",
                "/interrupted-io",
                "/cyclic-suppressed-cancel",
                "/direct-interrupted"
            )
            for (path in paths) {
                try {
                    client.newCall(Request.Builder().url("https://cdn.example.com$path").build()).execute()
                } catch (_: Throwable) {
                }
            }

            val entries = logger.entries.value
            assertEquals(paths.size, entries.size)
            for ((idx, entry) in entries.withIndex()) {
                assertEquals("Path ${paths[idx]} must log at DEBUG", LogLevel.DEBUG, entry.level)
                assertTrue(
                    "Path ${paths[idx]} must log <-- CANCELED, got: ${entry.message}",
                    entry.message.contains("<-- CANCELED GET https://cdn.example.com${paths[idx]}")
                )
                assertFalse("Canceled log must be a single line", entry.message.contains("\n"))
            }

            // Also verify non-cancel cyclic exception graph terminates cleanly and returns false
            val cyc1 = IOException("Non-cancel A")
            val cyc2 = IOException("Non-cancel B")
            cyc1.initCause(cyc2)
            cyc2.addSuppressed(cyc1)
            assertFalse(DiagnosticHttpInterceptor.hasCancellationOrInterruptInGraph(cyc1))
        } finally {
            logger.close()
        }
    }

    @Test
    fun emitsConciseOneLineWarnForTransientOfflineTransportFailuresWithoutStackTraces() {
        val logDir = tempFolder.newFolder("diag_offline_warn")
        val logger = RollingFileLogger(logDir = logDir, asyncDiskWrites = false)

        try {
            val client = OkHttpClient.Builder()
                .addInterceptor(DiagnosticHttpInterceptor(logger = logger))
                .addInterceptor { chain ->
                    when (chain.request().url.encodedPath) {
                        "/dns" -> throw UnknownHostException("Unable to resolve host \"api.live.bilibili.com\"")
                        "/timeout" -> throw SocketTimeoutException("connect timed out")
                        "/connect" -> throw ConnectException("Failed to connect to /127.0.0.1:443")
                        "/noroute" -> throw NoRouteToHostException("No route to host")
                        "/socket" -> throw SocketException("Software caused connection abort")
                        else -> throw IOException("Route failure").apply {
                            addSuppressed(UnknownHostException("offline"))
                        }
                    }
                }
                .build()

            val cases = listOf(
                "/dns" to "UnknownHostException",
                "/timeout" to "SocketTimeoutException",
                "/connect" to "ConnectException",
                "/noroute" to "NoRouteToHostException",
                "/socket" to "SocketException",
                "/wrapped-route" to "IOException"
            )

            for ((path, _) in cases) {
                try {
                    client.newCall(
                        Request.Builder()
                            .url("https://api.live.bilibili.com$path?SESSDATA=secret_val")
                            .build()
                    ).execute()
                } catch (_: Throwable) {
                }
            }

            val entries = logger.entries.value
            assertEquals(cases.size, entries.size)
            for ((idx, pair) in cases.withIndex()) {
                val (path, expectedClass) = pair
                val entry = entries[idx]
                assertEquals("Path $path must log at WARN", LogLevel.WARN, entry.level)
                assertTrue(entry.message.contains("<-- FAILED GET https://api.live.bilibili.com$path?SESSDATA=***"))
                assertTrue(entry.message.contains(expectedClass))
                assertFalse("Must scrub credentials", entry.message.contains("secret_val"))
                assertFalse(
                    "Transient offline/transport WARN must be strictly 1-line without stack trace, got:\n${entry.message}",
                    entry.message.contains("\n")
                )
            }
        } finally {
            logger.close()
        }
    }

    @Test
    fun preservesErrorLevelWithFullStackTraceForUnexpectedSslAndNonTransientExceptions() {
        val logDir = tempFolder.newFolder("diag_error_preserved")
        val logger = RollingFileLogger(logDir = logDir, asyncDiskWrites = false)

        try {
            val client = OkHttpClient.Builder()
                .addInterceptor(DiagnosticHttpInterceptor(logger = logger))
                .addInterceptor { chain ->
                    when (chain.request().url.encodedPath) {
                        "/ssl-handshake" -> throw SSLHandshakeException("Chain validation failed").apply {
                            // Even if a SocketException is suppressed, SSLException must stay ERROR!
                            addSuppressed(SocketException("Connection reset"))
                        }
                        "/protocol" -> throw ProtocolException("Unexpected status line: ICY 200 OK")
                        else -> throw IllegalStateException("Unexpected parser bug")
                    }
                }
                .build()

            for (path in listOf("/ssl-handshake", "/protocol", "/runtime-bug")) {
                try {
                    client.newCall(Request.Builder().url("https://edge.example.com$path").build()).execute()
                } catch (_: Throwable) {
                }
            }

            val entries = logger.entries.value
            assertEquals(3, entries.size)

            assertEquals(LogLevel.ERROR, entries[0].level)
            assertTrue(entries[0].message.contains("SSLHandshakeException: Chain validation failed"))
            assertTrue("Unexpected SSLException must retain stack trace", entries[0].message.contains("\n"))

            assertEquals(LogLevel.ERROR, entries[1].level)
            assertTrue(entries[1].message.contains("ProtocolException"))
            assertTrue("Non-transient ProtocolException must retain stack trace", entries[1].message.contains("\n"))

            assertEquals(LogLevel.ERROR, entries[2].level)
            assertTrue(entries[2].message.contains("<-- ERROR GET https://edge.example.com/runtime-bug"))
            assertTrue(entries[2].message.contains("IllegalStateException: Unexpected parser bug"))
            assertTrue("Runtime bug must retain stack trace", entries[2].message.contains("\n"))
        } finally {
            logger.close()
        }
    }

    @Test
    fun throttlesSteadyStateHlsPlaylistsAndSegmentsWhileLoggingFirstErrorsSlowApiImagesFlvAnd101() {
        val logDir = tempFolder.newFolder("diag_hls_throttle")
        val logger = RollingFileLogger(logDir = logDir, ringBufferCapacity = 500, asyncDiskWrites = false)
        var nowMs = 10_000L
        var simulatedLatencyMs = 40L
        var nextStatusCode = 200

        try {
            val interceptor = DiagnosticHttpInterceptor(
                logger = logger,
                hlsSteadyStateSampleIntervalMs = 30_000L,
                monotonicClockMs = { nowMs }
            )
            val client = OkHttpClient.Builder()
                .addInterceptor(interceptor)
                .addInterceptor { chain ->
                    val req = chain.request()
                    nowMs += simulatedLatencyMs
                    val path = req.url.encodedPath
                    val ct = when {
                        path.endsWith(".m3u8") -> "application/vnd.apple.mpegurl"
                        path.endsWith(".ts") -> "video/mp2t"
                        path.contains("/segment/") -> "application/octet-stream"
                        path.endsWith(".flv") -> "video/x-flv"
                        path.endsWith(".webp") -> "image/webp"
                        path == "/ws" -> "-"
                        else -> "application/json"
                    }
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(nextStatusCode)
                        .message("Status $nextStatusCode")
                        .header("Content-Type", ct)
                        .body("ok".toResponseBody(ct.takeIf { it != "-" }?.toMediaType()))
                        .build()
                }
                .build()

            fun get(url: String) {
                client.newCall(Request.Builder().url(url).build()).execute().close()
            }

            // 1. Initial 403 on playlist must be logged AND must NOT consume the "first 2xx" slot!
            nextStatusCode = 403
            get("https://aps13.playlist.ttvnw.net/v1/playlist/master.m3u8")
            assertEquals(1, logger.entries.value.size)
            assertTrue(logger.entries.value.last().message.contains("<-- 403 GET"))

            // 2. First 2xx playlist + first 2xx segment (/segment/ + application/octet-stream) both log immediately
            nextStatusCode = 200
            get("https://aps13.playlist.ttvnw.net/v1/playlist/master.m3u8")
            get("https://edge1.cloudfront.hls.ttvnw.net/v1/segment/seg001")
            assertEquals(3, logger.entries.value.size)
            assertTrue(logger.entries.value[1].message.contains("<-- 200 [STREAM] GET"))
            assertFalse(logger.entries.value[1].message.contains("suppressed"))
            assertTrue(logger.entries.value[2].message.contains("<-- 200 [MEDIA] GET"))

            // 3. Five fast (< 1500ms) 2xx segment fetches within 30s are suppressed
            repeat(5) { idx ->
                nowMs += 300L
                get("https://edge1.cloudfront.hls.ttvnw.net/v1/segment/seg_fast_$idx.ts")
            }
            assertEquals("Fast steady-state segments within 30s must be suppressed", 3, logger.entries.value.size)

            // 4. Advance >= 30_000ms -> next fast 2xx segment logs with ", +5 similar suppressed" and resets counter!
            nowMs += 30_000L
            get("https://edge1.cloudfront.hls.ttvnw.net/v1/segment/seg_sampled.ts")
            assertEquals(4, logger.entries.value.size)
            val sampledMsg = logger.entries.value.last().message
            assertTrue(
                "Expected ', +5 similar suppressed' inside parentheses, got: $sampledMsg",
                sampledMsg.contains("ct=video/mp2t, +5 similar suppressed)")
            )

            // 5. Suppress 2 more fast segments, then trigger a slow segment (elapsedMs >= 1500ms) -> logs immediately!
            get("https://edge1.cloudfront.hls.ttvnw.net/v1/segment/seg_after_1.ts")
            get("https://edge1.cloudfront.hls.ttvnw.net/v1/segment/seg_after_2.ts")
            assertEquals(4, logger.entries.value.size)

            simulatedLatencyMs = 1_600L
            get("https://edge1.cloudfront.hls.ttvnw.net/v1/segment/seg_slow.ts")
            simulatedLatencyMs = 40L
            assertEquals(5, logger.entries.value.size)
            assertTrue(
                logger.entries.value.last().message.contains("(1600ms, ct=video/mp2t, +2 similar suppressed)")
            )

            // 6. API calls, cover images, .flv streams, and 101 WebSocket upgrades ALWAYS log 100% even within 10ms
            repeat(3) {
                get("https://api.live.bilibili.com/room/v1/Room/get_info")
                get("https://i0.hdslb.com/bfs/live/cover.webp")
                get("https://al.flv.huya.com/src/live.flv")
            }
            nextStatusCode = 101
            get("https://irc-ws.chat.twitch.tv/ws")
            nextStatusCode = 200
            assertEquals(5 + 3 * 3 + 1, logger.entries.value.size)
            assertTrue(logger.entries.value.last().message.contains("<-- 101 GET"))

            // 7. Bound tracking map strictly to <= 64 entries across 90 distinct CDN hosts
            for (hostIdx in 1..90) {
                get("https://cdn-$hostIdx.hls.ttvnw.net/live/chunk.ts")
            }
            assertTrue(
                "Tracked HLS buckets (${interceptor.trackedHlsBucketCountForTest()}) must be <= 64",
                interceptor.trackedHlsBucketCountForTest() <= DiagnosticHttpInterceptor.MAX_HLS_SAMPLE_BUCKETS
            )
            assertEquals(DiagnosticHttpInterceptor.MAX_HLS_SAMPLE_BUCKETS, interceptor.trackedHlsBucketCountForTest())
        } finally {
            logger.close()
        }
    }

    @Test
    fun flvTraceCorrelatesFallbackWithoutHeadersOrSignedSecrets() {
        RollingFileLogger(tempFolder.newFolder(), asyncDiskWrites = false).use { logger ->
            val client = OkHttpClient.Builder()
                .addInterceptor(DiagnosticHttpInterceptor(logger = logger))
                .addInterceptor { chain ->
                    val request = chain.request()
                    assertTrue(request.headers.names().isEmpty())
                    val attempt = request.tag(FlvRequestTrace::class.java)!!.attempt
                    when (attempt) {
                        1 -> throw IllegalTlsHostnameException("invalid_host.example")
                        2 -> throw SocketTimeoutException("read timed out")
                        3 -> throw IOException("Canceled")
                        else -> Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                            .code(if (attempt == 4) 503 else 200).message("response")
                            .body("".toResponseBody()).build()
                    }
                }.build()
            for (attempt in 1..5) {
                val request = Request.Builder().url("https://example.org/live.flv?sk=PrivateSession")
                    .tag(FlvRequestTrace::class.java, FlvRequestTrace(71, attempt)).build()
                try {
                    client.newCall(request).execute().close()
                } catch (e: IOException) {
                    assertTrue(attempt <= 3)
                }
            }
            val entries = logger.entries.value
            assertEquals(5, entries.size)
            entries.forEachIndexed { index, entry ->
                assertTrue(entry.message.contains("openId=71 attempt=${index + 1}"))
                assertFalse(entry.message.contains("PrivateSession"))
            }
            assertTrue(entries[0].message.contains("errorType=invalid_tls_hostname"))
            assertTrue(entries[0].message.contains("IllegalTlsHostnameException"))
            assertTrue(entries[1].message.contains("errorType=timeout"))
            assertEquals(LogLevel.DEBUG, entries[2].level)
            assertTrue(entries[3].message.contains("<-- 503"))
            assertTrue(entries[4].message.contains("<-- 200 [STREAM]"))
        }
    }

    @Test
    fun distinguishesTransientSslDisconnectsAndIllegalTlsHostnameFromSecurityCertFailures() {
        val logDir = tempFolder.newFolder("diag_ssl_classification")
        val logger = RollingFileLogger(logDir = logDir, asyncDiskWrites = false)

        try {
            val client = OkHttpClient.Builder()
                .addInterceptor(DiagnosticHttpInterceptor(logger = logger))
                .addInterceptor { chain ->
                    when (chain.request().url.encodedPath) {
                        "/ssl-conn-closed" -> throw SSLHandshakeException("connection closed")
                        "/ssl-cert-wrapped" -> throw SSLHandshakeException("connection closed").apply {
                            initCause(CertPathValidatorException("Trust anchor for certification path not found"))
                        }
                        "/ssl-peer-unverified" -> throw SSLPeerUnverifiedException("connection closed")
                        "/ssl-key-error" -> throw SSLKeyException("connection reset")
                        "/ssl-security-cause" -> throw SSLHandshakeException("connection closed").apply {
                            initCause(SecurityException("blocked by security policy"))
                        }
                        "/illegal-tls-host" -> throw IllegalTlsHostnameException(
                            "2408_871a_1101_1_8000_0_b00_10.bytefcdnrd.com"
                        )
                        else -> throw SSLException("Read error: Connection reset by peer")
                    }
                }
                .build()

            val paths = listOf(
                "/ssl-conn-closed",
                "/ssl-cert-wrapped",
                "/ssl-peer-unverified",
                "/ssl-key-error",
                "/ssl-security-cause",
                "/illegal-tls-host",
                "/ssl-conn-reset"
            )
            for (path in paths) {
                try {
                    client.newCall(Request.Builder().url("https://edge.example.com$path").build()).execute()
                } catch (_: Throwable) {
                }
            }

            val entries = logger.entries.value
            assertEquals(paths.size, entries.size)

            // 1. SSLHandshakeException("connection closed") -> single-line WARN without stacktrace
            assertEquals(LogLevel.WARN, entries[0].level)
            assertTrue(entries[0].message.contains("SSLHandshakeException: connection closed"))
            assertFalse("Transient SSL disconnect must be single-line", entries[0].message.contains("\n"))

            // 2. SSLHandshakeException("connection closed") with cause CertPathValidatorException -> ERROR with stacktrace
            assertEquals(LogLevel.ERROR, entries[1].level)
            assertTrue(entries[1].message.contains("SSLHandshakeException: connection closed"))
            assertTrue("Wrapped CertPathValidatorException must retain stacktrace", entries[1].message.contains("\n"))

            // 3. SSLPeerUnverifiedException("connection closed") -> ERROR with stacktrace
            assertEquals(LogLevel.ERROR, entries[2].level)
            assertTrue(entries[2].message.contains("SSLPeerUnverifiedException: connection closed"))
            assertTrue("SSLPeerUnverifiedException must retain stacktrace", entries[2].message.contains("\n"))

            // 4. SSLKeyException("connection reset") -> ERROR with stacktrace
            assertEquals(LogLevel.ERROR, entries[3].level)
            assertTrue(entries[3].message.contains("SSLKeyException: connection reset"))
            assertTrue("SSLKeyException must retain stacktrace", entries[3].message.contains("\n"))

            // 5. SSLHandshakeException("connection closed") wrapping SecurityException -> ERROR with stacktrace
            assertEquals(LogLevel.ERROR, entries[4].level)
            assertTrue(entries[4].message.contains("SSLHandshakeException: connection closed"))
            assertTrue("Wrapped SecurityException must retain stacktrace", entries[4].message.contains("\n"))

            // 6. IllegalTlsHostnameException -> single-line WARN without stacktrace
            assertEquals(LogLevel.WARN, entries[5].level)
            assertTrue(entries[5].message.contains("IllegalTlsHostnameException"))
            assertFalse("IllegalTlsHostnameException must be single-line", entries[5].message.contains("\n"))

            // 7. SSLException("Read error: Connection reset by peer") -> single-line WARN without stacktrace
            assertEquals(LogLevel.WARN, entries[6].level)
            assertFalse("Transient SSL reset must be single-line", entries[6].message.contains("\n"))
        } finally {
            logger.close()
        }
    }

    @Test
    fun logsZeroCopyApiBodyLengthForGzipAndChunkedWithoutReadingResponseBodySource() {
        val logDir = tempFolder.newFolder("diag_zero_copy_len")
        val logger = RollingFileLogger(logDir = logDir, asyncDiskWrites = false)
        var readAttempts = 0

        fun throwingUnreadBody(): ResponseBody = object : ResponseBody() {
            override fun contentType() = "application/json".toMediaType()
            override fun contentLength() = -1L
            override fun source(): BufferedSource = object : Source {
                override fun read(sink: Buffer, byteCount: Long): Long {
                    readAttempts += 1
                    throw AssertionError("DiagnosticHttpInterceptor must never read 2xx API response body")
                }

                override fun timeout(): Timeout = Timeout.NONE
                override fun close() = Unit
            }.buffer()
        }

        try {
            val client = OkHttpClient.Builder()
                .addInterceptor(DiagnosticHttpInterceptor(logger = logger))
                .addInterceptor { chain ->
                    val req = chain.request()
                    when (req.url.encodedPath) {
                        "/gzip-api" -> {
                            val networkResp = Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .header("Content-Type", "application/json")
                                .header("Content-Encoding", "gzip")
                                .header("Content-Length", "432")
                                .build()
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .header("Content-Type", "application/json")
                                .networkResponse(networkResp)
                                .body(throwingUnreadBody())
                                .build()
                        }

                        "/chunked-api" -> {
                            val networkResp = Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .header("Content-Type", "application/json")
                                .header("Transfer-Encoding", "chunked")
                                .build()
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .header("Content-Type", "application/json")
                                .networkResponse(networkResp)
                                .body(throwingUnreadBody())
                                .build()
                        }

                        "/direct-chunked-api" -> {
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .header("Content-Type", "application/json")
                                .header("Transfer-Encoding", "chunked")
                                .body(throwingUnreadBody())
                                .build()
                        }

                        else -> {
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .header("Content-Type", "application/json")
                                .body(throwingUnreadBody())
                                .build()
                        }
                    }
                }
                .build()

            client.newCall(Request.Builder().url("https://api.example.com/gzip-api").build()).execute().close()
            client.newCall(Request.Builder().url("https://api.example.com/chunked-api").build()).execute().close()
            client.newCall(Request.Builder().url("https://api.example.com/direct-chunked-api").build()).execute().close()
            client.newCall(Request.Builder().url("https://api.example.com/unknown-len-api").build()).execute().close()

            assertEquals("Response body source must never be read for 2xx API logging", 0, readAttempts)

            val entries = logger.entries.value
            assertEquals(4, entries.size)
            assertTrue(
                "Expected len=432B(gzip), got: ${entries[0].message}",
                entries[0].message.contains("len=432B(gzip)")
            )
            assertTrue(
                "Expected len=chunked, got: ${entries[1].message}",
                entries[1].message.contains("len=chunked")
            )
            assertTrue(
                "Expected len=chunked for direct response header, got: ${entries[2].message}",
                entries[2].message.contains("len=chunked")
            )
            assertTrue(
                "Expected len=-, got: ${entries[3].message}",
                entries[3].message.contains("len=-")
            )
        } finally {
            logger.close()
        }
    }
}
