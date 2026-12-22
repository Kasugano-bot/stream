package io.github.kasuganobot.stream.platform.kick

import io.github.kasuganobot.stream.core.log.LogSanitizer
import io.github.kasuganobot.stream.core.media.HlsPlaylistParser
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
import io.github.kasuganobot.stream.core.network.readUtf8Limited
import io.github.kasuganobot.stream.core.network.runCatchingCancellable
import io.github.kasuganobot.stream.core.network.useCancellable
import io.github.kasuganobot.stream.core.platform.DanmakuClient
import io.github.kasuganobot.stream.core.platform.LivePlatformExtractor
import io.github.kasuganobot.stream.core.platform.RoomUnavailableException
import io.github.kasuganobot.stream.core.platform.remainingOptionalFallbackBudgetMs
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

data class KickPusherCredentials(
    val appKey: String,
    val cluster: String
)

/**
 * 100% login-free Kick (`kick.com`) live platform extractor supporting:
 * - Dual-channel popular rooms (`web.kick.com/api/v1/livestreams` with Base64Url cursor + `/stream/livestreams/all` fallback)
 * - Two-level category groups (6 parent categories + Top 64 popular subcategories with 10-minute memory cache)
 * - Enriched search (`search.kick.com/api/v1/search/enriched`) with slug deduplication, 4 avatar field variants, and `/api/search` fallback
 * - Channel detail (`/api/v2/channels/{slug}`) with `_ -> -` HTTP 404 retry, `chatroom.id != channel.id` extraction, and live thumbnail fallback
 * - Uncapped AWS IVS Master `.m3u8` Source resolution (supports 1080p60 High@L5.1 9+ Mbps, 900p60, 1440p60 2K, 2160p60 4K without 1080p cap)
 */
