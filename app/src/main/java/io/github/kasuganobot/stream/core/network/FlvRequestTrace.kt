package io.github.kasuganobot.stream.core.network

import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLKeyException
import javax.net.ssl.SSLPeerUnverifiedException

/** Local OkHttp request tag only. These counters never go on the wire. */
internal data class FlvRequestTrace(val openId: Long, val attempt: Int)

/** Stable across R8 builds. Diagnostic labels only, never used to relax TLS checks. */
internal fun transportFailureKind(error: IOException): String = when (error) {
    is IllegalTlsHostnameException -> "invalid_tls_hostname"
    is UnknownHostException -> "dns"
    is SocketTimeoutException -> "timeout"
    is NoRouteToHostException -> "no_route"
    is ConnectException -> "connect"
    is SSLPeerUnverifiedException, is SSLKeyException -> "tls_auth"
    is SSLException -> "tls"
    is SocketException -> "socket"
    is ProtocolException -> "protocol"
    is InterruptedIOException -> "interrupted"
    else -> "io"
}
