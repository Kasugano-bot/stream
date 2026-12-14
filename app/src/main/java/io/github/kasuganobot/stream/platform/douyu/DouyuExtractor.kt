package io.github.kasuganobot.stream.platform.douyu

import io.github.kasuganobot.stream.core.model.LiveCategory
import io.github.kasuganobot.stream.core.model.LiveCategoryGroup
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.model.StreamCandidateUrl
import io.github.kasuganobot.stream.core.model.StreamFormat
import io.github.kasuganobot.stream.core.model.StreamLine
import io.github.kasuganobot.stream.core.model.StreamQuality
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.platform.DanmakuClient
import io.github.kasuganobot.stream.core.platform.LivePlatformExtractor
import io.github.kasuganobot.stream.core.platform.PlatformAuthStore
import io.github.kasuganobot.stream.core.platform.QrLoginCapable
import io.github.kasuganobot.stream.core.platform.QrLoginSession
import io.github.kasuganobot.stream.core.platform.QrPollStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.Cookie
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToLong

class DouyuExtractor(
    private val authStore: PlatformAuthStore? = null,
    private val httpClient: OkHttpClient = NetworkClientFactory.apiClient
) : LivePlatformExtractor, QrLoginCapable {

    override val platform: Platform = Platform.DOUYU

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val deviceDid: String = DouyuCookieSanitizer.generateRandomDid()
    internal val signer: DouyuEncryptionSigner = DouyuEncryptionSigner(httpClient, json)
    private val realRoomIdCache = ConcurrentHashMap<String, String>()

    fun clearMemoryCaches() {
        realRoomIdCache.clear()
    }

    internal class DouyuH5PlayException(
        val errorCode: Int,
        val apiMessage: String,
        message: String
    ) : IOException(message)

    override suspend fun getPopularRooms(page: Int): Result<List<LiveRoom>> = runCatchingSuspend {
        val safePage = page.coerceAtLeast(1)
        val url = "https://www.douyu.com/japi/weblist/apinc/allpage/6/$safePage"
        val root = executeGetJson(
            url = url,
            referer = "https://www.douyu.com/"
        )
        val status = root.intField("error") ?: root.intField("code") ?: 0
        if (status != 0) {
            throw IOException("Douyu popular rooms error=$status msg=${root.stringField("msg")}")
        }
        val rl = root.objectField("data")?.arrayField("rl") ?: return@runCatchingSuspend emptyList()
        buildList(rl.size) {
            for (elem in rl) {
                val obj = elem.asObjectOrNull() ?: continue
                mapDirectoryRoomItem(obj)?.let(::add)
            }
        }
    }

    override suspend fun getCategories(): Result<List<LiveCategoryGroup>> = runCatchingSuspend {
        val root = executeGetJson(
            url = "https://m.douyu.com/api/cate/list",
            referer = "https://m.douyu.com/",
            userAgent = NetworkClientFactory.MOBILE_ANDROID_UA
        )
        val code = root.intField("code") ?: root.intField("error") ?: -1
        if (code != 0) {
            throw IOException("Douyu cate/list failed with code=$code msg=${root.stringField("msg")}")
        }
        val data = root.objectField("data")
            ?: throw IOException("Douyu cate/list missing data")
        val cate1Array = data.arrayField("cate1Info")
            ?: throw IOException("Douyu cate/list missing cate1Info")
        val cate2Array = data.arrayField("cate2Info")
            ?: throw IOException("Douyu cate/list missing cate2Info")

        val groups = ArrayList<LiveCategoryGroup>(cate1Array.size)
        for (c1Elem in cate1Array) {
            val c1 = c1Elem.asObjectOrNull() ?: continue
            val cate1Id = c1.stringField("cate1Id").trim()
            if (cate1Id.isEmpty()) continue
            val cate1Name = cleanDouyuText(c1.stringField("cate1Name")).ifBlank { cate1Id }

            val seenCate2Ids = HashSet<String>()
            var hasTogetherWatch = false
            val children = ArrayList<LiveCategory>()

            for (c2Elem in cate2Array) {
                val c2 = c2Elem.asObjectOrNull() ?: continue
                if (c2.stringField("cate1Id").trim() != cate1Id) continue
                val cate2Id = c2.stringField("cate2Id").trim()
                if (cate2Id.isEmpty() || !seenCate2Ids.add(cate2Id)) continue

                val cate2Name = cleanDouyuText(c2.stringField("cate2Name")).ifBlank { cate2Id }
                if (cate2Name == "一起看") {
                    if (hasTogetherWatch) continue
                    hasTogetherWatch = true
                }
                val rawIcon = c2.stringField("icon")
                    .ifBlank { c2.stringField("pic") }
                    .ifBlank { c2.stringField("smallIcon") }

                children.add(
                    LiveCategory(
                        platform = Platform.DOUYU,
                        id = cate2Id,
                        parentId = cate1Id,
                        name = cate2Name,
                        parentName = cate1Name,
                        iconUrl = NetworkClientFactory.normalizeImageUrl(rawIcon)
                    )
                )
            }

            if (cate1Id == "2" && !hasTogetherWatch) {
                children.add(
                    LiveCategory(
                        platform = Platform.DOUYU,
                        id = "208",
                        parentId = "2",
                        name = "一起看",
                        parentName = cate1Name
                    )
                )
            }

            if (children.isNotEmpty()) {
                groups.add(
                    LiveCategoryGroup(
                        platform = Platform.DOUYU,
                        id = cate1Id,
                        name = cate1Name,
                        children = children
                    )
                )
            }
        }

        groups.sortedBy { it.id.toIntOrNull() ?: Int.MAX_VALUE }
    }

    override suspend fun getCategoryRooms(category: LiveCategory, page: Int): Result<List<LiveRoom>> =
        runCatchingSuspend {
            val cateId = category.id.trim()
            require(cateId.isNotEmpty()) { "Douyu category id must not be blank" }
            val safePage = page.coerceAtLeast(1)
            val url = "https://www.douyu.com/gapi/rkc/directory/mixList/2_${cateId}/$safePage"
            val root = executeGetJson(
                url = url,
                referer = "https://www.douyu.com/"
            )
            val code = root.intField("code") ?: root.intField("error") ?: 0
            if (code != 0) {
                throw IOException("Douyu mixList failed with code=$code msg=${root.stringField("msg")}")
            }
            val rl = root.objectField("data")?.arrayField("rl") ?: return@runCatchingSuspend emptyList()
            buildList(rl.size) {
                for (elem in rl) {
                    val obj = elem.asObjectOrNull() ?: continue
                    mapDirectoryRoomItem(obj, fallbackAreaName = category.name)?.let(::add)
                }
            }
        }

    override suspend fun searchRooms(keyword: String, page: Int): Result<List<LiveRoom>> =
        runCatchingSuspend {
            val trimmed = keyword.trim()
            if (trimmed.isEmpty()) return@runCatchingSuspend emptyList()

            val safePage = page.coerceAtLeast(1)
            val auth = currentSanitizedAuth()
            val url = "https://www.douyu.com/japi/search/api/searchShow".toHttpUrl().newBuilder()
                .addQueryParameter("kw", trimmed)
                .addQueryParameter("page", safePage.toString())
                .addQueryParameter("pageSize", "20")
                .build()
                .toString()

            val root = executeGetJson(
                url = url,
                referer = "https://www.douyu.com/search/",
                cookie = auth.cookieHeader
            )
            val error = root.intField("error") ?: root.intField("code") ?: 0
            if (error != 0) {
                throw IOException("Douyu searchShow failed with error=$error msg=${root.stringField("msg")}")
            }
            val relateShow = root.objectField("data")?.arrayField("relateShow")
                ?: return@runCatchingSuspend emptyList()

            buildList(relateShow.size) {
                for (elem in relateShow) {
                    val obj = elem.asObjectOrNull() ?: continue
                    mapSearchRoomItem(obj)?.let(::add)
                }
            }
        }

    override suspend fun getRoomDetail(roomId: String): Result<LiveRoom> = runCatchingSuspend {
        val cleanId = roomId.trim()
        require(cleanId.isNotEmpty()) { "Douyu roomId must not be blank" }

        var targetId = realRoomIdCache[cleanId] ?: cleanId
        var roomObj = fetchBetardRoomObjectOrNull(targetId)

        if (roomObj == null) {
            val resolvedVanityId = resolveVanityRealRoomId(cleanId)
            if (!resolvedVanityId.isNullOrBlank() && resolvedVanityId != targetId) {
                targetId = resolvedVanityId
                roomObj = fetchBetardRoomObjectOrNull(targetId)
            }
        }

        val room = roomObj
            ?: throw IOException("Douyu room '$cleanId' not found or invalid betard response")

        val realRoomId = room.stringField("room_id").trim().ifEmpty { targetId }
        realRoomIdCache[cleanId] = realRoomId
        realRoomIdCache[realRoomId] = realRoomId

        parseBetardRoomDetail(cleanId, realRoomId, room)
    }

    /**
     * Fast single-request stream resolution (zero N×M CDN/rate request storm):
     * 1. Reuses cached 5-minute `getEncryption` white-key descriptor (or fetches once if expired).
     * 2. Performs ONE `POST getH5PlayV1/$realRoomId` for the target `(rate, cdn)` (with 1x
     *    force-refresh encryption retry if Douyu rejects stale encryption material).
     * 3. Extracts full `multirates` -> [StreamQuality] list and `cdnsWithName` -> [StreamLine]
     *    list (sorting `scdn*` P2P nodes last) and sets `expiresAtEpochSec = now + 290`.
     * 4. Falls back to WeChat mini-program (`wxapp.douyucdn.cn`) if `getH5PlayV1` fails.
     */
    override suspend fun resolvePlayableStream(
        roomId: String,
        preferredQualityId: String?,
        preferredLineId: String?
    ): Result<PlayableStream> = runCatchingSuspend {
        val cleanInputId = roomId.trim()
        require(cleanInputId.isNotEmpty()) { "Douyu roomId must not be blank" }

        var resolvedRealRoomId = realRoomIdCache[cleanInputId] ?: cleanInputId
        val auth = currentSanitizedAuth()
        val requestedRate = normalizeRequestedRate(preferredQualityId)
        val requestedCdn = preferredLineId?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_BACKBONE_CDN

        try {
            return@runCatchingSuspend fetchSignedH5Play(
                inputRoomId = cleanInputId,
                realRoomId = resolvedRealRoomId,
                auth = auth,
                requestedRate = requestedRate,
                requestedCdn = requestedCdn,
                preferredQualityId = preferredQualityId,
                preferredLineId = preferredLineId
            )
        } catch (primaryError: Throwable) {
            if (primaryError is CancellationException) throw primaryError

            // If inputRoomId was an uncached vanity/short ID (e.g. "123"), resolve realRoomId and retry H5 once.
            if (!realRoomIdCache.containsKey(cleanInputId)) {
                val vanityRealId = resolveVanityRealRoomId(cleanInputId)
                if (!vanityRealId.isNullOrBlank() && vanityRealId != resolvedRealRoomId) {
                    resolvedRealRoomId = vanityRealId
                    realRoomIdCache[cleanInputId] = vanityRealId
                    realRoomIdCache[vanityRealId] = vanityRealId
                    try {
                        return@runCatchingSuspend fetchSignedH5Play(
                            inputRoomId = cleanInputId,
                            realRoomId = resolvedRealRoomId,
                            auth = auth,
                            requestedRate = requestedRate,
                            requestedCdn = requestedCdn,
                            preferredQualityId = preferredQualityId,
                            preferredLineId = preferredLineId
                        )
                    } catch (retryVanityError: Throwable) {
                        if (retryVanityError is CancellationException) throw retryVanityError
                    }
                }
            }

            // Fallback to WeChat mini-program stream endpoint (`wxapp.douyucdn.cn`)
            fetchWechatMiniProgramFallback(
                inputRoomId = cleanInputId,
                realRoomId = resolvedRealRoomId,
                cause = primaryError
            )
        }
    }

    override fun createDanmakuClient(room: LiveRoom): DanmakuClient {
        val targetRealRoomId = room.realRoomId.trim().ifEmpty { room.roomId.trim() }
        return DouyuDanmakuClient(
            realRoomId = targetRealRoomId,
            httpClient = httpClient
        )
    }

    // -------------------------------------------------------------------------
    // QR Code Login (`QrLoginCapable`)
    // -------------------------------------------------------------------------

    override suspend fun createQrLoginSession(): Result<QrLoginSession> = runCatchingSuspend {
        val auth = currentSanitizedAuth()
        val form = FormBody.Builder()
            .add("client_id", "1")
            .add("isMultiAccount", "0")
            .build()

        val request = Request.Builder()
            .url(QR_GENERATE_URL)
            .post(form)
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.7")
            .header("Origin", "https://passport.douyu.com")
            .header("Referer", QR_LOGIN_REFERER)
            .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
            .header("Cookie", "dy_did=${auth.did}; acf_did=${auth.did}")
            .build()

        val bodyText = executeRawText(request)
        val root = json.parseToJsonElement(bodyText).jsonObject
        val error = root.intField("error") ?: -1
        if (error != 0) {
            throw IOException("Douyu QR generate failed: error=$error msg=${root.stringField("msg")}")
        }
        val data = root.objectField("data")
            ?: throw IOException("Douyu QR generate missing data")
        val code = data.stringField("code").trim()
        val qrUrl = data.stringField("url").trim()
        if (code.isEmpty() || qrUrl.isEmpty()) {
            throw IOException("Douyu QR generate returned empty code or url")
        }

        QrLoginSession(
            platform = Platform.DOUYU,
            qrContentUrl = qrUrl,
            pollKey = "${auth.did}:$code"
        )
    }

    override suspend fun pollQrLoginSession(session: QrLoginSession): Result<QrPollStatus> =
        runCatchingSuspend {
            val rawKey = session.pollKey.trim()
            val (sessionDid, scanCode) = if (':' in rawKey) {
                val idx = rawKey.indexOf(':')
                rawKey.substring(0, idx).ifBlank { currentSanitizedAuth().did } to rawKey.substring(idx + 1)
            } else {
                currentSanitizedAuth().did to rawKey
            }
            require(scanCode.isNotBlank()) { "Douyu QR pollKey is empty" }

            val pollUrl = QR_CHECK_URL.toHttpUrl().newBuilder()
                .addQueryParameter("time", System.currentTimeMillis().toString())
                .addQueryParameter("code", scanCode)
                .build()

            val request = Request.Builder()
                .url(pollUrl)
                .get()
                .header("Accept", "application/json, text/plain, */*")
                .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.7")
                .header("Origin", "https://passport.douyu.com")
                .header("Referer", QR_LOGIN_REFERER)
                .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                .header("Cookie", "dy_did=$sessionDid; acf_did=$sessionDid")
                .build()

            val (bodyText, pollSetCookies) = withContext(Dispatchers.IO) {
                httpClient.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IOException("Douyu QR poll HTTP ${resp.code}")
                    }
                    val text = resp.body.string()
                    val cookies = Cookie.parseAll(pollUrl, resp.headers)
                    text to cookies
                }
            }

            val root = json.parseToJsonElement(bodyText).jsonObject
            when (val errCode = root.intField("error") ?: -2) {
                -2 -> QrPollStatus.WaitingScan
                1 -> QrPollStatus.ScannedWaitingConfirm
                -1 -> QrPollStatus.Expired(root.stringField("msg").ifBlank { "二维码已过期" })
                0 -> {
                    val callbackUrl = root.objectField("data")?.stringField("url")?.trim().orEmpty()
                    if (callbackUrl.isEmpty()) {
                        QrPollStatus.Error("斗鱼扫码成功但缺少登录回调地址")
                    } else {
                        completeQrLoginCallback(callbackUrl, sessionDid, pollSetCookies)
                    }
                }
                else -> QrPollStatus.Error(
                    root.stringField("msg").ifBlank { "斗鱼扫码登录异常 (code=$errCode)" }
                )
            }
        }

    private suspend fun completeQrLoginCallback(
        rawCallbackUrl: String,
        sessionDid: String,
        pollCookies: List<Cookie>
    ): QrPollStatus {
        val normalizedBase = when {
            rawCallbackUrl.startsWith("//") -> "https:$rawCallbackUrl"
            rawCallbackUrl.startsWith("http://") || rawCallbackUrl.startsWith("https://") -> rawCallbackUrl
            else -> "https://passport.douyu.com/${rawCallbackUrl.trimStart('/')}"
        }
        val sep = if ('?' in normalizedBase) "&" else "?"
        val finalUrl = "${normalizedBase}${sep}callback=appClient_json_callback&_=${System.currentTimeMillis()}"
        val parsedHttpUrl = finalUrl.toHttpUrl()

        val request = Request.Builder()
            .url(parsedHttpUrl)
            .get()
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.7")
            .header("Origin", "https://passport.douyu.com")
            .header("Referer", QR_LOGIN_REFERER)
            .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
            .header("Cookie", "dy_did=$sessionDid; acf_did=$sessionDid")
            .build()

        val (bodyText, callbackCookies) = withContext(Dispatchers.IO) {
            httpClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("Douyu login callback HTTP ${resp.code}")
                }
                val text = resp.body.string()
                text to Cookie.parseAll(parsedHttpUrl, resp.headers)
            }
        }

        val startBrace = bodyText.indexOf('{')
        val endBrace = bodyText.lastIndexOf('}')
        if (startBrace < 0 || endBrace <= startBrace) {
            return QrPollStatus.Error("斗鱼登录回调响应格式异常")
        }
        val callbackJson = json.parseToJsonElement(bodyText.substring(startBrace, endBrace + 1)).jsonObject
        val cbError = callbackJson.intField("error") ?: 0
        if (cbError != 0) {
            return QrPollStatus.Error(callbackJson.stringField("msg").ifBlank { "斗鱼登录确认失败" })
        }

        val merged = LinkedHashMap<String, String>()
        for (c in pollCookies) {
            if (c.name.isNotBlank() && c.value.isNotBlank()) merged[c.name] = c.value
        }
        for (c in callbackCookies) {
            if (c.name.isNotBlank() && c.value.isNotBlank()) merged[c.name] = c.value
        }
        merged.putIfAbsent("dy_did", sessionDid)
        merged.putIfAbsent("acf_did", sessionDid)

        val rawCombined = merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
        val sanitized = DouyuCookieSanitizer.sanitize(rawCombined, fallbackDid = sessionDid)
        if (!sanitized.hasH5Session) {
            return QrPollStatus.Error("斗鱼登录未返回完整 H5 会话 (acf_auth / acf_jwt_token)")
        }

        val userSummary = callbackJson.objectField("data")?.let { d ->
            d.stringField("nickname")
                .ifBlank { d.stringField("nickName") }
                .ifBlank { d.stringField("username") }
        }.orEmpty().ifBlank {
            DouyuCookieSanitizer.extractUserSummary(rawCombined)
        }

        signer.invalidate(sanitized.did)
        authStore?.setCookie(Platform.DOUYU, sanitized.cookieHeader)
        return QrPollStatus.Success(cookie = sanitized.cookieHeader, userSummary = userSummary)
    }

    // -------------------------------------------------------------------------
    // Internal H5 Stream Resolution & WeChat Mini-Program Fallback
    // -------------------------------------------------------------------------

    internal suspend fun fetchSignedH5Play(
        inputRoomId: String,
        realRoomId: String,
        auth: SanitizedDouyuAuth,
        requestedRate: String,
        requestedCdn: String,
        preferredQualityId: String?,
        preferredLineId: String?
    ): PlayableStream {
        var effectiveAuth = auth
        val initialStream = try {
            requestH5PlayOnceWithRetry(
                inputRoomId = inputRoomId,
                realRoomId = realRoomId,
                auth = effectiveAuth,
                requestedRate = requestedRate,
                requestedCdn = requestedCdn,
                preferredQualityId = preferredQualityId,
                preferredLineId = preferredLineId
            )
        } catch (authError: Throwable) {
            if (authError is CancellationException) throw authError
            val errCode = (authError as? DouyuH5PlayException)?.errorCode
            if (effectiveAuth.hasH5Session && errCode !in NON_RETRYABLE_H5_CODES) {
                val guestAuth = DouyuCookieSanitizer.sanitize(
                    rawCookie = null,
                    fallbackDid = effectiveAuth.did
                )
                effectiveAuth = guestAuth
                requestH5PlayOnceWithRetry(
                    inputRoomId = inputRoomId,
                    realRoomId = realRoomId,
                    auth = guestAuth,
                    requestedRate = requestedRate,
                    requestedCdn = requestedCdn,
                    preferredQualityId = preferredQualityId,
                    preferredLineId = preferredLineId
                )
            } else {
                throw authError
            }
        }

        // If default selection landed on an scdn* P2P node while lines offers a clean cloud backbone
        // different from requestedCdn, execute 1 fast follow-up fetch on that backbone CDN.
        if (
            preferredLineId.isNullOrBlank() &&
            initialStream.currentLine.id.startsWith("scdn", ignoreCase = true)
        ) {
            val cleanBackbone = initialStream.lines.firstOrNull { line ->
                !line.id.startsWith("scdn", ignoreCase = true) &&
                    !line.id.equals(requestedCdn, ignoreCase = true)
            }
            if (cleanBackbone != null) {
                val targetRoomId = initialStream.realRoomId.ifBlank { realRoomId }
                val evictedStream = runCatchingSuspend {
                    requestH5PlayOnceWithRetry(
                        inputRoomId = inputRoomId,
                        realRoomId = targetRoomId,
                        auth = effectiveAuth,
                        requestedRate = requestedRate,
                        requestedCdn = cleanBackbone.id,
                        preferredQualityId = preferredQualityId,
                        preferredLineId = cleanBackbone.id
                    )
                }.getOrNull()
                if (evictedStream != null && !evictedStream.currentLine.id.startsWith("scdn", ignoreCase = true)) {
                    val mergedLines = if (evictedStream.lines.size >= initialStream.lines.size) {
                        evictedStream.lines
                    } else {
                        initialStream.lines
                    }
                    return evictedStream.copy(lines = mergedLines)
                }
            }
        }

        return initialStream
    }

    private suspend fun requestH5PlayOnceWithRetry(
        inputRoomId: String,
        realRoomId: String,
        auth: SanitizedDouyuAuth,
        requestedRate: String,
        requestedCdn: String,
        preferredQualityId: String?,
        preferredLineId: String?
    ): PlayableStream {
        var lastError: Throwable? = null
        for (attempt in 0 until 2) {
            val forceRefresh = attempt > 0
            try {
                val nowMs = System.currentTimeMillis()
                val signedForm = signer.signPlayRequest(
                    realRoomId = realRoomId,
                    auth = auth,
                    cdn = requestedCdn,
                    rate = requestedRate,
                    forceRefresh = forceRefresh,
                    nowMs = nowMs
                )

                val request = Request.Builder()
                    .url("https://www.douyu.com/lapi/live/getH5PlayV1/$realRoomId")
                    .post(signedForm.toFormBody())
                    .header("Accept", "application/json, text/plain, */*")
                    .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.7")
                    .header("Origin", "https://www.douyu.com")
                    .header("Referer", "https://www.douyu.com/$realRoomId")
                    .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                    .header("Cookie", auth.cookieHeader)
                    .build()

                val responseText = executeRawText(request)
                val streamCookie = if (auth.hasH5Session) auth.cookieHeader else ""
                return parseH5PlayResponse(
                    bodyText = responseText,
                    inputRoomId = inputRoomId,
                    fallbackRealRoomId = realRoomId,
                    requestedRate = requestedRate,
                    preferredQualityId = preferredQualityId,
                    preferredLineId = preferredLineId,
                    nowEpochSec = nowMs / 1000L,
                    streamCookie = streamCookie
                )
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                lastError = t
                if ((t as? DouyuH5PlayException)?.errorCode in NON_RETRYABLE_H5_CODES) {
                    break
                }
            }
        }
        throw lastError ?: IOException("Douyu getH5PlayV1 failed for room $realRoomId")
    }

    internal fun parseH5PlayResponse(
        bodyText: String,
        inputRoomId: String,
        fallbackRealRoomId: String,
        requestedRate: String,
        preferredQualityId: String?,
        preferredLineId: String?,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
        streamCookie: String = ""
    ): PlayableStream {
        val root = json.parseToJsonElement(bodyText).jsonObject
        val errCode = root.intField("error") ?: root.intField("code") ?: -1
        if (errCode != 0) {
            val msg = root.stringField("msg")
            throw DouyuH5PlayException(
                errorCode = errCode,
                apiMessage = msg,
                message = "Douyu getH5PlayV1 returned error=$errCode msg=$msg"
            )
        }
        val data = root.objectField("data")
            ?: throw IOException("Douyu getH5PlayV1 missing data payload")

        val resolvedRealRoomId = data.stringField("room_id").trim().ifEmpty { fallbackRealRoomId }
        val rawPlayUrl = extractRawPlayableUrlFromH5Data(data)
        val playUrl = applyExpirePatch(rawPlayUrl)
        val qualities = parseMultirates(data)
        val lines = parseAndSortCdns(data)

        val appliedRateStr = data.intField("rate")?.toString()
        val currentQuality = qualities.firstOrNull { appliedRateStr != null && it.id == appliedRateStr }
            ?: qualities.firstOrNull { preferredQualityId != null && it.id == preferredQualityId.trim() }
            ?: qualities.firstOrNull { it.id == requestedRate }
            ?: qualities.first()

        val rtmpCdn = data.stringField("rtmp_cdn").trim()
        val currentLine = lines.firstOrNull { rtmpCdn.isNotEmpty() && it.id.equals(rtmpCdn, ignoreCase = true) }
            ?: lines.firstOrNull {
                !preferredLineId.isNullOrBlank() &&
                    (it.id.equals(preferredLineId.trim(), ignoreCase = true) ||
                        it.name.equals(preferredLineId.trim(), ignoreCase = true))
            }
            ?: lines.first()

        val format = detectStreamFormat(playUrl)
        val streamHeaders = buildStreamHeaders(resolvedRealRoomId, cookie = streamCookie)
        val candidateUrls = buildList {
            add(
                StreamCandidateUrl(
                    line = currentLine,
                    url = playUrl,
                    format = format,
                    headers = streamHeaders
                )
            )
            if (playUrl != rawPlayUrl) {
                add(
                    StreamCandidateUrl(
                        line = currentLine,
                        url = rawPlayUrl,
                        format = detectStreamFormat(rawPlayUrl),
                        headers = streamHeaders
                    )
                )
            }
        }

        return PlayableStream(
            platform = Platform.DOUYU,
            roomId = inputRoomId,
            realRoomId = resolvedRealRoomId,
            qualities = qualities,
            lines = lines,
            currentQuality = currentQuality,
            currentLine = currentLine,
            url = playUrl,
            candidateUrls = candidateUrls,
            headers = streamHeaders,
            format = format,
            expiresAtEpochSec = resolveExpiresAtEpochSec(
                playUrl = playUrl,
                nowEpochSec = nowEpochSec,
                streamCookie = streamCookie
            )
        )
    }

    private suspend fun fetchWechatMiniProgramFallback(
        inputRoomId: String,
        realRoomId: String,
        cause: Throwable
    ): PlayableStream {
        val form = FormBody.Builder()
            .add("sk", realRoomId)
            .add("log_token", "")
            .add("ct_code", "26")
            .add("token", "")
            .build()

        val request = Request.Builder()
            .url(WXAPP_MULTIV2_URL)
            .post(form)
            .header("Accept", "application/json, text/plain, */*")
            .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
            .header("Referer", "https://www.douyu.com/$realRoomId")
            .build()

        val bodyText = try {
            executeRawText(request)
        } catch (fallbackErr: Throwable) {
            if (fallbackErr is CancellationException) throw fallbackErr
            throw IOException(
                "Douyu H5 & wxapp fallback both failed for room $realRoomId (h5=${cause.message}; wx=${fallbackErr.message})",
                cause
            )
        }

        val root = json.parseToJsonElement(bodyText).jsonObject
        val recom = root.objectField("data")?.objectField("recom")
            ?: throw IOException("Douyu wxapp fallback missing data.recom (h5 cause: ${cause.message})", cause)

        val isLive = recom.intField("isLive") ?: 0
        val rawStream = cleanDouyuUrl(recom.stringField("stream"))
            .ifBlank { cleanDouyuUrl(recom.stringField("hls_url")) }
        if (isLive != 1 || !isPlayableMediaUrl(rawStream)) {
            throw IOException(
                "Douyu room $realRoomId is offline or unavailable in wxapp fallback (h5 cause: ${cause.message})",
                cause
            )
        }

        val confirmedRealId = recom.stringField("roomId").trim().ifEmpty { realRoomId }
        val streamUrl = applyExpirePatch(rawStream)
        val format = detectStreamFormat(streamUrl)
        val auth = currentSanitizedAuth()
        val streamCookie = if (auth.hasH5Session) auth.cookieHeader else ""
        val streamHeaders = buildStreamHeaders(confirmedRealId, cookie = streamCookie)
        val defaultQuality = StreamQuality(id = "0", name = "高清 (备用)", bitrate = 2000, sortOrder = 0)
        val wxLine = StreamLine(id = "wxapp", name = "小程序备用线路", cdnTag = "wxapp")
        val candidateUrls = buildList {
            add(
                StreamCandidateUrl(
                    line = wxLine,
                    url = streamUrl,
                    format = format,
                    headers = streamHeaders
                )
            )
            if (streamUrl != rawStream) {
                add(
                    StreamCandidateUrl(
                        line = wxLine,
                        url = rawStream,
                        format = detectStreamFormat(rawStream),
                        headers = streamHeaders
                    )
                )
            }
        }

        return PlayableStream(
            platform = Platform.DOUYU,
            roomId = inputRoomId,
            realRoomId = confirmedRealId,
            qualities = listOf(defaultQuality),
            lines = listOf(wxLine),
            currentQuality = defaultQuality,
            currentLine = wxLine,
            url = streamUrl,
            candidateUrls = candidateUrls,
            headers = streamHeaders,
            format = format,
            expiresAtEpochSec = resolveExpiresAtEpochSec(
                playUrl = streamUrl,
                nowEpochSec = System.currentTimeMillis() / 1000L,
                streamCookie = streamCookie
            )
        )
    }

    // -------------------------------------------------------------------------
    // Room Detail & Vanity ID Resolution Helpers
    // -------------------------------------------------------------------------

    private suspend fun fetchBetardRoomObjectOrNull(targetRoomId: String): JsonObject? {
        val request = Request.Builder()
            .url("https://www.douyu.com/betard/$targetRoomId")
            .get()
            .header("Accept", "application/json, text/plain, */*")
            .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
            .header("Referer", "https://www.douyu.com/$targetRoomId")
            .build()

        val text = try {
            executeRawText(request).trim()
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            return null
        }
        if (!text.startsWith("{")) return null

        val root = try {
            json.parseToJsonElement(text).asObjectOrNull()
        } catch (_: Throwable) {
            null
        } ?: return null

        return locateBetardRoomObject(root)
    }

    internal suspend fun resolveVanityRealRoomId(vanityId: String): String? {
        val cleanInput = vanityId.trim().trim('/')
        if (cleanInput.isEmpty()) return null

        // 1. Fast JSON lookup via wxapp multiv2 (`sk=<vanityId>` -> `data.recom.roomId`)
        try {
            val form = FormBody.Builder()
                .add("sk", cleanInput)
                .add("log_token", "")
                .add("ct_code", "26")
                .add("token", "")
                .build()
            val req = Request.Builder()
                .url(WXAPP_MULTIV2_URL)
                .post(form)
                .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                .header("Referer", "https://www.douyu.com/")
                .build()
            val root = json.parseToJsonElement(executeRawText(req)).asObjectOrNull()
            val recom = root?.objectField("data")?.objectField("recom")
            if (recom != null) {
                val vipId = recom.stringField("vipId").trim()
                val realId = recom.stringField("roomId").trim()
                if (realId.isNotEmpty() && (vipId == cleanInput || realId == cleanInput)) {
                    return realId
                }
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
        }

        // 2. Fallback: Mobile room page HTML (`"rid":6496945` or `$ROOM.room_id = 6496945`)
        try {
            val req = Request.Builder()
                .url("https://m.douyu.com/$cleanInput")
                .get()
                .header("User-Agent", NetworkClientFactory.MOBILE_ANDROID_UA)
                .header("Referer", "https://m.douyu.com/")
                .build()
            val html = executeRawText(req)
            MOBILE_RID_REGEX.find(html)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }?.let {
                return it
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
        }

        // 3. Fallback: Desktop https://www.douyu.com/$cleanInput redirect (`?rid=` / numeric path) or `window.room_id`
        try {
            val req = Request.Builder()
                .url("https://www.douyu.com/$cleanInput")
                .get()
                .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                .header("Referer", "https://www.douyu.com/")
                .build()
            val resolvedDesktop = withContext(Dispatchers.IO) {
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val finalUrl = resp.request.url
                    finalUrl.queryParameter("rid")?.trim()
                        ?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
                        ?.let { return@use it }
                    finalUrl.pathSegments.lastOrNull()?.trim()
                        ?.takeIf { it.isNotEmpty() && !it.equals(cleanInput, ignoreCase = true) && it.all(Char::isDigit) }
                        ?.let { return@use it }
                    val html = resp.body.string()
                    DESKTOP_RID_REGEX.find(html)?.groupValues?.getOrNull(1)
                        ?.takeIf { it.isNotBlank() }
                }
            }
            if (!resolvedDesktop.isNullOrBlank()) {
                return resolvedDesktop
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
        }

        return null
    }

    // -------------------------------------------------------------------------
    // HTTP Execution & Auth Helpers
    // -------------------------------------------------------------------------

    private fun currentSanitizedAuth(): SanitizedDouyuAuth {
        val savedCookie = authStore?.getCookie(Platform.DOUYU)
        return DouyuCookieSanitizer.sanitize(savedCookie, fallbackDid = deviceDid)
    }

    private suspend fun executeGetJson(
        url: String,
        referer: String,
        userAgent: String = NetworkClientFactory.DESKTOP_CHROME_UA,
        cookie: String? = null
    ): JsonObject {
        val builder = Request.Builder()
            .url(url)
            .get()
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.7")
            .header("Referer", referer)
            .header("User-Agent", userAgent)
        if (!cookie.isNullOrBlank()) {
            builder.header("Cookie", cookie)
        }
        val bodyText = executeRawText(builder.build())
        return json.parseToJsonElement(bodyText).jsonObject
    }

    private suspend fun executeRawText(request: Request): String = withContext(Dispatchers.IO) {
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code} for ${request.url}")
            }
            val body = response.body.string()
            if (body.isBlank()) {
                throw IOException("Empty response body for ${request.url}")
            }
            body
        }
    }

    private suspend inline fun <T> runCatchingSuspend(crossinline block: suspend () -> T): Result<T> {
        return try {
            Result.success(block())
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    companion object {
        const val ANONYMOUS_STREAM_TTL_SECONDS = 300L
        const val STREAM_TTL_SAFE_SECONDS = 300L
        const val DEFAULT_BACKBONE_CDN = "hw-h5"
        private const val COVER_PREFIX = "https://rpic.douyucdn.cn/"
        private const val AVATAR_PREFIX = "https://apic.douyucdn.cn/upload/"
        private const val WXAPP_MULTIV2_URL = "https://wxapp.douyucdn.cn/api/wechatsearch/nc/search/multiv2"
        private const val QR_GENERATE_URL = "https://passport.douyu.com/scan/generateCode"
        private const val QR_CHECK_URL = "https://passport.douyu.com/japi/scan/auth"
        private const val QR_LOGIN_REFERER = "https://passport.douyu.com/index/login?type=login&client_id=1"

        private val NON_RETRYABLE_H5_CODES = setOf(-5, 126)
        private val HTML_TAG_REGEX = Regex("<[^>]+>")
        private val VIEWER_NUMBER_REGEX = Regex("""([0-9]+(?:\.[0-9]+)?)""")
        private val MOBILE_RID_REGEX = Regex("""(?:"rid"|${'$'}ROOM\.room_id)\s*[:=]\s*"?(\d+)"?""")
        private val DESKTOP_RID_REGEX = Regex(
            """(?:window\.room_id|${'$'}ROOM\.room_id|"room_id"|"rid")\s*[:=]\s*"?(\d+)"?"""
        )

        internal fun buildStreamHeaders(
            realRoomId: String,
            cookie: String = ""
        ): Map<String, String> = buildMap {
            put("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
            put(
                "Referer",
                if (realRoomId.isNotBlank()) "https://www.douyu.com/$realRoomId" else "https://www.douyu.com/"
            )
            put("Origin", "https://www.douyu.com")
            if (cookie.isNotBlank()) {
                put("Cookie", cookie.trim())
            }
        }

        internal fun locateBetardRoomObject(root: JsonObject): JsonObject? {
            val candidate = root.objectField("data")?.objectField("room")
                ?: root.objectField("room")
                ?: root.objectField("data")
                ?: root
            return candidate.takeIf {
                it.stringField("room_id").isNotBlank() || it.stringField("room_name").isNotBlank()
            }
        }

        internal fun parseBetardRoomDetail(
            inputRoomId: String,
            realRoomId: String,
            room: JsonObject
        ): LiveRoom {
            val showStatus = room.intField("show_status") ?: 0
            val bizAll = room.objectField("room_biz_all")
            val videoLoop = room.intField("videoLoop") ?: bizAll?.intField("videoLoop") ?: 0
            val isLoop = room.intField("isLoop") ?: 0

            val title = cleanDouyuText(room.stringField("room_name"))
                .ifBlank { "斗鱼直播 $realRoomId" }

            val status = when {
                showStatus == 1 && (videoLoop == 1 || isLoop == 1 || title.startsWith("【回放】")) -> LiveStatus.REPLAY
                showStatus != 2 && (videoLoop == 1 || isLoop == 1) -> LiveStatus.REPLAY
                showStatus == 1 -> LiveStatus.LIVE
                else -> LiveStatus.OFFLINE
            }

            val streamerName = cleanDouyuText(
                room.stringField("nickname").ifBlank { room.stringField("owner_name") }
            ).ifBlank { "主播 $realRoomId" }

            val avatarObj = room.objectField("avatar")
            val rawAvatar = room.stringField("owner_avatar")
                .ifBlank { room.stringField("avatar_mid") }
                .ifBlank { avatarObj?.stringField("big").orEmpty() }
                .ifBlank { avatarObj?.stringField("middle").orEmpty() }

            val rawCover = room.stringField("room_pic")
                .ifBlank { room.stringField("room_src") }

            val areaName = cleanDouyuText(
                room.stringField("second_lvl_name").ifBlank { room.stringField("cate2_name") }
            )

            val rawHot = bizAll?.stringField("hot").orEmpty()
                .ifBlank { room.stringField("hn") }
                .ifBlank { room.stringField("online") }
            val viewerCount = parseViewerCount(rawHot)

            val introduction = cleanDouyuText(room.stringField("show_details"))

            return LiveRoom(
                platform = Platform.DOUYU,
                roomId = inputRoomId,
                realRoomId = realRoomId,
                title = title,
                coverUrl = normalizeCoverUrl(rawCover),
                streamerName = streamerName,
                streamerAvatar = normalizeAvatarUrl(rawAvatar),
                areaName = areaName,
                viewerCount = viewerCount,
                onlineText = LiveRoom.formatViewerCount(viewerCount),
                status = status,
                introduction = introduction
            )
        }

        internal fun mapDirectoryRoomItem(
            obj: JsonObject,
            fallbackAreaName: String = ""
        ): LiveRoom? {
            val type = obj.intField("type")
            if (type != null && type != 1) return null

            val rid = obj.stringField("rid").trim()
            if (rid.isEmpty()) return null

            val title = cleanDouyuText(obj.stringField("rn")).ifBlank { "斗鱼直播 $rid" }
            val streamerName = cleanDouyuText(obj.stringField("nn")).ifBlank { "主播 $rid" }
            val rawCover = obj.stringField("rs16")
                .ifBlank { obj.stringField("rs1") }
                .ifBlank { obj.stringField("rs16_avif") }
            val rawAvatar = obj.stringField("av")
            val areaName = cleanDouyuText(
                obj.stringField("c2name")
                    .ifBlank { obj.stringField("c2name_display") }
                    .ifBlank { fallbackAreaName }
            )
            val viewerCount = parseViewerCount(obj.stringField("ol"))
            val isLoop = obj.intField("videoLoop") == 1 ||
                obj.intField("isLoop") == 1 ||
                title.startsWith("【回放】")

            return LiveRoom(
                platform = Platform.DOUYU,
                roomId = rid,
                realRoomId = rid,
                title = title,
                coverUrl = normalizeCoverUrl(rawCover),
                streamerName = streamerName,
                streamerAvatar = normalizeAvatarUrl(rawAvatar),
                areaName = areaName,
                viewerCount = viewerCount,
                onlineText = LiveRoom.formatViewerCount(viewerCount),
                status = if (isLoop) LiveStatus.REPLAY else LiveStatus.LIVE
            )
        }

        internal fun mapSearchRoomItem(obj: JsonObject): LiveRoom? {
            val rid = obj.stringField("rid").trim()
            if (rid.isEmpty()) return null

            val title = cleanDouyuHtmlText(obj.stringField("roomName"))
                .ifBlank { cleanDouyuHtmlText(obj.stringField("description")) }
                .ifBlank { "斗鱼直播 $rid" }
            val streamerName = cleanDouyuHtmlText(
                obj.stringField("nickName").ifBlank { obj.stringField("nickname") }
            ).ifBlank { "主播 $rid" }
            val coverUrl = normalizeCoverUrl(obj.stringField("roomSrc"))
            val avatarUrl = normalizeAvatarUrl(obj.stringField("avatar"))
            val areaName = cleanDouyuText(obj.stringField("cateName"))
            val viewerCount = parseViewerCount(obj.stringField("hot"))

            val isLive = obj.intField("isLive") ?: 0
            val isLoop = obj.intField("videoLoop") == 1 || obj.intField("isLoop") == 1
            val status = when {
                isLive == 1 && (isLoop || title.startsWith("【回放】")) -> LiveStatus.REPLAY
                isLoop -> LiveStatus.REPLAY
                isLive == 1 -> LiveStatus.LIVE
                else -> LiveStatus.OFFLINE
            }

            return LiveRoom(
                platform = Platform.DOUYU,
                roomId = rid,
                realRoomId = rid,
                title = title,
                coverUrl = coverUrl,
                streamerName = streamerName,
                streamerAvatar = avatarUrl,
                areaName = areaName,
                viewerCount = viewerCount,
                onlineText = LiveRoom.formatViewerCount(viewerCount),
                status = status
            )
        }

        internal fun parseMultirates(data: JsonObject): List<StreamQuality> {
            val multirates = data.arrayField("multirates")
            val result = ArrayList<StreamQuality>()
            val seenIds = HashSet<String>()

            if (multirates != null) {
                for (elem in multirates) {
                    val item = elem.asObjectOrNull() ?: continue
                    val rateInt = item.intField("rate") ?: continue
                    val id = rateInt.toString()
                    if (!seenIds.add(id)) continue
                    val rawName = cleanDouyuText(item.stringField("name"))
                    val baseName = if (rawName.isBlank() || rawName.equals("default", ignoreCase = true)) {
                        "默认"
                    } else {
                        rawName
                    }
                    val isDiamondFan = (item.intField("diamondFan") ?: 0) == 1
                    val name = if (isDiamondFan && !baseName.contains("钻粉")) {
                        "$baseName (钻粉)"
                    } else {
                        baseName
                    }
                    val bitrate = item.intField("bit") ?: 0
                    result.add(
                        StreamQuality(
                            id = id,
                            name = name,
                            bitrate = bitrate,
                            sortOrder = result.size
                        )
                    )
                }
            }

            if (result.isEmpty()) {
                val fallbackRate = (data.intField("rate") ?: 0).toString()
                result.add(
                    StreamQuality(
                        id = fallbackRate,
                        name = "默认",
                        bitrate = 0,
                        sortOrder = 0
                    )
                )
            }
            return result
        }

        /**
         * Parses `cdnsWithName` + `rtmp_cdn` and stable-sorts CDNs by cloud backbone tier:
         * Tier-1 (`hw`, `tct`, `ali`, `hs`) > Tier-2 (`ws`) > other non-`scdn` > `scdn*` P2P.
         */
        internal fun parseAndSortCdns(data: JsonObject): List<StreamLine> {
            val cdnsArray = data.arrayField("cdnsWithName")
            val rawLines = ArrayList<StreamLine>()
            val seen = HashSet<String>()

            if (cdnsArray != null) {
                for (elem in cdnsArray) {
                    val item = elem.asObjectOrNull() ?: continue
                    val cdn = item.stringField("cdn").trim()
                    if (cdn.isEmpty() || !seen.add(cdn)) continue
                    val label = cleanDouyuText(item.stringField("name")).ifBlank { cdn }
                    rawLines.add(StreamLine(id = cdn, name = label, cdnTag = cdn))
                }
            }

            val rtmpCdn = data.stringField("rtmp_cdn").trim()
            if (rtmpCdn.isNotEmpty() && seen.add(rtmpCdn)) {
                rawLines.add(0, StreamLine(id = rtmpCdn, name = rtmpCdn, cdnTag = rtmpCdn))
            }

            if (rawLines.isEmpty()) {
                return listOf(StreamLine(id = DEFAULT_BACKBONE_CDN, name = "默认线路", cdnTag = DEFAULT_BACKBONE_CDN))
            }

            return sortLinesScdnLast(rawLines)
        }

        internal fun cdnTierRank(cdnId: String): Int {
            val lower = cdnId.trim().lowercase()
            return when {
                lower.startsWith("scdn") -> 3
                lower.startsWith("hw") ||
                    lower.startsWith("tct") ||
                    lower.startsWith("ali") ||
                    lower.startsWith("hs") -> 0
                lower.startsWith("ws") -> 1
                else -> 2
            }
        }

        internal fun sortLinesScdnLast(lines: List<StreamLine>): List<StreamLine> =
            lines.sortedBy { cdnTierRank(it.id) }

        internal fun extractPlayableUrlFromH5Data(data: JsonObject): String =
            applyExpirePatch(extractRawPlayableUrlFromH5Data(data))

        internal fun extractRawPlayableUrlFromH5Data(data: JsonObject): String {
            val rtmpLive = cleanDouyuUrl(data.stringField("rtmp_live"))
            if (isPlayableMediaUrl(rtmpLive)) {
                return rtmpLive
            }

            val bases = listOf(
                cleanDouyuUrl(data.stringField("rtmp_url")),
                cleanDouyuUrl(data.stringField("flv_url"))
            )
            for (base in bases) {
                if (base.isNotEmpty() && rtmpLive.isNotEmpty()) {
                    val combined = "${base.trimEnd('/')}/${rtmpLive.trimStart('/')}"
                    if (isPlayableMediaUrl(combined)) {
                        return combined
                    }
                }
            }

            val fallbacks = listOf(
                cleanDouyuUrl(data.stringField("player_1")),
                cleanDouyuUrl(data.stringField("stream_url")),
                cleanDouyuUrl(data.stringField("url")),
                cleanDouyuUrl(data.stringField("flv_url"))
            )
            for (candidate in fallbacks) {
                if (isPlayableMediaUrl(candidate)) {
                    return candidate
                }
            }

            throw IOException("Douyu getH5PlayV1 response contained no playable stream URL")
        }

        internal fun applyExpirePatch(url: String): String {
            return if (url.contains("expire=300") && url.contains("fcdn=ws")) {
                "$url&expire=0"
            } else {
                url
            }
        }

        internal fun resolveExpiresAtEpochSec(
            playUrl: String,
            nowEpochSec: Long,
            streamCookie: String
        ): Long? {
            val expireParam = playUrl.toHttpUrlOrNull()
                ?.queryParameterValues("expire")
                ?.lastOrNull { !it.isNullOrBlank() }
                ?.trim()
                ?.toLongOrNull()

            return when {
                expireParam != null && expireParam > 1_000_000_000L -> expireParam
                expireParam != null && expireParam in 1L..86_400L -> nowEpochSec + expireParam
                else -> if (streamCookie.isBlank()) nowEpochSec + ANONYMOUS_STREAM_TTL_SECONDS else null
            }
        }

        internal fun normalizeRequestedRate(preferredQualityId: String?): String {
            val trimmed = preferredQualityId?.trim().orEmpty()
            if (trimmed.isEmpty()) return "0"
            if (trimmed.toIntOrNull() != null) return trimmed
            if (trimmed.startsWith("rate-", ignoreCase = true)) {
                val suffix = trimmed.substring(5).trim()
                if (suffix.toIntOrNull() != null) return suffix
            }
            return "0"
        }

        internal fun detectStreamFormat(url: String): StreamFormat {
            val path = url.substringBefore('?').lowercase()
            return if (path.endsWith(".m3u8")) StreamFormat.HLS else StreamFormat.FLV
        }

        internal fun isPlayableMediaUrl(url: String): Boolean {
            val parsed = url.toHttpUrlOrNull() ?: return false
            return parsed.host.isNotBlank() && (parsed.scheme == "https" || parsed.scheme == "http")
        }

        /**
         * Parses viewer/hot count strings including `"1.2万"`, `"251.1万"`, `"1.5亿"`, `"5,448,231"`, or raw integers.
         */
        fun parseViewerCount(raw: String?): Long {
            if (raw.isNullOrBlank()) return 0L
            val cleaned = raw.trim().replace(",", "").replace(" ", "")
            if (cleaned.isEmpty()) return 0L

            cleaned.toLongOrNull()?.let { return it.coerceAtLeast(0L) }

            val multiplier = when {
                cleaned.contains('亿') -> 100_000_000.0
                cleaned.contains('万') || cleaned.contains('w', ignoreCase = true) -> 10_000.0
                else -> 1.0
            }
            val numStr = VIEWER_NUMBER_REGEX.find(cleaned)?.groupValues?.getOrNull(1) ?: return 0L
            val value = numStr.toDoubleOrNull() ?: return 0L
            return (value * multiplier).roundToLong().coerceAtLeast(0L)
        }

        internal fun cleanDouyuText(raw: String): String {
            if (raw.isEmpty()) return ""
            return NetworkClientFactory.htmlUnescape(raw)
                .replace("&nbsp;", " ")
                .replace("&#160;", " ")
                .trim()
        }

        internal fun cleanDouyuHtmlText(raw: String): String {
            if (raw.isEmpty()) return ""
            return cleanDouyuText(HTML_TAG_REGEX.replace(raw, ""))
        }

        private fun cleanDouyuUrl(raw: String): String =
            NetworkClientFactory.htmlUnescape(raw).trim()

        internal fun normalizeCoverUrl(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            val full = when {
                trimmed.startsWith("https://") -> trimmed
                trimmed.startsWith("http://") -> "https://" + trimmed.removePrefix("http://")
                trimmed.startsWith("//") -> "https:$trimmed"
                else -> COVER_PREFIX + trimmed.trimStart('/')
            }
            return NetworkClientFactory.normalizeImageUrl(full)
        }

        /**
         * Normalizes Douyu avatar paths:
         * Directory APIs often return relative paths without file extension (e.g. `avatar_v3/202009/<hash>`),
         * which require `https://apic.douyucdn.cn/upload/<path>_big.jpg`.
         */
        internal fun normalizeAvatarUrl(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            val full = when {
                trimmed.startsWith("https://") -> trimmed
                trimmed.startsWith("http://") -> "https://" + trimmed.removePrefix("http://")
                trimmed.startsWith("//") -> "https:$trimmed"
                else -> AVATAR_PREFIX + trimmed.trimStart('/')
            }
            return try {
                val uri = URI(full)
                val host = uri.host?.lowercase().orEmpty()
                val path = uri.path.orEmpty()
                if (host.contains("douyucdn.cn") && path.contains("/upload/")) {
                    val lastSegment = path.substringAfterLast('/')
                    if (lastSegment.isNotEmpty() && !lastSegment.contains('.')) {
                        val querySuffix = uri.rawQuery?.let { "?$it" }.orEmpty()
                        return "${uri.scheme}://${uri.authority}${path}_big.jpg$querySuffix"
                    }
                }
                full
            } catch (_: Throwable) {
                full
            }
        }
    }
}
