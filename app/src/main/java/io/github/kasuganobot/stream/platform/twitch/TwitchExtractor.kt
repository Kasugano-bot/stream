package io.github.kasuganobot.stream.platform.twitch

import io.github.kasuganobot.stream.core.json.FlexJson
import io.github.kasuganobot.stream.core.json.flexArr
import io.github.kasuganobot.stream.core.json.flexBool
import io.github.kasuganobot.stream.core.json.flexLong
import io.github.kasuganobot.stream.core.json.flexObj
import io.github.kasuganobot.stream.core.json.flexStr
import io.github.kasuganobot.stream.core.media.HlsPlaylistParser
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
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.network.readUtf8Limited
import io.github.kasuganobot.stream.core.network.runCatchingCancellable
import io.github.kasuganobot.stream.core.network.useCancellable
import io.github.kasuganobot.stream.core.platform.DanmakuClient
import io.github.kasuganobot.stream.core.platform.LivePlatformExtractor
import io.github.kasuganobot.stream.core.platform.RoomPageResult
import io.github.kasuganobot.stream.core.platform.RoomUnavailableException
import io.github.kasuganobot.stream.core.text.standardBase64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 100% guest/anonymous [LivePlatformExtractor] for Twitch (`twitch.tv`).
 *
 * Key capabilities:
 * - Dual first-party `Client-Id` automatic failover: primary WebTV `ue6666qo983tsx6so1t0vnawi233wa`
 *   (zero `Client-Integrity` challenge across full Raw GQL pagination), automatically falling back
 *   to Android `kd1unb4b3q4t58fwlpcbzcbnm76a8fp` on HTTP 400/401/403 or GQL client errors.
 * - Popular streams (`streams(first: 24, after: $after)`), Top 60 categories (`games(first: 30)` × 2
 *   cached 10 minutes) + per-slug category streams, stateless Base64-offset `searchFor` channel search
 *   supporting Chinese & English queries, and `user(login)` room detail resolution.
 * - Ad-free full-bitrate `streamPlaybackAccessToken` (`playerType = "popout"` -> `"embed"` ->
 *   PersistedQuery `ed230aa1...`) paired with `/api/v2/channel/hls/{login}.m3u8`
 *   (`supported_codecs=av1,h265,h264&multigroup_video=true`) and [TwitchHlsMasterParser].
 */
