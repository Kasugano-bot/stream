package io.github.kasuganobot.stream.core.log

import io.github.kasuganobot.stream.core.model.Platform
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackNetworkTest {
    private val client = OkHttpClient()
    private val api = "https://gql.twitch.tv/gql?token=do-not-share"
    private val cdn = "https://live.test.ttvnw.net/v1/segment/private.ts"
    private val kick = "https://kick.com/api/v2/channels/private"
    private fun call(url: String): Call = client.newCall(Request.Builder().url(url).build())

    @Test
    fun quantilesBoundP95AndAccumulateOverAnHourOfSegments() {
        val times = LoadTimes()
        assertEquals("-", times.summary())
        times.add(-99)
        repeat(1900) { times.add(153) }
        repeat(100) { times.add(900) }
        assertEquals("2000/190/200/900", times.summary())
        times.add(66000)
        assertEquals(1000L, times.p95UpperMs())
        assertEquals(66000L, times.maxMs)
    }

    @Test
    fun hlsSummarizesCompleteMediaDownloadsExcludingUnknownDurationsFromSlowRatio() {
        val hls = HlsLoads()
        hls.completed(true, 4831, 1200, 0)
        hls.completed(false, 1500, 1_000_000, 2000)
        hls.completed(false, 2000, 1_000_000, 2000)
        hls.completed(false, 500, 1_000_000, 0)
        hls.completed(false, 50, 0, 10)
        hls.failed(true)
        hls.failed(false)
        hls.canceled()
        val line = hls.summary()
        assertTrue(line, "listMs=1/4831/4831/4831 segMs=3/1333/2000/2000" in line)
        assertTrue("loadKbps=6000 slowSeg=1/2 listErr=1 segErr=1 loadCancel=1" in line)
    }

    @Test
    fun onlyRealApiAndStreamDomainsAreIncluded() {
        val twitch = PlaybackNetwork(Platform.TWITCH)
        val other = PlaybackNetwork(Platform.KICK)
        assertEquals(PlaybackNetwork.Route.API, twitch.route(api.toHttpUrl()))
        assertEquals(PlaybackNetwork.Route.CDN, twitch.route(cdn.toHttpUrl()))
        assertNull(twitch.route("https://notttvnw.net/live".toHttpUrl()))
        assertNull(twitch.route("https://gql.twitch.tv.example.org/".toHttpUrl()))
        assertNull(twitch.route(kick.toHttpUrl()))
        assertNull(twitch.route("https://static-cdn.jtvnw.net/cover.png".toHttpUrl()))
        assertEquals(PlaybackNetwork.Route.API, other.route(kick.toHttpUrl()))
        assertEquals(PlaybackNetwork.Route.CDN, other.route("https://a.live-video.net/playlist.m3u8".toHttpUrl()))
        assertNull(other.route("https://web.kick.com/api/v1/channels/1/thumbnail.jpeg?height=720".toHttpUrl()))
        assertNull(other.route("https://files.kick.com/images/any".toHttpUrl()))
        assertNull(other.route(api.toHttpUrl()))
    }

    @Test
    fun lateCallCompletionStaysInOriginalSessionAndAddressesNeverLeaveTheListener() {
        val first = requireNotNull(PlaybackNetwork.open(Platform.TWITCH))
        try {
            val request = call(api)
            val listener = PlaybackNetwork.create(request)
            listener.callStart(request)
            val address = InetAddress.getByAddress(byteArrayOf(10, 1, 2, 3))
            listener.dnsStart(request, "private")
            listener.dnsEnd(request, "private", listOf(address))
            listener.connectFailed(request, InetSocketAddress(address, 443), Proxy.NO_PROXY, null, IOException("private"))
            val second = requireNotNull(PlaybackNetwork.open(Platform.KICK))
            try {
                PlaybackNetwork.close(first)
                assertSame(EventListener.NONE, PlaybackNetwork.create(request))
                assertTrue(PlaybackNetwork.create(call(kick)) !== EventListener.NONE)
                listener.responseHeadersEnd(request, response(request, 200))
                listener.callEnd(request)
                val line = first.summary()
                assertTrue("api{ok=1" in line && "dialFail=1" in line && "dnsMs=1/" in line && "headersMs=1/" in line)
                assertFalse(line.contains("10.1.2.3") || line.contains("private") || line.contains("token") || line.contains("twitch"))
                assertTrue("api{ok=0" in second.summary())
            } finally {
                PlaybackNetwork.close(second)
            }
        } finally {
            PlaybackNetwork.close(first)
        }
        assertSame(EventListener.NONE, PlaybackNetwork.create(call(kick)))
        assertNull(PlaybackNetwork.open(Platform.HUYA))
    }

    @Test
    fun distinguishesHttpTransportTimeoutAndCancellationWithoutSendingAnyRequest() {
        val window = PlaybackNetwork(Platform.TWITCH)
        val req = call(cdn)
        val http = window.listener(req.request().url)
        http.callStart(req)
        http.responseHeadersEnd(req, response(req, 503))
        http.callEnd(req)
        fun fail(error: IOException, cancel: Boolean = false) {
            val call = call(cdn)
            val listener = window.listener(call.request().url)
            listener.callStart(call)
            if (cancel) call.cancel()
            listener.callFailed(call, error)
        }
        fail(SocketTimeoutException())
        fail(InterruptedIOException("timeout"), cancel = true)
        fail(IOException("Canceled"), cancel = true)
        fail(UnknownHostException())
        fail(ConnectException())
        fail(SSLHandshakeException("private"))
        fail(IOException("private"))
        val line = window.summary().substringAfter("cdn{")
        assertTrue(line, line.startsWith("ok=0 httpErr=1 lastHttpErr=503 cancel=1 timeout=2 dnsErr=1 connectErr=1 tlsErr=1 ioErr=1"))
    }

    private fun response(call: Call, code: Int) = Response.Builder()
        .request(call.request()).protocol(Protocol.HTTP_1_1).code(code).message("private").build()
}
