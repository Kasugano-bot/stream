package io.github.kasuganobot.stream.player.diagnostics

import com.sun.net.httpserver.HttpServer
import io.github.kasuganobot.stream.core.model.StreamLine
import io.github.kasuganobot.stream.core.network.PlaybackConnectionInterceptor
import io.github.kasuganobot.stream.core.network.PlaybackEndpoint
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy

class PlaybackRoutesTest {
    private val line = StreamLine("tx", "主线路")

    @Test
    fun realRedirectAndReusedConnectionReadTheSocketOnlyForActivatedMedia() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/redirect") { exchange ->
            exchange.responseHeaders.set("Location", "/live.flv?token=example")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.createContext("/live.flv") { exchange ->
            exchange.sendResponseHeaders(200, 2)
            exchange.responseBody.use { it.write(byteArrayOf(1, 2)) }
        }
        server.start()
        val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
            .addNetworkInterceptor(PlaybackConnectionInterceptor).build()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val routes = PlaybackRoutes(7L, "$base/redirect", false, line)
            val factory = routes.observe(client)
            val url = factory.newCall(Request.Builder().url("$base/redirect").build()).execute().use {
                it.body.bytes()
                it.request.url.toString()
            }
            assertNull(routes.active.playback.address)
            routes.activate(url)
            val active = routes.active.playback
            assertEquals("$base/live.flv?token=example", active.url)
            assertEquals("127.0.0.1", active.address?.hostAddress)
            assertEquals(server.address.port, active.port)
            assertEquals(200, active.responseCode)
            assertFalse(active.viaProxy)
            assertFalse(routes.active.toString().contains("token"))
            val next = "$base/live.flv?token=next"
            factory.newCall(Request.Builder().url(next).build()).execute().use { it.body.bytes() }
            assertSame(active, routes.active.playback)
            routes.activate(next, line = StreamLine("al", "备用"))
            assertEquals("al", routes.active.line.id)
            assertEquals(active.address, routes.active.playback.address)
        } finally {
            server.stop(0)
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun hlsUsesLastSelectedMediaAlongsidePlaylistWithoutLeakingOldConnections() {
        val ip = InetAddress.getByName("192.0.2.5")
        val first = PlaybackRoutes(4, "https://example.org/index.m3u8", true, line)
        val segment = PlaybackEndpoint("https://media.example.org/live.ts", ip)
        val manifest = PlaybackEndpoint("https://example.org/low.m3u8", InetAddress.getByName("192.0.2.8"))
        first.remember(segment)
        first.activate(segment.url)
        first.remember(manifest)
        first.activate(manifest.url, playlist = true)
        assertSame(segment, first.active.media)
        assertSame(manifest, first.active.playback)
        val next = PlaybackRoutes(5, "https://example.org/other.m3u8", true, line)
        first.remember(segment)
        first.activate(segment.url)
        assertNull(next.active.media)
        next.activate(segment.url)
        assertNull(next.active.media?.address)
        assertEquals(segment.url, next.active.media?.url)
    }
}
