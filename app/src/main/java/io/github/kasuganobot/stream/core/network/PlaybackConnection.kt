package io.github.kasuganobot.stream.core.network

import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.Response
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy

/** The socket used for this response, after redirects. Never retain a request, headers or a socket. */
class PlaybackEndpoint internal constructor(
    val url: String,
    val address: InetAddress? = null,
    val port: Int? = null,
    val viaProxy: Boolean = false,
    val protocol: String = "",
    val tls: String = "",
    val responseCode: Int? = null,
    val headerTimeMs: Long? = null
) {
    // URLs may contain short-lived access parameters. Keep these out of object dumps.
    override fun toString() = "PlaybackEndpoint(protocol=$protocol, status=$responseCode)"
}

internal object PlaybackConnectionInterceptor : Interceptor {
    private class Probe(val received: (PlaybackEndpoint) -> Unit)

    fun observe(factory: Call.Factory, received: (PlaybackEndpoint) -> Unit): Call.Factory {
        val probe = Probe(received)
        return Call.Factory { request ->
            factory.newCall(request.newBuilder().tag(Probe::class.java, probe).build())
        }
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val probe = request.tag(Probe::class.java) ?: return chain.proceed(request)
        val response = chain.proceed(request)
        if (response.isSuccessful) {
            val connection = chain.connection()
            val remote = connection?.socket()?.remoteSocketAddress as? InetSocketAddress
            val proxy = connection?.route()?.proxy?.type()
            probe.received(
                PlaybackEndpoint(
                    url = response.request.url.toString(),
                    address = remote?.address,
                    port = remote?.port,
                    viaProxy = proxy != null && proxy != Proxy.Type.DIRECT,
                    protocol = response.protocol.toString(),
                    tls = response.handshake?.tlsVersion?.javaName.orEmpty(),
                    responseCode = response.code,
                    headerTimeMs = (response.receivedResponseAtMillis - response.sentRequestAtMillis)
                        .takeIf { it >= 0 }
                )
            )
        }
        return response
    }
}