class TwitchExtractor(
    private val httpClient: OkHttpClient = NetworkClientFactory.apiClient,
    private val gqlUrl: String = DEFAULT_GQL_URL,
    private val usherBaseUrl: String = DEFAULT_USHER_BASE_URL,
    private val ircWsUrl: String = DEFAULT_IRC_WS_URL,
    private val networkPeriod: () -> Any? = { null },
    private val monotonicClockMs: () -> Long = { System.nanoTime() / 1_000_000L }
) : LivePlatformExtractor {

    override val platform: Platform = Platform.TWITCH

    internal val gqlClient: OkHttpClient = httpClient.newBuilder()
        .connectTimeout(GQL_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(GQL_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .writeTimeout(GQL_WRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()

    /** Fixed 32-character lowercase alphanumeric `X-Device-Id` for this extractor session. */
    internal val deviceId: String = generateDeviceId()

    private val cacheLock = Any()
    private val popularCursors = BoundedPageCursorCache(maxPages = MAX_CACHED_PAGES)
    private val categoryCursorsBySlug = object : LinkedHashMap<String, BoundedPageCursorCache>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, BoundedPageCursorCache>?): Boolean =
            size > MAX_CACHED_CATEGORY_SLUGS
    }

    private val categoriesMutex = Mutex()
    private var cachedCategories: List<LiveCategoryGroup>? = null
    private var categoriesCachedAtMs: Long = 0L

    private class TransportState(
        val network: Any?,
        val failedAtMs: Long = 0L,
        val cooldownMs: Long = 0L
    ) {
        val probe = if (cooldownMs > 0L) Mutex() else null
    }

    private val transport = AtomicReference(TransportState(null))
    internal val lastTransportFailureAtMs: Long
        get() = transport.get().takeIf { it.network === networkPeriod() }?.failedAtMs ?: 0L

    override fun clearMemoryCaches() {
        transport.set(TransportState(null))
        synchronized(cacheLock) {
            popularCursors.clear()
            categoryCursorsBySlug.clear()
            cachedCategories = null
            categoriesCachedAtMs = 0L
        }
    }

    private fun checkTransportCircuitBreaker(): TransportState? {
        val state = transport.get()
        if (state.probe == null || state.network !== networkPeriod()) return null
        if (monotonicClockMs() - state.failedAtMs in 0L until state.cooldownMs) {
            throw IOException(TRANSPORT_CIRCUIT_BREAKER_MESSAGE)
        }
        return state
    }

    private suspend fun checkedGqlAttempt(payload: String, clientId: String): GqlAttemptOutcome {
        val before = transport.get()
        val network = networkPeriod()
        val response = try {
            executeSingleGqlAttempt(payload, clientId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (error: Exception) {
            coroutineContext.ensureActive()
            if (isTransportUnreachableError(error) && network === networkPeriod()) {
                val now = monotonicClockMs()
                val recentFailure = before.network === network && before.cooldownMs > 0L &&
                    now - before.failedAtMs in 0L..TRANSPORT_RETRY_HISTORY_MS
                val cooldown = if (recentFailure) {
                    (before.cooldownMs * 2).coerceAtMost(MAX_TRANSPORT_COOLDOWN_MS)
                } else TRANSPORT_CIRCUIT_BREAKER_MS
                // Concurrent failures count once. A late timeout cannot overwrite a newer success.
                transport.compareAndSet(before, TransportState(network, now, cooldown))
            }
            throw error
        }
        // Even an HTTP rejection means the route is reachable. Do not carry an old network's
        // success or timeout across a Wi-Fi / cellular / VPN transition.
        coroutineContext.ensureActive()
        val latest = transport.get()
        if (network === networkPeriod()) transport.compareAndSet(latest, TransportState(network))
        return response
    }

    override fun supportsPopularPage(page: Int): Boolean {
        if (page <= 1) return true
        if (page > MAX_SUPPORTED_PAGINATION_PAGE) return false
        return synchronized(cacheLock) {
            if (popularCursors.isAtOrPastEnd(page)) {
                false
            } else {
                when (popularCursors.lookupCursor(page)) {
                    is CursorLookup.ReachedEnd -> false
                    is CursorLookup.Found -> true
                    is CursorLookup.Missing -> {
                        val startWalkPage = popularCursors.highestKnownPageBelow(page)
                        page - startWalkPage <= MAX_COLD_PAGE_WALK
                    }
                }
            }
        }
    }

    override suspend fun getPopularRoomPage(page: Int): Result<RoomPageResult> = runCatchingCancellable {
        withContext(Dispatchers.IO) {
            checkTransportCircuitBreaker()
            val safePage = page.coerceAtLeast(1)
            val outcome = fetchPaginatedStreams(
                targetPage = safePage,
                cursorCacheKeySlug = null
            ) { afterCursor ->
                val payload = buildJsonObject {
                    put("query", GQL_POPULAR_STREAMS)
                    putJsonObject("variables") {
                        put("first", STREAMS_PAGE_SIZE)
                        if (afterCursor != null) put("after", afterCursor) else put("after", JsonNull)
                    }
                }.toString()
                val root = executeGql(payload)
                val streamsConn = root.objectField("data")?.objectField("streams")
                if (streamsConn == null) {
                    throwIfGraphQlErrorsAffectTarget(
                        root = root,
                        targetPathPrefixes = POPULAR_STREAMS_ERROR_PATHS,
                        hasUsableResults = false
                    )
                    throw IOException("Twitch 热门直播响应缺少 data.streams 字段")
                }
                StreamConnectionResponse(
                    root = root,
                    connection = streamsConn,
                    targetPathPrefixes = POPULAR_STREAMS_ERROR_PATHS,
                    pageInfoPaths = POPULAR_PAGE_INFO_ERROR_PATHS
                )
            }
            RoomPageResult(rooms = outcome.rooms, hasMore = outcome.hasMore)
        }
    }

    override suspend fun getPopularRooms(page: Int): Result<List<LiveRoom>> =
        getPopularRoomPage(page).map { it.rooms }

    override suspend fun getCategories(): Result<List<LiveCategoryGroup>> = runCatchingCancellable {
        withContext(Dispatchers.IO) {
            checkTransportCircuitBreaker()
            val nowMs = monotonicClockMs()
            synchronized(cacheLock) {
                val existing = cachedCategories
                if (!existing.isNullOrEmpty() && nowMs - categoriesCachedAtMs in 0L until CATEGORIES_CACHE_TTL_MS) {
                    return@withContext existing
                }
            }

            categoriesMutex.withLock {
                val recheckNowMs = monotonicClockMs()
                synchronized(cacheLock) {
                    val existing = cachedCategories
                    if (!existing.isNullOrEmpty() && recheckNowMs - categoriesCachedAtMs in 0L until CATEGORIES_CACHE_TTL_MS) {
                        return@withLock existing
                    }
                }

                checkTransportCircuitBreaker()
                val (page1Root, page1Conn) = fetchGamesConnection(afterCursor = null)
                if (page1Conn == null) {
                    throwIfGraphQlErrorsAffectTarget(
                        root = page1Root,
                        targetPathPrefixes = CATEGORIES_ERROR_PATHS,
                        hasUsableResults = false
                    )
                    throw IOException("Twitch 分类响应缺少 data.games 字段")
                }
                val page1Edges = page1Conn.arrayField("edges")
                if (page1Edges == null) {
                    throwIfGraphQlErrorsAffectTarget(
                        root = page1Root,
                        targetPathPrefixes = CATEGORIES_ERROR_PATHS,
                        hasUsableResults = false
                    )
                    throw IOException("Twitch 分类响应缺少 data.games.edges 数组")
                }
                val seenSlugs = HashSet<String>(64)
                val categories = ArrayList<LiveCategory>(60)

                var lastPage1Cursor = ""
                for (edgeElem in page1Edges) {
                    val edge = edgeElem as? JsonObject ?: continue
                    val cursor = edge.stringField("cursor")
                    if (cursor.isNotEmpty()) lastPage1Cursor = cursor
                    val node = edge.objectField("node") ?: continue
                    parseGameCategoryNode(node)?.let { cat ->
                        if (seenSlugs.add(cat.id.lowercase(Locale.ROOT))) {
                            categories.add(cat)
                        }
                    }
                }

                throwIfGraphQlErrorsAffectTarget(
                    root = page1Root,
                    targetPathPrefixes = CATEGORIES_ERROR_PATHS,
                    hasUsableResults = categories.isNotEmpty()
                )

                val hasNextPage = page1Conn.objectField("pageInfo")?.booleanField("hasNextPage")
                    ?: (page1Edges.size >= CATEGORIES_PAGE_SIZE)

                if (hasNextPage && categories.size < TOP_CATEGORIES_TARGET_COUNT) {
                    val page2Cursor = lastPage1Cursor.ifBlank { DETERMINISTIC_GAMES_CURSOR_30 }
                    val page2Conn = try {
                        fetchGamesConnection(afterCursor = page2Cursor).second
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        null
                    }
                    val page2Edges = page2Conn?.arrayField("edges").orEmpty()
                    for (edgeElem in page2Edges) {
                        if (categories.size >= TOP_CATEGORIES_TARGET_COUNT) break
                        val edge = edgeElem as? JsonObject ?: continue
                        val node = edge.objectField("node") ?: continue
                        parseGameCategoryNode(node)?.let { cat ->
                            if (seenSlugs.add(cat.id.lowercase(Locale.ROOT))) {
                                categories.add(cat)
                            }
                        }
                    }
                }

                val groups = listOf(
                    LiveCategoryGroup(
                        platform = Platform.TWITCH,
                        id = CATEGORY_GROUP_ID,
                        name = CATEGORY_GROUP_NAME,
                        children = categories
                    )
                )

                if (categories.isNotEmpty()) {
                    synchronized(cacheLock) {
                        cachedCategories = groups
                        categoriesCachedAtMs = monotonicClockMs()
                    }
                }
                groups
            }
        }
    }

    override suspend fun getCategoryRoomPage(
        category: LiveCategory,
        page: Int
    ): Result<RoomPageResult> = runCatchingCancellable {
        withContext(Dispatchers.IO) {
            val slug = category.id.trim()
            if (slug.isEmpty()) return@withContext RoomPageResult(emptyList(), hasMore = false)
            checkTransportCircuitBreaker()
            val safePage = page.coerceAtLeast(1)

            val outcome = fetchPaginatedStreams(
                targetPage = safePage,
                cursorCacheKeySlug = slug.lowercase(Locale.ROOT)
            ) { afterCursor ->
                val payload = buildJsonObject {
                    put("query", GQL_CATEGORY_STREAMS)
                    putJsonObject("variables") {
                        put("slug", slug)
                        put("first", STREAMS_PAGE_SIZE)
                        if (afterCursor != null) put("after", afterCursor) else put("after", JsonNull)
                    }
                }.toString()
                val root = executeGql(payload)
                val dataObj = root.objectField("data")
                if (dataObj == null) {
                    throwIfGraphQlErrorsAffectTarget(
                        root = root,
                        targetPathPrefixes = CATEGORY_STREAMS_ERROR_PATHS,
                        hasUsableResults = false
                    )
                    throw IOException("Twitch 分类直播响应缺少 data 字段")
                }
                if ("game" !in dataObj) {
                    throwIfGraphQlErrorsAffectTarget(
                        root = root,
                        targetPathPrefixes = CATEGORY_STREAMS_ERROR_PATHS,
                        hasUsableResults = false
                    )
                    throw IOException("Twitch 分类直播响应缺少 data.game 字段")
                }
                if (dataObj["game"] is JsonNull) {
                    return@fetchPaginatedStreams StreamConnectionResponse(
                        root = root,
                        connection = null,
                        targetPathPrefixes = CATEGORY_STREAMS_ERROR_PATHS,
                        pageInfoPaths = CATEGORY_PAGE_INFO_ERROR_PATHS
                    )
                }
                val gameObj = dataObj.objectField("game")
                if (gameObj == null) {
                    throwIfGraphQlErrorsAffectTarget(
                        root = root,
                        targetPathPrefixes = CATEGORY_STREAMS_ERROR_PATHS,
                        hasUsableResults = false
                    )
                    throw IOException("Twitch 分类直播响应 data.game 格式无效")
                }
                val streamsConn = gameObj.objectField("streams")
                if (streamsConn == null) {
                    throwIfGraphQlErrorsAffectTarget(
                        root = root,
                        targetPathPrefixes = CATEGORY_STREAMS_ERROR_PATHS,
                        hasUsableResults = false
                    )
                    throw IOException("Twitch 分类直播响应缺少 game.streams 字段")
                }
                StreamConnectionResponse(
                    root = root,
                    connection = streamsConn,
                    targetPathPrefixes = CATEGORY_STREAMS_ERROR_PATHS,
                    pageInfoPaths = CATEGORY_PAGE_INFO_ERROR_PATHS
                )
            }
            RoomPageResult(rooms = outcome.rooms, hasMore = outcome.hasMore)
        }
    }

    override suspend fun getCategoryRooms(
        category: LiveCategory,
        page: Int
    ): Result<List<LiveRoom>> = getCategoryRoomPage(category, page).map { it.rooms }

    override suspend fun searchRooms(keyword: String, page: Int): Result<List<LiveRoom>> = runCatchingCancellable {
        withContext(Dispatchers.IO) {
            val rawTrimmed = keyword.trim()
            if (rawTrimmed.isEmpty()) return@withContext emptyList()
            checkTransportCircuitBreaker()

            val effectiveQuery = extractTwitchLoginFromUrlOrPrefixed(rawTrimmed) ?: rawTrimmed

            val safePage = page.coerceAtLeast(1)
            val statelessCursor: String? = if (safePage == 1) {
                null
            } else {
                val offset = (safePage - 1) * SEARCH_PAGE_SIZE
                standardBase64.encode(offset.toString().toByteArray(StandardCharsets.UTF_8))
            }

            val payload = buildJsonObject {
                put("query", GQL_SEARCH_CHANNELS)
                putJsonObject("variables") {
                    put("query", effectiveQuery)
                    if (statelessCursor != null) put("cursor", statelessCursor) else put("cursor", JsonNull)
                    put("limit", SEARCH_PAGE_SIZE)
                }
            }.toString()

            val root = executeGql(payload)
            val channelsObj = root.objectField("data")
                ?.objectField("searchFor")
                ?.objectField("channels")
            if (channelsObj == null) {
                throwIfGraphQlErrorsAffectTarget(
                    root = root,
                    targetPathPrefixes = SEARCH_CHANNELS_ERROR_PATHS,
                    hasUsableResults = false
                )
                throw IOException("Twitch 搜索响应缺少 searchFor.channels 字段")
            }
            val edges = channelsObj.arrayField("edges")
            if (edges == null) {
                throwIfGraphQlErrorsAffectTarget(
                    root = root,
                    targetPathPrefixes = SEARCH_CHANNELS_ERROR_PATHS,
                    hasUsableResults = false
                )
                throw IOException("Twitch 搜索响应缺少 searchFor.channels.edges 数组")
            }

            val seenLogins = HashSet<String>(edges.size)
            val parsedRooms = ArrayList<LiveRoom>(edges.size)
            for (edgeElem in edges) {
                val item = (edgeElem as? JsonObject)?.objectField("item") ?: continue
                val room = mapUserNodeToRoom(item, requireExists = false) ?: continue
                if (seenLogins.add(room.roomId)) {
                    parsedRooms.add(room)
                }
            }

            throwIfGraphQlErrorsAffectTarget(
                root = root,
                targetPathPrefixes = SEARCH_CHANNELS_ERROR_PATHS,
                hasUsableResults = parsedRooms.isNotEmpty()
            )

            val normalizedQueryLower = effectiveQuery.trim().lowercase(Locale.ROOT)
            // Stable sort: Exact login match pinned to top -> LIVE ahead of REPLAY ahead of OFFLINE
            parsedRooms.sortedWith(
                compareByDescending<LiveRoom> { it.roomId == normalizedQueryLower }
                    .thenByDescending { statusSortRank(it.status) }
            )
        }
    }

    override suspend fun getRoomDetail(roomId: String) = loadRoomDetail(roomId, ::executeGql)

    // Direct links and previously offline rooms require metadata before playback can request a token.
    override suspend fun getRoomDetailForPlayback(roomId: String) = loadRoomDetail(roomId, ::executeGqlNow)

    private suspend fun loadRoomDetail(
        roomId: String,
        request: suspend (String) -> JsonObject
    ): Result<LiveRoom> = runCatchingCancellable {
        withContext(Dispatchers.IO) {
            val login = normalizeChannelLogin(roomId)
            val payload = buildJsonObject {
                put("query", GQL_ROOM_DETAIL)
                putJsonObject("variables") {
                    put("login", login)
                }
            }.toString()

            val root = request(payload)
            val userObj = root.objectField("data")?.objectField("user")
            if (userObj == null) {
                throwIfGraphQlErrorsAffectTarget(
                    root = root,
                    targetPathPrefixes = ROOM_DETAIL_ERROR_PATHS,
                    hasUsableResults = false
                )
                throw IllegalArgumentException("Twitch 频道不存在: $login")
            }

            val mappedRoom = mapUserNodeToRoom(userObj, requireExists = false)
            throwIfGraphQlErrorsAffectTarget(
                root = root,
                targetPathPrefixes = ROOM_DETAIL_ERROR_PATHS,
                hasUsableResults = mappedRoom != null
            )
            mappedRoom ?: throw IllegalArgumentException("Twitch 频道信息无效: $login")
        }
    }

    /**
     * Batch-refreshes multiple Twitch channels in one aliased GraphQL POST per chunk
     * (reducing N sequential/parallel `gql.twitch.tv/gql` POSTs to 1 request).
     * Returns `null` for 0–1 rooms or when all chunks fail so [LivePlatformRegistry]
     * falls back cleanly to per-room [getRoomDetail], or partial results if at least one chunk succeeded.
     */
    override suspend fun refreshRoomsStatusBatch(rooms: List<LiveRoom>): Map<String, LiveRoom>? {
        if (rooms.size <= 1) return null
        return try {
            checkTransportCircuitBreaker()

            val roomsByLogin = LinkedHashMap<String, MutableList<LiveRoom>>(rooms.size)
            for (saved in rooms) {
                val login = runCatching { normalizeChannelLogin(saved.roomId) }.getOrNull() ?: continue
                roomsByLogin.getOrPut(login) { ArrayList(1) }.add(saved)
            }
            if (roomsByLogin.size <= 1) return null

            val resolved = LinkedHashMap<String, LiveRoom>(rooms.size)
            var anyChunkSucceeded = false
            val loginChunks = roomsByLogin.keys.chunked(BATCH_ROOM_STATUS_CHUNK_SIZE)
            for (chunk in loginChunks) {
                val payload = buildBatchRoomDetailPayload(chunk)
                val root = try {
                    withContext(Dispatchers.IO) { executeGql(payload) }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    continue
                }
                val dataObj = root.objectField("data") ?: continue
                anyChunkSucceeded = true
                for ((idx, login) in chunk.withIndex()) {
                    val userObj = dataObj.objectField("u$idx") ?: continue
                    val fresh = mapUserNodeToRoom(userObj, requireExists = true) ?: continue
                    for (saved in roomsByLogin.getValue(login)) {
                        resolved[saved.roomId] = fresh
                    }
                }
            }
            if (anyChunkSucceeded && resolved.isNotEmpty()) resolved else null
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun resolvePlayableStream(
        roomId: String,
        preferredQualityId: String?,
        preferredLineId: String?
    ): Result<PlayableStream> = runCatchingCancellable {
        withContext(Dispatchers.IO) {
            val login = normalizeChannelLogin(roomId)

            // Step 1: Resolve streamPlaybackAccessToken with 3-tier anti-preroll cascade:
            //   1) Raw GQL (playerType = "popout", platform = "web") -> full bitrate, skips 30s preroll ads
            //   2) Raw GQL (playerType = "embed", platform = "site")
            //   3) PersistedQuery PlaybackAccessToken (ed230aa1e33e07eebb8928504583da78a5173989fadfb1ac94be06a04f3cdbe9)
            val playbackToken = fetchPlaybackAccessTokenWithFallback(login)

            // Inspect signed token JSON for geoblock / forbidden / subscriber-only gates before hitting Usher
            verifyTokenPlaybackAllowed(playbackToken.value)

            // Step 2: Request Usher /api/v2/channel/hls/{login}.m3u8 with supported_codecs=av1,h265,h264
            val randP = ThreadLocalRandom.current().nextInt(100_000, 1_000_000)
            val encodedSig = urlEncodeComponent(playbackToken.signature)
            val encodedToken = urlEncodeComponent(playbackToken.value)
            val base = usherBaseUrl.trimEnd('/')
            val masterUrl = "$base/api/v2/channel/hls/$login.m3u8" +
                "?platform=web" +
                "&p=$randP" +
                "&allow_source=true" +
                "&allow_audio_only=true" +
                "&playlist_include_framerate=true" +
                "&multigroup_video=true" +
                "&supported_codecs=av1,h265,h264" +
                "&fast_bread=true" +
                "&sig=$encodedSig" +
                "&token=$encodedToken"

            val masterResp = fetchUsherMasterPlaylist(masterUrl, login)
            val masterM3u8 = masterResp.body
            val effectiveMasterUrl = masterResp.effectiveUrl

            // Step 3: Parse & sort uncapped multi-codec HLS variants
            val parsedMaster = TwitchHlsMasterParser.parse(masterM3u8, baseUrl = effectiveMasterUrl)
            val selectedVariant = parsedMaster.selectVariant(preferredQualityId)
                ?: throw IllegalStateException("Twitch 直播间暂未返回可用视频流 ($login)")

            val selectedHasExternalAudio = if (selectedVariant.category == TwitchHlsMasterParser.VariantCategory.AUDIO_ONLY) {
                false
            } else {
                hasExternalDemuxedAudioForSelectedVariant(
                    masterPlaylist = masterM3u8,
                    baseUrl = effectiveMasterUrl,
                    selectedUrl = selectedVariant.url
                )
            }

            val audioOnlyQuality = parsedMaster.qualities.firstOrNull { it.isAudioOnly }
            val videoQualities = parsedMaster.qualities.filterNot { it.isAudioOnly }
                .ifEmpty { parsedMaster.qualities }

            val defaultLine = StreamLine(
                id = DEFAULT_LINE_ID,
                name = "Twitch 官方线路",
                cdnTag = "ttvnw"
            )
            val lines = listOf(defaultLine)
            val activeLine = lines.firstOrNull { it.id == preferredLineId } ?: defaultLine

            val playbackHeaders = mapOf(
                "User-Agent" to NetworkClientFactory.DESKTOP_CHROME_UA,
                "Referer" to PLAYER_REFERER_HEADER,
                "Origin" to PLAYER_ORIGIN_HEADER
            )

            PlayableStream(
                platform = Platform.TWITCH,
                roomId = login,
                realRoomId = login,
                qualities = videoQualities,
                lines = lines,
                currentQuality = selectedVariant.quality,
                currentLine = activeLine,
                url = selectedVariant.url,
                candidateUrls = listOf(
                    StreamCandidateUrl(
                        line = activeLine,
                        url = selectedVariant.url,
                        format = StreamFormat.HLS,
                        headers = playbackHeaders,
                        hasExternalDemuxedAudio = selectedHasExternalAudio
                    )
                ),
                headers = playbackHeaders,
                format = StreamFormat.HLS,
                expiresAtEpochSec = null,
                audioOnlyQuality = audioOnlyQuality,
                hasExternalDemuxedAudio = selectedHasExternalAudio
            )
        }
    }

    override fun createDanmakuClient(room: LiveRoom): DanmakuClient =
        TwitchDanmakuClient(
            room = room,
            extractor = this,
            httpClient = httpClient,
            ircWsUrl = ircWsUrl
        )

    /**
     * Lightweight 45s viewer-count query used by [TwitchDanmakuClient] to emit `DanmakuEvent.Popularity`.
     * Returns `null` when the channel is offline or unreachable.
     */
    internal suspend fun fetchViewerCount(loginOrRoomId: String): Long? = withContext(Dispatchers.IO) {
        val login = normalizeChannelLogin(loginOrRoomId)
        val payload = buildJsonObject {
            put("query", GQL_VIEWER_COUNT)
            putJsonObject("variables") {
                put("login", login)
            }
        }.toString()
        val root = executeGql(payload)
        val streamObj = root.objectField("data")
            ?.objectField("user")
            ?.objectField("stream")
            ?: return@withContext null
        streamObj.longField("viewersCount").coerceAtLeast(0L)
    }

    // -------------------------------------------------------------------------
    // Internal GraphQL & Usher Execution Helpers
    // -------------------------------------------------------------------------

    private data class PlaybackAccessToken(
        val value: String,
        val signature: String
    )

    private data class StreamConnectionResponse(
        val root: JsonObject,
        val connection: JsonObject?,
        val targetPathPrefixes: List<List<String>>,
        val pageInfoPaths: List<List<String>>
    )

    private suspend fun fetchGamesConnection(afterCursor: String?): Pair<JsonObject, JsonObject?> {
        val payload = buildJsonObject {
            put("query", GQL_TOP_CATEGORIES)
            putJsonObject("variables") {
                put("first", CATEGORIES_PAGE_SIZE)
                if (afterCursor != null) put("after", afterCursor) else put("after", JsonNull)
            }
        }.toString()
        val root = executeGql(payload)
        return root to root.objectField("data")?.objectField("games")
    }

    private data class StreamPageFetchResult(
        val rooms: List<LiveRoom>,
        val pageLogins: Set<String>,
        val nextCursor: String?,
        val committedGeneration: Long?,
        val reachedExplicitEnd: Boolean = false,
        val paginationMetadataValid: Boolean = true,
        val claimedHasNextPage: Boolean = false,
        val supersededByNewerRequest: Boolean = false,
        val entryCursorDrifted: Boolean = false
    )

    private sealed interface WalkFallbackCursor {
        data class Found(val cursor: String, val verifiedPrevLogins: Set<String>?) : WalkFallbackCursor
        data object ReachedEnd : WalkFallbackCursor
        data object GenerationDrifted : WalkFallbackCursor
        data object Unavailable : WalkFallbackCursor
    }

    private data class StreamPageOutcome(
        val rooms: List<LiveRoom>,
        val hasMore: Boolean?
    )

    private enum class AuthoritativeContinuation {
        HAS_NEXT_CURSOR,
        CONFIRMED_END,
        UNKNOWN
    }

    private fun toStreamPageOutcome(
        page: Int,
        token: PageFetchToken,
        cursorCacheKeySlug: String?,
        result: StreamPageFetchResult
    ): StreamPageOutcome {
        // Step 1: Validate current page BEFORE applying the MAX_SUPPORTED_PAGINATION_PAGE ceiling
        // so transient empty/corrupted responses on the final supported page (Page 257) remain
        // retryable instead of advancing the reducer to a terminal empty end state.
        if (!result.supersededByNewerRequest &&
            result.rooms.isEmpty() &&
            result.nextCursor == null &&
            (result.claimedHasNextPage || !result.paginationMetadataValid)
        ) {
            val auth = synchronized(cacheLock) {
                existingCursorCacheFor(cursorCacheKeySlug)
                    ?.authoritativeContinuationAfter(page, token)
                    ?: AuthoritativeContinuation.UNKNOWN
            }
            return when (auth) {
                AuthoritativeContinuation.HAS_NEXT_CURSOR ->
                    StreamPageOutcome(
                        rooms = emptyList(),
                        hasMore = page < MAX_SUPPORTED_PAGINATION_PAGE
                    )
                AuthoritativeContinuation.CONFIRMED_END ->
                    StreamPageOutcome(rooms = emptyList(), hasMore = false)
                AuthoritativeContinuation.UNKNOWN -> {
                    val msg = if (result.claimedHasNextPage) {
                        "Twitch 翻页响应声称存在下一页但缺少有效游标，请重试"
                    } else {
                        "Twitch 翻页响应缺少有效分页元数据，请重试"
                    }
                    throw IOException(msg)
                }
            }
        }
        // Step 2: Apply next-page ceiling ONLY to valid/accepted current page results.
        if (page >= MAX_SUPPORTED_PAGINATION_PAGE) {
            return StreamPageOutcome(rooms = result.rooms, hasMore = false)
        }
        val hasMore: Boolean? = if (result.committedGeneration != null) {
            when {
                result.nextCursor != null && !result.reachedExplicitEnd -> true
                result.reachedExplicitEnd -> false
                else -> {
                    val auth = synchronized(cacheLock) {
                        existingCursorCacheFor(cursorCacheKeySlug)
                            ?.authoritativeContinuationAfter(page, token)
                            ?: AuthoritativeContinuation.UNKNOWN
                    }
                    when (auth) {
                        AuthoritativeContinuation.HAS_NEXT_CURSOR -> true
                        AuthoritativeContinuation.CONFIRMED_END -> false
                        AuthoritativeContinuation.UNKNOWN ->
                            if (result.rooms.isEmpty() && result.nextCursor == null) false else null
                    }
                }
            }
        } else {
            val auth = synchronized(cacheLock) {
                existingCursorCacheFor(cursorCacheKeySlug)
                    ?.authoritativeContinuationAfter(page, token)
                    ?: AuthoritativeContinuation.UNKNOWN
            }
            when (auth) {
                AuthoritativeContinuation.HAS_NEXT_CURSOR -> true
                AuthoritativeContinuation.CONFIRMED_END -> false
                AuthoritativeContinuation.UNKNOWN -> {
                    if (result.supersededByNewerRequest) {
                        if (result.rooms.isNotEmpty()) null else false
                    } else {
                        when {
                            result.reachedExplicitEnd -> false
                            result.nextCursor != null -> true
                            result.rooms.isEmpty() -> false
                            else -> null
                        }
                    }
                }
            }
        }
        return StreamPageOutcome(rooms = result.rooms, hasMore = hasMore)
    }

    private suspend fun fetchPaginatedStreams(
        targetPage: Int,
        cursorCacheKeySlug: String?,
        fetchConnection: suspend (afterCursor: String?) -> StreamConnectionResponse
    ): StreamPageOutcome {
        for (attempt in 0..MAX_CURSOR_DRIFT_RETRIES) {
            coroutineContext.ensureActive()
            val context = synchronized(cacheLock) {
                cursorCacheFor(cursorCacheKeySlug).acquirePageFetchContext(targetPage)
            }
            when (context) {
                is PageFetchContext.ReachedEnd,
                is PageFetchContext.Unreachable -> return StreamPageOutcome(emptyList(), hasMore = false)
                is PageFetchContext.FirstPage -> {
                    val result = executeStreamPageFetch(
                        page = 1,
                        token = context.token,
                        afterCursor = null,
                        previousPageLogins = emptySet(),
                        cursorCacheKeySlug = cursorCacheKeySlug,
                        fetchConnection = fetchConnection
                    )
                    if (shouldRetrySupersededEmptyTargetPage(result)) {
                        if (attempt < MAX_CURSOR_DRIFT_RETRIES) continue
                        throw IOException("Twitch 分页游标已变更，请重试")
                    }
                    return toStreamPageOutcome(
                        page = 1,
                        token = context.token,
                        cursorCacheKeySlug = cursorCacheKeySlug,
                        result = result
                    )
                }
                is PageFetchContext.CachedPage -> {
                    val result = executeStreamPageFetch(
                        page = targetPage,
                        token = context.token,
                        afterCursor = context.afterCursor,
                        previousPageLogins = context.previousPageLogins,
                        visitedCursors = context.upstreamCursors,
                        cursorCacheKeySlug = cursorCacheKeySlug,
                        fetchConnection = fetchConnection
                    )
                    if (result.entryCursorDrifted || shouldRetrySupersededEmptyTargetPage(result)) {
                        if (attempt < MAX_CURSOR_DRIFT_RETRIES) continue
                        throw IOException("Twitch 分页游标已变更，请重试")
                    }
                    return toStreamPageOutcome(
                        page = targetPage,
                        token = context.token,
                        cursorCacheKeySlug = cursorCacheKeySlug,
                        result = result
                    )
                }
                is PageFetchContext.ColdWalk -> {
                    val walkCacheInstanceId = context.startToken.cacheInstanceId
                    var walkGeneration = context.generation
                    var curPage = context.startWalkPage
                    var curAfterCursor = context.startAfterCursor
                    var curPrevLogins = context.startPreviousLogins
                    var curToken = context.startToken
                    val visitedWalkCursors = LinkedHashSet<String>(context.startVisitedCursors)
                    if (curAfterCursor != null) {
                        visitedWalkCursors.add(curAfterCursor)
                    }
                    var driftedDuringWalk = false

                    while (curPage < targetPage) {
                        val stepResult = executeStreamPageFetch(
                            page = curPage,
                            token = curToken,
                            afterCursor = curAfterCursor,
                            previousPageLogins = curPrevLogins,
                            visitedCursors = visitedWalkCursors,
                            cursorCacheKeySlug = cursorCacheKeySlug,
                            fetchConnection = fetchConnection
                        )
                        if (stepResult.entryCursorDrifted ||
                            (stepResult.reachedExplicitEnd &&
                                stepResult.committedGeneration == null &&
                                stepResult.supersededByNewerRequest)
                        ) {
                            driftedDuringWalk = true
                            break
                        }
                        if (curPage == 1 && stepResult.committedGeneration != null) {
                            walkGeneration = stepResult.committedGeneration
                        }
                        // Case 1: Genuine explicit end of feed (`hasNextPage === false` without errors).
                        if (stepResult.reachedExplicitEnd) {
                            return StreamPageOutcome(emptyList(), hasMore = false)
                        }

                        var nextCursor = stepResult.nextCursor
                        var nextPrevLogins = stepResult.pageLogins
                        var canAcquireWalkToken = stepResult.committedGeneration != null

                        // Case 2: Intermediate walk page returned invalid/errored pageInfo.hasNextPage,
                        // OR claimed `hasNextPage === true` without providing a continuation cursor
                        // (e.g. transient empty `edges: []` with `hasNextPage: true`).
                        // Never silently treat the target page as legitimately empty unless a previously
                        // verified cursor/end marker in the cache already answers `curPage + 1`.
                        if (!stepResult.paginationMetadataValid ||
                            (stepResult.claimedHasNextPage && nextCursor == null)
                        ) {
                            val fallback = synchronized(cacheLock) {
                                val tracker = existingCursorCacheFor(cursorCacheKeySlug)
                                    ?.takeIf { it.instanceId == walkCacheInstanceId }
                                if (tracker == null) {
                                    WalkFallbackCursor.Unavailable
                                } else if (tracker.currentGeneration() != walkGeneration) {
                                    if (tracker.lookupCursor(curPage + 1) != CursorLookup.Missing) {
                                        WalkFallbackCursor.GenerationDrifted
                                    } else {
                                        WalkFallbackCursor.Unavailable
                                    }
                                } else {
                                    when (val cachedNext = tracker.lookupCursor(curPage + 1)) {
                                        is CursorLookup.Found -> WalkFallbackCursor.Found(
                                            cursor = cachedNext.cursor,
                                            verifiedPrevLogins = tracker.cachedLoginsOnPage(curPage)
                                        )
                                        is CursorLookup.ReachedEnd -> WalkFallbackCursor.ReachedEnd
                                        is CursorLookup.Missing -> WalkFallbackCursor.Unavailable
                                    }
                                }
                            }
                            when (fallback) {
                                is WalkFallbackCursor.ReachedEnd -> return StreamPageOutcome(emptyList(), hasMore = false)
                                is WalkFallbackCursor.GenerationDrifted -> {
                                    driftedDuringWalk = true
                                    break
                                }
                                is WalkFallbackCursor.Found -> {
                                    if (fallback.cursor in visitedWalkCursors) {
                                        throw IOException("Twitch 分页游标出现循环回指，无法继续加载下一页")
                                    }
                                    nextCursor = fallback.cursor
                                    if (fallback.verifiedPrevLogins != null) {
                                        nextPrevLogins = fallback.verifiedPrevLogins
                                    }
                                    canAcquireWalkToken = true
                                }
                                is WalkFallbackCursor.Unavailable -> {
                                    val errorMessage = if (stepResult.claimedHasNextPage && nextCursor == null) {
                                        "Twitch 翻页中间页声称存在下一页但缺少有效游标，无法加载目标页"
                                    } else {
                                        "Twitch 翻页中间页分页元数据无效或报错，无法加载目标页"
                                    }
                                    throw IOException(errorMessage)
                                }
                            }
                        }

                        // Case 3: Missing connection without error (e.g. `data.game == null`),
                        // where `paginationMetadataValid == true`, `claimedHasNextPage == false`, and `nextCursor == null`.
                        // If a newer request / cache eviction superseded this walk token while in flight,
                        // re-acquire a fresh PageFetchContext instead of truncating the ColdWalk to emptyList().
                        if (nextCursor == null) {
                            if (stepResult.supersededByNewerRequest) {
                                driftedDuringWalk = true
                                break
                            }
                            return StreamPageOutcome(emptyList(), hasMore = false)
                        }
                        if (!visitedWalkCursors.add(nextCursor)) {
                            throw IOException("Twitch 分页游标出现循环回指，无法继续加载下一页")
                        }
                        curPage++
                        curAfterCursor = nextCursor
                        curPrevLogins = nextPrevLogins
                        val (nextToken, preStepDrifted) = synchronized(cacheLock) {
                            val tracker = existingCursorCacheFor(cursorCacheKeySlug)
                            if (tracker == null || tracker.instanceId != walkCacheInstanceId) {
                                PageFetchToken(
                                    cacheInstanceId = walkCacheInstanceId,
                                    generation = walkGeneration,
                                    page = curPage,
                                    requestSeq = BoundedPageCursorCache.INVALID_REQUEST_SEQ,
                                    entryCursor = nextCursor,
                                    upstreamMembersRevision = BoundedPageCursorCache.INVALID_MEMBERS_REVISION
                                ) to false
                            } else {
                                val candidate = if (!canAcquireWalkToken) {
                                    PageFetchToken(
                                        cacheInstanceId = walkCacheInstanceId,
                                        generation = walkGeneration,
                                        page = curPage,
                                        requestSeq = BoundedPageCursorCache.INVALID_REQUEST_SEQ,
                                        entryCursor = nextCursor,
                                        upstreamMembersRevision = BoundedPageCursorCache.INVALID_MEMBERS_REVISION
                                    )
                                } else {
                                    tracker.acquireWalkStepToken(
                                        page = curPage,
                                        expectedCacheInstanceId = walkCacheInstanceId,
                                        expectedGeneration = walkGeneration,
                                        entryCursor = nextCursor
                                    )
                                }
                                candidate to tracker.hasEntryCursorDrifted(candidate)
                            }
                        }
                        if (preStepDrifted) {
                            driftedDuringWalk = true
                            break
                        }
                        curToken = nextToken
                    }

                    if (driftedDuringWalk) {
                        if (attempt < MAX_CURSOR_DRIFT_RETRIES) continue
                        throw IOException("Twitch 分页游标已变更，请重试")
                    }

                    val finalResult = executeStreamPageFetch(
                        page = targetPage,
                        token = curToken,
                        afterCursor = curAfterCursor,
                        previousPageLogins = curPrevLogins,
                        visitedCursors = visitedWalkCursors,
                        cursorCacheKeySlug = cursorCacheKeySlug,
                        fetchConnection = fetchConnection
                    )
                    if (finalResult.entryCursorDrifted || shouldRetrySupersededEmptyTargetPage(finalResult)) {
                        if (attempt < MAX_CURSOR_DRIFT_RETRIES) continue
                        throw IOException("Twitch 分页游标已变更，请重试")
                    }
                    return toStreamPageOutcome(
                        page = targetPage,
                        token = curToken,
                        cursorCacheKeySlug = cursorCacheKeySlug,
                        result = finalResult
                    )
                }
            }
        }
        throw IOException("Twitch 分页游标已变更，请重试")
    }

    private fun shouldRetrySupersededEmptyTargetPage(result: StreamPageFetchResult): Boolean =
        result.rooms.isEmpty() &&
            result.supersededByNewerRequest &&
            result.committedGeneration == null

    private fun hasTokenEntryCursorDrifted(
        cursorCacheKeySlug: String?,
        token: PageFetchToken
    ): Boolean = synchronized(cacheLock) {
        val tracker = existingCursorCacheFor(cursorCacheKeySlug)
        tracker != null &&
            tracker.instanceId == token.cacheInstanceId &&
            tracker.hasEntryCursorDrifted(token)
    }

    private fun driftedPageFetchResult(): StreamPageFetchResult = StreamPageFetchResult(
        rooms = emptyList(),
        pageLogins = emptySet(),
        nextCursor = null,
        committedGeneration = null,
        reachedExplicitEnd = false,
        paginationMetadataValid = true,
        claimedHasNextPage = false,
        supersededByNewerRequest = false,
        entryCursorDrifted = true
    )

    private suspend fun executeStreamPageFetch(
        page: Int,
        token: PageFetchToken,
        afterCursor: String?,
        previousPageLogins: Set<String>,
        visitedCursors: Set<String> = emptySet(),
        cursorCacheKeySlug: String?,
        fetchConnection: suspend (afterCursor: String?) -> StreamConnectionResponse
    ): StreamPageFetchResult {
        val response: StreamConnectionResponse
        val edges: JsonArray
        val explicitHasNextPage: Boolean?
        val paginationMetadataValid: Boolean
        val hasNextPage: Boolean
        val currentPageLogins: LinkedHashSet<String>
        val rawRooms: ArrayList<LiveRoom>
        var lastCursor = ""
        var lastCursorEdgeIndex = -1
        var lastEdgeIndex = -1
        var lastEdgeCursor = ""
        try {
            response = fetchConnection(afterCursor)
            val streamsConn = response.connection
            if (streamsConn == null) {
                throwIfGraphQlErrorsAffectTarget(
                    root = response.root,
                    targetPathPrefixes = response.targetPathPrefixes,
                    hasUsableResults = false
                )
                coroutineContext.ensureActive()
                var entryCursorDrifted = false
                val supersededByNewerRequest = synchronized(cacheLock) {
                    val tracker = existingCursorCacheFor(cursorCacheKeySlug)
                    if (tracker != null &&
                        tracker.instanceId == token.cacheInstanceId &&
                        tracker.hasEntryCursorDrifted(token)
                    ) {
                        entryCursorDrifted = true
                        false
                    } else {
                        tracker == null || tracker.isTokenSuperseded(token)
                    }
                }
                if (entryCursorDrifted) {
                    return driftedPageFetchResult()
                }
                val pageInfoErrored = hasGraphQlErrorAt(response.root, response.pageInfoPaths)
                return StreamPageFetchResult(
                    rooms = emptyList(),
                    pageLogins = emptySet(),
                    nextCursor = null,
                    committedGeneration = null,
                    reachedExplicitEnd = false,
                    paginationMetadataValid = !pageInfoErrored,
                    claimedHasNextPage = false,
                    supersededByNewerRequest = supersededByNewerRequest
                )
            }
            edges = streamsConn.arrayField("edges") ?: run {
                throwIfGraphQlErrorsAffectTarget(
                    root = response.root,
                    targetPathPrefixes = response.targetPathPrefixes,
                    hasUsableResults = false
                )
                throw IOException("Twitch streams 响应缺少 edges 数组")
            }
            val pageInfoObj = streamsConn.objectField("pageInfo")
            val hasNextPagePrimitive = pageInfoObj?.get("hasNextPage") as? JsonPrimitive
            explicitHasNextPage = if (hasNextPagePrimitive != null && !hasNextPagePrimitive.isString) {
                hasNextPagePrimitive.booleanOrNull
            } else {
                null
            }
            val pageInfoErrored = hasGraphQlErrorAt(response.root, response.pageInfoPaths)
            paginationMetadataValid = explicitHasNextPage != null && !pageInfoErrored
            hasNextPage = paginationMetadataValid && explicitHasNextPage == true

            currentPageLogins = LinkedHashSet(edges.size)
            rawRooms = ArrayList(edges.size)

            for ((edgeIndex, edgeElem) in edges.withIndex()) {
                val edge = edgeElem as? JsonObject ?: continue
                val c = edge.stringField("cursor").takeIf { it.isNotBlank() }.orEmpty()
                lastEdgeIndex = edgeIndex
                lastEdgeCursor = c
                if (c.isNotEmpty()) {
                    lastCursor = c
                    lastCursorEdgeIndex = edgeIndex
                }
                val node = edge.objectField("node") ?: continue
                val room = mapStreamNodeToRoom(node) ?: continue
                if (currentPageLogins.add(room.roomId)) {
                    rawRooms.add(room)
                }
            }

            // Check GraphQL errors targeting the stream container/edges BEFORE updating pagination
            // cursors so partial/empty error responses never poison the cache with EndOfFeed.
            throwIfGraphQlErrorsAffectTarget(
                root = response.root,
                targetPathPrefixes = response.targetPathPrefixes,
                hasUsableResults = currentPageLogins.isNotEmpty()
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            coroutineContext.ensureActive()
            if (hasTokenEntryCursorDrifted(cursorCacheKeySlug, token)) {
                return driftedPageFetchResult()
            }
            throw e
        }

        if (hasNextPage) {
            val missingOrErroredContinuationCursor =
                (lastCursor.isEmpty() &&
                    (edges.isNotEmpty() || hasGraphQlErrorAtEdgeCursor(response.root, response.targetPathPrefixes))) ||
                    (edges.isNotEmpty() && (lastEdgeIndex != edges.lastIndex || lastEdgeCursor.isEmpty())) ||
                    (lastCursorEdgeIndex >= 0 &&
                        hasGraphQlErrorAtEdgeCursor(response.root, response.targetPathPrefixes, lastCursorEdgeIndex))
            if (missingOrErroredContinuationCursor) {
                coroutineContext.ensureActive()
                if (hasTokenEntryCursorDrifted(cursorCacheKeySlug, token)) {
                    return driftedPageFetchResult()
                }
                throw IOException("Twitch 分页响应声称存在下一页但缺少有效游标")
            }
        }

        val reachedExplicitEnd = paginationMetadataValid && explicitHasNextPage == false
        val nextCursor = if (hasNextPage && lastCursor.isNotEmpty()) lastCursor else null

        coroutineContext.ensureActive()

        var entryCursorDrifted = false
        var cyclicCursorDetected = false
        var supersededByNewerRequest = false
        val (effectivePrevLogins, committedGen) = synchronized(cacheLock) {
            val tracker = existingCursorCacheFor(cursorCacheKeySlug)
                ?.takeIf { it.instanceId == token.cacheInstanceId }
            if (tracker != null && tracker.hasEntryCursorDrifted(token)) {
                entryCursorDrifted = true
                emptySet<String>() to null
            } else if (nextCursor != null && (
                    (afterCursor != null && nextCursor == afterCursor) ||
                        nextCursor in visitedCursors ||
                        (tracker != null && tracker.isVisitedUpstreamCursor(page, nextCursor))
                    )
            ) {
                cyclicCursorDetected = true
                emptySet<String>() to null
            } else if (tracker == null) {
                supersededByNewerRequest = true
                previousPageLogins to null
            } else {
                supersededByNewerRequest = tracker.isTokenSuperseded(token)
                val freshPrevLogins = if (page > 1) {
                    tracker.currentPreviousPageLoginsFor(token) ?: previousPageLogins
                } else {
                    emptySet()
                }
                val committed = tracker.recordPageResult(
                    page = page,
                    token = token,
                    logins = currentPageLogins,
                    nextCursor = nextCursor,
                    reachedExplicitEnd = reachedExplicitEnd,
                    paginationMetadataValid = paginationMetadataValid
                )
                freshPrevLogins to committed
            }
        }

        if (entryCursorDrifted) {
            return driftedPageFetchResult()
        }
        if (cyclicCursorDetected) {
            throw IOException("Twitch 分页游标出现循环回指，无法继续加载下一页")
        }

        val rooms = if (page > 1 && effectivePrevLogins.isNotEmpty()) {
            rawRooms.filter { it.roomId !in effectivePrevLogins }
        } else {
            rawRooms
        }

        return StreamPageFetchResult(
            rooms = rooms,
            pageLogins = currentPageLogins,
            nextCursor = nextCursor,
            committedGeneration = committedGen,
            reachedExplicitEnd = reachedExplicitEnd,
            paginationMetadataValid = paginationMetadataValid,
            claimedHasNextPage = hasNextPage,
            supersededByNewerRequest = supersededByNewerRequest,
            entryCursorDrifted = false
        )
    }

    private fun existingCursorCacheFor(slug: String?): BoundedPageCursorCache? {
        if (slug == null) return popularCursors
        return categoryCursorsBySlug[slug]
    }

    private fun cursorCacheFor(slug: String?): BoundedPageCursorCache {
        if (slug == null) return popularCursors
        return categoryCursorsBySlug.getOrPut(slug) {
            BoundedPageCursorCache(maxPages = MAX_CACHED_PAGES)
        }
    }

    private suspend fun fetchPlaybackAccessTokenWithFallback(login: String): PlaybackAccessToken {
        var lastError: Throwable? = null

        // Attempt 1: Raw GQL with playerType = "popout", platform = "web" (zero preroll ads + full quality)
        try {
            requestRawPlaybackToken(login = login, playerType = "popout", platform = "web")?.let {
                return it
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (isTransportUnreachableError(t)) throw t
            lastError = t
        }

        // Attempt 2: Raw GQL with playerType = "embed", platform = "site"
        try {
            requestRawPlaybackToken(login = login, playerType = "embed", platform = "site")?.let {
                return it
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (isTransportUnreachableError(t)) throw t
            lastError = t
        }

        // Attempt 3: PersistedQuery PlaybackAccessToken sha256 fallback
        try {
            requestPersistedPlaybackToken(login = login, playerType = "embed", platform = "site")?.let {
                return it
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (isTransportUnreachableError(t)) throw t
            lastError = t
        }

        throw IllegalStateException(
            "获取 Twitch 播放授权令牌失败 ($login)${lastError?.message?.let { ": $it" }.orEmpty()}",
            lastError
        )
    }

    private suspend fun requestRawPlaybackToken(
        login: String,
        playerType: String,
        platform: String
    ): PlaybackAccessToken? {
        val payload = buildJsonObject {
            put("query", GQL_PLAYBACK_ACCESS_TOKEN)
            putJsonObject("variables") {
                put("login", login)
                put("playerType", playerType)
                put("platform", platform)
            }
        }.toString()
        val root = executeGqlNow(payload)
        return extractPlaybackToken(root)
    }

    private suspend fun requestPersistedPlaybackToken(
        login: String,
        playerType: String,
        platform: String
    ): PlaybackAccessToken? {
        val payload = buildJsonObject {
            put("operationName", "PlaybackAccessToken")
            putJsonObject("extensions") {
                putJsonObject("persistedQuery") {
                    put("version", 1)
                    put("sha256Hash", PERSISTED_QUERY_PLAYBACK_TOKEN_SHA256)
                }
            }
            putJsonObject("variables") {
                put("isLive", true)
                put("login", login)
                put("isVod", false)
                put("vodID", "")
                put("playerType", playerType)
                put("platform", platform)
            }
        }.toString()
        val root = executeGqlNow(payload)
        return extractPlaybackToken(root)
    }

    private fun extractPlaybackToken(root: JsonObject): PlaybackAccessToken? {
        val tokObj = root.objectField("data")?.objectField("streamPlaybackAccessToken") ?: return null
        val value = tokObj.stringField("value")
        val signature = tokObj.stringField("signature").trim()
        if (value.isBlank() || signature.isBlank()) return null
        return PlaybackAccessToken(value = value, signature = signature)
    }

    /**
     * Checks `authorization.forbidden`, `geoblock_reason`, and `private.allowed_to_view` inside
     * the signed `streamPlaybackAccessToken.value` JSON payload and throws a clear Chinese error
     * when the stream is geo-restricted, subscriber-only, or forbidden.
     */
    internal fun verifyTokenPlaybackAllowed(rawTokenValueJson: String) {
        val tokenObj = FlexJson.parseObjectOrNull(rawTokenValueJson) ?: return

        val geoblockReason = tokenObj.stringField("geoblock_reason").trim()
        if (geoblockReason.isNotEmpty()) {
            throw IllegalStateException("该 Twitch 直播间受地区限制无法观看 ($geoblockReason)")
        }

        val authObj = tokenObj.objectField("authorization")
        if (authObj?.booleanField("forbidden") == true) {
            val reason = authObj.stringField("reason").trim()
            val reasonLower = reason.lowercase(Locale.ROOT)
            val message = when {
                reasonLower.contains("geo") || reasonLower.contains("country") ->
                    "该 Twitch 直播间受地区限制无法观看${if (reason.isNotEmpty()) " ($reason)" else ""}"
                reasonLower.contains("sub") || reasonLower.contains("chansub") ->
                    "该 Twitch 直播间仅限订阅者观看${if (reason.isNotEmpty()) " ($reason)" else ""}"
                reason.isNotEmpty() ->
                    "该 Twitch 直播间暂无法观看: $reason"
                else ->
                    "该 Twitch 直播间访问受限，无法观看"
            }
            throw IllegalStateException(message)
        }

        val privateObj = tokenObj.objectField("private")
        if (privateObj != null && privateObj["allowed_to_view"] != null && !privateObj.booleanField("allowed_to_view")) {
            throw IllegalStateException("该 Twitch 直播间仅限订阅者或授权用户观看")
        }
    }

    private data class UsherMasterPlaylistResponse(
        val body: String,
        val effectiveUrl: String
    )

    private suspend fun fetchUsherMasterPlaylist(masterUrl: String, login: String): UsherMasterPlaylistResponse {
        val request = Request.Builder()
            .url(masterUrl)
            .get()
            .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
            .header("Referer", PLAYER_REFERER_HEADER)
            .header("Origin", PLAYER_ORIGIN_HEADER)
            .header("Accept", "application/vnd.apple.mpegurl, application/x-mpegURL, */*")
            .build()

        gqlClient.newCall(request).useCancellable { resp ->
            val bodyText = resp.body.readUtf8Limited(MAX_HLS_PLAYLIST_BYTES, "Twitch Usher Master M3U8")
            when {
                resp.isSuccessful -> {
                    if (!bodyText.trimStart().startsWith("#EXTM3U")) {
                        throw IllegalStateException("Twitch Usher 返回了无效的播放列表 ($login)")
                    }
                    return UsherMasterPlaylistResponse(
                        body = bodyText,
                        effectiveUrl = resp.request.url.toString()
                    )
                }
                resp.code == 404 ->
                    throw RoomUnavailableException(
                        LiveStatus.OFFLINE,
                        "该 Twitch 频道当前未开播 ($login)"
                    )
                resp.code == 403 ->
                    throw IllegalStateException("该 Twitch 直播间受订阅或地区权限限制无法播放 (HTTP 403)")
                else ->
                    throw IOException("获取 Twitch 直播流失败 (HTTP ${resp.code})")
            }
        }
    }

    /**
     * Executes a GraphQL POST against [gqlUrl] using primary WebTV `Client-Id`, automatically
     * retrying once with Android `Client-Id` on HTTP 400/401/403 or GraphQL client-level `errors`.
     *
     * Fast-fails immediately without retrying backup `Client-Id` if transport to [gqlUrl] is unreachable
     * (DNS sinkhole / TCP connect timeout / no route).
     */
    internal suspend fun executeGql(payloadJson: String): JsonObject {
        val retry = checkTransportCircuitBreaker()
        retry?.probe?.withLock {
            // Only the first discovery request probes a failed route after cooldown. Others
            // continue concurrently on success. Playback tokens always go directly to the network.
            if (checkTransportCircuitBreaker() === retry) return executeGqlNow(payloadJson)
        }
        return executeGqlNow(payloadJson)
    }

    private suspend fun executeGqlNow(payloadJson: String): JsonObject {
        val primaryOutcome = checkedGqlAttempt(payloadJson, CLIENT_ID_WEBTV)
        if (primaryOutcome.shouldFallbackToBackupClientId) {
            val backupOutcome = checkedGqlAttempt(payloadJson, CLIENT_ID_ANDROID)
            if (backupOutcome.parsedJson != null && !backupOutcome.hasBlockingGqlErrors) {
                return backupOutcome.parsedJson
            }
            // If backup returned partial data without HTTP error while primary had HTTP error, prefer backup
            if (backupOutcome.parsedJson != null && primaryOutcome.parsedJson == null) {
                if (backupOutcome.hasBlockingGqlErrors) {
                    throw IOException("Twitch GQL 错误: ${backupOutcome.errorSummary}")
                }
                return backupOutcome.parsedJson
            }
            val errMsg = backupOutcome.errorSummary.ifBlank { primaryOutcome.errorSummary }
            throw IOException("Twitch GQL 请求失败: $errMsg")
        }

        return primaryOutcome.parsedJson
            ?: throw IOException("Twitch GQL 请求失败: ${primaryOutcome.errorSummary}")
    }

    private data class GqlAttemptOutcome(
        val httpCode: Int,
        val parsedJson: JsonObject?,
        val hasBlockingGqlErrors: Boolean,
        val shouldFallbackToBackupClientId: Boolean,
        val errorSummary: String
    )

    private suspend fun executeSingleGqlAttempt(payloadJson: String, clientId: String): GqlAttemptOutcome {
        val request = Request.Builder()
            .url(gqlUrl)
            .post(payloadJson.toRequestBody(JSON_MEDIA_TYPE))
            .header("Client-Id", clientId)
            .header("X-Device-Id", deviceId)
            .header("Accept", "application/json")
            .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
            .build()

        gqlClient.newCall(request).useCancellable { resp ->
            val code = resp.code
            val rawBody = resp.body.readUtf8Limited(MAX_GQL_RESPONSE_BYTES, "Twitch GQL")

            if (code == 400 || code == 401 || code == 403) {
                return GqlAttemptOutcome(
                    httpCode = code,
                    parsedJson = null,
                    hasBlockingGqlErrors = true,
                    shouldFallbackToBackupClientId = true,
                    errorSummary = "HTTP $code (${rawBody.take(160)})"
                )
            }

            if (!resp.isSuccessful) {
                return GqlAttemptOutcome(
                    httpCode = code,
                    parsedJson = null,
                    hasBlockingGqlErrors = true,
                    shouldFallbackToBackupClientId = false,
                    errorSummary = "HTTP $code"
                )
            }

            val obj = FlexJson.parseObjectOrNull(rawBody) ?: return GqlAttemptOutcome(
                httpCode = code,
                parsedJson = null,
                hasBlockingGqlErrors = true,
                shouldFallbackToBackupClientId = false,
                errorSummary = "Invalid GQL JSON response"
            )

            val errorsArray = obj.arrayField("errors")
            if (!errorsArray.isNullOrEmpty()) {
                val errMsg = errorsArray.mapNotNull { (it as? JsonObject)?.stringField("message")?.takeIf(String::isNotBlank) }
                    .joinToString("; ")
                    .ifBlank { "Unknown GraphQL error" }
                val dataObj = obj.objectField("data")
                val hasUsableData = dataObj != null && dataObj.values.any { it !is JsonNull }
                val isClientError = isClientLevelGqlError(errMsg) || !hasUsableData
                return GqlAttemptOutcome(
                    httpCode = code,
                    parsedJson = obj,
                    hasBlockingGqlErrors = !hasUsableData || isClientLevelGqlError(errMsg),
                    shouldFallbackToBackupClientId = isClientError,
                    errorSummary = errMsg
                )
            }

            return GqlAttemptOutcome(
                httpCode = code,
                parsedJson = obj,
                hasBlockingGqlErrors = false,
                shouldFallbackToBackupClientId = false,
                errorSummary = ""
            )
        }
    }

    private fun isClientLevelGqlError(message: String): Boolean {
        val lower = message.lowercase(Locale.ROOT)
        return lower.contains("integrity") ||
            lower.contains("client-id") ||
            lower.contains("client id") ||
            lower.contains("unauthorized") ||
            lower.contains("unauthenticated") ||
            lower.contains("forbidden") ||
            lower.contains("bad request") ||
            lower.contains("persistedquery") ||
            lower.contains("service timeout") ||
            lower.contains("service error")
    }

    // -------------------------------------------------------------------------
    // Domain Mapping Helpers
    // -------------------------------------------------------------------------

    private fun parseGameCategoryNode(node: JsonObject): LiveCategory? {
        val slug = node.stringField("slug").trim()
            .ifBlank { node.stringField("name").trim() }
        if (slug.isEmpty()) return null

        val rawName = node.stringField("displayName").trim()
            .ifBlank { node.stringField("name").trim() }
            .ifBlank { slug }
        val iconUrl = resolveTwitchImageTemplate(
            raw = node.stringField("boxArtURL"),
            width = 285,
            height = 380
        )

        return LiveCategory(
            platform = Platform.TWITCH,
            id = slug,
            parentId = CATEGORY_GROUP_ID,
            name = rawName,
            parentName = CATEGORY_GROUP_NAME,
            iconUrl = iconUrl
        )
    }

    private fun mapStreamNodeToRoom(streamNode: JsonObject): LiveRoom? {
        val broadcaster = streamNode.objectField("broadcaster") ?: return null
        val login = broadcaster.stringField("login").trim().lowercase(Locale.ROOT)
        if (!CHANNEL_LOGIN_REGEX.matches(login)) return null

        val channelId = broadcaster.stringField("id").trim()
        val streamerName = broadcaster.stringField("displayName").trim().ifBlank { login }
        val avatarUrl = resolveTwitchImageTemplate(
            raw = broadcaster.stringField("profileImageURL"),
            width = 150,
            height = 150
        )
        val coverUrl = resolveTwitchImageTemplate(
            raw = streamNode.stringField("previewImageURL"),
            width = 640,
            height = 360
        ).ifBlank { avatarUrl }

        val gameObj = streamNode.objectField("game")
        val areaName = gameObj?.stringField("displayName")?.trim()
            ?.ifBlank { gameObj.stringField("name").trim() }
            .orEmpty()

        val streamType = streamNode.stringField("type").trim()
        val status = if (streamType.equals("rerun", ignoreCase = true)) {
            LiveStatus.REPLAY
        } else {
            LiveStatus.LIVE
        }
        val title = streamNode.stringField("title").trim().ifBlank { streamerName }
        val viewers = streamNode.longField("viewersCount").coerceAtLeast(0L)

        return LiveRoom(
            platform = Platform.TWITCH,
            roomId = login,
            realRoomId = login,
            title = title,
            coverUrl = coverUrl,
            streamerName = streamerName,
            streamerAvatar = avatarUrl,
            areaName = areaName,
            viewerCount = viewers,
            status = status,
            extraData = if (channelId.isNotEmpty()) mapOf("channelId" to channelId) else emptyMap()
        )
    }

    private fun mapUserNodeToRoom(userNode: JsonObject, requireExists: Boolean): LiveRoom? {
        val login = userNode.stringField("login").trim().lowercase(Locale.ROOT)
        if (!CHANNEL_LOGIN_REGEX.matches(login)) {
            if (requireExists) throw IllegalArgumentException("无效的 Twitch 频道响应")
            return null
        }

        val channelId = userNode.stringField("id").trim()
        val streamerName = userNode.stringField("displayName").trim().ifBlank { login }
        val description = userNode.stringField("description").trim()
        val avatarUrl = resolveTwitchImageTemplate(
            raw = userNode.stringField("profileImageURL"),
            width = 300,
            height = 300
        )
        val offlineImage = resolveTwitchImageTemplate(
            raw = userNode.stringField("offlineImageURL"),
            width = 640,
            height = 360
        )

        val broadcastSettings = userNode.objectField("broadcastSettings")
        val settingsTitle = broadcastSettings?.stringField("title")?.trim().orEmpty()
        val settingsGame = extractGameName(broadcastSettings?.objectField("game"))

        val lastBroadcast = userNode.objectField("lastBroadcast")
        val lastBroadcastTitle = lastBroadcast?.stringField("title")?.trim().orEmpty()
        val lastBroadcastGame = extractGameName(lastBroadcast?.objectField("game"))

        val streamObj = userNode.objectField("stream")
        val extra = if (channelId.isNotEmpty()) mapOf("channelId" to channelId) else emptyMap()

        return if (streamObj != null) {
            val streamType = streamObj.stringField("type").trim()
            val status = if (streamType.equals("rerun", ignoreCase = true)) {
                LiveStatus.REPLAY
            } else {
                LiveStatus.LIVE
            }
            val title = streamObj.stringField("title").trim()
                .ifBlank { settingsTitle }
                .ifBlank { lastBroadcastTitle }
                .ifBlank { streamerName }
            val coverUrl = resolveTwitchImageTemplate(
                raw = streamObj.stringField("previewImageURL"),
                width = 640,
                height = 360
            ).ifBlank { offlineImage }.ifBlank { avatarUrl }
            val areaName = extractGameName(streamObj.objectField("game"))
                .ifBlank { settingsGame }
                .ifBlank { lastBroadcastGame }
            val viewers = streamObj.longField("viewersCount").coerceAtLeast(0L)

            LiveRoom(
                platform = Platform.TWITCH,
                roomId = login,
                realRoomId = login,
                title = title,
                coverUrl = coverUrl,
                streamerName = streamerName,
                streamerAvatar = avatarUrl,
                areaName = areaName,
                viewerCount = viewers,
                status = status,
                introduction = description,
                extraData = extra
            )
        } else {
            val title = settingsTitle
                .ifBlank { lastBroadcastTitle }
                .ifBlank { description }
                .ifBlank { streamerName }
            val coverUrl = offlineImage.ifBlank { avatarUrl }
            val areaName = settingsGame.ifBlank { lastBroadcastGame }

            LiveRoom(
                platform = Platform.TWITCH,
                roomId = login,
                realRoomId = login,
                title = title,
                coverUrl = coverUrl,
                streamerName = streamerName,
                streamerAvatar = avatarUrl,
                areaName = areaName,
                viewerCount = 0L,
                status = LiveStatus.OFFLINE,
                introduction = description,
                extraData = extra
            )
        }
    }

    private fun extractGameName(gameObj: JsonObject?): String {
        if (gameObj == null) return ""
        return gameObj.stringField("displayName").trim()
            .ifBlank { gameObj.stringField("name").trim() }
    }

    private fun statusSortRank(status: LiveStatus): Int = when (status) {
        LiveStatus.LIVE -> 2
        LiveStatus.REPLAY -> 1
        LiveStatus.OFFLINE -> 0
    }

    // -------------------------------------------------------------------------
    // Bounded Cursor Pagination State
    // -------------------------------------------------------------------------

    private sealed interface CachedPageCursor {
        data class Cursor(val value: String) : CachedPageCursor
        data object EndOfFeed : CachedPageCursor
    }

    private sealed interface CursorLookup {
        data class Found(val cursor: String) : CursorLookup
        data object ReachedEnd : CursorLookup
        data object Missing : CursorLookup
    }

    private data class PageFetchToken(
        val cacheInstanceId: Long,
        val generation: Long,
        val page: Int,
        val requestSeq: Long,
        val entryCursor: String?,
        val upstreamMembersRevision: Long
    )

    private sealed interface PageFetchContext {
        data class FirstPage(val token: PageFetchToken) : PageFetchContext
        data class CachedPage(
            val afterCursor: String,
            val previousPageLogins: Set<String>,
            val upstreamCursors: Set<String>,
            val token: PageFetchToken
        ) : PageFetchContext
        data class ColdWalk(
            val generation: Long,
            val startWalkPage: Int,
            val startAfterCursor: String?,
            val startPreviousLogins: Set<String>,
            val startVisitedCursors: Set<String>,
            val startToken: PageFetchToken
        ) : PageFetchContext
        data object ReachedEnd : PageFetchContext
        data object Unreachable : PageFetchContext
    }

    private data class PageMembersSnapshot(
        val logins: Set<String>,
        val revision: Long
    )

    private class BoundedPageCursorCache(private val maxPages: Int) {
        val instanceId: Long = globalCacheInstanceSeq.incrementAndGet()
        private var committedGeneration: Long = 0L
        private var latestPage1Seq: Long = 0L
        private val latestPageRequestSeq = object : LinkedHashMap<Int, Long>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Long>?): Boolean =
                size > maxPages * 2
        }
        private val nextCursorByTargetPage = object : LinkedHashMap<Int, CachedPageCursor>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, CachedPageCursor>?): Boolean =
                size > maxPages
        }
        private val visitedCursorTargetPageByCursor = LinkedHashMap<String, Int>(64)
        private val membersByPage = object : LinkedHashMap<Int, PageMembersSnapshot>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, PageMembersSnapshot>?): Boolean =
                size > maxPages
        }

        private fun cursorValueAt(targetPage: Int): String? =
            (nextCursorByTargetPage[targetPage] as? CachedPageCursor.Cursor)?.value

        fun acquirePageFetchContext(targetPage: Int): PageFetchContext {
            if (targetPage <= 1) {
                val seq = globalRequestSeq.incrementAndGet()
                latestPage1Seq = seq
                return PageFetchContext.FirstPage(
                    token = PageFetchToken(
                        cacheInstanceId = instanceId,
                        generation = committedGeneration,
                        page = 1,
                        requestSeq = seq,
                        entryCursor = null,
                        upstreamMembersRevision = NO_MEMBERS_REVISION
                    )
                )
            }
            if (isAtOrPastEnd(targetPage)) {
                return PageFetchContext.ReachedEnd
            }
            return when (val lookup = lookupCursor(targetPage)) {
                is CursorLookup.ReachedEnd -> PageFetchContext.ReachedEnd
                is CursorLookup.Found -> {
                    val seq = globalRequestSeq.incrementAndGet()
                    latestPageRequestSeq[targetPage] = seq
                    PageFetchContext.CachedPage(
                        afterCursor = lookup.cursor,
                        previousPageLogins = loginsOnPage(targetPage - 1),
                        upstreamCursors = upstreamCursorsUpTo(targetPage),
                        token = PageFetchToken(
                            cacheInstanceId = instanceId,
                            generation = committedGeneration,
                            page = targetPage,
                            requestSeq = seq,
                            entryCursor = lookup.cursor,
                            upstreamMembersRevision = membersRevisionOnPage(targetPage - 1)
                        )
                    )
                }
                is CursorLookup.Missing -> {
                    val startWalkPage = highestKnownPageBelow(targetPage)
                    if (targetPage - startWalkPage > MAX_COLD_PAGE_WALK) {
                        return PageFetchContext.Unreachable
                    }
                    val startCursor = if (startWalkPage == 1) {
                        null
                    } else {
                        when (val st = lookupCursor(startWalkPage)) {
                            is CursorLookup.Found -> st.cursor
                            else -> return PageFetchContext.ReachedEnd
                        }
                    }
                    val seq = globalRequestSeq.incrementAndGet()
                    if (startWalkPage == 1) {
                        latestPage1Seq = seq
                    } else {
                        latestPageRequestSeq[startWalkPage] = seq
                    }
                    PageFetchContext.ColdWalk(
                        generation = committedGeneration,
                        startWalkPage = startWalkPage,
                        startAfterCursor = startCursor,
                        startPreviousLogins = if (startWalkPage > 1) loginsOnPage(startWalkPage - 1) else emptySet(),
                        startVisitedCursors = upstreamCursorsUpTo(startWalkPage),
                        startToken = PageFetchToken(
                            cacheInstanceId = instanceId,
                            generation = committedGeneration,
                            page = startWalkPage,
                            requestSeq = seq,
                            entryCursor = startCursor,
                            upstreamMembersRevision = if (startWalkPage > 1) {
                                membersRevisionOnPage(startWalkPage - 1)
                            } else {
                                NO_MEMBERS_REVISION
                            }
                        )
                    )
                }
            }
        }

        fun acquireWalkStepToken(
            page: Int,
            expectedCacheInstanceId: Long,
            expectedGeneration: Long,
            entryCursor: String
        ): PageFetchToken {
            if (instanceId != expectedCacheInstanceId ||
                committedGeneration != expectedGeneration ||
                cursorValueAt(page) != entryCursor
            ) {
                return PageFetchToken(
                    cacheInstanceId = expectedCacheInstanceId,
                    generation = expectedGeneration,
                    page = page,
                    requestSeq = INVALID_REQUEST_SEQ,
                    entryCursor = entryCursor,
                    upstreamMembersRevision = INVALID_MEMBERS_REVISION
                )
            }
            val seq = globalRequestSeq.incrementAndGet()
            latestPageRequestSeq[page] = seq
            return PageFetchToken(
                cacheInstanceId = instanceId,
                generation = expectedGeneration,
                page = page,
                requestSeq = seq,
                entryCursor = entryCursor,
                upstreamMembersRevision = membersRevisionOnPage(page - 1)
            )
        }

        fun currentGeneration(): Long = committedGeneration

        fun lookupCursor(targetPage: Int): CursorLookup = when (val cached = nextCursorByTargetPage[targetPage]) {
            null -> CursorLookup.Missing
            is CachedPageCursor.EndOfFeed -> CursorLookup.ReachedEnd
            is CachedPageCursor.Cursor -> CursorLookup.Found(cached.value)
        }

        fun isAtOrPastEnd(targetPage: Int): Boolean =
            targetPage > MAX_SUPPORTED_PAGINATION_PAGE ||
                hasCommittedEndAtOrBefore(targetPage)

        private fun hasCommittedEndAtOrBefore(targetPage: Int): Boolean =
            nextCursorByTargetPage.entries.any { (page, cursor) ->
                page <= targetPage && cursor is CachedPageCursor.EndOfFeed
            }

        fun authoritativeContinuationAfter(
            page: Int,
            token: PageFetchToken
        ): AuthoritativeContinuation {
            if (instanceId != token.cacheInstanceId) {
                return AuthoritativeContinuation.UNKNOWN
            }
            val nextPage = page + 1
            if (committedGeneration == token.generation) {
                if (page > 1 &&
                    token.entryCursor != null &&
                    cursorValueAt(page) != token.entryCursor
                ) {
                    return AuthoritativeContinuation.UNKNOWN
                }
                return continuationAtNextPage(nextPage)
            }
            if (committedGeneration > token.generation) {
                return if (page == 1) {
                    continuationAtNextPage(2)
                } else if (token.entryCursor != null && cursorValueAt(page) == token.entryCursor) {
                    continuationAtNextPage(nextPage)
                } else {
                    AuthoritativeContinuation.UNKNOWN
                }
            }
            return AuthoritativeContinuation.UNKNOWN
        }

        private fun continuationAtNextPage(nextPage: Int): AuthoritativeContinuation {
            if (hasCommittedEndAtOrBefore(nextPage)) {
                return AuthoritativeContinuation.CONFIRMED_END
            }
            return when (lookupCursor(nextPage)) {
                is CursorLookup.Found -> AuthoritativeContinuation.HAS_NEXT_CURSOR
                is CursorLookup.ReachedEnd -> AuthoritativeContinuation.CONFIRMED_END
                is CursorLookup.Missing -> AuthoritativeContinuation.UNKNOWN
            }
        }

        fun isVisitedUpstreamCursor(page: Int, candidateNextCursor: String): Boolean {
            val seenAtTargetPage = visitedCursorTargetPageByCursor[candidateNextCursor]
            if (seenAtTargetPage != null && seenAtTargetPage <= page) return true
            return nextCursorByTargetPage.entries.any { (p, cursor) ->
                p <= page && cursor is CachedPageCursor.Cursor && cursor.value == candidateNextCursor
            }
        }

        fun upstreamCursorsUpTo(page: Int): Set<String> {
            if (page <= 1) return emptySet()
            if (visitedCursorTargetPageByCursor.isEmpty() && nextCursorByTargetPage.isEmpty()) {
                return emptySet()
            }
            val cursors = LinkedHashSet<String>()
            for ((cursor, targetPage) in visitedCursorTargetPageByCursor.entries) {
                if (targetPage <= page) {
                    cursors.add(cursor)
                }
            }
            for ((p, cursor) in nextCursorByTargetPage.entries) {
                if (p <= page && cursor is CachedPageCursor.Cursor) {
                    cursors.add(cursor.value)
                }
            }
            return cursors
        }

        fun highestKnownPageBelow(targetPage: Int): Int {
            var best = 1
            for ((p, cursor) in nextCursorByTargetPage.entries) {
                if (p in 2 until targetPage && cursor is CachedPageCursor.Cursor && p > best) {
                    best = p
                }
            }
            return best
        }

        fun loginsOnPage(page: Int): Set<String> = membersByPage[page]?.logins.orEmpty()

        fun cachedLoginsOnPage(page: Int): Set<String>? = membersByPage[page]?.logins

        private fun membersRevisionOnPage(page: Int): Long =
            membersByPage[page]?.revision ?: NO_MEMBERS_REVISION

        fun hasEntryCursorDrifted(token: PageFetchToken): Boolean =
            token.page > 1 &&
                token.entryCursor != null &&
                cursorValueAt(token.page) != token.entryCursor

        fun isTokenSuperseded(token: PageFetchToken): Boolean {
            if (token.cacheInstanceId != instanceId) return true
            if (token.requestSeq == INVALID_REQUEST_SEQ) return true
            return if (token.page == 1) {
                token.requestSeq != latestPage1Seq || committedGeneration > token.generation
            } else {
                token.generation != committedGeneration ||
                    latestPageRequestSeq[token.page] != token.requestSeq ||
                    token.entryCursor == null ||
                    cursorValueAt(token.page) != token.entryCursor ||
                    token.upstreamMembersRevision == INVALID_MEMBERS_REVISION ||
                    membersRevisionOnPage(token.page - 1) != token.upstreamMembersRevision
            }
        }

        fun currentPreviousPageLoginsFor(token: PageFetchToken): Set<String>? {
            val prevPage = token.page - 1
            if (prevPage < 1) return null
            val entryCursor = token.entryCursor ?: return null
            if (cursorValueAt(token.page) != entryCursor) return null
            return membersByPage[prevPage]?.logins
        }

        fun recordPageResult(
            page: Int,
            token: PageFetchToken,
            logins: Set<String>,
            nextCursor: String?,
            reachedExplicitEnd: Boolean,
            paginationMetadataValid: Boolean = true
        ): Long? {
            if (token.cacheInstanceId != instanceId || token.requestSeq == INVALID_REQUEST_SEQ) {
                return null
            }
            if (!paginationMetadataValid || (nextCursor == null && !reachedExplicitEnd)) {
                // Neither a valid continuation cursor nor a valid explicit end signal was present:
                // preserve any previously verified generation, cursors, members, and request seqs
                // (and avoid committing incomplete pagination state or fake EndOfFeed on cold start).
                return null
            }
            if (page == 1) {
                if (token.page != 1 || token.requestSeq != latestPage1Seq) return null
                committedGeneration++
                latestPageRequestSeq.clear()
                nextCursorByTargetPage.clear()
                visitedCursorTargetPageByCursor.clear()
                membersByPage.clear()
                membersByPage[1] = PageMembersSnapshot(
                    logins = logins,
                    revision = globalMembersRevisionSeq.incrementAndGet()
                )
                if (!reachedExplicitEnd && nextCursor != null) {
                    nextCursorByTargetPage[2] = CachedPageCursor.Cursor(nextCursor)
                    visitedCursorTargetPageByCursor[nextCursor] = 2
                } else {
                    nextCursorByTargetPage[2] = CachedPageCursor.EndOfFeed
                }
                return committedGeneration
            }

            if (token.page != page) return null
            if (token.generation != committedGeneration) return null
            if (latestPageRequestSeq[page] != token.requestSeq) return null
            if (token.entryCursor == null || cursorValueAt(page) != token.entryCursor) return null
            if (token.upstreamMembersRevision == INVALID_MEMBERS_REVISION ||
                membersRevisionOnPage(page - 1) != token.upstreamMembersRevision
            ) {
                return null
            }

            val targetNextPage = page + 1
            val newNextValue: CachedPageCursor = if (!reachedExplicitEnd && nextCursor != null) {
                CachedPageCursor.Cursor(nextCursor)
            } else {
                CachedPageCursor.EndOfFeed
            }

            val previousSnapshot = membersByPage[page]
            val membersChanged = previousSnapshot == null || previousSnapshot.logins != logins
            val effectiveRevision = if (membersChanged) {
                globalMembersRevisionSeq.incrementAndGet()
            } else {
                previousSnapshot.revision
            }
            membersByPage[page] = PageMembersSnapshot(logins = logins, revision = effectiveRevision)

            val previousNextValue = nextCursorByTargetPage[targetNextPage]
            val nextCursorChanged = previousNextValue != newNextValue
            if (targetNextPage <= MAX_SUPPORTED_PAGINATION_PAGE || newNextValue is CachedPageCursor.EndOfFeed) {
                nextCursorByTargetPage[targetNextPage] = newNextValue
            } else {
                nextCursorByTargetPage.remove(targetNextPage)
            }
            if (nextCursorChanged || membersChanged) {
                nextCursorByTargetPage.keys.removeAll { it > targetNextPage }
                membersByPage.keys.removeAll { it >= targetNextPage }
                latestPageRequestSeq.keys.removeAll { it >= targetNextPage }
                visitedCursorTargetPageByCursor.entries.removeAll { (_, targetP) ->
                    targetP > targetNextPage || (nextCursorChanged && targetP == targetNextPage)
                }
            }
            if (newNextValue is CachedPageCursor.Cursor &&
                targetNextPage <= MAX_SUPPORTED_PAGINATION_PAGE &&
                (newNextValue.value in visitedCursorTargetPageByCursor ||
                    visitedCursorTargetPageByCursor.size < MAX_GENERATION_CURSOR_HISTORY)
            ) {
                visitedCursorTargetPageByCursor[newNextValue.value] = targetNextPage
            }
            return committedGeneration
        }

        fun clear() {
            committedGeneration++
            latestPage1Seq = globalRequestSeq.incrementAndGet()
            latestPageRequestSeq.clear()
            nextCursorByTargetPage.clear()
            visitedCursorTargetPageByCursor.clear()
            membersByPage.clear()
        }

        companion object {
            const val INVALID_REQUEST_SEQ = -1L
            const val NO_MEMBERS_REVISION = 0L
            const val INVALID_MEMBERS_REVISION = -1L
            private val globalCacheInstanceSeq = AtomicLong(0L)
            private val globalRequestSeq = AtomicLong(0L)
            private val globalMembersRevisionSeq = AtomicLong(0L)
        }
    }

    companion object {
        const val DEFAULT_GQL_URL = "https://gql.twitch.tv/gql"
        const val DEFAULT_USHER_BASE_URL = "https://usher.ttvnw.net"
        const val DEFAULT_IRC_WS_URL = "wss://irc-ws.chat.twitch.tv:443"

        const val CLIENT_ID_WEBTV = "ue6666qo983tsx6so1t0vnawi233wa"
        const val CLIENT_ID_ANDROID = "kd1unb4b3q4t58fwlpcbzcbnm76a8fp"
        const val PERSISTED_QUERY_PLAYBACK_TOKEN_SHA256 =
            "ed230aa1e33e07eebb8928504583da78a5173989fadfb1ac94be06a04f3cdbe9"
        const val DETERMINISTIC_GAMES_CURSOR_30 = "eyJzIjozMCwiZCI6ZmFsc2UsInQiOnRydWV9"

        internal const val GQL_CONNECT_TIMEOUT_MS = 5_000L
        internal const val GQL_READ_TIMEOUT_MS = 8_000L
        internal const val GQL_WRITE_TIMEOUT_MS = 8_000L
        internal const val TRANSPORT_CIRCUIT_BREAKER_MS = 15_000L
        private const val MAX_TRANSPORT_COOLDOWN_MS = 60_000L
        private const val TRANSPORT_RETRY_HISTORY_MS = 120_000L
        internal const val TRANSPORT_CIRCUIT_BREAKER_MESSAGE =
            "暂时无法连接 Twitch，请稍后重试或切换网络"

        internal fun isTransportUnreachableError(t: Throwable): Boolean {
            if (t is CancellationException) return false
            var cur: Throwable? = t
            var depth = 0
            while (cur != null && depth < 8) {
                if (cur is CancellationException) return false
                when (cur) {
                    is ConnectException,
                    is UnknownHostException,
                    is NoRouteToHostException,
                    is SocketTimeoutException -> return true
                    is InterruptedIOException -> {
                        val msg = cur.message?.lowercase(Locale.ROOT).orEmpty()
                        if (msg.isEmpty() || msg.contains("timeout") || msg.contains("timed out") || msg.contains("connect")) {
                            return true
                        }
                    }
                }
                cur = cur.cause
                depth++
            }
            return false
        }

        private const val PLAYER_REFERER_HEADER = "https://player.twitch.tv/"
        private const val PLAYER_ORIGIN_HEADER = "https://player.twitch.tv"
        private const val DEFAULT_LINE_ID = "ttvnw_hls"

        private const val CATEGORY_GROUP_ID = "twitch_top"
        private const val CATEGORY_GROUP_NAME = "热门品类"

        private const val STREAMS_PAGE_SIZE = 24
        private const val CATEGORIES_PAGE_SIZE = 30
        private const val TOP_CATEGORIES_TARGET_COUNT = 60
        private const val SEARCH_PAGE_SIZE = 20

        private const val CATEGORIES_CACHE_TTL_MS = 10 * 60 * 1_000L
        private const val MAX_CACHED_PAGES = 16
        internal const val MAX_GENERATION_CURSOR_HISTORY = 256
        private const val MAX_SUPPORTED_PAGINATION_PAGE = MAX_GENERATION_CURSOR_HISTORY + 1
        private const val MAX_CACHED_CATEGORY_SLUGS = 8
        private const val MAX_COLD_PAGE_WALK = 5
        private const val MAX_CURSOR_DRIFT_RETRIES = 2
        private const val MAX_GQL_RESPONSE_BYTES = 2 * 1024 * 1024
        private const val MAX_HLS_PLAYLIST_BYTES = 512 * 1024

        private const val DEVICE_ID_ALPHABET = "0123456789abcdefghijklmnopqrstuvwxyz"
        private const val DEVICE_ID_LENGTH = 32

        private val CHANNEL_LOGIN_REGEX = Regex("^[a-z0-9_]{2,25}$")
        private val TWITCH_PLAYER_URL_REGEX = Regex(
            """player\.twitch\.tv/?\?(?:[^\s#]*?&)?channel=([A-Za-z0-9_]{2,25})(?:[&#\s]|$)""",
            RegexOption.IGNORE_CASE
        )
        private val TWITCH_CHANNEL_URL_REGEX = Regex(
            """(?:^|https?://)(?:(?:www\.|m\.|go\.)?twitch\.tv)/(?:(?:popout|moderator)/)?([A-Za-z0-9_]{2,25})(?:[/?#\s]|$)""",
            RegexOption.IGNORE_CASE
        )
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private const val GQL_POPULAR_STREAMS =
            "query PopularStreams(\$first: Int!, \$after: Cursor) { " +
                "streams(first: \$first, after: \$after) { " +
                "pageInfo { hasNextPage } " +
                "edges { cursor node { id title type viewersCount previewImageURL(width: 640, height: 360) " +
                "broadcaster { id login displayName profileImageURL(width: 150) } " +
                "game { id slug name displayName } } } } }"

        private const val GQL_TOP_CATEGORIES =
            "query TopCategories(\$first: Int!, \$after: Cursor) { " +
                "games(first: \$first, after: \$after) { " +
                "pageInfo { hasNextPage } " +
                "edges { cursor node { id slug name displayName boxArtURL(width: 285, height: 380) } } } }"

        private const val GQL_CATEGORY_STREAMS =
            "query CategoryStreams(\$slug: String, \$first: Int!, \$after: Cursor) { " +
                "game(slug: \$slug) { id slug displayName " +
                "streams(first: \$first, after: \$after) { " +
                "pageInfo { hasNextPage } " +
                "edges { cursor node { id title type viewersCount previewImageURL(width: 640, height: 360) " +
                "broadcaster { id login displayName profileImageURL(width: 150) } " +
                "game { id slug name displayName } } } } } }"

        private const val GQL_SEARCH_CHANNELS =
            "query SearchChannels(\$query: String!, \$cursor: String, \$limit: Int!) { " +
                "searchFor(userQuery: \$query, platform: \"web\", target: { index: CHANNEL, cursor: \$cursor, limit: \$limit }) { " +
                "channels { cursor edges { item { ... on User { " +
                "id login displayName description profileImageURL(width: 150) " +
                "broadcastSettings { title game { id slug name displayName } } " +
                "stream { id title type viewersCount previewImageURL(width: 640, height: 360) " +
                "game { id slug name displayName } } } } } } } }"

        private const val GQL_USER_DETAIL_SELECTION =
            "id login displayName description profileImageURL(width: 300) offlineImageURL " +
                "broadcastSettings { title game { id slug name displayName } } " +
                "lastBroadcast { id title startedAt game { id slug name displayName } } " +
                "stream { id title type viewersCount createdAt previewImageURL(width: 640, height: 360) " +
                "game { id slug name displayName } }"

        private const val GQL_ROOM_DETAIL =
            "query RoomDetail(\$login: String!) { user(login: \$login) { $GQL_USER_DETAIL_SELECTION } }"

        private const val BATCH_ROOM_STATUS_CHUNK_SIZE = 15

        internal fun buildBatchRoomDetailPayload(logins: List<String>): String {
            require(logins.isNotEmpty())
            val varDefs = logins.indices.joinToString(", ") { i -> "\$l$i: String!" }
            val fields = logins.indices.joinToString(" ") { i ->
                "u$i: user(login: \$l$i) { $GQL_USER_DETAIL_SELECTION }"
            }
            val query = "query BatchRoomDetail($varDefs) { $fields }"
            return buildJsonObject {
                put("query", query)
                putJsonObject("variables") {
                    for ((idx, login) in logins.withIndex()) {
                        put("l$idx", login)
                    }
                }
            }.toString()
        }

        private const val GQL_PLAYBACK_ACCESS_TOKEN =
            "query PlaybackToken(\$login: String!, \$playerType: String!, \$platform: String!) { " +
                "streamPlaybackAccessToken(channelName: \$login, params: { platform: \$platform, playerBackend: \"mediaplayer\", playerType: \$playerType }) { " +
                "value signature } }"

        private const val GQL_VIEWER_COUNT =
            "query ViewerCount(\$login: String!) { user(login: \$login) { stream { viewersCount } } }"

        private fun extractTwitchLoginFromUrlOrPrefixed(trimmed: String): String? {
            val parsedTarget = RoomInputParser.parseUrlOrPrefixed(trimmed)
            if (parsedTarget != null) {
                return if (parsedTarget.platform == Platform.TWITCH) {
                    parsedTarget.roomId.lowercase(Locale.ROOT)
                } else {
                    null
                }
            }
            TWITCH_PLAYER_URL_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.let { ch ->
                val lower = ch.lowercase(Locale.ROOT)
                if (lower !in RoomInputParser.TWITCH_RESERVED_PATHS) return lower
            }
            TWITCH_CHANNEL_URL_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.let { ch ->
                val lower = ch.lowercase(Locale.ROOT)
                if (lower !in RoomInputParser.TWITCH_RESERVED_PATHS) return lower
            }
            return null
        }

        /**
         * Normalizes a raw Twitch channel login, prefixed command (`twitch:shroud`), or full Twitch URL
         * (`https://www.twitch.tv/shroud`, `https://player.twitch.tv/?channel=shroud`) into a validated
         * lowercase `^[a-z0-9_]{2,25}$` login.
         */
        fun normalizeChannelLogin(rawRoomId: String): String {
            val trimmed = rawRoomId.trim()
            if (trimmed.isEmpty()) {
                throw IllegalArgumentException("Twitch 频道名不能为空")
            }
            val parsedTarget = RoomInputParser.parseUrlOrPrefixed(trimmed)
            if (parsedTarget != null && parsedTarget.platform != Platform.TWITCH) {
                throw IllegalArgumentException("非 Twitch 直播间地址: $rawRoomId")
            }
            val extractedUrlLogin = extractTwitchLoginFromUrlOrPrefixed(trimmed)
            val candidate = (extractedUrlLogin ?: trimmed.removePrefix("@").removePrefix("#"))
                .trim()
                .lowercase(Locale.ROOT)
            if (!CHANNEL_LOGIN_REGEX.matches(candidate)) {
                throw IllegalArgumentException("无效的 Twitch 频道名: $rawRoomId")
            }
            return candidate
        }

        internal fun generateDeviceId(): String {
            val rng = SecureRandom()
            val chars = CharArray(DEVICE_ID_LENGTH) {
                DEVICE_ID_ALPHABET[rng.nextInt(DEVICE_ID_ALPHABET.length)]
            }
            return String(chars)
        }

        private fun urlEncodeComponent(raw: String): String =
            URLEncoder.encode(raw, StandardCharsets.UTF_8.name()).replace("+", "%20")

        // Leaf consumed containers only: errorPath.isPrefixOf(target) matches any ancestor
        // (e.g. ["searchFor"], ["searchFor", "channels"]), while target.isPrefixOf(errorPath)
        // matches ONLY descendants of the consumed list/item container and never rejects
        // valid empty `edges: []` due to errors on unused sibling fields like `cursor`.
        private val POPULAR_STREAMS_ERROR_PATHS = listOf(
            listOf("streams", "edges")
        )
        private val POPULAR_PAGE_INFO_ERROR_PATHS = listOf(
            listOf("streams", "pageInfo")
        )
        private val CATEGORY_STREAMS_ERROR_PATHS = listOf(
            listOf("game", "streams", "edges")
        )
        private val CATEGORY_PAGE_INFO_ERROR_PATHS = listOf(
            listOf("game", "streams", "pageInfo")
        )
        private val SEARCH_CHANNELS_ERROR_PATHS = listOf(
            listOf("searchFor", "channels", "edges")
        )
        private val CATEGORIES_ERROR_PATHS = listOf(
            listOf("games", "edges"),
            listOf("directoriesWithTags", "edges")
        )
        private val ROOM_DETAIL_ERROR_PATHS = listOf(
            listOf("user")
        )

        internal fun throwIfGraphQlErrorsAffectTarget(
            root: JsonObject,
            targetPathPrefixes: List<List<String>>,
            hasUsableResults: Boolean
        ) {
            val errorsArray = root.arrayField("errors")
            if (errorsArray.isNullOrEmpty()) return

            val blockingMessages = ArrayList<String>(errorsArray.size)
            for (errElem in errorsArray) {
                val errObj = errElem as? JsonObject
                val message = errObj?.stringField("message")?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: (errElem as? JsonPrimitive)?.content?.trim()?.takeIf { it.isNotEmpty() }
                    ?: "Unknown GraphQL error"
                val errorPath = extractGraphQlErrorPath(errObj)

                val isBlocking = if (errorPath.isEmpty()) {
                    !hasUsableResults
                } else {
                    val hitsTargetContainer = targetPathPrefixes.any { target ->
                        errorPath == target || errorPath.isPrefixOf(target)
                    }
                    val hitsTargetDescendant = targetPathPrefixes.any { target ->
                        target.isPrefixOf(errorPath)
                    }
                    hitsTargetContainer || (hitsTargetDescendant && !hasUsableResults)
                }

                if (isBlocking) {
                    blockingMessages.add(message)
                }
            }

            if (blockingMessages.isNotEmpty()) {
                throw IOException("Twitch GQL 错误: ${blockingMessages.joinToString("; ")}")
            }
        }

        private fun hasGraphQlErrorAt(
            root: JsonObject,
            targetPathPrefixes: List<List<String>>
        ): Boolean {
            val errorsArray = root.arrayField("errors")
            if (errorsArray.isNullOrEmpty()) return false
            for (errElem in errorsArray) {
                val errorPath = extractGraphQlErrorPath(errElem as? JsonObject)
                if (errorPath.isEmpty()) continue
                if (targetPathPrefixes.any { target ->
                        errorPath == target || errorPath.isPrefixOf(target) || target.isPrefixOf(errorPath)
                    }
                ) {
                    return true
                }
            }
            return false
        }

        private fun hasGraphQlErrorAtEdgeCursor(
            root: JsonObject?,
            targetPathPrefixes: List<List<String>>,
            edgeIndex: Int? = null
        ): Boolean {
            val errorsArray = root?.arrayField("errors")
            if (errorsArray.isNullOrEmpty()) return false
            for (errElem in errorsArray) {
                val errorPath = extractGraphQlErrorPath(errElem as? JsonObject)
                if (errorPath.isEmpty()) continue
                for (targetPrefix in targetPathPrefixes) {
                    val edgesPrefix = if (targetPrefix.lastOrNull() == "edges") {
                        targetPrefix
                    } else {
                        targetPrefix + "edges"
                    }
                    if (errorPath.size < edgesPrefix.size + 2) continue
                    if (!edgesPrefix.isPrefixOf(errorPath)) continue
                    val idx = errorPath[edgesPrefix.size].toIntOrNull() ?: continue
                    if (idx < 0) continue
                    if (edgeIndex != null && idx != edgeIndex) continue
                    if (errorPath[edgesPrefix.size + 1] == "cursor") {
                        return true
                    }
                }
            }
            return false
        }

        private fun extractGraphQlErrorPath(errObj: JsonObject?): List<String> {
            val rawPath = errObj?.arrayField("path") ?: return emptyList()
            if (rawPath.isEmpty()) return emptyList()
            val segments = ArrayList<String>(rawPath.size)
            for (elem in rawPath) {
                val seg = (elem as? JsonPrimitive)?.content?.trim().orEmpty()
                if (seg.isNotEmpty()) segments.add(seg)
            }
            return segments
        }

        private fun List<String>.isPrefixOf(other: List<String>): Boolean {
            if (size > other.size) return false
            for (i in indices) {
                if (this[i] != other[i]) return false
            }
            return true
        }

        internal fun hasExternalDemuxedAudioForSelectedVariant(
            masterPlaylist: String,
            baseUrl: String,
            selectedUrl: String
        ): Boolean {
            val parsed = HlsPlaylistParser.parse(masterPlaylist, baseUrl)
                as? HlsPlaylistParser.HlsParsedPlaylist.Master
                ?: return false
            val matchedVariant = parsed.variants.firstOrNull { variant ->
                !variant.isAudioOnly && variant.url == selectedUrl
            } ?: parsed.variants.firstOrNull { variant ->
                !variant.isAudioOnly && urlsMatchRfc3986(variant.url, selectedUrl)
            } ?: return false
            return parsed.hasRfcExternalDemuxedAudioFor(matchedVariant)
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

        private fun resolveTwitchImageTemplate(raw: String, width: Int, height: Int): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            val resolved = if (trimmed.contains('{')) {
                trimmed
                    .replace("{width}", width.toString())
                    .replace("{height}", height.toString())
                    .replace("%7Bwidth%7D", width.toString(), ignoreCase = true)
                    .replace("%7Bheight%7D", height.toString(), ignoreCase = true)
            } else {
                trimmed
            }
            return NetworkClientFactory.normalizeImageUrl(resolved)
        }

        private fun JsonObject.objectField(key: String): JsonObject? = flexObj(key)

        private fun JsonObject.arrayField(key: String): JsonArray? = flexArr(key)

        private fun JsonObject.stringField(key: String): String = flexStr(key)

        private fun JsonObject.longField(key: String): Long = flexLong(key)

        private fun JsonObject.booleanField(key: String): Boolean = flexBool(key)
    }
}
