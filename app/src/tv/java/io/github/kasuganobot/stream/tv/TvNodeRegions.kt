package io.github.kasuganobot.stream.tv

import android.os.Build
import android.os.SystemClock
import io.github.kasuganobot.stream.core.json.FlexJson
import io.github.kasuganobot.stream.core.network.IpRegion
import io.github.kasuganobot.stream.core.network.readUtf8Limited
import io.github.kasuganobot.stream.core.network.runCatchingCancellable
import io.github.kasuganobot.stream.core.network.useCancellable
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

// Scoped to a single user confirmation, including any TLS handshakes before its HTTP request.
private class QueryState {
    val startedHttp = AtomicBoolean()
}

// Network interceptors run after TLS but before sending headers, including on follow-ups
// such as 503 with Retry-After: 0. Both trust stores share a single authorization to send.
internal object Ip9HttpGate : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val state = request.tag(QueryState::class.java)
        if (state == null || !state.startedHttp.compareAndSet(false, true)) {
            throw IOException("IP9 requires a fresh confirmation")
        }
        return chain.proceed(request)
    }
}

/** A manual lookup of the actual media socket. No platform cookies, diagnostics, redirects or disk cache. */
internal object TvNodeRegions {
    const val PROVIDER = "IP9"

    private val service by lazy {
        val system = OkHttpClient.Builder()
            .callTimeout(6, TimeUnit.SECONDS)
            .connectTimeout(5, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .addNetworkInterceptor(Ip9HttpGate)
            .build()
        val legacy = if (Build.VERSION.SDK_INT <= 25) lazy { legacyIp9Client(system) } else null
        NodeRegionService(system, legacy, SystemClock::elapsedRealtime)
    }

    suspend fun lookup(address: InetAddress): IpRegion? = withContext(Dispatchers.IO) {
        withTimeoutOrNull(8_000) { service.lookup(address) }
    }

    // Filter the byte representation, never DNS-resolve a URL or publish a private/proxy mapping.
    fun accepts(address: InetAddress): Boolean {
        val bytes = address.address
        val a = bytes[0].toInt() and 255
        val b = bytes[1].toInt() and 255
        val c = bytes[2].toInt() and 255
        if (address is Inet6Address) {
            if (address.scopeId != 0 || address.scopedInterface != null || a !in 0x20..0x3f) return false
            val d = bytes[3].toInt() and 255
            return when {
                a == 0x20 && b == 0x01 && (c < 2 || (c == 0x0d && d == 0xb8)) -> false
                a == 0x20 && b == 0x02 -> false // 6to4
                a == 0x3f && b == 0xff && c < 16 -> false // documentation
                else -> true
            }
        }
        return when (a) {
            0, 10, 127, in 224..255 -> false
            100 -> b !in 64..127
            169 -> b != 254
            172 -> b !in 16..31
            192 -> b != 168 && !(b == 0 && (c == 0 || c == 2)) && !(b == 88 && c == 99)
            198 -> b !in 18..19 && !(b == 51 && c == 100)
            203 -> b != 0 || c != 113
            else -> true
        }
    }
}

// Android before 7.1.1 often lacks ISRG Root X1. This trust store and its connections are
// restricted to the fixed, non-redirecting IP9 client. Keep platform chain and hostname validation.
internal fun legacyIp9Client(system: OkHttpClient): OkHttpClient {
    val root = requireNotNull(TvNodeRegions::class.java.getResourceAsStream("/isrg_root_x1.der"))
        .use { CertificateFactory.getInstance("X.509").generateCertificate(it) }
    val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null, null)
        setCertificateEntry("isrg-root-x1", root)
    }
    val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
        init(store)
    }.trustManagers.filterIsInstance<X509TrustManager>().single()
    val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
    return system.newBuilder().sslSocketFactory(tls.socketFactory, trust).build()
}

internal class NodeRegionService(
    private val calls: Call.Factory,
    private val legacy: Lazy<Call.Factory>? = null,
    private val clock: () -> Long
) {
    private var lastQueryMs = -1L

    // Limit repeats across panels and channel changes, without retaining any address after dismissal.
    @Synchronized
    private fun reserve(): Boolean {
        val now = clock()
        if (lastQueryMs >= 0 && now - lastQueryMs < 1_100L) return false
        lastQueryMs = now
        return true
    }

    suspend fun lookup(address: InetAddress): IpRegion? {
        if (!TvNodeRegions.accepts(address) || !reserve()) return null
        val ip = address.hostAddress ?: return null
        val url = HttpUrl.Builder().scheme("https").host("ip9.com.cn").addPathSegment("get")
            .addQueryParameter("ip", ip).build()
        val state = QueryState()
        val request = Request.Builder().url(url).header("Accept", "application/json")
            .tag(QueryState::class.java, state).build()
        return runCatchingCancellable {
            val payload = try {
                fetch(calls, request)
            } catch (e: SSLHandshakeException) {
                // Some providers and coroutine stack recovery wrap the original handshake failure.
                if (state.startedHttp.get() || legacy == null || generateSequence<Throwable>(e) { it.cause }
                        .take(6).none { it is CertificateException }) throw e
                val client = legacy.value
                try {
                    fetch(client, request)
                } catch (failure: SSLHandshakeException) {
                    // Old Conscrypt can close the first connection mid-handshake without a
                    // nested cause. Retry once before HTTP, with identical trust and hostname
                    // checks, still inside the same 8 s deadline. Never replay a response.
                    val interruption = generateSequence<Throwable>(failure) { it.cause }.take(6)
                        .all { it is SSLHandshakeException && it.message == failure.message }
                    if (state.startedHttp.get() || !interruption) throw failure
                    delay(250)
                    fetch(client, request)
                }
            }
            if (payload == null) null else parse(payload, address, ip)
        }.getOrNull()
    }

    private suspend fun fetch(factory: Call.Factory, request: Request) =
        factory.newCall(request).useCancellable { response ->
            request.tag(QueryState::class.java)?.startedHttp?.set(true)
            if (response.code == 200) response.body.readUtf8Limited(4096, "IP9") else null
        }

    private fun parse(payload: String, address: InetAddress, ip: String): IpRegion? {
        val root = FlexJson.parseObjectOrNull(payload)
        if ((root?.get("ret") as? JsonPrimitive)?.intOrNull != 200) return null
        val data = root["data"] as? JsonObject ?: return null
        val echoed = data.field("ip")
        // Some providers return the caller's IP on invalid input. Never show that as the CDN.
        if (echoed != ip) {
            if (address !is Inet6Address || ':' !in echoed ||
                echoed.any { it != ':' && it.digitToIntOrNull(16) == null } ||
                InetAddress.getByName(echoed) != address
            ) return null
        }
        val place = listOf(data.field("country"), data.field("prov"), data.field("city"))
            .filter(String::isNotBlank).distinct().joinToString(" · ")
        val isp = data.field("isp")
        return if (place.isEmpty() && isp.isEmpty()) null else IpRegion(place, isp)
    }

    private fun JsonObject.field(key: String): String {
        val value = this[key] as? JsonPrimitive ?: return ""
        if (!value.isString) return ""
        return value.content.trim().takeIf { text ->
            text.length <= 64 && text.none { it.isISOControl() || it.category == CharCategory.FORMAT }
        }.orEmpty()
    }
}
