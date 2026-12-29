package io.github.kasuganobot.stream.platform.douyin

import io.github.kasuganobot.stream.core.json.FlexJson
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
import io.github.kasuganobot.stream.core.network.runCatchingCancellable
import io.github.kasuganobot.stream.core.network.useCancellable
import io.github.kasuganobot.stream.core.platform.DanmakuClient
import io.github.kasuganobot.stream.core.platform.LivePlatformExtractor
import io.github.kasuganobot.stream.core.platform.PlatformAuthStore
import io.github.kasuganobot.stream.core.platform.PlatformSessionCheckResult
import io.github.kasuganobot.stream.core.platform.QrLoginCapable
import io.github.kasuganobot.stream.core.platform.QrLoginSession
import io.github.kasuganobot.stream.core.platform.QrPollStatus
import io.github.kasuganobot.stream.core.platform.RoomUnavailableException
import io.github.kasuganobot.stream.core.platform.remainingOptionalFallbackBudgetMs
import io.github.kasuganobot.stream.core.text.LiveTextUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.Locale

/**
 * Pure-Kotlin, zero-JS Douyin Live (`抖音直播`) platform extractor and QR login provider:
 * - Categories: SSR `categoryData` balanced-bracket parser from `live.douyin.com` (30-min TTL)
 *   with resilient static fallback partition tree.
 * - Popular & Category Feeds: `/webcast/web/partition/detail/room/v2/` signed with [DouyinCrypto.signAbogusV2],
 *   with `/webcast/feed/` fallback for popular page 1.
 * - Search: Direct room ID / share short-link resolution without login, plus `www.douyin.com`
 *   `/aweme/v1/web/live/search/` (`ABogusV2(WWW_SEARCH)` + `__ac_signature` bootstrap).
 * - Room Detail & Streams: Primary `/webcast/room/web/enter/` + guest retry + zero-cookie H5
 *   `webcast.amemv.com/webcast/room/reflow/info/` login-wall & 19-digit `room_id` fallback,
 *   3.5s burst snapshot cache, guest fake-origin `unique_id` deduplication, Media3 codec guard
 *   (HEVC -> HLS only; AVC -> FLV primary + HLS fallback), and decimal/hex `expire=` parsing.
 */
