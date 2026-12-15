package io.github.kasuganobot.stream.platform.huya

import io.github.kasuganobot.stream.core.model.StreamQuality
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.network.awaitCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * Huya 2026 anti-cutoff stream signing engine:
 * 1. Authoritative WUP TUP3 RPC (`POST https://wup.huya.com` with failover to
 *    `https://snmhuya.yst.aisee.tv/liveui/getCdnTokenInfoEx`, `liveui.getCdnTokenInfoEx`) with `HYSDK` UA.
 * 2. Matched `(ctype, t)` platform pair enforcement (`huya_pc_exe` -> `0`, `huya_webh5`/`huya_live` -> `100`,
 *    `tars_mp` -> `102`, `tars_mobile` -> `103`) and `+24h` `wsTime` extension so short 300s WUP TTLs never cut off.
 * 3. `-imgplus` Origin stream unlocking (`>= 4000` kbps rooms) and strict `&ratio=` omission for Origin / defaultBitrate.
 */
object HuyaAntiCodeSigner {
    const val WUP_URL = "https://wup.huya.com"
    const val WUP_BACKUP_URL = "https://snmhuya.yst.aisee.tv/liveui/getCdnTokenInfoEx"
    const val WUP_SERVANT = "liveui"
    const val WUP_FUNC_GET_CDN_TOKEN_EX = "getCdnTokenInfoEx"
    const val WUP_APP_ID = 66
    const val WUP_HUYA_UA = "pc_exe&7100007&official"

