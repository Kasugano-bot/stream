package io.github.kasuganobot.stream.core.network

import io.github.kasuganobot.stream.core.log.DiagnosticHttpInterceptor
import okhttp3.Call
import okhttp3.CipherSuite
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.TlsVersion
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

object NetworkClientFactory {
    const val DESKTOP_CHROME_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    const val MOBILE_ANDROID_UA =
        "Mozilla/5.0 (Linux; Android 17; Pixel 9 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    val apiClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .pingInterval(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .addInterceptor(DiagnosticHttpInterceptor())
            .build()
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
     * Smart Call.Factory for Media3 OkHttpDataSource & Live Stream Recorder:
     * routes *.edgesrv.com to legacyCdnStreamClient while using modern TLS everywhere else.
     */
    val streamCallFactory: Call.Factory = Call.Factory { request: Request ->
        val host = request.url.host.lowercase()
        if (host.endsWith("edgesrv.com")) {
            legacyCdnStreamClient.newCall(request)
        } else {
            apiClient.newCall(request)
        }
    }

    fun md5Hex(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format("%02x", b))
        }
        return sb.toString()
    }

    fun htmlUnescape(text: String): String = text
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")

    fun normalizeImageUrl(raw: String, widthPx: Int = 480): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val https = when {
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("http://") -> "https://" + trimmed.removePrefix("http://")
            else -> trimmed
        }
        return when {
            https.contains("hdslb.com") && !https.contains("@") -> "${https}@${widthPx}w.webp"
            else -> https
        }
    }
}
