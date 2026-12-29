package io.github.kasuganobot.stream.tv

import io.github.kasuganobot.stream.core.network.IpRegion
import java.io.IOException
import java.net.InetAddress
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.util.concurrent.CancellationException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvNodeRegionsTest {
    private val peer = InetAddress.getByName("58.30.0.0")
    private val ok = """{"ret":200,"data":{"ip":"58.30.0.0","country":"中国","prov":"北京","city":"北京","isp":"移动"}}"""

    private class Fixture {
        var clock = 0L
        var request: Request? = null
        var status = 200
        var body = ""
        var calls = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            request = chain.request()
            calls++
            if (status == 0) throw IOException("offline")
            Response.Builder().request(chain.request()).message("stub").protocol(Protocol.HTTP_1_1)
                .code(status).body(body.toResponseBody()).build()
        }.build()
        val service = NodeRegionService(client) { clock }
    }

    @Test
    fun nonPublicNodesNeverReachTheNetwork() = runBlocking {
        val stub = Fixture()
        listOf(
            "0.0.0.0", "10.8.0.1", "100.64.0.1", "100.127.255.255", "127.0.0.1", "169.254.10.20",
            "172.16.1.1", "172.31.255.255", "192.0.0.1", "192.0.2.1", "192.88.99.1", "192.168.11.22",
            "198.18.0.1", "198.19.3.1", "198.51.100.1", "203.0.113.3", "224.1.2.3", "255.255.255.255",
            "::", "::1", "::ffff:10.1.2.3", "fc00::1", "fd00:aa::1", "fe80::1", "ff02::1",
            "64:ff9b::1", "2001:db8::1", "2002:c0a8:100::1", "3fff::1234"
        ).forEach {
            val addr = InetAddress.getByName(it)
            assertFalse(it, TvNodeRegions.accepts(addr))
            assertNull(stub.service.lookup(addr))
        }
        assertEquals(0, stub.calls)
        listOf("100.128.0.1", "172.32.0.1", "223.5.5.5", "2400:3200::1", "2001:4860:4860::8888")
            .forEach { assertTrue(it, TvNodeRegions.accepts(InetAddress.getByName(it))) }
    }

    @Test
    fun onlyTheSocketAddressIsSentAndRepeatedLocationLabelsAreCollapsed() = runBlocking {
        val stub = Fixture().apply { body = ok }
        assertEquals(IpRegion("中国 · 北京", "移动"), stub.service.lookup(peer))
        val request = requireNotNull(stub.request)
        assertEquals("https://ip9.com.cn/get?ip=58.30.0.0", request.url.toString())
        assertEquals("GET", request.method)
        assertNull(request.body)
        assertNull(request.header("Cookie"))
        assertNull(request.header("Authorization"))
        assertNull(request.header("Referer"))
    }

    @Test
    fun compressedIpv6EchoCanMatchTheUncompressedSocketAddress() = runBlocking {
        val stub = Fixture().apply {
            body = """{"ret":200,"data":{"ip":"2400:3200::1","country":"中国","prov":"浙江","city":"杭州"}}"""
        }
        val address = InetAddress.getByName("2400:3200:0:0:0:0:0:1")
        assertEquals(IpRegion("中国 · 浙江 · 杭州", ""), stub.service.lookup(address))
        assertEquals(address.hostAddress, stub.request?.url?.queryParameter("ip"))
    }

    @Test
    fun rejectedPayloadsAndOfflineResultsCannotBeMisidentifiedAsTheCurrentNode() = runBlocking {
        val stub = Fixture()
        listOf(
            503 to ok, 302 to ok, 0 to ok, 200 to "not JSON", 200 to ok.replace("200", "429"),
            200 to ok.replace("58.30.0.0", "223.5.5.5"), 200 to ok.replace("58.30.0.0", "example.com"),
            200 to ok.replace("58.30.0.0", ""), 200 to """{"ret":200,"data":{"ip":"58.30.0.0","isp":false}}""",
            200 to ok + " ".repeat(4096)
        ).forEach { (code, data) ->
            stub.status = code
            stub.body = data
            stub.clock += 2_000
            assertNull(stub.service.lookup(peer))
        }
        assertEquals(10, stub.calls)
    }

    @Test
    fun rapidRetriesAreBoundedAndLaterManualRetryCanSucceed() = runBlocking {
        val stub = Fixture().apply { status = 429 }
        assertNull(stub.service.lookup(peer))
        stub.clock += 500
        stub.status = 200
        stub.body = ok
        assertNull(stub.service.lookup(peer))
        assertEquals(1, stub.calls)
        stub.clock += 700
        assertEquals(IpRegion("中国 · 北京", "移动"), stub.service.lookup(peer))
        assertEquals(2, stub.calls)
    }

    @Test
    fun legacyClientUsesOnlyThePublishedIsrgRootAndKeepsHostnameChecks() {
        val system = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build()
        val legacy = legacyIp9Client(system)
        val root = requireNotNull(legacy.x509TrustManager).acceptedIssuers.single()
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(root.encoded)
            .joinToString("") { "%02x".format(it) }
        assertEquals("96bcec06264976f37460779acf28c5a7cfe8a3c0aae11a8ffcee05c0bddf08c6", fingerprint)
        assertTrue(legacy.hostnameVerifier === system.hostnameVerifier)
        assertFalse(legacy.followRedirects)
        assertFalse(legacy.followSslRedirects)
    }

    @Test
    fun legacyTrustStoreIsLazyAndOnlyUsedForCertificateHandshakeErrors() = runBlocking {
        var failure: IOException = IOException("offline")
        val system = OkHttpClient.Builder().addInterceptor { throw failure }.build()
        val fallback = Fixture().apply { body = ok }
        val legacy = lazy { fallback.client }
        var now = 0L
        val service = NodeRegionService(system, legacy) { now }
        assertNull(service.lookup(peer))
        now += 2_000
        failure = SSLPeerUnverifiedException("unexpected hostname")
        assertNull(service.lookup(peer))
        now += 2_000
        failure = SSLHandshakeException("wrong protocol")
        assertNull(service.lookup(peer))
        assertFalse(legacy.isInitialized())
        failure = SSLHandshakeException("unknown CA").apply { initCause(CertificateException()) }
        assertNull(NodeRegionService(system) { now }.lookup(peer))
        now += 2_000
        assertEquals(IpRegion("中国 · 北京", "移动"), service.lookup(peer))
        assertEquals("ip9.com.cn", fallback.request?.url?.host)
        assertEquals(1, fallback.calls)
    }

    @Test
    fun interruptedLegacyHandshakeGetsOneAttemptWithTheSameClientAndNeverReplaysHttp() = runBlocking {
        val system = OkHttpClient.Builder().addInterceptor {
            throw SSLHandshakeException("unknown CA").apply { initCause(CertificateException()) }
        }.build()
        var attempts = 0
        var now = 0L
        var failure: IOException = SSLHandshakeException("peer closed")
        val fallback = Fixture().apply { body = ok }
        val legacy = fallback.client.newBuilder().apply {
            interceptors().add(0) { chain ->
                attempts++
                if (attempts == 1 || now != 0L) throw failure
                chain.proceed(chain.request())
            }
        }.build()
        val service = NodeRegionService(system, lazy { legacy }) { now }
        assertEquals(IpRegion("中国 · 北京", "移动"), service.lookup(peer))
        assertEquals(2, attempts)
        assertEquals(1, fallback.calls)
        now += 2_000
        assertNull(service.lookup(peer))
        assertEquals(4, attempts)
        now += 2_000
        failure = SSLHandshakeException("untrusted").apply { initCause(CertificateException()) }
        assertNull(service.lookup(peer))
        assertEquals(5, attempts)
        now += 2_000
        failure = SSLPeerUnverifiedException("wrong host")
        assertNull(service.lookup(peer))
        assertEquals(6, attempts)
        now += 2_000
        failure = IOException("read failure")
        assertNull(service.lookup(peer))
        assertEquals(7, attempts)
        assertEquals(1, fallback.calls)
    }

    @Test
    fun httpFollowUpCannotReuseTheConfirmationEvenWithACopiedRequest() = runBlocking {
        val stub = Fixture().apply { status = 503 }
        // Put the production gate in front of an offline transport, then copy the
        // request as OkHttp does for a follow-up with Retry-After: 0.
        val client = stub.client.newBuilder().apply { interceptors().add(0, Ip9HttpGate) }.build()
        val service = NodeRegionService(client) { stub.clock }
        assertNull(service.lookup(peer))
        val followUp = requireNotNull(stub.request).newBuilder().build()
        val failure = runCatching { client.newCall(followUp).execute().close() }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(1, stub.calls)
        stub.clock = 2_000
        stub.status = 200
        stub.body = ok
        assertEquals(IpRegion("中国 · 北京", "移动"), service.lookup(peer))
        assertEquals(2, stub.calls)
    }

    @Test
    fun handshakeExceptionDuringTheResponseBodyMustNotReplayTheQuery() = runBlocking {
        val system = OkHttpClient.Builder().addInterceptor {
            throw SSLHandshakeException("unknown CA").apply { initCause(CertificateException()) }
        }.build()
        var attempts = 0
        val legacy = OkHttpClient.Builder().addInterceptor { chain ->
            attempts++
            val source = object : Source {
                override fun read(sink: Buffer, byteCount: Long): Long = throw SSLHandshakeException("closed")
                override fun timeout() = Timeout.NONE
                override fun close() = Unit
            }.buffer()
            val body = object : ResponseBody() {
                override fun contentType() = null
                override fun contentLength() = -1L
                override fun source() = source
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("test").body(body).build()
        }.build()
        assertNull(NodeRegionService(system, lazy { legacy }) { 0L }.lookup(peer))
        assertEquals(1, attempts)
    }

    @Test(expected = CancellationException::class)
    fun leavingThePanelDoesNotBecomeARegularLookupFailure() = runBlocking {
        val service = NodeRegionService(Call.Factory { throw CancellationException("panel closed") }) { 0L }
        service.lookup(peer)
        Unit
    }
}
