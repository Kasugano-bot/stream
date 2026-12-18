package io.github.kasuganobot.stream.platform.bilibili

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
import io.github.kasuganobot.stream.core.platform.RoomUnavailableException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

class BilibiliExtractor(
    private val authStore: PlatformAuthStore,
    private val httpClient: OkHttpClient = NetworkClientFactory.apiClient,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) : LivePlatformExtractor, QrLoginCapable {

    override val platform: Platform = Platform.BILIBILI

    internal val signer: BilibiliSigner = BilibiliSigner(httpClient = httpClient, clockMs = clockMs)

    internal var correspondPublicKeyBase64: String = BilibiliSigner.BILIBILI_CORRESPOND_PUBLIC_KEY_B64
    internal var sendDanmakuUrl: String = URL_SEND_DANMAKU

    private val buvidMutex = Mutex()
    private val categoryMutex = Mutex()
    private val realRoomIdCache = ConcurrentHashMap<String, String>()
    private val roomIdToUidCache = ConcurrentHashMap<String, String>()

    private fun putBoundedCache(cache: ConcurrentHashMap<String, String>, key: String, value: String) {
        if (key.isEmpty() || value.isEmpty()) return
        if (cache.size >= MAX_ID_CACHE_ENTRIES && !cache.containsKey(key)) {
            val iterator = cache.keys.iterator()
            var removed = 0
            while (iterator.hasNext() && removed < MAX_ID_CACHE_ENTRIES / 4) {
                iterator.next()
                iterator.remove()
                removed++
            }
        }
        cache[key] = value
    }

    internal fun getCachedRealRoomId(roomId: String): String? {
        val normalized = BilibiliJson.normalizeRoomId(roomId)
        return if (normalized.isEmpty()) null else realRoomIdCache[normalized]
    }

    fun clearMemoryCaches() {
        cachedCategories = null
        realRoomIdCache.clear()
        roomIdToUidCache.clear()
        signer.invalidateNavCache()
    }

    @Volatile
    private var cachedBuvid: BuvidPair? = null

    @Volatile
    private var cachedCategories: CachedCategories? = null

    private data class BuvidPair(
        val buvid3: String,
        val buvid4: String,
        val fetchedAtMs: Long
    )

    private data class CachedCategories(
        val groups: List<LiveCategoryGroup>,
        val fetchedAtMs: Long
    )

    internal data class DanmuServerInfo(
        val token: String,
        val hosts: List<String>,
        val usedGuestFallback: Boolean = false
    )

    internal data class RawPlayUrlEntry(
        val url: String,
        val host: String,
        val protocolName: String,
        val formatName: String,
        val codecName: String,
        val currentQn: Int
    )

    internal data class ParsedPlayInfo(
        val realRoomId: String,
        val liveStatus: Int,
        val currentQn: Int,
        val qnDescriptions: Map<Int, String>,
        val acceptQns: List<Int>,
        val entries: List<RawPlayUrlEntry>,
        val usedGuestFallback: Boolean = false
    )

    data class ScoredStreamCandidate(
        val url: String,
        val hostDomain: String,
        val tierLabel: String,
        val format: StreamFormat,
        val formatLabel: String,
        val formatKey: String,
        val codecKey: String,
        val codecLabel: String,
        val score: Int
    )

    internal fun isAuthMarkedExpired(): Boolean =
        authStore.getAuthHealth(Platform.BILIBILI).hasExpiredAlert

    internal fun notifySessionExpiredAnomalyIfLoggedIn(reason: String = AUTH_ANOMALY_REASON_MINUS_101) {
        signer.invalidateNavCache()
        val rawAuthCookie = authStore.getCookie(Platform.BILIBILI)
        if (BilibiliCookieHelper.hasLoginSession(rawAuthCookie)) {
            authStore.notifyAuthAnomaly(Platform.BILIBILI, rawAuthCookie, reason)
        }
    }

    fun getLoggedInUid(): Long {
        if (isAuthMarkedExpired()) return 0L
        return BilibiliCookieHelper.extractDedeUserId(authStore.getCookie(Platform.BILIBILI))
    }

    suspend fun getEffectiveBuvid3(): String {
        val rawAuthCookie = authStore.getCookie(Platform.BILIBILI)
        val cookieBuvid = BilibiliCookieHelper.extractCookieValue(rawAuthCookie, "buvid3")
        if (!cookieBuvid.isNullOrBlank()) {
            return cookieBuvid
        }
        return ensureBuvid().buvid3.ifBlank { "i" }
    }

    suspend fun getEffectiveCookieHeader(overrideBuvid3: String? = null): String {
        if (isAuthMarkedExpired()) {
            return getGuestCookieHeader(overrideBuvid3 = overrideBuvid3)
        }
        val rawAuthCookie = authStore.getCookie(Platform.BILIBILI)
        val hasB3 = !BilibiliCookieHelper.extractCookieValue(rawAuthCookie, "buvid3").isNullOrBlank()
        val hasB4 = !BilibiliCookieHelper.extractCookieValue(rawAuthCookie, "buvid4").isNullOrBlank()
        val pair = if (hasB3 && hasB4) {
            BuvidPair("", "", clockMs())
        } else {
            ensureBuvid()
        }
        return BilibiliCookieHelper.mergeCookieHeader(
            authCookie = rawAuthCookie,
            buvid3 = pair.buvid3,
            buvid4 = pair.buvid4,
            overrideBuvid3 = overrideBuvid3
        )
    }

    internal suspend fun getGuestCookieHeader(overrideBuvid3: String? = null): String {
        val rawAuthCookie = authStore.getCookie(Platform.BILIBILI)
        val existingB3 = BilibiliCookieHelper.extractCookieValue(rawAuthCookie, "buvid3").orEmpty()
        val existingB4 = BilibiliCookieHelper.extractCookieValue(rawAuthCookie, "buvid4").orEmpty()
        val pair = if (existingB3.isNotBlank() && existingB4.isNotBlank()) {
            BuvidPair(existingB3, existingB4, clockMs())
        } else {
            ensureBuvid()
        }
        val b3 = existingB3.ifBlank { pair.buvid3 }.ifBlank { "i" }
        val b4 = existingB4.ifBlank { pair.buvid4 }
        return BilibiliCookieHelper.mergeCookieHeader(
            authCookie = "",
            buvid3 = b3,
            buvid4 = b4,
            overrideBuvid3 = overrideBuvid3
        )
    }

    private fun hasPersistedLoginSession(): Boolean {
        val rawAuth = authStore.getCookie(Platform.BILIBILI)
        return BilibiliCookieHelper.hasLoginSession(rawAuth) ||
            BilibiliCookieHelper.extractDedeUserId(rawAuth) > 0L
    }

    private suspend fun ensureBuvid(): BuvidPair {
        val now = clockMs()
        val existing = cachedBuvid
        if (existing != null && (now - existing.fetchedAtMs) < BUVID_CACHE_TTL_MS) {
            return existing
        }

        return buvidMutex.withLock {
            val recheckNow = clockMs()
            val rechecked = cachedBuvid
            if (rechecked != null && (recheckNow - rechecked.fetchedAtMs) < BUVID_CACHE_TTL_MS) {
                return@withLock rechecked
            }

            val fetched = withContext(Dispatchers.IO) {
                runCatchingSuspend {
                    val rawAuth = authStore.getCookie(Platform.BILIBILI)
                    val outboundAuth = BilibiliCookieHelper.sanitizeOutboundCookieHeader(rawAuth)
                    val reqBuilder = Request.Builder()
                        .url(URL_FINGER_SPI)
                        .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                        .header("Referer", DEFAULT_LIVE_REFERER)
                    if (outboundAuth.isNotBlank()) {
                        reqBuilder.header("Cookie", outboundAuth)
                    }
                    httpClient.newCall(reqBuilder.build()).useCancellable { resp ->
                        val body = resp.body.string()
                        if (!resp.isSuccessful || body.isBlank()) return@useCancellable null
                        val data = BilibiliJson.parseObject(body).obj("data") ?: return@useCancellable null
                        val b3 = data.str("b_3").trim()
                        val b4 = data.str("b_4").trim()
                        if (b3.isNotEmpty()) {
                            BuvidPair(buvid3 = b3, buvid4 = b4, fetchedAtMs = clockMs())
                        } else {
                            null
                        }
                    }
                }.getOrNull()
            }

            val resolved = fetched ?: rechecked ?: BuvidPair("i", "", recheckNow)
            cachedBuvid = resolved
            resolved
        }
    }

    override suspend fun getPopularRooms(page: Int): Result<List<LiveRoom>> = runCatchingSuspend {
        val safePage = page.coerceAtLeast(1)
        val params = mapOf(
            "platform" to "web",
            "sort" to "online",
            "page_size" to "30",
            "page" to safePage.toString()
        )
        val root = executeWbiGetJson(URL_LIST_BY_AREA, params)
        val code = root.int("code", -1)
        if (code == 0) {
            val list = root.obj("data")?.arr("list")
            val rooms = parseLiveRoomArray(list)
            if (rooms.isNotEmpty() || safePage > 1) {
                return@runCatchingSuspend rooms
            }
        }

        // Graceful fallback to room/v3/area/getRoomList
        fetchAreaRoomListFallback(parentId = "0", areaId = "0", page = safePage)
    }

    override suspend fun getCategories(): Result<List<LiveCategoryGroup>> = runCatchingSuspend {
        val now = System.currentTimeMillis()
        cachedCategories?.takeIf { (now - it.fetchedAtMs) < CATEGORY_CACHE_TTL_MS }?.let {
            return@runCatchingSuspend it.groups
        }

        categoryMutex.withLock {
            val recheckNow = System.currentTimeMillis()
            cachedCategories?.takeIf { (recheckNow - it.fetchedAtMs) < CATEGORY_CACHE_TTL_MS }?.let {
                return@withLock it.groups
            }

            val cookie = getEffectiveCookieHeader()
            val url = "$URL_AREA_GET_LIST?need_entrance=1&parent_id=0"
            val root = executeGetJson(url, cookieHeader = cookie)
            val code = root.int("code", -1)
            if (code != 0) {
                throw IllegalStateException("Area/getList 返回错误 code=$code (${root.str("message")})")
            }

            val dataArr = root.arr("data") ?: throw IllegalStateException("Area/getList data 为空")
            val groups = buildList {
                for (el in dataArr) {
                    val gObj = el as? JsonObject ?: continue
                    val groupId = gObj.str("id").trim()
                    val groupName = gObj.str("name").trim()
                    val subArr = gObj.arr("list") ?: continue
                    val children = buildList {
                        for (subEl in subArr) {
                            val subObj = subEl as? JsonObject ?: continue
                            val subId = subObj.str("id").trim()
                            if (subId.isEmpty()) continue
                            val parentId = subObj.str("parent_id").trim().ifEmpty { groupId }
                            val subName = subObj.str("name").trim()
                            val iconUrl = NetworkClientFactory.normalizeImageUrl(subObj.str("pic"), widthPx = 120)
                            add(
                                LiveCategory(
                                    platform = Platform.BILIBILI,
                                    id = subId,
                                    parentId = parentId,
                                    name = subName,
                                    parentName = groupName,
                                    iconUrl = iconUrl
                                )
                            )
                        }
                    }
                    if (groupId.isNotEmpty() && children.isNotEmpty()) {
                        add(
                            LiveCategoryGroup(
                                platform = Platform.BILIBILI,
                                id = groupId,
                                name = groupName,
                                children = children
                            )
                        )
                    }
                }
            }
            if (groups.isEmpty()) {
                throw IllegalStateException("Bilibili 分区列表为空")
            }
            cachedCategories = CachedCategories(groups = groups, fetchedAtMs = System.currentTimeMillis())
            groups
        }
    }

    override suspend fun getCategoryRooms(category: LiveCategory, page: Int): Result<List<LiveRoom>> = runCatchingSuspend {
        val safePage = page.coerceAtLeast(1)
        val (parentId, areaId) = resolveCategoryIds(category)

        val baseCookie = getEffectiveCookieHeader()
        var ticket = signer.getAccessIdTicket(cookieHeader = baseCookie, forceRefresh = false)

        if (ticket != null) {
            for (attempt in 0..1) {
                val activeTicket = ticket ?: break
                val boundCookie = getEffectiveCookieHeader(overrideBuvid3 = activeTicket.boundBuvid3)
                val params = mapOf(
                    "area_id" to areaId,
                    "page" to safePage.toString(),
                    "parent_area_id" to parentId,
                    "platform" to "web",
                    "sort_type" to "",
                    "vajra_business_key" to "",
                    "w_webid" to activeTicket.accessId,
                    "web_location" to "444.253"
                )
                val signedUrl = signer.signUrl(
                    baseUrl = URL_SECOND_GET_LIST,
                    params = params,
                    cookieHeader = boundCookie,
                    forceRefreshKeys = attempt > 0
                )
                val root = runCatchingSuspend { executeGetJson(signedUrl, cookieHeader = boundCookie) }.getOrNull()
                if (root != null && root.int("code", -1) == 0) {
                    return@runCatchingSuspend parseLiveRoomArray(root.obj("data")?.arr("list"))
                }
                if (attempt == 0) {
                    signer.invalidateAccessId()
                    ticket = signer.getAccessIdTicket(cookieHeader = baseCookie, forceRefresh = true)
                }
            }
        }

        // Graceful fallback when SSR w_webid is unavailable or blocked
        fetchAreaRoomListFallback(parentId = parentId, areaId = areaId, page = safePage)
    }

    private suspend fun fetchAreaRoomListFallback(parentId: String, areaId: String, page: Int): List<LiveRoom> {
        val cookie = getEffectiveCookieHeader()
        val url = URL_AREA_GET_ROOM_LIST.toHttpUrl().newBuilder()
            .addQueryParameter("platform", "web")
            .addQueryParameter("parent_area_id", parentId)
            .addQueryParameter("cate_id", "0")
            .addQueryParameter("area_id", areaId)
            .addQueryParameter("sort_type", "online")
            .addQueryParameter("page", page.toString())
            .addQueryParameter("page_size", "30")
            .build()
            .toString()
        val root = executeGetJson(url, cookieHeader = cookie)
        val code = root.int("code", -1)
        if (code != 0) {
            throw IllegalStateException("获取分区直播间失败 code=$code (${root.str("message")})")
        }
        val list = root.obj("data")?.arr("list") ?: root.arr("data")
        return parseLiveRoomArray(list)
    }

    private fun resolveCategoryIds(category: LiveCategory): Pair<String, String> {
        val rawId = category.id.trim()
        if (category.parentId.isNotBlank() && !rawId.contains('_')) {
            return category.parentId.trim() to rawId
        }
        if (rawId.contains('_')) {
            val parent = rawId.substringBefore('_').ifBlank { category.parentId.trim() }
            val child = rawId.substringAfter('_')
            if (parent.isNotBlank() && child.isNotBlank()) {
                return parent to child
            }
        }
        return category.parentId.trim().ifBlank { "0" } to rawId.ifBlank { "0" }
    }

    override suspend fun searchRooms(keyword: String, page: Int): Result<List<LiveRoom>> = runCatchingSuspend {
        val trimmedKeyword = keyword.trim()
        if (trimmedKeyword.isEmpty()) return@runCatchingSuspend emptyList()
        val safePage = page.coerceAtLeast(1)

        val params = linkedMapOf(
            "context" to "",
            "search_type" to "live",
            "cover_type" to "user_cover",
            "order" to "",
            "keyword" to trimmedKeyword,
            "category_id" to "",
            "__refresh__" to "",
            "_extra" to "",
            "highlight" to "0",
            "single_column" to "0",
            "page" to safePage.toString()
        )

        val cookie = getEffectiveCookieHeader()
        val urlBuilder = URL_SEARCH_TYPE.toHttpUrl().newBuilder()
        for ((k, v) in params) {
            urlBuilder.addQueryParameter(k, v)
        }
        var root = runCatchingSuspend {
            executeGetJson(
                url = urlBuilder.build().toString(),
                cookieHeader = cookie,
                referer = "https://search.bilibili.com/"
            )
        }.getOrNull()

        if (root == null || root.int("code", -1) != 0) {
            // Retry with WBI signature if plain search was rate-gated
            root = executeWbiGetJson(
                baseUrl = URL_SEARCH_TYPE,
                params = params,
                referer = "https://search.bilibili.com/"
            )
        }

        val code = root.int("code", -1)
        if (code != 0) {
            throw IllegalStateException("Bilibili 搜索失败 code=$code (${root.str("message")})")
        }

        val resultObj = root.obj("data")?.obj("result")
        val liveRoomsArr = resultObj?.arr("live_room")
        val liveUsersArr = resultObj?.arr("live_user")

        val rooms = ArrayList<LiveRoom>()
        val seenIds = HashSet<String>()

        if (liveRoomsArr != null) {
            for (el in liveRoomsArr) {
                val item = el as? JsonObject ?: continue
                val roomId = BilibiliJson.firstNonBlank(item.str("roomid"), item.str("id"))
                if (roomId.isEmpty() || roomId == "0" || !seenIds.add(roomId)) continue

                val status = mapLiveStatus(item.int("live_status", 1))
                val cover = NetworkClientFactory.normalizeImageUrl(
                    BilibiliJson.firstNonBlank(
                        item.str("user_cover"),
                        item.str("cover"),
                        item.str("uface")
                    )
                )
                val avatar = NetworkClientFactory.normalizeImageUrl(item.str("uface"), widthPx = 200)
                val viewerCount = item.long("online", 0L).takeIf { it > 0L }
                    ?: item.obj("watched_show")?.long("num", 0L)
                    ?: 0L
                val uid = item.str("uid").trim().takeIf { it.isNotEmpty() && it != "0" }
                if (uid != null) {
                    putBoundedCache(roomIdToUidCache, roomId, uid)
                }

                rooms.add(
                    LiveRoom(
                        platform = Platform.BILIBILI,
                        roomId = roomId,
                        realRoomId = roomId,
                        title = BilibiliJson.cleanText(item.str("title")).ifEmpty {
                            BilibiliJson.cleanText(item.str("uname"))
                        },
                        coverUrl = cover,
                        streamerName = BilibiliJson.cleanText(item.str("uname")),
                        streamerAvatar = avatar,
                        areaName = BilibiliJson.cleanText(
                            BilibiliJson.firstNonBlank(item.str("cate_name"), item.str("tags"))
                        ),
                        viewerCount = viewerCount,
                        status = status,
                        extraData = if (uid != null) mapOf("uid" to uid) else emptyMap()
                    )
                )
            }
        }

        if (rooms.isEmpty() && liveUsersArr != null) {
            for (el in liveUsersArr) {
                val item = el as? JsonObject ?: continue
                val roomId = item.str("roomid").trim()
                if (roomId.isEmpty() || roomId == "0" || !seenIds.add(roomId)) continue
                val isLive = item.bool("is_live", false) || item.int("live_status", 0) == 1
                val uname = BilibiliJson.cleanText(item.str("uname"))
                val avatar = NetworkClientFactory.normalizeImageUrl(item.str("uface"), widthPx = 200)
                val uid = item.str("uid").trim().takeIf { it.isNotEmpty() && it != "0" }
                if (uid != null) {
                    putBoundedCache(roomIdToUidCache, roomId, uid)
                }
                rooms.add(
                    LiveRoom(
                        platform = Platform.BILIBILI,
                        roomId = roomId,
                        realRoomId = roomId,
                        title = uname,
                        coverUrl = avatar,
                        streamerName = uname,
                        streamerAvatar = avatar,
                        areaName = BilibiliJson.cleanText(item.str("cate_name")),
                        viewerCount = item.long("attentions", 0L),
                        status = if (isLive) LiveStatus.LIVE else LiveStatus.OFFLINE,
                        extraData = if (uid != null) mapOf("uid" to uid) else emptyMap()
                    )
                )
            }
        }

        rooms.sortedBy { room ->
            when (room.status) {
                LiveStatus.LIVE -> 0
                LiveStatus.REPLAY -> 1
                LiveStatus.OFFLINE -> 2
            }
        }
    }

    /**
     * Resolves room details using `Room/get_info` + WBI-signed `getInfoByRoom`.
     * Never calls `/room/v1/Room/room_init` (HTTP 412 banned in late 2026).
     */
    override suspend fun getRoomDetail(roomId: String): Result<LiveRoom> = runCatchingSuspend {
        val normalizedId = BilibiliJson.normalizeRoomId(roomId)
        require(normalizedId.isNotEmpty()) { "无效的 Bilibili 房间号: $roomId" }

        val cookie = getEffectiveCookieHeader()
        val lookupId = realRoomIdCache[normalizedId] ?: normalizedId
        val getInfoUrl = "$URL_ROOM_GET_INFO?room_id=$lookupId"
        val getInfoRoot = executeGetJson(getInfoUrl, cookieHeader = cookie)
        val getInfoCode = getInfoRoot.int("code", -1)
        if (getInfoCode != 0) {
            val msg = BilibiliJson.firstNonBlank(getInfoRoot.str("msg"), getInfoRoot.str("message"))
            throw IllegalStateException("Room/get_info 失败 (roomId=$normalizedId, code=$getInfoCode, msg=$msg)")
        }

        val basicData = getInfoRoot.obj("data")
            ?: throw IllegalStateException("Room/get_info data 为空 (roomId=$normalizedId)")
        val realRoomId = basicData.str("room_id").trim().ifEmpty { lookupId }
        val shortId = basicData.str("short_id").trim()
        putBoundedCache(realRoomIdCache, normalizedId, realRoomId)
        putBoundedCache(realRoomIdCache, realRoomId, realRoomId)
        if (shortId.isNotEmpty() && shortId != "0") {
            putBoundedCache(realRoomIdCache, shortId, realRoomId)
        }
        val uid = basicData.str("uid").trim()
        if (uid.isNotEmpty() && uid != "0") {
            putBoundedCache(roomIdToUidCache, normalizedId, uid)
            putBoundedCache(roomIdToUidCache, realRoomId, uid)
            if (shortId.isNotEmpty() && shortId != "0") {
                putBoundedCache(roomIdToUidCache, shortId, uid)
            }
        }

        val detailedData = runCatchingSuspend {
            val wbiRoot = executeWbiGetJson(
                baseUrl = URL_GET_INFO_BY_ROOM,
                params = mapOf(
                    "room_id" to realRoomId,
                    "web_location" to "444.8"
                ),
                referer = "https://live.bilibili.com/$realRoomId"
            )
            if (wbiRoot.int("code", -1) == 0) wbiRoot.obj("data") else null
        }.getOrNull()

        val roomInfoObj = detailedData?.obj("room_info") ?: basicData
        val anchorBaseObj = detailedData?.obj("anchor_info")?.obj("base_info")

        var streamerName = BilibiliJson.cleanText(
            BilibiliJson.firstNonBlank(
                anchorBaseObj?.str("uname"),
                basicData.str("uname")
            )
        )
        var streamerAvatar = NetworkClientFactory.normalizeImageUrl(
            BilibiliJson.firstNonBlank(
                anchorBaseObj?.str("face"),
                basicData.str("face")
            ),
            widthPx = 200
        )

        if (streamerName.isEmpty() && uid.isNotEmpty() && uid != "0") {
            try {
                val masterRoot = executeGetJson("$URL_MASTER_INFO?uid=$uid", cookieHeader = cookie)
                val masterInfo = masterRoot.obj("data")?.obj("info")
                if (masterInfo != null) {
                    streamerName = BilibiliJson.cleanText(masterInfo.str("uname"))
                    if (streamerAvatar.isEmpty()) {
                        streamerAvatar = NetworkClientFactory.normalizeImageUrl(masterInfo.str("face"), widthPx = 200)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
            }
        }

        val liveStatusInt = roomInfoObj.int("live_status", basicData.int("live_status", -1))
        check(liveStatusInt in 0..2) { "B 站未返回可识别的开播状态" }
        val title = BilibiliJson.cleanText(
            BilibiliJson.firstNonBlank(roomInfoObj.str("title"), basicData.str("title"))
        )
        val coverUrl = NetworkClientFactory.normalizeImageUrl(
            BilibiliJson.firstNonBlank(
                roomInfoObj.str("user_cover"),
                roomInfoObj.str("keyframe"),
                roomInfoObj.str("cover"),
                basicData.str("user_cover"),
                basicData.str("keyframe")
            )
        )
        val areaName = BilibiliJson.firstNonBlank(
            roomInfoObj.str("area_name"),
            basicData.str("area_name"),
            roomInfoObj.str("parent_area_name"),
            basicData.str("parent_area_name")
        )
        val viewerCount = roomInfoObj.long("online", basicData.long("online", 0L)).takeIf { it > 0L }
            ?: detailedData?.obj("watched_show")?.long("num", 0L)
            ?: basicData.long("online", 0L)
        val introduction = BilibiliJson.cleanText(
            BilibiliJson.firstNonBlank(
                roomInfoObj.str("description"),
                basicData.str("description")
            )
        )

        LiveRoom(
            platform = Platform.BILIBILI,
            roomId = normalizedId,
            realRoomId = realRoomId,
            title = title,
            coverUrl = coverUrl,
            streamerName = streamerName.ifEmpty { "B站主播 $realRoomId" },
            streamerAvatar = streamerAvatar,
            areaName = areaName,
            viewerCount = viewerCount,
            status = mapLiveStatus(liveStatusInt),
            introduction = introduction,
            extraData = buildMap {
                if (uid.isNotEmpty()) put("uid", uid)
                if (shortId.isNotEmpty() && shortId != "0") put("short_id", shortId)
            }
        )
    }

    /**
     * Batch-refreshes followed Bilibili rooms with known anchor UIDs in a single POST to
     * `Room/get_status_info_by_uids` (slashing 2*N sequential requests to 1 call).
     * Rooms lacking a known `uid` are omitted so [LivePlatformRegistry] falls back to
     * [getRoomDetail] once and populates `extraData["uid"]` for all subsequent refreshes.
     */
    override suspend fun refreshRoomsStatusBatch(rooms: List<LiveRoom>): Map<String, LiveRoom>? {
        if (rooms.isEmpty()) return null
        val roomsByUid = LinkedHashMap<Long, MutableList<LiveRoom>>()
        for (saved in rooms) {
            val normalizedId = BilibiliJson.normalizeRoomId(saved.roomId)
            val realId = saved.realRoomId.trim()
            val uidStr = saved.extraData["uid"]?.trim()?.takeIf { it.isNotEmpty() && it != "0" }
                ?: roomIdToUidCache[normalizedId]
                ?: realId.takeIf { it.isNotEmpty() }?.let { roomIdToUidCache[it] }
                ?: continue
            val uidLong = uidStr.toLongOrNull()?.takeIf { it > 0L } ?: continue
            roomsByUid.getOrPut(uidLong) { ArrayList(1) }.add(saved)
        }
        if (roomsByUid.isEmpty()) return null

        val cookie = getEffectiveCookieHeader()
        val resolved = LinkedHashMap<String, LiveRoom>(rooms.size)
        val uidChunks = roomsByUid.keys.chunked(STATUS_BATCH_CHUNK_SIZE)
        for (chunk in uidChunks) {
            val bodyJson = "{\"uids\":[${chunk.joinToString(",")}]}"
            val root = executePostJson(
                url = URL_STATUS_INFO_BY_UIDS,
                jsonBody = bodyJson,
                cookieHeader = cookie
            )
            if (root.int("code", -1) != 0) continue
            val parsed = parseStatusInfoByUidsResponse(
                roomsByUid = chunk.associate { uid -> uid.toString() to roomsByUid.getValue(uid) },
                root = root
            )
            for ((savedRoomId, fresh) in parsed) {
                resolved[savedRoomId] = fresh
                val normalized = BilibiliJson.normalizeRoomId(savedRoomId)
                if (fresh.realRoomId.isNotEmpty()) {
                    if (normalized.isNotEmpty()) putBoundedCache(realRoomIdCache, normalized, fresh.realRoomId)
                    putBoundedCache(realRoomIdCache, fresh.realRoomId, fresh.realRoomId)
                }
                fresh.extraData["uid"]?.takeIf { it.isNotEmpty() && it != "0" }?.let { uid ->
                    if (normalized.isNotEmpty()) putBoundedCache(roomIdToUidCache, normalized, uid)
                    if (fresh.realRoomId.isNotEmpty()) putBoundedCache(roomIdToUidCache, fresh.realRoomId, uid)
                }
            }
        }
        return resolved.takeIf { it.isNotEmpty() }
    }

    /**
     * Resolves multi-bitrate qualities and multi-CDN stream lines in at most 2 HTTP calls (never N+1).
     */
    override suspend fun resolvePlayableStream(
        roomId: String,
        preferredQualityId: String?,
        preferredLineId: String?
    ): Result<PlayableStream> = runCatchingSuspend {
        val normalizedId = BilibiliJson.normalizeRoomId(roomId)
        require(normalizedId.isNotEmpty()) { "无效的 Bilibili 房间号: $roomId" }

        val lookupId = realRoomIdCache[normalizedId] ?: normalizedId
        val initialTargetQn = parseRequestedQn(preferredQualityId) ?: QN_ORIGIN
        val firstPlayInfo = fetchRoomPlayInfo(roomId = lookupId, qn = initialTargetQn)
        val realRoomId = firstPlayInfo.realRoomId.ifEmpty { lookupId }
        putBoundedCache(realRoomIdCache, normalizedId, realRoomId)
        putBoundedCache(realRoomIdCache, realRoomId, realRoomId)

        if (firstPlayInfo.entries.isEmpty()) {
            if (firstPlayInfo.liveStatus == 0 || firstPlayInfo.liveStatus == 2) {
                throw RoomUnavailableException(mapLiveStatus(firstPlayInfo.liveStatus))
            }
            throw IllegalStateException("未获取到可用流地址 (roomId=$normalizedId, realRoomId=$realRoomId)")
        }

        val qualities = buildQualities(firstPlayInfo.qnDescriptions, firstPlayInfo.acceptQns)
        val availableQns = qualities.mapNotNull { it.id.toIntOrNull() }

        var activePlayInfo = firstPlayInfo
        val followUpTargetQn: Int? = if (
            initialTargetQn >= QN_ORIGIN &&
            firstPlayInfo.currentQn in 1..399
        ) {
            firstPlayInfo.acceptQns.firstOrNull {
                it > firstPlayInfo.currentQn && it != initialTargetQn
            }
        } else if (preferredQualityId.isNullOrBlank() && firstPlayInfo.currentQn >= QN_ORIGIN) {
            firstPlayInfo.acceptQns
                .filter { it in (firstPlayInfo.currentQn + 1)..QN_ORIGIN_PRO }
                .maxOrNull()
                ?.takeIf { it != initialTargetQn }
        } else if (!preferredQualityId.isNullOrBlank()) {
            matchAvailableQn(preferredQualityId, qualities, availableQns)?.takeIf {
                it != firstPlayInfo.currentQn && it != initialTargetQn
            }
        } else {
            null
        }

        if (followUpTargetQn != null) {
            // At most 1 follow-up fetch for degraded-Origin upgrade, high-tier auto-upgrade, or exact target QN
            val secondPlayInfo = runCatchingSuspend {
                fetchRoomPlayInfo(
                    roomId = realRoomId,
                    qn = followUpTargetQn,
                    forceGuest = firstPlayInfo.usedGuestFallback
                )
            }.getOrNull()
            if (secondPlayInfo != null && secondPlayInfo.entries.isNotEmpty()) {
                activePlayInfo = secondPlayInfo
            }
        }

        val streamHeaders = mapOf(
            "Referer" to "https://live.bilibili.com/$realRoomId",
            "Origin" to "https://live.bilibili.com",
            "User-Agent" to NetworkClientFactory.DESKTOP_CHROME_UA
        )

        val candidateUrls = buildRankedCandidates(
            entries = activePlayInfo.entries,
            headers = streamHeaders,
            targetQn = activePlayInfo.currentQn
        )
        if (candidateUrls.isEmpty()) {
            throw IllegalStateException("Bilibili 直播间 $realRoomId 无可播放 CDN 线路")
        }

        val lines = candidateUrls.map { it.line }
        val selectedCandidate = if (!preferredLineId.isNullOrBlank()) {
            candidateUrls.firstOrNull {
                it.line.id.equals(preferredLineId, ignoreCase = true) ||
                    it.line.cdnTag.equals(preferredLineId, ignoreCase = true) ||
                    it.line.name.equals(preferredLineId, ignoreCase = true)
            } ?: candidateUrls.first()
        } else {
            candidateUrls.first()
        }

        val orderedCandidates = if (selectedCandidate == candidateUrls.first()) {
            candidateUrls
        } else {
            buildList(candidateUrls.size) {
                add(selectedCandidate)
                for (c in candidateUrls) {
                    if (c != selectedCandidate) add(c)
                }
            }
        }

        val resolvedQualities = if (activePlayInfo !== firstPlayInfo) {
            val mergedDesc = LinkedHashMap<Int, String>().apply {
                putAll(firstPlayInfo.qnDescriptions)
                putAll(activePlayInfo.qnDescriptions)
            }
            val mergedAccept = (firstPlayInfo.acceptQns + activePlayInfo.acceptQns).distinct()
            buildQualities(mergedDesc, mergedAccept).ifEmpty { qualities }
        } else {
            qualities
        }

        val finalQualities = if (resolvedQualities.isNotEmpty()) {
            resolvedQualities
        } else {
            val qn = activePlayInfo.currentQn.takeIf { it > 0 } ?: QN_ORIGIN
            listOf(
                StreamQuality(
                    id = qn.toString(),
                    name = defaultQnName(qn),
                    bitrate = estimateBitrateKbps(qn),
                    sortOrder = qn
                )
            )
        }

        val currentQuality = finalQualities.firstOrNull { it.id == activePlayInfo.currentQn.toString() }
            ?: finalQualities.first()

        val expiresAtEpochSec = selectedCandidate.url.toHttpUrlOrNull()
            ?.queryParameter("expires")
            ?.toLongOrNull()

        PlayableStream(
            platform = Platform.BILIBILI,
            roomId = normalizedId,
            realRoomId = realRoomId,
            qualities = finalQualities,
            lines = lines,
            currentQuality = currentQuality,
            currentLine = selectedCandidate.line,
            url = selectedCandidate.url,
            candidateUrls = orderedCandidates,
            headers = streamHeaders,
            format = selectedCandidate.format,
            expiresAtEpochSec = expiresAtEpochSec
        )
    }

    override fun createDanmakuClient(room: LiveRoom): DanmakuClient =
        BilibiliDanmakuClient(
            room = room,
            extractor = this,
            httpClient = httpClient
        )

    override val danmakuSendCapability: DanmakuSendCapability =
        DanmakuSendCapability.Supported(
            maxLength = 40,
            cooldownMs = 1_500L
        )

    override suspend fun sendDanmaku(room: LiveRoom, content: String): DanmakuSendResult {
        val trimmed = content.trim()
        if (trimmed.isEmpty()) {
            return DanmakuSendResult.Rejected("弹幕内容不能为空")
        }
        val rawCookie = authStore.getCookie(Platform.BILIBILI)
        if (!BilibiliCookieHelper.hasLoginSession(rawCookie)) {
            return DanmakuSendResult.AuthRequired("请先登录 B 站账号后再发送弹幕")
        }
        val csrf = BilibiliCookieHelper.extractCookieValue(rawCookie, "bili_jct").orEmpty().trim()
        if (csrf.isEmpty()) {
            return DanmakuSendResult.AuthRequired("当前 B 站凭证缺少 bili_jct，请重新登录")
        }

        val normalizedInput = BilibiliJson.normalizeRoomId(room.realRoomId.ifBlank { room.roomId })
        val targetRoomId = resolveTargetRoomIdForSend(room, normalizedInput)
        if (targetRoomId.isEmpty()) {
            return DanmakuSendResult.Rejected("无效的 B 站直播间号")
        }

        val effectiveCookie = getEffectiveCookieHeader()
        val requestUrl = try {
            signer.signUrl(
                baseUrl = sendDanmakuUrl,
                params = mapOf("web_location" to "444.8"),
                cookieHeader = effectiveCookie
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            sendDanmakuUrl
        }

        val rndSec = (clockMs() / 1_000L).toString()
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("bubble", "0")
            .addFormDataPart("msg", trimmed)
            .addFormDataPart("color", "16777215")
            .addFormDataPart("mode", "1")
            .addFormDataPart("room_type", "0")
            .addFormDataPart("jumpfrom", "0")
            .addFormDataPart("reply_mid", "0")
            .addFormDataPart("reply_attr", "0")
            .addFormDataPart("replay_dmid", "")
            .addFormDataPart("statistics", """{"appId":100,"platform":5}""")
            .addFormDataPart("reply_type", "0")
            .addFormDataPart("reply_uname", "")
            .addFormDataPart("fontsize", "25")
            .addFormDataPart("rnd", rndSec)
            .addFormDataPart("roomid", targetRoomId)
            .addFormDataPart("csrf", csrf)
            .addFormDataPart("csrf_token", csrf)
            .build()

        return try {
            val responseText = withContext(Dispatchers.IO) {
                val request = Request.Builder()
                    .url(requestUrl)
                    .post(body)
                    .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                    .header("Accept", "application/json, text/plain, */*")
                    .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                    .header("Origin", DEFAULT_LIVE_ORIGIN)
                    .header("Referer", "https://live.bilibili.com/$targetRoomId")
                    .header("Cookie", effectiveCookie)
                    .build()
                httpClient.newCall(request).useCancellable { resp ->
                    if (!resp.isSuccessful) {
                        throw IOException("HTTP ${resp.code}")
                    }
                    resp.body.string()
                }
            }
            val root = BilibiliJson.parseObject(responseText)
            parseSendDanmakuResponse(root, rawCookie)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            DanmakuSendResult.NetworkError("发送失败: ${t.message ?: "网络异常"}")
        }
    }

    private suspend fun resolveTargetRoomIdForSend(room: LiveRoom, normalizedInput: String): String {
        val cached = realRoomIdCache[normalizedInput]
        if (!cached.isNullOrBlank()) return cached
        val explicitReal = BilibiliJson.normalizeRoomId(room.realRoomId)
        if (explicitReal.isNotEmpty() && explicitReal != room.roomId) {
            putBoundedCache(realRoomIdCache, normalizedInput, explicitReal)
            return explicitReal
        }
        val detailReal = runCatchingSuspend { getRoomDetail(normalizedInput).getOrNull()?.realRoomId }
            .getOrNull()
            ?.let { BilibiliJson.normalizeRoomId(it) }
            .orEmpty()
        if (detailReal.isNotEmpty()) {
            putBoundedCache(realRoomIdCache, normalizedInput, detailReal)
            return detailReal
        }
        return normalizedInput
    }

    internal fun parseSendDanmakuResponse(root: JsonObject, rawCookie: String): DanmakuSendResult {
        val code = root.int("code", -1)
        val rawMsg = root.str("message").ifBlank { root.str("msg") }.trim()
        if (code == 0) {
            val lower = rawMsg.lowercase()
            return when {
                lower == "f" -> DanmakuSendResult.Rejected("弹幕包含平台敏感词，未发出")
                lower == "k" -> DanmakuSendResult.Rejected("弹幕触发直播间屏蔽词，未发出")
                lower == "fire" || lower == "max limit" ->
                    DanmakuSendResult.Rejected("当前直播间弹幕受限，未发出")
                lower == "msg repeat" -> DanmakuSendResult.RateLimited("请勿重复发送相同弹幕")
                lower == "msg in 1s" -> DanmakuSendResult.RateLimited("发送太快，请稍后再试", 2_000L)
                rawMsg.isNotEmpty() && !rawMsg.equals("ok", ignoreCase = true) ->
                    DanmakuSendResult.Rejected(rawMsg)
                else -> DanmakuSendResult.Success()
            }
        }
        if (code == -101 || code == -111 || code == -403) {
            authStore.notifyAuthAnomaly(Platform.BILIBILI, rawCookie, "bili_send_danmaku_$code")
            return DanmakuSendResult.AuthExpired(
                rawMsg.ifBlank { "B 站登录状态已失效，请重新登录" }
            )
        }
        if (code == 10030 || code == 10031 || code == 1990000 ||
            rawMsg.contains("频率") || rawMsg.contains("过快") || rawMsg.contains("频繁")
        ) {
            return DanmakuSendResult.RateLimited(
                message = rawMsg.ifBlank { "发言频率过快，请稍后再试" },
                retryAfterMs = 3_000L
            )
        }
        return DanmakuSendResult.Rejected(
            rawMsg.ifBlank { "发送弹幕失败 (code=$code)" }
        )
    }

    override suspend fun createQrLoginSession(): Result<QrLoginSession> = runCatchingSuspend {
        val root = executeGetJson(
            url = URL_QR_GENERATE,
            cookieHeader = "",
            referer = WWW_BILIBILI_REFERER,
            origin = WWW_BILIBILI_ORIGIN
        )
        val code = root.int("code", -1)
        if (code != 0) {
            throw IllegalStateException("申请 Bilibili 登录二维码失败 code=$code (${root.str("message")})")
        }
        val data = root.obj("data") ?: throw IllegalStateException("二维码响应缺少 data")
        val qrUrl = data.str("url").trim()
        val pollKey = data.str("qrcode_key").trim()
        if (qrUrl.isEmpty() || pollKey.isEmpty()) {
            throw IllegalStateException("Bilibili 未返回有效二维码内容")
        }
        QrLoginSession(
            platform = Platform.BILIBILI,
            qrContentUrl = qrUrl,
            pollKey = pollKey
        )
    }

    override suspend fun pollQrLoginSession(session: QrLoginSession): Result<QrPollStatus> = runCatchingSuspend {
        val key = session.pollKey.trim()
        require(key.isNotEmpty()) { "缺少 qrcode_key" }

        val pollUrl = URL_QR_POLL.toHttpUrl().newBuilder()
            .addQueryParameter("qrcode_key", key)
            .addQueryParameter("source", "main-fe-header")
            .build()
            .toString()

        val (body, setCookies) = withContext(Dispatchers.IO) {
            val req = Request.Builder()
                .url(pollUrl)
                .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                .header("Referer", WWW_BILIBILI_REFERER)
                .header("Origin", WWW_BILIBILI_ORIGIN)
                .build()
            httpClient.newCall(req).useCancellable { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("查询扫码状态失败 HTTP ${resp.code}")
                }
                val text = resp.body.string()
                text to resp.headers("Set-Cookie")
            }
        }

        val root = BilibiliJson.parseObject(body)
        val topCode = root.int("code", -1)
        if (topCode != 0) {
            return@runCatchingSuspend QrPollStatus.Error("查询扫码状态异常 ($topCode): ${root.str("message")}")
        }

        val data = root.obj("data")
            ?: return@runCatchingSuspend QrPollStatus.Error("扫码状态响应缺少 data")
        val statusCode = data.int("code", -1)
        val statusMessage = data.str("message")

        when (statusCode) {
            86101 -> QrPollStatus.WaitingScan
            86090 -> QrPollStatus.ScannedWaitingConfirm
            86038 -> QrPollStatus.Expired(statusMessage.ifBlank { "二维码已过期" })
            0 -> {
                val existingRaw = authStore.getCookie(Platform.BILIBILI)
                val existingB3 = BilibiliCookieHelper.extractCookieValue(existingRaw, "buvid3").orEmpty()
                val existingB4 = BilibiliCookieHelper.extractCookieValue(existingRaw, "buvid4").orEmpty()
                val buvidPair = if (existingB3.isNotBlank() && existingB4.isNotBlank()) {
                    BuvidPair(existingB3, existingB4, clockMs())
                } else {
                    ensureBuvid()
                }
                val callbackUrl = data.str("url")
                val refreshToken = data.str("refresh_token").trim()
                val cookie = BilibiliCookieHelper.extractQrLoginCookie(
                    setCookieHeaders = setCookies,
                    callbackUrl = callbackUrl,
                    existingBuvid3 = existingB3.ifBlank { buvidPair.buvid3.takeIf { it != "i" }.orEmpty() },
                    existingBuvid4 = existingB4.ifBlank { buvidPair.buvid4 },
                    refreshToken = refreshToken
                )
                if (cookie.isBlank()) {
                    return@runCatchingSuspend QrPollStatus.Error("扫码确认成功但未能提取登录 Cookie")
                }

                authStore.setCookie(Platform.BILIBILI, cookie)
                signer.invalidateWbiKeys()
                signer.invalidateAccessId()
                signer.invalidateNavCache()

                val userSummary = fetchLoggedInUserSummary(cookie)
                    .ifBlank {
                        val uid = BilibiliCookieHelper.extractDedeUserId(cookie)
                        if (uid > 0L) "UID:$uid" else "B站已登录用户"
                    }
                QrPollStatus.Success(cookie = cookie, userSummary = userSummary)
            }
            else -> QrPollStatus.Error("未知扫码状态 ($statusCode): $statusMessage")
        }
    }

    override suspend fun enrichSavedCookie(rawCookie: String): String {
        if (rawCookie.isBlank()) return ""
        val cookies = BilibiliCookieHelper.parseCookieMap(rawCookie)
        if (cookies.isEmpty()) return rawCookie.trim()

        if (cookies["buvid3"].isNullOrBlank() || cookies["buvid4"].isNullOrBlank()) {
            val existingRaw = authStore.getCookie(Platform.BILIBILI)
            val existingB3 = BilibiliCookieHelper.extractCookieValue(existingRaw, "buvid3").orEmpty()
            val existingB4 = BilibiliCookieHelper.extractCookieValue(existingRaw, "buvid4").orEmpty()
            val buvidPair = if (
                (cookies["buvid3"] ?: existingB3).isNotBlank() &&
                (cookies["buvid4"] ?: existingB4).isNotBlank()
            ) {
                BuvidPair(existingB3, existingB4, clockMs())
            } else {
                ensureBuvid()
            }
            if (cookies["buvid3"].isNullOrBlank()) {
                val resolvedB3 = existingB3.ifBlank { buvidPair.buvid3.takeIf { it != "i" }.orEmpty() }
                if (resolvedB3.isNotBlank()) {
                    cookies["buvid3"] = resolvedB3
                }
            }
            if (cookies["buvid4"].isNullOrBlank()) {
                val resolvedB4 = existingB4.ifBlank { buvidPair.buvid4 }
                if (resolvedB4.isNotBlank()) {
                    cookies["buvid4"] = resolvedB4
                }
            }
        }

        refreshBiliTicketIfNeeded(cookies)
        return BilibiliCookieHelper.formatCookieMap(cookies)
    }

    override suspend fun inspectAndRenewSession(
        rawCookie: String,
        allowRenewal: Boolean
    ): PlatformSessionCheckResult {
        if (rawCookie.isBlank()) {
            return PlatformSessionCheckResult.NotLoggedIn
        }

        val workingCookies = BilibiliCookieHelper.parseCookieMap(rawCookie)
        if (workingCookies["SESSDATA"].isNullOrBlank()) {
            return PlatformSessionCheckResult.InvalidFormat("缺少 B站核心登录凭证 SESSDATA")
        }

        val initialPersistedSnapshot = BilibiliCookieHelper.formatCookieMap(workingCookies)
        val normalizedRefreshKey =
            !workingCookies[BilibiliCookieHelper.KEY_AC_TIME_VALUE].isNullOrBlank() &&
                !rawCookie.contains("${BilibiliCookieHelper.KEY_AC_TIME_VALUE}=")
        val prevUid = workingCookies["DedeUserID"]?.trim().orEmpty()
        val localExpiry = BilibiliCookieHelper.parseSessdataExpiryEpochSec(workingCookies)
        val hasRefreshToken = !workingCookies[BilibiliCookieHelper.KEY_AC_TIME_VALUE].isNullOrBlank()

        fun resolveTransientOrLocallyExpired(reason: String): PlatformSessionCheckResult {
            val nowSec = clockMs() / 1000L
            return if (localExpiry != null && nowSec > localExpiry + SESSDATA_LOCAL_EXPIRY_GRACE_SEC && !hasRefreshToken) {
                PlatformSessionCheckResult.Expired(
                    reason = "B站 SESSDATA 已超过有效期",
                    previousAccountId = prevUid
                )
            } else {
                PlatformSessionCheckResult.TransientError(reason)
            }
        }

        val outboundNavCookie = BilibiliCookieHelper.formatOutboundCookieMap(workingCookies)
        val navRoot = try {
            signer.fetchNavResponseObject(cookieHeader = outboundNavCookie)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            return resolveTransientOrLocallyExpired(
                "B站登录态校验网络异常: ${t.message ?: t::class.simpleName}"
            )
        }

        val navCode = navRoot.int("code", -1)
        val navData = navRoot.obj("data")

        val explicitNotLoggedIn = navData != null && "isLogin" in navData && !navData.bool("isLogin", false)
        if (navCode == -101 || explicitNotLoggedIn || (navCode == 0 && navData?.bool("isLogin", false) != true)) {
            signer.invalidateNavCache()
            return PlatformSessionCheckResult.Expired(
                reason = "B站登录凭证已失效 (-101)，请重新登录",
                previousAccountId = prevUid
            )
        }
        if (navCode != 0) {
            return resolveTransientOrLocallyExpired(
                "B站登录态校验响应异常 ($navCode): ${navRoot.str("message")}"
            )
        }

        val uname = navData?.str("uname")?.trim().orEmpty()
        val mid = navData?.str("mid")?.trim()?.takeIf { it.isNotEmpty() && it != "0" } ?: prevUid

        var ticketRotated = false
        var cookieRefreshed = false
        if (allowRenewal) {
            ticketRotated = refreshBiliTicketIfNeeded(workingCookies)
            cookieRefreshed = tryFiveStepWebCookieRefresh(workingCookies)
            if (cookieRefreshed) {
                signer.invalidateNavCache()
            }
        }

        val finalPersistedSnapshot = BilibiliCookieHelper.formatCookieMap(workingCookies)
        val updatedCookie = if (
            cookieRefreshed ||
            ticketRotated ||
            normalizedRefreshKey ||
            finalPersistedSnapshot != initialPersistedSnapshot
        ) {
            finalPersistedSnapshot
        } else {
            null
        }

        return PlatformSessionCheckResult.Valid(
            updatedCookie = updatedCookie,
            autoRenewed = cookieRefreshed,
            accountName = uname,
            accountId = mid,
            expiresAtEpochSec = BilibiliCookieHelper.parseSessdataExpiryEpochSec(workingCookies)
        )
    }

    /**
     * Issues or rotates `bili_ticket` via Bilibili's pure-JVM `GenWebTicket` HMAC-SHA256 endpoint
     * whenever `bili_ticket` is missing or has fewer than 12 hours (`43200s`) remaining.
     * Never throws on network/server failure so main session checks are not blocked.
     */
    private suspend fun refreshBiliTicketIfNeeded(cookies: MutableMap<String, String>): Boolean {
        val nowSec = clockMs() / 1000L
        val existingTicket = cookies[BilibiliCookieHelper.KEY_BILI_TICKET]?.trim().orEmpty()
        val existingExpSec = BilibiliCookieHelper.parseBiliTicketExpiryEpochSec(cookies)
        if (existingTicket.isNotEmpty() && existingExpSec != null &&
            (existingExpSec - nowSec) >= BILI_TICKET_REFRESH_THRESHOLD_SEC
        ) {
            if (cookies[BilibiliCookieHelper.KEY_BILI_TICKET_EXPIRES].isNullOrBlank()) {
                cookies[BilibiliCookieHelper.KEY_BILI_TICKET_EXPIRES] = existingExpSec.toString()
                return true
            }
            return false
        }

        return try {
            val tsSec = clockMs() / 1000L
            val hexSign = BilibiliSigner.computeBiliTicketHexSign(tsSec)
            val csrf = cookies["bili_jct"]?.trim().orEmpty()
            val url = URL_GEN_WEB_TICKET.toHttpUrl().newBuilder()
                .addQueryParameter("key_id", "ec02")
                .addQueryParameter("hexsign", hexSign)
                .addEncodedQueryParameter("context%5Bts%5D", tsSec.toString())
                .addQueryParameter("csrf", csrf)
                .build()
                .toString()
            val outboundCookie = BilibiliCookieHelper.formatOutboundCookieMap(cookies)

            val root = withContext(Dispatchers.IO) {
                val reqBuilder = Request.Builder()
                    .url(url)
                    .post(ByteArray(0).toRequestBody(null))
                    .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                    .header("Referer", WWW_BILIBILI_REFERER)
                    .header("Origin", WWW_BILIBILI_ORIGIN)
                if (outboundCookie.isNotBlank()) {
                    reqBuilder.header("Cookie", outboundCookie)
                }
                httpClient.newCall(reqBuilder.build()).useCancellable { resp ->
                    val body = resp.body.string()
                    if (!resp.isSuccessful || body.isBlank()) return@useCancellable null
                    BilibiliJson.parseObject(body)
                }
            } ?: return false

            if (root.int("code", -1) != 0) return false
            val data = root.obj("data") ?: return false
            val ticket = data.str("ticket").trim()
            if (ticket.isEmpty()) return false

            val createdAt = data.long("created_at", 0L).takeIf { it > 0L } ?: tsSec
            val ttl = data.long("ttl", 0L).takeIf { it > 0L } ?: BILI_TICKET_DEFAULT_TTL_SEC
            val expiresAt = createdAt + ttl

            cookies[BilibiliCookieHelper.KEY_BILI_TICKET] = ticket
            cookies[BilibiliCookieHelper.KEY_BILI_TICKET_EXPIRES] = expiresAt.toString()
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Executes Bilibili's official 5-step Web Cookie renewal flow:
     * 1. `GET /x/passport-login/web/cookie/info?csrf=$oldBiliJct`
     * 2. RSA-OAEP (`SHA-256` + `MGF1ParameterSpec.SHA256`) encryption of `"refresh_$timestampMs"`
     * 3. `GET https://www.bilibili.com/correspond/1/$correspondPath` -> `<div id="1-name">` (`refreshCsrf`)
     * 4. `POST /x/passport-login/web/cookie/refresh` -> new `Set-Cookie` (`SESSDATA`, `bili_jct`, ...) + new `refresh_token`
     * 5. `POST /x/passport-login/web/confirm/refresh` with new outbound `Cookie`, `csrf=$newBiliJct`, `refresh_token=$oldAcTimeValue`
     */
    private suspend fun tryFiveStepWebCookieRefresh(cookies: MutableMap<String, String>): Boolean {
        val oldAcTimeValue = cookies[BilibiliCookieHelper.KEY_AC_TIME_VALUE]?.trim().orEmpty()
        val oldBiliJct = cookies["bili_jct"]?.trim().orEmpty()
        if (oldAcTimeValue.isEmpty() || oldBiliJct.isEmpty()) return false

        return try {
            val nowSec = clockMs() / 1000L
            val localExpiry = BilibiliCookieHelper.parseSessdataExpiryEpochSec(cookies)
            val oldOutboundCookie = BilibiliCookieHelper.formatOutboundCookieMap(cookies)

            // Step 1: cookie/info
            val infoUrl = URL_COOKIE_INFO.toHttpUrl().newBuilder()
                .addQueryParameter("csrf", oldBiliJct)
                .build()
                .toString()
            val infoRoot = executeGetJson(
                url = infoUrl,
                cookieHeader = oldOutboundCookie,
                referer = WWW_BILIBILI_REFERER,
                origin = WWW_BILIBILI_ORIGIN
            )
            if (infoRoot.int("code", -1) != 0) return false
            val infoData = infoRoot.obj("data")
            val serverRequestsRefresh = infoData?.bool("refresh", false) == true
            val withinProactiveWindow =
                localExpiry != null && (localExpiry - nowSec) < SESSDATA_PROACTIVE_REFRESH_WINDOW_SEC
            if (!serverRequestsRefresh && !withinProactiveWindow) {
                return false
            }

            // Step 2: RSA-OAEP SHA-256 MGF1 correspondPath
            val timestampMs = infoData?.long("timestamp", 0L)?.takeIf { it > 0L } ?: clockMs()
            val correspondPath = BilibiliSigner.generateCorrespondPath(
                timestampMs = timestampMs,
                publicKeyBase64 = correspondPublicKeyBase64
            )

            // Step 3: correspond/1/{correspondPath} (preserve OkHttp default GZIP decompression by NOT setting Accept-Encoding)
            val correspondUrl = "$URL_CORRESPOND_PREFIX$correspondPath"
            val correspondHtml = withContext(Dispatchers.IO) {
                val reqBuilder = Request.Builder()
                    .url(correspondUrl)
                    .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                    .header("Referer", WWW_BILIBILI_REFERER)
                if (oldOutboundCookie.isNotBlank()) {
                    reqBuilder.header("Cookie", oldOutboundCookie)
                }
                httpClient.newCall(reqBuilder.build()).useCancellable { resp ->
                    val html = resp.body.string()
                    if (!resp.isSuccessful || html.isBlank()) return@useCancellable null
                    html
                }
            } ?: return false

            val refreshCsrf = BilibiliSigner.extractRefreshCsrfFromHtml(correspondHtml) ?: return false

            // Step 4: cookie/refresh
            val (refreshBody, setCookies) = withContext(Dispatchers.IO) {
                val formBody = FormBody.Builder()
                    .add("csrf", oldBiliJct)
                    .add("refresh_csrf", refreshCsrf)
                    .add("source", "main_web")
                    .add("refresh_token", oldAcTimeValue)
                    .build()
                val reqBuilder = Request.Builder()
                    .url(URL_COOKIE_REFRESH)
                    .post(formBody)
                    .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                    .header("Referer", WWW_BILIBILI_REFERER)
                    .header("Origin", WWW_BILIBILI_ORIGIN)
                if (oldOutboundCookie.isNotBlank()) {
                    reqBuilder.header("Cookie", oldOutboundCookie)
                }
                httpClient.newCall(reqBuilder.build()).useCancellable { resp ->
                    val body = resp.body.string()
                    if (!resp.isSuccessful || body.isBlank()) return@useCancellable null
                    body to PlatformCookieUtils.collectRedirectChainSetCookies(resp)
                }
            } ?: return false

            val refreshRoot = BilibiliJson.parseObject(refreshBody)
            if (refreshRoot.int("code", -1) != 0) return false
            val newRefreshToken = refreshRoot.obj("data")?.str("refresh_token")?.trim().orEmpty()
            if (newRefreshToken.isEmpty()) return false

            val harvestedSetCookies = LinkedHashMap<String, String>()
            PlatformCookieUtils.applySetCookieHeaders(
                target = harvestedSetCookies,
                setCookieHeaders = setCookies,
                honorDeletions = false
            )
            if (harvestedSetCookies["SESSDATA"].isNullOrBlank()) {
                return false
            }

            val candidateCookies = LinkedHashMap(cookies)
            PlatformCookieUtils.applySetCookieHeaders(
                target = candidateCookies,
                setCookieHeaders = setCookies,
                honorDeletions = true,
                protectedKeys = PROTECTED_PERSISTED_COOKIE_KEYS
            )
            candidateCookies[BilibiliCookieHelper.KEY_AC_TIME_VALUE] = newRefreshToken

            cookies.clear()
            cookies.putAll(candidateCookies)
            signer.invalidateAccessId()
            signer.invalidateNavCache()

            // Step 5: confirm/refresh using Step 4's NEW outbound Cookie + NEW bili_jct + OLD refresh_token
            val newBiliJct = cookies["bili_jct"]?.trim().orEmpty()
            val newOutboundCookie = BilibiliCookieHelper.formatOutboundCookieMap(cookies)
            if (newBiliJct.isNotEmpty()) {
                try {
                    withContext(Dispatchers.IO) {
                        val confirmForm = FormBody.Builder()
                            .add("csrf", newBiliJct)
                            .add("refresh_token", oldAcTimeValue)
                            .build()
                        val reqBuilder = Request.Builder()
                            .url(URL_CONFIRM_REFRESH)
                            .post(confirmForm)
                            .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                            .header("Referer", WWW_BILIBILI_REFERER)
                            .header("Origin", WWW_BILIBILI_ORIGIN)
                        if (newOutboundCookie.isNotBlank()) {
                            reqBuilder.header("Cookie", newOutboundCookie)
                        }
                        httpClient.newCall(reqBuilder.build()).useCancellable { resp ->
                            resp.body.string()
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // Step 4 already rotated SESSDATA and refresh_token; keep the new credentials
                }
            }

            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        }
    }

    private suspend fun fetchLoggedInUserSummary(cookie: String): String =
        runCatchingSuspend {
            val navRoot = signer.fetchNavResponseObject(
                cookieHeader = BilibiliCookieHelper.sanitizeOutboundCookieHeader(cookie)
            )
            val data = navRoot.obj("data")
            if (data?.bool("isLogin", false) == true) {
                data.str("uname").trim()
            } else {
                ""
            }
        }.getOrDefault("")

    internal suspend fun fetchDanmuServerInfo(realRoomId: String): DanmuServerInfo {
        val params = mapOf(
            "id" to realRoomId,
            "type" to "0",
            "web_location" to "444.8"
        )
        val referer = "https://live.bilibili.com/$realRoomId"
        val rawAuthCookie = authStore.getCookie(Platform.BILIBILI)
        val hasSessdata = BilibiliCookieHelper.hasLoginSession(rawAuthCookie)
        val hasLogin = hasSessdata || BilibiliCookieHelper.extractDedeUserId(rawAuthCookie) > 0L

        if (isAuthMarkedExpired()) {
            val guestCookie = getGuestCookieHeader()
            val guestRoot = executeWbiGetJson(
                baseUrl = URL_GET_DANMU_INFO,
                params = params,
                referer = referer,
                cookieOverride = guestCookie
            )
            return parseDanmuServerInfoRoot(guestRoot, usedGuestFallback = true)
        }

        var hitMinus101 = false
        val primaryAttempt = runCatchingSuspend {
            val root = executeWbiGetJson(
                baseUrl = URL_GET_DANMU_INFO,
                params = params,
                referer = referer
            )
            if (root.int("code", -1) == -101) {
                hitMinus101 = true
            }
            parseDanmuServerInfoRoot(root, usedGuestFallback = false)
        }
        if (primaryAttempt.isSuccess) {
            return primaryAttempt.getOrThrow()
        }

        if (hitMinus101 && hasSessdata) {
            signer.invalidateNavCache()
            authStore.notifyAuthAnomaly(Platform.BILIBILI, rawAuthCookie, AUTH_ANOMALY_REASON_MINUS_101)
        }

        if (hasLogin) {
            val guestCookie = getGuestCookieHeader()
            val guestAttempt = runCatchingSuspend {
                val guestRoot = executeWbiGetJson(
                    baseUrl = URL_GET_DANMU_INFO,
                    params = params,
                    referer = referer,
                    cookieOverride = guestCookie
                )
                parseDanmuServerInfoRoot(guestRoot, usedGuestFallback = true)
            }
            if (guestAttempt.isSuccess) {
                return guestAttempt.getOrThrow()
            }
        }

        throw primaryAttempt.exceptionOrNull()
            ?: IllegalStateException("getDanmuInfo 失败 (roomId=$realRoomId)")
    }

    private fun parseDanmuServerInfoRoot(
        root: JsonObject,
        usedGuestFallback: Boolean
    ): DanmuServerInfo {
        val code = root.int("code", -1)
        if (code != 0) {
            throw IllegalStateException(
                "getDanmuInfo 失败 code=$code (${BilibiliJson.firstNonBlank(root.str("msg"), root.str("message"))})"
            )
        }
        val data = root.obj("data") ?: throw IllegalStateException("getDanmuInfo data 为空")
        val token = data.str("token").trim()
        val hostArr = data.arr("host_list")
        val hosts = ArrayList<String>()
        val seen = HashSet<String>()
        if (hostArr != null) {
            for (el in hostArr) {
                val h = (el as? JsonObject)?.str("host")?.trim().orEmpty()
                if (h.isNotEmpty() && seen.add(h)) {
                    hosts.add(h)
                }
            }
        }
        if (seen.add(DEFAULT_DANMAKU_HOST)) {
            hosts.add(DEFAULT_DANMAKU_HOST)
        }
        if (token.isEmpty()) {
            throw IllegalStateException("getDanmuInfo 未返回有效 token")
        }
        return DanmuServerInfo(
            token = token,
            hosts = hosts,
            usedGuestFallback = usedGuestFallback
        )
    }

    private suspend fun fetchRoomPlayInfo(
        roomId: String,
        qn: Int,
        forceGuest: Boolean = false
    ): ParsedPlayInfo {
        val rawAuthCookie = authStore.getCookie(Platform.BILIBILI)
        val hasSessdata = BilibiliCookieHelper.hasLoginSession(rawAuthCookie)
        val effectiveForceGuest = forceGuest || isAuthMarkedExpired()
        val canFallbackToGuest = !effectiveForceGuest &&
            (hasSessdata || BilibiliCookieHelper.extractDedeUserId(rawAuthCookie) > 0L)
        val initialCookie = if (effectiveForceGuest) getGuestCookieHeader() else getEffectiveCookieHeader()
        val primaryRoot = fetchRoomPlayInfoRawRoot(
            roomId = roomId,
            qn = qn,
            cookieHeader = initialCookie
        )
        val primaryCode = primaryRoot.int("code", -1)

        if (primaryCode == 0) {
            val primaryParsed = parsePlayInfoJson(
                roomId = roomId,
                targetQn = qn,
                root = primaryRoot,
                usedGuestFallback = effectiveForceGuest
            )
            if (primaryParsed.liveStatus == 0 || primaryParsed.entries.isNotEmpty() || !canFallbackToGuest) {
                return primaryParsed
            }
            val guestCookie = getGuestCookieHeader()
            val guestRoot = runCatchingSuspend {
                fetchRoomPlayInfoRawRoot(roomId = roomId, qn = qn, cookieHeader = guestCookie)
            }.getOrNull()
            if (guestRoot != null && guestRoot.int("code", -1) == 0) {
                val guestParsed = parsePlayInfoJson(
                    roomId = roomId,
                    targetQn = qn,
                    root = guestRoot,
                    usedGuestFallback = true
                )
                if (guestParsed.entries.isNotEmpty()) {
                    return guestParsed
                }
            }
            return primaryParsed
        }

        if (primaryCode == -101 && !effectiveForceGuest && hasSessdata) {
            signer.invalidateNavCache()
            authStore.notifyAuthAnomaly(Platform.BILIBILI, rawAuthCookie, AUTH_ANOMALY_REASON_MINUS_101)
        }

        if (canFallbackToGuest && primaryCode in setOf(-101, -352)) {
            val guestCookie = getGuestCookieHeader()
            val guestRoot = runCatchingSuspend {
                fetchRoomPlayInfoRawRoot(roomId = roomId, qn = qn, cookieHeader = guestCookie)
            }.getOrNull()
            if (guestRoot != null && guestRoot.int("code", -1) == 0) {
                return parsePlayInfoJson(
                    roomId = roomId,
                    targetQn = qn,
                    root = guestRoot,
                    usedGuestFallback = true
                )
            }
        }

        val msg = BilibiliJson.firstNonBlank(primaryRoot.str("message"), primaryRoot.str("msg"))
        throw IllegalStateException("getRoomPlayInfo 失败 code=$primaryCode ($msg)")
    }

    private suspend fun fetchRoomPlayInfoRawRoot(
        roomId: String,
        qn: Int,
        cookieHeader: String
    ): JsonObject {
        val referer = "https://live.bilibili.com/$roomId"
        val wbiParams = linkedMapOf(
            "room_id" to roomId,
            "protocol" to "0,1",
            "format" to "0,1,2",
            "codec" to "0,1",
            "qn" to qn.toString(),
            "platform" to "web",
            "ptype" to "8",
            "dolby" to "5",
            "panorama" to "1",
            "web_location" to "444.8"
        )
        val wbiRoot = runCatchingSuspend {
            executeWbiGetJson(
                baseUrl = URL_ROOM_PLAY_INFO,
                params = wbiParams,
                referer = referer,
                cookieOverride = cookieHeader
            )
        }.getOrNull()

        return if (wbiRoot != null && wbiRoot.int("code", 0) !in setOf(-352, -403)) {
            wbiRoot
        } else {
            val plainUrl = URL_ROOM_PLAY_INFO.toHttpUrl().newBuilder()
                .addQueryParameter("room_id", roomId)
                .addQueryParameter("protocol", "0,1")
                .addQueryParameter("format", "0,1,2")
                .addQueryParameter("codec", "0,1")
                .addQueryParameter("qn", qn.toString())
                .addQueryParameter("platform", "web")
                .addQueryParameter("ptype", "8")
                .addQueryParameter("dolby", "5")
                .addQueryParameter("panorama", "1")
                .build()
                .toString()
            executeGetJson(
                url = plainUrl,
                cookieHeader = cookieHeader,
                referer = referer
            )
        }
    }

    private fun parseLiveRoomArray(list: JsonArray?): List<LiveRoom> {
        if (list == null || list.isEmpty()) return emptyList()
        return buildList(list.size) {
            val seen = HashSet<String>(list.size)
            for (el in list) {
                val item = el as? JsonObject ?: continue
                val roomId = BilibiliJson.firstNonBlank(item.str("roomid"), item.str("room_id"))
                if (roomId.isEmpty() || roomId == "0" || !seen.add(roomId)) continue

                val uname = BilibiliJson.cleanText(item.str("uname"))
                val title = BilibiliJson.cleanText(item.str("title")).ifEmpty { uname }
                val coverUrl = NetworkClientFactory.normalizeImageUrl(
                    BilibiliJson.firstNonBlank(
                        item.str("cover"),
                        item.str("user_cover"),
                        item.str("system_cover"),
                        item.str("show_cover")
                    )
                )
                val avatarUrl = NetworkClientFactory.normalizeImageUrl(item.str("face"), widthPx = 200)
                val areaName = BilibiliJson.firstNonBlank(
                    item.str("area_name"),
                    item.str("area_v2_name"),
                    item.str("parent_name")
                )
                val viewerCount = item.long("online", 0L).takeIf { it > 0L }
                    ?: item.obj("watched_show")?.long("num", 0L)
                    ?: 0L
                val uid = item.str("uid").trim().takeIf { it.isNotEmpty() && it != "0" }
                if (uid != null) {
                    putBoundedCache(roomIdToUidCache, roomId, uid)
                }

                add(
                    LiveRoom(
                        platform = Platform.BILIBILI,
                        roomId = roomId,
                        realRoomId = roomId,
                        title = title,
                        coverUrl = coverUrl,
                        streamerName = uname,
                        streamerAvatar = avatarUrl,
                        areaName = areaName,
                        viewerCount = viewerCount,
                        status = LiveStatus.LIVE,
                        extraData = if (uid != null) mapOf("uid" to uid) else emptyMap()
                    )
                )
            }
        }
    }

    private suspend fun executeWbiGetJson(
        baseUrl: String,
        params: Map<String, String>,
        referer: String = DEFAULT_LIVE_REFERER,
        cookieOverride: String? = null
    ): JsonObject {
        val cookie = cookieOverride ?: getEffectiveCookieHeader()
        val firstUrl = signer.signUrl(
            baseUrl = baseUrl,
            params = params,
            cookieHeader = cookie,
            forceRefreshKeys = false
        )
        val firstObj = runCatchingSuspend {
            executeGetJson(url = firstUrl, cookieHeader = cookie, referer = referer)
        }.getOrNull()

        if (firstObj != null) {
            val code = firstObj.int("code", 0)
            if (code != -352 && code != -403) {
                return firstObj
            }
        }

        // Refresh WBI keys once on signature rejection or transient failure
        signer.invalidateWbiKeys()
        val retryUrl = signer.signUrl(
            baseUrl = baseUrl,
            params = params,
            cookieHeader = cookie,
            forceRefreshKeys = true
        )
        return executeGetJson(url = retryUrl, cookieHeader = cookie, referer = referer)
    }

    private suspend fun executeGetJson(
        url: String,
        cookieHeader: String,
        referer: String = DEFAULT_LIVE_REFERER,
        origin: String = DEFAULT_LIVE_ORIGIN
    ): JsonObject = withContext(Dispatchers.IO) {
        val outboundCookie = BilibiliCookieHelper.sanitizeOutboundCookieHeader(cookieHeader)
        var lastException: Exception? = null
        for (attempt in 0..1) {
            try {
                val reqBuilder = Request.Builder()
                    .url(url)
                    .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                    .header("Referer", referer)
                    .header("Origin", origin)
                if (outboundCookie.isNotBlank()) {
                    reqBuilder.header("Cookie", outboundCookie)
                }

                httpClient.newCall(reqBuilder.build()).useCancellable { resp ->
                    val body = resp.body.string()
                    if (!resp.isSuccessful) {
                        throw IOException("HTTP ${resp.code} from ${url.substringBefore('?')}")
                    }
                    return@withContext BilibiliJson.parseObject(body)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: IOException) {
                lastException = e
                if (attempt == 0) {
                    delay(150L)
                }
            } catch (e: Exception) {
                throw e
            }
        }
        throw (lastException ?: IOException("Bilibili 请求失败: ${url.substringBefore('?')}"))
    }

    private suspend fun executePostJson(
        url: String,
        jsonBody: String,
        cookieHeader: String,
        referer: String = DEFAULT_LIVE_REFERER,
        origin: String = DEFAULT_LIVE_ORIGIN
    ): JsonObject = withContext(Dispatchers.IO) {
        val outboundCookie = BilibiliCookieHelper.sanitizeOutboundCookieHeader(cookieHeader)
        var lastException: Exception? = null
        for (attempt in 0..1) {
            try {
                val reqBuilder = Request.Builder()
                    .url(url)
                    .post(jsonBody.toRequestBody(JSON_MEDIA_TYPE))
                    .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                    .header("Referer", referer)
                    .header("Origin", origin)
                if (outboundCookie.isNotBlank()) {
                    reqBuilder.header("Cookie", outboundCookie)
                }
                httpClient.newCall(reqBuilder.build()).useCancellable { resp ->
                    val body = resp.body.string()
                    if (!resp.isSuccessful) {
                        throw IOException("HTTP ${resp.code} from ${url.substringBefore('?')}")
                    }
                    return@withContext BilibiliJson.parseObject(body)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: IOException) {
                lastException = e
                if (attempt == 0) {
                    delay(150L)
                }
            } catch (e: Exception) {
                throw e
            }
        }
        throw (lastException ?: IOException("Bilibili POST 请求失败: ${url.substringBefore('?')}"))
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
        const val URL_FINGER_SPI = "https://api.bilibili.com/x/frontend/finger/spi"
        const val URL_AREA_GET_LIST = "https://api.live.bilibili.com/room/v1/Area/getList"
        const val URL_AREA_GET_ROOM_LIST = "https://api.live.bilibili.com/room/v3/area/getRoomList"
        const val URL_LIST_BY_AREA = "https://api.live.bilibili.com/xlive/web-interface/v1/second/getListByArea"
        const val URL_SECOND_GET_LIST = "https://api.live.bilibili.com/xlive/web-interface/v1/second/getList"
        const val URL_ROOM_GET_INFO = "https://api.live.bilibili.com/room/v1/Room/get_info"
        const val URL_STATUS_INFO_BY_UIDS = "https://api.live.bilibili.com/room/v1/Room/get_status_info_by_uids"
        const val URL_GET_INFO_BY_ROOM = "https://api.live.bilibili.com/xlive/web-room/v1/index/getInfoByRoom"
        const val URL_MASTER_INFO = "https://api.live.bilibili.com/live_user/v1/Master/info"
        const val URL_ROOM_PLAY_INFO = "https://api.live.bilibili.com/xlive/web-room/v2/index/getRoomPlayInfo"
        const val URL_GET_DANMU_INFO = "https://api.live.bilibili.com/xlive/web-room/v1/index/getDanmuInfo"
        const val URL_SEND_DANMAKU = "https://api.live.bilibili.com/msg/send"
        const val URL_SEARCH_TYPE = "https://api.bilibili.com/x/web-interface/search/type"
        const val URL_QR_GENERATE = "https://passport.bilibili.com/x/passport-login/web/qrcode/generate"
        const val URL_QR_POLL = "https://passport.bilibili.com/x/passport-login/web/qrcode/poll"
        const val URL_GEN_WEB_TICKET = "https://api.bilibili.com/bapis/bilibili.api.ticket.v1.Ticket/GenWebTicket"
        const val URL_COOKIE_INFO = "https://passport.bilibili.com/x/passport-login/web/cookie/info"
        const val URL_CORRESPOND_PREFIX = "https://www.bilibili.com/correspond/1/"
        const val URL_COOKIE_REFRESH = "https://passport.bilibili.com/x/passport-login/web/cookie/refresh"
        const val URL_CONFIRM_REFRESH = "https://passport.bilibili.com/x/passport-login/web/confirm/refresh"

        const val BILI_TICKET_DEFAULT_TTL_SEC = 259_200L
        const val BILI_TICKET_REFRESH_THRESHOLD_SEC = 43_200L
        const val SESSDATA_PROACTIVE_REFRESH_WINDOW_SEC = 15L * 86_400L
        const val SESSDATA_LOCAL_EXPIRY_GRACE_SEC = 60L
        const val AUTH_ANOMALY_REASON_MINUS_101 = "bili_api_-101"

        private val PROTECTED_PERSISTED_COOKIE_KEYS = setOf(
            "SESSDATA",
            "bili_jct",
            "DedeUserID",
            "DedeUserID__ckMd5",
            "sid",
            "buvid3",
            "buvid4",
            BilibiliCookieHelper.KEY_BILI_TICKET,
            BilibiliCookieHelper.KEY_BILI_TICKET_EXPIRES,
            BilibiliCookieHelper.KEY_AC_TIME_VALUE
        )

        private const val DEFAULT_LIVE_REFERER = "https://live.bilibili.com/"
        private const val DEFAULT_LIVE_ORIGIN = "https://live.bilibili.com"
        private const val WWW_BILIBILI_REFERER = "https://www.bilibili.com/"
        private const val WWW_BILIBILI_ORIGIN = "https://www.bilibili.com"
        private const val DEFAULT_DANMAKU_HOST = "broadcastlv.chat.bilibili.com"

        private const val BUVID_CACHE_TTL_MS = 30 * 60 * 1000L
        private const val CATEGORY_CACHE_TTL_MS = 30 * 60 * 1000L
        private const val STATUS_BATCH_CHUNK_SIZE = 50
        private const val MAX_ID_CACHE_ENTRIES = 256
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        const val QN_DOLBY = 30000
        const val QN_ORIGIN_PRO = 25000
        const val QN_4K = 20000
        const val QN_2K = 15000
        const val QN_ORIGIN = 10000
        const val QN_BLURAY = 400
        const val QN_ULTRA = 250
        const val QN_HIGH = 150
        const val QN_SMOOTH = 80

        private val backupGotchaMirrorRegex = Regex("""gotcha\d+[a-z]\.""", RegexOption.IGNORE_CASE)
        private val ipv4LiteralRegex = Regex("""^\d{1,3}(?:\.\d{1,3}){3}$""")
        private val xyP2pHostRegex = Regex("""^xy\d+x""", RegexOption.IGNORE_CASE)
        private val regionalBcdnHostRegex = Regex("""^(?:d\d--)?cn-[a-z]+-[a-z]+-""", RegexOption.IGNORE_CASE)
        private val transcodedFilenameRegex = Regex(
            """_(?:bluray|prohevc|hevc|4k|2500|1500|800)(?:/index)?\.(?:flv|m3u8)$""",
            RegexOption.IGNORE_CASE
        )

        fun mapLiveStatus(liveStatus: Int): LiveStatus = when (liveStatus) {
            1 -> LiveStatus.LIVE
            2 -> LiveStatus.REPLAY
            else -> LiveStatus.OFFLINE
        }

        internal fun parseStatusInfoByUidsResponse(
            roomsByUid: Map<String, List<LiveRoom>>,
            root: JsonObject
        ): Map<String, LiveRoom> {
            if (root.int("code", -1) != 0) return emptyMap()
            val dataObj = root.obj("data") ?: return emptyMap()
            val out = LinkedHashMap<String, LiveRoom>(roomsByUid.size)
            for ((uid, savedList) in roomsByUid) {
                val info = dataObj.obj(uid) ?: continue
                val liveStatusInt = info.int("live_status", -1)
                if (liveStatusInt !in 0..2) continue
                val realRoomId = info.str("room_id").trim()
                val shortId = info.str("short_id").trim()
                val title = BilibiliJson.cleanText(info.str("title"))
                val streamerName = BilibiliJson.cleanText(info.str("uname"))
                val streamerAvatar = NetworkClientFactory.normalizeImageUrl(info.str("face"), widthPx = 200)
                val coverUrl = NetworkClientFactory.normalizeImageUrl(
                    BilibiliJson.firstNonBlank(
                        info.str("cover_from_user"),
                        info.str("keyframe"),
                        info.str("cover")
                    )
                )
                val areaName = BilibiliJson.firstNonBlank(
                    info.str("area_v2_name"),
                    info.str("area_name"),
                    info.str("area_v2_parent_name")
                )
                val online = info.long("online", 0L).coerceAtLeast(0L)
                val extra = buildMap {
                    put("uid", uid)
                    if (shortId.isNotEmpty() && shortId != "0") put("short_id", shortId)
                }
                for (saved in savedList) {
                    val effectiveRealId = realRoomId.ifEmpty { saved.realRoomId.ifEmpty { saved.roomId } }
                    out[saved.roomId] = LiveRoom(
                        platform = Platform.BILIBILI,
                        roomId = saved.roomId,
                        realRoomId = effectiveRealId,
                        title = title.ifEmpty { saved.title },
                        coverUrl = coverUrl.ifEmpty { saved.coverUrl },
                        streamerName = streamerName.ifEmpty { saved.streamerName },
                        streamerAvatar = streamerAvatar.ifEmpty { saved.streamerAvatar },
                        areaName = areaName.ifEmpty { saved.areaName },
                        viewerCount = if (liveStatusInt == 1) online else 0L,
                        status = mapLiveStatus(liveStatusInt),
                        introduction = saved.introduction,
                        extraData = saved.extraData + extra
                    )
                }
            }
            return out
        }

        fun defaultQnName(qn: Int): String = when (qn) {
            QN_DOLBY -> "杜比"
            QN_ORIGIN_PRO -> "原画PRO"
            QN_4K -> "4K"
            QN_2K -> "2K"
            QN_ORIGIN -> "原画"
            QN_BLURAY -> "蓝光"
            QN_ULTRA -> "超清"
            QN_HIGH -> "高清"
            QN_SMOOTH -> "流畅"
            else -> "画质 $qn"
        }

        fun estimateBitrateKbps(qn: Int): Int = when (qn) {
            QN_DOLBY -> 30_000
            QN_ORIGIN_PRO -> 25_000
            QN_4K -> 20_000
            QN_2K -> 12_000
            QN_ORIGIN -> 8_000
            QN_BLURAY -> 4_000
            QN_ULTRA -> 2_500
            QN_HIGH -> 1_500
            QN_SMOOTH -> 800
            else -> qn * 10
        }

        fun parseRequestedQn(preferredQualityId: String?): Int? {
            val trimmed = preferredQualityId?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            trimmed.toIntOrNull()?.takeIf { it > 0 }?.let { return it }
            return when (trimmed.lowercase()) {
                "杜比", "dolby" -> QN_DOLBY
                "原画pro", "origin_pro", "originpro" -> QN_ORIGIN_PRO
                "4k" -> QN_4K
                "2k" -> QN_2K
                "原画", "蓝光原画", "source", "origin" -> QN_ORIGIN
                "蓝光", "bluray", "fhd", "1080p" -> QN_BLURAY
                "超清", "high", "hd", "720p" -> QN_ULTRA
                "高清", "standard", "sd", "480p" -> QN_HIGH
                "流畅", "标清", "low", "smooth", "360p" -> QN_SMOOTH
                else -> null
            }
        }

        internal fun parsePlayInfoJson(
            roomId: String,
            targetQn: Int,
            root: JsonObject,
            usedGuestFallback: Boolean = false
        ): ParsedPlayInfo {
            val data = root.obj("data") ?: throw IllegalStateException("getRoomPlayInfo data 为空")
            val realRoomId = data.str("room_id").trim().ifEmpty { roomId }
            val liveStatus = data.int("live_status", -1)
            val playurl = data.obj("playurl_info")?.obj("playurl")
                ?: return ParsedPlayInfo(
                    realRoomId = realRoomId,
                    liveStatus = liveStatus,
                    currentQn = 0,
                    qnDescriptions = emptyMap(),
                    acceptQns = emptyList(),
                    entries = emptyList(),
                    usedGuestFallback = usedGuestFallback
                )

            val qnDescMap = LinkedHashMap<Int, String>()
            playurl.arr("g_qn_desc")?.forEach { el ->
                val obj = el as? JsonObject ?: return@forEach
                val q = obj.int("qn", 0)
                val desc = obj.str("desc").trim()
                if (q > 0 && desc.isNotEmpty()) {
                    qnDescMap[q] = desc
                }
            }

            val acceptQnSet = LinkedHashSet<Int>()
            val entries = ArrayList<RawPlayUrlEntry>()
            var detectedCurrentQn = playurl.int("current_qn", 0)

            playurl.arr("stream")?.forEach { streamEl ->
                val streamObj = streamEl as? JsonObject ?: return@forEach
                val protocolName = streamObj.str("protocol_name").trim()
                streamObj.arr("format")?.forEach { formatEl ->
                    val formatObj = formatEl as? JsonObject ?: return@forEach
                    val formatName = formatObj.str("format_name").trim()
                    formatObj.arr("codec")?.forEach { codecEl ->
                        val codecObj = codecEl as? JsonObject ?: return@forEach
                        if (codecObj.bool("drm")) return@forEach
                        val codecName = codecObj.str("codec_name").trim()
                        val codecCurrentQn = codecObj.int("current_qn", 0)
                        if (detectedCurrentQn <= 0 && codecCurrentQn > 0) {
                            detectedCurrentQn = codecCurrentQn
                        }
                        codecObj.arr("accept_qn")?.forEach { qEl ->
                            val qVal = qEl.asInt(0)
                            if (qVal > 0) acceptQnSet.add(qVal)
                        }
                        val baseUrl = codecObj.str("base_url").trim()
                        if (baseUrl.isNotEmpty()) {
                            codecObj.arr("url_info")?.forEach { urlEl ->
                                val urlObj = urlEl as? JsonObject ?: return@forEach
                                val host = urlObj.str("host").trim()
                                val extra = urlObj.str("extra").trim()
                                val fullUrl = joinStreamUrl(host = host, baseUrl = baseUrl, extra = extra)
                                if (fullUrl.isNotEmpty()) {
                                    entries.add(
                                        RawPlayUrlEntry(
                                            url = fullUrl,
                                            host = host,
                                            protocolName = protocolName,
                                            formatName = formatName,
                                            codecName = codecName,
                                            currentQn = codecCurrentQn
                                        )
                                    )
                                }
                            }
                        }
                    }
                }
            }

            val positiveEntryQns = entries
                .asSequence()
                .filter { it.url.isNotBlank() && it.currentQn > 0 }
                .map { it.currentQn }
                .distinct()
                .toList()

            val deliveredQn = when {
                positiveEntryQns.isNotEmpty() -> when {
                    positiveEntryQns.any { it == targetQn } -> targetQn
                    positiveEntryQns.any { it < targetQn } -> positiveEntryQns.filter { it < targetQn }.max()
                    else -> positiveEntryQns.min()
                }
                detectedCurrentQn > 0 -> detectedCurrentQn
                entries.isNotEmpty() -> targetQn
                else -> 0
            }

            return ParsedPlayInfo(
                realRoomId = realRoomId,
                liveStatus = liveStatus,
                currentQn = deliveredQn,
                qnDescriptions = qnDescMap,
                acceptQns = acceptQnSet.sortedDescending(),
                entries = entries,
                usedGuestFallback = usedGuestFallback
            )
        }

        internal fun buildQualities(
            qnDescriptions: Map<Int, String>,
            acceptQns: List<Int>
        ): List<StreamQuality> {
            val qns = if (acceptQns.isNotEmpty()) {
                acceptQns.distinct().sortedDescending()
            } else {
                qnDescriptions.keys.sortedDescending()
            }
            return qns.map { qn ->
                StreamQuality(
                    id = qn.toString(),
                    name = qnDescriptions[qn]?.ifBlank { null } ?: defaultQnName(qn),
                    bitrate = estimateBitrateKbps(qn),
                    sortOrder = qn
                )
            }
        }

        internal fun matchAvailableQn(
            preferredQualityId: String,
            qualities: List<StreamQuality>,
            availableQns: List<Int>
        ): Int? {
            if (availableQns.isEmpty()) return parseRequestedQn(preferredQualityId)
            val exactByName = qualities.firstOrNull {
                it.id.equals(preferredQualityId.trim(), ignoreCase = true) ||
                    it.name.equals(preferredQualityId.trim(), ignoreCase = true)
            }?.id?.toIntOrNull()
            if (exactByName != null) return exactByName

            val target = parseRequestedQn(preferredQualityId) ?: return availableQns.first()
            return availableQns.firstOrNull { it <= target } ?: availableQns.last()
        }

        internal fun joinStreamUrl(host: String, baseUrl: String, extra: String): String {
            if (host.isBlank() || baseUrl.isBlank()) return ""
            val cleanHost = BilibiliJson.enforceHttps(host.trim().trimEnd('/'))
            val cleanBase = if (baseUrl.startsWith('/')) baseUrl else "/$baseUrl"
            val sb = StringBuilder(cleanHost.length + cleanBase.length + extra.length + 2)
            sb.append(cleanHost).append(cleanBase)
            if (extra.isNotBlank()) {
                val baseHasQuery = cleanBase.contains('?')
                val extraStartsWithQ = extra.startsWith('?')
                when {
                    !baseHasQuery && !extraStartsWithQ -> sb.append('?').append(extra)
                    baseHasQuery && extraStartsWithQ -> sb.append('&').append(extra.substring(1))
                    else -> sb.append(extra)
                }
            }
            return sb.toString()
        }

        /**
         * Scores a single CDN stream URL candidate:
         * - Ranks Tier-1 backbone `d1--cn-gotcha*` / `cn-gotcha*` highest
         * - Ranks `upos-*` / `c1--*` (`+650`) > generic `bilivideo.com` (`+600`) > regional `cn-[a-z]+-[a-z]+-*` BCDN (`+450`)
         * - Demotes P2P / MCDN / `.szbdyd.com` / `pcdn` / `^xy\d+x` / raw IP literal nodes dead last (`-1000`)
         * - Adds `+25` tie-breaker bonus for untampered raw push filenames
         */
        fun scoreCandidate(
            url: String,
            host: String,
            protocolName: String,
            formatName: String,
            codecName: String
        ): ScoredStreamCandidate {
            val hostDomain = host.trim()
                .removePrefix("https://")
                .removePrefix("http://")
                .substringBefore('/')
                .lowercase()
                .ifEmpty {
                    val parsed = url.toHttpUrlOrNull()
                    if (parsed != null) {
                        val h = parsed.host.lowercase()
                        if (':' in h) "[$h]" else h
                    } else {
                        ""
                    }
                }

            val hostOnly = when {
                hostDomain.startsWith("[") -> hostDomain.substringAfter('[').substringBefore(']')
                hostDomain.count { it == ':' } > 1 -> hostDomain
                else -> hostDomain.substringBefore(':')
            }

            val urlBeforeQuery = url.substringBefore('?')
            val isIpv4Literal = ipv4LiteralRegex.matches(hostOnly)
            val isIpv6Literal = hostDomain.startsWith("[") || hostOnly.contains(':')
            // Never inspect query parameters (e.g. `p2p_type`) for P2P demotion!
            val isP2pOrMcdn = isIpv4Literal ||
                isIpv6Literal ||
                hostOnly == "szbdyd.com" ||
                hostOnly.endsWith(".szbdyd.com") ||
                hostOnly.contains("mcdn") ||
                hostOnly.contains("pcdn") ||
                hostOnly.contains("p2p") ||
                xyP2pHostRegex.containsMatchIn(hostOnly) ||
                urlBeforeQuery.contains("mcdn", ignoreCase = true)

            val (tierScore, tierLabel) = when {
                isP2pOrMcdn -> -1000 to "P2P"
                hostOnly.contains("d1--cn-gotcha") -> {
                    if (backupGotchaMirrorRegex.containsMatchIn(hostOnly)) {
                        1025 to "主干备用"
                    } else {
                        1050 to "主干"
                    }
                }
                hostOnly.contains("cn-gotcha") -> {
                    if (backupGotchaMirrorRegex.containsMatchIn(hostOnly)) {
                        935 to "主干备用"
                    } else {
                        960 to "主干"
                    }
                }
                hostOnly.contains("ov-gotcha") -> 860 to "海外主干"
                hostOnly.startsWith("upos-") || hostOnly.startsWith("c1--") -> 650 to "云端"
                regionalBcdnHostRegex.containsMatchIn(hostOnly) -> 450 to "区域"
                hostOnly.contains("bilivideo.com") -> 600 to "云端"
                else -> 300 to "备用"
            }

            val normFormat = formatName.trim().lowercase()
            val normProto = protocolName.trim().lowercase()
            val (streamFormat, formatScore, formatLabel, formatKey) = when {
                normFormat == "flv" || (!urlBeforeQuery.contains(".m3u8", ignoreCase = true) && normFormat.isEmpty() && !normProto.contains("hls")) -> {
                    Quad(StreamFormat.FLV, 80, "FLV", "flv")
                }
                normFormat == "fmp4" -> {
                    Quad(StreamFormat.HLS, 65, "HLS fMP4", "fmp4")
                }
                normFormat == "ts" || normProto.contains("hls") || urlBeforeQuery.contains(".m3u8", ignoreCase = true) -> {
                    Quad(StreamFormat.HLS, 50, "HLS TS", "ts")
                }
                else -> {
                    val fmt = if (urlBeforeQuery.contains(".m3u8", ignoreCase = true)) StreamFormat.HLS else StreamFormat.FLV
                    val lbl = if (fmt == StreamFormat.HLS) "HLS" else "FLV"
                    Quad(fmt, 40, lbl, lbl.lowercase())
                }
            }

            val normCodec = codecName.trim().lowercase()
            val (codecScore, codecLabel, codecKey) = when (normCodec) {
                "avc", "" -> Triple(30, "", "avc")
                // Keep a raw-push bonus from outranking native AVC FLV on the same CDN
                // and delivered quality. HEVC-only 4K/PRO tiers stay selectable.
                "hevc" -> Triple(if (streamFormat == StreamFormat.FLV) 0 else 10, " HEVC", "hevc")
                else -> Triple(0, " ${normCodec.uppercase()}", normCodec)
            }

            val hasMediaExt = urlBeforeQuery.endsWith(".flv", ignoreCase = true) ||
                urlBeforeQuery.endsWith(".m3u8", ignoreCase = true)
            val rawPushBonus = if (hasMediaExt && !transcodedFilenameRegex.containsMatchIn(urlBeforeQuery)) {
                25
            } else {
                0
            }

            return ScoredStreamCandidate(
                url = url,
                hostDomain = hostDomain,
                tierLabel = tierLabel,
                format = streamFormat,
                formatLabel = formatLabel,
                formatKey = formatKey,
                codecKey = codecKey,
                codecLabel = codecLabel,
                score = tierScore + formatScore + codecScore + rawPushBonus
            )
        }

        internal fun buildRankedCandidates(
            entries: List<RawPlayUrlEntry>,
            headers: Map<String, String>,
            targetQn: Int = 0
        ): List<StreamCandidateUrl> {
            if (entries.isEmpty()) return emptyList()

            val effectiveEntries = if (targetQn > 0) {
                entries.filter { it.currentQn == targetQn || it.currentQn <= 0 }
                    .ifEmpty { entries }
            } else {
                entries
            }

            val uniqueByUrl = ArrayList<ScoredStreamCandidate>(effectiveEntries.size)
            val seenUrls = HashSet<String>(effectiveEntries.size)
            for (entry in effectiveEntries) {
                if (seenUrls.add(entry.url)) {
                    uniqueByUrl.add(
                        scoreCandidate(
                            url = entry.url,
                            host = entry.host,
                            protocolName = entry.protocolName,
                            formatName = entry.formatName,
                            codecName = entry.codecName
                        )
                    )
                }
            }

            val sorted = uniqueByUrl.sortedByDescending { it.score }
            val usedLineIds = HashSet<String>(sorted.size)

            return sorted.mapIndexed { index, scored ->
                val lineNumber = index + 1
                var lineId = "${scored.hostDomain}_${scored.formatKey}_${scored.codecKey}"
                if (!usedLineIds.add(lineId)) {
                    lineId = "${lineId}_$lineNumber"
                    usedLineIds.add(lineId)
                }
                val lineName = "线路 $lineNumber · ${scored.tierLabel} ${scored.formatLabel}${scored.codecLabel}"
                val line = StreamLine(
                    id = lineId,
                    name = lineName,
                    cdnTag = scored.hostDomain,
                    videoCodec = scored.codecKey
                )
                StreamCandidateUrl(
                    line = line,
                    url = scored.url,
                    format = scored.format,
                    headers = headers
                )
            }
        }

        private data class Quad<A, B, C, D>(
            val first: A,
            val second: B,
            val third: C,
            val fourth: D
        )
    }
}
