package io.github.kasuganobot.stream.platform.huya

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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.UUID

class HuyaExtractor internal constructor(
    private val authStore: PlatformAuthStore? = null,
    private val httpClient: OkHttpClient = NetworkClientFactory.apiClient,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val wupPerCdnTimeoutMs: Long = WUP_PER_CDN_TIMEOUT_MS
) : LivePlatformExtractor, QrLoginCapable {

    constructor(
        authStore: PlatformAuthStore? = null,
        httpClient: OkHttpClient = NetworkClientFactory.apiClient
    ) : this(
        authStore = authStore,
        httpClient = httpClient,
        clockMs = System::currentTimeMillis,
        wupPerCdnTimeoutMs = WUP_PER_CDN_TIMEOUT_MS
    )

    override val platform: Platform = Platform.HUYA

    internal val qrLoginClient: HuyaQrLoginClient = HuyaQrLoginClient(
        httpClient = httpClient,
        authStore = authStore,
        clockMs = clockMs
    )

    @Volatile
    private var cachedCategories: List<LiveCategoryGroup>? = null

    private val snapshotMutex = Mutex()
    private val snapshotCache = LinkedHashMap<String, CachedRoomSnapshot>()

    fun clearMemoryCaches() {
        cachedCategories = null
        synchronized(snapshotCache) {
            snapshotCache.clear()
        }
    }

    private data class CachedRoomSnapshot(
        val snapshot: HuyaRoomSnapshot,
        val fetchedAtMs: Long
    )

    internal data class HuyaCdnCandidate(
        val cdnType: String,
        val flvUrl: String,
        val streamName: String,
        val flvAntiCode: String,
        val lChannelId: Long,
        val lSubChannelId: Long,
        val presenterUid: Long,
        val webPriorityRate: Int = 0,
        val hlsUrl: String = "",
        val hlsAntiCode: String = ""
    ) {
        fun effectivePresenterUid(fallbackUid: Long): Long = when {
            presenterUid != 0L -> presenterUid
            fallbackUid != 0L -> fallbackUid
            lChannelId != 0L -> lChannelId
            else -> HuyaAntiCodeSigner.generateRandomViewerUid()
        }
    }

    internal data class HuyaRoomSnapshot(
        val room: LiveRoom,
        val lChannelId: Long,
        val lSubChannelId: Long,
        val lYyid: Long,
        val presenterUid: Long,
        val candidates: List<HuyaCdnCandidate>,
        val qualities: List<StreamQuality>,
        val defaultBitrate: Int = 0,
        val replayHlsUrl: String = ""
    )

    internal data class HuyaReplayDefinition(
        val quality: StreamQuality,
        val url: String
    )

    override suspend fun getPopularRooms(page: Int): Result<List<LiveRoom>> = runCatchingSuspend {
        val safePage = page.coerceAtLeast(1)
        val url = URL_CACHE_PHP.toHttpUrl().newBuilder()
            .addQueryParameter("m", "LiveList")
            .addQueryParameter("do", "getLiveListByPage")
            .addQueryParameter("tagAll", "0")
            .addQueryParameter("page", safePage.toString())
            .build()
            .toString()

        val body = httpGetText(url, userAgent = NetworkClientFactory.DESKTOP_CHROME_UA)
        parseLiveListByPageJson(body)
    }

    override suspend fun getCategories(): Result<List<LiveCategoryGroup>> = runCatchingSuspend {
        cachedCategories?.takeIf { it.isNotEmpty() }?.let { return@runCatchingSuspend it }

        val bussGroups = listOf(
            "1" to "网游竞技",
            "2" to "单机热游",
            "8" to "娱乐天地",
            "3" to "手游休闲"
        )

        val groups = coroutineScope {
            bussGroups.map { (bussId, groupTitle) ->
                async {
                    val url = URL_BUSS_LIVE.toHttpUrl().newBuilder()
                        .addQueryParameter("bussType", bussId)
                        .build()
                        .toString()
                    val body = httpGetText(url, userAgent = NetworkClientFactory.DESKTOP_CHROME_UA)
                    val children = parseBussLiveCategoriesJson(
                        jsonText = body,
                        parentId = bussId,
                        parentName = groupTitle
                    )
                    LiveCategoryGroup(
                        platform = Platform.HUYA,
                        id = bussId,
                        name = groupTitle,
                        children = children
                    )
                }
            }.awaitAll().filter { it.children.isNotEmpty() }
        }

        if (groups.isEmpty()) {
            throw IllegalStateException("虎牙分区列表加载为空")
        }
        cachedCategories = groups
        groups
    }

    override suspend fun getCategoryRooms(
        category: LiveCategory,
        page: Int
    ): Result<List<LiveRoom>> = runCatchingSuspend {
        val safePage = page.coerceAtLeast(1)
        val gid = normalizeGid(category.id)
        require(gid.isNotEmpty()) { "虎牙分区 ID 为空" }

        val primaryUrl = URL_CACHE_PHP.toHttpUrl().newBuilder()
            .addQueryParameter("m", "LiveList")
            .addQueryParameter("do", "getLiveListByPage")
            .addQueryParameter("tagAll", "0")
            .addQueryParameter("gameId", gid)
            .addQueryParameter("page", safePage.toString())
            .build()
            .toString()

        val primaryRooms = try {
            val body = httpGetText(primaryUrl, userAgent = NetworkClientFactory.DESKTOP_CHROME_UA)
            parseLiveListByPageJson(body, fallbackAreaName = category.name)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            emptyList()
        }

        if (primaryRooms.isNotEmpty()) {
            return@runCatchingSuspend primaryRooms
        }

        // Fallback to live.huya.com/liveHttpUI/getLiveList
        val fallbackUrl = URL_LIVE_HTTP_UI_LIST.toHttpUrl().newBuilder()
            .addQueryParameter("iGid", gid)
            .addQueryParameter("iPageNo", safePage.toString())
            .addQueryParameter("iPageSize", "30")
            .build()
            .toString()
        val fallbackBody = httpGetText(fallbackUrl, userAgent = NetworkClientFactory.DESKTOP_CHROME_UA)
        parseLiveHttpUiListJson(fallbackBody, fallbackAreaName = category.name)
    }

    override suspend fun searchRooms(
        keyword: String,
        page: Int
    ): Result<List<LiveRoom>> = runCatchingSuspend {
        val trimmed = keyword.trim()
        if (trimmed.isEmpty()) return@runCatchingSuspend emptyList()
        val safePage = page.coerceAtLeast(1)
        val startOffset = (safePage - 1) * SEARCH_ROWS_PER_PAGE

        val url = URL_SEARCH_CDN.toHttpUrl().newBuilder()
            .addQueryParameter("m", "Search")
            .addQueryParameter("do", "getSearchContent")
            .addQueryParameter("q", trimmed)
            .addQueryParameter("uid", "0")
            .addQueryParameter("v", "1")
            .addQueryParameter("typ", "-5")
            .addQueryParameter("livestate", "0")
            .addQueryParameter("rows", SEARCH_ROWS_PER_PAGE.toString())
            .addQueryParameter("start", startOffset.toString())
            .build()
            .toString()

        val body = httpGetText(
            url = url,
            userAgent = NetworkClientFactory.DESKTOP_CHROME_UA,
            referer = "https://www.huya.com/search/"
        )
        parseSearchResponseJson(body, start = startOffset, rows = SEARCH_ROWS_PER_PAGE)
    }

    override suspend fun getRoomDetail(roomId: String): Result<LiveRoom> = runCatchingSuspend {
        fetchRoomSnapshot(roomId).room
    }

    internal suspend fun resolveQualityIdForRank(roomId: String, rank: Int): String? {
        if (rank <= 0) return "0"
        return try {
            val qualities = fetchRoomSnapshot(roomId).qualities
            if (qualities.isEmpty()) null else qualities[rank.coerceAtMost(qualities.lastIndex)].id
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    override suspend fun resolvePlayableStream(
        roomId: String,
        preferredQualityId: String?,
        preferredLineId: String?
    ): Result<PlayableStream> = runCatchingSuspend {
        val snapshot = fetchRoomSnapshot(roomId)
        val candidates = snapshot.candidates
        if (snapshot.room.status == LiveStatus.REPLAY && candidates.isEmpty()) {
            return@runCatchingSuspend resolveReplayPlayableStream(
                rawRoomId = roomId,
                snapshot = snapshot,
                preferredQualityId = preferredQualityId
            )
        }
        if (candidates.isEmpty() || snapshot.room.status == LiveStatus.OFFLINE) {
            throw IllegalStateException("虎牙直播间当前未开播 (${snapshot.room.roomId})")
        }

        val qualities = snapshot.qualities.ifEmpty {
            listOf(StreamQuality(id = "0", name = "原画", bitrate = 0, sortOrder = 0))
        }
        val selectedQuality = selectQuality(qualities, preferredQualityId)

        val lines = candidates.mapIndexed { idx, cand ->
            val tag = cand.cdnType.uppercase()
            StreamLine(
                id = tag,
                name = HuyaAntiCodeSigner.formatCdnLineDisplayName(idx + 1, tag),
                cdnTag = tag
            )
        }
        val selectedLineIndex = selectLineIndex(lines, preferredLineId)
        val selectedLine = lines[selectedLineIndex]

        // Order candidate pairs so the user's selected CDN line is first, followed by backup CDNs in TX>AL>HS>HW order
        val orderedIndices = buildList(candidates.size) {
            add(selectedLineIndex)
            for (i in candidates.indices) {
                if (i != selectedLineIndex) add(i)
            }
        }

        val baseNowMs = clockMs()
        val rawStoredCookie = authStore?.getCookie(Platform.HUYA).orEmpty()
        val skipExpiredCookie = authStore?.getAuthHealth(Platform.HUYA)?.hasExpiredAlert == true
        val hasValidFormatCookie = !skipExpiredCookie && HuyaCookieHelper.hasAuthenticatedToken(rawStoredCookie)
        val authCookie = if (hasValidFormatCookie) {
            HuyaCookieHelper.sanitizeCookieHeader(rawStoredCookie)
        } else {
            ""
        }
        val loginUid = if (hasValidFormatCookie) {
            HuyaCookieHelper.extractLoginUid(authCookie)
        } else {
            0L
        }
        var activeHeaders: Map<String, String> = HuyaAntiCodeSigner.wupPlaybackHeaders

        data class WupTokenFetchSpec(
            val cacheKey: String,
            val flvUrl: String,
            val effectiveStreamName: String,
            val presenterUid: Long
        )

        val uniqueFetchSpecs = LinkedHashMap<String, WupTokenFetchSpec>(orderedIndices.size + 1)
        var primaryStripImgPlus = false
        for ((pos, idx) in orderedIndices.withIndex()) {
            val cand = candidates[idx]
            val effectiveStreamName = HuyaAntiCodeSigner.resolveEffectiveStreamName(
                streamName = cand.streamName,
                selectedBitrate = selectedQuality.bitrate,
                defaultBitrate = snapshot.defaultBitrate,
                qualities = qualities
            )
            if (pos == 0 && effectiveStreamName != cand.streamName) {
                primaryStripImgPlus = true
            }
            val cacheKey = "${cand.cdnType.uppercase()}|$effectiveStreamName"
            uniqueFetchSpecs.putIfAbsent(
                cacheKey,
                WupTokenFetchSpec(
                    cacheKey = cacheKey,
                    flvUrl = cand.flvUrl,
                    effectiveStreamName = effectiveStreamName,
                    presenterUid = cand.effectivePresenterUid(snapshot.presenterUid)
                )
            )
        }

        if (primaryStripImgPlus) {
            val primaryCand = candidates[orderedIndices.first()]
            val unstrippedKey = "${primaryCand.cdnType.uppercase()}|${primaryCand.streamName}"
            uniqueFetchSpecs.putIfAbsent(
                unstrippedKey,
                WupTokenFetchSpec(
                    cacheKey = unstrippedKey,
                    flvUrl = primaryCand.flvUrl,
                    effectiveStreamName = primaryCand.streamName,
                    presenterUid = primaryCand.effectivePresenterUid(snapshot.presenterUid)
                )
            )
        }

        // Pre-fetch unique (cdnType, effectiveStreamName) WUP tokens concurrently (1x RTT instead of 3-4x RTT).
        // Bound each CDN's WUP fetch independently inside async(Dispatchers.IO) so one hung WUP socket
        // never blocks the other fast CDNs and gracefully falls back to web anti-code.
        val tokenCache: Map<String, HuyaAntiCodeSigner.TokenResult?> = coroutineScope {
            uniqueFetchSpecs.values.map { spec ->
                async(Dispatchers.IO) {
                    val fetched = withTimeoutOrNull(wupPerCdnTimeoutMs) {
                        HuyaAntiCodeSigner.fetchWupFlvToken(
                            httpClient = httpClient,
                            flvUrl = spec.flvUrl,
                            streamName = spec.effectiveStreamName,
                            loginUid = loginUid,
                            cookie = authCookie
                        ).getOrNull()
                    }
                    spec.cacheKey to fetched
                }
            }.awaitAll().toMap()
        }

        if (hasValidFormatCookie && tokenCache.values.any { it?.fellBackToAnonymous == true }) {
            authStore?.notifyAuthAnomaly(Platform.HUYA, rawStoredCookie, "huya_wup_auth_fallback")
        }

        data class PreparedCandidateContext(
            val cand: HuyaCdnCandidate,
            val line: StreamLine,
            val effectiveStreamName: String,
            val fallbackPresenterUid: Long,
            val wupResult: HuyaAntiCodeSigner.TokenResult?
        )

        val preparedContexts = ArrayList<PreparedCandidateContext>(orderedIndices.size)
        val candidateUrls = ArrayList<StreamCandidateUrl>(orderedIndices.size * 2 + 1)

        for (idx in orderedIndices) {
            val cand = candidates[idx]
            val line = lines[idx]
            val fallbackPresenterUid = cand.effectivePresenterUid(snapshot.presenterUid)
            val effectiveStreamName = HuyaAntiCodeSigner.resolveEffectiveStreamName(
                streamName = cand.streamName,
                selectedBitrate = selectedQuality.bitrate,
                defaultBitrate = snapshot.defaultBitrate,
                qualities = qualities
            )
            val cacheKey = "${cand.cdnType.uppercase()}|$effectiveStreamName"
            val wupResult = tokenCache[cacheKey]

            preparedContexts.add(
                PreparedCandidateContext(
                    cand = cand,
                    line = line,
                    effectiveStreamName = effectiveStreamName,
                    fallbackPresenterUid = fallbackPresenterUid,
                    wupResult = wupResult
                )
            )

            val candidateNowMs = baseNowMs + candidateUrls.size * 17L
            val (signedAnti, lineHeaders) = if (wupResult != null) {
                val signingUid = if (wupResult.resolvedUid > 0L) {
                    wupResult.resolvedUid
                } else {
                    fallbackPresenterUid
                }
                val signed = HuyaAntiCodeSigner.buildAntiCode(
                    streamName = effectiveStreamName,
                    presenterUid = signingUid,
                    rawToken = wupResult.flvToken,
                    nowMs = candidateNowMs,
                    forcePcExe = true
                )
                signed to wupResult.playbackHeaders
            } else {
                val fallbackSigned = HuyaAntiCodeSigner.buildWebFallbackAntiCode(
                    streamName = effectiveStreamName,
                    presenterUid = fallbackPresenterUid,
                    rawWebAntiCode = cand.flvAntiCode,
                    nowMs = candidateNowMs
                )
                fallbackSigned to HuyaAntiCodeSigner.mobileFallbackPlaybackHeaders
            }

            if (candidateUrls.isEmpty()) {
                activeHeaders = lineHeaders
            }

            val signedUrl = HuyaAntiCodeSigner.buildSignedFlvUrl(
                baseFlvUrl = cand.flvUrl,
                streamName = effectiveStreamName,
                signedAntiCode = signedAnti,
                bitrate = selectedQuality.bitrate,
                defaultBitrate = snapshot.defaultBitrate
            )
            candidateUrls.add(
                StreamCandidateUrl(
                    line = line,
                    url = signedUrl,
                    format = StreamFormat.FLV,
                    headers = lineHeaders
                )
            )
        }

        // Secondary FLV fallback keeping original `-imgplus` streamName if primary stripped `-imgplus`
        val primaryCtx = preparedContexts.firstOrNull()
        if (primaryCtx != null && primaryCtx.effectiveStreamName != primaryCtx.cand.streamName) {
            val fallbackNowMs = baseNowMs + candidateUrls.size * 17L
            val unstrippedKey = "${primaryCtx.cand.cdnType.uppercase()}|${primaryCtx.cand.streamName}"
            val unstrippedWupResult = tokenCache[unstrippedKey]
            val (fallbackAnti, fallbackHeaders) = if (unstrippedWupResult != null) {
                val signingUid = if (unstrippedWupResult.resolvedUid > 0L) {
                    unstrippedWupResult.resolvedUid
                } else {
                    primaryCtx.fallbackPresenterUid
                }
                HuyaAntiCodeSigner.buildAntiCode(
                    streamName = primaryCtx.cand.streamName,
                    presenterUid = signingUid,
                    rawToken = unstrippedWupResult.flvToken,
                    nowMs = fallbackNowMs,
                    forcePcExe = true
                ) to unstrippedWupResult.playbackHeaders
            } else {
                HuyaAntiCodeSigner.buildWebFallbackAntiCode(
                    streamName = primaryCtx.cand.streamName,
                    presenterUid = primaryCtx.fallbackPresenterUid,
                    rawWebAntiCode = primaryCtx.cand.flvAntiCode,
                    nowMs = fallbackNowMs
                ) to HuyaAntiCodeSigner.mobileFallbackPlaybackHeaders
            }
            val fallbackFlvUrl = HuyaAntiCodeSigner.buildSignedFlvUrl(
                baseFlvUrl = primaryCtx.cand.flvUrl,
                streamName = primaryCtx.cand.streamName,
                signedAntiCode = fallbackAnti,
                bitrate = selectedQuality.bitrate,
                defaultBitrate = snapshot.defaultBitrate
            )
            candidateUrls.add(
                StreamCandidateUrl(
                    line = primaryCtx.line,
                    url = fallbackFlvUrl,
                    format = StreamFormat.FLV,
                    headers = fallbackHeaders
                )
            )
        }

        // Last-resort disaster recovery: append valid HTTPS `.m3u8` (`sHlsUrl`) candidates at the very tail
        for (ctx in preparedContexts) {
            val rawHlsUrl = ctx.cand.hlsUrl.trim()
            if (rawHlsUrl.isEmpty()) continue

            val hlsNowMs = baseNowMs + candidateUrls.size * 17L
            val isAlreadySignedM3u8 = rawHlsUrl.substringBefore('?').endsWith(".m3u8", ignoreCase = true) &&
                rawHlsUrl.contains('?')
            val rawWebHlsAnti = ctx.cand.hlsAntiCode.ifBlank { ctx.cand.flvAntiCode }

            val (hlsSignedAnti, hlsHeaders) = when {
                isAlreadySignedM3u8 -> "" to HuyaAntiCodeSigner.mobileFallbackPlaybackHeaders
                rawWebHlsAnti.contains("fm=") -> runCatching {
                    HuyaAntiCodeSigner.buildWebFallbackAntiCode(
                        streamName = ctx.effectiveStreamName,
                        presenterUid = ctx.fallbackPresenterUid,
                        rawWebAntiCode = rawWebHlsAnti,
                        nowMs = hlsNowMs
                    ) to HuyaAntiCodeSigner.mobileFallbackPlaybackHeaders
                }.getOrElse { "" to HuyaAntiCodeSigner.mobileFallbackPlaybackHeaders }
                ctx.wupResult != null -> {
                    val wup = ctx.wupResult
                    val signingUid = if (wup.resolvedUid > 0L) wup.resolvedUid else ctx.fallbackPresenterUid
                    HuyaAntiCodeSigner.buildAntiCode(
                        streamName = ctx.effectiveStreamName,
                        presenterUid = signingUid,
                        rawToken = wup.flvToken,
                        nowMs = hlsNowMs,
                        forcePcExe = true
                    ) to wup.playbackHeaders
                }
                else -> rawWebHlsAnti to HuyaAntiCodeSigner.mobileFallbackPlaybackHeaders
            }

            val finalHlsUrl = HuyaAntiCodeSigner.buildSignedHlsUrl(
                baseOrFullHlsUrl = rawHlsUrl,
                streamName = ctx.effectiveStreamName,
                signedAntiCode = hlsSignedAnti,
                bitrate = selectedQuality.bitrate,
                defaultBitrate = snapshot.defaultBitrate
            )
            if (
                finalHlsUrl.startsWith("https://", ignoreCase = true) &&
                finalHlsUrl.substringBefore('?').endsWith(".m3u8", ignoreCase = true)
            ) {
                candidateUrls.add(
                    StreamCandidateUrl(
                        line = ctx.line,
                        url = finalHlsUrl,
                        format = StreamFormat.HLS,
                        headers = hlsHeaders
                    )
                )
            }
        }

        val primaryUrl = candidateUrls.first().url
        PlayableStream(
            platform = Platform.HUYA,
            roomId = snapshot.room.roomId,
            realRoomId = snapshot.room.realRoomId,
            qualities = qualities,
            lines = lines,
            currentQuality = selectedQuality,
            currentLine = selectedLine,
            url = primaryUrl,
            candidateUrls = candidateUrls,
            headers = activeHeaders,
            format = StreamFormat.FLV,
            expiresAtEpochSec = baseNowMs / 1000L + HuyaAntiCodeSigner.WS_TIME_TTL_SECONDS
        )
    }

    private suspend fun resolveReplayPlayableStream(
        rawRoomId: String,
        snapshot: HuyaRoomSnapshot,
        preferredQualityId: String?
    ): PlayableStream {
        val replayHeaders = HuyaAntiCodeSigner.mobileFallbackPlaybackHeaders
        val replayLine = StreamLine(
            id = "REPLAY_HLS",
            name = "回放线路 · HLS",
            cdnTag = "HLS"
        )

        val vid = extractVideoIdQueryParam(rawRoomId)
        if (!vid.isNullOrBlank()) {
            val momentUrl = URL_MOMENT_CONTENT.toHttpUrl().newBuilder()
                .addQueryParameter("videoId", vid)
                .build()
                .toString()
            val momentDefs = runCatchingSuspend {
                val body = httpGetText(
                    url = momentUrl,
                    userAgent = NetworkClientFactory.DESKTOP_CHROME_UA,
                    referer = HuyaAntiCodeSigner.HUYA_WEB_REFERER
                )
                parseMomentContentDefinitions(body)
            }.getOrDefault(emptyList())

            if (momentDefs.isNotEmpty()) {
                val momentQualities = momentDefs.map { it.quality }
                val selectedQuality = selectQuality(momentQualities, preferredQualityId)
                val selectedDef = momentDefs.firstOrNull { it.quality.id == selectedQuality.id }
                    ?: momentDefs.first()
                val primaryFormat = if (selectedDef.url.substringBefore('?').endsWith(".flv", ignoreCase = true)) {
                    StreamFormat.FLV
                } else {
                    StreamFormat.HLS
                }
                val candidateUrls = buildList {
                    add(
                        StreamCandidateUrl(
                            line = replayLine,
                            url = selectedDef.url,
                            format = primaryFormat,
                            headers = replayHeaders
                        )
                    )
                    for (def in momentDefs) {
                        if (def.url != selectedDef.url) {
                            val fmt = if (def.url.substringBefore('?').endsWith(".flv", ignoreCase = true)) {
                                StreamFormat.FLV
                            } else {
                                StreamFormat.HLS
                            }
                            add(
                                StreamCandidateUrl(
                                    line = replayLine,
                                    url = def.url,
                                    format = fmt,
                                    headers = replayHeaders
                                )
                            )
                        }
                    }
                    if (snapshot.replayHlsUrl.isNotBlank() && momentDefs.none { it.url == snapshot.replayHlsUrl }) {
                        add(
                            StreamCandidateUrl(
                                line = replayLine,
                                url = snapshot.replayHlsUrl,
                                format = StreamFormat.HLS,
                                headers = replayHeaders
                            )
                        )
                    }
                }
                return PlayableStream(
                    platform = Platform.HUYA,
                    roomId = snapshot.room.roomId,
                    realRoomId = snapshot.room.realRoomId,
                    qualities = momentQualities,
                    lines = listOf(replayLine),
                    currentQuality = selectedDef.quality,
                    currentLine = replayLine,
                    url = selectedDef.url,
                    candidateUrls = candidateUrls,
                    headers = replayHeaders,
                    format = primaryFormat,
                    expiresAtEpochSec = null
                )
            }
        }

        val fallbackHls = snapshot.replayHlsUrl.trim()
        if (fallbackHls.isNotEmpty()) {
            val replayQualities = snapshot.qualities.ifEmpty {
                listOf(StreamQuality(id = "0", name = "原画", bitrate = 0, sortOrder = 0))
            }
            val selectedQuality = selectQuality(replayQualities, preferredQualityId)
            val format = if (fallbackHls.substringBefore('?').endsWith(".flv", ignoreCase = true)) {
                StreamFormat.FLV
            } else {
                StreamFormat.HLS
            }
            return PlayableStream(
                platform = Platform.HUYA,
                roomId = snapshot.room.roomId,
                realRoomId = snapshot.room.realRoomId,
                qualities = replayQualities,
                lines = listOf(replayLine),
                currentQuality = selectedQuality,
                currentLine = replayLine,
                url = fallbackHls,
                candidateUrls = listOf(
                    StreamCandidateUrl(
                        line = replayLine,
                        url = fallbackHls,
                        format = format,
                        headers = replayHeaders
                    )
                ),
                headers = replayHeaders,
                format = format,
                expiresAtEpochSec = null
            )
        }

        throw IllegalStateException("虎牙直播间当前未开播 (${snapshot.room.roomId})")
    }

    override fun createDanmakuClient(room: LiveRoom): DanmakuClient {
        return HuyaDanmakuClient(
            room = room,
            httpClient = httpClient,
            roomResolver = { targetRoomId -> fetchRoomSnapshot(targetRoomId) },
            authStore = authStore
        )
    }

    override val danmakuSendCapability: DanmakuSendCapability =
        DanmakuSendCapability.Supported(
            maxLength = 60,
            cooldownMs = 2_000L
        )

    override suspend fun sendDanmaku(room: LiveRoom, content: String): DanmakuSendResult {
        val trimmed = content.trim()
        if (trimmed.isEmpty()) {
            return DanmakuSendResult.Rejected("弹幕内容不能为空")
        }
        val rawCookie = authStore?.getCookie(Platform.HUYA).orEmpty()
        val sanitizedCookie = HuyaCookieHelper.sanitizeCookieHeader(rawCookie)
        if (!HuyaCookieHelper.hasAuthenticatedToken(sanitizedCookie)) {
            return DanmakuSendResult.AuthRequired("请先登录虎牙账号后再发送弹幕")
        }
        val loginUid = HuyaCookieHelper.extractLoginUid(sanitizedCookie)
        if (loginUid <= 0L) {
            return DanmakuSendResult.AuthRequired("当前虎牙凭证缺少用户 UID (yyuid/udb_uid)，请重新登录")
        }
        val guid = HuyaCookieHelper.extractGuid(sanitizedCookie).ifBlank {
            NetworkClientFactory.md5Hex("purestream-huya-$loginUid")
        }

        val (lChannelId, lSubChannelId) = resolveChannelIdsForSend(room)
        if (lChannelId == 0L) {
            return DanmakuSendResult.Rejected("无法获取虎牙频道 ID，请刷新直播间后重试")
        }

        val wupBytes = HuyaDanmakuClient.encodeSendMessageWupBytes(
            loginUid = loginUid,
            guid = guid,
            cookie = sanitizedCookie,
            lChannelId = lChannelId,
            lSubChannelId = lSubChannelId,
            presenterUid = lChannelId,
            content = trimmed,
            requestId = ((clockMs() % 100_000L).toInt() + 1)
        )

        return try {
            val responseBytes = withContext(Dispatchers.IO) {
                val body = wupBytes.toRequestBody(OCTET_STREAM_MEDIA_TYPE)
                val request = Request.Builder()
                    .url(HuyaAntiCodeSigner.WUP_URL)
                    .post(body)
                    .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                    .header("Origin", HuyaAntiCodeSigner.HUYA_WEB_ORIGIN)
                    .header("Referer", HuyaAntiCodeSigner.HUYA_WEB_REFERER)
                    .header("Cookie", sanitizedCookie)
                    .build()
                httpClient.newCall(request).useCancellable { resp ->
                    if (!resp.isSuccessful) {
                        throw IOException("HTTP ${resp.code}")
                    }
                    resp.body.bytes()
                }
            }
            val decoded = HuyaTarsCodec.decodeTupPacket(responseBytes)
            HuyaDanmakuClient.parseSendMessageWupResponse(
                decoded = decoded,
                rawCookie = rawCookie,
                authStore = authStore
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            DanmakuSendResult.NetworkError("发送失败: ${t.message ?: "网络异常"}")
        }
    }

    private suspend fun resolveChannelIdsForSend(room: LiveRoom): Pair<Long, Long> {
        val extraCh = room.extraData["lChannelId"]?.let { HuyaTarsCodec.parseFlexLong(it) } ?: 0L
        val extraSubCh = room.extraData["lSubChannelId"]?.let { HuyaTarsCodec.parseFlexLong(it) } ?: 0L
        if (extraCh != 0L) {
            return extraCh to (if (extraSubCh != 0L) extraSubCh else extraCh)
        }
        val targetId = room.realRoomId.ifBlank { room.roomId }
        val snapshot = runCatchingSuspend { fetchRoomSnapshot(targetId) }.getOrNull()
        if (snapshot != null && snapshot.lChannelId != 0L) {
            val sub = if (snapshot.lSubChannelId != 0L) snapshot.lSubChannelId else snapshot.lChannelId
            return snapshot.lChannelId to sub
        }
        val numeric = targetId.toLongOrNull() ?: 0L
        return numeric to numeric
    }

    override suspend fun createQrLoginSession(): Result<QrLoginSession> =
        qrLoginClient.createQrLoginSession()

    override suspend fun pollQrLoginSession(session: QrLoginSession): Result<QrPollStatus> =
        qrLoginClient.pollQrLoginSession(session)

    override suspend fun enrichSavedCookie(rawCookie: String): String {
        return HuyaCookieHelper.sanitizeCookieHeader(rawCookie)
    }

    override suspend fun inspectAndRenewSession(
        rawCookie: String,
        allowRenewal: Boolean
    ): PlatformSessionCheckResult {
        if (rawCookie.isBlank()) {
            return PlatformSessionCheckResult.NotLoggedIn
        }
        if (!HuyaCookieHelper.hasAuthenticatedToken(rawCookie)) {
            return PlatformSessionCheckResult.InvalidFormat("缺少虎牙核心 UDB 登录凭证")
        }

        val cookieMap = HuyaCookieHelper.parseCookieMap(rawCookie)
        val sanitizedCookie = HuyaCookieHelper.formatCookieMap(cookieMap)
        val prevNick = HuyaCookieHelper.extractDecodedNickname(sanitizedCookie)
        val prevUid = HuyaCookieHelper.extractLoginUid(sanitizedCookie)
            .takeIf { it > 0L }
            ?.toString()
            .orEmpty()

        val initialCheck = executeHuyaCheckLogin(sanitizedCookie)
        return when (initialCheck) {
            is HuyaCheckLoginOutcome.TransientFailure ->
                PlatformSessionCheckResult.TransientError(initialCheck.reason)

            is HuyaCheckLoginOutcome.Parsed -> {
                val resolvedPrevName = initialCheck.userNick
                    .ifBlank { initialCheck.userName }
                    .ifBlank { prevNick }
                val resolvedPrevId = if (initialCheck.uid > 0L) {
                    initialCheck.uid.toString()
                } else {
                    prevUid
                }

                if (initialCheck.isChanged) {
                    return PlatformSessionCheckResult.Expired(
                        reason = "虎牙账号密码已变更或已在其他设备下线",
                        previousAccountName = resolvedPrevName,
                        previousAccountId = resolvedPrevId
                    )
                }

                if (initialCheck.isLogined && initialCheck.uid > 0L) {
                    val accountName = initialCheck.userNick
                        .ifBlank { initialCheck.userName }
                        .ifBlank { prevNick }
                    val accountId = initialCheck.uid.toString()

                    var updatedCookie: String? = null
                    var autoRenewed = false
                    if (allowRenewal) {
                        val exchangeCookie = tryHuyaCookieExchange(cookieMap)
                        if (exchangeCookie != null) {
                            autoRenewed = true
                            updatedCookie = exchangeCookie.takeIf { it != rawCookie.trim() }
                        }
                    }
                    return PlatformSessionCheckResult.Valid(
                        updatedCookie = updatedCookie,
                        autoRenewed = autoRenewed,
                        accountName = accountName,
                        accountId = accountId
                    )
                }

                // isLogined == false (and !isChanged): attempt silent credLogin resurrection if udb_cred exists
                val udbCred = lookupCookieIgnoreCase(cookieMap, "udb_cred")
                if (allowRenewal && udbCred.isNotBlank()) {
                    when (val resurrection = tryHuyaCredLoginResurrection(cookieMap)) {
                        is HuyaCredResurrectionOutcome.TransientFailure ->
                            return PlatformSessionCheckResult.TransientError(resurrection.reason)

                        is HuyaCredResurrectionOutcome.Resurrected -> {
                            val recheck = executeHuyaCheckLogin(resurrection.updatedCookie)
                            when (recheck) {
                                is HuyaCheckLoginOutcome.TransientFailure ->
                                    return PlatformSessionCheckResult.TransientError(recheck.reason)

                                is HuyaCheckLoginOutcome.Parsed -> {
                                    if (recheck.isChanged) {
                                        return PlatformSessionCheckResult.Expired(
                                            reason = "虎牙账号密码已变更或已在其他设备下线",
                                            previousAccountName = resolvedPrevName,
                                            previousAccountId = resolvedPrevId
                                        )
                                    }
                                    if (recheck.isLogined && recheck.uid > 0L) {
                                        val finalName = recheck.userNick
                                            .ifBlank { recheck.userName }
                                            .ifBlank { HuyaCookieHelper.extractDecodedNickname(resurrection.updatedCookie) }
                                            .ifBlank { resolvedPrevName }
                                        return PlatformSessionCheckResult.Valid(
                                            updatedCookie = resurrection.updatedCookie,
                                            autoRenewed = true,
                                            accountName = finalName,
                                            accountId = recheck.uid.toString()
                                        )
                                    }
                                }
                            }
                        }

                        is HuyaCredResurrectionOutcome.Rejected -> Unit
                    }
                }

                PlatformSessionCheckResult.Expired(
                    reason = "虎牙登录凭证已过期，请重新登录",
                    previousAccountName = resolvedPrevName,
                    previousAccountId = resolvedPrevId
                )
            }
        }
    }

    private sealed interface HuyaCheckLoginOutcome {
        data class Parsed(
            val isLogined: Boolean,
            val isChanged: Boolean,
            val uid: Long,
            val userNick: String,
            val userName: String
        ) : HuyaCheckLoginOutcome

        data class TransientFailure(val reason: String) : HuyaCheckLoginOutcome
    }

    private sealed interface HuyaCredResurrectionOutcome {
        data class Resurrected(val updatedCookie: String) : HuyaCredResurrectionOutcome
        data object Rejected : HuyaCredResurrectionOutcome
        data class TransientFailure(val reason: String) : HuyaCredResurrectionOutcome
    }

    private suspend fun executeHuyaCheckLogin(cookieHeader: String): HuyaCheckLoginOutcome =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url(URL_UDB_CHECK_LOGIN)
                .get()
                .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                .header("Referer", HuyaAntiCodeSigner.HUYA_WEB_REFERER)
                .header("Origin", HuyaAntiCodeSigner.HUYA_WEB_ORIGIN)
                .header("Accept", "application/json, text/plain, */*")
                .header("Cookie", cookieHeader)
                .build()

            val bodyText = try {
                httpClient.newCall(request).useCancellable { resp ->
                    if (!resp.isSuccessful) {
                        return@withContext HuyaCheckLoginOutcome.TransientFailure(
                            "虎牙登录校验服务暂时不可用 (HTTP ${resp.code})"
                        )
                    }
                    resp.body.string().trim()
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: IOException) {
                return@withContext HuyaCheckLoginOutcome.TransientFailure(
                    "虎牙登录校验网络异常: ${e.message ?: e::class.simpleName}"
                )
            } catch (e: Exception) {
                return@withContext HuyaCheckLoginOutcome.TransientFailure(
                    "虎牙登录校验异常: ${e.message ?: e::class.simpleName}"
                )
            }

            if (!bodyText.startsWith("{") || !bodyText.endsWith("}")) {
                return@withContext HuyaCheckLoginOutcome.TransientFailure("虎牙登录校验返回非 JSON 响应")
            }

            val root = try {
                jsonParser.parseToJsonElement(bodyText).jsonObject
            } catch (_: Throwable) {
                return@withContext HuyaCheckLoginOutcome.TransientFailure("虎牙登录校验 JSON 解析失败")
            }

            val payload = if ("isLogined" in root || "isChanged" in root) {
                root
            } else {
                (root["data"] as? JsonObject) ?: root
            }

            if ("isLogined" !in payload && "isChanged" !in payload) {
                return@withContext HuyaCheckLoginOutcome.TransientFailure("虎牙登录校验响应缺少状态字段")
            }

            val isLogined = HuyaTarsCodec.parseFlexBoolean(payload["isLogined"])
            val isChanged = HuyaTarsCodec.parseFlexBoolean(payload["isChanged"])
            val uid = firstNonZero(
                HuyaTarsCodec.parseFlexLong(payload["uid"]),
                HuyaTarsCodec.parseFlexLong(payload["yyuid"])
            )
            val userNick = firstNonBlank(
                HuyaTarsCodec.parseFlexString(payload["userNick"]),
                HuyaTarsCodec.parseFlexString(payload["nick"])
            )
            val userName = firstNonBlank(
                HuyaTarsCodec.parseFlexString(payload["userName"]),
                HuyaTarsCodec.parseFlexString(payload["username"])
            )
            HuyaCheckLoginOutcome.Parsed(
                isLogined = isLogined,
                isChanged = isChanged,
                uid = uid,
                userNick = userNick,
                userName = userName
            )
        }

    /**
     * Official Huya UDB active-window rolling cookie exchange (`uri = "70015"`).
     * Absorbs non-deletion `Set-Cookie` headers onto a temporary copy ONLY when `data.writeCookieFlag == true`.
     * Returns the updated cookie string when renewed, or `null` if no renewal occurred.
     */
    private suspend fun tryHuyaCookieExchange(cookieMap: Map<String, String>): String? =
        withContext(Dispatchers.IO) {
            try {
                val sdid = lookupCookieIgnoreCase(cookieMap, "sdid")
                val bodyJson = buildUdbRenewalBodyJson(uri = UDB_URI_COOKIE_EXCHANGE, sdid = sdid)
                val request = Request.Builder()
                    .url(URL_UDB_COOKIE_EXCHANGE)
                    .post(bodyJson.toRequestBody(JSON_UTF8_MEDIA_TYPE))
                    .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                    .header("Origin", UDB_LGN_ORIGIN)
                    .header("Referer", UDB_LGN_PROXY_REFERER)
                    .header("Accept", "application/json, text/plain, */*")
                    .header("Content-Type", "application/json;charset=UTF-8")
                    .header("Cookie", HuyaCookieHelper.formatCookieMap(cookieMap))
                    .build()

                httpClient.newCall(request).useCancellable { resp ->
                    if (!resp.isSuccessful) return@withContext null
                    val text = resp.body.string().trim()
                    if (!text.startsWith("{")) return@withContext null
                    val root = jsonParser.parseToJsonElement(text).jsonObject
                    if (root["returnCode"] != null && parseUdbReturnCode(root) != 0L) {
                        return@withContext null
                    }
                    val dataObj = root["data"] as? JsonObject ?: return@withContext null
                    val writeCookieFlag = HuyaTarsCodec.parseFlexBoolean(dataObj["writeCookieFlag"])
                    if (!writeCookieFlag) return@withContext null

                    val setCookies = PlatformCookieUtils.collectRedirectChainSetCookies(resp)
                    val hasNonDeletion = setCookies.any {
                        PlatformCookieUtils.parseSetCookieHeader(it)?.isDeletion == false
                    }
                    if (!hasNonDeletion) return@withContext null

                    val tempCopy = LinkedHashMap(cookieMap)
                    PlatformCookieUtils.applySetCookieHeaders(
                        target = tempCopy,
                        setCookieHeaders = setCookies,
                        honorDeletions = false
                    )
                    HuyaCookieHelper.formatCookieMap(tempCopy)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                null
            }
        }

    /**
     * Official Huya UDB silent long-term `udb_cred` resurrection (`uri = "70017"`).
     * Operates strictly on a temporary cookie map copy so failed attempts never corrupt existing state.
     */
    private suspend fun tryHuyaCredLoginResurrection(
        cookieMap: Map<String, String>
    ): HuyaCredResurrectionOutcome = withContext(Dispatchers.IO) {
        val tempCopy = LinkedHashMap(cookieMap)
        val sdid = lookupCookieIgnoreCase(tempCopy, "sdid")
        val bodyJson = buildUdbRenewalBodyJson(uri = UDB_URI_CRED_LOGIN, sdid = sdid)
        val request = Request.Builder()
            .url(URL_UDB_CRED_LOGIN)
            .post(bodyJson.toRequestBody(JSON_UTF8_MEDIA_TYPE))
            .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
            .header("Origin", UDB_LGN_ORIGIN)
            .header("Referer", UDB_LGN_PROXY_REFERER)
            .header("Accept", "application/json, text/plain, */*")
            .header("Content-Type", "application/json;charset=UTF-8")
            .header("Cookie", HuyaCookieHelper.formatCookieMap(tempCopy))
            .build()

        val (bodyText, setCookies) = try {
            httpClient.newCall(request).useCancellable { resp ->
                if (!resp.isSuccessful) {
                    return@withContext HuyaCredResurrectionOutcome.TransientFailure(
                        "虎牙凭证续期服务暂时不可用 (HTTP ${resp.code})"
                    )
                }
                val text = resp.body.string().trim()
                text to PlatformCookieUtils.collectRedirectChainSetCookies(resp)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: IOException) {
            return@withContext HuyaCredResurrectionOutcome.TransientFailure(
                "虎牙凭证续期网络异常: ${e.message ?: e::class.simpleName}"
            )
        } catch (e: Exception) {
            return@withContext HuyaCredResurrectionOutcome.TransientFailure(
                "虎牙凭证续期异常: ${e.message ?: e::class.simpleName}"
            )
        }

        if (!bodyText.startsWith("{") || !bodyText.endsWith("}")) {
            return@withContext HuyaCredResurrectionOutcome.TransientFailure("虎牙凭证续期返回非 JSON 响应")
        }

        val root = try {
            jsonParser.parseToJsonElement(bodyText).jsonObject
        } catch (_: Throwable) {
            return@withContext HuyaCredResurrectionOutcome.TransientFailure("虎牙凭证续期 JSON 解析失败")
        }

        if (parseUdbReturnCode(root) != 0L) {
            return@withContext HuyaCredResurrectionOutcome.Rejected
        }

        val freshAuthKeys = setOf("udb_biztoken", "udb_l", "yyuid", "udb_uid", "udb_oar", "udb_c")
        var issuedFreshAuth = setCookies.any { hdr ->
            val parsed = PlatformCookieUtils.parseSetCookieHeader(hdr)
            parsed != null && !parsed.isDeletion && parsed.name.lowercase() in freshAuthKeys
        }
        PlatformCookieUtils.applySetCookieHeaders(
            target = tempCopy,
            setCookieHeaders = setCookies,
            honorDeletions = false
        )

        if (!issuedFreshAuth) {
            val dataObj = root["data"] as? JsonObject
            val domainUrls = HuyaQrLoginClient.extractTrustedDomainUrls(dataObj?.get("domainUrlList"))
            for (seedUrl in domainUrls) {
                val _ = runCatchingSuspend {
                    val seedReq = Request.Builder()
                        .url(seedUrl)
                        .get()
                        .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                        .header("Referer", HuyaAntiCodeSigner.HUYA_WEB_REFERER)
                        .header("Cookie", HuyaCookieHelper.formatCookieMap(tempCopy))
                        .build()
                    httpClient.newCall(seedReq).useCancellable { seedResp ->
                        val seedSetCookies = PlatformCookieUtils.collectRedirectChainSetCookies(seedResp)
                        if (seedSetCookies.any { hdr ->
                                val parsed = PlatformCookieUtils.parseSetCookieHeader(hdr)
                                parsed != null && !parsed.isDeletion && parsed.name.lowercase() in freshAuthKeys
                            }
                        ) {
                            issuedFreshAuth = true
                        }
                        PlatformCookieUtils.applySetCookieHeaders(
                            target = tempCopy,
                            setCookieHeaders = seedSetCookies,
                            honorDeletions = false
                        )
                    }
                }
            }
        }

        if (!issuedFreshAuth) {
            return@withContext HuyaCredResurrectionOutcome.Rejected
        }

        val resurrectedCookie = HuyaCookieHelper.formatCookieMap(tempCopy)
        if (!HuyaCookieHelper.hasAuthenticatedToken(resurrectedCookie)) {
            return@withContext HuyaCredResurrectionOutcome.Rejected
        }
        HuyaCredResurrectionOutcome.Resurrected(resurrectedCookie)
    }

    /**
     * Resolves full Huya room metadata, 64-bit `lChannelId` / `presenterUid`, CDN lines, and bitrates.
     *
     * Deduplicates bursts (`getRoomDetail` + `HuyaDanmakuClient` + `resolvePlayableStream`) within a
     * 3-second window under [snapshotMutex] so opening a room hits `mp.huya.com` once instead of twice.
     */
    internal suspend fun fetchRoomSnapshot(rawRoomId: String): HuyaRoomSnapshot {
        val cleanId = normalizeRoomId(rawRoomId)
        require(cleanId.isNotEmpty()) { "虎牙房间号不能为空" }

        val cookieFingerprint = activeSanitizedCookie().hashCode()
        val cacheKey = "${cleanId.lowercase()}|$cookieFingerprint"

        return snapshotMutex.withLock {
            val nowBefore = clockMs()
            val cachedHit = synchronized(snapshotCache) {
                evictExpiredSnapshotsLocked(nowBefore)
                snapshotCache[cacheKey]?.takeIf {
                    val age = nowBefore - it.fetchedAtMs
                    age in 0L until SNAPSHOT_CACHE_TTL_MS
                }
            }
            if (cachedHit != null) {
                return@withLock cachedHit.snapshot
            }

            val fresh = fetchRoomSnapshotUncached(cleanId)
            val fetchedAt = clockMs()
            synchronized(snapshotCache) {
                storeSnapshotLocked(cacheKey, CachedRoomSnapshot(fresh, fetchedAt))

                val realId = fresh.room.realRoomId.trim()
                if (realId.isNotEmpty() && !realId.equals(cleanId, ignoreCase = true)) {
                    val realCacheKey = "${realId.lowercase()}|$cookieFingerprint"
                    val canonicalSnap = fresh.copy(room = fresh.room.copy(roomId = realId))
                    storeSnapshotLocked(realCacheKey, CachedRoomSnapshot(canonicalSnap, fetchedAt))
                }
            }
            fresh
        }
    }

    private fun evictExpiredSnapshotsLocked(nowMs: Long) {
        val iterator = snapshotCache.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val age = nowMs - entry.value.fetchedAtMs
            if (age < 0L || age >= SNAPSHOT_CACHE_TTL_MS) {
                iterator.remove()
            }
        }
    }

    private fun storeSnapshotLocked(key: String, entry: CachedRoomSnapshot) {
        snapshotCache[key] = entry
        while (snapshotCache.size > MAX_CACHED_SNAPSHOTS) {
            val eldestKey = snapshotCache.keys.firstOrNull() ?: break
            snapshotCache.remove(eldestKey)
        }
    }

    private suspend fun fetchRoomSnapshotUncached(cleanId: String): HuyaRoomSnapshot {
        val isNumeric = cleanId.all { it.isDigit() }
        if (isNumeric) {
            val profileAttempt = runCatchingSuspend { fetchFromProfileRoom(cleanId, cleanId) }
            if (profileAttempt.isSuccess) {
                return profileAttempt.getOrThrow()
            }
            return fetchFromMobileHtml(cleanId)
        } else {
            // Vanity slugs (e.g. "lpl") return HTTP 200 status=422 on profileRoom; resolve via m.huya.com HNF_GLOBAL_INIT
            val mobileAttempt = runCatchingSuspend { fetchFromMobileHtml(cleanId) }
            if (mobileAttempt.isSuccess) {
                val mobileSnap = mobileAttempt.getOrThrow()
                // If room is live/replay on mobile HTML but stream candidates were omitted, enrich via resolved numeric realRoomId
                if (mobileSnap.candidates.isEmpty() &&
                    mobileSnap.room.status != LiveStatus.OFFLINE &&
                    mobileSnap.room.realRoomId.all { it.isDigit() }
                ) {
                    runCatchingSuspend {
                        fetchFromProfileRoom(
                            numericRoomId = mobileSnap.room.realRoomId,
                            requestedRoomId = cleanId
                        )
                    }.getOrNull()?.let { return it }
                }
                return mobileSnap
            }
            return fetchFromProfileRoom(cleanId, cleanId)
        }
    }

    private suspend fun fetchFromProfileRoom(
        numericRoomId: String,
        requestedRoomId: String
    ): HuyaRoomSnapshot {
        val url = URL_MP_CACHE_PHP.toHttpUrl().newBuilder()
            .addQueryParameter("m", "Live")
            .addQueryParameter("do", "profileRoom")
            .addQueryParameter("roomid", numericRoomId)
            .addQueryParameter("showSecret", "1")
            .addQueryParameter("_", clockMs().toString())
            .build()
            .toString()

        val body = httpGetText(
            url = url,
            userAgent = HuyaAntiCodeSigner.FIREFOX_DESKTOP_UA,
            referer = HuyaAntiCodeSigner.HUYA_WEB_REFERER,
            extraHeaders = mapOf("Cache-Control" to "no-cache")
        )
        return parseProfileRoomJson(requestedRoomId = requestedRoomId, jsonText = body)
    }

    private suspend fun fetchFromMobileHtml(requestedRoomId: String): HuyaRoomSnapshot {
        val url = "https://m.huya.com/$requestedRoomId"
        val html = httpGetText(
            url = url,
            userAgent = NetworkClientFactory.MOBILE_ANDROID_UA,
            referer = HuyaAntiCodeSigner.HUYA_MOBILE_REFERER
        )
        return parseMobileHtmlInit(requestedRoomId = requestedRoomId, html = html)
    }

    private suspend fun httpGetText(
        url: String,
        userAgent: String,
        referer: String = HuyaAntiCodeSigner.HUYA_WEB_REFERER,
        extraHeaders: Map<String, String> = emptyMap()
    ): String = withContext(Dispatchers.IO) {
        val builder = Request.Builder()
            .url(url)
            .get()
            .header("User-Agent", userAgent)
            .header("Referer", referer)
            .header("Origin", referer.trimEnd('/'))
            .header("Accept", "*/*")

        for ((headerName, headerVal) in extraHeaders) {
            builder.header(headerName, headerVal)
        }

        val cookie = activeSanitizedCookie()
        if (cookie.isNotEmpty()) {
            builder.header("Cookie", cookie)
        }

        httpClient.newCall(builder.build()).useCancellable { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("Huya HTTP ${resp.code} for $url")
            }
            resp.body.string()
        }
    }

    private fun activeSanitizedCookie(): String {
        if (authStore?.getAuthHealth(Platform.HUYA)?.hasExpiredAlert == true) {
            return ""
        }
        val raw = authStore?.getCookie(Platform.HUYA)
        if (!HuyaCookieHelper.hasAuthenticatedToken(raw)) {
            return ""
        }
        return HuyaCookieHelper.sanitizeCookieHeader(raw)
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
        internal const val SNAPSHOT_CACHE_TTL_MS = 3_000L
        internal const val WUP_PER_CDN_TIMEOUT_MS = 4_500L
        private const val MAX_CACHED_SNAPSHOTS = 16
        internal val BLACKLISTED_P2P_CDNS = setOf("HY", "HUYA", "HYZJ")

        private const val URL_CACHE_PHP = "https://www.huya.com/cache.php"
        private const val URL_MP_CACHE_PHP = "https://mp.huya.com/cache.php"
        private const val URL_BUSS_LIVE = "https://live.cdn.huya.com/liveconfig/game/bussLive"
        private const val URL_LIVE_HTTP_UI_LIST = "https://live.huya.com/liveHttpUI/getLiveList"
        private const val URL_SEARCH_CDN = "https://search.cdn.huya.com/"
        private const val URL_MOMENT_CONTENT = "https://liveapi.huya.com/moment/getMomentContent"
        private const val URL_UDB_CHECK_LOGIN =
            "https://l.huya.com/udb_web/udbport2.php?m=HuyaLogin&do=checkLogin"
        private const val URL_UDB_COOKIE_EXCHANGE = "https://udblgn.huya.com/web/cookieExchange"
        private const val URL_UDB_CRED_LOGIN = "https://udblgn.huya.com/web/credLogin"
        private const val UDB_LGN_ORIGIN = "https://udblgn.huya.com"
        private const val UDB_LGN_PROXY_REFERER = "https://udblgn.huya.com/proxy.html"
        private const val UDB_URI_COOKIE_EXCHANGE = "70015"
        private const val UDB_URI_CRED_LOGIN = "70017"
        private const val UDB_WEB_APP_ID = "5002"
        private const val UDB_WEB_APP_SIGN = "1ce3bf682483d03f146f58232ec10635"
        private const val UDB_WEB_VERSION = "2.6"
        private const val UDB_WEB_LCID = "2052"
        private const val UDB_ENCODED_HOME_PAGE = "https%3A%2F%2Fwww.huya.com%2F"
        private const val SEARCH_ROWS_PER_PAGE = 20

        private val JSON_UTF8_MEDIA_TYPE = "application/json;charset=UTF-8".toMediaType()
        private val OCTET_STREAM_MEDIA_TYPE = "application/octet-stream".toMediaType()

        private fun buildUdbRenewalBodyJson(uri: String, sdid: String): String =
            buildJsonObject {
                put("uri", uri)
                put("version", UDB_WEB_VERSION)
                put("context", "1")
                put("appId", UDB_WEB_APP_ID)
                put("appSign", UDB_WEB_APP_SIGN)
                put("lcid", UDB_WEB_LCID)
                put("traceid", UUID.randomUUID().toString())
                put("sdid", sdid)
                put("data", buildJsonObject {
                    put("page", UDB_ENCODED_HOME_PAGE)
                })
            }.toString()

        private fun parseUdbReturnCode(root: JsonObject): Long {
            val raw = root["returnCode"] ?: root["return_code"] ?: return -1L
            return when (raw) {
                is JsonPrimitive -> raw.content.trim().toLongOrNull() ?: -1L
                else -> -1L
            }
        }

        private fun lookupCookieIgnoreCase(cookies: Map<String, String>, name: String): String =
            cookies[name]
                ?: cookies.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
                ?: ""

        private val jsonParser = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        private val htmlTagRegex = Regex("<[^>]+>")
        private val channelIdRegex = Regex(""""lChannelId"\s*:\s*([0-9.eE+-]+)""")
        private val subChannelIdRegex = Regex(""""lSubChannelId"\s*:\s*([0-9.eE+-]+)""")
        private val presenterUidRegex = Regex(""""lPresenterUid"\s*:\s*([0-9.eE+-]+)""")
        private val jsFunctionRegex = Regex("""function\s*\([^)]*\)\s*\{[^{}]*\}""")

        fun normalizeRoomId(raw: String): String {
            val trimmed = raw.trim()
            RoomInputParser.parseUrlOrPrefixed(trimmed)
                ?.takeIf { it.platform == Platform.HUYA }
                ?.roomId
                ?.let { return it }
            return trimmed
                .substringBefore('?')
                .substringBefore('#')
                .trim('/')
                .substringAfterLast('/')
                .trim()
        }

        internal fun extractVideoIdQueryParam(rawInput: String): String? {
            val query = rawInput.trim().substringAfter('?', "").substringBefore('#')
            if (query.isEmpty()) return null
            val params = HuyaAntiCodeSigner.parseQueryParams(query)
            return params["vid"]?.trim()?.takeIf { it.isNotEmpty() }
                ?: params["videoId"]?.trim()?.takeIf { it.isNotEmpty() }
        }

        internal fun parseMomentContentDefinitions(jsonText: String): List<HuyaReplayDefinition> {
            val root = runCatching { jsonParser.parseToJsonElement(jsonText).jsonObject }.getOrNull()
                ?: return emptyList()
            val data = (root["data"] as? JsonObject) ?: root
            val momentObj = data["moment"] as? JsonObject
            val videoInfoObj = (momentObj?.get("videoInfo") as? JsonObject)
                ?: (data["videoInfo"] as? JsonObject)
            val definitionsArr = (videoInfoObj?.get("definitions") as? JsonArray)
                ?: (data["definitions"] as? JsonArray)

            data class RawDef(
                val id: String,
                val name: String,
                val bitrate: Int,
                val url: String
            )

            val rawDefs = ArrayList<RawDef>()
            val seenUrls = HashSet<String>()
            if (definitionsArr != null) {
                for (elem in definitionsArr) {
                    val obj = elem as? JsonObject ?: continue
                    val rawUrl = firstNonBlank(
                        HuyaTarsCodec.parseFlexString(obj["m3u8"]),
                        HuyaTarsCodec.parseFlexString(obj["url"]),
                        HuyaTarsCodec.parseFlexString(obj["hlsUrl"]),
                        HuyaTarsCodec.parseFlexString(obj["m3u8Url"]),
                        HuyaTarsCodec.parseFlexString(obj["playUrl"])
                    )
                    val httpsUrl = HuyaAntiCodeSigner.upgradeToHttps(rawUrl)
                    if (httpsUrl.isEmpty() || !seenUrls.add(httpsUrl)) continue

                    val bitrate = firstNonZero(
                        HuyaTarsCodec.parseFlexLong(obj["bitrate"]),
                        HuyaTarsCodec.parseFlexLong(obj["iBitRate"]),
                        HuyaTarsCodec.parseFlexLong(obj["rate"])
                    ).toInt().coerceAtLeast(0)
                    val defKey = firstNonBlank(
                        HuyaTarsCodec.parseFlexString(obj["definition"]),
                        HuyaTarsCodec.parseFlexString(obj["def"]),
                        HuyaTarsCodec.parseFlexString(obj["id"]),
                        bitrate.takeIf { it > 0 }?.toString().orEmpty()
                    )
                    val defName = firstNonBlank(
                        HuyaTarsCodec.parseFlexString(obj["defName"]),
                        HuyaTarsCodec.parseFlexString(obj["sDefName"]),
                        HuyaTarsCodec.parseFlexString(obj["name"]),
                        HuyaTarsCodec.parseFlexString(obj["displayName"]),
                        HuyaTarsCodec.parseFlexString(obj["sDisplayName"]),
                        defKey,
                        "原画"
                    )
                    rawDefs.add(
                        RawDef(
                            id = defKey.ifEmpty { rawDefs.size.toString() },
                            name = defName,
                            bitrate = bitrate,
                            url = httpsUrl
                        )
                    )
                }
            }

            if (rawDefs.isEmpty() && videoInfoObj != null) {
                val singleUrl = HuyaAntiCodeSigner.upgradeToHttps(
                    firstNonBlank(
                        HuyaTarsCodec.parseFlexString(videoInfoObj["hlsUrl"]),
                        HuyaTarsCodec.parseFlexString(videoInfoObj["m3u8"]),
                        HuyaTarsCodec.parseFlexString(videoInfoObj["videoUrl"])
                    )
                )
                if (singleUrl.isNotEmpty()) {
                    rawDefs.add(RawDef(id = "0", name = "原画", bitrate = 0, url = singleUrl))
                }
            }

            val ordered = if (rawDefs.any { it.bitrate > 0 }) {
                rawDefs.sortedByDescending { it.bitrate }
            } else {
                rawDefs
            }

            val usedIds = HashSet<String>()
            return ordered.mapIndexed { idx, def ->
                var qId = def.id
                if (!usedIds.add(qId)) {
                    qId = "${def.id}_$idx"
                    usedIds.add(qId)
                }
                HuyaReplayDefinition(
                    quality = StreamQuality(
                        id = qId,
                        name = def.name,
                        bitrate = def.bitrate,
                        sortOrder = idx
                    ),
                    url = def.url
                )
            }
        }

        private fun normalizeGid(raw: String): String {
            var text = raw.trim()
            val gIdx = text.lastIndexOf("/g/")
            if (gIdx >= 0) {
                text = text.substring(gIdx + 3)
            }
            text = text.substringBefore('?').substringBefore('#').trim('/')
            return text.removePrefix("g_").substringBefore(',').trim()
        }

        internal fun parseProfileRoomJson(
            requestedRoomId: String,
            jsonText: String
        ): HuyaRoomSnapshot {
            val root = jsonParser.parseToJsonElement(jsonText).jsonObject
            val status = HuyaTarsCodec.parseFlexLong(root["status"]).toInt()
            if (status != 200) {
                val msg = HuyaTarsCodec.parseFlexString(root["message"])
                throw IllegalStateException("虎牙 profileRoom status=$status ($msg)")
            }

            val data = (root["data"] as? JsonObject)
                ?: throw IllegalStateException("虎牙 profileRoom 缺少 data 对象")
            val liveData = data["liveData"] as? JsonObject
            val profileInfo = data["profileInfo"] as? JsonObject
            val streamObj = data["stream"] as? JsonObject

            val realRoomId = firstNonBlank(
                HuyaTarsCodec.parseFlexString(liveData?.get("profileRoom")),
                HuyaTarsCodec.parseFlexString(profileInfo?.get("profileRoom")),
                requestedRoomId
            )

            val firstStreamDataObj = ((streamObj?.get("data") as? JsonArray)?.firstOrNull() as? JsonObject)
            val gameLiveInfoObj = firstStreamDataObj?.get("gameLiveInfo") as? JsonObject
            val rawBaseList = (streamObj?.get("baseSteamInfoList") as? JsonArray)?.takeIf { it.isNotEmpty() }
                ?: (streamObj?.get("baseStreamInfoList") as? JsonArray)?.takeIf { it.isNotEmpty() }
                ?: (firstStreamDataObj?.get("gameStreamInfoList") as? JsonArray)?.takeIf { it.isNotEmpty() }
                ?: (streamObj?.get("gameStreamInfoList") as? JsonArray)?.takeIf { it.isNotEmpty() }
                ?: (data["gameStreamInfoList"] as? JsonArray).orEmpty()

            val topLevelChannelId = firstNonZero(
                HuyaTarsCodec.parseFlexLong(data["chTopId"]),
                HuyaTarsCodec.parseFlexLong(liveData?.get("channel")),
                HuyaTarsCodec.parseFlexLong(liveData?.get("liveChannel")),
                HuyaTarsCodec.parseFlexLong(gameLiveInfoObj?.get("channel"))
            )
            val topLevelSubChannelId = firstNonZero(
                HuyaTarsCodec.parseFlexLong(data["subChId"]),
                topLevelChannelId
            )
            val profileUid = HuyaTarsCodec.parseFlexLong(profileInfo?.get("uid"))
            val liveUid = firstNonZero(
                HuyaTarsCodec.parseFlexLong(liveData?.get("uid")),
                HuyaTarsCodec.parseFlexLong(gameLiveInfoObj?.get("uid"))
            )
            val yyid = firstNonZero(
                HuyaTarsCodec.parseFlexLong(profileInfo?.get("yyid")),
                HuyaTarsCodec.parseFlexLong(liveData?.get("yyid")),
                HuyaTarsCodec.parseFlexLong(gameLiveInfoObj?.get("yyid"))
            )
            val defaultBitrate = firstNonZero(
                HuyaTarsCodec.parseFlexLong(liveData?.get("bitRate")),
                HuyaTarsCodec.parseFlexLong(gameLiveInfoObj?.get("bitRate"))
            ).toInt().coerceAtLeast(0)

            val rawCandidates = parseStreamCandidatesFromArray(
                array = rawBaseList,
                fallbackChannelId = topLevelChannelId,
                fallbackSubChannelId = topLevelSubChannelId,
                fallbackPresenterUid = firstNonZero(profileUid, liveUid)
            )

            val lChannelId = firstNonZero(
                rawCandidates.firstOrNull()?.lChannelId ?: 0L,
                topLevelChannelId,
                profileUid,
                liveUid,
                yyid
            )
            val lSubChannelId = firstNonZero(
                rawCandidates.firstOrNull()?.lSubChannelId ?: 0L,
                topLevelSubChannelId,
                lChannelId
            )
            val presenterUid = firstNonZero(
                rawCandidates.firstOrNull()?.presenterUid ?: 0L,
                profileUid,
                liveUid
            )

            val liveStatusStr = HuyaTarsCodec.parseFlexString(data["liveStatus"]).uppercase()
            val realLiveStatusStr = HuyaTarsCodec.parseFlexString(data["realLiveStatus"]).uppercase()
            val liveStatus = when {
                liveStatusStr == "REPLAY" || realLiveStatusStr == "REPLAY" -> LiveStatus.REPLAY
                liveStatusStr == "ON" && realLiveStatusStr == "OFF" -> LiveStatus.REPLAY
                liveStatusStr == "ON" -> LiveStatus.LIVE
                liveStatusStr == "OFF" -> LiveStatus.OFFLINE
                rawCandidates.isNotEmpty() -> LiveStatus.LIVE
                else -> LiveStatus.OFFLINE
            }

            val bitRateInfoStr = HuyaTarsCodec.parseFlexString(liveData?.get("bitRateInfo"))
            val bitRateInfoArr = if (bitRateInfoStr.startsWith("[")) {
                runCatching { jsonParser.parseToJsonElement(bitRateInfoStr).jsonArray }.getOrNull()
            } else {
                null
            }
            val flvRateArr = ((streamObj?.get("flv") as? JsonObject)?.get("rateArray") as? JsonArray)
            val vMultiStreamArr = (streamObj?.get("vMultiStreamInfo") as? JsonArray)
                ?: (data["vMultiStreamInfo"] as? JsonArray)
            val qualities = parseStreamQualities(bitRateInfoArr ?: flvRateArr ?: vMultiStreamArr)

            val replayDataObj = data["replayData"] as? JsonObject
            val replayHlsUrl = HuyaAntiCodeSigner.upgradeToHttps(
                firstNonBlank(
                    HuyaTarsCodec.parseFlexString(liveData?.get("hls")),
                    HuyaTarsCodec.parseFlexString(liveData?.get("hlsUrl")),
                    HuyaTarsCodec.parseFlexString(liveData?.get("sHlsUrl")),
                    HuyaTarsCodec.parseFlexString(data["hls"]),
                    HuyaTarsCodec.parseFlexString(data["hlsUrl"]),
                    HuyaTarsCodec.parseFlexString(replayDataObj?.get("hlsUrl")),
                    HuyaTarsCodec.parseFlexString(replayDataObj?.get("hls"))
                )
            )

            val streamerName = firstNonBlank(
                HuyaTarsCodec.parseFlexString(profileInfo?.get("nick")),
                HuyaTarsCodec.parseFlexString(liveData?.get("nick")),
                "房间 $realRoomId"
            )
            val title = NetworkClientFactory.htmlUnescape(
                firstNonBlank(
                    HuyaTarsCodec.parseFlexString(liveData?.get("introduction")),
                    HuyaTarsCodec.parseFlexString(liveData?.get("roomName")),
                    streamerName
                )
            )
            val coverUrl = normalizeHuyaCover(
                HuyaTarsCodec.parseFlexString(liveData?.get("screenshot"))
            )
            val avatarUrl = NetworkClientFactory.normalizeImageUrl(
                firstNonBlank(
                    HuyaTarsCodec.parseFlexString(profileInfo?.get("avatar180")),
                    HuyaTarsCodec.parseFlexString(liveData?.get("avatar180"))
                )
            )
            val areaName = firstNonBlank(
                HuyaTarsCodec.parseFlexString(liveData?.get("gameFullName")),
                HuyaTarsCodec.parseFlexString(liveData?.get("gameHostName"))
            )
            val viewerCount = firstNonZero(
                HuyaTarsCodec.parseFlexLong(liveData?.get("totalCount")),
                HuyaTarsCodec.parseFlexLong(liveData?.get("userCount"))
            )
            val introduction = NetworkClientFactory.htmlUnescape(
                firstNonBlank(
                    HuyaTarsCodec.parseFlexString(liveData?.get("contentIntro")),
                    HuyaTarsCodec.parseFlexString(data["welcomeText"]),
                    title
                )
            )

            val extraData = buildExtraData(lChannelId, lSubChannelId, yyid, presenterUid)
            val room = LiveRoom(
                platform = Platform.HUYA,
                roomId = requestedRoomId,
                realRoomId = realRoomId,
                title = title,
                coverUrl = coverUrl,
                streamerName = streamerName,
                streamerAvatar = avatarUrl,
                areaName = areaName,
                viewerCount = viewerCount,
                status = liveStatus,
                introduction = introduction,
                extraData = extraData
            )

            return HuyaRoomSnapshot(
                room = room,
                lChannelId = lChannelId,
                lSubChannelId = lSubChannelId,
                lYyid = yyid,
                presenterUid = presenterUid,
                candidates = rawCandidates,
                qualities = qualities,
                defaultBitrate = defaultBitrate,
                replayHlsUrl = replayHlsUrl
            )
        }

        internal fun parseMobileHtmlInit(
            requestedRoomId: String,
            html: String
        ): HuyaRoomSnapshot {
            val initJson = extractHnfGlobalInitJson(html)
                ?: throw IllegalStateException("无法从 m.huya.com/$requestedRoomId 提取 HNF_GLOBAL_INIT")
            val root = jsonParser.parseToJsonElement(initJson).jsonObject
            val roomInfo = (root["roomInfo"] as? JsonObject)
                ?: throw IllegalStateException("虎牙 HNF_GLOBAL_INIT 缺少 roomInfo")

            val eLiveStatus = HuyaTarsCodec.parseFlexLong(roomInfo["eLiveStatus"]).toInt()
            val tLiveInfo = roomInfo["tLiveInfo"] as? JsonObject
            val tProfileInfo = roomInfo["tProfileInfo"] as? JsonObject

            val realRoomId = firstNonBlank(
                HuyaTarsCodec.parseFlexString(tLiveInfo?.get("lProfileRoom"))
                    .takeIf { it != "0" }.orEmpty(),
                HuyaTarsCodec.parseFlexString(tProfileInfo?.get("lProfileRoom"))
                    .takeIf { it != "0" }.orEmpty(),
                requestedRoomId
            )

            val regexChannelId = channelIdRegex.find(html)?.groupValues?.getOrNull(1)
                ?.let { HuyaTarsCodec.parseFlexLong(it) } ?: 0L
            val regexSubChannelId = subChannelIdRegex.find(html)?.groupValues?.getOrNull(1)
                ?.let { HuyaTarsCodec.parseFlexLong(it) } ?: 0L
            val regexPresenterUid = presenterUidRegex.find(html)?.groupValues?.getOrNull(1)
                ?.let { HuyaTarsCodec.parseFlexLong(it) } ?: 0L

            val yyid = firstNonZero(
                HuyaTarsCodec.parseFlexLong(tLiveInfo?.get("lYyid")),
                HuyaTarsCodec.parseFlexLong(tProfileInfo?.get("lYyid"))
            )
            val profileUid = firstNonZero(
                HuyaTarsCodec.parseFlexLong(tProfileInfo?.get("lUid")),
                HuyaTarsCodec.parseFlexLong(tProfileInfo?.get("uid"))
            )
            val liveUid = firstNonZero(
                HuyaTarsCodec.parseFlexLong(tLiveInfo?.get("lUid")),
                HuyaTarsCodec.parseFlexLong(tLiveInfo?.get("uid"))
            )
            val defaultBitrate = firstNonZero(
                HuyaTarsCodec.parseFlexLong(tLiveInfo?.get("iBitRate")),
                HuyaTarsCodec.parseFlexLong(tLiveInfo?.get("bitRate"))
            ).toInt().coerceAtLeast(0)

            val tStreamInfo = tLiveInfo?.get("tLiveStreamInfo") as? JsonObject
            val vStreamArray = ((tStreamInfo?.get("vStreamInfo") as? JsonObject)?.get("value") as? JsonArray)
                .orEmpty()
            val vBitRateArray = ((tStreamInfo?.get("vBitRateInfo") as? JsonObject)?.get("value") as? JsonArray)
                ?: ((tStreamInfo?.get("vMultiStreamInfo") as? JsonObject)?.get("value") as? JsonArray)
                ?: (tStreamInfo?.get("vMultiStreamInfo") as? JsonArray)

            val candidates = parseStreamCandidatesFromArray(
                array = vStreamArray,
                fallbackChannelId = regexChannelId,
                fallbackSubChannelId = firstNonZero(regexSubChannelId, regexChannelId),
                fallbackPresenterUid = firstNonZero(regexPresenterUid, profileUid, liveUid)
            )

            val lChannelId = firstNonZero(
                candidates.firstOrNull()?.lChannelId ?: 0L,
                regexChannelId,
                HuyaTarsCodec.parseFlexLong(tLiveInfo?.get("lLiveChannel")),
                profileUid,
                liveUid,
                yyid
            )
            val lSubChannelId = firstNonZero(
                candidates.firstOrNull()?.lSubChannelId ?: 0L,
                regexSubChannelId,
                lChannelId
            )
            val presenterUid = firstNonZero(
                candidates.firstOrNull()?.presenterUid ?: 0L,
                regexPresenterUid,
                profileUid,
                liveUid
            )

            val status = when (eLiveStatus) {
                2 -> LiveStatus.LIVE
                3 -> LiveStatus.REPLAY
                else -> if (candidates.isNotEmpty() && eLiveStatus != 1) LiveStatus.LIVE else LiveStatus.OFFLINE
            }

            val qualities = parseStreamQualities(vBitRateArray)
            val tReplayVideoInfo = (roomInfo["tReplayInfo"] as? JsonObject)
                ?.get("tReplayVideoInfo") as? JsonObject
            val replayHlsUrl = HuyaAntiCodeSigner.upgradeToHttps(
                firstNonBlank(
                    HuyaTarsCodec.parseFlexString(tReplayVideoInfo?.get("sHlsUrl")),
                    HuyaTarsCodec.parseFlexString(tReplayVideoInfo?.get("sUrl")),
                    HuyaTarsCodec.parseFlexString(tLiveInfo?.get("hls")),
                    HuyaTarsCodec.parseFlexString(tLiveInfo?.get("hlsUrl")),
                    HuyaTarsCodec.parseFlexString(tLiveInfo?.get("sHlsUrl"))
                )
            )
            val streamerName = firstNonBlank(
                HuyaTarsCodec.parseFlexString(tProfileInfo?.get("sNick")),
                HuyaTarsCodec.parseFlexString(tLiveInfo?.get("sNick")),
                "房间 $realRoomId"
            )
            val title = NetworkClientFactory.htmlUnescape(
                firstNonBlank(
                    HuyaTarsCodec.parseFlexString(tLiveInfo?.get("sIntroduction")),
                    HuyaTarsCodec.parseFlexString(tLiveInfo?.get("sRoomName")),
                    streamerName
                )
            )
            val coverUrl = normalizeHuyaCover(
                HuyaTarsCodec.parseFlexString(tLiveInfo?.get("sScreenshot"))
            )
            val avatarUrl = NetworkClientFactory.normalizeImageUrl(
                firstNonBlank(
                    HuyaTarsCodec.parseFlexString(tProfileInfo?.get("sAvatar180")),
                    HuyaTarsCodec.parseFlexString(tLiveInfo?.get("sAvatar180"))
                )
            )
            val areaName = firstNonBlank(
                HuyaTarsCodec.parseFlexString(tLiveInfo?.get("sGameFullName")),
                HuyaTarsCodec.parseFlexString(tLiveInfo?.get("sGameHostName"))
            )
            val viewerCount = firstNonZero(
                HuyaTarsCodec.parseFlexLong(tLiveInfo?.get("lTotalCount")),
                HuyaTarsCodec.parseFlexLong(tLiveInfo?.get("lUserCount"))
            )
            val introduction = NetworkClientFactory.htmlUnescape(
                firstNonBlank(
                    HuyaTarsCodec.parseFlexString(root["welcomeText"]),
                    title
                )
            )

            val room = LiveRoom(
                platform = Platform.HUYA,
                roomId = requestedRoomId,
                realRoomId = realRoomId,
                title = title,
                coverUrl = coverUrl,
                streamerName = streamerName,
                streamerAvatar = avatarUrl,
                areaName = areaName,
                viewerCount = viewerCount,
                status = status,
                introduction = introduction,
                extraData = buildExtraData(lChannelId, lSubChannelId, yyid, presenterUid)
            )

            return HuyaRoomSnapshot(
                room = room,
                lChannelId = lChannelId,
                lSubChannelId = lSubChannelId,
                lYyid = yyid,
                presenterUid = presenterUid,
                candidates = candidates,
                qualities = qualities,
                defaultBitrate = defaultBitrate,
                replayHlsUrl = replayHlsUrl
            )
        }

        internal fun extractHnfGlobalInitJson(html: String): String? {
            val markerIdx = html.indexOf("HNF_GLOBAL_INIT")
            if (markerIdx < 0) return null
            val eqIdx = html.indexOf('=', markerIdx)
            if (eqIdx < 0) return null
            val startBrace = html.indexOf('{', eqIdx)
            if (startBrace < 0) return null

            var depth = 0
            var inString = false
            var escaped = false
            var endBrace = -1

            for (i in startBrace until html.length) {
                val ch = html[i]
                if (escaped) {
                    escaped = false
                    continue
                }
                if (ch == '\\' && inString) {
                    escaped = true
                    continue
                }
                if (ch == '"') {
                    inString = !inString
                    continue
                }
                if (!inString) {
                    if (ch == '{') {
                        depth++
                    } else if (ch == '}') {
                        depth--
                        if (depth == 0) {
                            endBrace = i
                            break
                        }
                    }
                }
            }

            if (endBrace <= startBrace) return null
            val rawJsObj = html.substring(startBrace, endBrace + 1)
            return jsFunctionRegex.replace(rawJsObj, "\"\"")
        }

        private fun parseStreamCandidatesFromArray(
            array: List<JsonElement>,
            fallbackChannelId: Long,
            fallbackSubChannelId: Long,
            fallbackPresenterUid: Long
        ): List<HuyaCdnCandidate> {
            if (array.isEmpty()) return emptyList()
            val list = ArrayList<HuyaCdnCandidate>(array.size)
            for (elem in array) {
                val obj = elem as? JsonObject ?: continue
                val cdnType = HuyaTarsCodec.parseFlexString(obj["sCdnType"]).trim()
                val flvUrl = HuyaTarsCodec.parseFlexString(obj["sFlvUrl"]).trim()
                val streamName = HuyaTarsCodec.parseFlexString(obj["sStreamName"]).trim()
                if (cdnType.isEmpty() || flvUrl.isEmpty() || streamName.isEmpty()) continue

                val itemChannelId = HuyaTarsCodec.parseFlexLong(obj["lChannelId"])
                val itemPresenterUid = HuyaTarsCodec.parseFlexLong(obj["lPresenterUid"])
                val chId = firstNonZero(
                    itemChannelId,
                    fallbackChannelId
                )
                val subChId = firstNonZero(
                    HuyaTarsCodec.parseFlexLong(obj["lSubChannelId"]),
                    fallbackSubChannelId,
                    chId
                )
                // Strict order: streamItem.lPresenterUid -> profileInfo.uid -> liveData.uid -> streamItem.lChannelId
                val presUid = firstNonZero(
                    itemPresenterUid,
                    fallbackPresenterUid,
                    itemChannelId
                )
                val webPriorityRate = obj["iWebPriorityRate"]
                    ?.let { HuyaTarsCodec.parseFlexLong(it).toInt() }
                    ?: 0
                val hlsUrl = HuyaTarsCodec.parseFlexString(obj["sHlsUrl"]).trim()
                val hlsAntiCode = HuyaTarsCodec.parseFlexString(obj["sHlsAntiCode"]).trim()

                list.add(
                    HuyaCdnCandidate(
                        cdnType = cdnType,
                        flvUrl = flvUrl,
                        streamName = streamName,
                        flvAntiCode = HuyaTarsCodec.parseFlexString(obj["sFlvAntiCode"]),
                        lChannelId = chId,
                        lSubChannelId = subChId,
                        presenterUid = presUid,
                        webPriorityRate = webPriorityRate,
                        hlsUrl = hlsUrl,
                        hlsAntiCode = hlsAntiCode
                    )
                )
            }

            if (list.isEmpty()) return emptyList()

            // Filter out self-built P2P/throttled CDNs (HY, HUYA, HYZJ) whenever >=1 non-blacklisted CDN exists
            val nonBlacklisted = list.filterNot {
                it.cdnType.trim().uppercase() in BLACKLISTED_P2P_CDNS
            }
            val pool = if (nonBlacklisted.isNotEmpty()) nonBlacklisted else list

            // Deprioritize iWebPriorityRate < 0 behind all >= 0 CDNs; sort by webPriorityRate DESC, then cdnPriority ASC
            val sorted = pool.sortedWith(
                compareByDescending<HuyaCdnCandidate> { it.webPriorityRate >= 0 }
                    .thenByDescending { it.webPriorityRate }
                    .thenBy { HuyaAntiCodeSigner.cdnPriority(it.cdnType) }
            )
            val seenCdn = HashSet<String>()
            val seenEndpoint = HashSet<Pair<String, String>>()
            return sorted.filter { cand ->
                val normCdn = cand.cdnType.trim().uppercase()
                val normFlvBase = HuyaAntiCodeSigner.upgradeToHttps(cand.flvUrl)
                    .trim()
                    .lowercase()
                    .removeSuffix("/")
                val endpointKey = normFlvBase to cand.streamName.trim()
                if (normCdn in seenCdn || endpointKey in seenEndpoint) {
                    false
                } else {
                    seenCdn.add(normCdn)
                    seenEndpoint.add(endpointKey)
                    true
                }
            }
        }

        private fun parseStreamQualities(rateArray: JsonArray?): List<StreamQuality> {
            val entries = ArrayList<Pair<Int, String>>()
            if (rateArray != null) {
                val hasAvcTier = rateArray.any { elem ->
                    val obj = elem as? JsonObject ?: return@any false
                    HuyaTarsCodec.parseFlexLong(obj["iCodecType"]) == 0L
                }
                for (elem in rateArray) {
                    val obj = elem as? JsonObject ?: continue
                    val displayName = HuyaTarsCodec.parseFlexString(obj["sDisplayName"]).trim()
                    if (displayName.contains("HDR", ignoreCase = true)) continue
                    val codecType = obj["iCodecType"]?.let { HuyaTarsCodec.parseFlexLong(it) } ?: 0L
                    if (hasAvcTier && codecType != 0L) continue

                    val bitRate = HuyaTarsCodec.parseFlexLong(obj["iBitRate"]).toInt().coerceAtLeast(0)
                    entries.add(bitRate to displayName)
                }
            }

            val originEntry = entries.firstOrNull { it.first == 0 }
            val originLabel = when {
                originEntry == null || originEntry.second.isBlank() || originEntry.second == "原画" -> "原画"
                originEntry.second.contains("原画") -> originEntry.second
                else -> "原画 · ${originEntry.second}"
            }

            val positiveTiers = entries
                .filter { it.first > 0 }
                .distinctBy { it.first }
                .sortedByDescending { it.first }

            return buildList {
                add(StreamQuality(id = "0", name = originLabel, bitrate = 0, sortOrder = 0))
                positiveTiers.forEachIndexed { index, (bitrate, label) ->
                    add(
                        StreamQuality(
                            id = bitrate.toString(),
                            name = label.ifBlank { "${bitrate}K" },
                            bitrate = bitrate,
                            sortOrder = index + 1
                        )
                    )
                }
            }
        }

        internal fun parseLiveListByPageJson(
            jsonText: String,
            fallbackAreaName: String = ""
        ): List<LiveRoom> {
            val root = jsonParser.parseToJsonElement(jsonText).jsonObject
            val data = root["data"] as? JsonObject ?: return emptyList()
            val datas = data["datas"] as? JsonArray ?: return emptyList()

            val result = ArrayList<LiveRoom>(datas.size)
            val seen = HashSet<String>()
            for (elem in datas) {
                val obj = elem as? JsonObject ?: continue
                val roomId = HuyaTarsCodec.parseFlexString(obj["profileRoom"])
                if (roomId.isEmpty() || roomId == "0" || !seen.add(roomId)) continue

                val nick = HuyaTarsCodec.parseFlexString(obj["nick"]).ifBlank { "房间 $roomId" }
                val title = NetworkClientFactory.htmlUnescape(
                    firstNonBlank(
                        HuyaTarsCodec.parseFlexString(obj["introduction"]),
                        HuyaTarsCodec.parseFlexString(obj["roomName"]),
                        nick
                    )
                )
                val cover = normalizeHuyaCover(HuyaTarsCodec.parseFlexString(obj["screenshot"]))
                val avatar = NetworkClientFactory.normalizeImageUrl(
                    HuyaTarsCodec.parseFlexString(obj["avatar180"])
                )
                val area = firstNonBlank(
                    HuyaTarsCodec.parseFlexString(obj["gameFullName"]),
                    HuyaTarsCodec.parseFlexString(obj["gameHostName"]),
                    fallbackAreaName
                )
                val viewers = firstNonZero(
                    HuyaTarsCodec.parseFlexLong(obj["totalCount"]),
                    HuyaTarsCodec.parseFlexLong(obj["userCount"])
                )
                val lChannelId = firstNonZero(
                    HuyaTarsCodec.parseFlexLong(obj["liveChannel"]),
                    HuyaTarsCodec.parseFlexLong(obj["channel"])
                )
                val yyid = HuyaTarsCodec.parseFlexLong(obj["yyid"])
                val uid = HuyaTarsCodec.parseFlexLong(obj["uid"])

                result.add(
                    LiveRoom(
                        platform = Platform.HUYA,
                        roomId = roomId,
                        realRoomId = roomId,
                        title = title,
                        coverUrl = cover,
                        streamerName = nick,
                        streamerAvatar = avatar,
                        areaName = area,
                        viewerCount = viewers,
                        status = LiveStatus.LIVE,
                        extraData = buildExtraData(
                            lChannelId = lChannelId,
                            lSubChannelId = lChannelId,
                            lYyid = yyid,
                            presenterUid = firstNonZero(lChannelId, uid, yyid)
                        )
                    )
                )
            }
            return result
        }

        internal fun parseLiveHttpUiListJson(
            jsonText: String,
            fallbackAreaName: String = ""
        ): List<LiveRoom> {
            val root = jsonParser.parseToJsonElement(jsonText).jsonObject
            val vList = root["vList"] as? JsonArray ?: return emptyList()
            val result = ArrayList<LiveRoom>(vList.size)
            val seen = HashSet<String>()
            for (elem in vList) {
                val obj = elem as? JsonObject ?: continue
                val roomId = HuyaTarsCodec.parseFlexString(obj["lProfileRoom"])
                if (roomId.isEmpty() || roomId == "0" || !seen.add(roomId)) continue

                val nick = HuyaTarsCodec.parseFlexString(obj["sNick"]).ifBlank { "房间 $roomId" }
                val title = NetworkClientFactory.htmlUnescape(
                    firstNonBlank(
                        HuyaTarsCodec.parseFlexString(obj["sIntroduction"]),
                        HuyaTarsCodec.parseFlexString(obj["sRoomName"]),
                        nick
                    )
                )
                val lChannelId = HuyaTarsCodec.parseFlexLong(obj["lChannel"])
                val yyid = HuyaTarsCodec.parseFlexLong(obj["lYyid"])
                val uid = HuyaTarsCodec.parseFlexLong(obj["lUid"])

                result.add(
                    LiveRoom(
                        platform = Platform.HUYA,
                        roomId = roomId,
                        realRoomId = roomId,
                        title = title,
                        coverUrl = normalizeHuyaCover(HuyaTarsCodec.parseFlexString(obj["sScreenshot"])),
                        streamerName = nick,
                        streamerAvatar = NetworkClientFactory.normalizeImageUrl(
                            HuyaTarsCodec.parseFlexString(obj["sAvatar180"])
                        ),
                        areaName = firstNonBlank(
                            HuyaTarsCodec.parseFlexString(obj["sGameFullName"]),
                            HuyaTarsCodec.parseFlexString(obj["sGameHostName"]),
                            fallbackAreaName
                        ),
                        viewerCount = firstNonZero(
                            HuyaTarsCodec.parseFlexLong(obj["lTotalCount"]),
                            HuyaTarsCodec.parseFlexLong(obj["lUserCount"])
                        ),
                        status = LiveStatus.LIVE,
                        extraData = buildExtraData(
                            lChannelId = lChannelId,
                            lSubChannelId = lChannelId,
                            lYyid = yyid,
                            presenterUid = firstNonZero(lChannelId, uid, yyid)
                        )
                    )
                )
            }
            return result
        }

        internal fun parseBussLiveCategoriesJson(
            jsonText: String,
            parentId: String,
            parentName: String
        ): List<LiveCategory> {
            val root = jsonParser.parseToJsonElement(jsonText).jsonObject
            val dataArr = root["data"] as? JsonArray ?: return emptyList()
            val out = ArrayList<LiveCategory>(dataArr.size)
            val seen = HashSet<String>()
            for (elem in dataArr) {
                val obj = elem as? JsonObject ?: continue
                if (HuyaTarsCodec.parseFlexLong(obj["isHide"]) == 1L) continue
                val gid = HuyaTarsCodec.parseFlexString(obj["gid"]).substringBefore(',').trim()
                if (gid.isEmpty() || gid == "0" || !seen.add(gid)) continue
                val name = firstNonBlank(
                    HuyaTarsCodec.parseFlexString(obj["gameFullName"]),
                    HuyaTarsCodec.parseFlexString(obj["gameHostName"])
                )
                if (name.isEmpty()) continue
                out.add(
                    LiveCategory(
                        platform = Platform.HUYA,
                        id = gid,
                        parentId = parentId,
                        name = name,
                        parentName = parentName,
                        iconUrl = "https://huyaimg.msstatic.com/cdnimage/game/$gid-MS.jpg"
                    )
                )
            }
            return out
        }

        internal fun parseSearchResponseJson(
            jsonText: String,
            start: Int = 0,
            rows: Int = SEARCH_ROWS_PER_PAGE
        ): List<LiveRoom> {
            val root = jsonParser.parseToJsonElement(jsonText).jsonObject
            val responseObj = root["response"] as? JsonObject ?: return emptyList()

            val rawAnchorDocs = ((responseObj["1"] as? JsonObject)?.get("docs") as? JsonArray).orEmpty()
            val rawLiveDocs = ((responseObj["3"] as? JsonObject)?.get("docs") as? JsonArray).orEmpty()
            val liveDocs: List<JsonElement> = if (start > 0 && rawLiveDocs.size > start) {
                rawLiveDocs.drop(start).take(rows)
            } else {
                rawLiveDocs
            }
            val anchorDocs: List<JsonElement> = if (start > 0 && rawAnchorDocs.size > start) {
                rawAnchorDocs.drop(start).take(rows)
            } else {
                rawAnchorDocs
            }

            // Index anchor avatars and metadata by room_id from response["1"]
            val anchorAvatarByRoom = HashMap<String, String>(rawAnchorDocs.size)
            for (elem in rawAnchorDocs) {
                val obj = elem as? JsonObject ?: continue
                val rid = HuyaTarsCodec.parseFlexString(obj["room_id"])
                val avatar = NetworkClientFactory.normalizeImageUrl(
                    HuyaTarsCodec.parseFlexString(obj["game_avatarUrl180"])
                )
                if (rid.isNotEmpty() && avatar.isNotEmpty()) {
                    anchorAvatarByRoom[rid] = avatar
                }
            }

            val rooms = ArrayList<LiveRoom>(SEARCH_ROWS_PER_PAGE * 2)
            val seen = HashSet<String>()

            // 1) Rich live rooms from response["3"] (includes cover screenshot & viewer count)
            for (elem in liveDocs) {
                val obj = elem as? JsonObject ?: continue
                val roomId = HuyaTarsCodec.parseFlexString(obj["room_id"])
                if (roomId.isEmpty() || roomId == "0" || !seen.add(roomId)) continue

                val nick = stripSearchHtml(HuyaTarsCodec.parseFlexString(obj["game_nick"]))
                    .ifBlank { "房间 $roomId" }
                val title = stripSearchHtml(
                    firstNonBlank(
                        HuyaTarsCodec.parseFlexString(obj["game_introduction"]),
                        HuyaTarsCodec.parseFlexString(obj["game_roomName"]),
                        nick
                    )
                )
                val cover = normalizeHuyaCover(HuyaTarsCodec.parseFlexString(obj["game_screenshot"]))
                val avatar = anchorAvatarByRoom[roomId]
                    ?: NetworkClientFactory.normalizeImageUrl(HuyaTarsCodec.parseFlexString(obj["game_imgUrl"]))
                val area = stripSearchHtml(HuyaTarsCodec.parseFlexString(obj["gameName"]))
                val viewers = HuyaTarsCodec.parseFlexLong(obj["game_total_count"])
                val chId = HuyaTarsCodec.parseFlexLong(obj["game_channel"])
                val subChId = firstNonZero(HuyaTarsCodec.parseFlexLong(obj["game_subChannel"]), chId)
                val yyid = HuyaTarsCodec.parseFlexLong(obj["yyid"])
                val uid = HuyaTarsCodec.parseFlexLong(obj["uid"])

                rooms.add(
                    LiveRoom(
                        platform = Platform.HUYA,
                        roomId = roomId,
                        realRoomId = roomId,
                        title = title,
                        coverUrl = cover,
                        streamerName = nick,
                        streamerAvatar = avatar,
                        areaName = area,
                        viewerCount = viewers,
                        status = LiveStatus.LIVE,
                        extraData = buildExtraData(chId, subChId, yyid, firstNonZero(chId, uid, yyid))
                    )
                )
            }

            // 2) Anchor matches from response["1"] (catches exact nickname matches & offline streamers)
            val offlineAnchors = ArrayList<LiveRoom>()
            for (elem in anchorDocs) {
                val obj = elem as? JsonObject ?: continue
                val roomId = HuyaTarsCodec.parseFlexString(obj["room_id"])
                if (roomId.isEmpty() || roomId == "0" || !seen.add(roomId)) continue

                val isLive = HuyaTarsCodec.parseFlexBoolean(obj["gameLiveOn"])
                val nick = stripSearchHtml(HuyaTarsCodec.parseFlexString(obj["game_nick"]))
                    .ifBlank { "房间 $roomId" }
                val title = stripSearchHtml(
                    HuyaTarsCodec.parseFlexString(obj["live_intro"]).ifBlank { nick }
                )
                val avatar = NetworkClientFactory.normalizeImageUrl(
                    HuyaTarsCodec.parseFlexString(obj["game_avatarUrl180"])
                )
                val area = stripSearchHtml(HuyaTarsCodec.parseFlexString(obj["game_name"]))
                val chId = firstNonZero(
                    HuyaTarsCodec.parseFlexLong(obj["game_longChannel"]),
                    HuyaTarsCodec.parseFlexLong(obj["game_channel"])
                )
                val subChId = firstNonZero(HuyaTarsCodec.parseFlexLong(obj["game_subChannel"]), chId)
                val yyid = HuyaTarsCodec.parseFlexLong(obj["yyid"])
                val uid = HuyaTarsCodec.parseFlexLong(obj["uid"])

                val mapped = LiveRoom(
                    platform = Platform.HUYA,
                    roomId = roomId,
                    realRoomId = roomId,
                    title = title,
                    coverUrl = avatar,
                    streamerName = nick,
                    streamerAvatar = avatar,
                    areaName = area,
                    viewerCount = HuyaTarsCodec.parseFlexLong(obj["game_activityCount"]),
                    status = if (isLive) LiveStatus.LIVE else LiveStatus.OFFLINE,
                    extraData = buildExtraData(chId, subChId, yyid, firstNonZero(chId, uid, yyid))
                )
                if (isLive) {
                    rooms.add(mapped)
                } else {
                    offlineAnchors.add(mapped)
                }
            }

            rooms.addAll(offlineAnchors)
            return rooms
        }

        private fun selectQuality(
            qualities: List<StreamQuality>,
            preferredId: String?
        ): StreamQuality {
            val pref = preferredId?.trim().orEmpty()
            if (pref.isEmpty() || pref == "0" || pref.equals("origin", true) ||
                pref.equals("source", true) || pref.contains("原画")
            ) {
                return qualities.firstOrNull { it.bitrate == 0 } ?: qualities.first()
            }
            qualities.firstOrNull {
                it.id.equals(pref, ignoreCase = true) || it.name.equals(pref, ignoreCase = true)
            }?.let { return it }

            val nonZero = qualities.filter { it.bitrate > 0 }
            if (pref.equals("high", true) || pref.equals("hd", true) || pref.contains("蓝光")) {
                return nonZero.maxByOrNull { it.bitrate } ?: qualities.first()
            }
            if (pref.equals("standard", true) || pref.equals("sd", true) || pref.contains("流畅")) {
                return nonZero.minByOrNull { it.bitrate } ?: qualities.last()
            }
            pref.toIntOrNull()?.let { targetRate ->
                qualities.minByOrNull { kotlin.math.abs(it.bitrate - targetRate) }?.let { return it }
            }
            return qualities.first()
        }

        private fun selectLineIndex(
            lines: List<StreamLine>,
            preferredLineId: String?
        ): Int {
            val pref = preferredLineId?.trim().orEmpty()
            if (pref.isEmpty()) return 0
            lines.indexOfFirst {
                it.id.equals(pref, ignoreCase = true) ||
                    it.cdnTag.equals(pref, ignoreCase = true) ||
                    it.name.equals(pref, ignoreCase = true)
            }.takeIf { it >= 0 }?.let { return it }

            lines.indexOfFirst {
                it.cdnTag.startsWith(pref, ignoreCase = true)
            }.takeIf { it >= 0 }?.let { return it }

            return 0
        }

        private fun normalizeHuyaCover(raw: String): String {
            val https = NetworkClientFactory.normalizeImageUrl(raw)
            if (https.isEmpty()) return ""
            return if (!https.contains('?') && https.contains("msstatic.com")) {
                "$https?x-oss-process=style/w338_h190&"
            } else {
                https
            }
        }

        private fun stripSearchHtml(raw: String): String =
            NetworkClientFactory.htmlUnescape(htmlTagRegex.replace(raw, "")).trim()

        private fun buildExtraData(
            lChannelId: Long,
            lSubChannelId: Long,
            lYyid: Long,
            presenterUid: Long
        ): Map<String, String> = buildMap {
            if (lChannelId != 0L) put("lChannelId", lChannelId.toString())
            if (lSubChannelId != 0L) put("lSubChannelId", lSubChannelId.toString())
            if (lYyid != 0L) put("lYyid", lYyid.toString())
            if (presenterUid != 0L) put("presenterUid", presenterUid.toString())
        }

        private fun firstNonBlank(vararg values: String): String =
            values.firstOrNull { it.isNotBlank() }?.trim().orEmpty()

        private fun firstNonZero(vararg values: Long): Long =
            values.firstOrNull { it != 0L } ?: 0L
    }
}
