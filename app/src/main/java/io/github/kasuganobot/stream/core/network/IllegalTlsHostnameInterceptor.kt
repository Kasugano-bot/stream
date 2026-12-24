package io.github.kasuganobot.stream.core.network

import java.net.IDN
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.ProtocolException
import java.net.Socket
import java.security.KeyStore
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import okhttp3.Interceptor
import okhttp3.Response

/**
 * Thrown when an HTTPS request (either direct or via an HTTP redirect) targets a hostname
 * that violates RFC 952 / RFC 1123 / SNI rules (for example, underscore CDN edge hosts such as
 * `2408_871a_1101_1_8000_0_b00_10.bytefcdnrd.com`).
 *
 * Extends [ProtocolException] (an [java.io.IOException]) so OkHttp's [okhttp3.internal.http.RetryAndFollowUpInterceptor]
 * does not retry the failed call or fall back across [okhttp3.ConnectionSpec] variants, while Media3
 * and FLV renewal streams cleanly fail over to the next CDN candidate on [java.io.IOException].
 */
internal class IllegalTlsHostnameException(val hostname: String) :
    ProtocolException("Illegal TLS hostname: $hostname")

/**
 * Rejects direct HTTPS requests whose host is not a valid RFC-compliant TLS hostname or IP literal
 * before DNS lookup or TCP connection.
 *
 * Pairs with [ValidatingSslSocketFactory] so HTTP 3xx redirects to illegal HTTPS hosts are also
 * rejected cleanly before Conscrypt/JDK SNI setup.
 */
internal class IllegalTlsHostnameInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.url.isHttps && !isValidTlsHostname(request.url.host)) {
            throw IllegalTlsHostnameException(request.url.host)
        }
        return chain.proceed(request)
    }

    companion object {
        internal fun isValidTlsHostname(host: String): Boolean {
            if (host.isEmpty()) return false
            for (ch in host) {
                if (ch.isWhitespace() || ch.isISOControl()) return false
            }

            if (host.startsWith('[') || host.endsWith(']')) {
                if (!(host.startsWith('[') && host.endsWith(']')) || host.length <= 2) return false
                val unwrapped = host.substring(1, host.length - 1)
                return unwrapped.indexOf(':') >= 0 && isValidIpv6Literal(unwrapped)
            }

            if (host.indexOf(':') >= 0) {
                return isValidIpv6Literal(host)
            }

            if (host.contains("..")) return false
            val trimmed = host.trimEnd('.')
            if (trimmed.isEmpty()) return false
            if (trimmed.indexOf('_') >= 0 || trimmed.startsWith('.')) return false

            val ascii = try {
                IDN.toASCII(trimmed, IDN.USE_STD3_ASCII_RULES)
            } catch (_: IllegalArgumentException) {
                return false
            }
            if (ascii.isEmpty() || ascii.length > 253) return false

            val labels = ascii.split('.')
            for (label in labels) {
                if (label.length !in 1..63) return false
                if (label.startsWith('-') || label.endsWith('-')) return false
                for (ch in label) {
                    val validChar = (ch in 'a'..'z') ||
                        (ch in 'A'..'Z') ||
                        (ch in '0'..'9') ||
                        ch == '-'
                    if (!validChar) return false
                }
            }
            return true
        }

        internal fun createValidatingSslConfig(): Pair<SSLSocketFactory, X509TrustManager> {
            val trustManagerFactory = TrustManagerFactory.getInstance(
                TrustManagerFactory.getDefaultAlgorithm()
            )
            trustManagerFactory.init(null as KeyStore?)
            val trustManagers = trustManagerFactory.trustManagers
            val trustManager = trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
                ?: error("Unexpected default trust managers: ${trustManagers.contentToString()}")
            val sslContext = SSLContext.getInstance("TLS")
            sslContext.init(null, arrayOf<TrustManager>(trustManager), null)
            return ValidatingSslSocketFactory(sslContext.socketFactory) to trustManager
        }

        private fun isValidIpv6Literal(literal: String): Boolean {
            if (literal.isEmpty() || literal.length > 45) return false
            for (ch in literal) {
                val validChar = (ch in '0'..'9') ||
                    (ch in 'a'..'f') ||
                    (ch in 'A'..'F') ||
                    ch == ':' ||
                    ch == '.'
                if (!validChar) return false
            }

            val doubleColonIdx = literal.indexOf("::")
            if (doubleColonIdx >= 0) {
                if (literal.indexOf("::", doubleColonIdx + 2) >= 0) return false
                if (literal.contains(":::")) return false
            } else {
                if (literal.startsWith(':') || literal.endsWith(':')) return false
            }
            if (literal.startsWith(':') && !literal.startsWith("::")) return false
            if (literal.endsWith(':') && !literal.endsWith("::")) return false

            val leftGroups: List<String>
            val rightGroups: List<String>
            if (doubleColonIdx >= 0) {
                val left = literal.substring(0, doubleColonIdx)
                val right = literal.substring(doubleColonIdx + 2)
                leftGroups = if (left.isEmpty()) emptyList() else left.split(':')
                rightGroups = if (right.isEmpty()) emptyList() else right.split(':')
            } else {
                leftGroups = literal.split(':')
                rightGroups = emptyList()
            }

            val allGroups = leftGroups + rightGroups
            var totalHextets = 0
            for (i in allGroups.indices) {
                val token = allGroups[i]
                if (token.isEmpty()) return false
                if (token.indexOf('.') >= 0) {
                    if (i != allGroups.lastIndex) return false
                    if (doubleColonIdx >= 0 && rightGroups.isEmpty()) return false
                    if (!isValidIpv4Literal(token)) return false
                    totalHextets += 2
                } else {
                    if (token.length !in 1..4) return false
                    for (ch in token) {
                        val isHex = (ch in '0'..'9') || (ch in 'a'..'f') || (ch in 'A'..'F')
                        if (!isHex) return false
                    }
                    totalHextets += 1
                }
            }

            val validGroupCount = if (doubleColonIdx >= 0) {
                totalHextets < 8
            } else {
                totalHextets == 8
            }
            if (!validGroupCount) return false

            // Confirm platform parser acceptance without DNS lookup; note Java returns Inet4Address
            // for IPv4-mapped IPv6 literals such as ::ffff:192.0.2.1.
            val parsed = runCatching { InetAddress.getByName("[$literal]") }.getOrNull()
            return parsed is Inet6Address || parsed is Inet4Address
        }

        private fun isValidIpv4Literal(literal: String): Boolean {
            val octets = literal.split('.')
            if (octets.size != 4) return false
            for (octet in octets) {
                if (octet.isEmpty() || octet.length > 3) return false
                if (octet.length > 1 && octet[0] == '0') return false
                var value = 0
                for (ch in octet) {
                    if (ch !in '0'..'9') return false
                    value = value * 10 + (ch - '0')
                }
                if (value !in 0..255) return false
            }
            return true
        }
    }
}