class KickExtractor(
    internal val httpClient: OkHttpClient = NetworkClientFactory.apiClient,
    internal val webBaseUrl: String = KickJson.DEFAULT_WEB_BASE_URL,
    internal val mainBaseUrl: String = KickJson.DEFAULT_MAIN_BASE_URL,
    internal val searchBaseUrl: String = KickJson.DEFAULT_SEARCH_BASE_URL,
    private val pusherWsUrlBuilder: ((KickPusherCredentials) -> String)? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) : LivePlatformExtractor {

    constructor(
        httpClient: OkHttpClient,
        baseUrl: String,
        clockMs: () -> Long = { System.currentTimeMillis() }
    ) : this(
        httpClient = httpClient,
        webBaseUrl = baseUrl,
        mainBaseUrl = baseUrl,
        searchBaseUrl = baseUrl,
        pusherWsUrlBuilder = null,
        clockMs = clockMs
    )

    override val platform: Platform = Platform.KICK

    internal var optionalFallbackTimeoutMs: Long = OPTIONAL_FALLBACK_TIMEOUT_MS

    internal val fastHttpClient: Call.Factory = if (httpClient.javaClass === OkHttpClient::class.java) {
        httpClient.newBuilder()
            .connectTimeout(FAST_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(FAST_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(FAST_WRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
    } else {
        httpClient
    }

    private data class CachedCategories(
        val groups: List<LiveCategoryGroup>,
        val fetchedAtMs: Long
    )

    private data class CachedChannelJson(
        val effectiveSlug: String,
        val json: JsonObject,
        val fetchedAtMs: Long
    )

    private data class ParentCategoryMeta(
        val idStr: String,
        val slug: String,
        val name: String
    )

    private data class HttpResponsePayload(
        val code: Int,
        val body: String
    )

    private val categoryMutex = Mutex()

    @Volatile
    private var cachedCategories: CachedCategories? = null

    private val channelJsonCache = ConcurrentHashMap<String, CachedChannelJson>()

    private fun getFreshCachedChannelJson(slug: String): Pair<String, JsonObject>? {
        if (slug.isEmpty()) return null
        val cached = channelJsonCache[slug] ?: return null
        val ageMs = clockMs() - cached.fetchedAtMs
        return if (ageMs in 0L until CHANNEL_JSON_CACHE_TTL_MS) {
            cached.effectiveSlug to cached.json
        } else {
            channelJsonCache.remove(slug, cached)
            null
        }
    }

    private fun putBoundedChannelJson(key: String, entry: CachedChannelJson) {
        if (key.isEmpty()) return
        if (channelJsonCache.size >= MAX_CHANNEL_JSON_CACHE_ENTRIES && !channelJsonCache.containsKey(key)) {
            val now = entry.fetchedAtMs
            val iterator = channelJsonCache.entries.iterator()
            var removed = 0
            while (iterator.hasNext()) {
                val item = iterator.next()
                if (now - item.value.fetchedAtMs !in 0L until CHANNEL_JSON_CACHE_TTL_MS) {
                    iterator.remove()
                    removed++
                }
            }
            if (removed == 0) {
                val fallbackIter = channelJsonCache.keys.iterator()
                while (fallbackIter.hasNext() && removed < MAX_CHANNEL_JSON_CACHE_ENTRIES / 4) {
                    fallbackIter.next()
                    fallbackIter.remove()
                    removed++
                }
            }
        }
        channelJsonCache[key] = entry
    }

    override fun clearMemoryCaches() {
        cachedCategories = null
        channelJsonCache.clear()
        invalidateCachedPusherCredentials()
    }

    // =========================================================================
    // 1. Popular Rooms (Dual-channel with unpadded Base64Url cursor)
    // =========================================================================

    override suspend fun getPopularRooms(page: Int): Result<List<LiveRoom>> = runCatchingCancellable {
        withContext(Dispatchers.IO) {
            val safePage = page.coerceAtLeast(1)
            var primaryValidEmpty = false
            val primaryResult = runCatchingCancellable {
                val urlBuilder = "${webBaseUrl.trimEnd('/')}/api/v1/livestreams"
                    .toHttpUrl()
                    .newBuilder()
                    .addQueryParameter("limit", POPULAR_PAGE_LIMIT.toString())
                    .addQueryParameter("sort", "viewer_count_desc")
                if (safePage > 1) {
                    urlBuilder.addQueryParameter("after", KickJson.encodePopularCursor(safePage, POPULAR_PAGE_LIMIT))
                }
                val raw = executeGetString(urlBuilder.build().toString())
                val arr = extractValidatedLivestreamsArray(KickJson.parseElement(raw))
                val rooms = parseLivestreamArray(arr)
                if (rooms.isNotEmpty()) {
                    return@runCatchingCancellable rooms
                }
                if (arr.isEmpty()) {
                    primaryValidEmpty = true
                    if (safePage > 1) {
                        return@runCatchingCancellable emptyList()
                    }
                }
                throw IOException("Kick primary popular channel returned empty list on page $safePage")
            }

            primaryResult.getOrElse {
                val fetchFallback: suspend () -> List<LiveRoom> = {
                    val fallbackUrl = "${mainBaseUrl.trimEnd('/')}/stream/livestreams/all"
                        .toHttpUrl()
                        .newBuilder()
                        .addQueryParameter("page", safePage.toString())
                        .addQueryParameter("limit", POPULAR_PAGE_LIMIT.toString())
                        .addQueryParameter("sort", "desc")
                        .build()
                        .toString()
                    val rawFallback = executeGetString(fallbackUrl)
                    parseLivestreamRoomsFromElement(KickJson.parseElement(rawFallback))
                }
                if (primaryValidEmpty) {
                    val budgetMs = remainingOptionalFallbackBudgetMs(optionalFallbackTimeoutMs)
                    if (budgetMs <= 0L) {
                        emptyList()
                    } else {
                        withTimeoutOrNull(budgetMs) {
                            try {
                                fetchFallback()
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Throwable) {
                                currentCoroutineContext().ensureActive()
                                emptyList()
                            }
                        } ?: emptyList()
                    }
                } else {
                    fetchFallback()
                }
            }
        }
    }

    // =========================================================================
    // 2. Categories (6 parent categories + Top 64 subcategories, 10-min cache)
    // =========================================================================

    override suspend fun getCategories(): Result<List<LiveCategoryGroup>> = runCatchingCancellable {
        withContext(Dispatchers.IO) {
            val now = clockMs()
            cachedCategories?.takeIf { now - it.fetchedAtMs < CATEGORY_CACHE_TTL_MS }?.let {
                return@withContext it.groups
            }

            categoryMutex.withLock {
                val recheckNow = clockMs()
                cachedCategories?.takeIf { recheckNow - it.fetchedAtMs < CATEGORY_CACHE_TTL_MS }?.let {
                    return@withLock it.groups
                }

                val (parentsRaw, subPage1Raw, subPage2Raw) = coroutineScope {
                    val parentsDef = async {
                        executeGetString("${mainBaseUrl.trimEnd('/')}/api/v1/categories")
                    }
                    val sub1Def = async {
                        executeGetString("${mainBaseUrl.trimEnd('/')}/api/v1/subcategories?limit=100&page=1")
                    }
                    val sub2Def = async {
                        runCatchingCancellable {
                            executeGetString("${mainBaseUrl.trimEnd('/')}/api/v1/subcategories?limit=100&page=2")
                        }.getOrNull()
                    }
                    Triple(parentsDef.await(), sub1Def.await(), sub2Def.await())
                }

                val groups = assembleCategoryGroups(parentsRaw, subPage1Raw, subPage2Raw)
                if (groups.isEmpty()) {
                    throw IOException("Kick categories response contained no valid parent categories")
                }
                cachedCategories = CachedCategories(groups = groups, fetchedAtMs = clockMs())
                groups
            }
        }
    }

    internal fun assembleCategoryGroups(
        parentsRaw: String,
        subPage1Raw: String,
        subPage2Raw: String?
    ): List<LiveCategoryGroup> {
        val parentsElem = KickJson.parseElement(parentsRaw)
        validateKickEnvelope(parentsElem, "Kick 分类")
        parentsElem.asObj()?.let { rootObj ->
            rootObj.obj("data")?.let { dataObj ->
                validateKickEnvelope(dataObj, "Kick 分类")
                dataObj.obj("categories")?.let { validateKickEnvelope(it, "Kick 分类") }
            }
            rootObj.obj("categories")?.let { validateKickEnvelope(it, "Kick 分类") }
        }
        val parentsArr = parentsElem.asArr()
            ?: parentsElem.asObj()?.arr("data")
            ?: parentsElem.asObj()?.arr("categories")
            ?: parentsElem.asObj()?.obj("data")?.arr("categories")
            ?: JsonArray(emptyList())

        val parents = ArrayList<ParentCategoryMeta>(parentsArr.size)
        for (item in parentsArr) {
            val obj = item.asObj() ?: continue
            val slug = obj.str("slug").trim().lowercase(Locale.ROOT)
            val name = KickJson.cleanText(obj.str("name"))
            val idStr = obj.str("id").trim()
            if (slug.isEmpty() || name.isEmpty()) continue
            parents.add(ParentCategoryMeta(idStr = idStr, slug = slug, name = name))
        }
        if (parents.isEmpty()) return emptyList()

        val parentById = parents.filter { it.idStr.isNotEmpty() }.associateBy { it.idStr }
        val parentBySlug = parents.associateBy { it.slug }

        val rawSubItems = ArrayList<JsonObject>(64)
        collectSubcategoryObjects(subPage1Raw, rawSubItems, validateEnvelope = true)
        if (!subPage2Raw.isNullOrBlank()) {
            try {
                collectSubcategoryObjects(subPage2Raw, rawSubItems, validateEnvelope = true)
            } catch (_: Exception) {
                // Optional page 2 failure does not discard valid page 1 subcategories
            }
        }

        val seenSubSlugs = HashSet<String>()
        val childrenByParentSlug = LinkedHashMap<String, MutableList<LiveCategory>>()
        for (parent in parents) {
            val list = ArrayList<LiveCategory>()
            list.add(
                LiveCategory(
                    platform = Platform.KICK,
                    id = "parent:${parent.slug}",
                    parentId = parent.slug,
                    name = "全部 ${parent.name}",
                    parentName = parent.name
                )
            )
            childrenByParentSlug[parent.slug] = list
        }

        var acceptedSubCount = 0
        for (subObj in rawSubItems) {
            if (acceptedSubCount >= MAX_TOP_SUBCATEGORIES) break
            val subSlug = subObj.str("slug").trim().lowercase(Locale.ROOT)
            val subName = KickJson.cleanText(subObj.str("name"))
            if (subSlug.isEmpty() || subName.isEmpty()) continue
            if (!seenSubSlugs.add(subSlug)) continue

            val categoryIdStr = subObj.str("category_id").trim()
                .ifEmpty { subObj.obj("category")?.str("id").orEmpty().trim() }
            val nestedParentSlug = subObj.obj("category")?.str("slug").orEmpty().trim().lowercase(Locale.ROOT)

            val matchedParent = (if (categoryIdStr.isNotEmpty()) parentById[categoryIdStr] else null)
                ?: (if (nestedParentSlug.isNotEmpty()) parentBySlug[nestedParentSlug] else null)
                ?: continue

            val iconUrl = KickJson.extractImageFromElement(subObj["banner"])
                .ifEmpty { KickJson.extractImageFromElement(subObj["icon"]) }

            childrenByParentSlug[matchedParent.slug]?.add(
                LiveCategory(
                    platform = Platform.KICK,
                    id = subSlug,
                    parentId = matchedParent.slug,
                    name = subName,
                    parentName = matchedParent.name,
                    iconUrl = iconUrl
                )
            )
            acceptedSubCount++
        }

        return parents.map { parent ->
            LiveCategoryGroup(
                platform = Platform.KICK,
                id = parent.slug,
                name = parent.name,
                children = childrenByParentSlug[parent.slug].orEmpty()
            )
        }
    }

    private fun collectSubcategoryObjects(
        rawJson: String,
        target: MutableList<JsonObject>,
        validateEnvelope: Boolean = false
    ) {
        val elem = runCatching { KickJson.parseElement(rawJson) }.getOrNull() ?: return
        if (validateEnvelope) {
            validateKickEnvelope(elem, "Kick 子分类")
            elem.asObj()?.let { rootObj ->
                rootObj.obj("data")?.let { dataObj ->
                    validateKickEnvelope(dataObj, "Kick 子分类")
                    dataObj.obj("subcategories")?.let { validateKickEnvelope(it, "Kick 子分类") }
                }
                rootObj.obj("subcategories")?.let { validateKickEnvelope(it, "Kick 子分类") }
            }
        }
        val arr = elem.asArr()
            ?: elem.asObj()?.arr("data")
            ?: elem.asObj()?.obj("data")?.arr("subcategories")
            ?: elem.asObj()?.arr("subcategories")
            ?: return
        for (entry in arr) {
            entry.asObj()?.let { target.add(it) }
        }
    }

    override suspend fun getCategoryRooms(category: LiveCategory, page: Int): Result<List<LiveRoom>> = runCatchingCancellable {
        withContext(Dispatchers.IO) {
            val safePage = page.coerceAtLeast(1)
            val rawId = category.id.trim()
            val urlBuilder = "${mainBaseUrl.trimEnd('/')}/stream/livestreams/all"
                .toHttpUrl()
                .newBuilder()
                .addQueryParameter("page", safePage.toString())
                .addQueryParameter("limit", POPULAR_PAGE_LIMIT.toString())

            if (rawId.startsWith("parent:", ignoreCase = true)) {
                val parentSlug = rawId.substringAfter(':').trim()
                    .ifEmpty { category.parentId.trim() }
                    .lowercase(Locale.ROOT)
                urlBuilder.addQueryParameter("category", parentSlug)
            } else {
                urlBuilder.addQueryParameter("subcategory", rawId.lowercase(Locale.ROOT))
            }
            urlBuilder.addQueryParameter("sort", "desc")

            val raw = executeGetString(urlBuilder.build().toString())
            parseLivestreamRoomsFromElement(KickJson.parseElement(raw))
        }
    }

    // =========================================================================
    // 3. Search Rooms (search/enriched + /api/search fallback, page > 1 -> empty)
    // =========================================================================

    override fun supportsSearchPage(page: Int): Boolean = page <= 1

    override suspend fun searchRooms(keyword: String, page: Int): Result<List<LiveRoom>> {
        if (page > 1) return Result.success(emptyList())
        val trimmed = keyword.trim()
        if (trimmed.isEmpty()) return Result.success(emptyList())

        return runCatchingCancellable {
            withContext(Dispatchers.IO) {
                val primaryResult = runCatchingCancellable {
                    val enrichedUrl = "${searchBaseUrl.trimEnd('/')}/api/v1/search/enriched"
                        .toHttpUrl()
                        .newBuilder()
                        .addQueryParameter("query", trimmed)
                        .build()
                        .toString()
                    val raw = executeGetString(
                        url = enrichedUrl,
                        extraHeaders = mapOf("x-app-platform" to "web")
                    )
                    parseSearchPayload(KickJson.parseElement(raw))
                }

                primaryResult.getOrElse {
                    val fallbackUrl = "${mainBaseUrl.trimEnd('/')}/api/search"
                        .toHttpUrl()
                        .newBuilder()
                        .addQueryParameter("searched_word", trimmed)
                        .build()
                        .toString()
                    val rawFallback = executeGetString(fallbackUrl)
                    parseSearchPayload(KickJson.parseElement(rawFallback))
                }
            }
        }
    }

    internal fun parseSearchPayload(element: JsonElement): List<LiveRoom> {
        if (element is JsonArray) {
            return parseChannelsSearchArray(element, existingBySlug = LinkedHashMap())
        }
        val obj = element.asObj() ?: throw IOException("Kick 搜索响应格式无效")
        validateKickEnvelope(obj, "Kick 搜索")
        val dataObj = obj.obj("data")
        if (dataObj != null) {
            validateKickEnvelope(dataObj, "Kick 搜索")
        }
        val container = dataObj ?: obj
        container.obj("livestreams")?.let { validateKickEnvelope(it, "Kick 搜索") }
        container.obj("channels")?.let { validateKickEnvelope(it, "Kick 搜索") }

        val livestreamsArr = container.arr("livestreams")
        val channelsArr = container.arr("channels")
        if (livestreamsArr == null && channelsArr == null) {
            throw IOException("Kick 搜索响应缺少 channels/livestreams 字段")
        }

        val roomsBySlug = LinkedHashMap<String, LiveRoom>()

        // 1. Parse live broadcasts in `livestreams[]` first (richest title, viewer count, category, thumbnail)
        if (livestreamsArr != null) {
            for (entry in livestreamsArr) {
                val room = entry.asObj()?.let { parseLivestreamItem(it) } ?: continue
                if (!roomsBySlug.containsKey(room.roomId)) {
                    roomsBySlug[room.roomId] = room
                }
            }
        }

        // 2. Deduplicate and merge `channels[]` by lowercase slug
        if (channelsArr != null) {
            parseChannelsSearchArray(channelsArr, roomsBySlug)
        }

        // Keep LIVE rooms ahead of OFFLINE rooms while preserving relative relevance order
        val liveRooms = ArrayList<LiveRoom>()
        val offlineRooms = ArrayList<LiveRoom>()
        for (room in roomsBySlug.values) {
            if (room.status == LiveStatus.LIVE) {
                liveRooms.add(room)
            } else {
                offlineRooms.add(room)
            }
        }
        return buildList(roomsBySlug.size) {
            addAll(liveRooms)
            addAll(offlineRooms)
        }
    }

    private fun parseChannelsSearchArray(
        channelsArr: JsonArray,
        existingBySlug: LinkedHashMap<String, LiveRoom>
    ): List<LiveRoom> {
        for (entry in channelsArr) {
            val ch = entry.asObj() ?: continue
            val slug = ch.str("slug").trim().lowercase(Locale.ROOT)
            if (slug.isEmpty()) continue

            val avatar = KickJson.extractAvatarUrl(ch, ch.obj("user"))
            val existing = existingBySlug[slug]
            if (existing != null) {
                if (existing.streamerAvatar.isEmpty() && avatar.isNotEmpty()) {
                    existingBySlug[slug] = existing.copy(streamerAvatar = avatar)
                }
                continue
            }

            val channelId = ch.str("id").trim().takeIf { it.isNotEmpty() && it != "0" }.orEmpty()
            val nestedLivestream = ch.obj("livestream")
            val isLive = ch.bool("is_live", ch.bool("isLive", nestedLivestream != null))
            val streamerName = KickJson.cleanText(
                KickJson.firstNonBlank(
                    ch.str("username"),
                    ch.obj("user")?.str("username"),
                    slug
                )
            )
            val title = KickJson.cleanText(
                KickJson.firstNonBlank(
                    nestedLivestream?.str("session_title"),
                    nestedLivestream?.str("title"),
                    ch.str("session_title"),
                    ch.str("title"),
                    streamerName
                )
            )
            val areaName = KickJson.cleanText(
                KickJson.firstNonBlank(
                    nestedLivestream?.arr("categories")?.firstOrNull()?.asObj()?.str("name"),
                    nestedLivestream?.obj("category")?.str("name"),
                    ch.obj("category")?.str("name"),
                    ch.arr("recent_categories")?.firstOrNull()?.asObj()?.str("name"),
                    ch.arr("recentCategories")?.firstOrNull()?.asObj()?.str("name")
                )
            )
            val viewerCount = if (isLive) {
                (nestedLivestream?.long("viewer_count", nestedLivestream.long("viewers", -1L))?.takeIf { it >= 0L }
                    ?: ch.long("viewer_count", ch.long("viewers", 0L))).coerceAtLeast(0L)
            } else {
                0L
            }

            val coverUrl = if (isLive) {
                KickJson.extractThumbnailUrl(
                    element = nestedLivestream?.get("thumbnail") ?: ch["thumbnail"],
                    channelId = channelId,
                    isLive = true,
                    webBaseUrl = webBaseUrl
                )
            } else {
                KickJson.extractImageFromElement(ch["banner_image"])
                    .ifEmpty { KickJson.extractImageFromElement(ch["offline_banner_image"]) }
            }

            val extra = LinkedHashMap<String, String>(2)
            if (channelId.isNotEmpty()) extra["channelId"] = channelId
            ch.obj("chatroom")?.str("id")?.trim()?.takeIf { it.isNotEmpty() && it != "0" }?.let {
                extra["chatroomId"] = it
            }

            existingBySlug[slug] = LiveRoom(
                platform = Platform.KICK,
                roomId = slug,
                realRoomId = channelId.ifBlank { slug },
                title = title,
                coverUrl = coverUrl,
                streamerName = streamerName,
                streamerAvatar = avatar,
                areaName = areaName,
                viewerCount = viewerCount,
                status = if (isLive) LiveStatus.LIVE else LiveStatus.OFFLINE,
                extraData = extra
            )
        }
        return existingBySlug.values.toList()
    }

    // =========================================================================
    // 4. Room Detail (/api/v2/channels/{slug} with _ -> - 404 retry & chatroomId)
    // =========================================================================

    override suspend fun getRoomDetail(roomId: String): Result<LiveRoom> = runCatchingCancellable {
        withContext(Dispatchers.IO) {
            val normalizedSlug = KickJson.normalizeSlug(roomId)
            require(normalizedSlug.isNotEmpty()) { "无效的 Kick 频道标识: $roomId" }

            val (effectiveSlug, channelObj) = fetchChannelV2Json(normalizedSlug)
            parseChannelDetail(channelObj, fallbackSlug = effectiveSlug)
        }
    }

    internal suspend fun fetchChannelV2Json(
        normalizedSlug: String,
        bypassCache: Boolean = false
    ): Pair<String, JsonObject> {
        if (!bypassCache) {
            getFreshCachedChannelJson(normalizedSlug)?.let { return it }
        }

        val primaryUrl = "${mainBaseUrl.trimEnd('/')}/api/v2/channels/$normalizedSlug"
        val primaryResp = executeGetPayload(primaryUrl)

        val (effectiveSlug, parsedObj) = if (primaryResp.code == 404 && normalizedSlug.contains('_')) {
            val hyphenSlug = normalizedSlug.replace('_', '-')
            val retryUrl = "${mainBaseUrl.trimEnd('/')}/api/v2/channels/$hyphenSlug"
            val retryResp = executeGetPayload(retryUrl)
            if (retryResp.code in 200..299) {
                hyphenSlug to KickJson.parseObject(retryResp.body)
            } else {
                throw IOException("Kick 频道不存在 ($normalizedSlug / $hyphenSlug): HTTP ${retryResp.code}")
            }
        } else {
            if (primaryResp.code !in 200..299) {
                throw IOException("获取 Kick 频道详情失败 ($normalizedSlug): HTTP ${primaryResp.code}")
            }
            normalizedSlug to KickJson.parseObject(primaryResp.body)
        }

        validateChannelV2Payload(parsedObj, effectiveSlug)

        val resolvedSlug = parsedObj.str("slug").trim().lowercase(Locale.ROOT).ifEmpty { effectiveSlug }
        val cacheEntry = CachedChannelJson(
            effectiveSlug = resolvedSlug,
            json = parsedObj,
            fetchedAtMs = clockMs()
        )
        putBoundedChannelJson(normalizedSlug, cacheEntry)
        if (effectiveSlug != normalizedSlug) putBoundedChannelJson(effectiveSlug, cacheEntry)
        if (resolvedSlug != normalizedSlug && resolvedSlug != effectiveSlug) {
            putBoundedChannelJson(resolvedSlug, cacheEntry)
        }

        return effectiveSlug to parsedObj
    }

    private fun parseChannelDetail(root: JsonObject, fallbackSlug: String): LiveRoom {
        val resolvedSlug = root.str("slug").trim().lowercase(Locale.ROOT).ifEmpty { fallbackSlug }
        val channelId = root.str("id").trim().takeIf { it.isNotEmpty() && it != "0" }.orEmpty()
        val chatroomId = root.obj("chatroom")?.str("id").orEmpty().trim()
            .takeIf { it.isNotEmpty() && it != "0" }.orEmpty()

        val userObj = root.obj("user")
        val streamerName = KickJson.cleanText(
            KickJson.firstNonBlank(
                userObj?.str("username"),
                root.str("username"),
                resolvedSlug
            )
        )
        val streamerAvatar = KickJson.extractAvatarUrl(userObj, root)
        val bio = KickJson.cleanText(userObj?.str("bio").orEmpty())

        val livestreamObj = root.obj("livestream")
        val isLive = resolveLivestreamIsLive(livestreamObj)
        val livestreamId = livestreamObj?.str("id").orEmpty().trim()
            .takeIf { it.isNotEmpty() && it != "0" }.orEmpty()

        val title = KickJson.cleanText(
            if (isLive && livestreamObj != null) {
                KickJson.firstNonBlank(
                    livestreamObj.str("session_title"),
                    livestreamObj.str("title"),
                    streamerName
                )
            } else {
                KickJson.firstNonBlank(
                    livestreamObj?.str("session_title"),
                    root.arr("previous_livestreams")?.firstOrNull()?.asObj()?.str("session_title"),
                    streamerName
                )
            }
        )

        val areaName = KickJson.cleanText(
            KickJson.firstNonBlank(
                livestreamObj?.arr("categories")?.firstOrNull()?.asObj()?.str("name"),
                livestreamObj?.obj("category")?.str("name"),
                root.arr("recent_categories")?.firstOrNull()?.asObj()?.str("name")
            )
        )

        val viewerCount = if (isLive && livestreamObj != null) {
            livestreamObj.long("viewer_count", livestreamObj.long("viewers", 0L)).coerceAtLeast(0L)
        } else {
            0L
        }

        val coverUrl = if (isLive && livestreamObj != null) {
            KickJson.extractThumbnailUrl(
                element = livestreamObj["thumbnail"],
                channelId = channelId,
                isLive = true,
                webBaseUrl = webBaseUrl
            )
        } else {
            KickJson.extractImageFromElement(root["offline_banner_image"])
                .ifEmpty { KickJson.extractImageFromElement(root["banner_image"]) }
        }

        val extra = LinkedHashMap<String, String>(3)
        if (chatroomId.isNotEmpty()) extra["chatroomId"] = chatroomId
        if (channelId.isNotEmpty()) extra["channelId"] = channelId
        if (livestreamId.isNotEmpty()) extra["livestreamId"] = livestreamId

        return LiveRoom(
            platform = Platform.KICK,
            roomId = resolvedSlug,
            realRoomId = channelId.ifBlank { resolvedSlug },
            title = title,
            coverUrl = coverUrl,
            streamerName = streamerName,
            streamerAvatar = streamerAvatar,
            areaName = areaName,
            viewerCount = viewerCount,
            status = if (isLive) LiveStatus.LIVE else LiveStatus.OFFLINE,
            introduction = bio,
            extraData = extra
        )
    }

    // =========================================================================
    // 5. Playable Stream (AWS IVS signed playback_url -> uncapped Source .m3u8)
    // =========================================================================

    override suspend fun resolvePlayableStream(
        roomId: String,
        preferredQualityId: String?,
        preferredLineId: String?
    ): Result<PlayableStream> = runCatchingCancellable {
        withContext(Dispatchers.IO) {
            val normalizedSlug = KickJson.normalizeSlug(roomId)
            require(normalizedSlug.isNotEmpty()) { "无效的 Kick 频道标识: $roomId" }

            val (effectiveSlug, channelObj) = fetchChannelV2Json(normalizedSlug)
            val resolvedSlug = channelObj.str("slug").trim().lowercase(Locale.ROOT).ifEmpty { effectiveSlug }
            val channelId = channelObj.str("id").trim().takeIf { it.isNotEmpty() && it != "0" }.orEmpty()

            val livestreamObj = channelObj.obj("livestream")
            val isLive = resolveLivestreamIsLive(livestreamObj)
            val playbackUrl = KickJson.enforceHttpsIfRemote(channelObj.str("playback_url").trim())

            if (!isLive) {
                throw RoomUnavailableException(LiveStatus.OFFLINE, "该 Kick 频道当前未开播")
            }
            if (playbackUrl.isEmpty()) {
                throw IOException("Kick 直播流地址暂不可用，请重试")
            }

            val masterPlaylist = executeGetString(
                url = playbackUrl,
                acceptHeader = "application/vnd.apple.mpegurl, application/x-mpegURL, */*"
            )
            val renditions = KickHlsParser.parseRenditions(masterPlaylist, playbackUrl)
            val variants = renditions.video
            if (variants.isEmpty()) {
                throw IllegalStateException("未能从 Kick HLS Master 播放列表解析出可用视频流")
            }

            val selectedVariant = if (!preferredQualityId.isNullOrBlank()) {
                val pref = preferredQualityId.trim()
                variants.firstOrNull { variant ->
                    variant.quality.id.equals(pref, ignoreCase = true) ||
                        variant.quality.name.equals(pref, ignoreCase = true) ||
                        variant.baseLabel.equals(pref, ignoreCase = true)
                } ?: variants.first()
            } else {
                variants.first()
            }

            val audioQuality = renditions.audioUrl?.let { StreamQuality("audio_only", "仅音频") }
            val selectedAudio = audioQuality?.takeIf { it.id.equals(preferredQualityId, ignoreCase = true) }
            val selectedUrl = if (selectedAudio != null) requireNotNull(renditions.audioUrl) else selectedVariant.url

            val selectedHasExternalAudio = if (selectedAudio != null) {
                false
            } else {
                hasExternalDemuxedAudioForSelectedVariant(
                    masterPlaylist = masterPlaylist,
                    baseUrl = playbackUrl,
                    selectedUrl = selectedUrl
                )
            }

            val awsIvsLine = StreamLine(
                id = LINE_ID_AWS_IVS,
                name = "AWS IVS 官方原画线",
                cdnTag = "live-video.net"
            )
            val streamHeaders = buildStandardStreamHeaders()

            PlayableStream(
                platform = Platform.KICK,
                roomId = resolvedSlug,
                realRoomId = channelId.ifBlank { resolvedSlug },
                qualities = variants.map { it.quality },
                lines = listOf(awsIvsLine),
                currentQuality = selectedAudio ?: selectedVariant.quality,
                currentLine = awsIvsLine,
                url = selectedUrl,
                candidateUrls = listOf(
                    StreamCandidateUrl(
                        line = awsIvsLine,
                        url = selectedUrl,
                        format = StreamFormat.HLS,
                        headers = streamHeaders,
                        hasExternalDemuxedAudio = selectedHasExternalAudio
                    )
                ),
                headers = streamHeaders,
                format = StreamFormat.HLS,
                expiresAtEpochSec = null,
                audioOnlyQuality = audioQuality,
                hasExternalDemuxedAudio = selectedHasExternalAudio
            )
        }
    }

    override fun createDanmakuClient(room: LiveRoom): DanmakuClient =
        if (pusherWsUrlBuilder != null) {
            KickDanmakuClient(
                room = room,
                extractor = this,
                httpClient = httpClient,
                wsUrlBuilder = pusherWsUrlBuilder
            )
        } else {
            KickDanmakuClient(
                room = room,
                extractor = this,
                httpClient = httpClient
            )
        }

    // =========================================================================
    // 6. 2026 Dynamic Pusher Realtime Negotiation & Lightweight Viewer Poll
    // =========================================================================

    /**
     * Negotiates `(app_key, cluster)` dynamically via `POST https://web.kick.com/api/v1/realtime/connection`
     * declaring only `accepted_providers: [{"provider":"pusher"}]`, caching in-process and falling back
     * to 2026 production Pusher credentials `("34bf7a0ff419a2a775b9", "us2")` on network failure.
     */
    internal suspend fun negotiatePusherCredentials(forceRefresh: Boolean = false): KickPusherCredentials =
        withContext(Dispatchers.IO) {
            if (!forceRefresh) {
                cachedPusherCredentials?.let { return@withContext it }
            }

            pusherCredentialsMutex.withLock {
                if (!forceRefresh) {
                    cachedPusherCredentials?.let { return@withLock it }
                } else {
                    cachedPusherCredentials = null
                }

                val negotiated = runCatchingCancellable {
                    val endpoint = "${webBaseUrl.trimEnd('/')}/api/v1/realtime/connection"
                    val requestJson =
                        """{"client":{"id":"${UUID.randomUUID()}","type":"web"},"capabilities":{"accepted_providers":[{"provider":"pusher"}]}}"""
                    val request = Request.Builder()
                        .url(endpoint)
                        .applyStandardKickHeaders(acceptHeader = "application/json")
                        .post(requestJson.toRequestBody(JSON_MEDIA_TYPE))
                        .build()

                    fastHttpClient.newCall(request).useCancellable { resp ->
                        if (!resp.isSuccessful) {
                            throw IOException("Kick realtime/connection failed: HTTP ${resp.code}")
                        }
                        val rawBody = resp.body.readUtf8Limited(MAX_API_RESPONSE_BYTES, "Kick realtime/connection")
                        parsePusherCredentialsPayload(rawBody)
                            ?: throw IOException("Kick realtime/connection response missing Pusher credentials")
                    }
                }.getOrNull()

                if (negotiated != null) {
                    cachedPusherCredentials = negotiated
                    negotiated
                } else {
                    FALLBACK_PUSHER_CREDENTIALS_2026
                }
            }
        }

    /**
     * Lightweight viewer count lookup used by [KickDanmakuClient] every 45s.
     * Prefers the 68-byte `/current-viewers?ids[]={livestreamId}` endpoint when `livestreamId` is numeric,
     * falling back to `/api/v2/channels/{slug}`.
     */
    internal suspend fun fetchCurrentViewerCount(slug: String, livestreamId: String? = null): Long? =
        withContext(Dispatchers.IO) {
            val cleanLsId = livestreamId?.trim().orEmpty()
            if (cleanLsId.isNotEmpty() && cleanLsId.all(Char::isDigit)) {
                val quickCount = runCatchingCancellable {
                    val url = "${mainBaseUrl.trimEnd('/')}/current-viewers?ids[]=$cleanLsId"
                    val raw = executeGetString(url)
                    val arr = KickJson.parseElement(raw).asArr()
                    val first = arr?.firstOrNull()?.asObj()
                    first?.long("viewers", first.long("viewer_count", -1L))?.takeIf { it >= 0L }
                }.getOrNull()
                if (quickCount != null) return@withContext quickCount
            }

            runCatchingCancellable {
                val targetSlug = KickJson.normalizeSlug(slug).ifEmpty { return@runCatchingCancellable null }
                val (_, channelObj) = fetchChannelV2Json(targetSlug, bypassCache = true)
                val ls = channelObj.obj("livestream") ?: return@runCatchingCancellable 0L
                ls.long("viewer_count", ls.long("viewers", 0L)).coerceAtLeast(0L)
            }.getOrNull()
        }

    // =========================================================================
    // Shared Livestream List & HTTP Helpers
    // =========================================================================

    private fun validateKickEnvelope(element: JsonElement, context: String) {
        val obj = element.asObj() ?: return

        val errorElem = obj["error"]
        if (errorElem != null && errorElem !is JsonNull) {
            val isError = when (errorElem) {
                is JsonPrimitive -> {
                    val boolVal = errorElem.booleanOrNull
                    if (boolVal != null) {
                        boolVal
                    } else {
                        val text = errorElem.content.trim()
                        text.isNotEmpty() &&
                            !text.equals("false", ignoreCase = true) &&
                            text != "0" &&
                            !text.equals("null", ignoreCase = true)
                    }
                }
                is JsonObject -> errorElem.isNotEmpty()
                is JsonArray -> errorElem.isNotEmpty()
            }
            if (isError) {
                val detail = KickJson.firstNonBlank(
                    obj.str("message"),
                    obj.str("msg"),
                    (errorElem as? JsonPrimitive)?.content,
                    (errorElem as? JsonObject)?.str("message")
                )
                throw IOException(
                    if (detail.isNotEmpty()) "$context 返回错误: $detail" else "$context 返回错误"
                )
            }
        }

        val statusElem = obj["status"]
        if (statusElem != null && statusElem !is JsonNull) {
            when (statusElem) {
                is JsonPrimitive -> {
                    val numericStatus = statusElem.longOrNull ?: statusElem.content.trim().toLongOrNull()
                    if (numericStatus != null) {
                        if (numericStatus != 0L && numericStatus !in 200L..299L) {
                            val detail = KickJson.firstNonBlank(obj.str("message"), obj.str("msg"))
                            throw IOException(
                                if (detail.isNotEmpty()) "$context 返回异常状态 status=$numericStatus ($detail)"
                                else "$context 返回异常状态 status=$numericStatus"
                            )
                        }
                    } else {
                        val strStatus = statusElem.content.trim().lowercase(Locale.ROOT)
                        if (strStatus in setOf("error", "fail", "failed", "unavailable", "forbidden", "unauthorized")) {
                            val detail = KickJson.firstNonBlank(obj.str("message"), obj.str("msg"))
                            throw IOException(
                                if (detail.isNotEmpty()) "$context 返回异常状态 status=$strStatus ($detail)"
                                else "$context 返回异常状态 status=$strStatus"
                            )
                        }
                    }
                }
                is JsonObject -> {
                    val nestedError = statusElem["error"]
                    if (nestedError is JsonPrimitive && nestedError.booleanOrNull == true) {
                        val detail = KickJson.firstNonBlank(statusElem.str("message"), obj.str("message"))
                        throw IOException(
                            if (detail.isNotEmpty()) "$context 返回错误: $detail" else "$context 返回错误"
                        )
                    }
                    for (nestedKey in listOf("code", "status", "statusCode", "status_code")) {
                        val nestedCode = (statusElem[nestedKey] as? JsonPrimitive)?.let {
                            it.longOrNull ?: it.content.trim().toLongOrNull()
                        } ?: continue
                        if (nestedCode != 0L && nestedCode !in 200L..299L) {
                            val detail = KickJson.firstNonBlank(statusElem.str("message"), obj.str("message"))
                            throw IOException(
                                if (detail.isNotEmpty()) "$context 返回异常状态 status.$nestedKey=$nestedCode ($detail)"
                                else "$context 返回异常状态 status.$nestedKey=$nestedCode"
                            )
                        }
                    }
                }
                else -> Unit
            }
        }

        for (codeKey in listOf("statusCode", "status_code", "code")) {
            val codeElem = obj[codeKey] as? JsonPrimitive ?: continue
            val numericCode = codeElem.longOrNull ?: codeElem.content.trim().toLongOrNull() ?: continue
            if (numericCode != 0L && numericCode !in 200L..299L) {
                val detail = KickJson.firstNonBlank(obj.str("message"), obj.str("msg"))
                throw IOException(
                    if (detail.isNotEmpty()) "$context 返回异常状态 $codeKey=$numericCode ($detail)"
                    else "$context 返回异常状态 $codeKey=$numericCode"
                )
            }
        }
    }

    private fun validateChannelV2Payload(parsedObj: JsonObject, slug: String) {
        validateKickEnvelope(parsedObj, "Kick 频道详情")
        parsedObj.obj("data")?.let { validateKickEnvelope(it, "Kick 频道详情") }
        val hasChannelIdentity =
            parsedObj.str("id").trim().let { it.isNotEmpty() && it != "0" } ||
            parsedObj.str("slug").trim().isNotEmpty() ||
            parsedObj.obj("user") != null
        if (!hasChannelIdentity) {
            val detail = KickJson.firstNonBlank(parsedObj.str("message"), parsedObj.str("msg"))
            throw IOException(
                if (detail.isNotEmpty()) "Kick 频道详情响应无效 ($slug): $detail"
                else "Kick 频道详情响应缺少有效频道字段 ($slug)"
            )
        }
        if ("livestream" !in parsedObj) {
            throw IOException("Kick 频道响应缺少直播状态字段 ($slug)")
        }
        when (val livestreamElem = parsedObj["livestream"]) {
            is JsonNull -> Unit // Explicitly offline per Kick API v2
            is JsonObject -> validateLivestreamObject(livestreamElem, slug)
            else -> throw IOException("Kick 频道响应缺少直播状态字段 ($slug)")
        }
    }

    private fun isValidLivestreamBoolean(elem: JsonElement?): Boolean =
        elem is JsonPrimitive &&
            elem !is JsonNull &&
            !elem.isString &&
            elem.booleanOrNull != null

    private fun isValidPositiveLivestreamId(elem: JsonElement?): Boolean {
        if (elem !is JsonPrimitive || elem is JsonNull) return false
        if (!elem.isString && elem.booleanOrNull != null) return false
        val raw = if (elem.isString) elem.content.trim() else elem.content
        if (!POSITIVE_LIVESTREAM_ID_REGEX.matches(raw)) return false
        val numeric = raw.toLongOrNull() ?: return false
        return numeric > 0L
    }

    private fun isValidNonNegativeIntPrimitive(elem: JsonElement?): Boolean {
        if (elem !is JsonPrimitive || elem is JsonNull) return false
        if (elem.isString || elem.booleanOrNull != null) return false
        return (elem.longOrNull ?: return false) >= 0L
    }

    private fun isValidNullableStringPrimitive(elem: JsonElement?): Boolean {
        if (elem == null || elem is JsonNull) return true
        return elem is JsonPrimitive && elem.isString
    }

    private fun resolveLivestreamIsLive(livestreamObj: JsonObject?): Boolean {
        if (livestreamObj == null) return false
        val isLiveElem = livestreamObj["is_live"]
        if (isValidLivestreamBoolean(isLiveElem)) {
            return (isLiveElem as JsonPrimitive).booleanOrNull == true
        }
        return isValidPositiveLivestreamId(livestreamObj["id"])
    }

    private fun validateLivestreamObject(livestreamObj: JsonObject, slug: String) {
        var hasValidIsLive = false
        var hasValidId = false

        if ("is_live" in livestreamObj) {
            if (!isValidLivestreamBoolean(livestreamObj["is_live"])) {
                throw IOException("Kick livestream 字段结构无效 ($slug)")
            }
            hasValidIsLive = true
        }
        if ("id" in livestreamObj) {
            if (!isValidPositiveLivestreamId(livestreamObj["id"])) {
                throw IOException("Kick livestream.id 格式无效 ($slug)")
            }
            hasValidId = true
        }
        for (viewerKey in listOf("viewer_count", "viewers")) {
            if (viewerKey in livestreamObj && !isValidNonNegativeIntPrimitive(livestreamObj[viewerKey])) {
                throw IOException("Kick livestream 字段结构无效 ($slug)")
            }
        }
        for (textKey in listOf("session_title", "title", "playback_url")) {
            if (textKey in livestreamObj && !isValidNullableStringPrimitive(livestreamObj[textKey])) {
                throw IOException("Kick livestream 字段结构无效 ($slug)")
            }
        }
        if (!hasValidIsLive && !hasValidId) {
            throw IOException("Kick livestream 字段结构无效 ($slug)")
        }
    }

    private fun extractValidatedLivestreamsArray(element: JsonElement): JsonArray {
        validateKickEnvelope(element, "Kick 直播列表")
        return when (element) {
            is JsonArray -> element
            is JsonObject -> {
                val dataObj = element.obj("data")
                if (dataObj != null) {
                    validateKickEnvelope(dataObj, "Kick 直播列表")
                    dataObj.obj("livestreams")?.let { validateKickEnvelope(it, "Kick 直播列表") }
                }
                element.obj("livestreams")?.let { validateKickEnvelope(it, "Kick 直播列表") }
                dataObj?.arr("livestreams")
                    ?: element.arr("data")
                    ?: element.arr("livestreams")
                    ?: throw IOException("Kick 直播列表响应缺少 livestreams/data 数组")
            }
            else -> throw IOException("Kick 直播列表响应格式无效")
        }
    }

    private fun parseLivestreamArray(arr: JsonArray): List<LiveRoom> {
        val seenSlugs = HashSet<String>()
        val rooms = ArrayList<LiveRoom>(arr.size)
        for (entry in arr) {
            val room = entry.asObj()?.let { parseLivestreamItem(it) } ?: continue
            if (seenSlugs.add(room.roomId)) {
                rooms.add(room)
            }
        }
        return rooms
    }

    private fun parseLivestreamRoomsFromElement(element: JsonElement): List<LiveRoom> =
        parseLivestreamArray(extractValidatedLivestreamsArray(element))

    private fun parseLivestreamItem(item: JsonObject): LiveRoom? {
        val channelObj = item.obj("channel")
        // Note: on /stream/livestreams/all, top-level item["slug"] is the session broadcast slug,
        // whereas channel["slug"] is the actual permanent channel slug!
        val rawSlug = channelObj?.str("slug").orEmpty().trim()
            .ifEmpty { item.str("slug").trim() }
        val slug = rawSlug.lowercase(Locale.ROOT)
        if (slug.isEmpty()) return null

        val channelId = KickJson.firstNonBlank(
            channelObj?.str("id")?.takeIf { it != "0" },
            item.str("channel_id").takeIf { it != "0" }
        )
        val livestreamId = item.str("id").trim().takeIf { it.isNotEmpty() && it != "0" }.orEmpty()

        val streamerName = KickJson.cleanText(
            KickJson.firstNonBlank(
                channelObj?.str("username"),
                channelObj?.obj("user")?.str("username"),
                item.obj("user")?.str("username"),
                slug
            )
        )
        val title = KickJson.cleanText(
            KickJson.firstNonBlank(
                item.str("title"),
                item.str("session_title"),
                streamerName
            )
        )
        val streamerAvatar = KickJson.extractAvatarUrl(
            channelObj,
            channelObj?.obj("user"),
            item.obj("user"),
            item
        )
        val areaName = KickJson.cleanText(
            KickJson.firstNonBlank(
                item.obj("category")?.str("name"),
                item.arr("categories")?.firstOrNull()?.asObj()?.str("name")
            )
        )
        val viewerCount = item.long("viewer_count", item.long("viewers", 0L)).coerceAtLeast(0L)
        val coverUrl = KickJson.extractThumbnailUrl(
            element = item["thumbnail"],
            channelId = channelId,
            isLive = true,
            webBaseUrl = webBaseUrl
        )

        val extra = LinkedHashMap<String, String>(2)
        if (channelId.isNotEmpty()) extra["channelId"] = channelId
        if (livestreamId.isNotEmpty()) extra["livestreamId"] = livestreamId
        channelObj?.obj("chatroom")?.str("id")?.trim()?.takeIf { it.isNotEmpty() && it != "0" }?.let {
            extra["chatroomId"] = it
        }

        return LiveRoom(
            platform = Platform.KICK,
            roomId = slug,
            realRoomId = channelId.ifBlank { slug },
            title = title,
            coverUrl = coverUrl,
            streamerName = streamerName,
            streamerAvatar = streamerAvatar,
            areaName = areaName,
            viewerCount = viewerCount,
            status = LiveStatus.LIVE,
            extraData = extra
        )
    }

    private suspend fun executeGetString(
        url: String,
        acceptHeader: String = "application/json",
        extraHeaders: Map<String, String> = emptyMap()
    ): String {
        val payload = executeGetPayload(url = url, acceptHeader = acceptHeader, extraHeaders = extraHeaders)
        if (payload.code !in 200..299) {
            throw IOException("Kick HTTP ${payload.code} for ${LogSanitizer.sanitizeUrl(url)}")
        }
        return payload.body
    }

    private suspend fun executeGetPayload(
        url: String,
        acceptHeader: String = "application/json",
        extraHeaders: Map<String, String> = emptyMap()
    ): HttpResponsePayload {
        val reqBuilder = Request.Builder()
            .url(url)
            .applyStandardKickHeaders(acceptHeader = acceptHeader)
            .get()
        for ((k, v) in extraHeaders) {
            reqBuilder.header(k, v)
        }
        fastHttpClient.newCall(reqBuilder.build()).useCancellable { resp ->
            return HttpResponsePayload(
                code = resp.code,
                body = resp.body.readUtf8Limited(MAX_API_RESPONSE_BYTES, "Kick API")
            )
        }
    }

    companion object {
        const val ORIGIN_KICK = "https://kick.com"
        const val REFERER_KICK = "https://kick.com/"
        const val LINE_ID_AWS_IVS = "aws_ivs"

        const val DEFAULT_PUSHER_APP_KEY_2026 = "34bf7a0ff419a2a775b9"
        private const val MAX_CHANNEL_JSON_CACHE_ENTRIES = 64
        internal const val CHANNEL_JSON_CACHE_TTL_MS = 3_000L
        private const val MAX_API_RESPONSE_BYTES = 2 * 1024 * 1024
        const val DEFAULT_PUSHER_CLUSTER_2026 = "us2"

        val FALLBACK_PUSHER_CREDENTIALS_2026 = KickPusherCredentials(
            appKey = DEFAULT_PUSHER_APP_KEY_2026,
            cluster = DEFAULT_PUSHER_CLUSTER_2026
        )

        private const val POPULAR_PAGE_LIMIT = 24
        private const val MAX_TOP_SUBCATEGORIES = 64
        private const val CATEGORY_CACHE_TTL_MS = 10 * 60 * 1000L
        internal const val FAST_CONNECT_TIMEOUT_MS = 5_000L
        internal const val FAST_READ_TIMEOUT_MS = 8_000L
        internal const val FAST_WRITE_TIMEOUT_MS = 8_000L
        internal const val OPTIONAL_FALLBACK_TIMEOUT_MS = 1_500L

        private val POSITIVE_LIVESTREAM_ID_REGEX = Regex("^[1-9][0-9]{0,18}$")
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val pusherCredentialsMutex = Mutex()

        @Volatile
        internal var cachedPusherCredentials: KickPusherCredentials? = null

        internal fun invalidateCachedPusherCredentials() {
            cachedPusherCredentials = null
        }

        internal fun hasExternalDemuxedAudioForSelectedVariant(
            masterPlaylist: String,
            baseUrl: String,
            selectedUrl: String
        ): Boolean {
            val lines = masterPlaylist
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toList()
            if (lines.isEmpty()) return false

            val audioGroupExternalUrls = LinkedHashMap<String, MutableSet<String>>()
            val audioGroupHasMuxed = LinkedHashMap<String, Boolean>()
            var matchedVariantAudioGroup: String? = null
            var matchedVariantUrl: String? = null
            var pendingAttrs: Map<String, String>? = null

            for (line in lines) {
                when {
                    line.startsWith("#EXT-X-MEDIA:", ignoreCase = true) -> {
                        val mediaAttrs = HlsPlaylistParser.parseAttributeList(line.substringAfter(':'))
                        val type = mediaAttrs["TYPE"]?.trim()
                        val groupId = mediaAttrs["GROUP-ID"]?.trim()
                        val rawUri = mediaAttrs["URI"]?.trim()
                        if (type.equals("AUDIO", ignoreCase = true) && !groupId.isNullOrEmpty()) {
                            if (!rawUri.isNullOrEmpty()) {
                                audioGroupExternalUrls.getOrPut(groupId) { LinkedHashSet() }
                                    .add(HlsPlaylistParser.resolveUrl(baseUrl, rawUri))
                            } else {
                                // RFC 8216 §4.3.4.2.1: omitting URI declares audio muxed inside variant segments.
                                audioGroupHasMuxed[groupId] = true
                            }
                        }
                    }
                    line.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true) -> {
                        pendingAttrs = HlsPlaylistParser.parseAttributeList(line.substringAfter(':'))
                    }
                    !line.startsWith("#") -> {
                        val attrs = pendingAttrs
                        pendingAttrs = null
                        if (attrs != null && matchedVariantUrl == null) {
                            val resolvedVariantUrl = HlsPlaylistParser.resolveUrl(baseUrl, line)
                            val upgradedVariantUrl = KickJson.enforceHttpsIfRemote(resolvedVariantUrl)
                            if (urlsMatchRfc3986(resolvedVariantUrl, selectedUrl) ||
                                urlsMatchRfc3986(upgradedVariantUrl, selectedUrl)
                            ) {
                                matchedVariantUrl = resolvedVariantUrl
                                matchedVariantAudioGroup = attrs["AUDIO"]?.trim()?.takeIf { it.isNotEmpty() }
                            }
                        }
                    }
                }
            }

            val variantUrl = matchedVariantUrl ?: return false
            val audioGroup = matchedVariantAudioGroup ?: return false
            if (audioGroupHasMuxed[audioGroup] == true) return false
            val externalUrls = audioGroupExternalUrls[audioGroup] ?: return false
            return externalUrls.any { audioUrl -> !urlsMatchRfc3986(audioUrl, variantUrl) }
        }

        private fun urlsMatchRfc3986(a: String, b: String): Boolean {
            if (a == b) return true
            val urlA = a.toHttpUrlOrNull()
            val urlB = b.toHttpUrlOrNull()
            if (urlA != null && urlB != null) {
                val schemeMatches = urlA.scheme == urlB.scheme ||
                    ((urlA.scheme == "http" || urlA.scheme == "https") &&
                        (urlB.scheme == "http" || urlB.scheme == "https"))
                if (!schemeMatches) return false
                val portMatches = urlA.port == urlB.port ||
                    (urlA.scheme != urlB.scheme &&
                        urlA.port == HttpUrl.defaultPort(urlA.scheme) &&
                        urlB.port == HttpUrl.defaultPort(urlB.scheme))
                return portMatches &&
                    urlA.host == urlB.host &&
                    urlA.encodedPath == urlB.encodedPath &&
                    urlA.encodedQuery == urlB.encodedQuery &&
                    urlA.encodedFragment == urlB.encodedFragment
            }
            val schemeEndA = a.indexOf("://")
            val schemeEndB = b.indexOf("://")
            if (schemeEndA <= 0 || schemeEndB <= 0) return false
            val schemeA = a.substring(0, schemeEndA).lowercase(Locale.ROOT)
            val schemeB = b.substring(0, schemeEndB).lowercase(Locale.ROOT)
            val schemeMatches = schemeA == schemeB ||
                ((schemeA == "http" || schemeA == "https") &&
                    (schemeB == "http" || schemeB == "https"))
            if (!schemeMatches) return false
            val afterA = a.substring(schemeEndA + 3)
            val afterB = b.substring(schemeEndB + 3)
            val authEndA = afterA.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) afterA.length else it }
            val authEndB = afterB.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) afterB.length else it }
            if (!afterA.substring(0, authEndA).equals(afterB.substring(0, authEndB), ignoreCase = true)) {
                return false
            }
            return afterA.substring(authEndA) == afterB.substring(authEndB)
        }

        internal fun buildStandardStreamHeaders(): Map<String, String> = mapOf(
            "User-Agent" to NetworkClientFactory.DESKTOP_CHROME_UA,
            "Origin" to ORIGIN_KICK,
            "Referer" to REFERER_KICK
        )

        internal fun Request.Builder.applyStandardKickHeaders(
            acceptHeader: String = "application/json"
        ): Request.Builder = this
            .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
            .header("Accept", acceptHeader)
            .header("Origin", ORIGIN_KICK)
            .header("Referer", REFERER_KICK)

        /**
         * Extracts Pusher `(app_key, cluster)` from `POST /api/v1/realtime/connection` responses,
         * supporting both the 2026 `data.connections[].credentials` envelope and flat/nested shapes.
         */
        internal fun parsePusherCredentialsPayload(rawJson: String): KickPusherCredentials? {
            val root = KickJson.parseObjectOrNull(rawJson) ?: return null
            val dataObj = root.obj("data")

            // 1. Primary 2026 Kick response: {"data":{"connections":[{"provider":"pusher","credentials":{"app_key":"...","cluster":"..."}}]}}
            val connections = dataObj?.arr("connections") ?: root.arr("connections")
            if (connections != null) {
                val pusherEntry = connections.mapNotNull { it.asObj() }.firstOrNull { entry ->
                    val provider = entry.str("provider").trim()
                    provider.isEmpty() || provider.equals("pusher", ignoreCase = true)
                }
                if (pusherEntry != null) {
                    val credsObj = pusherEntry.obj("credentials") ?: pusherEntry
                    extractCredentialsFromObject(credsObj)?.let { return it }
                }
            }

            // 2. Flexible fallbacks (`data.credentials`, `data.pusher`, `data`, or `root`)
            for (candidate in listOf(dataObj?.obj("credentials"), dataObj?.obj("pusher"), dataObj, root)) {
                if (candidate != null) {
                    extractCredentialsFromObject(candidate)?.let { return it }
                }
            }
            return null
        }

        private fun extractCredentialsFromObject(obj: JsonObject): KickPusherCredentials? {
            val appKey = KickJson.firstNonBlank(
                obj.str("app_key"),
                obj.str("appKey"),
                obj.str("key")
            )
            if (appKey.isEmpty()) return null
            val cluster = KickJson.firstNonBlank(
                obj.str("cluster"),
                DEFAULT_PUSHER_CLUSTER_2026
            )
            return KickPusherCredentials(appKey = appKey, cluster = cluster)
        }
    }
}
