package io.github.kasuganobot.stream.platform.huya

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
import io.github.kasuganobot.stream.core.platform.DanmakuClient
import io.github.kasuganobot.stream.core.platform.LivePlatformExtractor
import io.github.kasuganobot.stream.core.platform.PlatformAuthStore
import io.github.kasuganobot.stream.core.platform.QrLoginCapable
import io.github.kasuganobot.stream.core.platform.QrLoginSession
import io.github.kasuganobot.stream.core.platform.QrPollStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

class HuyaExtractor(
    private val authStore: PlatformAuthStore? = null,
    private val httpClient: OkHttpClient = NetworkClientFactory.apiClient
) : LivePlatformExtractor, QrLoginCapable {

    override val platform: Platform = Platform.HUYA

    internal val qrLoginClient: HuyaQrLoginClient = HuyaQrLoginClient(
        httpClient = httpClient,
        authStore = authStore
    )

    @Volatile
    private var cachedCategories: List<LiveCategoryGroup>? = null

    internal data class HuyaCdnCandidate(
        val cdnType: String,
        val flvUrl: String,
        val streamName: String,
        val flvAntiCode: String,
        val lChannelId: Long,
        val lSubChannelId: Long,
        val presenterUid: Long
    ) {
        fun effectivePresenterUid(fallbackUid: Long): Long = when {
            presenterUid != 0L -> presenterUid
            lChannelId != 0L -> lChannelId
            else -> fallbackUid
        }
    }

    internal data class HuyaRoomSnapshot(
        val room: LiveRoom,
        val lChannelId: Long,
        val lSubChannelId: Long,
        val lYyid: Long,
        val presenterUid: Long,
        val candidates: List<HuyaCdnCandidate>,
        val qualities: List<StreamQuality>
    )

    override suspend fun getPopularRooms(page: Int): Result<List<LiveRoom>> = runCatching {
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

    override suspend fun getCategories(): Result<List<LiveCategoryGroup>> = runCatching {
        cachedCategories?.takeIf { it.isNotEmpty() }?.let { return@runCatching it }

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
    ): Result<List<LiveRoom>> = runCatching {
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

        val primaryRooms = runCatching {
            val body = httpGetText(primaryUrl, userAgent = NetworkClientFactory.DESKTOP_CHROME_UA)
            parseLiveListByPageJson(body, fallbackAreaName = category.name)
        }.getOrDefault(emptyList())

        if (primaryRooms.isNotEmpty()) {
            return@runCatching primaryRooms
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
    ): Result<List<LiveRoom>> = runCatching {
        val trimmed = keyword.trim()
        if (trimmed.isEmpty()) return@runCatching emptyList()
        val safePage = page.coerceAtLeast(1)
        val startOffset = (safePage - 1) * SEARCH_ROWS_PER_PAGE

        val url = URL_SEARCH_CDN.toHttpUrl().newBuilder()
            .addQueryParameter("m", "Search")
            .addQueryParameter("do", "getSearchContent")
            .addQueryParameter("q", trimmed)
            .addQueryParameter("uid", "0")
            .addQueryParameter("v", "4")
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
        parseSearchResponseJson(body)
    }

    override suspend fun getRoomDetail(roomId: String): Result<LiveRoom> = runCatching {
        fetchRoomSnapshot(roomId).room
    }

    override suspend fun resolvePlayableStream(
        roomId: String,
        preferredQualityId: String?,
        preferredLineId: String?
    ): Result<PlayableStream> = runCatching {
        val snapshot = fetchRoomSnapshot(roomId)
        val candidates = snapshot.candidates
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

        val authCookie = HuyaCookieHelper.sanitizeCookieHeader(authStore?.getCookie(Platform.HUYA))
        val loginUid = HuyaCookieHelper.extractLoginUid(authCookie)
        val tokenCache = HashMap<String, HuyaAntiCodeSigner.TokenResult?>()
        var activeHeaders: Map<String, String> = HuyaAntiCodeSigner.wupPlaybackHeaders
        var minExpireEpochSec: Long? = null

        val candidateUrls = ArrayList<StreamCandidateUrl>(orderedIndices.size)
        for (idx in orderedIndices) {
            val cand = candidates[idx]
            val line = lines[idx]
            val presenterUid = cand.effectivePresenterUid(snapshot.presenterUid)
            require(presenterUid != 0L) {
                "无法解析虎牙主播 presenterUid / lChannelId (${snapshot.room.realRoomId})"
            }

            val wupResult = if (tokenCache.containsKey(cand.streamName)) {
                tokenCache[cand.streamName]
            } else {
                val fetched = HuyaAntiCodeSigner.fetchWupFlvToken(
                    httpClient = httpClient,
                    flvUrl = cand.flvUrl,
                    streamName = cand.streamName,
                    loginUid = loginUid,
                    cookie = authCookie
                ).getOrNull()
                tokenCache[cand.streamName] = fetched
                fetched
            }

            val (signedAnti, lineHeaders) = if (wupResult != null) {
                if (wupResult.expireTimeSec > 0) {
                    val exp = System.currentTimeMillis() / 1000L + wupResult.expireTimeSec
                    minExpireEpochSec = minExpireEpochSec?.let { minOf(it, exp) } ?: exp
                }
                val signed = HuyaAntiCodeSigner.buildAntiCode(
                    streamName = cand.streamName,
                    presenterUid = presenterUid,
                    rawToken = wupResult.flvToken
                )
                signed to wupResult.playbackHeaders
            } else {
                val fallbackSigned = HuyaAntiCodeSigner.buildWebFallbackAntiCode(
                    streamName = cand.streamName,
                    presenterUid = presenterUid,
                    rawWebAntiCode = cand.flvAntiCode
                )
                fallbackSigned to HuyaAntiCodeSigner.mobileFallbackPlaybackHeaders
            }

            if (candidateUrls.isEmpty()) {
                activeHeaders = lineHeaders
            }

            val signedUrl = HuyaAntiCodeSigner.buildSignedFlvUrl(
                baseFlvUrl = cand.flvUrl,
                streamName = cand.streamName,
                signedAntiCode = signedAnti,
                bitrate = selectedQuality.bitrate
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
            expiresAtEpochSec = minExpireEpochSec
        )
    }

    override fun createDanmakuClient(room: LiveRoom): DanmakuClient {
        return HuyaDanmakuClient(
            room = room,
            httpClient = httpClient,
            roomResolver = { targetRoomId -> fetchRoomSnapshot(targetRoomId) }
        )
    }

    override suspend fun createQrLoginSession(): Result<QrLoginSession> =
        qrLoginClient.createQrLoginSession()

    override suspend fun pollQrLoginSession(session: QrLoginSession): Result<QrPollStatus> =
        qrLoginClient.pollQrLoginSession(session)

    /**
     * Resolves full Huya room metadata, 64-bit `lChannelId` / `presenterUid`, CDN lines, and bitrates.
     *
     * Uses `mp.huya.com/cache.php?m=Live&do=profileRoom&roomid=<id>&showSecret=1` for numeric room IDs,
     * with seamless `m.huya.com/<id>` `window.HNF_GLOBAL_INIT` support for vanity slugs (like `lpl`)
     * and automatic cross-fallback.
     */
    internal suspend fun fetchRoomSnapshot(rawRoomId: String): HuyaRoomSnapshot {
        val cleanId = normalizeRoomId(rawRoomId)
        require(cleanId.isNotEmpty()) { "虎牙房间号不能为空" }

        val isNumeric = cleanId.all { it.isDigit() }
        if (isNumeric) {
            val profileAttempt = runCatching { fetchFromProfileRoom(cleanId, cleanId) }
            if (profileAttempt.isSuccess) {
                return profileAttempt.getOrThrow()
            }
            return fetchFromMobileHtml(cleanId)
        } else {
            // Vanity slugs (e.g. "lpl") return HTTP 200 status=422 on profileRoom; resolve via m.huya.com HNF_GLOBAL_INIT
            val mobileAttempt = runCatching { fetchFromMobileHtml(cleanId) }
            if (mobileAttempt.isSuccess) {
                val mobileSnap = mobileAttempt.getOrThrow()
                // If room is live/replay on mobile HTML but stream candidates were omitted, enrich via resolved numeric realRoomId
                if (mobileSnap.candidates.isEmpty() &&
                    mobileSnap.room.status != LiveStatus.OFFLINE &&
                    mobileSnap.room.realRoomId.all { it.isDigit() }
                ) {
                    runCatching {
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
            .build()
            .toString()

        val body = httpGetText(
            url = url,
            userAgent = HuyaAntiCodeSigner.FIREFOX_DESKTOP_UA,
            referer = HuyaAntiCodeSigner.HUYA_WEB_REFERER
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
        referer: String = HuyaAntiCodeSigner.HUYA_WEB_REFERER
    ): String = withContext(Dispatchers.IO) {
        val builder = Request.Builder()
            .url(url)
            .get()
            .header("User-Agent", userAgent)
            .header("Referer", referer)
            .header("Origin", referer.trimEnd('/'))
            .header("Accept", "*/*")

        val cookie = HuyaCookieHelper.sanitizeCookieHeader(authStore?.getCookie(Platform.HUYA))
        if (cookie.isNotEmpty()) {
            builder.header("Cookie", cookie)
        }

        httpClient.newCall(builder.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("Huya HTTP ${resp.code} for $url")
            }
            resp.body.string()
        }
    }

    companion object {
        private const val URL_CACHE_PHP = "https://www.huya.com/cache.php"
        private const val URL_MP_CACHE_PHP = "https://mp.huya.com/cache.php"
        private const val URL_BUSS_LIVE = "https://live.cdn.huya.com/liveconfig/game/bussLive"
        private const val URL_LIVE_HTTP_UI_LIST = "https://live.huya.com/liveHttpUI/getLiveList"
        private const val URL_SEARCH_CDN = "https://search.cdn.huya.com/"
        private const val SEARCH_ROWS_PER_PAGE = 20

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

            val rawBaseList = (streamObj?.get("baseSteamInfoList") as? JsonArray).orEmpty()
            val topLevelChannelId = firstNonZero(
                HuyaTarsCodec.parseFlexLong(data["chTopId"]),
                HuyaTarsCodec.parseFlexLong(liveData?.get("channel")),
                HuyaTarsCodec.parseFlexLong(liveData?.get("liveChannel"))
            )
            val topLevelSubChannelId = firstNonZero(
                HuyaTarsCodec.parseFlexLong(data["subChId"]),
                topLevelChannelId
            )
            val liveUid = HuyaTarsCodec.parseFlexLong(liveData?.get("uid"))
            val yyid = firstNonZero(
                HuyaTarsCodec.parseFlexLong(profileInfo?.get("yyid")),
                HuyaTarsCodec.parseFlexLong(liveData?.get("yyid"))
            )

            val rawCandidates = parseStreamCandidatesFromArray(
                array = rawBaseList,
                fallbackChannelId = topLevelChannelId,
                fallbackSubChannelId = topLevelSubChannelId,
                fallbackPresenterUid = firstNonZero(topLevelChannelId, liveUid, yyid)
            )

            val lChannelId = firstNonZero(
                rawCandidates.firstOrNull()?.lChannelId ?: 0L,
                topLevelChannelId,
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
                lChannelId,
                liveUid,
                yyid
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
            val qualities = parseStreamQualities(bitRateInfoArr ?: flvRateArr)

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
                qualities = qualities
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
            val liveUid = firstNonZero(
                HuyaTarsCodec.parseFlexLong(tLiveInfo?.get("lUid")),
                HuyaTarsCodec.parseFlexLong(tProfileInfo?.get("lUid"))
            )

            val tStreamInfo = tLiveInfo?.get("tLiveStreamInfo") as? JsonObject
            val vStreamArray = ((tStreamInfo?.get("vStreamInfo") as? JsonObject)?.get("value") as? JsonArray)
                .orEmpty()
            val vBitRateArray = ((tStreamInfo?.get("vBitRateInfo") as? JsonObject)?.get("value") as? JsonArray)

            val candidates = parseStreamCandidatesFromArray(
                array = vStreamArray,
                fallbackChannelId = regexChannelId,
                fallbackSubChannelId = firstNonZero(regexSubChannelId, regexChannelId),
                fallbackPresenterUid = firstNonZero(regexPresenterUid, regexChannelId, liveUid, yyid)
            )

            val lChannelId = firstNonZero(
                candidates.firstOrNull()?.lChannelId ?: 0L,
                regexChannelId,
                HuyaTarsCodec.parseFlexLong(tLiveInfo?.get("lLiveChannel")),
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
                lChannelId,
                liveUid,
                yyid
            )

            val status = when (eLiveStatus) {
                2 -> LiveStatus.LIVE
                3 -> LiveStatus.REPLAY
                else -> if (candidates.isNotEmpty() && eLiveStatus != 1) LiveStatus.LIVE else LiveStatus.OFFLINE
            }

            val qualities = parseStreamQualities(vBitRateArray)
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
                qualities = qualities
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

                val chId = firstNonZero(
                    HuyaTarsCodec.parseFlexLong(obj["lChannelId"]),
                    fallbackChannelId
                )
                val subChId = firstNonZero(
                    HuyaTarsCodec.parseFlexLong(obj["lSubChannelId"]),
                    fallbackSubChannelId,
                    chId
                )
                val presUid = firstNonZero(
                    HuyaTarsCodec.parseFlexLong(obj["lPresenterUid"]),
                    chId,
                    fallbackPresenterUid
                )
                if (presUid == 0L && chId == 0L) continue

                list.add(
                    HuyaCdnCandidate(
                        cdnType = cdnType,
                        flvUrl = flvUrl,
                        streamName = streamName,
                        flvAntiCode = HuyaTarsCodec.parseFlexString(obj["sFlvAntiCode"]),
                        lChannelId = chId,
                        lSubChannelId = subChId,
                        presenterUid = presUid
                    )
                )
            }

            // Stable priority sort: TX > AL > HS > HW > others, deduplicating identical CDN tags
            val sorted = list.sortedBy { HuyaAntiCodeSigner.cdnPriority(it.cdnType) }
            val seenCdn = HashSet<String>()
            return sorted.filter { seenCdn.add(it.cdnType.uppercase()) }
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
                if (entries.isEmpty()) {
                    add(StreamQuality(id = "4000", name = "蓝光 4M", bitrate = 4000, sortOrder = 1))
                    add(StreamQuality(id = "2000", name = "超清 2M", bitrate = 2000, sortOrder = 2))
                } else {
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

        internal fun parseSearchResponseJson(jsonText: String): List<LiveRoom> {
            val root = jsonParser.parseToJsonElement(jsonText).jsonObject
            val responseObj = root["response"] as? JsonObject ?: return emptyList()

            val anchorDocs = ((responseObj["1"] as? JsonObject)?.get("docs") as? JsonArray).orEmpty()
            val liveDocs = ((responseObj["3"] as? JsonObject)?.get("docs") as? JsonArray).orEmpty()

            // Index anchor avatars and metadata by room_id from response["1"]
            val anchorAvatarByRoom = HashMap<String, String>(anchorDocs.size)
            for (elem in anchorDocs) {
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