    const val HYSDK_UA =
        "HYSDK(Windows,30000002)_APP(pc_exe&7100007&official)_SDK(trans&2.40.0.6730)"
    const val FIREFOX_DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:123.0) Gecko/20100101 Firefox/123.0"
    const val HUYA_WEB_REFERER = "https://www.huya.com/"
    const val HUYA_WEB_ORIGIN = "https://www.huya.com"
    const val HUYA_MOBILE_REFERER = "https://m.huya.com/"
    const val HUYA_MOBILE_ORIGIN = "https://m.huya.com"

    const val WS_TIME_TTL_SECONDS = 86_400L
    const val WS_TIME_MIN_REMAINING_SECONDS = 7_200L
    const val SDK_SV_VERSION = "2401090219"
    internal const val WUP_CONNECT_TIMEOUT_MS = 3_000L
    internal const val WUP_READ_TIMEOUT_MS = 3_500L
    internal const val WUP_WRITE_TIMEOUT_MS = 3_000L
    internal const val WUP_CALL_TIMEOUT_MS = 4_000L
    private const val HIGH_BITRATE_ORIGIN_THRESHOLD = 4000

    private val OCTET_STREAM_MEDIA_TYPE = "application/octet-stream".toMediaType()
    private val requestSeq = AtomicInteger(1)
    private val fmPlaceholderRegex = Regex("""\$([0-3])""")

    private class CachedWupClient(
        val base: OkHttpClient,
        val derived: OkHttpClient
    )

    @Volatile
    private var cachedWupClient: CachedWupClient? = null

    internal fun wupClientFor(baseClient: OkHttpClient): OkHttpClient {
        val existing = cachedWupClient
        if (existing != null && existing.base === baseClient) {
            return existing.derived
        }
        val derived = baseClient.newBuilder()
            .connectTimeout(WUP_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(WUP_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(WUP_WRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(WUP_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
        cachedWupClient = CachedWupClient(base = baseClient, derived = derived)
        return derived
    }

    data class TokenResult(
        val flvToken: String,
        val expireTimeSec: Int,
        val isWupToken: Boolean,
        val playbackHeaders: Map<String, String>,
        val resolvedUid: Long = 0L,
        val fellBackToAnonymous: Boolean = false
    )

    val wupPlaybackHeaders: Map<String, String> = mapOf(
        "User-Agent" to HYSDK_UA,
        "Referer" to HUYA_WEB_REFERER,
        "Origin" to HUYA_WEB_ORIGIN
    )

    val mobileFallbackPlaybackHeaders: Map<String, String> = mapOf(
        "User-Agent" to NetworkClientFactory.DESKTOP_CHROME_UA,
        "Referer" to HUYA_WEB_REFERER,
        "Origin" to HUYA_WEB_ORIGIN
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
     * Generates a synthetic 13-digit anonymous viewer UID in `[1_460_000_000_000, 1_460_100_000_000)`.
     */
    fun generateRandomViewerUid(random: Random = Random): Long =
        1_460_000_000_000L + random.nextLong(100_000_000L)

    /**
     * Unlocks true 20M–30M H.264 Origin on high-bitrate (`>= 4000`) rooms by stripping `-imgplus`
     * when Origin (`selectedBitrate <= 0 || selectedBitrate == defaultBitrate`) is selected, while
     * preserving `-imgplus` on `< 4000` mobile-only rooms (`yourown-live` PR `#4` & `#5`).
     */
    fun resolveEffectiveStreamName(
        streamName: String,
        selectedBitrate: Int,
        defaultBitrate: Int,
        qualities: List<StreamQuality>
    ): String {
        val isOriginSelection =
            selectedBitrate <= 0 || (defaultBitrate > 0 && selectedBitrate == defaultBitrate)
        return if (
            isOriginSelection &&
            qualities.any { it.bitrate >= HIGH_BITRATE_ORIGIN_THRESHOLD } &&
            streamName.endsWith("-imgplus")
        ) {
            streamName.removeSuffix("-imgplus")
        } else {
            streamName
        }
    }

    /**
     * Enforces a strictly matched `(ctype, t)` platform pair so Huya CDN edges never reject
     * mismatched combinations like `ctype=huya_webh5&t=0`.
     */
    fun resolveMatchedPlatform(
        rawCtype: String?,
        rawT: String?,
        forcePcExe: Boolean = false
    ): Pair<String, Long> {
        if (forcePcExe) {
            return "huya_pc_exe" to 0L
        }
        val normalizedCtype = rawCtype?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val parsedT = rawT?.trim()?.toLongOrNull()

        return when (normalizedCtype) {
            "huya_pc_exe" -> "huya_pc_exe" to 0L
            "huya_webh5" -> "huya_webh5" to 100L
            "huya_live" -> "huya_live" to 100L
            "tars_mp" -> "tars_mp" to 102L
            "tars_mobile", "hysdk-m" -> "tars_mobile" to 103L
            null -> when (parsedT) {
                0L -> "huya_pc_exe" to 0L
                100L -> "huya_webh5" to 100L
                102L -> "tars_mp" to 102L
                103L -> "tars_mobile" to 103L
                else -> "huya_pc_exe" to 0L
            }
            else -> {
                if (parsedT != null && parsedT != 0L) {
                    rawCtype.trim() to parsedT
                } else {
                    "huya_pc_exe" to 0L
                }
            }
        }
    }

    /**
     * Builds the TUP3 `RequestPacket` payload for `liveui.getCdnTokenInfoEx`.
     * Keeps `lUid = 0L` when anonymous and `resolvedUid` when logged in.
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
                userId.writeLong(0, resolvedUid) // lUid (0L when anonymous; yyuid / udb_uid when logged in)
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
     * Fetches authoritative `sFlvToken` from `https://wup.huya.com` (`liveui.getCdnTokenInfoEx`),
     * failing over to [WUP_BACKUP_URL] on HTTP/network error.
     *
     * If an authenticated request (`loginUid != 0L || cleanCookie.isNotEmpty()`) fails on WUP,
     * immediately retries WUP once anonymously (`loginUid = 0L`, empty cookie) so expired cookies
     * still obtain 24h `huya_pc_exe` tokens instead of degrading to 125s-cutoff `tars_mp`.
     */
    suspend fun fetchWupFlvToken(
        httpClient: OkHttpClient,
        flvUrl: String,
        streamName: String,
        loginUid: Long = 0L,
        cookie: String = ""
    ): Result<TokenResult> = withContext(Dispatchers.IO) {
        try {
            val wupClient = wupClientFor(httpClient)
            val cleanCookie = HuyaCookieHelper.sanitizeCookieHeader(cookie)
            val resolvedUid = if (loginUid > 0L) {
                loginUid
            } else {
                HuyaCookieHelper.extractLoginUid(cleanCookie)
            }
            val primaryAttempt = tryFetchWupEndpoints(
                wupClient = wupClient,
                flvUrl = flvUrl,
                streamName = streamName,
                resolvedUid = resolvedUid,
                cleanCookie = cleanCookie
            )
            if (primaryAttempt.isSuccess) {
                return@withContext primaryAttempt
            }

            currentCoroutineContext().ensureActive()
            if (loginUid != 0L || resolvedUid != 0L || cleanCookie.isNotEmpty()) {
                val anonymousRetry = tryFetchWupEndpoints(
                    wupClient = wupClient,
                    flvUrl = flvUrl,
                    streamName = streamName,
                    resolvedUid = 0L,
                    cleanCookie = ""
                )
                if (anonymousRetry.isSuccess) {
                    return@withContext anonymousRetry.map { it.copy(fellBackToAnonymous = true) }
                }
            }

            primaryAttempt
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            currentCoroutineContext().ensureActive()
            Result.failure(t)
        }
    }

    private suspend fun tryFetchWupEndpoints(
        wupClient: OkHttpClient,
        flvUrl: String,
        streamName: String,
        resolvedUid: Long,
        cleanCookie: String
    ): Result<TokenResult> {
        val packet = encodeGetCdnTokenInfoExRequest(
            flvUrl = flvUrl,
            streamName = streamName,
            loginUid = resolvedUid,
            cookie = cleanCookie
        )
        var lastError: Throwable? = null
        for (endpointUrl in listOf(WUP_URL, WUP_BACKUP_URL)) {
            currentCoroutineContext().ensureActive()
            try {
                val result = executeWupTokenRequest(
                    wupClient = wupClient,
                    endpointUrl = endpointUrl,
                    packet = packet,
                    sanitizedCookie = cleanCookie,
                    resolvedUid = resolvedUid
                )
                return Result.success(result)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                currentCoroutineContext().ensureActive()
                lastError = t
            }
        }
        return Result.failure(lastError ?: IllegalStateException("All Huya WUP endpoints failed"))
    }

    internal suspend fun executeWupTokenRequest(
        wupClient: OkHttpClient,
        endpointUrl: String,
        packet: ByteArray,
        sanitizedCookie: String,
        resolvedUid: Long
    ): TokenResult {
        val requestBuilder = Request.Builder()
            .url(endpointUrl)
            .post(packet.toRequestBody(OCTET_STREAM_MEDIA_TYPE))
            .header("User-Agent", HYSDK_UA)
            .header("Origin", HUYA_WEB_ORIGIN)
            .header("Referer", HUYA_WEB_REFERER)
            .header("Accept", "*/*")
        if (sanitizedCookie.isNotEmpty()) {
            requestBuilder.header("Cookie", sanitizedCookie)
        }

        return wupClient.newCall(requestBuilder.build()).awaitCancellable().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("Huya WUP HTTP ${resp.code} ($endpointUrl)")
            }
            val bodyBytes = resp.body.bytes()
            if (bodyBytes.isEmpty()) {
                throw IllegalStateException("Empty Huya WUP response body ($endpointUrl)")
            }
            val (flvToken, expireSec) = decodeGetCdnTokenInfoExResponse(bodyBytes)
            TokenResult(
                flvToken = flvToken,
                expireTimeSec = expireSec,
                isWupToken = true,
                playbackHeaders = wupPlaybackHeaders,
                resolvedUid = resolvedUid
            )
        }
    }

    /**
     * Signs an anti-code query string (`sFlvToken` from WUP or web `sFlvAntiCode`) for [streamName]
     * and 64-bit [presenterUid].
     *
     * Enforces matched `(ctype, t)` pairs and extends short (<2h remaining) `wsTime` values to `+24h`.
     */
    fun buildAntiCode(
        streamName: String,
        presenterUid: Long,
        rawToken: String,
        nowMs: Long = System.currentTimeMillis(),
        randomDouble1: Double = Random.nextDouble(),
        randomDouble2: Double = Random.nextDouble(),
        forcePcExe: Boolean = false,
        extendShortWsTime: Boolean = true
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

        val (ctype, platformId) = resolveMatchedPlatform(
            rawCtype = params["ctype"],
            rawT = params["t"],
            forcePcExe = forcePcExe
        )
        val isWap = platformId == 103L

        val seqId = presenterUid + nowMs
        val secretHash = NetworkClientFactory.md5Hex("$seqId|$ctype|$platformId")

        val convertUid = rotl32By8(presenterUid)
        val calcUid = if (isWap) presenterUid else convertUid

        val fmPlain = decodeFmBase64(rawFm).trim()
        require(fmPlain.isNotEmpty()) { "Failed to decode Huya fm parameter" }

        val nowSec = nowMs / 1000L
        val existingWsTimeRaw = params["wsTime"]?.trim()?.takeIf { it.isNotEmpty() }
        val existingWsTimeEpoch = existingWsTimeRaw?.toLongOrNull(16)
        val (wsTimeEpoch, wsTime) = if (
            existingWsTimeEpoch == null ||
            (extendShortWsTime && existingWsTimeEpoch < nowSec + WS_TIME_MIN_REMAINING_SECONDS)
        ) {
            val extendedEpoch = nowSec + WS_TIME_TTL_SECONDS
            extendedEpoch to extendedEpoch.toString(16)
        } else {
            existingWsTimeEpoch to existingWsTimeRaw
        }

        val secretInput = if (
            fmPlain.contains("\$0") &&
            fmPlain.contains("\$1") &&
            fmPlain.contains("\$2") &&
            fmPlain.contains("\$3")
        ) {
            fmPlaceholderRegex.replace(fmPlain) { match ->
                when (match.groupValues[1]) {
                    "0" -> calcUid.toString()
                    "1" -> streamName
                    "2" -> secretHash
                    "3" -> wsTime
                    else -> match.value
                }
            }
        } else {
            val secretPrefix = fmPlain.substringBefore('_').trim()
            require(secretPrefix.isNotEmpty()) { "Failed to extract secretPrefix from Huya fm parameter" }
            "${secretPrefix}_${calcUid}_${streamName}_${secretHash}_${wsTime}"
        }
        val wsSecret = NetworkClientFactory.md5Hex(secretInput)

        val fs = params["fs"]?.trim()?.takeIf { it.isNotEmpty() } ?: "gctex"
        val ct = ((wsTimeEpoch.toDouble() + randomDouble1) * 1000.0).toLong()
        val uuid = (((ct % 10_000_000_000L).toDouble() + randomDouble2) * 1000.0).toLong() and 0xFFFFFFFFL

        val normalizedFm = rawFm.replace(' ', '+')
        val encodedFm = URLEncoder.encode(normalizedFm, Charsets.UTF_8.name())

        return buildString(288) {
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
            append("&sv=").append(SDK_SV_VERSION)
            append("&sdk_sid=").append(nowMs)
        }
    }

    /**
     * Fallback re-signer when WUP endpoints are unreachable: transforms web/mp `sFlvAntiCode`
     * into a matched `ctype=tars_mp&t=102` signed anti-code with fresh `+24h` `wsTime`.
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

        val freshWsTime = (nowMs / 1000L + WS_TIME_TTL_SECONDS).toString(16)
        val fs = params["fs"]?.takeIf { it.isNotBlank() } ?: "bgct"
        val syntheticToken = buildString {
            append("wsTime=").append(freshWsTime)
            append("&fm=").append(URLEncoder.encode(fm, Charsets.UTF_8.name()))
            append("&ctype=tars_mp")
            append("&fs=").append(fs)
            append("&t=102")
        }
        return buildAntiCode(
            streamName = streamName,
            presenterUid = presenterUid,
            rawToken = syntheticToken,
            nowMs = nowMs,
            randomDouble1 = randomDouble1,
            randomDouble2 = randomDouble2,
            forcePcExe = false,
            extendShortWsTime = true
        )
    }

    /**
     * Constructs the final HTTPS FLV CDN playback URL.
     *
     * CRITICAL: `&ratio=` is omitted completely whenever `bitrate <= 0` (Origin / `原画`) OR
     * `defaultBitrate > 0 && bitrate == defaultBitrate`, preventing 403/404 cutoffs and soft-transcode caps.
     */
    fun buildSignedFlvUrl(
        baseFlvUrl: String,
        streamName: String,
        signedAntiCode: String,
        bitrate: Int,
        defaultBitrate: Int = 0
    ): String {
        val httpsBase = upgradeToHttps(baseFlvUrl).trimEnd('/')
        val cleanAnti = signedAntiCode.trimStart('?', '&')
        val shouldAppendRatio = bitrate > 0 && !(defaultBitrate > 0 && bitrate == defaultBitrate)
        return buildString(httpsBase.length + streamName.length + cleanAnti.length + 36) {
            append(httpsBase)
            append('/')
            append(streamName)
            append(".flv?")
            append(cleanAnti)
            append("&codec=264")
            if (shouldAppendRatio) {
                append("&ratio=").append(bitrate)
            }
        }
    }

    /**
     * Constructs a valid HTTPS `.m3u8` HLS disaster-recovery URL from either a base `sHlsUrl`
     * (e.g. `http://tx.hls.huya.com/src`) or an already-complete `.m3u8` URL.
     */
    fun buildSignedHlsUrl(
        baseOrFullHlsUrl: String,
        streamName: String,
        signedAntiCode: String,
        bitrate: Int,
        defaultBitrate: Int = 0
    ): String {
        val httpsUrl = upgradeToHttps(baseOrFullHlsUrl).trim()
        if (httpsUrl.isEmpty()) return ""
        val pathPart = httpsUrl.substringBefore('?')
        if (pathPart.endsWith(".m3u8", ignoreCase = true)) {
            return if (!httpsUrl.contains('?') && signedAntiCode.isNotBlank()) {
                "$httpsUrl?${signedAntiCode.trimStart('?', '&')}"
            } else {
                httpsUrl
            }
        }
        if (signedAntiCode.isBlank()) return ""

        val httpsBase = httpsUrl.trimEnd('/')
        val cleanAnti = signedAntiCode.trimStart('?', '&')
        val shouldAppendRatio = bitrate > 0 && !(defaultBitrate > 0 && bitrate == defaultBitrate)
        return buildString(httpsBase.length + streamName.length + cleanAnti.length + 36) {
            append(httpsBase)
            append('/')
            append(streamName)
            append(".m3u8?")
            append(cleanAnti)
            append("&codec=264")
            if (shouldAppendRatio) {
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
     * Tie-breaker CDN priority ranking: `TX > AL > HS > HW > BD > WS > others`,
     * preferring primary CDN tags over numbered sub-nodes.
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
            lower == "bd" || lower.startsWith("bd") -> 8
            lower == "ws" || lower.startsWith("ws") -> 9
            else -> 10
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
