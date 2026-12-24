package io.github.kasuganobot.stream.core.network

import io.github.kasuganobot.stream.core.log.DiagnosticHttpInterceptor
import io.github.kasuganobot.stream.core.log.LogLevel
import io.github.kasuganobot.stream.core.log.RollingFileLogger
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Call
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class IllegalTlsHostnameInterceptorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun validatesTlsHostnamesIncludingIpv4BareAndBracketedIpv6AndRejectsIllegalHosts() {
        val validHosts = listOf(
            "api.live.bilibili.com",
            "pull-flv-l11.douyincdn.com",
            "pull-flv-l11.douyincdn.com.",
            "localhost",
            "127.0.0.1",
            "192.0.2.1",
            "例え.jp",
            "2408:871a::1",
            "::1",
            "::ffff:192.0.2.1",
            "[2408:871a::1]",
            "[::1]",
            "[::ffff:192.0.2.1]"
        )
        for (host in validHosts) {
            assertTrue("Expected valid TLS hostname: $host", isValidTlsHostname(host))
        }

        val invalidHosts = listOf(
            "2408_871a_1101_1_8000_0_b00_10.bytefcdnrd.com",
            "bad_host.example.com",
            ":::",
            "2408_871a::1",
            "[:::]",
            "[2408_871a::1]",
            "2408::871a::1",
            "1:2:3",
            "192.0.2.1:80",
            "::ffff:999.0.2.1",
            "-leading.example.com",
            "trailing-.example.com",
            "sub.-bad.example.com",
            "sub.bad-.example.com",
            "double..dot.example.com",
            "example.com..",
            ".leadingdot.example.com",
            "",
            "   ",
            ".",
            "bad host.example.com",
            "bad\nhost.example.com",
            " example.com",
            "example.com\n",
            "\t[::1]",
            "fe80::1%eth0",
            "${"a".repeat(64)}.example.com",
            "${"a".repeat(63)}.${"b".repeat(63)}.${"c".repeat(63)}.${"d".repeat(63)}.com",
            "[example.com]"
        )
        for (host in invalidHosts) {
            assertFalse("Expected invalid TLS hostname to be rejected: $host", isValidTlsHostname(host))
        }
    }

    @Test
    fun rejectsDirectHttpsIllegalHostWhileAllowingPlainHttpAndDirectHttpsIpv6() {
        val downstreamCalls = AtomicInteger(0)
        val client = OkHttpClient.Builder()
            .addInterceptor(IllegalTlsHostnameInterceptor())
            .addInterceptor { chain ->
                downstreamCalls.incrementAndGet()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("ok".toResponseBody("text/plain".toMediaType()))
                    .build()
            }
            .build()

        val illegalHost = "2408_871a_1101_1_8000_0_b00_10.bytefcdnrd.com"

        // 1. Direct HTTPS illegal host fails with IllegalTlsHostnameException (both ProtocolException & IOException)
        var thrown: Throwable? = null
        try {
            client.newCall(
                Request.Builder().url("https://$illegalHost/live.flv").build()
            ).execute()
            fail("Expected IllegalTlsHostnameException for direct HTTPS illegal host")
        } catch (t: Throwable) {
            thrown = t
        }
        assertTrue("Expected IllegalTlsHostnameException, got: $thrown", thrown is IllegalTlsHostnameException)
        assertTrue("Expected ProtocolException", thrown is ProtocolException)
        assertTrue("Expected IOException", thrown is IOException)
        assertEquals(illegalHost, (thrown as IllegalTlsHostnameException).hostname)
        assertEquals("Downstream must not be invoked for rejected direct HTTPS host", 0, downstreamCalls.get())

        // 2. Plain HTTP with underscore passes
        client.newCall(
            Request.Builder().url("http://$illegalHost/live.flv").build()
        ).execute().use { resp ->
            assertEquals(200, resp.code)
        }
        assertEquals(1, downstreamCalls.get())

        // 3. Direct HTTPS IPv6 passes the interceptor (not rejected)
        client.newCall(
            Request.Builder().url("https://[2408:871a::1]/live.flv").build()
        ).execute().use { resp ->
            assertEquals(200, resp.code)
        }
        assertEquals(2, downstreamCalls.get())
    }

    @Test
    fun rejectsHttp302RedirectToIllegalHttpsHostWithProtocolExceptionAndSingleLineWarnLog() {
        val illegalHost = "2408_871a_1101_1_8000_0_b00_10.bytefcdnrd.com"
        val logDir = tempFolder.newFolder("illegal_tls_redirect")
        val logger = RollingFileLogger(logDir = logDir, asyncDiskWrites = false)
        val (validatingSslFactory, trustManager) = IllegalTlsHostnameInterceptor.createValidatingSslConfig()

        val loopback = InetAddress.getByName("127.0.0.1")
        val redirectServer = ServerSocket(0, 4, loopback).apply { soTimeout = 5_000 }
        val tlsTargetServer = ServerSocket(0, 4, loopback).apply { soTimeout = 5_000 }
        val tlsConnectAttempts = AtomicInteger(0)

        val redirectThread = Thread {
            try {
                redirectServer.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val reader = socket.getInputStream().bufferedReader()
                    while (!reader.readLine().isNullOrEmpty()) {
                        // drain request headers
                    }
                    val location = "https://$illegalHost:${tlsTargetServer.localPort}/live.flv"
                    val response = buildString {
                        append("HTTP/1.1 302 Found\r\n")
                        append("Location: $location\r\n")
                        append("Content-Length: 0\r\n")
                        append("Connection: close\r\n")
                        append("\r\n")
                    }
                    socket.getOutputStream().apply {
                        write(response.toByteArray(Charsets.US_ASCII))
                        flush()
                    }
                }
            } catch (_: IOException) {
            }
        }.apply { isDaemon = true; start() }

        val tlsTargetThread = Thread {
            while (!tlsTargetServer.isClosed) {
                try {
                    tlsTargetServer.accept().use { socket ->
                        socket.soTimeout = 1_000
                        try {
                            socket.getInputStream().read()
                        } catch (_: IOException) {
                        }
                    }
                } catch (_: IOException) {
                    break
                }
            }
        }.apply { isDaemon = true; start() }

        val client = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .dns(Dns { listOf(loopback) })
            .eventListener(object : EventListener() {
                override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                    if (inetSocketAddress.port == tlsTargetServer.localPort) {
                        tlsConnectAttempts.incrementAndGet()
                    }
                }
            })
            .followRedirects(true)
            .followSslRedirects(true)
            .sslSocketFactory(validatingSslFactory, trustManager)
            .addInterceptor(DiagnosticHttpInterceptor(logger = logger))
            .addInterceptor(IllegalTlsHostnameInterceptor())
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()

        try {
            var thrown: Throwable? = null
            try {
                client.newCall(
                    Request.Builder()
                        .url("http://127.0.0.1:${redirectServer.localPort}/live.flv")
                        .build()
                ).execute()
                fail("Expected IllegalTlsHostnameException on 302 redirect to illegal HTTPS host")
            } catch (t: Throwable) {
                thrown = t
            }

            assertNotNull(thrown)
            assertTrue("Expected IllegalTlsHostnameException, got: $thrown", thrown is IllegalTlsHostnameException)
            assertTrue("Expected IOException, got: $thrown", thrown is IOException)
            assertTrue("Expected ProtocolException, got: $thrown", thrown is ProtocolException)
            assertFalse("Must not throw IllegalArgumentException", thrown is IllegalArgumentException)
            assertEquals(illegalHost, (thrown as IllegalTlsHostnameException).hostname)
            assertEquals(
                "ProtocolException must prevent RetryAndFollowUpInterceptor retries on the same invalid host",
                1,
                tlsConnectAttempts.get()
            )

            val entries = logger.entries.value
            assertEquals(1, entries.size)
            val entry = entries.single()
            assertEquals("Redirected IllegalTlsHostnameException must log at WARN", LogLevel.WARN, entry.level)
            assertTrue(
                "Expected IllegalTlsHostnameException in log message, got: ${entry.message}",
                entry.message.contains("IllegalTlsHostnameException")
            )
            assertTrue(
                "Expected rejected hostname in log message, got: ${entry.message}",
                entry.message.contains(illegalHost)
            )
            assertFalse(
                "WARN log for IllegalTlsHostnameException must be a single line without stacktrace, got:\n${entry.message}",
                entry.message.contains("\n")
            )
        } finally {
            try {
                redirectServer.close()
            } catch (_: IOException) {
            }
            try {
                tlsTargetServer.close()
            } catch (_: IOException) {
            }
            redirectThread.join(2_000)
            tlsTargetThread.join(2_000)
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            logger.close()
        }
    }

    @Test
    fun networkClientFactoryWiresValidatingSslFactoryAndInterceptorOrderAcrossAllClients() {
        val clients = listOf(
            NetworkClientFactory.apiClient,
            NetworkClientFactory.legacyCdnStreamClient,
            NetworkClientFactory.flvStreamClient,
            NetworkClientFactory.legacyFlvStreamClient
        )
        for (client in clients) {
            assertTrue(
                "Expected ValidatingSslSocketFactory on client",
                client.sslSocketFactory is ValidatingSslSocketFactory
            )
            val diagIdx = client.interceptors.indexOfFirst { it is DiagnosticHttpInterceptor }
            val tlsIdx = client.interceptors.indexOfFirst { it is IllegalTlsHostnameInterceptor }
            assertTrue("DiagnosticHttpInterceptor must be registered", diagIdx >= 0)
            assertTrue("IllegalTlsHostnameInterceptor must be registered", tlsIdx >= 0)
            assertTrue(
                "DiagnosticHttpInterceptor must precede IllegalTlsHostnameInterceptor so rejected direct requests are logged",
                diagIdx < tlsIdx
            )
        }
    }

    @Test
    fun validatingSslSocketFactoryRejectsIllegalHostAcrossAllHostOverloads() {
        val (sslFactory, _) = IllegalTlsHostnameInterceptor.createValidatingSslConfig()
        val illegalHost = "2408_871a_1101_1_8000_0_b00_10.bytefcdnrd.com"
        val loopback = InetAddress.getByName("127.0.0.1")

        fun assertRejects(block: () -> Unit) {
            try {
                block()
                fail("Expected IllegalTlsHostnameException")
            } catch (e: IllegalTlsHostnameException) {
                assertEquals(illegalHost, e.hostname)
            }
        }

        assertRejects { sslFactory.createSocket(Socket(), illegalHost, 443, true) }
        assertRejects { sslFactory.createSocket(illegalHost, 443) }
        assertRejects { sslFactory.createSocket(illegalHost, 443, loopback, 0) }
    }
}
