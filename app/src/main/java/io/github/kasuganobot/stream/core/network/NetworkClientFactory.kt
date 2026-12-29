package io.github.kasuganobot.stream.core.network

import android.os.Build
import io.github.kasuganobot.stream.core.log.DiagnosticHttpInterceptor
import io.github.kasuganobot.stream.core.log.PlaybackNetwork
import okhttp3.Call
import okhttp3.CipherSuite
import okhttp3.ConnectionPool
import okhttp3.ConnectionSpec
import okhttp3.Dispatcher
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.TlsVersion
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

object NetworkClientFactory {
    const val DESKTOP_CHROME_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    const val MOBILE_ANDROID_UA =
        "Mozilla/5.0 (Linux; Android 17; Pixel 9 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    val apiClient: OkHttpClient by lazy {
        val compactDispatcher = Dispatcher().apply {
            maxRequests = 16
            maxRequestsPerHost = 5
        }
        val compactPool = ConnectionPool(4, 90, TimeUnit.SECONDS)
        val (validatingSslFactory, trustManager) = IllegalTlsHostnameInterceptor.createValidatingSslConfig()
        OkHttpClient.Builder()
            .dispatcher(compactDispatcher)
            .connectionPool(compactPool)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .pingInterval(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .sslSocketFactory(validatingSslFactory, trustManager)
            .eventListenerFactory(PlaybackNetwork)
            .applyAndroid6CleartextPolicy(Build.VERSION.SDK_INT)
            .addNetworkInterceptor(PlaybackConnectionInterceptor)
            .addInterceptor(DiagnosticHttpInterceptor())
            .addInterceptor(IllegalTlsHostnameInterceptor())
            .build()
    }

    // A grid of slow covers must not occupy the API queue or displace playback connections.
    // Keep the same TLS and redaction interceptors, without counting images as media loads.
    private val images = lazy {
        apiClient.newBuilder()
            .dispatcher(Dispatcher().apply {
                maxRequests = 6
                maxRequestsPerHost = 3
            })
            .connectionPool(ConnectionPool(2, 45, TimeUnit.SECONDS))
            .eventListener(EventListener.NONE)
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
    }
    internal val imageClient: OkHttpClient by images

    internal fun trimImageConnections() {
        if (images.isInitialized()) imageClient.connectionPool.evictAll()
    }

    /**
     * Douyu edge CDN nodes (*.edgesrv.com) require legacy RSA TLS cipher suites.
     * Keep modern TLS everywhere else and use compatible RSA cipher suites only for legacy CDN hosts.
     */
    val legacyCdnStreamClient: OkHttpClient by lazy {
        val compatSpec = ConnectionSpec.Builder(ConnectionSpec.COMPATIBLE_TLS)
            .tlsVersions(TlsVersion.TLS_1_3, TlsVersion.TLS_1_2, TlsVersion.TLS_1_1, TlsVersion.TLS_1_0)
            .cipherSuites(
                CipherSuite.TLS_AES_128_GCM_SHA256,
                CipherSuite.TLS_AES_256_GCM_SHA384,
                CipherSuite.TLS_CHACHA20_POLY1305_SHA256,
                CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256,
                CipherSuite.TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256,
                CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384,
                CipherSuite.TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384,
                CipherSuite.TLS_RSA_WITH_AES_128_GCM_SHA256,
                CipherSuite.TLS_RSA_WITH_AES_256_GCM_SHA384,
                CipherSuite.TLS_RSA_WITH_AES_128_CBC_SHA,
                CipherSuite.TLS_RSA_WITH_AES_256_CBC_SHA
            )
            .build()

        apiClient.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .connectionSpecs(listOf(compatSpec, ConnectionSpec.CLEARTEXT))
            .build()
    }

