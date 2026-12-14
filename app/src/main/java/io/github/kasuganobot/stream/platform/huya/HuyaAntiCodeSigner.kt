package io.github.kasuganobot.stream.platform.huya

import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * Huya 2026 anti-cutoff stream signing engine:
 * 1. Authoritative WUP TUP3 RPC (`POST http://wup.huya.com`, `liveui.getCdnTokenInfoEx`) with `HYSDK` UA.
 * 2. Automatic `hysdk-m` (`t=103`) mobile web re-signing fallback if WUP is unreachable.
 * 3. 64-bit `rotl32By8`, Base64 `fm` prefix extraction, `wsSecret` MD5 signing, HTTPS upgrade,
 *    and strict omission of `&ratio=` for Origin (`原画`, `bitrate == 0`).
 */
object HuyaAntiCodeSigner {
    const val WUP_URL = "http://wup.huya.com"
    const val WUP_SERVANT = "liveui"
    const val WUP_FUNC_GET_CDN_TOKEN_EX = "getCdnTokenInfoEx"
    const val WUP_APP_ID = 66
    const val WUP_HUYA_UA = "pc_exe&7060000&official"

    const val HYSDK_UA =
        "HYSDK(Windows,30000002)_APP(pc_exe&7080000&official)_SDK(trans&2.34.0.5795)"
    const val FIREFOX_DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:123.0) Gecko/20100101 Firefox/123.0"
    const val HUYA_WEB_REFERER = "https://www.huya.com/"
    const val HUYA_WEB_ORIGIN = "https://www.huya.com"
    const val HUYA_MOBILE_REFERER = "https://m.huya.com/"
    const val HUYA_MOBILE_ORIGIN = "https://m.huya.com"

    private val OCTET_STREAM_MEDIA_TYPE = "application/octet-stream".toMediaType()
    private val requestSeq = AtomicInteger(1)

    data class TokenResult(
        val flvToken: String,
        val expireTimeSec: Int,
        val isWupToken: Boolean,
        val playbackHeaders: Map<String, String>
    )

    val wupPlaybackHeaders: Map<String, String> = mapOf(
        "User-Agent" to HYSDK_UA,
        "Referer" to HUYA_WEB_REFERER,
        "Origin" to HUYA_WEB_ORIGIN
    )

    val mobileFallbackPlaybackHeaders: Map<String, String> = mapOf(
        "User-Agent" to NetworkClientFactory.MOBILE_ANDROID_UA,
        "Referer" to HUYA_MOBILE_REFERER,
        "Origin" to HUYA_MOBILE_ORIGIN
    )

    /**
     * Rotates the lower 32 bits of [value] left by 8 bits while preserving the upper 32 bits.
     */
    fun rotl32By8(value: Long): Long {
        val low = value and 0xFFFFFFFFL
        val rotatedLow = ((low shl 8) or (low ushr 24)) and 0xFFFFFFFFL
        val high = value and 0xFFFFFFFFL.inv()
        return high or rotatedLow
    }

    /**
     * Builds the TUP3 `RequestPacket` payload for `liveui.getCdnTokenInfoEx`.
     * When [cookie] / [loginUid] are supplied, populates `HuyaUserId` (`lUid`, `sGuid`, `sCookie`)
     * so logged-in Huya users receive authenticated high-bitrate tokens.
     */
    fun encodeGetCdnTokenInfoExRequest(
        flvUrl: String,
        streamName: String,
        requestId: Int = requestSeq.getAndIncrement(),
        loginUid: Long = 0L,
        cookie: String = "",
        guid: String = ""
    ): ByteArray {
        val sanitizedCookie = HuyaCookieHelper.sanitizeCookieHeader(cookie)
        val resolvedUid = if (loginUid > 0L) {
            loginUid
        } else {
            HuyaCookieHelper.extractLoginUid(sanitizedCookie)
        }
        val resolvedGuid = guid.trim().ifEmpty {
            HuyaCookieHelper.extractGuid(sanitizedCookie)
        }
        val tReqBytes = HuyaTarsCodec.buildStructPayload(tag = 0) { req ->
            req.writeString(0, flvUrl)
            req.writeString(1, streamName)
            req.writeInt(2, 0) // iLoopTime
            req.writeStruct(3) { userId ->
                userId.writeLong(0, resolvedUid) // lUid (yyuid / udb_uid when logged in)
                userId.writeString(1, resolvedGuid) // sGuid
                userId.writeString(2, "") // sToken
                userId.writeString(3, WUP_HUYA_UA) // sHuYaUA
                userId.writeString(4, sanitizedCookie) // sCookie
                userId.writeInt(5, 0) // iTokenType
                userId.writeString(6, "") // sDeviceInfo
                userId.writeString(7, "") // sQIMEI
            }
            req.writeInt(4, WUP_APP_ID) // iAppId = 66
        }

        return HuyaTarsCodec.encodeTup3Request(
            servantName = WUP_SERVANT,
            funcName = WUP_FUNC_GET_CDN_TOKEN_EX,
            attributes = mapOf("tReq" to tReqBytes),
            requestId = requestId
        )
    }

    /**
     * Decodes `GetCdnTokenExResp` (`tag 0 = sFlvToken`, `tag 1 = iExpireTime`) from WUP response bytes.
     */
    fun decodeGetCdnTokenInfoExResponse(responseBytes: ByteArray): Pair<String, Int> {
        val decoded = HuyaTarsCodec.decodeTupPacket(responseBytes)
        if (decoded.retCode != 0) {
            throw IllegalStateException(
                "Huya WUP getCdnTokenInfoEx failed with ret=${decoded.retCode}: ${decoded.resultDesc}"
            )
        }
        val tRspBytes = decoded.attributes["tRsp"]
            ?: decoded.attributes["GetCdnTokenExResp"]
            ?: throw IllegalStateException("Huya WUP response missing tRsp attribute")

        val parsed = HuyaTarsCodec.Reader(tRspBytes).readStruct(0) { r ->
            val token = r.readString(0, "").trim()
            val expire = r.readInt(1, 0)
            token to expire
        } ?: run {
            val r = HuyaTarsCodec.Reader(tRspBytes)
            r.readString(0, "").trim() to r.readInt(1, 0)
        }

        if (parsed.first.isEmpty()) {
            throw IllegalStateException("Huya WUP getCdnTokenInfoEx returned empty sFlvToken")
        }
        return parsed
    }

    /**
     * Fetches authoritative `sFlvToken` from `http://wup.huya.com` (`liveui.getCdnTokenInfoEx`).
     */
    suspend fun fetchWupFlvToken(
        httpClient: OkHttpClient,
        flvUrl: String,
        streamName: String,
        loginUid: Long = 0L,
        cookie: String = ""
    ): Result<TokenResult> = withContext(Dispatchers.IO) {
        runCatching {
            val sanitizedCookie = HuyaCookieHelper.sanitizeCookieHeader(cookie)
            val resolvedUid = if (loginUid > 0L) {
                loginUid
            } else {
                HuyaCookieHelper.extractLoginUid(sanitizedCookie)
            }
            val packet = encodeGetCdnTokenInfoExRequest(
                flvUrl = flvUrl,
                streamName = streamName,
                loginUid = resolvedUid,
                cookie = sanitizedCookie
            )
            val requestBuilder = Request.Builder()
                .url(WUP_URL)
                .post(packet.toRequestBody(OCTET_STREAM_MEDIA_TYPE))
                .header("User-Agent", HYSDK_UA)
                .header("Origin", HUYA_MOBILE_REFERER)
                .header("Referer", HUYA_MOBILE_REFERER)
                .header("Accept", "*/*")
            if (sanitizedCookie.isNotEmpty()) {
                requestBuilder.header("Cookie", sanitizedCookie)
            }

            httpClient.newCall(requestBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("Huya WUP HTTP ${resp.code}")
                }
                val bodyBytes = resp.body.bytes()
                if (bodyBytes.isEmpty()) {
                    throw IllegalStateException("Empty Huya WUP response body")
                }
                val (flvToken, expireSec) = decodeGetCdnTokenInfoExResponse(bodyBytes)
                TokenResult(
                    flvToken = flvToken,
                    expireTimeSec = expireSec,
                    isWupToken = true,
                    playbackHeaders = wupPlaybackHeaders
                )
            }
        }
    }

    /**
     * Signs an anti-code query string (`sFlvToken` from WUP or web `sFlvAntiCode`) for [streamName]
     * and 64-bit [presenterUid].
     */
    fun buildAntiCode(
        streamName: String,
        presenterUid: Long,
        rawToken: String,
        nowMs: Long = System.currentTimeMillis(),
        randomDouble1: Double = Random.nextDouble(),
        randomDouble2: Double = Random.nextDouble()
    ): String {
        val sanitized = rawToken.replace("&amp;", "&").trim().trimStart('?', '&')
        if (sanitized.isEmpty()) {
            throw IllegalArgumentException("Empty Huya anti-code token")
        }

        val params = parseQueryParams(sanitized)
        val rawFm = params["fm"].orEmpty().trim()
        if (rawFm.isEmpty()) {
            return sanitized
        }

        val ctype = params["ctype"]?.trim()?.takeIf { it.isNotEmpty() } ?: "huya_pc_exe"
        val platformId = params["t"]?.trim()?.toLongOrNull() ?: 0L
        val isWap = platformId == 103L

        val seqId = presenterUid + nowMs
        val secretHash = NetworkClientFactory.md5Hex("$seqId|$ctype|$platformId")

        val convertUid = rotl32By8(presenterUid)
        val calcUid = if (isWap) presenterUid else convertUid

        val fmPlain = decodeFmBase64(rawFm)
        val secretPrefix = fmPlain.substringBefore('_').trim()
        require(secretPrefix.isNotEmpty()) { "Failed to extract secretPrefix from Huya fm parameter" }

        val wsTime = params["wsTime"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: ((nowMs / 1000L + 21600L).toString(16))

        val secretInput = "${secretPrefix}_${calcUid}_${streamName}_${secretHash}_${wsTime}"
        val wsSecret = NetworkClientFactory.md5Hex(secretInput)

        val fs = params["fs"]?.trim()?.takeIf { it.isNotEmpty() } ?: "gctex"
        val wsTimeEpoch = wsTime.toLongOrNull(16) ?: (nowMs / 1000L + 21600L)
        val ct = ((wsTimeEpoch.toDouble() + randomDouble1) * 1000.0).toLong()
        val uuid = (((ct % 10_000_000_000L).toDouble() + randomDouble2) * 1000.0).toLong() and 0xFFFFFFFFL

        val normalizedFm = rawFm.replace(' ', '+')
        val encodedFm = URLEncoder.encode(normalizedFm, Charsets.UTF_8.name())

        return buildString(256) {
            append("wsSecret=").append(wsSecret)
            append("&wsTime=").append(wsTime)
            append("&seqid=").append(seqId)
            append("&ctype=").append(ctype)
            append("&ver=1")
            append("&fs=").append(fs)
            append("&fm=").append(encodedFm)
            append("&t=").append(platformId)
            if (isWap) {
                append("&uid=").append(presenterUid)
                append("&uuid=").append(uuid)
            } else {
                append("&u=").append(convertUid)
            }
        }
    }

    /**
     * Fallback re-signer when `wup.huya.com` is unreachable: transforms web/mobile `sFlvAntiCode`
     * into a fresh `hysdk-m` (`t=103`) signed anti-code with updated `wsTime`.
     */
    fun buildWebFallbackAntiCode(
        streamName: String,
        presenterUid: Long,
        rawWebAntiCode: String,
        nowMs: Long = System.currentTimeMillis(),
        randomDouble1: Double = Random.nextDouble(),
        randomDouble2: Double = Random.nextDouble()
    ): String {
        val sanitized = rawWebAntiCode.replace("&amp;", "&").trim().trimStart('?', '&')
        val params = LinkedHashMap(parseQueryParams(sanitized))
        val fm = params["fm"]?.replace(' ', '+')?.trim().orEmpty()
        require(fm.isNotEmpty()) { "Web fallback sFlvAntiCode missing fm parameter" }

        val freshWsTime = (nowMs / 1000L + 21600L).toString(16)
        val fs = params["fs"]?.takeIf { it.isNotBlank() } ?: "bgct"
        val syntheticToken = buildString {
            append("wsTime=").append(freshWsTime)
            append("&fm=").append(URLEncoder.encode(fm, Charsets.UTF_8.name()))
            append("&ctype=hysdk-m")
            append("&fs=").append(fs)
            append("&t=103")
        }
        return buildAntiCode(
            streamName = streamName,
            presenterUid = presenterUid,
            rawToken = syntheticToken,
            nowMs = nowMs,
            randomDouble1 = randomDouble1,
            randomDouble2 = randomDouble2
        )
    }

    /**
     * Constructs the final HTTPS FLV CDN playback URL.
     *
     * CRITICAL: `&ratio=` is omitted completely when [bitrate] <= 0 (Origin / `原画`) and only
     * appended when [bitrate] > 0, preventing 403/404 cutoffs on Origin streams.
     */
    fun buildSignedFlvUrl(
        baseFlvUrl: String,
        streamName: String,
        signedAntiCode: String,
        bitrate: Int
    ): String {
        val httpsBase = upgradeToHttps(baseFlvUrl).trimEnd('/')
        val cleanAnti = signedAntiCode.trimStart('?', '&')
        return buildString(httpsBase.length + streamName.length + cleanAnti.length + 36) {
            append(httpsBase)
            append('/')
            append(streamName)
            append(".flv?")
            append(cleanAnti)
            append("&codec=264")
            if (bitrate > 0) {
                append("&ratio=").append(bitrate)
            }
        }
    }

    fun upgradeToHttps(url: String): String {
        val trimmed = url.trim()
        return when {
            trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.startsWith("http://", ignoreCase = true) -> "https://" + trimmed.substring(7)
            trimmed.startsWith("//") -> "https:$trimmed"
            else -> trimmed
        }
    }

    /**
     * CDN priority ranking: `TX > AL > HS > HW > others`, preferring primary CDN tags over numbered sub-nodes.
     */
    fun cdnPriority(cdnType: String): Int {
        val lower = cdnType.trim().lowercase()
        return when {
            lower == "tx" -> 0
            lower.startsWith("tx") -> 1
            lower == "al" -> 2
            lower.startsWith("al") -> 3
            lower == "hs" -> 4
            lower.startsWith("hs") -> 5
            lower == "hw" -> 6
            lower.startsWith("hw") -> 7
            else -> 8
        }
    }

    fun formatCdnLineDisplayName(indexOneBased: Int, cdnType: String): String {
        val upper = cdnType.trim().uppercase()
        val vendor = when {
            upper.startsWith("TX") -> "腾讯云"
            upper.startsWith("AL") -> "阿里云"
            upper.startsWith("HS") -> "火山引擎"
            upper.startsWith("HW") -> "华为云"
            upper.startsWith("BD") -> "百度云"
            upper.startsWith("WS") -> "网宿"
            else -> "CDN"
        }
        return "线路 $indexOneBased · $vendor $upper"
    }

    internal fun decodeFmBase64(rawFm: String): String {
        var std = rawFm.trim()
            .replace(' ', '+')
            .replace('-', '+')
            .replace('_', '/')
        val mod = std.length % 4
        if (mod != 0) {
            std += "=".repeat(4 - mod)
        }
        val decoded = Base64.getDecoder().decode(std)
        return String(decoded, Charsets.UTF_8)
    }

    internal fun parseQueryParams(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            if (pair.isBlank()) continue
            val eqIdx = pair.indexOf('=')
            if (eqIdx < 0) {
                val key = decodePercentPreservingPlus(pair)
                map.putIfAbsent(key, "")
            } else {
                val key = decodePercentPreservingPlus(pair.substring(0, eqIdx))
                val value = decodePercentPreservingPlus(pair.substring(eqIdx + 1))
                map.putIfAbsent(key, value)
            }
        }
        return map
    }

    private fun decodePercentPreservingPlus(raw: String): String {
        val safe = raw.replace("+", "%2B")
        return try {
            URLDecoder.decode(safe, Charsets.UTF_8.name())
        } catch (_: Exception) {
            raw
        }
    }
}