class DouyinExtractor internal constructor(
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

    override val platform: Platform = Platform.DOUYIN
    override val serializesRoomDetails: Boolean = true

    internal var optionalFallbackTimeoutMs: Long = OPTIONAL_FALLBACK_TIMEOUT_MS

    internal val qrLoginClient: DouyinQrLoginClient = DouyinQrLoginClient(
        httpClient = httpClient,
        authStore = authStore,
        clockMs = clockMs
    )

    private val noRedirectClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private val categoryMutex = Mutex()

    @Volatile
    private var cachedCategories: List<LiveCategoryGroup>? = null

    @Volatile
    private var cachedCategoriesAtMs: Long = 0L

    private val snapshotMutex = Mutex()
    private val snapshotCache = LinkedHashMap<String, CachedRoomSnapshot>()

    override fun clearMemoryCaches() {
        cachedCategories = null
        cachedCategoriesAtMs = 0L
        synchronized(snapshotCache) {
            snapshotCache.clear()
        }
        DouyinCookieHelper.clearMemoryCaches()
    }

    override suspend fun createQrLoginSession(): Result<QrLoginSession> =
        qrLoginClient.createQrLoginSession()

    override suspend fun pollQrLoginSession(session: QrLoginSession): Result<QrPollStatus> =
        qrLoginClient.pollQrLoginSession(session)

    override suspend fun enrichSavedCookie(rawCookie: String): String =
        qrLoginClient.enrichAuthenticatedCookie(rawCookie)

    override suspend fun inspectAndRenewSession(
        rawCookie: String,
        allowRenewal: Boolean
    ): PlatformSessionCheckResult = qrLoginClient.inspectAndRenewSession(
        rawCookie = rawCookie,
        allowRenewal = allowRenewal
    )

    private fun activeUserCookieOrEmpty(): String {
        if (authStore?.getAuthHealth(Platform.DOUYIN)?.hasExpiredAlert == true) {
            return ""
        }
        return authStore?.getCookie(Platform.DOUYIN).orEmpty()
    }

    override fun createDanmakuClient(room: LiveRoom): DanmakuClient =
        DouyinDanmakuClient(
            room = room,
            authStore = authStore,
            httpClient = httpClient,
            realRoomIdResolver = { targetId -> resolveRealRoomId(targetId) }
        )

    internal suspend fun resolveRealRoomId(roomId: String): String =
        fetchRoomSnapshot(roomId).room.realRoomId

    // =========================================================================
    // 1. Categories (SSR categoryData + Resilient Default Fallback)
    // =========================================================================

    override suspend fun getCategories(): Result<List<LiveCategoryGroup>> = runCatchingCancellable {
        val now = clockMs()
        cachedCategories?.takeIf { it.isNotEmpty() && (now - cachedCategoriesAtMs) in 0L..CATEGORIES_TTL_MS }
            ?.let { return@runCatchingCancellable it }

        categoryMutex.withLock {
            val nowLocked = clockMs()
            cachedCategories?.takeIf { it.isNotEmpty() && (nowLocked - cachedCategoriesAtMs) in 0L..CATEGORIES_TTL_MS }
                ?.let { return@withLock it }

            val parsedGroups = try {
                val cookie = buildLiveCookieHeader()
                val html = fetchLiveHomeHtml(cookie)
                parseCategoriesFromSsrHtml(html)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                emptyList()
            }

            val finalGroups = parsedGroups.ifEmpty { buildFallbackCategoryGroups() }
            cachedCategories = finalGroups
            cachedCategoriesAtMs = clockMs()
            finalGroups
        }
    }

    // =========================================================================
    // 2. Popular Feed & Category Rooms
    // =========================================================================

    override suspend fun getPopularRooms(page: Int): Result<List<LiveRoom>> = runCatchingCancellable {
        val safePage = page.coerceAtLeast(1)
        var primarySucceeded = false
        val primaryRooms = try {
            val fetched = fetchPartitionRooms(partitionId = "720", partitionType = "1", page = safePage)
            primarySucceeded = true
            fetched
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            if (safePage > 1) throw e
            emptyList()
        }

        if (primaryRooms.isNotEmpty() || safePage > 1) {
            return@runCatchingCancellable primaryRooms
        }

        // Fast popular fallback on page 1: /webcast/feed/
        if (primarySucceeded) {
            val budgetMs = remainingOptionalFallbackBudgetMs(optionalFallbackTimeoutMs)
            if (budgetMs <= 0L) {
                emptyList()
            } else {
                withTimeoutOrNull(budgetMs) {
                    try {
                        fetchFeedFallbackRooms()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        currentCoroutineContext().ensureActive()
                        emptyList()
                    }
                } ?: emptyList()
            }
        } else {
            fetchFeedFallbackRooms()
        }
    }

    override suspend fun getCategoryRooms(
        category: LiveCategory,
        page: Int
    ): Result<List<LiveRoom>> = runCatchingCancellable {
        val safePage = page.coerceAtLeast(1)
        val rawId = category.id.trim()
        require(rawId.isNotEmpty()) { "抖音分区 ID 为空" }

        val commaIdx = rawId.indexOf(',')
        val partId = if (commaIdx > 0) rawId.substring(0, commaIdx).trim() else rawId
        val partType = if (commaIdx > 0) rawId.substring(commaIdx + 1).trim().ifEmpty { "1" } else "1"
        fetchPartitionRooms(
            partitionId = partId,
            partitionType = partType,
            page = safePage,
            fallbackAreaName = category.name.removePrefix("全部")
        )
    }

    private suspend fun fetchPartitionRooms(
        partitionId: String,
        partitionType: String,
        page: Int,
        fallbackAreaName: String = ""
    ): List<LiveRoom> {
        val now = clockMs()
        val cookieHeader = buildLiveCookieHeader()
        val params = linkedMapOf(
            "aid" to "6383",
            "app_name" to "douyin_web",
            "live_id" to "1",
            "device_platform" to "web",
            "language" to "zh-CN",
            "enter_from" to "link_share",
            "cookie_enabled" to "true",
            "screen_width" to "1920",
            "screen_height" to "1080",
            "browser_language" to "zh-CN",
            "browser_platform" to "Win32",
            "browser_name" to "Edge",
            "browser_version" to "125.0.0.0",
            "browser_online" to "true",
            "count" to PARTITION_PAGE_SIZE.toString(),
            "offset" to ((page - 1) * PARTITION_PAGE_SIZE).toString(),
            "partition" to partitionId,
            "partition_type" to partitionType,
            "req_from" to "2",
            "msToken" to DouyinCrypto.generateMsToken()
        )
        val signedUrl = DouyinCrypto.buildSignedUrl(
            baseUrl = URL_PARTITION_ROOMS_V2,
            params = params,
            profile = DouyinCrypto.AbogusHostProfile.LIVE_DEFAULT,
            nowMs = now
        )
        val body = httpGetText(
            url = signedUrl,
            referer = URL_LIVE_HOME,
            cookieHeader = cookieHeader
        )
        if (body.isBlank()) {
            throw IOException("抖音分区房间接口返回空响应")
        }
        return parsePartitionRoomsJson(body, fallbackAreaName)
    }

    private suspend fun fetchFeedFallbackRooms(): List<LiveRoom> {
        val cookieHeader = buildLiveCookieHeader()
        val params = linkedMapOf(
            "aid" to "6383",
            "app_name" to "douyin_web",
            "need_map" to "1",
            "is_draw" to "1",
            "inner_from_drawer" to "0",
            "enter_source" to "web_homepage_hot_web_live_card",
            "source_key" to "web_homepage_hot_web_live_card",
            "msToken" to DouyinCrypto.generateMsToken()
        )
        val signedUrl = DouyinCrypto.buildSignedUrl(
            baseUrl = URL_WEBCAST_FEED,
            params = params,
            profile = DouyinCrypto.AbogusHostProfile.LIVE_DEFAULT,
            nowMs = clockMs()
        )
        val body = httpGetText(
            url = signedUrl,
            referer = URL_LIVE_HOME,
            cookieHeader = cookieHeader
        )
        if (body.isBlank()) {
            throw IOException("抖音热门备用接口返回空响应")
        }
        return parseFeedRoomsJson(body)
    }

    // =========================================================================
    // 3. Search Live Rooms (Direct ID / Share Link Shortcut + www.douyin.com Search)
    // =========================================================================

    override fun supportsSearchPage(keyword: String, page: Int): Boolean =
        page <= 1 || !isDirectRoomQuery(keyword)

    override suspend fun searchRooms(
        keyword: String,
        page: Int
    ): Result<List<LiveRoom>> = runCatchingCancellable {
        val trimmed = keyword.trim()
        if (trimmed.isEmpty()) return@runCatchingCancellable emptyList()
        val safePage = page.coerceAtLeast(1)

        // Direct ID, v.douyin.com:*, reflow:*, or pasted Douyin URL shortcut (works without login!)
        if (isDirectRoomQuery(trimmed)) {
            if (safePage > 1) return@runCatchingCancellable emptyList()
            val room = fetchRoomSnapshot(trimmed).room
            return@runCatchingCancellable listOf(room)
        }

        val now = clockMs()
        val rawUserCookie = activeUserCookieOrEmpty()
        val hasUserAuth = DouyinCookieHelper.hasAuthenticatedToken(rawUserCookie)
        val searchCookie = DouyinCookieHelper.buildWwwSearchCookieHeader(
            httpClient = httpClient,
            rawUserCookie = rawUserCookie,
            clockMs = clockMs
        )
        val params = linkedMapOf(
            "device_platform" to "webapp",
            "aid" to "6383",
            "channel" to "channel_pc_web",
            "search_channel" to "aweme_live",
            "keyword" to trimmed,
            "search_source" to "switch_tab",
            "query_correct_type" to "1",
            "is_filter_search" to "0",
            "from_group_id" to "",
            "offset" to ((safePage - 1) * SEARCH_PAGE_SIZE).toString(),
            "count" to SEARCH_PAGE_SIZE.toString(),
            "pc_client_type" to "1",
            "version_code" to "170400",
            "version_name" to "17.4.0",
            "cookie_enabled" to "true",
            "screen_width" to "1920",
            "screen_height" to "1080",
            "browser_language" to "zh-CN",
            "browser_platform" to "Win32",
            "browser_name" to "Edge",
            "browser_version" to "125.0.0.0",
            "browser_online" to "true",
            "engine_name" to "Blink",
            "engine_version" to "125.0.0.0",
            "os_name" to "Windows",
            "os_version" to "10",
            "platform" to "PC",
            "msToken" to DouyinCrypto.generateMsToken()
        )
        val signedUrl = DouyinCrypto.buildSignedUrl(
            baseUrl = URL_WWW_LIVE_SEARCH,
            params = params,
            profile = DouyinCrypto.AbogusHostProfile.WWW_SEARCH,
            nowMs = now
        )
        val referer = "https://www.douyin.com/search/${DouyinCrypto.percentEncode(trimmed)}?type=live"
        val body = httpGetText(
            url = signedUrl,
            referer = referer,
            cookieHeader = searchCookie
        )
        if (body.isBlank()) {
            throw IOException("抖音搜索接口返回空响应")
        }
        try {
            parseSearchRoomsJson(body)
        } catch (e: SearchLoginRequiredException) {
            if (hasUserAuth) {
                authStore?.notifyAuthAnomaly(Platform.DOUYIN, rawUserCookie, AUTH_ANOMALY_REASON_DEGRADED)
            }
            throw e
        }
    }

    // =========================================================================
    // 4. Room Detail & Playable Stream Resolution
    // =========================================================================

    override suspend fun getRoomDetail(roomId: String): Result<LiveRoom> = runCatchingCancellable {
        fetchRoomSnapshot(roomId).room
    }

    override suspend fun resolvePlayableStream(
        roomId: String,
        preferredQualityId: String?,
        preferredLineId: String?
    ): Result<PlayableStream> = runCatchingCancellable {
        val snapshot = fetchRoomSnapshot(roomId)
        if (snapshot.room.status != LiveStatus.LIVE) {
            throw RoomUnavailableException(
                snapshot.room.status,
                "主播当前未开播 (${snapshot.room.streamerName.ifBlank { snapshot.room.roomId }})"
            )
        }
        if (snapshot.tiers.isEmpty()) {
            throw IOException("抖音直播流暂不可用，请重试 (${snapshot.room.streamerName.ifBlank { snapshot.room.roomId }})")
        }

        val qualities = snapshot.tiers.map { it.quality }
        val selectedTier = snapshot.tiers.firstOrNull { it.quality.id == preferredQualityId }
            ?: snapshot.tiers.first()

        val tierCandidates = selectedTier.candidates
        if (tierCandidates.isEmpty()) {
            throw IOException("当前画质暂无可用播放线路 (${selectedTier.quality.name})")
        }

        val lines = tierCandidates.map { it.line }
        val primaryCandidate = tierCandidates.firstOrNull { it.line.id == preferredLineId }
            ?: tierCandidates.first()

        val orderedCandidates = buildList(tierCandidates.size) {
            add(primaryCandidate)
            for (c in tierCandidates) {
                if (c.line.id != primaryCandidate.line.id) {
                    add(c)
                }
            }
        }

        PlayableStream(
            platform = Platform.DOUYIN,
            roomId = snapshot.room.roomId,
            realRoomId = snapshot.room.realRoomId,
            qualities = qualities,
            lines = lines,
            currentQuality = selectedTier.quality,
            currentLine = primaryCandidate.line,
            url = primaryCandidate.url,
            candidateUrls = orderedCandidates,
            headers = PLAYBACK_HEADERS,
            format = primaryCandidate.format,
            expiresAtEpochSec = resolveFutureStreamExpireEpochSec(primaryCandidate.url, clockMs() / 1000L)
        )
    }

    internal data class DouyinQualityTier(
        val quality: StreamQuality,
        val candidates: List<StreamCandidateUrl>,
        val isHevc: Boolean
    )

    internal data class DouyinRoomSnapshot(
        val room: LiveRoom,
        val tiers: List<DouyinQualityTier>
    )

    private data class CachedRoomSnapshot(
        val snapshot: DouyinRoomSnapshot,
        val fetchedAtMs: Long,
        val cookieHash: Int
    )

    private sealed interface NormalizedTarget {
        val cacheKey: String
        data class WebRid(val webRid: String) : NormalizedTarget {
            override val cacheKey: String get() = "web:$webRid"
        }
        data class Reflow(val roomId: String, val secUid: String = "") : NormalizedTarget {
            override val cacheKey: String get() = "reflow:$roomId:$secUid"
        }
    }

    internal suspend fun fetchRoomSnapshot(rawInput: String): DouyinRoomSnapshot {
        val trimmed = rawInput.trim()
        require(trimmed.isNotEmpty()) { "抖音房间号不能为空" }

        val target = resolveNormalizedTarget(trimmed)
        val rawUserCookie = activeUserCookieOrEmpty()
        val cookieHash = rawUserCookie.hashCode()
        val now = clockMs()

        synchronized(snapshotCache) {
            getCachedSnapshotLocked(target.cacheKey, now, cookieHash)?.let { return it }
        }

        return snapshotMutex.withLock {
            val nowLocked = clockMs()
            synchronized(snapshotCache) {
                getCachedSnapshotLocked(target.cacheKey, nowLocked, cookieHash)?.let { return@withLock it }
            }

            val fresh = when (target) {
                is NormalizedTarget.WebRid -> fetchSnapshotByWebRid(target.webRid, rawUserCookie)
                is NormalizedTarget.Reflow -> fetchSnapshotByReflowAndUpgrade(target.roomId, target.secUid, rawUserCookie)
            }

            val storedAt = clockMs()
            if (fresh.room.status != LiveStatus.LIVE || fresh.tiers.isNotEmpty()) {
                synchronized(snapshotCache) {
                    evictExpiredSnapshotsLocked(storedAt)
                    val entry = CachedRoomSnapshot(fresh, storedAt, cookieHash)
                    snapshotCache[target.cacheKey] = entry
                    if (fresh.room.roomId.isNotEmpty()) {
                        snapshotCache["web:${fresh.room.roomId}"] = entry
                    }
                    if (fresh.room.realRoomId.isNotEmpty()) {
                        snapshotCache["reflow:${fresh.room.realRoomId}:"] = entry
                    }
                    while (snapshotCache.size > MAX_CACHED_SNAPSHOTS) {
                        val eldest = snapshotCache.keys.firstOrNull() ?: break
                        snapshotCache.remove(eldest)
                    }
                }
            }
            fresh
        }
    }

    private fun getCachedSnapshotLocked(key: String, nowMs: Long, cookieHash: Int): DouyinRoomSnapshot? {
        val entry = snapshotCache[key] ?: return null
        if (entry.cookieHash != cookieHash || (nowMs - entry.fetchedAtMs) !in 0L..SNAPSHOT_CACHE_TTL_MS) {
            snapshotCache.remove(key)
            return null
        }
        return entry.snapshot
    }

    private fun evictExpiredSnapshotsLocked(nowMs: Long) {
        val iter = snapshotCache.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            if ((nowMs - e.value.fetchedAtMs) !in 0L..SNAPSHOT_CACHE_TTL_MS) {
                iter.remove()
            }
        }
    }

    private suspend fun resolveNormalizedTarget(rawInput: String): NormalizedTarget {
        val trimmed = rawInput.trim()

        // 1. Short-link token ("v.douyin.com:<shortCode>")
        if (trimmed.startsWith("v.douyin.com:", ignoreCase = true)) {
            val shortCode = trimmed.substringAfter(':').trim().trim('/')
            require(shortCode.isNotEmpty()) { "抖音短链代码为空" }
            return resolveShareUrlToTarget("https://v.douyin.com/$shortCode/")
        }

        // 2. Pre-parsed reflow token ("reflow:<roomId>:<secUid>")
        if (trimmed.startsWith("reflow:", ignoreCase = true)) {
            val rest = trimmed.substringAfter(':')
            val roomId = rest.substringBefore(':').trim()
            val secUid = rest.substringAfter(':', "").trim()
            require(roomId.isNotEmpty()) { "抖音回流链接缺少 room_id" }
            return NormalizedTarget.Reflow(roomId = roomId, secUid = secUid)
        }

        // 3. Raw pasted share text or full URLs
        RoomInputParser.parseUrlOrPrefixed(trimmed)
            ?.takeIf { it.platform == Platform.DOUYIN && !it.roomId.equals(trimmed, ignoreCase = true) }
            ?.let { parsed ->
                return resolveNormalizedTarget(parsed.roomId)
            }

        HTTP_URL_EXTRACT_REGEX.find(trimmed)?.value?.let { extractedUrl ->
            return resolveShareUrlToTarget(extractedUrl)
        }

        // 4. Bare numeric ID: <= 16 digits = permanent web_rid; > 16 digits = 19-digit session room_id
        val cleanId = trimmed.removePrefix("+").trim()
        if (cleanId.all(Char::isDigit)) {
            return if (cleanId.length > 16) {
                NormalizedTarget.Reflow(roomId = cleanId)
            } else {
                NormalizedTarget.WebRid(webRid = cleanId)
            }
        }

        return NormalizedTarget.WebRid(webRid = cleanId)
    }

    private suspend fun resolveShareUrlToTarget(shareUrl: String): NormalizedTarget = withContext(Dispatchers.IO) {
        var currentUrl = shareUrl.toHttpUrlOrNull()
            ?: throw IOException("无效的抖音分享链接: $shareUrl")
        var hops = 0
        var lastBody = ""

        while (hops < MAX_SHARE_REDIRECT_HOPS) {
            // Check if current URL already reveals web_rid or reflow room_id
            extractTargetFromKnownUrl(currentUrl.toString())?.let { return@withContext it }

            val req = Request.Builder()
                .url(currentUrl)
                .get()
                .header("User-Agent", DouyinCrypto.DOUYIN_USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .build()

            val nextLoc: String? = noRedirectClient.newCall(req).useCancellable { resp ->
                if (resp.code in 300..399) {
                    resp.header("Location")
                } else {
                    lastBody = resp.body.readUtf8Limited(1_536 * 1024, "抖音分享页")
                    null
                }
            }

            if (nextLoc.isNullOrBlank()) break
            val resolvedNext = currentUrl.resolve(nextLoc.trim()) ?: break
            currentUrl = resolvedNext
            hops++
        }

        extractTargetFromKnownUrl(currentUrl.toString())?.let { return@withContext it }
        WEB_RID_IN_HTML_REGEX.find(lastBody)?.groupValues?.getOrNull(1)?.takeIf { it.isNotEmpty() }?.let {
            return@withContext NormalizedTarget.WebRid(it)
        }
        ROOM_ID_IN_HTML_REGEX.find(lastBody)?.groupValues?.getOrNull(1)?.takeIf { it.isNotEmpty() }?.let {
            return@withContext NormalizedTarget.Reflow(roomId = it)
        }
        throw IOException("无法从抖音分享链接解析直播间号: $shareUrl")
    }

    private fun extractTargetFromKnownUrl(urlStr: String): NormalizedTarget? {
        val parsed = RoomInputParser.parseUrlOrPrefixed(urlStr)
        if (parsed != null && parsed.platform == Platform.DOUYIN && !parsed.roomId.startsWith("v.douyin.com:")) {
            if (parsed.roomId.startsWith("reflow:")) {
                val rest = parsed.roomId.substringAfter(':')
                return NormalizedTarget.Reflow(
                    roomId = rest.substringBefore(':'),
                    secUid = rest.substringAfter(':', "")
                )
            }
            return if (parsed.roomId.length > 16 && parsed.roomId.all(Char::isDigit)) {
                val secUid = urlStr.toHttpUrlOrNull()?.queryParameter("sec_user_id").orEmpty()
                NormalizedTarget.Reflow(roomId = parsed.roomId, secUid = secUid)
            } else {
                NormalizedTarget.WebRid(webRid = parsed.roomId)
            }
        }
        val httpUrl = urlStr.toHttpUrlOrNull() ?: return null
        val qWebRid = httpUrl.queryParameter("web_rid")?.trim().orEmpty()
        if (qWebRid.isNotEmpty() && qWebRid.all(Char::isDigit)) {
            return NormalizedTarget.WebRid(qWebRid)
        }
        val qRoomId = httpUrl.queryParameter("room_id")?.trim().orEmpty()
        if (qRoomId.length >= 10 && qRoomId.all(Char::isDigit)) {
            val secUid = httpUrl.queryParameter("sec_user_id").orEmpty()
            return NormalizedTarget.Reflow(roomId = qRoomId, secUid = secUid)
        }
        return null
    }

    /**
     * Resolves a permanent `web_rid` via `/webcast/room/web/enter/` (with automatic guest retry if
     * logged-in cookie hits risk control, and zero-cookie H5 `reflow/info` fallback on login wall).
     */
    private suspend fun fetchSnapshotByWebRid(
        webRid: String,
        rawUserCookie: String
    ): DouyinRoomSnapshot {
        val hasUserAuth = DouyinCookieHelper.hasAuthenticatedToken(rawUserCookie)
        val primaryCookie = DouyinCookieHelper.buildEffectiveCookieHeader(
            httpClient = httpClient,
            rawUserCookie = rawUserCookie,
            clockMs = clockMs
        )

        var enterJson: JsonObject? = try {
            requestWebEnterJson(webRid, primaryCookie)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            if (!hasUserAuth) throw e
            null
        }

        var anomalyReported = false
        // If authenticated cookie triggered risk control / empty response, retry cleanly as guest
        if (hasUserAuth && !isUsableWebEnterResponse(enterJson)) {
            anomalyReported = true
            authStore?.notifyAuthAnomaly(Platform.DOUYIN, rawUserCookie, AUTH_ANOMALY_REASON_DEGRADED)
            val guestCookie = DouyinCookieHelper.buildEffectiveCookieHeader(
                httpClient = httpClient,
                rawUserCookie = null,
                clockMs = clockMs
            )
            enterJson = requestWebEnterJson(webRid, guestCookie)
        }

        val root = enterJson ?: throw IOException("获取抖音直播间详情失败 ($webRid)")
        val rootStatusCode = parseJsonInt(root["status_code"], 0)
        if (rootStatusCode != 0) {
            val statusMsg = firstNonBlank(
                parseJsonString(root["status_msg"]),
                parseJsonString((root["data"] as? JsonObject)?.get("prompts"))
            )
            throw IOException(statusMsg.ifBlank { "抖音直播间接口返回错误 (status_code=$rootStatusCode)" })
        }
        val dataObj = root["data"] as? JsonObject
            ?: throw IOException("抖音直播间接口缺少 data 字段 ($webRid)")

        val roomsArray = dataObj["data"] as? JsonArray
        val firstRoomObj = roomsArray?.firstOrNull() as? JsonObject
        val userObj = dataObj["user"] as? JsonObject
        val enterMode = parseJsonInt(dataObj["enter_mode"], 0)
        val secUid = firstNonBlank(
            parseJsonString(userObj?.get("sec_uid")),
            parseJsonString((firstRoomObj?.get("owner") as? JsonObject)?.get("sec_uid"))
        )

        if (hasUserAuth && !anomalyReported && enterMode == 1) {
            anomalyReported = true
            authStore?.notifyAuthAnomaly(Platform.DOUYIN, rawUserCookie, AUTH_ANOMALY_REASON_DEGRADED)
        }

        // Login wall (enter_mode == 1 or empty data.data with valid user.sec_uid) -> zero-cookie H5 Reflow bypass!
        if ((enterMode == 1 || firstRoomObj == null) && secUid.isNotEmpty()) {
            val reflowSnap = runCatchingCancellable {
                fetchReflowSnapshot(roomId = "2", secUid = secUid, fallbackWebRid = webRid)
            }.getOrNull()
            if (reflowSnap != null) {
                return reflowSnap
            }
        }

        if (firstRoomObj != null) {
            val parsed = parseRoomObjectToSnapshot(
                roomObj = firstRoomObj,
                fallbackUserObj = userObj,
                explicitWebRid = webRid
            )
            // If room is marked LIVE on web/enter yet stream tiers were withheld, try H5 Reflow fallback
            val hasReflowLookupKey = secUid.isNotEmpty() ||
                (parsed.room.realRoomId.length > 16 && parsed.room.realRoomId.all(Char::isDigit))
            if (parsed.room.status == LiveStatus.LIVE && parsed.tiers.isEmpty() && hasReflowLookupKey) {
                val reflowRoomId = parsed.room.realRoomId.takeIf { it.length > 16 } ?: "2"
                val reflowSnap = runCatchingCancellable {
                    fetchReflowSnapshot(roomId = reflowRoomId, secUid = secUid, fallbackWebRid = webRid)
                }.getOrNull()
                if (reflowSnap != null && reflowSnap.tiers.isNotEmpty()) {
                    return reflowSnap
                }
            }
            return parsed
        }

        // Offline streamer profile fallback when data.data is empty
        if (userObj != null) {
            val streamerName = parseJsonString(userObj["nickname"]).ifBlank { "抖音主播 $webRid" }
            val avatar = extractFirstImageUrl(userObj["avatar_thumb"])
            return DouyinRoomSnapshot(
                room = LiveRoom(
                    platform = Platform.DOUYIN,
                    roomId = webRid,
                    realRoomId = webRid,
                    title = "$streamerName 的直播间",
                    coverUrl = avatar,
                    streamerName = streamerName,
                    streamerAvatar = avatar,
                    status = LiveStatus.OFFLINE,
                    extraData = if (secUid.isNotEmpty()) mapOf("sec_uid" to secUid) else emptyMap()
                ),
                tiers = emptyList()
            )
        }

        throw IOException("未找到该抖音直播间 ($webRid)")
    }

    /**
     * Resolves a 19-digit session `room_id` or `reflow:<roomId>:<secUid>` via zero-cookie H5
     * `reflow/info`, upgrading `LiveRoom.roomId` to permanent `owner.web_rid` and re-checking
     * `web/enter` if the old 19-digit session has ended (`status != 2`).
     */
    private suspend fun fetchSnapshotByReflowAndUpgrade(
        roomId: String,
        secUid: String,
        rawUserCookie: String
    ): DouyinRoomSnapshot {
        val reflowSnap = fetchReflowSnapshot(
            roomId = roomId,
            secUid = secUid,
            fallbackWebRid = ""
        )
        val permanentWebRid = reflowSnap.room.roomId
        // If old ephemeral 19-digit room_id ended, check permanent web_rid in case a new session started!
        if (reflowSnap.room.status != LiveStatus.LIVE &&
            permanentWebRid.isNotEmpty() &&
            permanentWebRid != roomId &&
            permanentWebRid.length <= 16
        ) {
            val refreshed = runCatchingCancellable {
                fetchSnapshotByWebRid(permanentWebRid, rawUserCookie)
            }.getOrNull()
            if (refreshed != null) {
                return refreshed
            }
        }
        return reflowSnap
    }

    /**
     * Zero-cookie, zero-`a_bogus` H5 Reflow endpoint (`https://webcast.amemv.com/webcast/room/reflow/info/`).
     */
    internal suspend fun fetchReflowSnapshot(
        roomId: String,
        secUid: String = "",
        fallbackWebRid: String = ""
    ): DouyinRoomSnapshot {
        val effectiveRoomId = roomId.ifBlank { "2" }
        val params = linkedMapOf(
            "type_id" to "0",
            "live_id" to "1",
            "room_id" to effectiveRoomId,
            "sec_user_id" to secUid,
            "version_code" to "99.99.99",
            "app_id" to "1128",
            "verifyFp" to ""
        )
        val url = "$URL_H5_REFLOW_INFO?${DouyinCrypto.encodeQueryParams(params)}"
        val body = httpGetText(
            url = url,
            referer = "https://webcast.amemv.com/",
            cookieHeader = "" // Intentionally zero-cookie!
        )
        if (body.isBlank()) {
            throw IOException("抖音 H5 Reflow 接口返回空响应 ($effectiveRoomId)")
        }
        val root = jsonParser.parseToJsonElement(body).jsonObject
        val reflowStatusCode = parseJsonInt(root["status_code"], 0)
        if (reflowStatusCode != 0) {
            val statusMsg = firstNonBlank(
                parseJsonString(root["status_msg"]),
                parseJsonString((root["data"] as? JsonObject)?.get("prompts"))
            )
            throw IOException(statusMsg.ifBlank { "抖音 H5 Reflow 接口返回错误 (status_code=$reflowStatusCode)" })
        }
        val dataObj = root["data"] as? JsonObject
            ?: throw IOException("抖音 H5 Reflow 响应缺少 data 字段 ($effectiveRoomId)")
        val roomObj = dataObj["room"] as? JsonObject
            ?: throw IOException("未找到该抖音直播间 ($effectiveRoomId)")
        return parseRoomObjectToSnapshot(
            roomObj = roomObj,
            fallbackUserObj = dataObj["user"] as? JsonObject,
            explicitWebRid = fallbackWebRid
        )
    }

    private suspend fun requestWebEnterJson(webRid: String, cookieHeader: String): JsonObject {
        val params = linkedMapOf(
            "aid" to "6383",
            "app_name" to "douyin_web",
            "live_id" to "1",
            "device_platform" to "web",
            "language" to "zh-CN",
            "enter_from" to "web_live",
            "cookie_enabled" to "true",
            "screen_width" to "1920",
            "screen_height" to "1080",
            "browser_language" to "zh-CN",
            "browser_platform" to "Win32",
            "browser_name" to "Edge",
            "browser_version" to "125.0.0.0",
            "web_rid" to webRid,
            "is_need_double_stream" to "false",
            "msToken" to DouyinCrypto.generateMsToken()
        )
        val signedUrl = DouyinCrypto.buildSignedUrl(
            baseUrl = URL_ROOM_WEB_ENTER,
            params = params,
            profile = DouyinCrypto.AbogusHostProfile.LIVE_DEFAULT,
            nowMs = clockMs()
        )
        val body = httpGetText(
            url = signedUrl,
            referer = "https://live.douyin.com/$webRid",
            cookieHeader = cookieHeader
        )
        if (body.isBlank()) {
            throw IOException("抖音 room/web/enter 返回空响应 ($webRid)")
        }
        return jsonParser.parseToJsonElement(body).jsonObject
    }

    private fun isUsableWebEnterResponse(root: JsonObject?): Boolean {
        if (root == null) return false
        val sc = parseJsonInt(root["status_code"], -1)
        if (sc != 0) return false
        val dataObj = root["data"] as? JsonObject ?: return false
        val rooms = dataObj["data"] as? JsonArray
        val user = dataObj["user"] as? JsonObject
        return !rooms.isNullOrEmpty() || user != null
    }

    private suspend fun buildLiveCookieHeader(): String {
        val rawUserCookie = activeUserCookieOrEmpty()
        return DouyinCookieHelper.buildEffectiveCookieHeader(
            httpClient = httpClient,
            rawUserCookie = rawUserCookie,
            clockMs = clockMs
        )
    }

    private suspend fun fetchLiveHomeHtml(initialCookie: String): String = withContext(Dispatchers.IO) {
        val jar = DouyinCookieHelper.parseCookieMap(initialCookie)
        val req1Builder = Request.Builder()
            .url(URL_LIVE_HOME)
            .get()
            .header("User-Agent", DouyinCrypto.DOUYIN_USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        val ck1 = DouyinCookieHelper.formatCookieMap(jar)
        if (ck1.isNotEmpty()) req1Builder.header("Cookie", ck1)

        val firstHtml = httpClient.newCall(req1Builder.build()).useCancellable { resp ->
            DouyinCookieHelper.absorbResponseChainIntoMap(resp, jar)
            resp.body.readUtf8Limited(MAX_HTML_RESPONSE_BYTES, "抖音页面")
        }

        // Solve __ac_nonce challenge if live.douyin.com returned the compact challenge shell
        val nonce = jar["__ac_nonce"].orEmpty()
        if (firstHtml.length < 20_000 && nonce.isNotEmpty() && !firstHtml.contains("categoryData")) {
            val sig = DouyinCrypto.generateAcSignature(
                siteHost = "live.douyin.com",
                acNonce = nonce,
                ua = DouyinCrypto.DOUYIN_USER_AGENT,
                epochSec = clockMs() / 1_000L
            )
            jar["__ac_signature"] = sig
            jar["__ac_referer"] = "__ac_blank"
            val req2 = Request.Builder()
                .url(URL_LIVE_HOME)
                .get()
                .header("User-Agent", DouyinCrypto.DOUYIN_USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Cookie", DouyinCookieHelper.formatCookieMap(jar))
                .build()
            return@withContext httpClient.newCall(req2).useCancellable { resp ->
                resp.body.readUtf8Limited(MAX_HTML_RESPONSE_BYTES, "抖音页面")
            }
        }
        firstHtml
    }

    private suspend fun httpGetText(
        url: String,
        referer: String,
        cookieHeader: String
    ): String = withContext(Dispatchers.IO) {
        val builder = Request.Builder()
            .url(url)
            .get()
            .header("User-Agent", DouyinCrypto.DOUYIN_USER_AGENT)
            .header("Referer", referer)
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")

        if (cookieHeader.isNotEmpty()) {
            builder.header("Cookie", cookieHeader)
        }

        httpClient.newCall(builder.build()).useCancellable { resp ->
            if (!resp.isSuccessful) {
                throw IOException("抖音接口请求失败 (HTTP ${resp.code})")
            }
            resp.body.readUtf8Limited(MAX_API_RESPONSE_BYTES, "抖音响应")
        }
    }

    companion object {
        const val URL_LIVE_HOME = "https://live.douyin.com/"
        const val URL_PARTITION_ROOMS_V2 = "https://live.douyin.com/webcast/web/partition/detail/room/v2/"
        const val URL_WEBCAST_FEED = "https://live.douyin.com/webcast/feed/"
        const val URL_ROOM_WEB_ENTER = "https://live.douyin.com/webcast/room/web/enter/"
        const val URL_H5_REFLOW_INFO = "https://webcast.amemv.com/webcast/room/reflow/info/"
        const val URL_WWW_LIVE_SEARCH = "https://www.douyin.com/aweme/v1/web/live/search/"

        const val SEARCH_LOGIN_REQUIRED_MESSAGE =
            "抖音关键词搜索需登录账号，请在「我的 → 抖音直播」扫码或网页登录（可直接输入房间号或粘贴分享链接直达）"
        internal const val AUTH_ANOMALY_REASON_DEGRADED = "douyin_auth_degraded"

        private class SearchLoginRequiredException(message: String) : IOException(message)

        private const val CATEGORIES_TTL_MS = 30 * 60 * 1_000L
        private const val SNAPSHOT_CACHE_TTL_MS = 3_500L
        internal const val OPTIONAL_FALLBACK_TIMEOUT_MS = 1_500L
        private const val MAX_CACHED_SNAPSHOTS = 24
        private const val PARTITION_PAGE_SIZE = 15
        private const val SEARCH_PAGE_SIZE = 10
        private const val MAX_SHARE_REDIRECT_HOPS = 6
        private const val MAX_API_RESPONSE_BYTES = 4 * 1024 * 1024
        private const val MAX_HTML_RESPONSE_BYTES = 6 * 1024 * 1024

        val PLAYBACK_HEADERS: Map<String, String> = mapOf(
            "User-Agent" to DouyinCrypto.DOUYIN_USER_AGENT,
            "Referer" to URL_LIVE_HOME
        )

        val LINE_MAIN_FLV = StreamLine(id = "main_flv", name = "主线路 FLV")
        val LINE_BACKUP_FLV = StreamLine(id = "backup_flv", name = "备用线路 FLV")
        val LINE_MAIN_HLS = StreamLine(id = "main_hls", name = "主线路 HLS")
        val LINE_BACKUP_HLS = StreamLine(id = "backup_hls", name = "备用线路 HLS")

        private val PURE_NUMERIC_ROOM_REGEX = Regex("""^\+?\d{6,22}$""")
        private val HTTP_URL_EXTRACT_REGEX = Regex("""https?://[^\s"'<>]+""", RegexOption.IGNORE_CASE)
        private val WEB_RID_IN_HTML_REGEX = Regex("""webRid\\?":\\?"(\d{5,20})\\?"""")
        private val ROOM_ID_IN_HTML_REGEX = Regex("""roomId\\?":\\?"(\d{15,22})\\?"""")

        private val KNOWN_TIER_SUFFIXES = setOf(
            "or4", "origin", "uhd", "hd", "sd", "ld", "md", "ao"
        )

        private data class QualityMetaDefault(
            val displayName: String,
            val level: Int
        )

        private val DEFAULT_SDK_KEY_META = mapOf(
            "origin" to QualityMetaDefault("原画", 5),
            "uhd" to QualityMetaDefault("蓝光", 4),
            "hd" to QualityMetaDefault("超清", 3),
            "sd" to QualityMetaDefault("高清", 2),
            "ld" to QualityMetaDefault("标清", 1),
            "md" to QualityMetaDefault("流畅", 0)
        )

        private val LEGACY_PULL_KEY_META = listOf(
            Triple("FULL_HD1", "origin", QualityMetaDefault("原画", 5)),
            Triple("HD1", "hd", QualityMetaDefault("超清", 3)),
            Triple("SD1", "sd", QualityMetaDefault("高清", 2)),
            Triple("SD2", "ld", QualityMetaDefault("标清", 1))
        )

        private val jsonParser get() = FlexJson.parser

        internal fun isDirectRoomQuery(keyword: String): Boolean {
            val trimmed = keyword.trim()
            if (trimmed.isEmpty()) return false
            if (PURE_NUMERIC_ROOM_REGEX.matches(trimmed)) return true
            if (trimmed.startsWith("v.douyin.com:", ignoreCase = true)) return true
            if (trimmed.startsWith("reflow:", ignoreCase = true)) return true
            if (RoomInputParser.parseUrlOrPrefixed(trimmed)?.platform == Platform.DOUYIN) return true
            val lower = trimmed.lowercase(Locale.ROOT)
            return ("douyin.com" in lower || "iesdouyin.com" in lower || "amemv.com" in lower) &&
                HTTP_URL_EXTRACT_REGEX.containsMatchIn(trimmed)
        }

        /**
         * Parses `expire=` query parameter supporting BOTH base-10 decimal Unix timestamps
         * (10-digit sec or 13-digit ms, e.g. `1797911659`) and 8-char base-16 hex timestamps (e.g. `6b29f60d` or `67591234`).
         */
        internal fun parseStreamExpireEpochSec(url: String): Long? {
            val httpUrl = url.trim().toHttpUrlOrNull() ?: return null
            val raw = (httpUrl.queryParameter("expire")
                ?: httpUrl.queryParameter("wsTime")
                ?: httpUrl.queryParameter("txTime"))
                ?.trim()
                ?.removePrefix("0x")
                ?.removePrefix("0X")
                .orEmpty()
            if (raw.isEmpty() || raw.length > 16) return null
            val rawParsed = when {
                raw.length == 8 -> raw.toLongOrNull(16)
                raw.length == 13 && raw.all(Char::isDigit) -> raw.toLongOrNull(10)?.div(1000L)
                raw.all(Char::isDigit) -> raw.toLongOrNull(10)
                else -> raw.toLongOrNull(16)
            } ?: return null
            return rawParsed.takeIf { it in 1_000_000_001L..4_500_000_000L }
        }

        /**
         * Filters parsed CDN timestamp strictly to a future expiry window `[nowEpochSec + 60s, nowEpochSec + 30d]`,
         * discarding Wangsu `wsTime` issue-time stamps (`~= nowEpochSec`) or clock-skewed past timestamps.
         */
        internal fun resolveFutureStreamExpireEpochSec(
            url: String,
            nowEpochSec: Long = System.currentTimeMillis() / 1000L
        ): Long? {
            val parsed = parseStreamExpireEpochSec(url) ?: return null
            return parsed.takeIf { it in (nowEpochSec + 60L)..(nowEpochSec + 30L * 86_400L) }
        }

        private val HEVC_FLV_URL_TOKEN_REGEX = Regex(
            """(?:[/_.-](?:h265|hevc|265)(?:[/_.-]|\.flv)|[?&](?:vcodec|codec)=(?:h265|hevc|265)\b)""",
            RegexOption.IGNORE_CASE
        )

        internal fun isLikelyHevcFlvUrl(url: String): Boolean =
            url.isNotEmpty() && HEVC_FLV_URL_TOKEN_REGEX.containsMatchIn(url)

        internal fun normalizeHttpsStreamUrl(rawUrl: String?): String {
            val trimmed = rawUrl?.trim().orEmpty()
            if (trimmed.isEmpty()) return ""
            // Reject post-stream replay padding URLs
            if (trimmed.contains("rtm_expr_tag=reflow_room_info", ignoreCase = true)) return ""
            return when {
                trimmed.startsWith("https://", ignoreCase = true) -> trimmed
                trimmed.startsWith("http://", ignoreCase = true) -> "https://" + trimmed.substring(7)
                trimmed.startsWith("//") -> "https:$trimmed"
                else -> ""
            }
        }

        internal fun normalizeHttpsImageUrl(rawUrl: String?): String =
            LiveTextUtils.enforceHttps(rawUrl.orEmpty())

        /**
         * Extracts the underlying CDN tier suffix (`or4`, `uhd`, `hd`, `sd`, `ld`, `md`) from
         * `unique_id` query parameter (or URL path stem) to deduplicate guest-mode fake-origin aliases.
         */
        internal fun extractStreamTierSignature(flvUrl: String, hlsUrl: String): String {
            val probe = flvUrl.ifEmpty { hlsUrl }
            if (probe.isEmpty()) return ""
            val httpUrl = probe.toHttpUrlOrNull() ?: return probe
            val uniqueId = httpUrl.queryParameter("unique_id")?.trim().orEmpty()
            if (uniqueId.isNotEmpty()) {
                val tail = uniqueId.substringAfterLast('_', uniqueId).lowercase(Locale.ROOT)
                return tail
            }
            val cleanPath = httpUrl.encodedPath
                .removeSuffix("/index.m3u8")
                .removeSuffix("/playlist.m3u8")
                .removeSuffix(".flv")
                .removeSuffix(".m3u8")
            val lastSeg = cleanPath.substringAfterLast('/')
            if ('_' in lastSeg) {
                val suffix = lastSeg.substringAfterLast('_').lowercase(Locale.ROOT)
                if (suffix in KNOWN_TIER_SUFFIXES) return suffix
            }
            return lastSeg.lowercase(Locale.ROOT)
        }

        internal fun isHevcCodecToken(rawCodec: String): Boolean {
            val c = rawCodec.trim().lowercase(Locale.ROOT)
            if (c.isEmpty()) return false
            return "265" in c || "hevc" in c || "hvc1" in c || "hev1" in c
        }

        /**
         * Parses `stream_url` (`live_core_sdk_data.pull_data` with fallback to legacy `flv_pull_url` &
         * `hls_pull_url_map`), deduplicating guest fake-origin aliases ascending by `level`, and
         * enforcing the Media3 1.11.1 codec guard:
         * - HEVC (`h265`/`265`/`hevc`): ONLY `.m3u8` (`StreamFormat.HLS`) candidates emitted!
         * - AVC (`h264`/`264`/`""`): `主线路 FLV`, `备用线路 FLV`, `主线路 HLS`, `备用线路 HLS` emitted!
         */
        internal fun parseStreamQualitiesAndCandidates(streamUrlObj: JsonObject?): List<DouyinQualityTier> {
            if (streamUrlObj == null) return emptyList()

            val pullDataObj = ((streamUrlObj["live_core_sdk_data"] as? JsonObject)
                ?.get("pull_data") as? JsonObject)
            val sdkTiers = parsePullDataTiers(pullDataObj)
            if (sdkTiers.isNotEmpty()) return sdkTiers

            return parseLegacyPullUrlTiers(streamUrlObj)
        }

        private data class RawParsedTier(
            val sdkKey: String,
            val displayName: String,
            val level: Int,
            val bitrate: Int,
            val isHevc: Boolean,
            val mainFlv: String,
            val backupFlv: String,
            val mainHls: String,
            val backupHls: String,
            val tierSignature: String,
            val resolution: Pair<Int, Int>? = null,
            val frameRate: Double = 0.0,
            val codecs: String? = null
        )

        // Only use the SDK parameters of this particular key. A room's source dimensions
        // also appear beside the renditions and say nothing about a transcoded tier.
        private fun sdkResolution(params: JsonObject?): Pair<Int, Int>? {
            if (params == null) return null
            val width = parseJsonInt(params["width"], 0)
            val height = parseJsonInt(params["height"], 0)
            if (width in 1..16384 && height in 1..16384) return width to height
            val text = parseJsonString(params["resolution"])
            val separator = text.indexOf('x', ignoreCase = true)
            if (separator < 1) return null
            val w = text.substring(0, separator).trim().toIntOrNull() ?: return null
            val h = text.substring(separator + 1).trim().toIntOrNull() ?: return null
            return if (w in 1..16384 && h in 1..16384) w to h else null
        }

        private fun parsePullDataTiers(pullDataObj: JsonObject?): List<DouyinQualityTier> {
            if (pullDataObj == null) return emptyList()
            val streamDataRaw = parseJsonString(pullDataObj["stream_data"])
            if (!streamDataRaw.startsWith("{")) return emptyList()
            val streamDataObj = runCatching {
                jsonParser.parseToJsonElement(streamDataRaw).jsonObject["data"] as? JsonObject
            }.getOrNull() ?: return emptyList()

            data class OptionQualityMeta(
                val sdkKey: String,
                val name: String,
                val level: Int,
                val vCodec: String
            )

            val metaByKey = LinkedHashMap<String, OptionQualityMeta>()
            val qualitiesArr = ((pullDataObj["options"] as? JsonObject)?.get("qualities") as? JsonArray)
            if (qualitiesArr != null) {
                for (elem in qualitiesArr) {
                    val qObj = elem as? JsonObject ?: continue
                    val sdkKey = parseJsonString(qObj["sdk_key"]).trim()
                    if (sdkKey.isEmpty() || sdkKey.equals("ao", ignoreCase = true)) continue
                    val def = DEFAULT_SDK_KEY_META[sdkKey.lowercase(Locale.ROOT)]
                    val name = parseJsonString(qObj["name"]).ifBlank { def?.displayName ?: sdkKey }
                    val level = parseJsonInt(qObj["level"], def?.level ?: 0)
                    val vCodec = parseJsonString(qObj["v_codec"])
                    metaByKey[sdkKey] = OptionQualityMeta(sdkKey, name, level, vCodec)
                }
            }

            // Include any standard video tiers in stream_data.data even if options.qualities omitted them
            for ((sdkKey, _) in streamDataObj) {
                if (sdkKey.equals("ao", ignoreCase = true) || metaByKey.containsKey(sdkKey)) continue
                val def = DEFAULT_SDK_KEY_META[sdkKey.lowercase(Locale.ROOT)] ?: continue
                metaByKey[sdkKey] = OptionQualityMeta(sdkKey, def.displayName, def.level, "")
            }

            val rawTiers = ArrayList<RawParsedTier>(metaByKey.size)
            for ((sdkKey, meta) in metaByKey) {
                val tierNode = streamDataObj[sdkKey] as? JsonObject ?: continue
                val mainNode = tierNode["main"] as? JsonObject
                val backupNode = tierNode["backup"] as? JsonObject

                val mainFlv = normalizeHttpsStreamUrl(parseJsonString(mainNode?.get("flv")))
                val mainHls = normalizeHttpsStreamUrl(parseJsonString(mainNode?.get("hls")))
                val backupFlv = normalizeHttpsStreamUrl(parseJsonString(backupNode?.get("flv")))
                val backupHls = normalizeHttpsStreamUrl(parseJsonString(backupNode?.get("hls")))

                if (mainFlv.isEmpty() && mainHls.isEmpty() && backupFlv.isEmpty() && backupHls.isEmpty()) {
                    continue
                }

                val sdkParamsObj = parseSdkParamsObject(mainNode?.get("sdk_params"))
                    ?: parseSdkParamsObject(backupNode?.get("sdk_params"))
                val bitrate = parseJsonInt(sdkParamsObj?.get("vbitrate"), 0)
                val sdkCodec = firstNonBlank(
                    parseJsonString(sdkParamsObj?.get("VCodec")),
                    parseJsonString(sdkParamsObj?.get("v_codec")),
                    parseJsonString(sdkParamsObj?.get("vcodec")),
                    meta.vCodec
                )
                val isHevc = isHevcCodecToken(sdkCodec) ||
                    (sdkCodec.isBlank() && isLikelyHevcFlvUrl(mainFlv.ifEmpty { backupFlv }))
                val signature = extractStreamTierSignature(
                    flvUrl = mainFlv.ifEmpty { backupFlv },
                    hlsUrl = mainHls.ifEmpty { backupHls }
                )

                rawTiers.add(
                    RawParsedTier(
                        sdkKey = sdkKey,
                        displayName = meta.name,
                        level = meta.level,
                        bitrate = bitrate,
                        isHevc = isHevc,
                        mainFlv = mainFlv,
                        backupFlv = backupFlv,
                        mainHls = mainHls,
                        backupHls = backupHls,
                        tierSignature = signature,
                        resolution = sdkResolution(sdkParamsObj),
                        frameRate = parseJsonString(sdkParamsObj?.get("fps")).toDoubleOrNull()
                            ?.takeIf { it in 1.0..240.0 } ?: 0.0,
                        codecs = when (sdkCodec.lowercase(Locale.ROOT)) {
                            "264", "h264", "h.264", "avc", "avc1", "avc3" -> "avc"
                            "265", "h265", "h.265", "hevc", "hvc1", "hev1" -> "hevc"
                            else -> null
                        }
                    )
                )
            }

            if (rawTiers.isEmpty()) return emptyList()

            // Deduplicate guest fake-origin aliases ASCENDING by level (`1..5`)
            val sortedAscending = rawTiers.sortedBy { it.level }
            val seenSignatures = HashSet<String>(sortedAscending.size)
            val deduplicated = ArrayList<DouyinQualityTier>(sortedAscending.size)

            for (tier in sortedAscending) {
                val candidates = buildCodecGuardedCandidates(
                    isHevc = tier.isHevc,
                    mainFlv = tier.mainFlv,
                    backupFlv = tier.backupFlv,
                    mainHls = tier.mainHls,
                    backupHls = tier.backupHls
                )
                if (candidates.isEmpty()) continue

                if (tier.tierSignature.isNotEmpty() && !seenSignatures.add(tier.tierSignature)) {
                    // Higher level shares identical unique_id suffix with an existing lower level -> drop fake alias!
                    continue
                }

                deduplicated.add(
                    DouyinQualityTier(
                        quality = StreamQuality(
                            id = tier.sdkKey,
                            name = tier.displayName,
                            // Douyin vbitrate is in bits/s. StreamQuality and its consumers use kbit/s.
                            bitrate = tier.bitrate.coerceAtLeast(0) / 1_000,
                            sortOrder = tier.level,
                            width = tier.resolution?.first ?: 0,
                            height = tier.resolution?.second ?: 0,
                            frameRate = tier.frameRate,
                            codecs = tier.codecs
                        ),
                        candidates = candidates,
                        isHevc = tier.isHevc
                    )
                )
            }

            // Return sorted highest quality first (`原画` -> `蓝光` -> `超清` -> `高清` -> `标清`)
            return deduplicated.sortedWith(
                compareByDescending<DouyinQualityTier> { it.quality.sortOrder }
                    .thenByDescending { it.quality.bitrate }
            )
        }

        private fun parseLegacyPullUrlTiers(streamUrlObj: JsonObject): List<DouyinQualityTier> {
            val flvMap = streamUrlObj["flv_pull_url"] as? JsonObject
            val hlsMap = streamUrlObj["hls_pull_url_map"] as? JsonObject
            if (flvMap == null && hlsMap == null) return emptyList()

            val rawTiers = ArrayList<RawParsedTier>(4)
            for ((legacyKey, sdkKey, def) in LEGACY_PULL_KEY_META) {
                val flv = normalizeHttpsStreamUrl(parseJsonString(flvMap?.get(legacyKey)))
                val hls = normalizeHttpsStreamUrl(parseJsonString(hlsMap?.get(legacyKey)))
                if (flv.isEmpty() && hls.isEmpty()) continue
                val legacyIsHevc = isLikelyHevcFlvUrl(flv)
                val sig = extractStreamTierSignature(flv, hls)
                rawTiers.add(
                    RawParsedTier(
                        sdkKey = sdkKey,
                        displayName = def.displayName,
                        level = def.level,
                        bitrate = 0,
                        isHevc = legacyIsHevc,
                        mainFlv = flv,
                        backupFlv = "",
                        mainHls = hls,
                        backupHls = "",
                        tierSignature = sig
                    )
                )
            }

            val seen = HashSet<String>()
            val tiers = ArrayList<DouyinQualityTier>(rawTiers.size)
            for (tier in rawTiers.sortedBy { it.level }) {
                val candidates = buildCodecGuardedCandidates(
                    isHevc = tier.isHevc,
                    mainFlv = tier.mainFlv,
                    backupFlv = "",
                    mainHls = tier.mainHls,
                    backupHls = ""
                )
                if (candidates.isEmpty()) continue
                if (tier.tierSignature.isNotEmpty() && !seen.add(tier.tierSignature)) continue
                tiers.add(
                    DouyinQualityTier(
                        quality = StreamQuality(
                            id = tier.sdkKey,
                            name = tier.displayName,
                            bitrate = 0,
                            sortOrder = tier.level
                        ),
                        candidates = candidates,
                        isHevc = tier.isHevc
                    )
                )
            }
            return tiers.sortedByDescending { it.quality.sortOrder }
        }

        private fun buildCodecGuardedCandidates(
            isHevc: Boolean,
            mainFlv: String,
            backupFlv: String,
            mainHls: String,
            backupHls: String
        ): List<StreamCandidateUrl> {
            val list = ArrayList<StreamCandidateUrl>(4)
            if (!isHevc) {
                // AVC (H.264): emit FLV primary for lowest latency & seamless FLV recording, then HLS fallback
                if (mainFlv.isNotEmpty()) {
                    list.add(
                        StreamCandidateUrl(
                            line = LINE_MAIN_FLV,
                            url = mainFlv,
                            format = StreamFormat.FLV,
                            headers = PLAYBACK_HEADERS
                        )
                    )
                }
                if (backupFlv.isNotEmpty() && backupFlv != mainFlv) {
                    list.add(
                        StreamCandidateUrl(
                            line = LINE_BACKUP_FLV,
                            url = backupFlv,
                            format = StreamFormat.FLV,
                            headers = PLAYBACK_HEADERS
                        )
                    )
                }
            }
            // Both HEVC (H.265) and AVC support Media3 HlsMediaSource (.m3u8)
            if (mainHls.isNotEmpty()) {
                list.add(
                    StreamCandidateUrl(
                        line = LINE_MAIN_HLS,
                        url = mainHls,
                        format = StreamFormat.HLS,
                        headers = PLAYBACK_HEADERS
                    )
                )
            }
            if (backupHls.isNotEmpty() && backupHls != mainHls) {
                list.add(
                    StreamCandidateUrl(
                        line = LINE_BACKUP_HLS,
                        url = backupHls,
                        format = StreamFormat.HLS,
                        headers = PLAYBACK_HEADERS
                    )
                )
            }
            return list
        }

        private fun parseSdkParamsObject(elem: JsonElement?): JsonObject? {
            return when (elem) {
                is JsonObject -> elem
                is JsonPrimitive -> {
                    val text = elem.content.trim()
                    if (text.startsWith("{")) {
                        runCatching { jsonParser.parseToJsonElement(text).jsonObject }.getOrNull()
                    } else {
                        null
                    }
                }
                else -> null
            }
        }

        internal fun parseRoomObjectToSnapshot(
            roomObj: JsonObject,
            fallbackUserObj: JsonObject? = null,
            explicitWebRid: String = ""
        ): DouyinRoomSnapshot {
            val ownerObj = (roomObj["owner"] as? JsonObject) ?: fallbackUserObj
            val realRoomId = firstNonBlank(
                parseJsonString(roomObj["id_str"]),
                parseJsonString(roomObj["id"])
            )
            val ownerWebRid = firstNonBlank(
                parseJsonString(ownerObj?.get("web_rid")),
                parseJsonString(roomObj["web_rid"]),
                explicitWebRid.takeIf { it.length <= 16 } ?: ""
            )
            val canonicalRoomId = ownerWebRid.ifBlank { realRoomId.ifBlank { explicitWebRid } }
            val canonicalRealId = realRoomId.ifBlank { canonicalRoomId }

            val statusInt = parseJsonInt(roomObj["status"], 0)
            val finishTime = parseJsonLong(roomObj["finish_time"], 0L)
            val streamUrlObj = roomObj["stream_url"] as? JsonObject
            val tiers = if (statusInt == 2 && finishTime <= 0L) {
                parseStreamQualitiesAndCandidates(streamUrlObj)
            } else {
                emptyList()
            }
            val isLive = (statusInt == 2) && (finishTime <= 0L)

            val streamerName = firstNonBlank(
                parseJsonString(ownerObj?.get("nickname")),
                parseJsonString(fallbackUserObj?.get("nickname")),
                "抖音主播 $canonicalRoomId"
            )
            val title = cleanPlainText(parseJsonString(roomObj["title"]))
                .ifBlank { "$streamerName 的直播间" }
            val coverUrl = extractFirstImageUrl(roomObj["cover"])
                .ifBlank { extractFirstImageUrl(ownerObj?.get("avatar_thumb")) }
            val avatarUrl = extractFirstImageUrl(ownerObj?.get("avatar_thumb"))
                .ifBlank { extractFirstImageUrl(fallbackUserObj?.get("avatar_thumb")) }

            val viewStats = roomObj["room_view_stats"] as? JsonObject
            val statsObj = roomObj["stats"] as? JsonObject
            val viewerCount = parseJsonLong(viewStats?.get("display_value"), 0L)
                .takeIf { it > 0L }
                ?: parseJsonLong(roomObj["user_count"], 0L)
                    .takeIf { it > 0L }
                ?: parseJsonLong(statsObj?.get("user_count_str"), 0L)
            val displayShort = parseJsonString(viewStats?.get("display_short"))
            val onlineText = displayShort.ifBlank { LiveRoom.formatViewerCount(viewerCount) }

            val secUid = firstNonBlank(
                parseJsonString(ownerObj?.get("sec_uid")),
                parseJsonString(fallbackUserObj?.get("sec_uid"))
            )
            val extra = buildMap {
                if (secUid.isNotEmpty()) put("sec_uid", secUid)
            }

            return DouyinRoomSnapshot(
                room = LiveRoom(
                    platform = Platform.DOUYIN,
                    roomId = canonicalRoomId,
                    realRoomId = canonicalRealId,
                    title = title,
                    coverUrl = coverUrl,
                    streamerName = cleanPlainText(streamerName),
                    streamerAvatar = avatarUrl,
                    viewerCount = viewerCount,
                    onlineText = onlineText,
                    status = if (isLive) LiveStatus.LIVE else LiveStatus.OFFLINE,
                    extraData = extra
                ),
                tiers = if (isLive) tiers else emptyList()
            )
        }

        internal fun unescapeJsStringFragment(raw: String): String {
            runCatching {
                return (FlexJson.parser.parseToJsonElement("\"$raw\"") as JsonPrimitive).content
            }
            val sb = StringBuilder(raw.length)
            var i = 0
            while (i < raw.length) {
                val c = raw[i]
                if (c == '\\' && i + 1 < raw.length) {
                    when (val next = raw[i + 1]) {
                        '"', '\\', '/' -> {
                            sb.append(next)
                            i += 2
                            continue
                        }
                        'n' -> {
                            sb.append('\n')
                            i += 2
                            continue
                        }
                        'r' -> {
                            sb.append('\r')
                            i += 2
                            continue
                        }
                        't' -> {
                            sb.append('\t')
                            i += 2
                            continue
                        }
                        'b' -> {
                            sb.append('\b')
                            i += 2
                            continue
                        }
                        'f' -> {
                            sb.append('\u000C')
                            i += 2
                            continue
                        }
                        'u' -> if (i + 5 < raw.length) {
                            val code = raw.substring(i + 2, i + 6).toIntOrNull(16)
                            if (code != null) {
                                sb.append(code.toChar())
                                i += 6
                                continue
                            }
                        }
                    }
                }
                sb.append(c)
                i++
            }
            return sb.toString()
        }

        internal fun parseCategoriesFromSsrHtml(html: String): List<LiveCategoryGroup> {
            if (html.isBlank()) return emptyList()

            val escapedMarker = """\"categoryData\":"""
            val plainMarker = """"categoryData":"""

            val escapedIdx = html.indexOf(escapedMarker)
            val arrayJsonText: String = when {
                escapedIdx >= 0 -> {
                    val arrStart = html.indexOf('[', escapedIdx + escapedMarker.length)
                    if (arrStart < 0) return emptyList()
                    val rawBalanced = extractBalancedBracketArray(html, arrStart) ?: return emptyList()
                    unescapeJsStringFragment(rawBalanced)
                }
                else -> {
                    val plainIdx = html.indexOf(plainMarker)
                    if (plainIdx < 0) return emptyList()
                    val arrStart = html.indexOf('[', plainIdx + plainMarker.length)
                    if (arrStart < 0) return emptyList()
                    extractBalancedBracketArray(html, arrStart) ?: return emptyList()
                }
            }

            val rootArray = runCatching {
                jsonParser.parseToJsonElement(arrayJsonText) as? JsonArray
            }.getOrNull() ?: return emptyList()

            val groups = ArrayList<LiveCategoryGroup>(rootArray.size)
            for (groupElem in rootArray) {
                val groupObj = groupElem as? JsonObject ?: continue
                val partObj = groupObj["partition"] as? JsonObject ?: continue
                val groupIdStr = parseJsonString(partObj["id_str"])
                val groupType = parseJsonString(partObj["type"]).ifBlank { "4" }
                val groupName = parseJsonString(partObj["title"])
                if (groupIdStr.isEmpty() || groupName.isEmpty()) continue

                val compositeGroupId = "$groupIdStr,$groupType"
                val children = ArrayList<LiveCategory>()
                val seenIds = HashSet<String>()

                // Always insert "全部<GroupName>" first
                seenIds.add(compositeGroupId)
                children.add(
                    LiveCategory(
                        platform = Platform.DOUYIN,
                        id = compositeGroupId,
                        parentId = compositeGroupId,
                        name = "全部$groupName",
                        parentName = groupName
                    )
                )

                fun collectSubPartitions(subArray: JsonArray?) {
                    if (subArray == null) return
                    for (subElem in subArray) {
                        val subObj = subElem as? JsonObject ?: continue
                        val subPart = subObj["partition"] as? JsonObject
                        if (subPart != null) {
                            val subId = parseJsonString(subPart["id_str"])
                            val subType = parseJsonString(subPart["type"]).ifBlank { "1" }
                            val subTitle = parseJsonString(subPart["title"])
                            val compId = "$subId,$subType"
                            if (subId.isNotEmpty() && subTitle.isNotEmpty() && seenIds.add(compId)) {
                                children.add(
                                    LiveCategory(
                                        platform = Platform.DOUYIN,
                                        id = compId,
                                        parentId = compositeGroupId,
                                        name = subTitle,
                                        parentName = groupName
                                    )
                                )
                            }
                        }
                        collectSubPartitions(subObj["sub_partition"] as? JsonArray)
                    }
                }

                collectSubPartitions(groupObj["sub_partition"] as? JsonArray)
                groups.add(
                    LiveCategoryGroup(
                        platform = Platform.DOUYIN,
                        id = compositeGroupId,
                        name = groupName,
                        children = children
                    )
                )
            }
            return groups
        }

        internal fun extractBalancedBracketArray(source: String, startIndex: Int): String? {
            if (startIndex !in source.indices || source[startIndex] != '[') return null
            var depth = 0
            var inString = false
            var escaped = false
            for (i in startIndex until source.length) {
                val ch = source[i]
                if (escaped) {
                    escaped = false
                    continue
                }
                if (ch == '\\') {
                    escaped = true
                    continue
                }
                if (ch == '"') {
                    inString = !inString
                    continue
                }
                if (inString) continue
                if (ch == '[') {
                    depth++
                } else if (ch == ']') {
                    depth--
                    if (depth == 0) {
                        return source.substring(startIndex, i + 1)
                    }
                }
            }
            return null
        }

        internal fun buildFallbackCategoryGroups(): List<LiveCategoryGroup> {
            val specs = listOf(
                Triple(
                    "103,4",
                    "游戏",
                    listOf(
                        "1010045,1" to "王者荣耀",
                        "1010057,1" to "英雄联盟",
                        "1011032,1" to "三角洲行动",
                        "1010537,1" to "无畏契约",
                        "1010049,1" to "和平精英",
                        "1010056,1" to "CS2"
                    )
                ),
                Triple("101,4", "聊天", emptyList()),
                Triple("102,4", "音乐", emptyList()),
                Triple("105,4", "舞蹈", emptyList()),
                Triple("104,4", "二次元", emptyList()),
                Triple("106,4", "文化", emptyList())
            )
            return specs.map { (groupId, groupName, subs) ->
                val children = buildList {
                    add(
                        LiveCategory(
                            platform = Platform.DOUYIN,
                            id = groupId,
                            parentId = groupId,
                            name = "全部$groupName",
                            parentName = groupName
                        )
                    )
                    for ((subId, subName) in subs) {
                        add(
                            LiveCategory(
                                platform = Platform.DOUYIN,
                                id = subId,
                                parentId = groupId,
                                name = subName,
                                parentName = groupName
                            )
                        )
                    }
                }
                LiveCategoryGroup(
                    platform = Platform.DOUYIN,
                    id = groupId,
                    name = groupName,
                    children = children
                )
            }
        }

        internal fun parsePartitionRoomsJson(
            jsonText: String,
            fallbackAreaName: String = ""
        ): List<LiveRoom> {
            val root = jsonParser.parseToJsonElement(jsonText) as? JsonObject
                ?: throw IOException("抖音分区房间响应格式无效")
            val statusCode = parseJsonInt(root["status_code"], 0)
            if (statusCode != 0) {
                val msg = firstNonBlank(
                    parseJsonString(root["status_msg"]),
                    parseJsonString((root["data"] as? JsonObject)?.get("prompts"))
                )
                throw IOException(msg.ifBlank { "抖音分区接口返回错误 (status_code=$statusCode)" })
            }
            val dataObj = root["data"] as? JsonObject
                ?: throw IOException("抖音分区接口响应缺少 data 字段")
            val innerStatus = parseJsonInt(dataObj["status_code"], 0)
            if (innerStatus != 0) {
                val msg = parseJsonString(dataObj["prompts"])
                throw IOException(msg.ifBlank { "抖音分区接口返回错误 (status_code=$innerStatus)" })
            }
            val dataListElem = dataObj["data"]
                ?: throw IOException("抖音分区接口响应缺少 data.data 字段")
            val list = when (dataListElem) {
                is JsonArray -> dataListElem
                is JsonNull -> {
                    val prompts = parseJsonString(dataObj["prompts"])
                    if (prompts.isNotEmpty()) {
                        throw IOException("抖音分区接口受限: $prompts")
                    }
                    if ("status_code" !in root) {
                        throw IOException("抖音分区接口响应缺少有效房间列表")
                    }
                    return emptyList()
                }
                else -> throw IOException("抖音分区接口 data.data 类型无效")
            }
            val seen = HashSet<String>(list.size)
            val out = ArrayList<LiveRoom>(list.size)

            for (elem in list) {
                val item = elem as? JsonObject ?: continue
                val roomObj = (item["room"] as? JsonObject) ?: continue
                val ownerObj = roomObj["owner"] as? JsonObject
                val webRid = firstNonBlank(
                    parseJsonString(item["web_rid"]),
                    parseJsonString(ownerObj?.get("web_rid"))
                )
                val realRoomId = parseJsonString(roomObj["id_str"])
                val roomId = webRid.ifBlank { realRoomId }
                if (roomId.isEmpty() || !seen.add(roomId)) continue

                val streamerName = cleanPlainText(parseJsonString(ownerObj?.get("nickname")))
                    .ifBlank { "抖音主播 $roomId" }
                val title = cleanPlainText(parseJsonString(roomObj["title"]))
                    .ifBlank { "$streamerName 的直播间" }
                val cover = extractFirstImageUrl(roomObj["cover"])
                    .ifBlank { extractFirstImageUrl(ownerObj?.get("avatar_thumb")) }
                val avatar = extractFirstImageUrl(ownerObj?.get("avatar_thumb"))

                val viewStats = roomObj["room_view_stats"] as? JsonObject
                val viewerCount = parseJsonLong(viewStats?.get("display_value"), 0L)
                    .takeIf { it > 0L } ?: parseJsonLong(roomObj["user_count"], 0L)
                val onlineText = parseJsonString(viewStats?.get("display_short"))
                    .ifBlank { LiveRoom.formatViewerCount(viewerCount) }
                val areaName = parseJsonString(item["tag_name"]).ifBlank { fallbackAreaName }
                val secUid = parseJsonString(ownerObj?.get("sec_uid"))

                out.add(
                    LiveRoom(
                        platform = Platform.DOUYIN,
                        roomId = roomId,
                        realRoomId = realRoomId.ifBlank { roomId },
                        title = title,
                        coverUrl = cover,
                        streamerName = streamerName,
                        streamerAvatar = avatar,
                        areaName = areaName,
                        viewerCount = viewerCount,
                        onlineText = onlineText,
                        status = LiveStatus.LIVE,
                        extraData = if (secUid.isNotEmpty()) mapOf("sec_uid" to secUid) else emptyMap()
                    )
                )
            }
            return out
        }

        internal fun parseFeedRoomsJson(jsonText: String): List<LiveRoom> {
            val root = jsonParser.parseToJsonElement(jsonText) as? JsonObject
                ?: throw IOException("抖音热门备用接口响应格式无效")
            val statusCode = parseJsonInt(root["status_code"], 0)
            if (statusCode != 0) {
                val msg = parseJsonString(root["status_msg"])
                throw IOException(msg.ifBlank { "抖音热门备用接口返回错误 (status_code=$statusCode)" })
            }
            val dataElem = root["data"]
                ?: throw IOException("抖音热门备用接口响应缺少 data 字段")
            val dataArr = when (dataElem) {
                is JsonArray -> dataElem
                is JsonNull -> {
                    if ("status_code" !in root) {
                        throw IOException("抖音热门备用接口缺少有效列表")
                    }
                    return emptyList()
                }
                else -> throw IOException("抖音热门备用接口 data 字段格式无效")
            }
            val seen = HashSet<String>(dataArr.size)
            val out = ArrayList<LiveRoom>(dataArr.size)

            for (elem in dataArr) {
                val wrapper = elem as? JsonObject ?: continue
                val roomObj = (wrapper["data"] as? JsonObject) ?: wrapper
                val ownerObj = roomObj["owner"] as? JsonObject
                val webRid = firstNonBlank(
                    parseJsonString(ownerObj?.get("web_rid")),
                    parseJsonString(wrapper["web_rid"]),
                    parseJsonString(roomObj["web_rid"])
                )
                val realRoomId = parseJsonString(roomObj["id_str"])
                val roomId = webRid.ifBlank { realRoomId }
                if (roomId.isEmpty() || !seen.add(roomId)) continue

                val streamerName = cleanPlainText(parseJsonString(ownerObj?.get("nickname")))
                    .ifBlank { "抖音主播 $roomId" }
                val title = cleanPlainText(parseJsonString(roomObj["title"]))
                    .ifBlank { "$streamerName 的直播间" }
                val cover = extractFirstImageUrl(roomObj["cover"])
                    .ifBlank { extractFirstImageUrl(ownerObj?.get("avatar_thumb")) }
                val avatar = extractFirstImageUrl(ownerObj?.get("avatar_thumb"))
                val viewStats = roomObj["room_view_stats"] as? JsonObject
                val viewerCount = parseJsonLong(viewStats?.get("display_value"), 0L)
                    .takeIf { it > 0L } ?: parseJsonLong(roomObj["user_count"], 0L)
                val onlineText = parseJsonString(viewStats?.get("display_short"))
                    .ifBlank { LiveRoom.formatViewerCount(viewerCount) }
                val secUid = parseJsonString(ownerObj?.get("sec_uid"))

                out.add(
                    LiveRoom(
                        platform = Platform.DOUYIN,
                        roomId = roomId,
                        realRoomId = realRoomId.ifBlank { roomId },
                        title = title,
                        coverUrl = cover,
                        streamerName = streamerName,
                        streamerAvatar = avatar,
                        viewerCount = viewerCount,
                        onlineText = onlineText,
                        status = LiveStatus.LIVE,
                        extraData = if (secUid.isNotEmpty()) mapOf("sec_uid" to secUid) else emptyMap()
                    )
                )
            }
            return out
        }

        internal fun parseSearchRoomsJson(jsonText: String): List<LiveRoom> {
            val root = jsonParser.parseToJsonElement(jsonText) as? JsonObject
                ?: throw IOException("抖音搜索响应格式无效")
            val statusCode = parseJsonInt(root["status_code"], 0)
            if (statusCode == 2483) {
                throw SearchLoginRequiredException(SEARCH_LOGIN_REQUIRED_MESSAGE)
            }
            if (statusCode != 0) {
                val msg = parseJsonString(root["status_msg"]).ifBlank { "抖音搜索失败 ($statusCode)" }
                throw IOException(msg)
            }
            if ("status_code" !in root && "data" !in root) {
                throw IOException("抖音搜索响应缺少有效字段")
            }

            val dataElem = root["data"]
                ?: throw IOException("抖音搜索响应缺少 data 字段")
            val dataArr = when (dataElem) {
                is JsonArray -> dataElem
                is JsonNull -> {
                    if ("status_code" !in root) {
                        throw IOException("抖音搜索响应缺少有效列表")
                    }
                    return emptyList()
                }
                else -> throw IOException("抖音搜索响应 data 字段格式无效")
            }
            val seen = HashSet<String>(dataArr.size)
            val out = ArrayList<LiveRoom>(dataArr.size)

            for (elem in dataArr) {
                val item = elem as? JsonObject ?: continue
                val livesObj = item["lives"] as? JsonObject ?: continue
                val rawDataStr = parseJsonString(livesObj["rawdata"])
                val rawRoom = if (rawDataStr.startsWith("{")) {
                    runCatching { jsonParser.parseToJsonElement(rawDataStr).jsonObject }.getOrNull()
                } else {
                    livesObj["rawdata"] as? JsonObject
                } ?: continue

                val ownerObj = rawRoom["owner"] as? JsonObject
                val realRoomId = firstNonBlank(
                    parseJsonString(rawRoom["id_str"]),
                    parseJsonString(rawRoom["id"])
                )
                val webRid = firstNonBlank(
                    parseJsonString(ownerObj?.get("web_rid")),
                    parseJsonString(rawRoom["web_rid"])
                )
                val roomId = webRid.ifBlank { realRoomId }
                if (roomId.isEmpty() || !seen.add(roomId)) continue

                val streamerName = cleanPlainText(parseJsonString(ownerObj?.get("nickname")))
                    .ifBlank { "抖音主播 $roomId" }
                val title = cleanPlainText(parseJsonString(rawRoom["title"]))
                    .ifBlank { "$streamerName 的直播间" }
                val cover = extractFirstImageUrl(rawRoom["cover"])
                    .ifBlank { extractFirstImageUrl(ownerObj?.get("avatar_thumb")) }
                val avatar = extractFirstImageUrl(ownerObj?.get("avatar_thumb"))
                val statsObj = rawRoom["stats"] as? JsonObject
                val viewerCount = parseJsonLong(rawRoom["user_count"], 0L)
                    .takeIf { it > 0L } ?: parseJsonLong(statsObj?.get("total_user"), 0L)
                val secUid = parseJsonString(ownerObj?.get("sec_uid"))
                val statusInt = parseJsonInt(rawRoom["status"], 2)

                out.add(
                    LiveRoom(
                        platform = Platform.DOUYIN,
                        roomId = roomId,
                        realRoomId = realRoomId.ifBlank { roomId },
                        title = title,
                        coverUrl = cover,
                        streamerName = streamerName,
                        streamerAvatar = avatar,
                        viewerCount = viewerCount,
                        status = if (statusInt == 2) LiveStatus.LIVE else LiveStatus.OFFLINE,
                        extraData = if (secUid.isNotEmpty()) mapOf("sec_uid" to secUid) else emptyMap()
                    )
                )
            }
            return out
        }

        private fun extractFirstImageUrl(imageElem: JsonElement?): String {
            val obj = imageElem as? JsonObject ?: return ""
            val urlList = (obj["url_list"] as? JsonArray) ?: (obj["urlList"] as? JsonArray) ?: return ""
            for (u in urlList) {
                val str = normalizeHttpsImageUrl(parseJsonString(u))
                if (str.isNotEmpty()) return str
            }
            return ""
        }

        private fun cleanPlainText(raw: String): String =
            LiveTextUtils.stripHtmlAndUnescape(raw)

        private fun parseJsonString(elem: JsonElement?): String =
            (elem as? JsonPrimitive)?.content?.trim().orEmpty()

        private fun parseJsonInt(elem: JsonElement?, defaultValue: Int): Int =
            (elem as? JsonPrimitive)?.content?.trim()?.toIntOrNull() ?: defaultValue

        private fun parseJsonLong(elem: JsonElement?, defaultValue: Long): Long =
            (elem as? JsonPrimitive)?.content?.trim()?.toLongOrNull() ?: defaultValue

        private fun firstNonBlank(vararg values: String): String =
            LiveTextUtils.firstNonBlank(*values)
    }
}
