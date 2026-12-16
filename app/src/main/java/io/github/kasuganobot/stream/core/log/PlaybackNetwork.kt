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
import javax.net.ssl.SSLException
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.HttpUrl
import okhttp3.Response

/** Constant space even for a multi-day stream. Percentiles are upper bounds, not point estimates. */
internal class LoadTimes {
    private val bins = IntArray(limits.size + 1)
    var count = 0
        private set
    var totalMs = 0L
        private set
    var maxMs = 0L
        private set

    fun add(ms: Long) {
        if (ms < 0) return
        count++
        totalMs += ms
        maxMs = maxOf(maxMs, ms)
        val index = limits.binarySearch(ms)
        bins[if (index >= 0) index else index.inv()]++
    }

    fun p95UpperMs(): Long {
        var remaining = (count * 95L + 99L) / 100L
        for (i in bins.indices) {
            remaining -= bins[i]
            if (remaining <= 0) return minOf(maxMs, limits.getOrNull(i) ?: maxMs)
        }
        return maxMs
    }

    fun summary(): String =
        if (count == 0) "-" else "$count/${totalMs / count}/${p95UpperMs()}/$maxMs"

    private companion object {
        val limits = longArrayOf(
            10, 25, 50, 75, 100, 150, 200, 250, 300, 400, 500, 650, 800, 1000,
            1250, 1500, 2000, 2500, 3000, 4000, 5000, 6000, 8000, 10000, 15000, 30000, 60000
        )
    }
}

/** Media3 completion includes body reads. Do not treat a quick HTTP 200 as a downloaded segment. */
internal class HlsLoads {
    private val playlists = LoadTimes()
    private val media = LoadTimes()
    private var bytes = 0L
    private var timed = 0
    private var behind = 0
    private var manifestErrors = 0
    private var mediaErrors = 0
    private var canceled = 0

    fun completed(playlist: Boolean, ms: Long, size: Long, durationMs: Long) {
        if (size <= 0 || ms < 0) return
        if (playlist) {
            playlists.add(ms)
        } else {
            media.add(ms)
            bytes += size
            if (durationMs in 1..120_000L) {
                timed++
                if (ms >= durationMs) behind++
            }
        }
    }

    fun failed(playlist: Boolean) {
        if (playlist) manifestErrors++ else mediaErrors++
    }

    fun canceled() { canceled++ }

    fun summary(): String {
        val goodput = if (media.totalMs > 0) (bytes * 8 / media.totalMs).toString() else "-"
        return "listMs=${playlists.summary()} segMs=${media.summary()} segKiB=${bytes / 1024}" +
            " loadKbps=$goodput slowSeg=$behind/$timed listErr=$manifestErrors segErr=$mediaErrors loadCancel=$canceled"
    }
}

/**
 * Observe only real API / CDN calls made while a Twitch or Kick room is open. Capture the
 * destination bucket at newCall, never a URL, address or header. A late callback belongs to
 * its original room even after a quick switch. Call and Media3 load counts are separate.
 */
internal class PlaybackNetwork(private val platform: Platform) {
    internal enum class Route { API, CDN }

    private val api = Connections()
    private val cdn = Connections()

    internal fun route(url: HttpUrl): Route? {
        val host = url.host
        return when (platform) {
            Platform.TWITCH -> when {
                host == "gql.twitch.tv" -> Route.API
                host == "ttvnw.net" || host.endsWith(".ttvnw.net") -> Route.CDN
                else -> null
            }
            Platform.KICK -> when {
                (host == "kick.com" || host == "web.kick.com" || host == "api.kick.com") &&
                    url.encodedPath.startsWith("/api/") && !url.encodedPath.endsWith("thumbnail.jpeg") -> Route.API
                host == "live-video.net" || host.endsWith(".live-video.net") -> Route.CDN
                else -> null
            }
            else -> null
        }
    }