    /**
     * Dedicated HTTP/1.1 client for long-lived HTTP-FLV live streams:
     * forces HTTP/1.1 with pingInterval disabled (0 ms) so CDN HTTP/2 GOAWAY frames
     * and OkHttp HTTP/2 PING timeouts never tear down multi-hour FLV streams.
     */
    val flvStreamClient: OkHttpClient by lazy {
        apiClient.newBuilder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .pingInterval(0, TimeUnit.MILLISECONDS)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Dedicated HTTP/1.1 client with legacy RSA TLS compatibility for *.edgesrv.com FLV streams.
     */
    val legacyFlvStreamClient: OkHttpClient by lazy {
        legacyCdnStreamClient.newBuilder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .pingInterval(0, TimeUnit.MILLISECONDS)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    private val HLS_OR_SEGMENT_EXTENSIONS = listOf(
        ".m3u8", ".ts", ".m4s", ".mp4", ".aac", ".m4a", ".cmfv", ".cmfa", ".key"
    )

    private val HLS_HTTP2_CDN_DOMAINS = listOf(
        "ttvnw.net",
        "live-video.net"
    )

    internal fun isFlvStreamRequest(request: Request): Boolean {
        val pathLower = request.url.encodedPath.lowercase(Locale.US)
        if (pathLower.endsWith(".flv") || pathLower.contains(".flv/")) return true
        if (pathLower.contains(".m3u8") || HLS_OR_SEGMENT_EXTENSIONS.any { pathLower.endsWith(it) }) return false
        val hostLower = request.url.host.lowercase(Locale.US)
        if (hostLower.contains("pull-hls") ||
            hostLower.contains(".hlspull.") ||
            HLS_HTTP2_CDN_DOMAINS.any { domain -> hostLower == domain || hostLower.endsWith(".$domain") }
        ) {
            return false
        }
        val acceptLower = request.header("Accept").orEmpty().lowercase(Locale.US)
        if (acceptLower.contains("mpegurl")) return false
        return true
    }

    internal fun selectStreamClient(request: Request): OkHttpClient {
        val isLegacyEdge = request.url.host.lowercase(Locale.US).endsWith("edgesrv.com")
        val isFlv = isFlvStreamRequest(request)
        return when {
            isFlv && isLegacyEdge -> legacyFlvStreamClient
            isFlv -> flvStreamClient
            isLegacyEdge -> legacyCdnStreamClient
            else -> apiClient
        }
    }

    /**
     * Smart Call.Factory for Media3 DataSources & Live Stream Recorder:
     * routes HTTP-FLV live streams to HTTP/1.1 [flvStreamClient] / [legacyFlvStreamClient],
     * while keeping [apiClient] / [legacyCdnStreamClient] for HLS (.m3u8 / .ts / .m4s) requests.
     */
    val streamCallFactory: Call.Factory = Call.Factory { request: Request ->
        selectStreamClient(request).newCall(request)
    }

    private val HEX_DIGITS = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7',
        '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'
    )

    fun bytesToHexLower(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX_DIGITS[v ushr 4]
            out[i * 2 + 1] = HEX_DIGITS[v and 0x0F]
        }
        return String(out)
    }

    fun md5Hex(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        return bytesToHexLower(digest)
    }

    fun htmlUnescape(text: String): String = text
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")

    private val HDSLB_WIDTH_WEBP_SUFFIX_REGEX = Regex("""@(\d+)w(?:_\d+h(?:_1c)?)?\.webp$""", RegexOption.IGNORE_CASE)

    fun normalizeImageUrl(raw: String?, widthPx: Int = 480): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        val targetWidth = widthPx.coerceAtLeast(64)
        val https = when {
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("http://", ignoreCase = true) -> "https://" + trimmed.substring(7)
            trimmed.startsWith("https://", ignoreCase = true) -> "https://" + trimmed.substring(8)
            else -> trimmed
        }
        if (!https.startsWith("https://")) return https
        val pathStart = https.indexOfAny(charArrayOf('/', '?', '#'), startIndex = 8)
        if (pathStart <= 8 || https[pathStart] != '/') return https
        val host = https.substring(8, pathStart).substringAfterLast('@').substringBefore(':').lowercase(Locale.US)
        val bilibili = host == "hdslb.com" || host.endsWith(".hdslb.com")
        val douyu = targetWidth <= 720 && (host == "douyucdn.cn" || host.endsWith(".douyucdn.cn"))
        if (!bilibili && !douyu) return https

        // Resize only the path. Preserve query parameters, their escaping and fragments verbatim.
        val pathEnd = https.indexOfAny(charArrayOf('?', '#'), startIndex = pathStart)
            .takeIf { it >= 0 } ?: https.length
        val path = https.substring(pathStart, pathEnd)
        if (douyu) {
            return if (path.endsWith("/dy1")) https.replaceRange(pathEnd - 4, pathEnd, "/dy2") else https
        }
        if (path.endsWith('/')) return https
        val suffix = "@${targetWidth}w.webp"
        if ('@' !in path) return https.replaceRange(pathEnd, pathEnd, suffix)
        val match = HDSLB_WIDTH_WEBP_SUFFIX_REGEX.find(path) ?: return https
        val existingWidth = match.groupValues[1].toIntOrNull() ?: return https
        return if (targetWidth < existingWidth) {
            https.replaceRange(pathStart + match.range.first, pathEnd, suffix)
        } else https
    }
}
