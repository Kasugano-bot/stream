package io.github.kasuganobot.stream.platform.kuaishou

import io.github.kasuganobot.stream.core.log.LogSanitizer
import io.github.kasuganobot.stream.core.model.DanmakuSendCapability
import io.github.kasuganobot.stream.core.model.DanmakuSendResult
import io.github.kasuganobot.stream.core.model.LiveCategory
import io.github.kasuganobot.stream.core.model.LiveCategoryGroup
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.model.RoomInputParser
import io.github.kasuganobot.stream.core.model.StreamCandidateUrl
import io.github.kasuganobot.stream.core.model.StreamFormat
import io.github.kasuganobot.stream.core.model.StreamLine
import io.github.kasuganobot.stream.core.model.StreamQuality
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.network.readUtf8Limited
import io.github.kasuganobot.stream.core.network.useCancellable
import io.github.kasuganobot.stream.core.platform.DanmakuClient
import io.github.kasuganobot.stream.core.platform.LivePlatformExtractor
import io.github.kasuganobot.stream.core.platform.PlatformAuthStore
import io.github.kasuganobot.stream.core.platform.PlatformCookieUtils
import io.github.kasuganobot.stream.core.platform.PlatformSessionCheckResult
import io.github.kasuganobot.stream.core.platform.QrLoginCapable
import io.github.kasuganobot.stream.core.platform.QrLoginSession
import io.github.kasuganobot.stream.core.platform.QrPollStatus
import io.github.kasuganobot.stream.platform.kuaishou.KuaishouInitialStateParser.arrayOrNull
import io.github.kasuganobot.stream.platform.kuaishou.KuaishouInitialStateParser.boolOrFalse
import io.github.kasuganobot.stream.platform.kuaishou.KuaishouInitialStateParser.intOrNull
import io.github.kasuganobot.stream.platform.kuaishou.KuaishouInitialStateParser.objectOrNull
import io.github.kasuganobot.stream.platform.kuaishou.KuaishouInitialStateParser.stringOrEmpty
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.URLEncoder
import java.util.UUID

/**
 * Kuaishou Live (`快手直播`) platform extractor implementing:
 * - Zero-cookie public discovery (`home/list`, `category/data`, `gameboard/list`, `non-gameboard/list`, `search/author`)
 * - Single-visit `/u/<principalId>` SSR guest bootstrap (30-min cached `did` session + async `misc2` report)
 * - Per-extractor SSR request pacer (`1,200ms` min interval) + 5s SSR snapshot deduplication cache
 * - Bounded anonymous fallback when a logged-in user cookie triggers account risk-control
 * - Strict Media3 H.264 FLV codec guard (excludes legacy `codecId=12` `playUrls.hevc` FLV, pairs `playUrls.h264` with `hlsPlayUrl` HLS backup)
 * - Dual-engine danmaku (`KuaishouDanmakuClient`) and official `id.kuaishou.com` QR SSO login (`KuaishouQrLoginClient`).
 */
