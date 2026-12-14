package io.github.kasuganobot.stream.core.log

import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.channels.ClosedByInterruptException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import okhttp3.Request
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
}
