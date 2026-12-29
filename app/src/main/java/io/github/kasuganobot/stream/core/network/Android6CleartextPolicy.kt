package io.github.kasuganobot.stream.core.network

import android.os.Build
import java.net.ProtocolException
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response

/** Android 6 only understands the global cleartext flag. Android 7+ reads the XML itself. */
internal fun OkHttpClient.Builder.applyAndroid6CleartextPolicy(sdk: Int) = apply {
    if (sdk == Build.VERSION_CODES.M) {
        // Check the original request before DNS, then every HTTP exchange before writing headers.
        // OkHttp follows redirects inside the application interceptor chain.
        addInterceptor(Android6CleartextPolicy)
        addNetworkInterceptor(Android6CleartextPolicy)
    }
}

internal object Android6CleartextPolicy : Interceptor {
    // Android6CleartextPolicyTest verifies exact parity with res/xml/network_security_config.xml.
    internal val httpsOnlyDomains = setOf(
        "github.com", "githubusercontent.com", "paste.debian.net",
        "passport.bilibili.com", "api.bilibili.com", "login.douyin.com", "id.kuaishou.com",
        "udb.huya.com", "wup.huya.com", "passport.douyu.com", "twitch.tv", "kick.com"
    )
    private val subdomainSuffixes = httpsOnlyDomains.map { ".$it" }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!request.url.isHttps) {
            // HttpUrl canonicalizes case and IDNs. A fully qualified DNS name can end with a dot.
            val host = request.url.host.trimEnd('.')
            if (host in httpsOnlyDomains || subdomainSuffixes.any { host.endsWith(it) }) {
                throw ProtocolException("Cleartext HTTP is not permitted for this domain")
            }
        }
        return chain.proceed(request)
    }
}