class KuaishouExtractor internal constructor(
    private val authStore: PlatformAuthStore? = null,
    private val httpClient: OkHttpClient = NetworkClientFactory.apiClient,
    private val liveBaseUrl: String = DEFAULT_LIVE_BASE_URL,
    private val idBaseUrl: String = KuaishouQrLoginClient.DEFAULT_ID_BASE_URL,
    private val userinfoUrl: String = "${liveBaseUrl.trimEnd('/')}/live_api/baseuser/userinfo",
    private val passTokenLoginUrl: String = "${idBaseUrl.trimEnd('/')}/pass/kuaishou/login/passToken",
    private val ssrMinIntervalMs: Long = DEFAULT_SSR_MIN_INTERVAL_MS,
    private val enableMisc2Report: Boolean = true,
    private val clockMs: () -> Long = System::currentTimeMillis
) : LivePlatformExtractor, QrLoginCapable {

    constructor(
        authStore: PlatformAuthStore? = null,
        httpClient: OkHttpClient = NetworkClientFactory.apiClient
    ) : this(
        authStore = authStore,
        httpClient = httpClient,
        liveBaseUrl = DEFAULT_LIVE_BASE_URL,
        idBaseUrl = KuaishouQrLoginClient.DEFAULT_ID_BASE_URL,
        userinfoUrl = DEFAULT_USERINFO_URL,
        passTokenLoginUrl = DEFAULT_PASSTOKEN_LOGIN_URL,
        ssrMinIntervalMs = DEFAULT_SSR_MIN_INTERVAL_MS,
        enableMisc2Report = true,
        clockMs = System::currentTimeMillis
    )

    override val platform: Platform = Platform.KUAISHOU

    internal val qrLoginClient: KuaishouQrLoginClient = KuaishouQrLoginClient(
        httpClient = httpClient,
        authStore = authStore,
        idBaseUrl = idBaseUrl,
        liveBaseUrl = liveBaseUrl,
        clockMs = clockMs
    )

    private val noRedirectClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private val backgroundTelemetryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // 30-minute cached category tree
    @Volatile
    private var cachedCategories: List<LiveCategoryGroup>? = null
    @Volatile
    private var categoriesFetchedAtMs: Long = 0L

    // Bounded LRU cache (max 256, 5-min TTL) for card metadata & card H.264 stream fallback
    private val cardCacheLock = Any()
    private val cardMetadataCache = object : LinkedHashMap<String, CachedCardMetadata>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedCardMetadata>?): Boolean =
            size > MAX_CARD_CACHE_ENTRIES
    }

    // 5-second SSR room snapshot cache so getRoomDetail + resolvePlayableStream only hit /u/<id> once
    private val ssrCacheLock = Any()
    private val ssrSnapshotCache = object : LinkedHashMap<String, CachedSsrSnapshot>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedSsrSnapshot>?): Boolean =
            size > MAX_SSR_SNAPSHOT_CACHE_ENTRIES
    }

    // Category pagination state (non-gameboard cursor + cross-page seen principalId deduplication)
    private val paginationLock = Any()
    private val categoryPaginationMap = LinkedHashMap<String, CategoryPaginationState>()
    private val searchUssidCache = LinkedHashMap<String, String>()
    private val shortLinkCache = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > MAX_SHORT_LINK_CACHE_ENTRIES
    }

    // 30-minute anonymous guest session (`did`, `clientid`, `client_key`, `kpn`, `kuaishou.live.bfb1s`)
    private val guestSessionMutex = Mutex()
    @Volatile
    private var guestCookieHeader: String = ""
    @Volatile
    private var guestSessionCreatedAtMs: Long = 0L

    // Per-extractor SSR request pacer (~1,200ms min interval on /u/<id> HTML document fetches)
    private val ssrPacerMutex = Mutex()
    private var lastSsrNetworkFetchAtMs: Long = 0L

    // Mutex serializing inline passToken -> kuaishou.live.web_st renewal across concurrent callers
    private val inlineRenewalMutex = Mutex()

    fun clearMemoryCaches() {
        cachedCategories = null
        categoriesFetchedAtMs = 0L
        synchronized(cardCacheLock) {
            cardMetadataCache.clear()
        }
        synchronized(ssrCacheLock) {
            ssrSnapshotCache.clear()
        }
        synchronized(paginationLock) {
            categoryPaginationMap.clear()
            searchUssidCache.clear()
            shortLinkCache.clear()
        }
    }

    override suspend fun getPopularRooms(page: Int): Result<List<LiveRoom>> = runCatchingSuspend {
        if (page > 1) return@runCatchingSuspend emptyList()

        val url = "${liveBaseUrl.trimEnd('/')}/live_api/home/list"
        // Public catalog endpoint: MUST NOT send guest cookies!
        val bodyText = httpGetPublicApiJson(url, referer = KuaishouCookieHelper.KUAISHOU_LIVE_REFERER)
        val root = KuaishouInitialStateParser.lenientJson.parseToJsonElement(bodyText) as? JsonObject
            ?: throw IOException("快手热门直播列表格式无效")
        val dataObj = root.objectOrNull("data") ?: root

        val groups = dataObj.arrayOrNull("list") ?: return@runCatchingSuspend emptyList()
        val now = clockMs()
        val seenLowerIds = HashSet<String>()
        val rooms = ArrayList<LiveRoom>(48)

        for (groupElem in groups) {
            val groupObj = groupElem as? JsonObject ?: continue
            val gameLiveInfoList = groupObj.arrayOrNull("gameLiveInfo")
            if (gameLiveInfoList != null) {
                for (gliElem in gameLiveInfoList) {
                    val gliObj = gliElem as? JsonObject ?: continue
                    val fallbackArea = gliObj.stringOrEmpty("gameName").trim()
                    val liveInfoList = gliObj.arrayOrNull("liveInfo") ?: continue
                    for (cardElem in liveInfoList) {
                        val cardObj = cardElem as? JsonObject ?: continue
                        val room = parseLiveFeedCard(cardObj, fallbackAreaName = fallbackArea, nowMs = now)
                            ?: continue
                        if (seenLowerIds.add(room.roomId.lowercase())) {
                            rooms.add(room)
                        }
                    }
                }
            } else {
                // Graceful fallback if group directly holds liveInfo or room card fields
                val directList = groupObj.arrayOrNull("liveInfo")
                if (directList != null) {
                    for (cardElem in directList) {
                        val cardObj = cardElem as? JsonObject ?: continue
                        val room = parseLiveFeedCard(cardObj, fallbackAreaName = "", nowMs = now) ?: continue
                        if (seenLowerIds.add(room.roomId.lowercase())) {
                            rooms.add(room)
                        }
                    }
                } else if (groupObj.objectOrNull("author") != null) {
                    val room = parseLiveFeedCard(groupObj, fallbackAreaName = "", nowMs = now)
                    if (room != null && seenLowerIds.add(room.roomId.lowercase())) {
                        rooms.add(room)
                    }
                }
            }
        }
        rooms
    }

    override suspend fun getCategories(): Result<List<LiveCategoryGroup>> = runCatchingSuspend {
        val now = clockMs()
        val existing = cachedCategories
        if (!existing.isNullOrEmpty() && (now - categoriesFetchedAtMs) < CATEGORY_CACHE_TTL_MS) {
            return@runCatchingSuspend existing
        }

        val fetchedGroups = coroutineScope {
            FIXED_CATEGORY_GROUPS.map { (groupId, groupName) ->
                async {
                    val url = "${liveBaseUrl.trimEnd('/')}/live_api/category/data" +
                        "?type=$groupId&page=1&size=30"
                    // Public category endpoint: MUST NOT send guest cookies!
                    val bodyText = httpGetPublicApiJson(
                        url = url,
                        referer = "${liveBaseUrl.trimEnd('/')}/cate/"
                    )
                    val children = parseCategoryDataChildren(
                        rawBody = bodyText,
                        parentId = groupId,
                        parentName = groupName
                    )
                    LiveCategoryGroup(
                        platform = Platform.KUAISHOU,
                        id = groupId,
                        name = groupName,
                        children = children
                    )
                }
            }.awaitAll()
        }

        if (fetchedGroups.all { it.children.isEmpty() }) {
            throw IOException("快手直播分类列表为空")
        }

        cachedCategories = fetchedGroups
        categoriesFetchedAtMs = clockMs()
        fetchedGroups
    }

    override suspend fun getCategoryRooms(
        category: LiveCategory,
        page: Int
    ): Result<List<LiveRoom>> = runCatchingSuspend {
        val safePage = page.coerceAtLeast(1)
        val catId = category.id.trim()
        require(catId.isNotEmpty()) { "快手分区 ID 不能为空" }

        val board = if (catId.length < 7) "gameboard" else "non-gameboard"
        val isNonGameboard = board == "non-gameboard"

        var cursorToSend = ""
        val previouslySeenLowerIds = HashSet<String>()

        synchronized(paginationLock) {
            val state = categoryPaginationMap.getOrPut(catId) { CategoryPaginationState() }
            if (safePage == 1) {
                state.reset()
            } else {
                if (state.hasMoreByPage[safePage - 1] == false) {
                    return@runCatchingSuspend emptyList()
                }
                if (isNonGameboard) {
                    cursorToSend = state.nextCursorByPage[safePage]
                        ?: state.nextCursorByPage.entries
                            .filter { it.key < safePage }
                            .maxByOrNull { it.key }
                            ?.value
                            .orEmpty()
                }
                for ((p, ids) in state.seenLowerIdsByPage) {
                    if (p < safePage) {
                        previouslySeenLowerIds.addAll(ids)
                    }
                }
            }
            trimMapBoundsLocked(categoryPaginationMap, MAX_CATEGORY_PAGINATION_STATES)
        }

        val url = buildString {
            append(liveBaseUrl.trimEnd('/'))
            append("/live_api/").append(board).append("/list")
            append("?filterType=0&pageSize=20")
            append("&gameId=").append(urlEncode(catId))
            append("&page=").append(safePage)
            if (isNonGameboard && cursorToSend.isNotEmpty()) {
                append("&cursor=").append(urlEncode(cursorToSend))
            }
        }

        // Public category room list endpoint: MUST NOT send guest cookies!
        val bodyText = httpGetPublicApiJson(
            url = url,
            referer = "${liveBaseUrl.trimEnd('/')}/cate/${urlEncode(catId)}"
        )
        val root = KuaishouInitialStateParser.lenientJson.parseToJsonElement(bodyText) as? JsonObject
            ?: throw IOException("快手分区直播列表格式无效")
        val dataObj = root.objectOrNull("data") ?: root

        val nextCursor = dataObj.stringOrEmpty("cursor").trim()
        val hasMore = if ("hasMore" in dataObj) dataObj.boolOrFalse("hasMore") else true
        val rawList = dataObj.arrayOrNull("list") ?: JsonArray(emptyList())

        val now = clockMs()
        val pageSeenLowerIds = HashSet<String>()
        val rooms = ArrayList<LiveRoom>(rawList.size)

        for (elem in rawList) {
            val cardObj = elem as? JsonObject ?: continue
            val room = parseLiveFeedCard(
                cardObj = cardObj,
                fallbackAreaName = category.name,
                nowMs = now
            ) ?: continue
            val lowerId = room.roomId.lowercase()
            if (lowerId !in previouslySeenLowerIds && pageSeenLowerIds.add(lowerId)) {
                rooms.add(room)
            }
        }

        synchronized(paginationLock) {
            val state = categoryPaginationMap.getOrPut(catId) { CategoryPaginationState() }
            state.hasMoreByPage[safePage] = hasMore && rawList.isNotEmpty()
            if (nextCursor.isNotEmpty()) {
                state.nextCursorByPage[safePage + 1] = nextCursor
            }
            state.seenLowerIdsByPage[safePage] = pageSeenLowerIds
        }

        rooms
    }

    override suspend fun searchRooms(
        keyword: String,
        page: Int
    ): Result<List<LiveRoom>> = runCatchingSuspend {
        val trimmed = keyword.trim()
        if (trimmed.isEmpty()) return@runCatchingSuspend emptyList()
        val safePage = page.coerceAtLeast(1)

        // Direct share short-link, prefixed token, or Kuaishou/Gifshow URL resolution
        val directTargetId = extractDirectKuaishouTargetOrNull(trimmed)
        if (directTargetId != null) {
            if (safePage > 1) return@runCatchingSuspend emptyList()
            val detail = getRoomDetail(directTargetId).getOrThrow()
            return@runCatchingSuspend listOf(detail)
        }

        val userAuth = resolveEffectiveUserAuth()
        val rawUserCookie = userAuth?.sanitizedCookie.orEmpty()
        val isAuthenticated = userAuth != null
        val kwKey = trimmed.lowercase()

        val prevAuthorUssid: String
        val prevLiveUssid: String
        synchronized(paginationLock) {
            if (safePage == 1) {
                prevAuthorUssid = ""
                prevLiveUssid = ""
            } else {
                prevAuthorUssid = searchUssidCache["author:$kwKey#$safePage"].orEmpty()
                prevLiveUssid = searchUssidCache["live:$kwKey#$safePage"].orEmpty()
            }
        }

        val encodedKw = urlEncode(trimmed)
        val searchReferer = "${liveBaseUrl.trimEnd('/')}/search?keyword=$encodedKw"
        // Preserve literal `&lssid=` even when prevAuthorUssid is empty!
        val authorUrl = "${liveBaseUrl.trimEnd('/')}/live_api/search/author" +
            "?keyword=$encodedKw&page=$safePage&lssid=${urlEncode(prevAuthorUssid)}"

        coroutineScope {
            val liveStreamDeferred = if (isAuthenticated) {
                async {
                    runCatching {
                        val liveSearchUrl = "${liveBaseUrl.trimEnd('/')}/live_api/search/liveStream" +
                            "?keyword=$encodedKw&page=$safePage&pageSize=20&lssid=${urlEncode(prevLiveUssid)}"
                        val liveBody = httpGetApiJson(
                            url = liveSearchUrl,
                            referer = searchReferer,
                            cookieHeader = rawUserCookie
                        )
                        parseSearchLiveStreamJson(liveBody, kwKey, safePage)
                    }.getOrDefault(emptyList())
                }
            } else {
                null
            }

            // Guest search MUST NOT send guest cookies! Only send user cookie if authenticated.
            val authorBody = httpGetApiJson(
                url = authorUrl,
                referer = searchReferer,
                cookieHeader = if (isAuthenticated) rawUserCookie else null
            )
            val authorRooms = parseSearchAuthorJson(authorBody, kwKey, safePage)
            val liveStreamRooms = liveStreamDeferred?.await().orEmpty()

            if (liveStreamRooms.isEmpty()) {
                authorRooms
            } else {
                val merged = ArrayList<LiveRoom>(liveStreamRooms.size + authorRooms.size)
                val seen = HashSet<String>()
                for (r in liveStreamRooms) {
                    if (seen.add(r.roomId.lowercase())) {
                        merged.add(r)
                    }
                }
                for (r in authorRooms) {
                    if (seen.add(r.roomId.lowercase())) {
                        merged.add(r)
                    }
                }
                merged.sortedBy { if (it.status == LiveStatus.LIVE) 0 else 1 }
            }
        }
    }

    override suspend fun getRoomDetail(roomId: String): Result<LiveRoom> = runCatchingSuspend {
        fetchRoomSnapshot(roomId).room
    }

    override suspend fun resolvePlayableStream(
        roomId: String,
        preferredQualityId: String?,
        preferredLineId: String?
    ): Result<PlayableStream> = runCatchingSuspend {
        val snapshot = fetchRoomSnapshot(roomId)
        if (snapshot.room.status == LiveStatus.OFFLINE) {
            throw IllegalStateException("快手主播当前未开播 (${snapshot.room.streamerName})")
        }
        buildPlayableStreamFromSnapshot(
            requestedRoomId = roomId.trim(),
            snapshot = snapshot,
            preferredQualityId = preferredQualityId,
            preferredLineId = preferredLineId
        )
    }

    override fun createDanmakuClient(room: LiveRoom): DanmakuClient =
        KuaishouDanmakuClient(
            room = room,
            extractor = this,
            httpClient = httpClient,
            authStore = authStore
        )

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
        var rawCookie = authStore?.getCookie(Platform.KUAISHOU).orEmpty()
        var sanitizedCookie = KuaishouCookieHelper.sanitizeCookieHeader(rawCookie)
        if (!KuaishouCookieHelper.hasAuthenticatedToken(sanitizedCookie)) {
            return DanmakuSendResult.AuthRequired("请先登录快手账号后再发送弹幕")
        }
        // If only passToken is stored without live web_st, run existing 2-hop STS renewal once.
        if (!KuaishouCookieHelper.hasLiveWebSt(sanitizedCookie)) {
            val check = runCatchingSuspend {
                inspectAndRenewSession(sanitizedCookie, allowRenewal = true)
            }.getOrNull()
            if (check is PlatformSessionCheckResult.Valid && !check.updatedCookie.isNullOrBlank()) {
                authStore?.updateCookieIfMatch(Platform.KUAISHOU, rawCookie, check.updatedCookie)
                rawCookie = check.updatedCookie
                sanitizedCookie = KuaishouCookieHelper.sanitizeCookieHeader(rawCookie)
            } else if (check is PlatformSessionCheckResult.Expired) {
                authStore?.notifyAuthAnomaly(Platform.KUAISHOU, rawCookie, "ks_send_danmaku_expired")
                return DanmakuSendResult.AuthExpired(check.reason)
            }
        }

        val roomIdForReferer = room.realRoomId.ifBlank { room.roomId }.trim()
        val liveStreamId = room.extraData["liveStreamId"]?.trim().orEmpty().ifEmpty {
            runCatchingSuspend { resolveLiveStreamId(roomIdForReferer) }.getOrDefault("").trim()
        }
        if (liveStreamId.isEmpty()) {
            return DanmakuSendResult.Rejected("当前快手直播间未开播或未能获取 liveStreamId")
        }

        val payload = buildJsonObject {
            put("liveStreamId", liveStreamId)
            put("content", trimmed)
            put("color", "")
        }.toString()
        val kww = KuaishouCookieHelper.getCookieValue(sanitizedCookie, "kwfv1")
            ?: KuaishouCookieHelper.getCookieValue(sanitizedCookie, "kww")
            ?: ""
        val endpoint = "${liveBaseUrl.trimEnd('/')}/live_api/liveroom/sendComment"

        return try {
            val (httpCode, responseBody) = withContext(Dispatchers.IO) {
                val reqBuilder = Request.Builder()
                    .url(endpoint)
                    .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                    .header("User-Agent", KuaishouCookieHelper.KUAISHOU_DESKTOP_UA)
                    .header("Accept", "application/json, text/plain, */*")
                    .header("Accept-Language", KuaishouCookieHelper.ACCEPT_LANGUAGE_ZH)
                    .header("Origin", liveBaseUrl.trimEnd('/'))
                    .header("Referer", "${liveBaseUrl.trimEnd('/')}/u/$roomIdForReferer")
                    .header("Cookie", sanitizedCookie)
                if (kww.isNotBlank()) {
                    reqBuilder.header("Kww", kww)
                }
                httpClient.newCall(reqBuilder.build()).useCancellable { resp ->
                    resp.code to resp.body.readUtf8Limited(MAX_API_JSON_BYTES, "快手发弹幕响应")
                }
            }
            if (httpCode == 401 || httpCode == 403) {
                authStore?.notifyAuthAnomaly(Platform.KUAISHOU, rawCookie, "ks_send_danmaku_http_$httpCode")
                return DanmakuSendResult.AuthExpired("快手登录状态已失效，请重新登录")
            }
            if (httpCode !in 200..299) {
                return DanmakuSendResult.NetworkError("发送失败 (HTTP $httpCode)")
            }
            parseSendCommentResponse(responseBody, rawCookie)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            DanmakuSendResult.NetworkError("发送失败: ${t.message ?: "网络异常"}")
        }
    }

    internal fun parseSendCommentResponse(bodyText: String, rawCookie: String): DanmakuSendResult {
        val root = runCatching {
            KuaishouInitialStateParser.lenientJson.parseToJsonElement(bodyText) as? JsonObject
        }.getOrNull()
            ?: return DanmakuSendResult.NetworkError("快手发送响应格式异常")
        val data = root.objectOrNull("data")
        val result = data?.intOrNull("result") ?: root.intOrNull("result") ?: -1
        val errorMsg = data?.stringOrEmpty("error_msg")
            ?.ifBlank { data.stringOrEmpty("message") }
            ?.ifBlank { root.stringOrEmpty("error_msg") }
            ?.ifBlank { root.stringOrEmpty("message") }
            .orEmpty()
            .trim()

        return when (result) {
            1 -> DanmakuSendResult.Success(
                serverMessageId = data?.stringOrEmpty("commentId").orEmpty()
            )
            2 -> DanmakuSendResult.RateLimited(
                message = errorMsg.ifBlank { "发言过快，请稍后再试" },
                retryAfterMs = 3_000L
            )
            601, 109, 10000 -> {
                authStore?.notifyAuthAnomaly(Platform.KUAISHOU, rawCookie, "ks_send_danmaku_$result")
                DanmakuSendResult.AuthExpired(
                    errorMsg.ifBlank { "快手登录状态已失效，请重新登录" }
                )
            }
            671, 677 -> DanmakuSendResult.Rejected(errorMsg.ifBlank { "主播当前未开播" })
            400002 -> DanmakuSendResult.Rejected(errorMsg.ifBlank { "触发快手安全验证，请稍后重试" })
            else -> DanmakuSendResult.Rejected(
                errorMsg.ifBlank { "快手弹幕发送失败 (result=$result)" }
            )
        }
    }

    override suspend fun createQrLoginSession(): Result<QrLoginSession> =
        qrLoginClient.createQrLoginSession()

    override suspend fun pollQrLoginSession(session: QrLoginSession): Result<QrPollStatus> =
        qrLoginClient.pollQrLoginSession(session)

    override suspend fun enrichSavedCookie(rawCookie: String): String {
        if (rawCookie.isBlank()) return ""
        val cookieMap = KuaishouCookieHelper.parseCookieMap(rawCookie)
        if (cookieMap.isEmpty()) return ""

        KuaishouCookieHelper.ensureBaseEnvironmentCookies(cookieMap, clockMs())
        val normalized = KuaishouCookieHelper.formatCookieMap(cookieMap)
        if (!KuaishouCookieHelper.hasAuthenticatedToken(normalized)) {
            return normalized
        }
        // Only run 2-hop STS exchange inside enrichSavedCookie when WebView/manual import captured
        // passToken without kuaishou.live.web_st or kuaishou.live.web_ph; otherwise leave the single
        // online userinfo check to PlatformSessionCoordinator.verifyPlatformSession.
        val hasCompleteLiveTokens = KuaishouCookieHelper.hasLiveWebSt(normalized) &&
            !cookieMap["kuaishou.live.web_ph"].isNullOrBlank()
        if (hasCompleteLiveTokens) {
            return normalized
        }

        val checkResult = try {
            inspectAndRenewSession(normalized, allowRenewal = true)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }

        return when (checkResult) {
            is PlatformSessionCheckResult.Valid ->
                checkResult.updatedCookie?.takeIf { it.isNotBlank() } ?: normalized
            else -> normalized
        }
    }

    override suspend fun inspectAndRenewSession(
        rawCookie: String,
        allowRenewal: Boolean
    ): PlatformSessionCheckResult {
        if (rawCookie.isBlank()) return PlatformSessionCheckResult.NotLoggedIn

        val baseCookieMap = KuaishouCookieHelper.parseCookieMap(rawCookie)
        val normalizedCookie = KuaishouCookieHelper.formatCookieMap(baseCookieMap)
        if (!KuaishouCookieHelper.hasAuthenticatedToken(normalizedCookie)) {
            return PlatformSessionCheckResult.InvalidFormat(
                "缺少快手核心登录凭证 passToken / kuaishou.live.web_st"
            )
        }

        val prevNick = KuaishouCookieHelper.extractDecodedNickname(normalizedCookie)
        val prevUid = KuaishouCookieHelper.extractUserId(normalizedCookie)

        // Step 1: Verify short-lived `kuaishou.live.web_st` via lightweight JSON POST /live_api/baseuser/userinfo
        if (KuaishouCookieHelper.hasLiveWebSt(normalizedCookie)) {
            when (val step1 = checkLiveUserInfoSession(baseCookieMap)) {
                is UserInfoCheckOutcome.Active -> {
                    val updatedMap = LinkedHashMap<String, String>(baseCookieMap)
                    PlatformCookieUtils.applySetCookieHeaders(
                        target = updatedMap,
                        setCookieHeaders = step1.setCookies,
                        honorDeletions = false,
                        protectedKeys = PROTECTED_RENEWAL_COOKIE_KEYS
                    )
                    if (step1.ownerId.isNotBlank() && prevUid.isEmpty()) {
                        updatedMap["userId"] = step1.ownerId
                    }
                    if (step1.ownerName.isNotBlank()) {
                        updatedMap["userName"] = KuaishouCookieHelper.encodeCookieComponent(step1.ownerName)
                    }
                    val candidateCookie = KuaishouCookieHelper.formatCookieMap(updatedMap)
                    val ifChanged = if (candidateCookie != rawCookie.trim()) candidateCookie else null
                    return PlatformSessionCheckResult.Valid(
                        updatedCookie = ifChanged,
                        autoRenewed = false,
                        accountName = step1.ownerName.ifBlank { prevNick },
                        accountId = step1.ownerId.ifBlank { prevUid }
                    )
                }

                is UserInfoCheckOutcome.TransientFailure ->
                    return PlatformSessionCheckResult.TransientError(step1.reason)

                is UserInfoCheckOutcome.AuthExpired -> {
                    // Proceed to Step 2 silent passToken STS renewal
                }
            }
        }

        // Step 2: Silent renewal via `passToken` 2-hop STS exchange (zero HTML SSR, zero sig4)
        if (!allowRenewal || !KuaishouCookieHelper.hasPassToken(normalizedCookie)) {
            return PlatformSessionCheckResult.Expired(
                reason = "快手直播会话已过期，请重新登录",
                previousAccountName = prevNick,
                previousAccountId = prevUid
            )
        }

        // Work strictly on an isolated temporary cookie map so server `Max-Age=0` deletions never pollute rawCookie
        val tempCookieMap = LinkedHashMap<String, String>(baseCookieMap)
        KuaishouCookieHelper.ensureBaseEnvironmentCookies(tempCookieMap, clockMs())

        // Step 2.1: POST id.kuaishou.com/pass/kuaishou/login/passToken
        val passTokenReq = Request.Builder()
            .url(passTokenLoginUrl)
            .post(PASSTOKEN_LOGIN_FORM_BODY.toRequestBody(FORM_URLENCODED_MEDIA_TYPE))
            .header("User-Agent", KuaishouCookieHelper.KUAISHOU_DESKTOP_UA)
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", KuaishouCookieHelper.ACCEPT_LANGUAGE_ZH)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("Origin", KuaishouCookieHelper.KUAISHOU_LIVE_ORIGIN)
            .header("Referer", KuaishouCookieHelper.KUAISHOU_LIVE_REFERER)
            .header("Cookie", KuaishouCookieHelper.formatCookieMap(tempCookieMap))
            .build()

        val (passTokenCode, passTokenBody, passTokenSetCookies) = try {
            withContext(Dispatchers.IO) {
                noRedirectClient.newCall(passTokenReq).useCancellable { resp ->
                    val setCookies = resp.headers("Set-Cookie")
                    val bytes = resp.body.bytes()
                    if (bytes.size > MAX_API_JSON_BYTES) {
                        throw IOException("快手换票响应超限 (${bytes.size} bytes)")
                    }
                    Triple(resp.code, String(bytes, Charsets.UTF_8), setCookies)
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val safeReason = LogSanitizer.sanitize(t.message ?: t::class.simpleName ?: "network error")
            return PlatformSessionCheckResult.TransientError("快手换票请求异常: $safeReason")
        }

        if (passTokenCode !in 200..299) {
            return PlatformSessionCheckResult.TransientError("快手换票服务异常 (HTTP $passTokenCode)")
        }

        val passTokenJson = runCatching {
            KuaishouInitialStateParser.lenientJson.parseToJsonElement(passTokenBody) as? JsonObject
        }.getOrNull() ?: return PlatformSessionCheckResult.TransientError("快手换票响应格式异常")

        val passResult = passTokenJson.intOrNull("result") ?: -1
        if (passResult == PASSTOKEN_EXPIRED_RESULT_CODE) {
            return PlatformSessionCheckResult.Expired(
                reason = "快手登录凭证已过期，请重新登录",
                previousAccountName = prevNick,
                previousAccountId = prevUid
            )
        }
        if (passResult != 1) {
            return PlatformSessionCheckResult.TransientError("快手换票暂不可用 (result=$passResult)")
        }

        PlatformCookieUtils.applySetCookieHeaders(
            target = tempCookieMap,
            setCookieHeaders = passTokenSetCookies,
            honorDeletions = false,
            protectedKeys = PROTECTED_RENEWAL_COOKIE_KEYS
        )
        absorbPassTokenJsonFields(passTokenJson, tempCookieMap)

        // Step 2.2: 2-hop STS cookie exchange using noRedirectClient (STRICTLY never visiting `/` HTML homepage!)
        val stsUrl = passTokenJson.stringOrEmpty("stsUrl").trim()
        try {
            if (stsUrl.isNotEmpty() && isTrustedStsUrl(stsUrl)) {
                executeTwoHopStsExchange(stsUrl, tempCookieMap)
            } else {
                val effectiveLiveOrigin = resolveEffectiveLiveOrigin()
                val liveRoot = "$effectiveLiveOrigin/"
                val stsCallbackTarget = "$effectiveLiveOrigin/rest/infra/sts" +
                    "?followUrl=${urlEncode(liveRoot)}&setRootDomain=false"
                val separator = if (passTokenLoginUrl.contains('?')) '&' else '?'
                val hop1Url = "$passTokenLoginUrl${separator}callback=${urlEncode(stsCallbackTarget)}" +
                    "&sid=${KuaishouQrLoginClient.SID_KUAISHOU_LIVE_WEB}"
                executeTwoHopStsExchange(hop1Url, tempCookieMap)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val safeReason = LogSanitizer.sanitize(t.message ?: t::class.simpleName ?: "STS error")
            return PlatformSessionCheckResult.TransientError("快手 STS 换票异常: $safeReason")
        }

        // Step 2.3: Re-verify newly minted `kuaishou.live.web_st` via POST /live_api/baseuser/userinfo
        return when (val recheck = checkLiveUserInfoSession(tempCookieMap)) {
            is UserInfoCheckOutcome.Active -> {
                PlatformCookieUtils.applySetCookieHeaders(
                    target = tempCookieMap,
                    setCookieHeaders = recheck.setCookies,
                    honorDeletions = false,
                    protectedKeys = PROTECTED_RENEWAL_COOKIE_KEYS
                )
                val existingUid = KuaishouCookieHelper.extractUserId(
                    KuaishouCookieHelper.formatCookieMap(tempCookieMap)
                )
                if (recheck.ownerId.isNotBlank() && existingUid.isEmpty()) {
                    tempCookieMap["userId"] = recheck.ownerId
                }
                if (recheck.ownerName.isNotBlank()) {
                    tempCookieMap["userName"] = KuaishouCookieHelper.encodeCookieComponent(recheck.ownerName)
                }
                val mergedCookie = KuaishouCookieHelper.formatCookieMap(tempCookieMap)
                synchronized(ssrCacheLock) {
                    ssrSnapshotCache.clear()
                }
                PlatformSessionCheckResult.Valid(
                    updatedCookie = mergedCookie,
                    autoRenewed = true,
                    accountName = recheck.ownerName.ifBlank { prevNick },
                    accountId = recheck.ownerId.ifBlank {
                        KuaishouCookieHelper.extractUserId(mergedCookie).ifBlank { prevUid }
                    }
                )
            }

            else -> PlatformSessionCheckResult.TransientError("快手换票复验未通过")
        }
    }

    /**
     * Resolves the effective authenticated user cookie for outbound Kuaishou requests:
     * - Immediately returns `null` (fast guest bypass) when [PlatformAuthHealth.hasExpiredAlert] is `true`.
     * - If the stored cookie carries `passToken` without `kuaishou.live.web_st`, executes an inline
     *   [inlineRenewalMutex]-protected [inspectAndRenewSession] once and atomically persists via
     *   [PlatformAuthStore.updateCookieIfMatch].
     */
    internal suspend fun resolveEffectiveUserAuth(): ResolvedUserAuth? {
        if (authStore?.getAuthHealth(Platform.KUAISHOU)?.hasExpiredAlert == true) {
            return null
        }
        val rawStored = authStore?.getCookie(Platform.KUAISHOU).orEmpty()
        if (rawStored.isBlank()) return null
        val sanitized = KuaishouCookieHelper.sanitizeCookieHeader(rawStored)
        if (!KuaishouCookieHelper.hasAuthenticatedToken(sanitized)) return null
        if (KuaishouCookieHelper.hasLiveWebSt(sanitized)) {
            return ResolvedUserAuth(
                rawStoredCookie = rawStored,
                sanitizedCookie = sanitized
            )
        }

        return inlineRenewalMutex.withLock {
            if (authStore?.getAuthHealth(Platform.KUAISHOU)?.hasExpiredAlert == true) {
                return@withLock null
            }
            val latestRaw = authStore?.getCookie(Platform.KUAISHOU).orEmpty()
            if (latestRaw.isBlank()) return@withLock null
            val latestSanitized = KuaishouCookieHelper.sanitizeCookieHeader(latestRaw)
            if (!KuaishouCookieHelper.hasAuthenticatedToken(latestSanitized)) return@withLock null
            if (KuaishouCookieHelper.hasLiveWebSt(latestSanitized)) {
                return@withLock ResolvedUserAuth(
                    rawStoredCookie = latestRaw,
                    sanitizedCookie = latestSanitized
                )
            }
            if (!KuaishouCookieHelper.hasPassToken(latestSanitized)) {
                return@withLock null
            }

            when (val renewal = inspectAndRenewSession(latestSanitized, allowRenewal = true)) {
                is PlatformSessionCheckResult.Valid -> {
                    val renewedCookie = renewal.updatedCookie?.takeIf { it.isNotBlank() } ?: latestSanitized
                    val updated = authStore?.updateCookieIfMatch(
                        Platform.KUAISHOU,
                        latestRaw,
                        renewedCookie
                    ) ?: false
                    val effectiveRaw = if (updated) {
                        renewedCookie
                    } else {
                        authStore?.getCookie(Platform.KUAISHOU)?.takeIf { it.isNotBlank() } ?: renewedCookie
                    }
                    val effectiveSanitized = KuaishouCookieHelper.sanitizeCookieHeader(effectiveRaw)
                    if (KuaishouCookieHelper.hasAuthenticatedToken(effectiveSanitized)) {
                        ResolvedUserAuth(
                            rawStoredCookie = effectiveRaw,
                            sanitizedCookie = effectiveSanitized
                        )
                    } else {
                        null
                    }
                }

                is PlatformSessionCheckResult.Expired -> {
                    authStore?.notifyAuthAnomaly(
                        Platform.KUAISHOU,
                        latestRaw,
                        AUTH_ANOMALY_REASON_DEGRADED
                    )
                    null
                }

                else -> null
            }
        }
    }

    private sealed interface UserInfoCheckOutcome {
        data class Active(
            val ownerId: String,
            val ownerName: String,
            val setCookies: List<String>
        ) : UserInfoCheckOutcome

        data class AuthExpired(val code: Int) : UserInfoCheckOutcome
        data class TransientFailure(val reason: String) : UserInfoCheckOutcome
    }

    private suspend fun checkLiveUserInfoSession(
        cookieMap: Map<String, String>
    ): UserInfoCheckOutcome {
        val cookieHeader = KuaishouCookieHelper.formatCookieMap(cookieMap)
        val reqBuilder = Request.Builder()
            .url(userinfoUrl)
            .post("{}".toRequestBody(JSON_MEDIA_TYPE))
            .header("Content-Type", "application/json;charset=UTF-8")
            .header("Origin", KuaishouCookieHelper.KUAISHOU_LIVE_ORIGIN)
            .header("Referer", KuaishouCookieHelper.KUAISHOU_LIVE_REFERER)
            .header("User-Agent", KuaishouCookieHelper.KUAISHOU_DESKTOP_UA)
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", KuaishouCookieHelper.ACCEPT_LANGUAGE_ZH)
        if (cookieHeader.isNotEmpty()) {
            reqBuilder.header("Cookie", cookieHeader)
        }

        val (statusCode, bodyText, setCookies) = try {
            withContext(Dispatchers.IO) {
                noRedirectClient.newCall(reqBuilder.build()).useCancellable { resp ->
                    val respSetCookies = resp.headers("Set-Cookie")
                    val bytes = resp.body.bytes()
                    if (bytes.size > MAX_API_JSON_BYTES) {
                        throw IOException("快手会话校验响应超限 (${bytes.size} bytes)")
                    }
                    Triple(resp.code, String(bytes, Charsets.UTF_8), respSetCookies)
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val safeMsg = LogSanitizer.sanitize(t.message ?: t::class.simpleName ?: "network error")
            return UserInfoCheckOutcome.TransientFailure("快手会话校验网络异常: $safeMsg")
        }

        if (statusCode !in 200..299) {
            return UserInfoCheckOutcome.TransientFailure("快手会话校验服务异常 (HTTP $statusCode)")
        }

        val root = runCatching {
            KuaishouInitialStateParser.lenientJson.parseToJsonElement(bodyText) as? JsonObject
        }.getOrNull() ?: return UserInfoCheckOutcome.TransientFailure("快手会话校验响应非预期 JSON")

        val topResult = root.intOrNull("result")
        val dataObj = root.objectOrNull("data") ?: root
        val dataResult = dataObj.intOrNull("result")
        val kshellResult = dataObj.objectOrNull("kshellBalance")?.intOrNull("result")

        if (kshellResult == USERINFO_EXPIRED_KSHELL_CODE ||
            topResult == USERINFO_UNAUTHENTICATED_CODE ||
            dataResult == USERINFO_UNAUTHENTICATED_CODE ||
            topResult == USERINFO_EXPIRED_KSHELL_CODE ||
            dataResult == USERINFO_EXPIRED_KSHELL_CODE
        ) {
            val code = kshellResult ?: dataResult ?: topResult ?: USERINFO_EXPIRED_KSHELL_CODE
            return UserInfoCheckOutcome.AuthExpired(code)
        }

        val ownerInfo = dataObj.objectOrNull("ownerInfo")
        val rawOwnerId = ownerInfo?.stringOrEmpty("id")?.trim().orEmpty()
            .ifEmpty { ownerInfo?.stringOrEmpty("userId")?.trim().orEmpty() }
            .ifEmpty { ownerInfo?.stringOrEmpty("principalId")?.trim().orEmpty() }
        val ownerId = rawOwnerId.takeIf {
            it.isNotEmpty() &&
                it != "0" &&
                !it.equals("null", ignoreCase = true) &&
                !it.equals("undefined", ignoreCase = true)
        }.orEmpty()

        if (ownerId.isNotEmpty()) {
            val rawName = ownerInfo?.stringOrEmpty("name")?.trim().orEmpty()
                .ifEmpty { ownerInfo?.stringOrEmpty("userName")?.trim().orEmpty() }
            val cleanName = rawName.takeIf {
                it.isNotEmpty() &&
                    !it.equals("null", ignoreCase = true) &&
                    !it.equals("undefined", ignoreCase = true)
            }.orEmpty()
            return UserInfoCheckOutcome.Active(
                ownerId = ownerId,
                ownerName = cleanName,
                setCookies = setCookies
            )
        }

        return UserInfoCheckOutcome.TransientFailure("快手会话校验响应缺少用户信息")
    }

    private fun absorbPassTokenJsonFields(
        json: JsonObject,
        targetMap: MutableMap<String, String>
    ) {
        for (field in PASSTOKEN_JSON_COOKIE_FIELDS) {
            val value = json.stringOrEmpty(field).trim()
            if (value.isNotEmpty() &&
                value != "0" &&
                !value.equals("null", ignoreCase = true) &&
                !value.equals("deleted", ignoreCase = true)
            ) {
                targetMap[field] = value
            }
        }
        for ((key, elem) in json) {
            if (elem is JsonPrimitive && elem.isString) {
                val value = elem.content.trim()
                if (value.isNotEmpty() &&
                    !value.equals("deleted", ignoreCase = true) &&
                    (key.endsWith("_st") || key.endsWith("_ph") || key.endsWith(".at"))
                ) {
                    targetMap[key] = value
                }
            }
        }
    }

    /**
     * Executes up to 2 non-redirecting STS GET hops (`passToken` -> `/rest/infra/sts`),
     * harvesting `kuaishou.live.web_st`, `kuaishou.live.web_ph`, and `userId` while strictly
     * refusing to follow any redirect onto `/` HTML homepage or `/u/...` SSR pages.
     */
    private suspend fun executeTwoHopStsExchange(
        initialUrl: String,
        targetCookieMap: MutableMap<String, String>
    ) {
        withContext(Dispatchers.IO) {
            var currentUrl = initialUrl.toHttpUrlOrNull()
                ?: throw IOException("无效的快手 STS 换票地址")

            for (hop in 0 until 2) {
                if (!isTrustedStsHttpUrl(currentUrl) || isDisallowedHtmlExchangePath(currentUrl)) {
                    break
                }

                val cookieHeader = KuaishouCookieHelper.formatCookieMap(targetCookieMap)
                val reqBuilder = Request.Builder()
                    .url(currentUrl)
                    .get()
                    .header("User-Agent", KuaishouCookieHelper.KUAISHOU_DESKTOP_UA)
                    .header("Accept", "application/json, text/plain, */*")
                    .header("Accept-Language", KuaishouCookieHelper.ACCEPT_LANGUAGE_ZH)
                    .header("Referer", KuaishouCookieHelper.KUAISHOU_LIVE_REFERER)
                if (cookieHeader.isNotEmpty()) {
                    reqBuilder.header("Cookie", cookieHeader)
                }

                val nextUrl: HttpUrl? = noRedirectClient.newCall(reqBuilder.build()).useCancellable { resp ->
                    PlatformCookieUtils.applySetCookieHeaders(
                        target = targetCookieMap,
                        setCookieHeaders = resp.headers("Set-Cookie"),
                        honorDeletions = false,
                        protectedKeys = PROTECTED_RENEWAL_COOKIE_KEYS
                    )
                    // Stop immediately once `/rest/infra/sts` has responded — NEVER follow its 302 to `/`!
                    if (currentUrl.encodedPath.contains("/infra/sts")) {
                        null
                    } else if (resp.code in 300..399) {
                        val location = resp.header("Location")?.trim().orEmpty()
                        if (location.isNotEmpty()) currentUrl.resolve(location) else null
                    } else {
                        null
                    }
                }

                if (nextUrl == null || !isTrustedStsHttpUrl(nextUrl) || isDisallowedHtmlExchangePath(nextUrl)) {
                    break
                }
                currentUrl = nextUrl
            }
        }
    }

    private fun resolveEffectiveLiveOrigin(): String {
        if (liveBaseUrl != DEFAULT_LIVE_BASE_URL) {
            return liveBaseUrl.trimEnd('/')
        }
        val parsedUserinfo = userinfoUrl.toHttpUrlOrNull() ?: return DEFAULT_LIVE_BASE_URL
        val isDefaultPort = (parsedUserinfo.scheme == "https" && parsedUserinfo.port == 443) ||
            (parsedUserinfo.scheme == "http" && parsedUserinfo.port == 80)
        return if (isDefaultPort) {
            "${parsedUserinfo.scheme}://${parsedUserinfo.host}"
        } else {
            "${parsedUserinfo.scheme}://${parsedUserinfo.host}:${parsedUserinfo.port}"
        }
    }

    private fun isTrustedStsUrl(rawUrl: String): Boolean {
        val parsed = rawUrl.toHttpUrlOrNull() ?: return false
        return isTrustedStsHttpUrl(parsed)
    }

    private fun isTrustedStsHttpUrl(url: HttpUrl): Boolean {
        val host = url.host.lowercase()
        val configuredHosts = setOfNotNull(
            liveBaseUrl.toHttpUrlOrNull()?.host?.lowercase(),
            idBaseUrl.toHttpUrlOrNull()?.host?.lowercase(),
            userinfoUrl.toHttpUrlOrNull()?.host?.lowercase(),
            passTokenLoginUrl.toHttpUrlOrNull()?.host?.lowercase()
        )
        if (host in configuredHosts) {
            return url.scheme.equals("https", ignoreCase = true) ||
                url.scheme.equals("http", ignoreCase = true)
        }
        if (!url.scheme.equals("https", ignoreCase = true)) return false
        return TRUSTED_STS_DOMAIN_SUFFIXES.any { suffix ->
            host == suffix || host.endsWith(".$suffix")
        }
    }

    private fun isDisallowedHtmlExchangePath(url: HttpUrl): Boolean {
        val path = url.encodedPath
        return path.isEmpty() ||
            path == "/" ||
            path.startsWith("/u/") ||
            path.startsWith("/cate") ||
            path.startsWith("/profile")
    }

    /**
     * Resolves active `liveStreamId` for [roomId] (consulting recent card metadata first, then SSR).
     */
    suspend fun resolveLiveStreamId(roomId: String): String {
        val clean = roomId.trim()
        if (clean.isEmpty()) return ""
        val principalCandidate = extractPrincipalIdFastOrNull(clean) ?: clean
        getFreshCardMetadata(principalCandidate)?.liveStreamId?.takeIf { it.isNotBlank() }?.let {
            return it
        }
        return fetchRoomSnapshot(clean).liveStreamId
    }

    // -------------------------------------------------------------------------
    // Short-Link & URL Variant Resolution (`principalId`)
    // -------------------------------------------------------------------------

    internal suspend fun resolvePrincipalId(rawInput: String): String {
        val trimmed = rawInput.trim()
        require(trimmed.isNotEmpty()) { "快手房间号或链接不能为空" }

        // 1. Prefixed synthetic tokens from RoomInputParser
        if (trimmed.startsWith("v.kuaishou.com:", ignoreCase = true)) {
            val code = trimmed.substringAfter(':').trim().trim('/')
            require(code.isNotEmpty()) { "无效的快手短链编码" }
            return followShortLinkForPrincipalId("https://v.kuaishou.com/$code")
        }
        if (trimmed.startsWith("ks_f:", ignoreCase = true)) {
            val token = trimmed.substringAfter(':').trim().trim('/')
            require(token.isNotEmpty()) { "无效的快手分享口令" }
            return followShortLinkForPrincipalId("https://www.kuaishou.com/f/$token")
        }

        // 2. Direct extraction from full URLs or share text WITHOUT network redirect (avoids www.kuaishou.com/u/ 404!)
        extractPrincipalIdFastOrNull(trimmed)?.let { return it }

        // 3. Embedded v.kuaishou.com/<code> or kuaishou.com/f/<token> URL inside share text
        SHORT_URL_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.takeIf { it.isNotEmpty() }?.let { code ->
            val embeddedUrl = extractHttpUrlSubstring(trimmed) ?: "https://v.kuaishou.com/$code"
            return followShortLinkForPrincipalId(embeddedUrl)
        }
        SHARE_F_TOKEN_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.takeIf { it.isNotEmpty() }?.let { token ->
            val embeddedUrl = extractHttpUrlSubstring(trimmed) ?: "https://www.kuaishou.com/f/$token"
            return followShortLinkForPrincipalId(embeddedUrl)
        }

        // 4. Generic http/https URL fallback
        extractHttpUrlSubstring(trimmed)?.let { anyUrl ->
            return followShortLinkForPrincipalId(anyUrl)
        }

        // 5. Plain principalId (e.g. "3xabtjri8u2svtg" or "KPL704668133")
        val normalized = trimmed.trim('/')
        if (normalized.lowercase() in RESERVED_KUAISHOU_PATHS || !PLAIN_PRINCIPAL_ID_REGEX.matches(normalized)) {
            throw IllegalArgumentException("无法从输入解析快手主播 ID: $trimmed")
        }
        return normalized
    }

    private suspend fun followShortLinkForPrincipalId(initialUrl: String): String {
        synchronized(paginationLock) {
            shortLinkCache[initialUrl]?.let { return it }
        }

        extractPrincipalIdFromSingleUrlOrNull(initialUrl)?.let { direct ->
            cacheShortLink(initialUrl, direct)
            return direct
        }

        val resolved = withContext(Dispatchers.IO) {
            var currentUrl = initialUrl.toHttpUrlOrNull()
                ?: throw IllegalArgumentException("无效的快手分享链接: $initialUrl")

            for (hop in 0 until MAX_SHORT_LINK_REDIRECT_HOPS) {
                extractPrincipalIdFromSingleUrlOrNull(currentUrl.toString())?.let { found ->
                    return@withContext found
                }

                val req = Request.Builder()
                    .url(currentUrl)
                    .get()
                    .header("User-Agent", KuaishouCookieHelper.KUAISHOU_MOBILE_UA)
                    .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    .header("Accept-Language", KuaishouCookieHelper.ACCEPT_LANGUAGE_ZH)
                    .build()

                var nextHttpUrl: HttpUrl? = null
                var extractedId: String? = null

                noRedirectClient.newCall(req).useCancellable { resp ->
                    if (resp.code in 300..399) {
                        val location = resp.header("Location")?.trim().orEmpty()
                        if (location.isNotEmpty()) {
                            // Extract principalId from Location query/path BEFORE hitting www.kuaishou.com/u/ 404 or kwai://!
                            extractedId = extractPrincipalIdFromSingleUrlOrNull(location)
                            if (extractedId == null) {
                                // Stop immediately on custom schemes like kwai://
                                if (location.startsWith("kwai://", ignoreCase = true) ||
                                    (location.contains("://") &&
                                        !location.startsWith("http://", ignoreCase = true) &&
                                        !location.startsWith("https://", ignoreCase = true))
                                ) {
                                    nextHttpUrl = null
                                } else {
                                    val candidate = currentUrl.resolve(location)
                                    if (candidate != null &&
                                        (candidate.scheme.equals("https", true) || candidate.scheme.equals("http", true))
                                    ) {
                                        extractedId = extractPrincipalIdFromSingleUrlOrNull(candidate.toString())
                                        if (extractedId == null) {
                                            nextHttpUrl = candidate
                                        }
                                    }
                                }
                            }
                        }
                    } else if (resp.isSuccessful) {
                        val bodyBytes = resp.body.bytes()
                        if (bodyBytes.size <= MAX_HTML_BYTES) {
                            val html = String(bodyBytes, Charsets.UTF_8)
                            extractedId = extractPrincipalIdFromHtmlFallback(html)
                        }
                    }
                }

                val foundId = extractedId
                if (!foundId.isNullOrBlank()) {
                    return@withContext foundId
                }
                currentUrl = nextHttpUrl ?: break
            }
            throw IOException("无法从快手短链解析直播间 ID: $initialUrl")
        }

        cacheShortLink(initialUrl, resolved)
        return resolved
    }

    private fun cacheShortLink(key: String, principalId: String) {
        synchronized(paginationLock) {
            shortLinkCache[key] = principalId
        }
    }

    // -------------------------------------------------------------------------
    // SSR Room Snapshot Fetching, Anti-Throttle Pacer & Bounded Anonymous Fallback
    // -------------------------------------------------------------------------

    private suspend fun fetchRoomSnapshot(requestedRoomId: String): SsrRoomSnapshot {
        val cleanInput = requestedRoomId.trim()
        require(cleanInput.isNotEmpty()) { "快手 roomId 不能为空" }

        val principalId = resolvePrincipalId(cleanInput)
        val cacheKey = principalId.lowercase()
        val displayRoomId = if (isSyntheticOrUrlRoomInput(cleanInput)) principalId else cleanInput

        val userAuth = resolveEffectiveUserAuth()
        val hasUserAuth = userAuth != null

        getFreshSsrSnapshot(cacheKey, hasUserAuth)?.let { cached ->
            return cached.withRequestedRoomId(displayRoomId)
        }

        return ssrPacerMutex.withLock {
            // Double-check cache inside pacer lock so concurrent getRoomDetail + resolvePlayableStream share 1 fetch
            getFreshSsrSnapshot(cacheKey, hasUserAuth)?.let { cached ->
                return@withLock cached.withRequestedRoomId(displayRoomId)
            }

            val snapshot = if (userAuth != null) {
                fetchAuthenticatedWithAnonymousFallback(principalId, userAuth)
            } else {
                fetchAnonymousWithGuestBootstrap(principalId)
            }

            synchronized(ssrCacheLock) {
                ssrSnapshotCache[cacheKey] = CachedSsrSnapshot(
                    snapshot = snapshot,
                    hasUserAuth = hasUserAuth,
                    fetchedAtMs = clockMs()
                )
                val canonicalKey = snapshot.canonicalPrincipalId.lowercase()
                if (canonicalKey != cacheKey) {
                    ssrSnapshotCache[canonicalKey] = CachedSsrSnapshot(
                        snapshot = snapshot,
                        hasUserAuth = hasUserAuth,
                        fetchedAtMs = clockMs()
                    )
                }
            }

            snapshot.withRequestedRoomId(displayRoomId)
        }
    }

    private suspend fun fetchAuthenticatedWithAnonymousFallback(
        principalId: String,
        userAuth: ResolvedUserAuth
    ): SsrRoomSnapshot {
        val sanitizedUserCookie = userAuth.sanitizedCookie
        try {
            val authedHtml = executePacedSsrGet(principalId, cookieHeader = sanitizedUserCookie)
            val parsed = parseSsrRoomHtml(
                requestedPrincipalId = principalId,
                html = authedHtml.html,
                finalUrl = authedHtml.finalUrl,
                mediaCookieHeader = sanitizedUserCookie
            )
            // If logged-in cookie triggered silent stream omission while room is live, retry once anonymously
            if (parsed.room.status == LiveStatus.LIVE && !parsed.hasAnyPlayableStream) {
                throw KuaishouRiskControlException("快手登录态未返回可用播放流，尝试匿名回退")
            }
            return parsed
        } catch (ce: CancellationException) {
            throw ce
        } catch (notFound: NoSuchElementException) {
            throw notFound
        } catch (_: KuaishouRiskControlException) {
            // Risk-control / rate-limit fallback: retry ONCE anonymously without reporting auth expiry
            return fetchAnonymousWithGuestBootstrap(principalId)
        } catch (_: Throwable) {
            // Bounded Anonymous Fallback (Pitfall P9): retry ONCE anonymously without deleting authStore cookie,
            // and passively report non-risk-control auth degradation!
            val anonSnapshot = fetchAnonymousWithGuestBootstrap(principalId)
            authStore?.notifyAuthAnomaly(
                Platform.KUAISHOU,
                userAuth.rawStoredCookie,
                AUTH_ANOMALY_REASON_DEGRADED
            )
            return anonSnapshot
        }
    }

    private suspend fun fetchAnonymousWithGuestBootstrap(principalId: String): SsrRoomSnapshot {
        val existingGuestCookie = getValidGuestCookieOrEmpty()
        try {
            val firstResp = executePacedSsrGet(
                principalId = principalId,
                cookieHeader = existingGuestCookie.ifEmpty { null }
            )
            if (existingGuestCookie.isEmpty() || firstResp.setCookies.isNotEmpty()) {
                updateGuestSessionFromSetCookies(firstResp.setCookies)
            }
            return parseSsrRoomHtml(
                requestedPrincipalId = principalId,
                html = firstResp.html,
                finalUrl = firstResp.finalUrl,
                mediaCookieHeader = null
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (riskErr: KuaishouRiskControlException) {
            // If a previously cached guest `did` hit errorType 2 / captcha, rotate guest session once
            if (existingGuestCookie.isNotEmpty()) {
                invalidateGuestSession()
                val retryResp = executePacedSsrGet(principalId = principalId, cookieHeader = null)
                updateGuestSessionFromSetCookies(retryResp.setCookies)
                return parseSsrRoomHtml(
                    requestedPrincipalId = principalId,
                    html = retryResp.html,
                    finalUrl = retryResp.finalUrl,
                    mediaCookieHeader = null
                )
            }
            throw IOException(riskErr.message ?: "快手请求受限，请稍后重试", riskErr)
        }
    }

    private suspend fun executePacedSsrGet(
        principalId: String,
        cookieHeader: String?
    ): SsrHttpResponse {
        if (ssrMinIntervalMs > 0L && lastSsrNetworkFetchAtMs > 0L) {
            val elapsed = clockMs() - lastSsrNetworkFetchAtMs
            if (elapsed in 0 until ssrMinIntervalMs) {
                delay(ssrMinIntervalMs - elapsed)
            }
        }

        val encodedId = URLEncoder.encode(principalId, Charsets.UTF_8.name()).replace("+", "%20")
        val url = "${liveBaseUrl.trimEnd('/')}/u/$encodedId"
        val reqBuilder = Request.Builder()
            .url(url)
            .get()
            .header("User-Agent", KuaishouCookieHelper.KUAISHOU_DESKTOP_UA)
            .header(
                "Accept",
                "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,image/apng,*/*;q=0.8"
            )
            .header("Accept-Language", KuaishouCookieHelper.ACCEPT_LANGUAGE_ZH)
            .header("sec-ch-ua", KuaishouCookieHelper.KUAISHOU_SEC_CH_UA)
            .header("sec-ch-ua-mobile", KuaishouCookieHelper.KUAISHOU_SEC_CH_UA_MOBILE)
            .header("sec-ch-ua-platform", KuaishouCookieHelper.KUAISHOU_SEC_CH_UA_PLATFORM)
            .header("sec-fetch-dest", "document")
            .header("sec-fetch-mode", "navigate")
            .header("sec-fetch-site", "same-origin")
            .header("sec-fetch-user", "?1")

        if (!cookieHeader.isNullOrBlank()) {
            reqBuilder.header("Cookie", cookieHeader)
        }

        return try {
            withContext(Dispatchers.IO) {
                httpClient.newCall(reqBuilder.build()).useCancellable { resp ->
                    val harvested = LinkedHashMap<String, String>()
                    KuaishouCookieHelper.absorbResponseChainCookies(resp, harvested)
                    if (!resp.isSuccessful) {
                        throw IOException("快手直播间页面加载失败 (HTTP ${resp.code})")
                    }
                    SsrHttpResponse(
                        finalUrl = resp.request.url.toString(),
                        html = resp.body.readUtf8Limited(MAX_HTML_BYTES, "快手直播间页面"),
                        setCookies = harvested
                    )
                }
            }
        } finally {
            lastSsrNetworkFetchAtMs = clockMs()
        }
    }

    private suspend fun getValidGuestCookieOrEmpty(): String = guestSessionMutex.withLock {
        val now = clockMs()
        if (guestCookieHeader.isNotEmpty() && (now - guestSessionCreatedAtMs) < GUEST_SESSION_TTL_MS) {
            guestCookieHeader
        } else {
            guestCookieHeader = ""
            guestSessionCreatedAtMs = 0L
            ""
        }
    }

    private suspend fun invalidateGuestSession() = guestSessionMutex.withLock {
        guestCookieHeader = ""
        guestSessionCreatedAtMs = 0L
    }

    private suspend fun updateGuestSessionFromSetCookies(setCookies: Map<String, String>) {
        var newDidToReport: String? = null
        guestSessionMutex.withLock {
            val now = clockMs()
            val merged = LinkedHashMap<String, String>()
            if (guestCookieHeader.isNotEmpty() && (now - guestSessionCreatedAtMs) < GUEST_SESSION_TTL_MS) {
                merged.putAll(KuaishouCookieHelper.parseCookieMap(guestCookieHeader))
            }
            val previousDid = merged["did"]
            for (allowedKey in GUEST_COOKIE_KEYS) {
                val matchedVal = setCookies[allowedKey]
                    ?: setCookies.entries.firstOrNull { it.key.equals(allowedKey, ignoreCase = true) }?.value
                if (!matchedVal.isNullOrBlank()) {
                    merged[allowedKey] = matchedVal
                }
            }
            if (merged["did"].isNullOrBlank()) {
                val (synDid, synDidv) = KuaishouCookieHelper.generateSyntheticDidPair(now)
                merged["did"] = synDid
                merged["didv"] = synDidv
            } else if (merged["didv"].isNullOrBlank()) {
                merged["didv"] = now.toString()
            }

            guestCookieHeader = KuaishouCookieHelper.formatCookieMap(merged)
            if (guestSessionCreatedAtMs == 0L || merged["did"] != previousDid) {
                guestSessionCreatedAtMs = now
                newDidToReport = merged["did"]
            }
        }

        val did = newDidToReport
        if (enableMisc2Report && !did.isNullOrBlank() && liveBaseUrl == DEFAULT_LIVE_BASE_URL) {
            fireBestEffortMisc2DeviceReport(did)
        }
    }

    /**
     * Best-effort async device registration (`misc2`) sent once per new guest `did`
     * **without** attaching any `live.kuaishou.com` `Cookie` header.
     */
    private fun fireBestEffortMisc2DeviceReport(did: String) {
        backgroundTelemetryScope.launch {
            val _ = runCatching {
                val sessionId = UUID.randomUUID().toString()
                val now = clockMs()
                val h5ExtraAttr = buildJsonObject {
                    put("sdk_name", "webLogger")
                    put("sdk_version", "3.9.49")
                    put("sdk_bundle", "log.common.js")
                    put("app_version_name", "")
                    put("host_product", "")
                    put("resolution", "1920x1080")
                    put("screen_with", 1920)
                    put("screen_height", 1080)
                    put("device_pixel_ratio", 1)
                    put("domain", KuaishouCookieHelper.KUAISHOU_LIVE_ORIGIN)
                }.toString()

                val payload = buildJsonObject {
                    put(
                        "common",
                        buildJsonObject {
                            put(
                                "identity_package",
                                buildJsonObject {
                                    put("device_id", did)
                                    put("global_id", "")
                                }
                            )
                            put(
                                "app_package",
                                buildJsonObject {
                                    put("language", "zh-CN")
                                    put("platform", 10)
                                    put("container", "WEB")
                                    put("product_name", "KS_GAME_LIVE_PC")
                                }
                            )
                            put(
                                "device_package",
                                buildJsonObject {
                                    put("os_version", "NT 10.0")
                                    put("model", "Windows")
                                    put("ua", KuaishouCookieHelper.KUAISHOU_DESKTOP_UA)
                                }
                            )
                            put("need_encrypt", "false")
                            put("network_package", buildJsonObject { put("type", 3) })
                            put("h5_extra_attr", h5ExtraAttr)
                            put("global_attr", "{}")
                        }
                    )
                    put(
                        "logs",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("client_timestamp", now)
                                    put("client_increment_id", 1001)
                                    put("session_id", sessionId)
                                    put("time_zone", "GMT+08:00")
                                }
                            )
                        }
                    )
                }.toString()

                // Explicitly NO Cookie header sent to ksapisrv.com!
                val req = Request.Builder()
                    .url(MISC2_LOG_URL)
                    .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                    .header("User-Agent", KuaishouCookieHelper.KUAISHOU_DESKTOP_UA)
                    .header("Content-Type", "application/json")
                    .header("Origin", KuaishouCookieHelper.KUAISHOU_LIVE_ORIGIN)
                    .header("Referer", KuaishouCookieHelper.KUAISHOU_LIVE_REFERER)
                    .build()

                httpClient.newCall(req).useCancellable { }
            }
        }
    }

    // -------------------------------------------------------------------------
    // SSR Room & Playable Stream Representation Parsing (with Media3 H.264 Guard!)
    // -------------------------------------------------------------------------

    internal fun parseSsrRoomHtml(
        requestedPrincipalId: String,
        html: String,
        finalUrl: String = "",
        mediaCookieHeader: String? = null
    ): SsrRoomSnapshot {
        if (finalUrl.contains("captcha", ignoreCase = true)) {
            throw KuaishouRiskControlException("快手直播间触发滑块验证")
        }

        val state = KuaishouInitialStateParser.extractInitialStateJson(html)
        if (state == null) {
            if (CAPTCHA_HTML_REGEX.containsMatchIn(html)) {
                throw KuaishouRiskControlException("快手直播间触发安全验证")
            }
            throw IOException("无法解析快手直播间页面状态 (缺少 __INITIAL_STATE__)")
        }

        val playList = state.objectOrNull("liveroom")?.arrayOrNull("playList")
        val playItem = playList?.firstOrNull() as? JsonObject
            ?: throw IOException("快手直播间页面缺少 playList 数据")

        val errorType = playItem.objectOrNull("errorType")
        if (errorType != null) {
            val errCode = errorType.intOrNull("type") ?: 0
            val errTitle = errorType.stringOrEmpty("title")
                .ifBlank { errorType.stringOrEmpty("content") }
                .trim()
            when {
                errCode == 22 -> throw NoSuchElementException("快手直播间不存在 ($requestedPrincipalId)")
                errCode == 2 -> throw KuaishouRiskControlException(
                    errTitle.ifEmpty { "快手请求过快，请稍后重试" }
                )
                errCode != 0 && playItem.objectOrNull("author") == null ->
                    throw IOException(errTitle.ifEmpty { "快手直播间状态异常 (code=$errCode)" })
            }
        }

        val author = playItem.objectOrNull("author")
        val canonicalPrincipalId = author?.stringOrEmpty("id")?.trim().orEmpty()
            .ifEmpty { requestedPrincipalId }
        val streamerName = author?.stringOrEmpty("name")?.trim().orEmpty()
            .ifEmpty { canonicalPrincipalId }
        val streamerAvatar = KuaishouInitialStateParser.normalizeKuaishouImageUrl(
            author?.stringOrEmpty("avatar").orEmpty()
        )
        val description = author?.stringOrEmpty("description")?.trim().orEmpty()

        val isLiving = playItem.boolOrFalse("isLiving")
        val liveStream = playItem.objectOrNull("liveStream")
        val gameInfo = playItem.objectOrNull("gameInfo")

        val cachedCard = getFreshCardMetadata(canonicalPrincipalId)
            ?: getFreshCardMetadata(requestedPrincipalId)

        val liveStreamId = liveStream?.stringOrEmpty("id")?.trim().orEmpty()
            .ifEmpty { if (isLiving) cachedCard?.liveStreamId.orEmpty() else "" }

        // Pitfall P5: Preserve card caption & card viewerCount when SSR caption is null;
        // NEVER use gameInfo.watchingCount (which is the entire category's total audience!).
        val ssrCaption = liveStream?.stringOrEmpty("caption")?.trim().orEmpty()
        val firstBioLine = description.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
        val title = when {
            ssrCaption.isNotEmpty() -> ssrCaption
            cachedCard != null && cachedCard.title.isNotBlank() -> cachedCard.title
            firstBioLine.isNotEmpty() -> firstBioLine
            else -> "${streamerName}的直播间"
        }

        val ssrRoomWatching = liveStream?.stringOrEmpty("watchingCount")?.trim().orEmpty()
        val viewerCount: Long
        val onlineText: String
        when {
            ssrRoomWatching.isNotEmpty() -> {
                viewerCount = KuaishouInitialStateParser.parseViewerCount(ssrRoomWatching)
                onlineText = ssrRoomWatching
            }
            isLiving && cachedCard != null && cachedCard.viewerCount > 0L -> {
                viewerCount = cachedCard.viewerCount
                onlineText = cachedCard.onlineText.ifBlank { LiveRoom.formatViewerCount(viewerCount) }
            }
            else -> {
                viewerCount = 0L
                onlineText = if (isLiving) "直播中" else "未开播"
            }
        }

        val posterRaw = liveStream?.stringOrEmpty("poster").orEmpty()
            .ifBlank { liveStream?.stringOrEmpty("coverUrl").orEmpty() }
            .ifBlank { if (isLiving) cachedCard?.coverUrl.orEmpty() else "" }
            .ifBlank { streamerAvatar }
        val coverUrl = KuaishouInitialStateParser.normalizeKuaishouImageUrl(posterRaw)

        val areaName = gameInfo?.stringOrEmpty("name")?.trim().orEmpty()
            .ifEmpty { cachedCard?.areaName.orEmpty() }

        val wsInfoObj = playItem.objectOrNull("websocketInfo")
        val wsToken = wsInfoObj?.stringOrEmpty("token")?.trim().orEmpty()
        val wsUrls = (wsInfoObj?.arrayOrNull("webSocketAddresses")
            ?: wsInfoObj?.arrayOrNull("websocketUrls"))
            ?.mapNotNull { (it as? JsonPrimitive)?.content?.trim() }
            ?.filter { it.startsWith("wss://", true) || it.startsWith("ws://", true) }
            .orEmpty()

        val extractedStreams = extractMedia3CompatibleStreams(
            liveStreamObj = liveStream,
            fallbackCardReps = if (isLiving) cachedCard?.flvRepresentations.orEmpty() else emptyList()
        )

        val status = if (isLiving) LiveStatus.LIVE else LiveStatus.OFFLINE
        val extraData = buildMap {
            if (liveStreamId.isNotEmpty()) put("liveStreamId", liveStreamId)
            if (wsToken.isNotEmpty() && wsUrls.isNotEmpty()) {
                put("wsToken", wsToken)
                put("wsUrls", wsUrls.joinToString(","))
            }
        }

        val room = LiveRoom(
            platform = Platform.KUAISHOU,
            roomId = requestedPrincipalId,
            realRoomId = canonicalPrincipalId,
            title = title,
            coverUrl = coverUrl,
            streamerName = streamerName,
            streamerAvatar = streamerAvatar,
            areaName = areaName,
            viewerCount = viewerCount,
            onlineText = onlineText,
            status = status,
            introduction = description,
            extraData = extraData
        )

        return SsrRoomSnapshot(
            room = room,
            canonicalPrincipalId = canonicalPrincipalId,
            liveStreamId = liveStreamId,
            flvRepresentations = extractedStreams.flvRepresentations,
            hlsBackupUrls = extractedStreams.hlsBackupUrls,
            mediaCookieHeader = mediaCookieHeader
        )
    }

    private fun buildPlayableStreamFromSnapshot(
        requestedRoomId: String,
        snapshot: SsrRoomSnapshot,
        preferredQualityId: String?,
        preferredLineId: String?
    ): PlayableStream {
        val canonicalId = snapshot.canonicalPrincipalId
        val mediaHeaders = buildMediaRequestHeaders(
            roomId = canonicalId,
            authenticatedCookieHeader = snapshot.mediaCookieHeader
        )

        val flvReps = snapshot.flvRepresentations
        val hlsUrls = snapshot.hlsBackupUrls
        if (flvReps.isEmpty() && hlsUrls.isEmpty()) {
            throw IOException("快手直播间暂无可用 H.264/HLS 播放流 ($canonicalId)")
        }

        val hlsBackupLine = StreamLine(
            id = LINE_ID_HLS,
            name = LINE_NAME_HLS,
            cdnTag = LINE_ID_HLS
        )

        // Pure HLS fallback when room has zero H.264 FLV representations
        if (flvReps.isEmpty()) {
            val primaryHls = hlsUrls.first()
            val hlsQuality = StreamQuality(
                id = QUALITY_ID_HLS_DEFAULT,
                name = "原画 (HLS)",
                bitrate = 0,
                sortOrder = 10_000_000
            )
            val candidates = hlsUrls.mapIndexed { idx, u ->
                val line = if (idx == 0) {
                    hlsBackupLine
                } else {
                    StreamLine("${LINE_ID_HLS}_${idx + 1}", "$LINE_NAME_HLS ${idx + 1}", LINE_ID_HLS)
                }
                StreamCandidateUrl(
                    line = line,
                    url = u,
                    format = StreamFormat.HLS,
                    headers = mediaHeaders
                )
            }
            return PlayableStream(
                platform = Platform.KUAISHOU,
                roomId = snapshot.room.roomId.ifBlank { requestedRoomId },
                realRoomId = canonicalId,
                qualities = listOf(hlsQuality),
                lines = candidates.map { it.line },
                currentQuality = hlsQuality,
                currentLine = candidates.first().line,
                url = primaryHls,
                candidateUrls = candidates,
                headers = mediaHeaders,
                format = StreamFormat.HLS,
                expiresAtEpochSec = resolveFutureStreamExpiryEpochSec(primaryHls, clockMs() / 1000L)
            )
        }

        // Group H.264 FLV representations into distinct quality tiers ordered highest -> lowest
        val groupedByTier = LinkedHashMap<String, MutableList<ParsedFlvRepresentation>>()
        for (rep in flvReps) {
            groupedByTier.getOrPut(rep.tierKey) { ArrayList() }.add(rep)
        }

        // Check whether qualityType alone is unique across tiers; if unique, use clean qualityType as StreamQuality.id
        val qualityTypeCounts = HashMap<String, Int>()
        for (reps in groupedByTier.values) {
            val qt = reps.first().qualityType
            if (qt.isNotEmpty()) {
                qualityTypeCounts[qt] = (qualityTypeCounts[qt] ?: 0) + 1
            }
        }

        data class TierBucket(
            val quality: StreamQuality,
            val qualityType: String,
            val reps: List<ParsedFlvRepresentation>
        )

        val tierBuckets = groupedByTier.values.map { reps ->
            val top = reps.first()
            val id = when {
                top.qualityType.isNotEmpty() && (qualityTypeCounts[top.qualityType] ?: 0) <= 1 ->
                    top.qualityType
                top.qualityType.isNotEmpty() && top.bitrate > 0 ->
                    "${top.qualityType}_${top.bitrate}"
                top.bitrate > 0 ->
                    "AVC_${top.bitrate}"
                else ->
                    top.tierKey
            }
            val displayName = top.name.ifBlank { defaultQualityName(top.qualityType, top.bitrate) }
            val sortScore = computeQualitySortScore(
                qualityType = top.qualityType,
                level = top.level,
                bitrate = top.bitrate
            )
            TierBucket(
                quality = StreamQuality(
                    id = id,
                    name = displayName,
                    bitrate = top.bitrate,
                    sortOrder = sortScore
                ),
                qualityType = top.qualityType,
                reps = reps
            )
        }.sortedWith(
            compareByDescending<TierBucket> { it.quality.sortOrder }
                .thenByDescending { it.quality.bitrate }
        )

        val qualities = tierBuckets.map { it.quality }
        val prefQ = preferredQualityId?.trim().orEmpty()
        val selectedBucket = if (prefQ.isEmpty()) {
            tierBuckets.first()
        } else {
            tierBuckets.firstOrNull { it.quality.id.equals(prefQ, ignoreCase = true) }
                ?: tierBuckets.firstOrNull { it.qualityType.equals(prefQ, ignoreCase = true) }
                ?: tierBuckets.firstOrNull { it.quality.name.equals(prefQ, ignoreCase = true) }
                ?: tierBuckets.first()
        }
        val selectedQuality = selectedBucket.quality

        // Assign distinct CDN StreamLines for all FLV representations in selectedBucket
        val flvCandidates = ArrayList<StreamCandidateUrl>(selectedBucket.reps.size)
        val usedLineIds = HashSet<String>()
        val seenFlvUrls = HashSet<String>()
        for (rep in selectedBucket.reps) {
            if (!seenFlvUrls.add(rep.url)) continue
            val baseLine = inferCdnStreamLine(rep.url, rep.explicitCdnTag)
            val uniqueLine = if (usedLineIds.add(baseLine.id)) {
                baseLine
            } else {
                var suffix = 2
                while (!usedLineIds.add("${baseLine.id}_$suffix")) {
                    suffix++
                }
                StreamLine(
                    id = "${baseLine.id}_$suffix",
                    name = "${baseLine.name} $suffix",
                    cdnTag = baseLine.cdnTag
                )
            }
            flvCandidates.add(
                StreamCandidateUrl(
                    line = uniqueLine,
                    url = rep.url,
                    format = StreamFormat.FLV,
                    headers = mediaHeaders
                )
            )
        }

        val hlsCandidates = hlsUrls.distinct().mapIndexed { idx, hlsUrl ->
            val line = if (idx == 0) {
                hlsBackupLine
            } else {
                StreamLine("${LINE_ID_HLS}_${idx + 1}", "$LINE_NAME_HLS ${idx + 1}", LINE_ID_HLS)
            }
            StreamCandidateUrl(
                line = line,
                url = hlsUrl,
                format = StreamFormat.HLS,
                headers = mediaHeaders
            )
        }

        val allAvailableCandidates = flvCandidates + hlsCandidates
        val allLines = allAvailableCandidates.map { it.line }

        val prefLine = preferredLineId?.trim().orEmpty()
        val chosenPrimary = if (prefLine.isNotEmpty()) {
            allAvailableCandidates.firstOrNull {
                it.line.id.equals(prefLine, ignoreCase = true) ||
                    it.line.cdnTag.equals(prefLine, ignoreCase = true)
            } ?: flvCandidates.first()
        } else {
            flvCandidates.first()
        }

        val orderedCandidates = buildList {
            add(chosenPrimary)
            for (cand in allAvailableCandidates) {
                if (cand.url != chosenPrimary.url || cand.line.id != chosenPrimary.line.id) {
                    add(cand)
                }
            }
        }

        return PlayableStream(
            platform = Platform.KUAISHOU,
            roomId = snapshot.room.roomId.ifBlank { requestedRoomId },
            realRoomId = canonicalId,
            qualities = qualities,
            lines = allLines,
            currentQuality = selectedQuality,
            currentLine = chosenPrimary.line,
            url = chosenPrimary.url,
            candidateUrls = orderedCandidates,
            headers = mediaHeaders,
            format = chosenPrimary.format,
            expiresAtEpochSec = resolveFutureStreamExpiryEpochSec(chosenPrimary.url, clockMs() / 1000L)
        )
    }

    // -------------------------------------------------------------------------
    // Catalog, Category & Search JSON Parsers
    // -------------------------------------------------------------------------

    private fun parseLiveFeedCard(
        cardObj: JsonObject,
        fallbackAreaName: String,
        nowMs: Long
    ): LiveRoom? {
        val author = cardObj.objectOrNull("author")
            ?: cardObj.objectOrNull("user")
            ?: return null
        val principalId = author.stringOrEmpty("id").trim()
            .ifEmpty { author.stringOrEmpty("principalId").trim() }
            .ifEmpty { author.stringOrEmpty("user_id").trim() }
        if (principalId.isEmpty()) return null

        val streamerName = author.stringOrEmpty("name").trim()
            .ifEmpty { author.stringOrEmpty("user_name").trim() }
            .ifEmpty { principalId }
        val avatar = KuaishouInitialStateParser.normalizeKuaishouImageUrl(
            author.stringOrEmpty("avatar").ifBlank { author.stringOrEmpty("headurl") }
        )
        val description = author.stringOrEmpty("description").trim()

        val liveStreamId = cardObj.stringOrEmpty("id").trim()
            .ifEmpty { cardObj.stringOrEmpty("liveStreamId").trim() }
        val caption = cardObj.stringOrEmpty("caption").trim()
        val firstBio = description.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
        val title = caption.ifEmpty { firstBio }.ifEmpty { "${streamerName}的直播间" }

        val gameInfo = cardObj.objectOrNull("gameInfo")
        val areaName = gameInfo?.stringOrEmpty("name")?.trim().orEmpty()
            .ifEmpty { fallbackAreaName }

        val posterRaw = cardObj.stringOrEmpty("poster")
            .ifBlank { cardObj.stringOrEmpty("coverUrl") }
            .ifBlank { gameInfo?.stringOrEmpty("poster").orEmpty() }
            .ifBlank { avatar }
        val coverUrl = KuaishouInitialStateParser.normalizeKuaishouImageUrl(posterRaw)

        val watchingRaw = cardObj.stringOrEmpty("watchingCount").trim()
        val viewerCount = KuaishouInitialStateParser.parseViewerCount(watchingRaw)
        val onlineText = watchingRaw.ifEmpty { LiveRoom.formatViewerCount(viewerCount) }

        val cardFlvReps = parsePlayUrlsElementForH264Flv(cardObj["playUrls"])

        // Cache card metadata for 5 minutes so subsequent room detail / stream resolve preserves caption & viewers
        synchronized(cardCacheLock) {
            cardMetadataCache[principalId.lowercase()] = CachedCardMetadata(
                title = title,
                viewerCount = viewerCount,
                onlineText = onlineText,
                coverUrl = coverUrl,
                areaName = areaName,
                liveStreamId = liveStreamId,
                flvRepresentations = cardFlvReps,
                fetchedAtMs = nowMs
            )
        }

        // Pitfall P4: Always map list cards in home/list, gameboard/list, non-gameboard/list to LiveStatus.LIVE!
        return LiveRoom(
            platform = Platform.KUAISHOU,
            roomId = principalId,
            realRoomId = principalId,
            title = title,
            coverUrl = coverUrl,
            streamerName = streamerName,
            streamerAvatar = avatar,
            areaName = areaName,
            viewerCount = viewerCount,
            onlineText = onlineText,
            status = LiveStatus.LIVE,
            introduction = description,
            extraData = if (liveStreamId.isNotEmpty()) {
                mapOf("liveStreamId" to liveStreamId)
            } else {
                emptyMap()
            }
        )
    }

    private fun parseCategoryDataChildren(
        rawBody: String,
        parentId: String,
        parentName: String
    ): List<LiveCategory> {
        val root = KuaishouInitialStateParser.lenientJson.parseToJsonElement(rawBody) as? JsonObject
            ?: return emptyList()
        val dataObj = root.objectOrNull("data") ?: root
        val list = dataObj.arrayOrNull("list") ?: return emptyList()
        val seenIds = HashSet<String>()
        val children = ArrayList<LiveCategory>(list.size)

        for (elem in list) {
            val item = elem as? JsonObject ?: continue
            val id = item.stringOrEmpty("id").trim()
            val name = item.stringOrEmpty("name").trim()
            if (id.isEmpty() || name.isEmpty() || !seenIds.add(id)) continue
            val iconRaw = item.stringOrEmpty("poster")
                .ifBlank { item.stringOrEmpty("iconUrl") }
                .ifBlank { item.stringOrEmpty("icon") }
            val iconUrl = KuaishouInitialStateParser.normalizeKuaishouImageUrl(iconRaw)
            children.add(
                LiveCategory(
                    platform = Platform.KUAISHOU,
                    id = id,
                    parentId = parentId,
                    name = name,
                    parentName = parentName,
                    iconUrl = iconUrl
                )
            )
        }
        return children
    }

    private fun parseSearchAuthorJson(
        rawBody: String,
        kwKey: String,
        safePage: Int
    ): List<LiveRoom> {
        val root = KuaishouInitialStateParser.lenientJson.parseToJsonElement(rawBody) as? JsonObject
            ?: throw IOException("快手主播搜索响应格式无效")
        val dataObj = root.objectOrNull("data") ?: root

        val result = dataObj.intOrNull("result") ?: 1
        if (result == 2) {
            throw IOException(dataObj.stringOrEmpty("error_msg").ifBlank { "快手搜索请求过快，请稍后重试" })
        }
        if (result == 10) {
            throw IOException(dataObj.stringOrEmpty("error_msg").ifBlank { "快手搜索服务繁忙 (result=10)" })
        }
        if (result != 1) {
            throw IOException(dataObj.stringOrEmpty("error_msg").ifBlank { "快手搜索失败 (result=$result)" })
        }

        val nextUssid = dataObj.stringOrEmpty("ussid").trim()
        synchronized(paginationLock) {
            if (nextUssid.isNotEmpty()) {
                searchUssidCache["author:$kwKey#${safePage + 1}"] = nextUssid
                trimMapBoundsLocked(searchUssidCache, MAX_SEARCH_CURSOR_ENTRIES)
            }
        }

        val list = dataObj.arrayOrNull("list") ?: return emptyList()
        val seenIds = HashSet<String>()
        val parsed = ArrayList<LiveRoom>(list.size)

        for (elem in list) {
            val item = elem as? JsonObject ?: continue
            val isBanned = item.boolOrFalse("banned") ||
                (item.objectOrNull("bannedStatus")?.boolOrFalse("banned") == true)
            if (isBanned) continue

            val id = item.stringOrEmpty("id").trim()
            if (id.isEmpty() || !seenIds.add(id.lowercase())) continue

            val name = item.stringOrEmpty("name").trim().ifEmpty { id }
            val description = item.stringOrEmpty("description").trim()
            val avatar = KuaishouInitialStateParser.normalizeKuaishouImageUrl(
                item.stringOrEmpty("avatar")
            )
            val isLiving = item.boolOrFalse("living")
            val status = if (isLiving) LiveStatus.LIVE else LiveStatus.OFFLINE

            val fanRaw = item.objectOrNull("counts")?.stringOrEmpty("fan")?.trim().orEmpty()
            val cached = if (isLiving) getFreshCardMetadata(id) else null

            val firstBio = description.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
            val title = when {
                cached != null && cached.title.isNotBlank() -> cached.title
                firstBio.isNotEmpty() -> firstBio
                else -> "${name}的直播间"
            }
            val coverUrl = cached?.coverUrl?.takeIf { it.isNotEmpty() } ?: avatar
            val viewerCount = cached?.viewerCount ?: 0L
            val onlineText = when {
                cached != null && cached.onlineText.isNotBlank() -> cached.onlineText
                fanRaw.isNotEmpty() -> "${fanRaw}粉丝"
                isLiving -> "直播中"
                else -> "未开播"
            }
            val extra = if (cached != null && cached.liveStreamId.isNotBlank()) {
                mapOf("liveStreamId" to cached.liveStreamId)
            } else {
                emptyMap()
            }

            parsed.add(
                LiveRoom(
                    platform = Platform.KUAISHOU,
                    roomId = id,
                    realRoomId = id,
                    title = title,
                    coverUrl = coverUrl,
                    streamerName = name,
                    streamerAvatar = avatar,
                    areaName = cached?.areaName.orEmpty(),
                    viewerCount = viewerCount,
                    onlineText = onlineText,
                    status = status,
                    introduction = description,
                    extraData = extra
                )
            )
        }

        // Stable sort: LIVE rooms ahead of OFFLINE rooms while preserving server relevance order
        return parsed.sortedBy { if (it.status == LiveStatus.LIVE) 0 else 1 }
    }

    private fun parseSearchLiveStreamJson(
        rawBody: String,
        kwKey: String,
        safePage: Int
    ): List<LiveRoom> {
        val root = KuaishouInitialStateParser.lenientJson.parseToJsonElement(rawBody) as? JsonObject
            ?: return emptyList()
        val dataObj = root.objectOrNull("data") ?: root
        val result = dataObj.intOrNull("result") ?: -1
        if (result != 1) return emptyList()

        val nextUssid = dataObj.stringOrEmpty("ussid").trim()
        synchronized(paginationLock) {
            if (nextUssid.isNotEmpty()) {
                searchUssidCache["live:$kwKey#${safePage + 1}"] = nextUssid
                trimMapBoundsLocked(searchUssidCache, MAX_SEARCH_CURSOR_ENTRIES)
            }
        }

        val list = dataObj.arrayOrNull("list") ?: return emptyList()
        val now = clockMs()
        val seenIds = HashSet<String>()
        val rooms = ArrayList<LiveRoom>(list.size)
        for (elem in list) {
            val cardObj = elem as? JsonObject ?: continue
            val room = parseLiveFeedCard(cardObj, fallbackAreaName = "", nowMs = now) ?: continue
            if (seenIds.add(room.roomId.lowercase())) {
                rooms.add(room)
            }
        }
        return rooms
    }

    // -------------------------------------------------------------------------
    // HTTP Helpers & Cache Utilities
    // -------------------------------------------------------------------------

    private suspend fun httpGetPublicApiJson(url: String, referer: String): String =
        httpGetApiJson(url = url, referer = referer, cookieHeader = null)

    private suspend fun httpGetApiJson(
        url: String,
        referer: String,
        cookieHeader: String?
    ): String = withContext(Dispatchers.IO) {
        val reqBuilder = Request.Builder()
            .url(url)
            .get()
            .header("User-Agent", KuaishouCookieHelper.KUAISHOU_DESKTOP_UA)
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", KuaishouCookieHelper.ACCEPT_LANGUAGE_ZH)
            .header("Referer", referer)
            .header("sec-ch-ua", KuaishouCookieHelper.KUAISHOU_SEC_CH_UA)
            .header("sec-ch-ua-mobile", KuaishouCookieHelper.KUAISHOU_SEC_CH_UA_MOBILE)
            .header("sec-ch-ua-platform", KuaishouCookieHelper.KUAISHOU_SEC_CH_UA_PLATFORM)

        if (!cookieHeader.isNullOrBlank()) {
            reqBuilder.header("Cookie", cookieHeader)
        }

        httpClient.newCall(reqBuilder.build()).useCancellable { resp: Response ->
            if (!resp.isSuccessful) {
                throw IOException("快手接口请求失败 (HTTP ${resp.code}): ${LogSanitizer.sanitizeUrl(url)}")
            }
            resp.body.readUtf8Limited(MAX_API_JSON_BYTES, "快手接口响应")
        }
    }

    private fun getFreshCardMetadata(principalId: String): CachedCardMetadata? {
        val key = principalId.trim().lowercase()
        if (key.isEmpty()) return null
        val now = clockMs()
        synchronized(cardCacheLock) {
            val cached = cardMetadataCache[key] ?: return null
            if (now - cached.fetchedAtMs > CARD_CACHE_TTL_MS) {
                cardMetadataCache.remove(key)
                return null
            }
            return cached
        }
    }

    private fun getFreshSsrSnapshot(
        lowerPrincipalId: String,
        hasUserAuth: Boolean
    ): SsrRoomSnapshot? {
        val now = clockMs()
        synchronized(ssrCacheLock) {
            val entry = ssrSnapshotCache[lowerPrincipalId] ?: return null
            if (entry.hasUserAuth != hasUserAuth || (now - entry.fetchedAtMs) > SSR_SNAPSHOT_TTL_MS) {
                ssrSnapshotCache.remove(lowerPrincipalId)
                return null
            }
            return entry.snapshot
        }
    }

    private fun <K, V> trimMapBoundsLocked(map: LinkedHashMap<K, V>, maxEntries: Int) {
        while (map.size > maxEntries) {
            val eldest = map.keys.firstOrNull() ?: break
            map.remove(eldest)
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

    // -------------------------------------------------------------------------
    // Internal Data Models
    // -------------------------------------------------------------------------

    internal data class ResolvedUserAuth(
        val rawStoredCookie: String,
        val sanitizedCookie: String
    )

    internal class KuaishouRiskControlException(message: String) : IOException(message)

    private data class SsrHttpResponse(
        val finalUrl: String,
        val html: String,
        val setCookies: Map<String, String>
    )

    internal data class ParsedFlvRepresentation(
        val url: String,
        val qualityType: String,
        val name: String,
        val bitrate: Int,
        val level: Int,
        val explicitCdnTag: String = ""
    ) {
        val tierKey: String
            get() = when {
                qualityType.isNotEmpty() && level > 0 -> "${qualityType}_L$level"
                qualityType.isNotEmpty() && bitrate > 0 -> "${qualityType}_B$bitrate"
                qualityType.isNotEmpty() -> qualityType
                level > 0 || bitrate > 0 -> "LV_${level}_${bitrate}"
                else -> name.ifEmpty { "DEFAULT" }
            }
    }

    internal data class ExtractedMediaStreams(
        val flvRepresentations: List<ParsedFlvRepresentation>,
        val hlsBackupUrls: List<String>
    )

    internal data class SsrRoomSnapshot(
        val room: LiveRoom,
        val canonicalPrincipalId: String,
        val liveStreamId: String,
        val flvRepresentations: List<ParsedFlvRepresentation>,
        val hlsBackupUrls: List<String>,
        val mediaCookieHeader: String?
    ) {
        val hasAnyPlayableStream: Boolean
            get() = flvRepresentations.isNotEmpty() || hlsBackupUrls.isNotEmpty()

        fun withRequestedRoomId(displayRoomId: String): SsrRoomSnapshot =
            if (room.roomId == displayRoomId) {
                this
            } else {
                copy(room = room.copy(roomId = displayRoomId))
            }
    }

    private data class CachedCardMetadata(
        val title: String,
        val viewerCount: Long,
        val onlineText: String,
        val coverUrl: String,
        val areaName: String,
        val liveStreamId: String,
        val flvRepresentations: List<ParsedFlvRepresentation>,
        val fetchedAtMs: Long
    )

    private data class CachedSsrSnapshot(
        val snapshot: SsrRoomSnapshot,
        val hasUserAuth: Boolean,
        val fetchedAtMs: Long
    )

    private class CategoryPaginationState {
        val nextCursorByPage = HashMap<Int, String>()
        val hasMoreByPage = HashMap<Int, Boolean>()
        val seenLowerIdsByPage = HashMap<Int, Set<String>>()

        fun reset() {
            nextCursorByPage.clear()
            hasMoreByPage.clear()
            seenLowerIdsByPage.clear()
        }
    }

    companion object {
        const val DEFAULT_LIVE_BASE_URL = "https://live.kuaishou.com"
        const val DEFAULT_USERINFO_URL = "https://live.kuaishou.com/live_api/baseuser/userinfo"
        const val DEFAULT_PASSTOKEN_LOGIN_URL = "https://id.kuaishou.com/pass/kuaishou/login/passToken"
        const val DEFAULT_SSR_MIN_INTERVAL_MS = 1_200L
        const val AUTH_ANOMALY_REASON_DEGRADED = "kuaishou_auth_degraded"

        private const val USERINFO_EXPIRED_KSHELL_CODE = 6001
        private const val USERINFO_UNAUTHENTICATED_CODE = 109
        private const val PASSTOKEN_EXPIRED_RESULT_CODE = 100110000
        private const val PASSTOKEN_LOGIN_FORM_BODY =
            "sid=kuaishou.live.web&channelType=UNKNOWN&encryptHeaders="

        const val LINE_ID_HLS = "hls"
        const val LINE_NAME_HLS = "HLS 备用线路"
        const val QUALITY_ID_HLS_DEFAULT = "HLS"

        private const val MISC2_LOG_URL =
            "https://log-sdk.ksapisrv.com/rest/wd/common/log/collect/misc2?v=3.9.49&kpn=KS_GAME_LIVE_PC"

        private const val CATEGORY_CACHE_TTL_MS = 30 * 60 * 1000L
        private const val GUEST_SESSION_TTL_MS = 30 * 60 * 1000L
        private const val CARD_CACHE_TTL_MS = 5 * 60 * 1000L
        private const val SSR_SNAPSHOT_TTL_MS = 5_000L

        private const val MAX_CARD_CACHE_ENTRIES = 128
        private const val MAX_SSR_SNAPSHOT_CACHE_ENTRIES = 16
        private const val MAX_CATEGORY_PAGINATION_STATES = 16
        private const val MAX_SEARCH_CURSOR_ENTRIES = 32
        private const val MAX_SHORT_LINK_CACHE_ENTRIES = 64
        private const val MAX_SHORT_LINK_REDIRECT_HOPS = 4

        private const val MAX_API_JSON_BYTES = 4 * 1024 * 1024
        private const val MAX_HTML_BYTES = 4 * 1024 * 1024

        private val JSON_MEDIA_TYPE = "application/json;charset=UTF-8".toMediaType()
        private val FORM_URLENCODED_MEDIA_TYPE = "application/x-www-form-urlencoded".toMediaType()

        private val PROTECTED_RENEWAL_COOKIE_KEYS = setOf(
            "passToken",
            "did",
            "didv"
        )

        private val TRUSTED_STS_DOMAIN_SUFFIXES = listOf(
            "kuaishou.com",
            "gifshow.com"
        )

        private val PASSTOKEN_JSON_COOKIE_FIELDS = listOf(
            "userId",
            "bUserId",
            "passToken",
            "ssecurity",
            "kuaishou.live.web_st",
            "kuaishou.live.web_ph",
            "kuaishou.live.web.at"
        )

        val FIXED_CATEGORY_GROUPS: List<Pair<String, String>> = listOf(
            "1" to "热门",
            "2" to "网游",
            "3" to "单机",
            "4" to "手游",
            "5" to "棋牌",
            "6" to "娱乐",
            "7" to "综合",
            "8" to "文化"
        )

        private val GUEST_COOKIE_KEYS = listOf(
            "did",
            "didv",
            "clientid",
            "client_key",
            "kpn",
            "kuaishou.live.bfb1s"
        )

        private val RESERVED_KUAISHOU_PATHS = setOf(
            "cate",
            "search",
            "live_api",
            "rest",
            "404",
            "undefined",
            "null",
            "profile",
            "u",
            "fw",
            "live",
            "f"
        )

        private val CAPTCHA_HTML_REGEX = Regex(
            """captcha|验证码|安全验证|滑块验证""",
            RegexOption.IGNORE_CASE
        )

        private val HTTP_URL_EXTRACT_REGEX = Regex("""https?://[^\s"'<>]+""", RegexOption.IGNORE_CASE)
        private val SHORT_URL_REGEX = Regex("""v\.kuaishou\.com/([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)
        private val SHARE_F_TOKEN_REGEX = Regex("""(?:www\.|m\.)?kuaishou\.com/f/([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)
        private val QUERY_PRINCIPAL_REGEX = Regex(
            """[?&](?:principalId|userId|eid)=([A-Za-z0-9_-]{3,48})""",
            RegexOption.IGNORE_CASE
        )
        private val PATH_PRINCIPAL_REGEX = Regex(
            """(?:kuaishou|gifshow)\.com/(?:fw/live|u|profile)/([A-Za-z0-9_-]{3,48})""",
            RegexOption.IGNORE_CASE
        )
        private val RELATIVE_PATH_PRINCIPAL_REGEX = Regex(
            """^/(?:fw/live|u|profile)/([A-Za-z0-9_-]{3,48})(?:[/?#]|$)""",
            RegexOption.IGNORE_CASE
        )
        private val PLAIN_PRINCIPAL_ID_REGEX = Regex("""^[A-Za-z0-9_-]{3,48}$""")

        private val EXPIRY_QUERY_KEYS = listOf(
            "txTime",
            "wsTime",
            "hwTime",
            "ty_Time",
            "bdTime",
            "expire",
            "expires"
        )
        private val AUTH_KEY_EPOCH_REGEX = Regex("""^(\d{10})(?:-|$)""")
        private val HEX_8_REGEX = Regex("""^[0-9a-fA-F]{8}$""")
        private val DEC_10_REGEX = Regex("""^\d{10}$""")
        private val DEC_13_REGEX = Regex("""^\d{13}$""")

        /**
         * Extracts ONLY Media3-compatible H.264 FLV representations from `liveStream.playUrls.h264`
         * (STRICTLY excluding `playUrls.hevc` whose legacy `codecId = 12` FLV is unsupported by Media3 `FlvExtractor`),
         * plus `liveStream.hlsPlayUrl` (and `multiResolutionHlsPlayUrls`) as HLS backup lines.
         */
        internal fun extractMedia3CompatibleStreams(
            liveStreamObj: JsonObject?,
            fallbackCardReps: List<ParsedFlvRepresentation> = emptyList()
        ): ExtractedMediaStreams {
            val flvReps = ArrayList<ParsedFlvRepresentation>()
            val hlsUrls = ArrayList<String>()

            if (liveStreamObj != null) {
                flvReps.addAll(parsePlayUrlsElementForH264Flv(liveStreamObj["playUrls"]))

                val primaryHls = normalizeMediaStreamUrl(liveStreamObj.stringOrEmpty("hlsPlayUrl"))
                if (primaryHls.isNotEmpty()) {
                    hlsUrls.add(primaryHls)
                }

                // Optional multiResolutionHlsPlayUrls support if present
                collectHlsUrlsFromElement(liveStreamObj["multiResolutionHlsPlayUrls"], hlsUrls)
            }

            if (flvReps.isEmpty() && fallbackCardReps.isNotEmpty()) {
                flvReps.addAll(fallbackCardReps)
            }

            return ExtractedMediaStreams(
                flvRepresentations = flvReps,
                hlsBackupUrls = hlsUrls.distinct()
            )
        }

        internal fun parsePlayUrlsElementForH264Flv(playUrlsElem: JsonElement?): List<ParsedFlvRepresentation> {
            if (playUrlsElem == null) return emptyList()
            val collected = ArrayList<ParsedFlvRepresentation>()

            when (playUrlsElem) {
                is JsonObject -> {
                    // SSR shape: {"h264": {"adaptationSet": {"representation": [...]}}, "hevc": {...}}
                    // STRICT MEDIA3 GUARD: NEVER read "hevc" / "h265"!
                    val h264Node = playUrlsElem["h264"] ?: playUrlsElem["avc"]
                    if (h264Node != null) {
                        collectFlvRepresentationsFromNode(h264Node, inheritedCdn = "", out = collected)
                    } else if ("adaptationSet" in playUrlsElem && !isExplicitHevcObject(playUrlsElem)) {
                        collectFlvRepresentationsFromNode(playUrlsElem, inheritedCdn = "", out = collected)
                    }
                }

                is JsonArray -> {
                    // List-card shape: [{"cdn": "...", "adaptationSet": {"representation": [...]}}]
                    for (entry in playUrlsElem) {
                        collectFlvRepresentationsFromNode(entry, inheritedCdn = "", out = collected)
                    }
                }

                else -> Unit
            }

            return collected
        }

        private fun collectFlvRepresentationsFromNode(
            node: JsonElement,
            inheritedCdn: String,
            out: MutableList<ParsedFlvRepresentation>
        ) {
            when (node) {
                is JsonArray -> {
                    for (child in node) {
                        collectFlvRepresentationsFromNode(child, inheritedCdn, out)
                    }
                }

                is JsonObject -> {
                    if (isExplicitHevcObject(node)) return
                    val cdnTag = node.stringOrEmpty("cdn").trim().ifEmpty { inheritedCdn }
                    val adaptationSet = node.objectOrNull("adaptationSet")
                    val repsArray = adaptationSet?.arrayOrNull("representation")
                        ?: node.arrayOrNull("representation")
                    if (repsArray != null) {
                        for (repElem in repsArray) {
                            val repObj = repElem as? JsonObject ?: continue
                            if (isExplicitHevcObject(repObj)) continue
                            val url = normalizeMediaStreamUrl(repObj.stringOrEmpty("url"))
                            if (url.isEmpty() || isLikelyHevcFlvUrl(url)) continue
                            if (url.contains(".m3u8", ignoreCase = true)) continue

                            val qualityType = repObj.stringOrEmpty("qualityType").trim()
                            val name = repObj.stringOrEmpty("name").trim()
                                .ifEmpty { repObj.stringOrEmpty("shortName").trim() }
                            val bitrate = repObj.intOrNull("bitrate") ?: 0
                            val level = repObj.intOrNull("level") ?: 0
                            val repCdn = repObj.stringOrEmpty("cdn").trim().ifEmpty { cdnTag }

                            out.add(
                                ParsedFlvRepresentation(
                                    url = url,
                                    qualityType = qualityType,
                                    name = name,
                                    bitrate = bitrate,
                                    level = level,
                                    explicitCdnTag = repCdn
                                )
                            )
                        }
                    }
                }

                else -> Unit
            }
        }

        private fun collectHlsUrlsFromElement(elem: JsonElement?, out: MutableList<String>) {
            when (elem) {
                is JsonArray -> elem.forEach { collectHlsUrlsFromElement(it, out) }
                is JsonObject -> {
                    val directUrl = normalizeMediaStreamUrl(elem.stringOrEmpty("url"))
                    if (directUrl.contains(".m3u8", ignoreCase = true)) {
                        out.add(directUrl)
                    }
                    collectHlsUrlsFromElement(elem["adaptationSet"], out)
                    collectHlsUrlsFromElement(elem["representation"], out)
                    collectHlsUrlsFromElement(elem["urls"], out)
                }
                else -> Unit
            }
        }

        private fun isExplicitHevcObject(obj: JsonObject): Boolean {
            for (codecKey in listOf("codec", "vcodec", "videoCodec", "mediaCodec", "encodeType")) {
                val v = obj.stringOrEmpty(codecKey).trim()
                if (v.contains("hevc", ignoreCase = true) ||
                    v.contains("h265", ignoreCase = true) ||
                    v.contains("h.265", ignoreCase = true)
                ) {
                    return true
                }
            }
            return false
        }

        private fun isLikelyHevcFlvUrl(url: String): Boolean {
            val path = url.substringBefore('?').lowercase()
            return path.contains("_gamehevc") ||
                path.contains("_hevc") ||
                path.contains("-hevc") ||
                path.contains("hevchd")
        }

        private val MALFORMED_SIDC_TSC_TAIL_REGEX = Regex("""([?&]sidc=\d+)tsc=origin$""")

        internal fun normalizeMediaStreamUrl(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            val https = when {
                trimmed.startsWith("//") -> "https:$trimmed"
                trimmed.startsWith("http://", ignoreCase = true) -> "https://" + trimmed.substring(7)
                else -> trimmed
            }
            // Kuaishou SSR bug: `hlsPlayUrl` concatenates `tsc=origin` onto `&sidc=<digits>` without `&`,
            // causing Wangsu (`ws-origin.hlspull.yximgs.com`) signature check to reject with HTTP 403.
            return MALFORMED_SIDC_TSC_TAIL_REGEX.replace(https, "$1")
        }

        /**
         * Maps Kuaishou CDN hostnames (`tx-origin.pull.yximgs.com`, `ali-origin.pull.yximgs.com`, etc.)
         * or explicit CDN tags into PureStream [StreamLine]s.
         */
        internal fun inferCdnStreamLine(url: String, explicitCdnTag: String = ""): StreamLine {
            val host = url.toHttpUrlOrNull()?.host?.lowercase().orEmpty()
            if (url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)) {
                return StreamLine(LINE_ID_HLS, LINE_NAME_HLS, LINE_ID_HLS)
            }

            val token = explicitCdnTag.trim().lowercase().ifEmpty {
                val firstLabel = host.substringBefore('.')
                firstLabel.substringBefore('-')
            }

            return when {
                token.startsWith("tx") || host.startsWith("tx") ->
                    StreamLine("tx", "腾讯 CDN", "tx")
                token.startsWith("ali") || host.startsWith("ali") ->
                    StreamLine("ali", "阿里 CDN", "ali")
                token.startsWith("hw") || host.startsWith("hw") ->
                    StreamLine("hw", "华为 CDN", "hw")
                token.startsWith("ws") || host.startsWith("ws") ->
                    StreamLine("ws", "网宿 CDN", "ws")
                token.startsWith("bd") || host.startsWith("bd") ->
                    StreamLine("bd", "百度 CDN", "bd")
                token.startsWith("ks") || host.startsWith("ks") ->
                    StreamLine("ks", "金山 CDN", "ks")
                token.isNotEmpty() ->
                    StreamLine(token, "${token.uppercase()} CDN", token)
                else ->
                    StreamLine("default", "默认 CDN", "default")
            }
        }

        /**
         * Extracts signature expiry epoch seconds from Kuaishou CDN query parameters:
         * - `txTime` / `wsTime` / `hwTime` / `ty_Time`: 8-digit hex or 10-digit decimal
         * - `auth_key`: `<10-digit-epoch>-...` prefix
         */
        internal fun parseStreamExpiryEpochSec(url: String): Long? {
            val httpUrl = normalizeMediaStreamUrl(url).toHttpUrlOrNull() ?: return null
            val queryNames = httpUrl.queryParameterNames

            for (targetKey in EXPIRY_QUERY_KEYS) {
                val actualName = queryNames.firstOrNull { it.equals(targetKey, ignoreCase = true) }
                    ?: continue
                val rawVal = httpUrl.queryParameter(actualName)?.trim().orEmpty()
                val parsed = when {
                    DEC_10_REGEX.matches(rawVal) -> rawVal.toLongOrNull(10)
                    DEC_13_REGEX.matches(rawVal) -> rawVal.toLongOrNull(10)?.div(1000L)
                    HEX_8_REGEX.matches(rawVal) -> rawVal.toLongOrNull(16)
                    else -> null
                }
                if (parsed != null && parsed in MIN_VALID_EXPIRY_SEC..MAX_VALID_EXPIRY_SEC) {
                    return parsed
                }
            }

            val authKeyName = queryNames.firstOrNull { it.equals("auth_key", ignoreCase = true) }
            if (authKeyName != null) {
                val authKeyVal = httpUrl.queryParameter(authKeyName)?.trim().orEmpty()
                val match = AUTH_KEY_EPOCH_REGEX.find(authKeyVal)
                val parsed = match?.groupValues?.getOrNull(1)?.toLongOrNull(10)
                if (parsed != null && parsed in MIN_VALID_EXPIRY_SEC..MAX_VALID_EXPIRY_SEC) {
                    return parsed
                }
            }

            return null
        }

        /**
         * Filters parsed CDN timestamp strictly to a future expiry window `[nowEpochSec + 60s, nowEpochSec + 30d]`,
         * discarding Wangsu `wsTime` issue-time stamps (`~= nowEpochSec`) so player/recorder never enter renewal loops.
         */
        internal fun resolveFutureStreamExpiryEpochSec(
            url: String,
            nowEpochSec: Long = System.currentTimeMillis() / 1000L
        ): Long? {
            val parsed = parseStreamExpiryEpochSec(url) ?: return null
            return parsed.takeIf { it in (nowEpochSec + 60L)..(nowEpochSec + 30L * 86_400L) }
        }

        internal fun buildMediaRequestHeaders(
            roomId: String,
            authenticatedCookieHeader: String?
        ): Map<String, String> = buildMap {
            put("User-Agent", KuaishouCookieHelper.KUAISHOU_DESKTOP_UA)
            put("Origin", KuaishouCookieHelper.KUAISHOU_LIVE_ORIGIN)
            put("Referer", "https://live.kuaishou.com/u/$roomId")
            if (!authenticatedCookieHeader.isNullOrBlank()) {
                put("Cookie", authenticatedCookieHeader)
            }
        }

        internal fun extractDirectKuaishouTargetOrNull(rawKeyword: String): String? {
            val trimmed = rawKeyword.trim()
            if (trimmed.isEmpty()) return null
            if (trimmed.startsWith("v.kuaishou.com:", ignoreCase = true) ||
                trimmed.startsWith("ks_f:", ignoreCase = true)
            ) {
                return trimmed
            }
            val parsed = RoomInputParser.parseUrlOrPrefixed(trimmed)
            if (parsed != null && parsed.platform == Platform.KUAISHOU) {
                return parsed.roomId
            }
            return null
        }

        internal fun extractPrincipalIdFastOrNull(rawText: String): String? {
            val trimmed = rawText.trim()
            if (trimmed.isEmpty()) return null
            if (trimmed.contains("://") ||
                trimmed.contains("kuaishou.com", ignoreCase = true) ||
                trimmed.contains("gifshow.com", ignoreCase = true) ||
                trimmed.contains("chenzhongtech.com", ignoreCase = true)
            ) {
                return extractPrincipalIdFromSingleUrlOrNull(trimmed)
            }
            return null
        }

        internal fun extractPrincipalIdFromSingleUrlOrNull(urlOrLocation: String): String? {
            val text = urlOrLocation.trim()
            if (text.isEmpty()) return null

            QUERY_PRINCIPAL_REGEX.find(text)?.groupValues?.getOrNull(1)?.let { candidate ->
                if (candidate.lowercase() !in RESERVED_KUAISHOU_PATHS) {
                    return candidate
                }
            }

            PATH_PRINCIPAL_REGEX.find(text)?.groupValues?.getOrNull(1)?.let { candidate ->
                if (candidate.lowercase() !in RESERVED_KUAISHOU_PATHS) {
                    return candidate
                }
            }

            RELATIVE_PATH_PRINCIPAL_REGEX.find(text)?.groupValues?.getOrNull(1)?.let { candidate ->
                if (candidate.lowercase() !in RESERVED_KUAISHOU_PATHS) {
                    return candidate
                }
            }

            return null
        }

        private fun extractPrincipalIdFromHtmlFallback(html: String): String? {
            for (marker in listOf("window.__INITIAL_STATE__", "window.INIT_STATE", "window.pageData")) {
                val state = KuaishouInitialStateParser.extractInitialStateJson(html, marker) ?: continue
                val playItem = state.objectOrNull("liveroom")?.arrayOrNull("playList")
                    ?.firstOrNull() as? JsonObject
                val ssrAuthorId = playItem?.objectOrNull("author")?.stringOrEmpty("id")?.trim().orEmpty()
                if (ssrAuthorId.isNotEmpty() && ssrAuthorId.lowercase() !in RESERVED_KUAISHOU_PATHS) {
                    return ssrAuthorId
                }
            }
            return PATH_PRINCIPAL_REGEX.find(html)?.groupValues?.getOrNull(1)
                ?.takeIf { it.lowercase() !in RESERVED_KUAISHOU_PATHS }
        }

        private fun extractHttpUrlSubstring(text: String): String? =
            HTTP_URL_EXTRACT_REGEX.find(text)?.value?.trimEnd(',', ';', ')', ']', '>', '。', '！')

        private fun isSyntheticOrUrlRoomInput(input: String): Boolean =
            input.contains(':') || input.contains('/') || input.contains('?') || input.contains(' ')

        private fun computeQualitySortScore(qualityType: String, level: Int, bitrate: Int): Int {
            val effectiveLevel = if (level > 0) level else inferLevelFromQualityType(qualityType)
            return effectiveLevel * 100_000 + bitrate.coerceAtLeast(0)
        }

        private fun inferLevelFromQualityType(qualityType: String): Int =
            when (qualityType.uppercase()) {
                "4K", "HDR", "UHD" -> 200
                "BLUE_RAY", "BLURAY", "ORIGIN" -> 100
                "SUPER" -> 70
                "HIGH" -> 50
                "STANDARD" -> 30
                "SMOOTH" -> 10
                else -> 40
            }

        private fun defaultQualityName(qualityType: String, bitrate: Int): String =
            when (qualityType.uppercase()) {
                "4K" -> "4K"
                "BLUE_RAY" -> if (bitrate >= 6000) "蓝光 8M" else "蓝光"
                "SUPER" -> "蓝光 4M"
                "HIGH" -> "超清"
                "STANDARD" -> "高清"
                "SMOOTH" -> "流畅"
                else -> if (bitrate > 0) "${bitrate}kbps" else "原画"
            }

        private const val MIN_VALID_EXPIRY_SEC = 1_500_000_000L
        private const val MAX_VALID_EXPIRY_SEC = 4_500_000_000L

        private fun urlEncode(value: String): String =
            URLEncoder.encode(value, Charsets.UTF_8.name())
    }
}
