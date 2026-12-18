package io.github.kasuganobot.stream.platform.douyu

import io.github.kasuganobot.stream.core.model.DanmakuSendCapability
import io.github.kasuganobot.stream.core.model.DanmakuSendResult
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
import io.github.kasuganobot.stream.core.network.useCancellable
import io.github.kasuganobot.stream.core.platform.DanmakuClient
import io.github.kasuganobot.stream.core.platform.LivePlatformExtractor
import io.github.kasuganobot.stream.core.platform.PlatformAuthStore
import io.github.kasuganobot.stream.core.platform.PlatformCookieUtils
import io.github.kasuganobot.stream.core.platform.PlatformSessionCheckResult
import io.github.kasuganobot.stream.core.platform.QrLoginCapable
import io.github.kasuganobot.stream.core.platform.QrLoginSession
import io.github.kasuganobot.stream.core.platform.QrPollStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToLong

class DouyuExtractor internal constructor(
    private val authStore: PlatformAuthStore? = null,
    private val httpClient: OkHttpClient = NetworkClientFactory.apiClient,
    private val clockMs: () -> Long = System::currentTimeMillis
) : LivePlatformExtractor, QrLoginCapable {

    constructor(
        authStore: PlatformAuthStore? = null,
        httpClient: OkHttpClient = NetworkClientFactory.apiClient
    ) : this(
        authStore = authStore,
        httpClient = httpClient,
        clockMs = System::currentTimeMillis
    )

    override val platform: Platform = Platform.DOUYU

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val deviceDid: String = DouyuCookieSanitizer.generateRandomDid()
    internal val signer: DouyuEncryptionSigner = DouyuEncryptionSigner(httpClient, json)
    internal val danmakuSender: DouyuDanmakuSender = DouyuDanmakuSender(
        httpClient = httpClient,
        authStore = authStore,
        json = json,
        clockMs = clockMs
    )
    private val realRoomIdCache = ConcurrentHashMap<String, String>()

    private fun putBoundedRealRoomId(key: String, value: String) {
        if (key.isEmpty() || value.isEmpty()) return
        if (realRoomIdCache.size >= MAX_REAL_ROOM_ID_CACHE_ENTRIES && !realRoomIdCache.containsKey(key)) {
            val iterator = realRoomIdCache.keys.iterator()
            var removed = 0
            while (iterator.hasNext() && removed < MAX_REAL_ROOM_ID_CACHE_ENTRIES / 4) {
                iterator.next()
                iterator.remove()
                removed++
            }
        }
        realRoomIdCache[key] = value
    }

    fun clearMemoryCaches() {
        realRoomIdCache.clear()
        danmakuSender.close()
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
            val baseUrl = "https://www.douyu.com/japi/search/api/searchShow".toHttpUrl()
            val url = baseUrl.newBuilder()
                .addQueryParameter("kw", trimmed)
                .addQueryParameter("page", safePage.toString())
                .addQueryParameter("pageSize", "20")
                .build()
                .toString()

            var root = executeGetJson(
                url = url,
                referer = "https://www.douyu.com/search/",
                cookie = auth.cookieHeader
            )
            var error = root.intField("error") ?: root.intField("code") ?: 0
            var retryAttempt = 0
            while (error == 1 && trimmed.isNotEmpty() && retryAttempt < 2) {
                // Guard against transient Douyu CDN edge gateway glitch dropping query params & caching empty-kw error
                retryAttempt += 1
                kotlinx.coroutines.delay(150L * retryAttempt)
                val retryUrl = baseUrl.newBuilder()
                    .addQueryParameter("kw", trimmed)
                    .addQueryParameter("page", safePage.toString())
                    .addQueryParameter("pageSize", "20")
                    .addQueryParameter("_", (System.currentTimeMillis() + retryAttempt).toString())
                    .build()
                    .toString()
                root = executeGetJson(
                    url = retryUrl,
                    referer = "https://www.douyu.com/search/",
                    cookie = auth.cookieHeader
                )
                error = root.intField("error") ?: root.intField("code") ?: 0
            }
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
        putBoundedRealRoomId(cleanId, realRoomId)
        putBoundedRealRoomId(realRoomId, realRoomId)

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
        val (auth, activeRawCookieForAnomaly) = prepareStreamAuthWithInlineRenewal()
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
                preferredLineId = preferredLineId,
                activeRawCookieForAnomaly = activeRawCookieForAnomaly
            )
        } catch (primaryError: Throwable) {
            if (primaryError is CancellationException) throw primaryError

            // If inputRoomId was an uncached vanity/short ID (e.g. "123"), resolve realRoomId and retry H5 once.
            if (!realRoomIdCache.containsKey(cleanInputId)) {
                val vanityRealId = resolveVanityRealRoomId(cleanInputId)
                if (!vanityRealId.isNullOrBlank() && vanityRealId != resolvedRealRoomId) {
                    resolvedRealRoomId = vanityRealId
                    putBoundedRealRoomId(cleanInputId, vanityRealId)
                    putBoundedRealRoomId(vanityRealId, vanityRealId)
                    try {
                        return@runCatchingSuspend fetchSignedH5Play(
                            inputRoomId = cleanInputId,
                            realRoomId = resolvedRealRoomId,
                            auth = auth,
                            requestedRate = requestedRate,
                            requestedCdn = requestedCdn,
                            preferredQualityId = preferredQualityId,
                            preferredLineId = preferredLineId,
                            activeRawCookieForAnomaly = activeRawCookieForAnomaly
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

    override val danmakuSendCapability: DanmakuSendCapability =
        DanmakuSendCapability.Supported(
            maxLength = 50,
            cooldownMs = 2_000L
        )

    override suspend fun sendDanmaku(room: LiveRoom, content: String): DanmakuSendResult {
        val trimmed = content.trim()
        if (trimmed.isEmpty()) {
            return DanmakuSendResult.Rejected("弹幕内容不能为空")
        }
        var rawCookie = authStore?.getCookie(Platform.DOUYU).orEmpty()
        if (rawCookie.isBlank()) {
            return DanmakuSendResult.AuthRequired("请先登录斗鱼账号后再发送弹幕")
        }
        // If LTP0 exists but acf_ltkid/acf_stk are missing (e.g. partial H5 cookie), try silent safeAuth once.
        if (DouyuDanmakuSender.extractWriteCredentials(rawCookie, deviceDid) == null) {
            val cookieMap = DouyuCookieSanitizer.parseCookieMap(rawCookie)
            if (!cookieMap["LTP0"].isNullOrBlank()) {
                val resolvedDid = cookieMap["dy_did"]?.takeIf { it.isNotBlank() }
                    ?: cookieMap["acf_did"]?.takeIf { it.isNotBlank() }
                    ?: deviceDid
                val renewed = runCatchingSuspend {
                    trySafeAuthRenewal(cookieMap, resolvedDid, clockMs())
                }.getOrNull()
                if (renewed is SafeAuthOutcome.Renewed) {
                    val updatedCookie = PlatformCookieUtils.encodeCookieHeader(renewed.updatedCookies)
                    authStore?.updateCookieIfMatch(Platform.DOUYU, rawCookie, updatedCookie)
                    rawCookie = updatedCookie
                }
            }
        }

        val inputId = room.realRoomId.trim().ifEmpty { room.roomId.trim() }
        val targetRoomId = realRoomIdCache[inputId]
            ?: inputId.takeIf { it.all(Char::isDigit) && it.isNotEmpty() }
            ?: runCatchingSuspend { getRoomDetail(inputId).getOrNull()?.realRoomId }.getOrNull()
            ?: inputId

        return danmakuSender.send(
            roomId = targetRoomId,
            content = trimmed,
            rawCookie = rawCookie,
            fallbackDid = deviceDid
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
                .addQueryParameter("time", clockMs().toString())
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

            val (bodyText, pollSetCookieHeaders) = withContext(Dispatchers.IO) {
                httpClient.newCall(request).useCancellable { resp ->
                    if (!resp.isSuccessful) {
                        throw IOException("Douyu QR poll HTTP ${resp.code}")
                    }
                    val text = resp.body.string()
                    val setCookies = PlatformCookieUtils.collectRedirectChainSetCookies(resp)
                    text to setCookies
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
                        completeQrLoginCallback(callbackUrl, sessionDid, pollSetCookieHeaders)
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
        pollSetCookieHeaders: List<String>
    ): QrPollStatus {
        val merged = LinkedHashMap<String, String>()
        PlatformCookieUtils.applySetCookieHeaders(
            target = merged,
            setCookieHeaders = pollSetCookieHeaders,
            honorDeletions = true,
            protectedKeys = SAFE_AUTH_PROTECTED_KEYS
        )
        merged.putIfAbsent("dy_did", sessionDid)
        merged.putIfAbsent("acf_did", sessionDid)

        val normalizedBase = when {
            rawCallbackUrl.startsWith("//") -> "https:$rawCallbackUrl"
            rawCallbackUrl.startsWith("http://") || rawCallbackUrl.startsWith("https://") -> rawCallbackUrl
            else -> "https://passport.douyu.com/${rawCallbackUrl.trimStart('/')}"
        }
        val sep = if ('?' in normalizedBase) "&" else "?"
        val finalUrl = "${normalizedBase}${sep}callback=appClient_json_callback&_=${clockMs()}"
        val parsedHttpUrl = finalUrl.toHttpUrl()

        val request = Request.Builder()
            .url(parsedHttpUrl)
            .get()
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.7")
            .header("Origin", "https://passport.douyu.com")
            .header("Referer", QR_LOGIN_REFERER)
            .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
            .header("Cookie", PlatformCookieUtils.encodeCookieHeader(merged))
            .build()

        val (bodyText, callbackSetCookieHeaders) = withContext(Dispatchers.IO) {
            httpClient.newCall(request).useCancellable { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("Douyu login callback HTTP ${resp.code}")
                }
                val text = resp.body.string()
                text to PlatformCookieUtils.collectRedirectChainSetCookies(resp)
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

        PlatformCookieUtils.applySetCookieHeaders(
            target = merged,
            setCookieHeaders = callbackSetCookieHeaders,
            honorDeletions = true,
            protectedKeys = SAFE_AUTH_PROTECTED_KEYS
        )
        merged.putIfAbsent("dy_did", sessionDid)
        merged.putIfAbsent("acf_did", sessionDid)

        val callbackDataNick = callbackJson.objectField("data")?.let { d ->
            d.stringField("nickname")
                .ifBlank { d.stringField("nickName") }
                .ifBlank { d.stringField("username") }
        }.orEmpty().trim()
        if (merged["acf_nickname"].isNullOrBlank() && callbackDataNick.isNotEmpty()) {
            merged["acf_nickname"] = URLEncoder.encode(callbackDataNick, Charsets.UTF_8.name())
        }
        val callbackDataUid = callbackJson.objectField("data")?.let { d ->
            d.stringField("uid").ifBlank { d.stringField("userid") }
        }.orEmpty().trim()
        if (merged["acf_uid"].isNullOrBlank() && callbackDataUid.isNotEmpty() && callbackDataUid != "0") {
            merged["acf_uid"] = callbackDataUid
        }

        var fullCookie = PlatformCookieUtils.encodeCookieHeader(merged)
        var sanitized = DouyuCookieSanitizer.sanitize(
            rawCookie = fullCookie,
            fallbackDid = sessionDid,
            nowEpochSec = clockMs() / 1000L
        )
        if (!sanitized.hasH5Session && !merged["LTP0"].isNullOrBlank()) {
            val safeAuth = trySafeAuthRenewal(merged, sanitized.did, clockMs())
            if (safeAuth is SafeAuthOutcome.Renewed) {
                merged.clear()
                merged.putAll(safeAuth.updatedCookies)
                fullCookie = PlatformCookieUtils.encodeCookieHeader(merged)
                sanitized = DouyuCookieSanitizer.sanitize(
                    rawCookie = fullCookie,
                    fallbackDid = sessionDid,
                    nowEpochSec = clockMs() / 1000L
                )
            }
        }
        if (!sanitized.hasH5Session) {
            return QrPollStatus.Error("斗鱼登录未返回完整 H5 会话 (acf_auth / acf_jwt_token)")
        }

        merged["dy_did"] = sanitized.did
        merged["acf_did"] = sanitized.did
        fullCookie = PlatformCookieUtils.encodeCookieHeader(merged)

        val decodedNickname = DouyuCookieSanitizer.extractUserSummary(fullCookie)
            .ifBlank { callbackDataNick }

        signer.invalidate(sanitized.did)
        authStore?.setCookie(Platform.DOUYU, fullCookie)
        return QrPollStatus.Success(cookie = fullCookie, userSummary = decodedNickname)
    }

    // -------------------------------------------------------------------------
    // Session Inspection & Official Passport `safeAuth` Auto-Renewal
    // -------------------------------------------------------------------------

    override suspend fun enrichSavedCookie(rawCookie: String): String {
        if (rawCookie.isBlank()) return ""
        val cookieMap = PlatformCookieUtils.parseCookieHeader(rawCookie)
        if (cookieMap.isEmpty()) return ""

        val resolvedDid = cookieMap["dy_did"]?.takeIf(String::isNotBlank)
            ?: cookieMap["acf_did"]?.takeIf(String::isNotBlank)
            ?: deviceDid
        cookieMap.putIfAbsent("dy_did", resolvedDid)
        cookieMap.putIfAbsent("acf_did", resolvedDid)

        val nowMs = clockMs()
        val nowSec = nowMs / 1000L
        val hasLtp0 = !cookieMap["LTP0"].isNullOrBlank()
        val acfAuth = cookieMap["acf_auth"]?.trim().orEmpty()
        val acfJwt = cookieMap["acf_jwt_token"]?.trim().orEmpty()
        val missingOrExpiredH5 = acfAuth.isEmpty() ||
            acfJwt.isEmpty() ||
            DouyuCookieSanitizer.isJwtExpired(acfJwt, nowSec)

        if (hasLtp0 && missingOrExpiredH5) {
            val renewal = trySafeAuthRenewal(cookieMap, resolvedDid, nowMs)
            if (renewal is SafeAuthOutcome.Renewed) {
                return PlatformCookieUtils.encodeCookieHeader(renewal.updatedCookies)
            }
        }

        signer.invalidate(resolvedDid)
        return PlatformCookieUtils.encodeCookieHeader(cookieMap)
    }

    override suspend fun inspectAndRenewSession(
        rawCookie: String,
        allowRenewal: Boolean
    ): PlatformSessionCheckResult {
        if (rawCookie.isBlank()) {
            return PlatformSessionCheckResult.NotLoggedIn
        }
        val initialMap = PlatformCookieUtils.parseCookieHeader(rawCookie)
        val hasInitialH5Pair = !initialMap["acf_auth"].isNullOrBlank() &&
            !initialMap["acf_jwt_token"].isNullOrBlank()
        val hasLtp0 = !initialMap["LTP0"].isNullOrBlank()
        if (!hasInitialH5Pair && !hasLtp0) {
            return PlatformSessionCheckResult.InvalidFormat("缺少斗鱼核心登录字段 acf_auth / acf_jwt_token")
        }

        val resolvedDid = initialMap["dy_did"]?.takeIf(String::isNotBlank)
            ?: initialMap["acf_did"]?.takeIf(String::isNotBlank)
            ?: deviceDid

        var workingMap = LinkedHashMap(initialMap)
        val nowMs = clockMs()
        val nowSec = nowMs / 1000L

        val initialAcfAuth = workingMap["acf_auth"]?.trim().orEmpty()
        val initialAcfJwt = workingMap["acf_jwt_token"]?.trim().orEmpty()
        val initialJwtExp = if (initialAcfJwt.isNotEmpty()) {
            DouyuCookieSanitizer.parseJwtExpiryEpochSec(initialAcfJwt)
        } else {
            null
        }
        val missingH5Pair = initialAcfAuth.isEmpty() || initialAcfJwt.isEmpty()
        val jwtExpired = initialAcfJwt.isNotEmpty() && DouyuCookieSanitizer.isJwtExpired(initialAcfJwt, nowSec)
        val jwtExpiringSoon = initialJwtExp != null && (initialJwtExp - nowSec) < SAFE_AUTH_RENEW_WINDOW_SEC

        var attemptedSafeAuth = false
        var wasRenewed = false
        var safeAuthTransientReason: String? = null

        // Step 1: Proactive or missing-H5 silent renewal via Passport LTP0 safeAuth
        if (allowRenewal && hasLtp0 && (missingH5Pair || jwtExpired || jwtExpiringSoon)) {
            attemptedSafeAuth = true
            when (val renewal = trySafeAuthRenewal(workingMap, resolvedDid, nowMs)) {
                is SafeAuthOutcome.Renewed -> {
                    workingMap = renewal.updatedCookies
                    wasRenewed = true
                }
                is SafeAuthOutcome.TransientFailure -> {
                    safeAuthTransientReason = renewal.reason
                }
                SafeAuthOutcome.Rejected -> Unit
            }
        }

        val postStep1CookieStr = PlatformCookieUtils.encodeCookieHeader(workingMap)
        val postStep1Nick = DouyuCookieSanitizer.extractUserSummary(postStep1CookieStr)
        val postStep1Uid = DouyuCookieSanitizer.extractUid(postStep1CookieStr)
        val currentAcfAuth = workingMap["acf_auth"]?.trim().orEmpty()
        val currentAcfJwt = workingMap["acf_jwt_token"]?.trim().orEmpty()
        val checkNowSec = clockMs() / 1000L

        // Step 2: Verify local H5 pair presence and JWT exp after Step 1
        if (
            currentAcfAuth.isEmpty() ||
            currentAcfJwt.isEmpty() ||
            DouyuCookieSanitizer.isJwtExpired(currentAcfJwt, checkNowSec)
        ) {
            if (safeAuthTransientReason != null) {
                return PlatformSessionCheckResult.TransientError(safeAuthTransientReason)
            }
            return PlatformSessionCheckResult.Expired(
                reason = "斗鱼登录令牌已过期，请重新登录",
                previousAccountName = postStep1Nick,
                previousAccountId = postStep1Uid
            )
        }

        // Step 3: Server-side authoritative session validation via specialHeadList
        return when (val headCheck = executeSpecialHeadListCheck(workingMap, resolvedDid)) {
            is SpecialHeadListOutcome.TransientFailure ->
                PlatformSessionCheckResult.TransientError(headCheck.reason)

            SpecialHeadListOutcome.Valid ->
                buildValidDouyuSessionResult(
                    rawCookie = rawCookie,
                    workingMap = workingMap,
                    resolvedDid = resolvedDid,
                    wasRenewed = wasRenewed
                )

            SpecialHeadListOutcome.AuthExpired -> {
                if (!attemptedSafeAuth && allowRenewal && hasLtp0) {
                    val prevAcfAuth = currentAcfAuth
                    when (val retryRenewal = trySafeAuthRenewal(workingMap, resolvedDid, clockMs())) {
                        is SafeAuthOutcome.TransientFailure ->
                            return PlatformSessionCheckResult.TransientError(retryRenewal.reason)

                        is SafeAuthOutcome.Renewed -> {
                            val newAcfAuth = retryRenewal.updatedCookies["acf_auth"]?.trim().orEmpty()
                            val newAcfJwt = retryRenewal.updatedCookies["acf_jwt_token"]?.trim().orEmpty()
                            if (
                                newAcfAuth.isNotEmpty() &&
                                newAcfAuth != prevAcfAuth &&
                                newAcfJwt.isNotEmpty() &&
                                !DouyuCookieSanitizer.isJwtExpired(newAcfJwt, clockMs() / 1000L)
                            ) {
                                workingMap = retryRenewal.updatedCookies
                                wasRenewed = true
                                when (val recheck = executeSpecialHeadListCheck(workingMap, resolvedDid)) {
                                    is SpecialHeadListOutcome.TransientFailure ->
                                        return PlatformSessionCheckResult.TransientError(recheck.reason)

                                    SpecialHeadListOutcome.Valid ->
                                        return buildValidDouyuSessionResult(
                                            rawCookie = rawCookie,
                                            workingMap = workingMap,
                                            resolvedDid = resolvedDid,
                                            wasRenewed = true
                                        )

                                    SpecialHeadListOutcome.AuthExpired -> Unit
                                }
                            }
                        }

                        SafeAuthOutcome.Rejected -> Unit
                    }
                }

                val finalCookieStr = PlatformCookieUtils.encodeCookieHeader(workingMap)
                PlatformSessionCheckResult.Expired(
                    reason = "斗鱼登录态已失效，请重新登录",
                    previousAccountName = DouyuCookieSanitizer.extractUserSummary(finalCookieStr)
                        .ifBlank { postStep1Nick },
                    previousAccountId = DouyuCookieSanitizer.extractUid(finalCookieStr)
                        .ifBlank { postStep1Uid }
                )
            }
        }
    }

    private fun buildValidDouyuSessionResult(
        rawCookie: String,
        workingMap: LinkedHashMap<String, String>,
        resolvedDid: String,
        wasRenewed: Boolean
    ): PlatformSessionCheckResult.Valid {
        val mapWithDid = LinkedHashMap(workingMap)
        mapWithDid.putIfAbsent("dy_did", resolvedDid)
        mapWithDid.putIfAbsent("acf_did", resolvedDid)
        val encoded = PlatformCookieUtils.encodeCookieHeader(mapWithDid)
        val nick = DouyuCookieSanitizer.extractUserSummary(encoded)
        val uid = DouyuCookieSanitizer.extractUid(encoded)
        val updatedJwtExp = mapWithDid["acf_jwt_token"]?.let {
            DouyuCookieSanitizer.parseJwtExpiryEpochSec(it)
        }
        val updatedCookie = if (wasRenewed && encoded != rawCookie.trim()) encoded else null
        return PlatformSessionCheckResult.Valid(
            updatedCookie = updatedCookie,
            autoRenewed = wasRenewed,
            accountName = nick,
            accountId = uid,
            expiresAtEpochSec = updatedJwtExp
        )
    }

    private sealed interface SafeAuthOutcome {
        data class Renewed(val updatedCookies: LinkedHashMap<String, String>) : SafeAuthOutcome
        data object Rejected : SafeAuthOutcome
        data class TransientFailure(val reason: String) : SafeAuthOutcome
    }

    private sealed interface SingleSafeAuthEndpointResult {
        data class Ok(val setCookies: List<String>) : SingleSafeAuthEndpointResult
        data class BusinessError(val errorCode: Int) : SingleSafeAuthEndpointResult
        data class TransientFailure(val reason: String) : SingleSafeAuthEndpointResult
    }

    private sealed interface SpecialHeadListOutcome {
        data object Valid : SpecialHeadListOutcome
        data object AuthExpired : SpecialHeadListOutcome
        data class TransientFailure(val reason: String) : SpecialHeadListOutcome
    }

    /**
     * Exchanges Douyu Passport `LTP0` for fresh `acf_auth`, `acf_jwt_token`, `acf_stk`, `acf_uid`,
     * and `acf_nickname` via `wgapi/member/passport/safeAuth` (falling back to
     * `/lapi/passport/iframe/safeAuth?client_id=1` when primary returns non-0 and non-16).
     */
    private suspend fun trySafeAuthRenewal(
        sourceCookies: Map<String, String>,
        resolvedDid: String,
        nowMs: Long
    ): SafeAuthOutcome {
        val reqMap = LinkedHashMap(sourceCookies)
        reqMap.putIfAbsent("dy_did", resolvedDid)
        reqMap.putIfAbsent("acf_did", resolvedDid)
        val fullCookieHeader = PlatformCookieUtils.encodeCookieHeader(reqMap)

        val primaryUrl = SAFE_AUTH_PRIMARY_URL.toHttpUrl().newBuilder()
            .addQueryParameter("client_id", "1")
            .addEncodedQueryParameter("redirect_url", "https%3A%2F%2Fwww.douyu.com%2F")
            .addQueryParameter("did", resolvedDid)
            .addQueryParameter("t", nowMs.toString())
            .build()
            .toString()

        val primaryResult = executeSafeAuthEndpoint(primaryUrl, fullCookieHeader)
        val winningSetCookies: List<String> = when (primaryResult) {
            is SingleSafeAuthEndpointResult.Ok -> primaryResult.setCookies
            is SingleSafeAuthEndpointResult.TransientFailure ->
                return SafeAuthOutcome.TransientFailure(primaryResult.reason)
            is SingleSafeAuthEndpointResult.BusinessError -> {
                if (primaryResult.errorCode == SAFE_AUTH_ERR_NOT_LOGGED_IN) {
                    return SafeAuthOutcome.Rejected
                }
                when (val fallbackResult = executeSafeAuthEndpoint(SAFE_AUTH_FALLBACK_URL, fullCookieHeader)) {
                    is SingleSafeAuthEndpointResult.Ok -> fallbackResult.setCookies
                    is SingleSafeAuthEndpointResult.TransientFailure ->
                        return SafeAuthOutcome.TransientFailure(fallbackResult.reason)
                    is SingleSafeAuthEndpointResult.BusinessError ->
                        return SafeAuthOutcome.Rejected
                }
            }
        }

        val updatedMap = LinkedHashMap(reqMap)
        PlatformCookieUtils.applySetCookieHeaders(
            target = updatedMap,
            setCookieHeaders = winningSetCookies,
            honorDeletions = true,
            protectedKeys = SAFE_AUTH_PROTECTED_KEYS
        )
        updatedMap.putIfAbsent("dy_did", resolvedDid)
        updatedMap.putIfAbsent("acf_did", resolvedDid)

        val newAcfAuth = updatedMap["acf_auth"]?.trim().orEmpty()
        val newAcfJwt = updatedMap["acf_jwt_token"]?.trim().orEmpty()
        if (newAcfAuth.isEmpty() || newAcfJwt.isEmpty()) {
            return SafeAuthOutcome.Rejected
        }

        signer.invalidate(resolvedDid)
        return SafeAuthOutcome.Renewed(updatedMap)
    }

    private suspend fun executeSafeAuthEndpoint(
        url: String,
        fullCookieHeader: String
    ): SingleSafeAuthEndpointResult = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .get()
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.7")
            .header("Referer", "https://www.douyu.com/")
            .header("Origin", "https://www.douyu.com")
            .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
            .header("Cookie", fullCookieHeader)
            .build()

        val (bodyText, setCookies) = try {
            httpClient.newCall(request).useCancellable { resp ->
                if (!resp.isSuccessful) {
                    return@withContext SingleSafeAuthEndpointResult.TransientFailure(
                        "斗鱼 safeAuth 续期服务暂时不可用 (HTTP ${resp.code})"
                    )
                }
                val text = resp.body.string().trim()
                text to PlatformCookieUtils.collectRedirectChainSetCookies(resp)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: IOException) {
            return@withContext SingleSafeAuthEndpointResult.TransientFailure(
                "斗鱼 safeAuth 续期网络异常: ${e.message ?: e::class.simpleName}"
            )
        } catch (e: Exception) {
            return@withContext SingleSafeAuthEndpointResult.TransientFailure(
                "斗鱼 safeAuth 续期异常: ${e.message ?: e::class.simpleName}"
            )
        }

        val startBrace = bodyText.indexOf('{')
        val endBrace = bodyText.lastIndexOf('}')
        if (startBrace < 0 || endBrace <= startBrace || bodyText.startsWith("<")) {
            return@withContext SingleSafeAuthEndpointResult.TransientFailure("斗鱼 safeAuth 返回非 JSON 响应")
        }
        val root = try {
            json.parseToJsonElement(bodyText.substring(startBrace, endBrace + 1)).jsonObject
        } catch (_: Throwable) {
            return@withContext SingleSafeAuthEndpointResult.TransientFailure("斗鱼 safeAuth JSON 解析失败")
        }

        val errCode = root.intField("error") ?: root.intField("code")
            ?: return@withContext SingleSafeAuthEndpointResult.TransientFailure("斗鱼 safeAuth 缺少状态码")
        if (errCode == 0) {
            SingleSafeAuthEndpointResult.Ok(setCookies)
        } else {
            SingleSafeAuthEndpointResult.BusinessError(errCode)
        }
    }

    private suspend fun executeSpecialHeadListCheck(
        cookieMap: Map<String, String>,
        resolvedDid: String
    ): SpecialHeadListOutcome = withContext(Dispatchers.IO) {
        val reqCookies = LinkedHashMap(cookieMap)
        reqCookies.putIfAbsent("dy_did", resolvedDid)
        reqCookies.putIfAbsent("acf_did", resolvedDid)

        val request = Request.Builder()
            .url(SPECIAL_HEAD_LIST_URL)
            .get()
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.7")
            .header("Referer", "https://www.douyu.com/")
            .header("X-Requested-With", "XMLHttpRequest")
            .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
            .header("Cookie", PlatformCookieUtils.encodeCookieHeader(reqCookies))
            .build()

        val bodyText = try {
            httpClient.newCall(request).useCancellable { resp ->
                if (resp.code == 401) {
                    return@withContext SpecialHeadListOutcome.AuthExpired
                }
                if (!resp.isSuccessful) {
                    return@withContext SpecialHeadListOutcome.TransientFailure(
                        "斗鱼登录校验服务暂时不可用 (HTTP ${resp.code})"
                    )
                }
                resp.body.string().trim()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: IOException) {
            return@withContext SpecialHeadListOutcome.TransientFailure(
                "斗鱼登录校验网络异常: ${e.message ?: e::class.simpleName}"
            )
        } catch (e: Exception) {
            return@withContext SpecialHeadListOutcome.TransientFailure(
                "斗鱼登录校验异常: ${e.message ?: e::class.simpleName}"
            )
        }

        if (!bodyText.startsWith("{") || !bodyText.endsWith("}")) {
            return@withContext SpecialHeadListOutcome.TransientFailure("斗鱼登录校验返回非 JSON 响应")
        }
        val root = try {
            json.parseToJsonElement(bodyText).jsonObject
        } catch (_: Throwable) {
            return@withContext SpecialHeadListOutcome.TransientFailure("斗鱼登录校验 JSON 解析失败")
        }

        val errCode = root.intField("error") ?: root.intField("code")
            ?: return@withContext SpecialHeadListOutcome.TransientFailure("斗鱼登录校验响应缺少状态码")
        when {
            errCode == 0 -> SpecialHeadListOutcome.Valid
            errCode in SPECIAL_HEAD_LIST_EXPIRED_CODES -> SpecialHeadListOutcome.AuthExpired
            else -> SpecialHeadListOutcome.TransientFailure("斗鱼校验接口返回异常状态 (error=$errCode)")
        }
    }

    private suspend fun prepareStreamAuthWithInlineRenewal(): Pair<SanitizedDouyuAuth, String> {
        val rawStoredCookie = authStore?.getCookie(Platform.DOUYU).orEmpty()
        val hasExpiredAlert = authStore?.getAuthHealth(Platform.DOUYU)?.hasExpiredAlert == true
        val nowSec = clockMs() / 1000L

        if (rawStoredCookie.isBlank() || hasExpiredAlert) {
            val fallbackDid = DouyuCookieSanitizer.parseCookieMap(rawStoredCookie).let { map ->
                map["dy_did"]?.takeIf(String::isNotBlank) ?: map["acf_did"]?.takeIf(String::isNotBlank)
            } ?: deviceDid
            return DouyuCookieSanitizer.sanitize(null, fallbackDid = fallbackDid, nowEpochSec = nowSec) to ""
        }

        val parsedMap = PlatformCookieUtils.parseCookieHeader(rawStoredCookie)
        val acfAuth = parsedMap["acf_auth"]?.trim().orEmpty()
        val acfJwt = parsedMap["acf_jwt_token"]?.trim().orEmpty()
        val hasLtp0 = !parsedMap["LTP0"].isNullOrBlank()
        val fallbackDid = parsedMap["dy_did"]?.takeIf(String::isNotBlank)
            ?: parsedMap["acf_did"]?.takeIf(String::isNotBlank)
            ?: deviceDid
        val localJwtExpired = acfJwt.isNotEmpty() && DouyuCookieSanitizer.isJwtExpired(acfJwt, nowSec)
        val missingH5Pair = acfAuth.isEmpty() || acfJwt.isEmpty()

        if ((localJwtExpired || missingH5Pair) && hasLtp0) {
            return when (val renewed = inspectAndRenewSession(rawStoredCookie, allowRenewal = true)) {
                is PlatformSessionCheckResult.Valid -> {
                    val freshCookie = renewed.updatedCookie?.takeIf(String::isNotBlank) ?: rawStoredCookie
                    if (!renewed.updatedCookie.isNullOrBlank()) {
                        authStore?.updateCookieIfMatch(Platform.DOUYU, rawStoredCookie, renewed.updatedCookie)
                    }
                    val sanitized = DouyuCookieSanitizer.sanitize(
                        rawCookie = freshCookie,
                        fallbackDid = fallbackDid,
                        nowEpochSec = clockMs() / 1000L
                    )
                    sanitized to (if (sanitized.hasH5Session) freshCookie else "")
                }
                is PlatformSessionCheckResult.Expired,
                is PlatformSessionCheckResult.InvalidFormat -> {
                    authStore?.notifyAuthAnomaly(Platform.DOUYU, rawStoredCookie, "douyu_auth_expired")
                    DouyuCookieSanitizer.sanitize(null, fallbackDid = fallbackDid, nowEpochSec = nowSec) to ""
                }
                is PlatformSessionCheckResult.TransientError,
                PlatformSessionCheckResult.NotLoggedIn -> {
                    DouyuCookieSanitizer.sanitize(null, fallbackDid = fallbackDid, nowEpochSec = nowSec) to ""
                }
            }
        }

        if (localJwtExpired) {
            authStore?.notifyAuthAnomaly(Platform.DOUYU, rawStoredCookie, "douyu_auth_expired")
            return DouyuCookieSanitizer.sanitize(null, fallbackDid = fallbackDid, nowEpochSec = nowSec) to ""
        }

        val sanitized = DouyuCookieSanitizer.sanitize(
            rawCookie = rawStoredCookie,
            fallbackDid = fallbackDid,
            nowEpochSec = nowSec
        )
        return sanitized to (if (sanitized.hasH5Session) rawStoredCookie else "")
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
        preferredLineId: String?,
        activeRawCookieForAnomaly: String = ""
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
                    fallbackDid = effectiveAuth.did,
                    nowEpochSec = clockMs() / 1000L
                )
                effectiveAuth = guestAuth
                val guestStream = requestH5PlayOnceWithRetry(
                    inputRoomId = inputRoomId,
                    realRoomId = realRoomId,
                    auth = guestAuth,
                    requestedRate = requestedRate,
                    requestedCdn = requestedCdn,
                    preferredQualityId = preferredQualityId,
                    preferredLineId = preferredLineId
                )
                if (activeRawCookieForAnomaly.isNotBlank()) {
                    authStore?.notifyAuthAnomaly(Platform.DOUYU, activeRawCookieForAnomaly, "douyu_auth_expired")
                }
                guestStream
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
                val nowMs = clockMs()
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
                nowEpochSec = clockMs() / 1000L,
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
                httpClient.newCall(req).useCancellable { resp ->
                    if (!resp.isSuccessful) return@useCancellable null
                    val finalUrl = resp.request.url
                    finalUrl.queryParameter("rid")?.trim()
                        ?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
                        ?.let { return@useCancellable it }
                    finalUrl.pathSegments.lastOrNull()?.trim()
                        ?.takeIf { it.isNotEmpty() && !it.equals(cleanInput, ignoreCase = true) && it.all(Char::isDigit) }
                        ?.let { return@useCancellable it }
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
        val nowSec = clockMs() / 1000L
        if (authStore?.getAuthHealth(Platform.DOUYU)?.hasExpiredAlert == true) {
            val existingDid = DouyuCookieSanitizer.parseCookieMap(savedCookie).let {
                it["dy_did"]?.takeIf(String::isNotBlank) ?: it["acf_did"]?.takeIf(String::isNotBlank)
            } ?: deviceDid
            return DouyuCookieSanitizer.sanitize(null, fallbackDid = existingDid, nowEpochSec = nowSec)
        }
        return DouyuCookieSanitizer.sanitize(savedCookie, fallbackDid = deviceDid, nowEpochSec = nowSec)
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
        httpClient.newCall(request).useCancellable { response ->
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
        private const val SAFE_AUTH_PRIMARY_URL = "https://passport.douyu.com/wgapi/member/passport/safeAuth"
        private const val SAFE_AUTH_FALLBACK_URL =
            "https://passport.douyu.com/lapi/passport/iframe/safeAuth?client_id=1"
        private const val SPECIAL_HEAD_LIST_URL =
            "https://www.douyu.com/wgapi/livenc/liveweb/follow/specialHeadList"
        internal const val SAFE_AUTH_RENEW_WINDOW_SEC = 43_200L // 12 hours
        private const val SAFE_AUTH_ERR_NOT_LOGGED_IN = 16

        private val SAFE_AUTH_PROTECTED_KEYS = setOf("LTP0", "dy_did", "acf_did")
        private const val MAX_REAL_ROOM_ID_CACHE_ENTRIES = 256
        private val SPECIAL_HEAD_LIST_EXPIRED_CODES = setOf(-1, 901, -99, 16)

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