    internal fun listener(url: HttpUrl): EventListener = when (route(url)) {
        Route.API -> TimingListener(api)
        Route.CDN -> TimingListener(cdn)
        null -> EventListener.NONE
    }

    fun summary() = "api{${api.summary()}} cdn{${cdn.summary()}}"

    private class Connections {
        val dns = LoadTimes()
        val dial = LoadTimes()
        val tls = LoadTimes()
        val headers = LoadTimes()
        var failedAttempts = 0
        var noDial = 0
        var ok = 0
        var http = 0
        var lastHttp = 0
        var canceled = 0
        var timedOut = 0
        var lookup = 0
        var connect = 0
        var handshake = 0
        var other = 0

        @Synchronized
        fun summary(): String =
            "ok=$ok httpErr=$http lastHttpErr=$lastHttp cancel=$canceled timeout=$timedOut" +
                " dnsErr=$lookup connectErr=$connect tlsErr=$handshake ioErr=$other" +
                " dialFail=$failedAttempts noDial=$noDial dnsMs=${dns.summary()} dialMs=${dial.summary()}" +
                " tlsMs=${tls.summary()} headersMs=${headers.summary()}"
    }

    private class TimingListener(private val stats: Connections) : EventListener() {
        private var start = 0L
        private var dns = 0L
        private var firstDial = 0L
        private var tls = 0L
        private var code = 0
        private var headersMs = -1L
        private fun now() = System.nanoTime() / 1_000_000L

        override fun callStart(call: Call) { start = now() }
        override fun dnsStart(call: Call, domainName: String) { dns = now() }
        override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
            if (dns > 0) synchronized(stats) { stats.dns.add(now() - dns) }
        }

        override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
            if (firstDial == 0L) firstDial = now()
        }

        override fun connectFailed(
            call: Call,
            inetSocketAddress: InetSocketAddress,
            proxy: Proxy,
            protocol: okhttp3.Protocol?,
            ioe: IOException
        ) {
            synchronized(stats) { stats.failedAttempts++ }
        }

        override fun secureConnectStart(call: Call) { tls = now() }
        override fun secureConnectEnd(call: Call, handshake: Handshake?) {
            if (handshake != null && tls > 0) synchronized(stats) { stats.tls.add(now() - tls) }
        }

        override fun connectionAcquired(call: Call, connection: okhttp3.Connection) {
            synchronized(stats) {
                if (firstDial > 0) stats.dial.add(now() - firstDial) else stats.noDial++
                firstDial = 0L
            }
        }

        override fun responseHeadersEnd(call: Call, response: Response) {
            code = response.code
            headersMs = now() - start
        }

        override fun callEnd(call: Call) {
            synchronized(stats) {
                when {
                    call.isCanceled() -> stats.canceled++
                    code in 200..299 -> {
                        stats.ok++
                        stats.headers.add(headersMs)
                    }
                    else -> {
                        stats.http++
                        stats.lastHttp = code
                    }
                }
            }
        }

        override fun callFailed(call: Call, ioe: IOException) {
            synchronized(stats) {
                // OkHttp cancels the call itself when its overall deadline expires.
                when {
                    ioe is SocketTimeoutException ||
                        (ioe is InterruptedIOException && ioe.message == "timeout") -> stats.timedOut++
                    call.isCanceled() -> stats.canceled++
                    ioe is UnknownHostException -> stats.lookup++
                    ioe is SSLException -> stats.handshake++
                    ioe is ConnectException -> stats.connect++
                    else -> stats.other++
                }
            }
        }
    }

    companion object : EventListener.Factory {
        @Volatile private var current: PlaybackNetwork? = null

        fun open(platform: Platform): PlaybackNetwork? {
            val window = if (platform == Platform.TWITCH || platform == Platform.KICK) PlaybackNetwork(platform) else null
            current = window
            return window
        }

        fun close(window: PlaybackNetwork?) {
            if (current === window) current = null
        }

        override fun create(call: Call): EventListener =
            current?.listener(call.request().url) ?: EventListener.NONE
    }
}