internal fun isValidTlsHostname(host: String): Boolean =
    IllegalTlsHostnameInterceptor.isValidTlsHostname(host)

internal fun createValidatingSslConfig(): Pair<SSLSocketFactory, X509TrustManager> =
    IllegalTlsHostnameInterceptor.createValidatingSslConfig()

/**
 * Delegating [SSLSocketFactory] that rejects illegal TLS hostnames before delegating to the
 * platform [SSLSocketFactory], returning the unwrapped [javax.net.ssl.SSLSocket] directly so
 * ALPN, HTTP/2, TLS 1.3, and Conscrypt behavior remain completely intact.
 */
internal class ValidatingSslSocketFactory(
    private val delegate: SSLSocketFactory
) : SSLSocketFactory() {

    override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites

    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

    override fun createSocket(): Socket = delegate.createSocket()

    override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket {
        if (!isValidTlsHostname(host)) throw IllegalTlsHostnameException(host)
        return delegate.createSocket(s, host, port, autoClose)
    }

    override fun createSocket(host: String, port: Int): Socket {
        if (!isValidTlsHostname(host)) throw IllegalTlsHostnameException(host)
        return delegate.createSocket(host, port)
    }

    override fun createSocket(
        host: String,
        port: Int,
        localHost: InetAddress,
        localPort: Int
    ): Socket {
        if (!isValidTlsHostname(host)) throw IllegalTlsHostnameException(host)
        return delegate.createSocket(host, port, localHost, localPort)
    }

    override fun createSocket(host: InetAddress, port: Int): Socket =
        delegate.createSocket(host, port)

    override fun createSocket(
        address: InetAddress,
        port: Int,
        localAddress: InetAddress,
        localPort: Int
    ): Socket = delegate.createSocket(address, port, localAddress, localPort)
}
