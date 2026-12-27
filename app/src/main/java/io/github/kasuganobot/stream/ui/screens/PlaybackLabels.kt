package io.github.kasuganobot.stream.ui.screens

import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.network.PlaybackEndpoint
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

/** Domain and line hints describe delivery. The network owning the IP is shown separately. */
internal fun cdnAttribution(url: String, platform: Platform?, lineTag: String, network: String): String {
    val host = url.toHttpUrlOrNull()?.host.orEmpty()
    fun zone(suffix: String) = host == suffix || host.endsWith(".$suffix")
    val provider = when {
        zone("live-video.net") -> "AWS IVS"
        zone("cloudfront.net") -> "Amazon CloudFront"
        zone("ttvnw.net") -> "Twitch"
        zone("akamaized.net") || zone("akamaihd.net") || zone("akamaiedge.net") -> "Akamai"
        zone("cloudflarestream.com") || zone("videodelivery.net") -> "Cloudflare Stream"
        zone("myqcloud.com") || zone("qcloudcdn.com") || zone("tencent-cloud.net") ||
            zone("smtcdns.net") -> "腾讯云"
        zone("alicdn.com") || zone("aliyuncs.com") || zone("alibabacloud.com") -> "阿里云"
        zone("volccdn.com") || zone("volces.com") -> "火山引擎"
        zone("bytefcdnrd.com") || zone("bytefcdn.com") || zone("bytecdn.com") ||
            zone("bytecdn.cn") || zone("bytecdn.net") || zone("bytedcdn.com") -> "字节跳动"
        zone("huaweicloud.com") || zone("huaweicloudcdn.com") -> "华为云"
        zone("wscdns.com") || zone("wswebcdn.com") -> "网宿"
        else -> null
    }
    if (provider != null) return "$provider · 域名"
    val tag = lineTag.trim().lowercase(Locale.ROOT)
    val line = when (platform) {
        Platform.HUYA, Platform.KUAISHOU, Platform.DOUYU -> when {
            tag.startsWith("scdn") -> "P2P"
            tag.startsWith("tx") || tag.startsWith("tct") -> "腾讯云"
            tag.startsWith("ali") || (platform == Platform.HUYA && tag.startsWith("al")) -> "阿里云"
            tag.startsWith("hs") -> "火山引擎"
            tag.startsWith("hw") -> "华为云"
            tag.startsWith("bd") -> "百度云"
            tag.startsWith("ws") -> "网宿"
            platform == Platform.KUAISHOU && tag == "ks" -> "金山云"
            else -> null
        }
        else -> null
    }
    if (line != null) return "$line · 线路标识"
    val owner = network.lowercase(Locale.ROOT)
    val cloud = when {
        "tencent" in owner || "腾讯" in owner -> "腾讯云"
        "alibaba" in owner || "aliyun" in owner || "阿里" in owner -> "阿里云"
        "bytedance" in owner || "字节跳动" in owner -> "字节跳动"
        "huawei cloud" in owner || "华为云" in owner -> "华为云"
        "amazon" in owner -> "AWS"
        "akamai" in owner -> "Akamai"
        "cloudflare" in owner -> "Cloudflare"
        "wangsu" in owner || "网宿" in owner -> "网宿"
        else -> null
    }
    if (cloud != null) return "$cloud · IP 推测"
    return when {
        zone("bilivideo.com") || zone("bilivideo.cn") -> "哔哩哔哩域名 · 云商未知"
        zone("douyincdn.com") -> "抖音域名 · 云商未知"
        else -> "未知"
    }
}

internal fun peerLabel(endpoint: PlaybackEndpoint): String {
    val host = endpoint.address?.hostAddress?.substringBefore('%') ?: return "未获取"
    val ip = if (':' in host && endpoint.port != null) "[$host]" else host
    return ip + (endpoint.port?.let { ":$it" } ?: "")
}

internal fun visibleStreamUrl(raw: String, expanded: Boolean): String {
    val url = raw.toHttpUrlOrNull() ?: return "未获取"
    val clean = url.newBuilder().username("").password("").fragment(null)
    if (expanded) return clean.build().toString()
    val origin = clean.query(null).encodedPath("/").build().toString()
    return if (url.encodedPath == "/" && url.query == null) origin else "$origin…"
}
