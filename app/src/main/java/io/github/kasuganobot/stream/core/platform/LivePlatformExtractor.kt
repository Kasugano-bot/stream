package io.github.kasuganobot.stream.core.platform

import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.LiveCategory
import io.github.kasuganobot.stream.core.model.LiveCategoryGroup
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlatformAuthHealth
import io.github.kasuganobot.stream.core.model.PlatformAuthStatus
import io.github.kasuganobot.stream.core.model.PlayableStream
import java.io.IOException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Carries the monotonic deadline of an enclosing [LivePlatformRegistry] per-platform query so
 * extractors running optional secondary fallbacks after a confirmed valid empty primary page
 * never overrun the parent timeout and convert a valid empty response into a timeout error.
 */
internal class PlatformAggregationDeadline(
    val deadlineMonoMs: Long,
    private val clockMonoMs: () -> Long = DEFAULT_MONO_CLOCK_MS
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<PlatformAggregationDeadline> {
        internal val DEFAULT_MONO_CLOCK_MS: () -> Long = { System.nanoTime() / 1_000_000L }
    }

    fun remainingMs(nowMonoMs: Long = clockMonoMs()): Long =
        (deadlineMonoMs - nowMonoMs).coerceAtLeast(0L)
}

internal const val DEFAULT_OPTIONAL_FALLBACK_SAFETY_MARGIN_MS = 350L
internal const val MIN_USEFUL_OPTIONAL_FALLBACK_BUDGET_MS = 150L

internal suspend fun remainingOptionalFallbackBudgetMs(
    defaultBudgetMs: Long = 1_500L,
    safetyMarginMs: Long = DEFAULT_OPTIONAL_FALLBACK_SAFETY_MARGIN_MS,
    minUsefulBudgetMs: Long = MIN_USEFUL_OPTIONAL_FALLBACK_BUDGET_MS
): Long {
    val safeDefault = defaultBudgetMs.coerceAtLeast(0L)
    val deadline = coroutineContext[PlatformAggregationDeadline] ?: return safeDefault
    val safeMargin = safetyMarginMs.coerceAtLeast(0L)
    val remaining = (deadline.remainingMs() - safeMargin).coerceAtLeast(0L)
    val bounded = remaining.coerceAtMost(safeDefault)
    return if (bounded < minUsefulBudgetMs.coerceAtMost(safeDefault)) 0L else bounded
}

/** A valid response has no playable item and explicitly reports an offline or replay room. */
internal class RoomUnavailableException(
    val status: LiveStatus,
    message: String = if (status == LiveStatus.REPLAY) "当前轮播暂无可播放地址" else "主播当前未开播"
) : IllegalStateException(message) {
    init { require(status != LiveStatus.LIVE) }
}

/**
 * A valid response confirms the room is currently live, yet provides no playable stream URLs
 * (e.g. encoder not pushing yet or no web-playable feed). Unlike [RoomUnavailableException],
 * mid-playback renewal treats this as transient unless room detail confirms offline/replay.
 */
internal class LiveStreamEmptyException(
    message: String = "当前直播暂无可播放地址"
) : IllegalStateException(message)

interface DanmakuClient {
    val events: Flow<DanmakuEvent>
    fun connect()
    fun disconnect()
}

data class PlatformAuthAnomaly(
    val platform: Platform,
    val failedCookie: String,
    val reason: String,
    val timestampMs: Long = System.currentTimeMillis()
)

sealed interface PlatformSessionCheckResult {
    /** Cookie string is blank / not configured. */
    data object NotLoggedIn : PlatformSessionCheckResult

    /** Non-blank cookie string, but missing every required authentication key for this platform. */
    data class InvalidFormat(
        val reason: String = "凭证缺少核心登录字段"
    ) : PlatformSessionCheckResult

    /** Confirmed valid login session (either already valid or silently auto-renewed). */
    data class Valid(
        val updatedCookie: String? = null,
        val autoRenewed: Boolean = false,
        val accountName: String = "",
        val accountId: String = "",
        val expiresAtEpochSec: Long? = null,
        val statusMessage: String = ""
    ) : PlatformSessionCheckResult

    /** Confirmed expired, revoked, or kicked offline on the server (after any renewal attempt also failed). */
    data class Expired(
        val reason: String = "登录凭证已过期，请重新登录",
        val previousAccountName: String = "",
        val previousAccountId: String = ""
    ) : PlatformSessionCheckResult

    /** Transient network timeout, DNS error, HTTP 5xx, or rate-limit: must never mark a valid session expired. */
    data class TransientError(
        val reason: String
    ) : PlatformSessionCheckResult
}

private val EmptyPlatformAuthHealthStateFlow: StateFlow<Map<Platform, PlatformAuthHealth>> =
    MutableStateFlow(emptyMap())

interface PlatformAuthStore {
    val cookiesFlow: StateFlow<Map<Platform, String>>
    fun getCookie(platform: Platform): String
    suspend fun setCookie(platform: Platform, cookie: String)
    suspend fun clearCookie(platform: Platform)

    val authHealthFlow: StateFlow<Map<Platform, PlatformAuthHealth>>
        get() = EmptyPlatformAuthHealthStateFlow

    val authAnomalyEvents: Flow<PlatformAuthAnomaly>
        get() = emptyFlow()

    fun getAuthHealth(platform: Platform): PlatformAuthHealth {
        if (!platform.supportsAccountLogin) {
            return PlatformAuthHealth(
                platform = platform,
                status = PlatformAuthStatus.NOT_LOGGED_IN
            )
        }
        authHealthFlow.value[platform]?.let { return it }
        val hasCookie = getCookie(platform).isNotBlank()
        return PlatformAuthHealth(
            platform = platform,
            status = if (hasCookie) PlatformAuthStatus.UNVERIFIED else PlatformAuthStatus.NOT_LOGGED_IN
        )
    }

    suspend fun updateAuthHealth(
        platform: Platform,
        transform: (PlatformAuthHealth) -> PlatformAuthHealth
    ) {}

    suspend fun updateAuthHealth(
        platform: Platform,
        expectedCookie: String?,
        transform: (PlatformAuthHealth) -> PlatformAuthHealth
    ) {
        if (!platform.supportsAccountLogin) return
        if (expectedCookie != null && getCookie(platform).trim() != expectedCookie.trim()) return
        updateAuthHealth(platform, transform)
    }

    /**
     * Atomically replaces [platform]'s cookie with [newCookie] only when the currently stored
     * cookie still matches [expectedCookie] (trimmed), preventing background auto-renewal from
     * overwriting a concurrent logout or fresh login.
     */
    suspend fun updateCookieIfMatch(
        platform: Platform,
        expectedCookie: String,
        newCookie: String
    ): Boolean {
        if (!platform.supportsAccountLogin) return false
        if (getCookie(platform).trim() != expectedCookie.trim()) return false
        setCookie(platform, newCookie)
        return true
    }

    /**
     * Reports that an authenticated API/WebSocket request using [failedCookie] hit an auth rejection
     * or fell back to guest mode, triggering background renewal / authoritative expiration check.
     */
    fun notifyAuthAnomaly(platform: Platform, failedCookie: String, reason: String) {}
}

data class QrLoginSession(
    val platform: Platform,
    val qrContentUrl: String,
    val pollKey: String
)

sealed interface QrPollStatus {
    data object WaitingScan : QrPollStatus
    data object ScannedWaitingConfirm : QrPollStatus
    data class Success(val cookie: String, val userSummary: String = "") : QrPollStatus
    data class Expired(val message: String = "二维码已过期") : QrPollStatus
    data class Error(val message: String) : QrPollStatus
}

interface QrLoginCapable {
    suspend fun createQrLoginSession(): Result<QrLoginSession>
    suspend fun pollQrLoginSession(session: QrLoginSession): Result<QrPollStatus>
}

data class RoomPageResult(
    val rooms: List<LiveRoom>,
    /**
     * Optional verified continuation signal produced atomically alongside [rooms]:
     * - `true`: extractor positively confirmed a subsequent page cursor/continuation exists
     *   (even if [rooms] is empty after cross-page deduplication).
     * - `false`: extractor positively confirmed pagination reached its explicit end.
     * - `null`: extractor does not report an explicit end/continuation flag; caller falls
     *   back to `rooms.isNotEmpty()`.
     */
    val hasMore: Boolean? = null
)

interface LivePlatformExtractor {
    val platform: Platform

    /** Detail requests that share a snapshot lock or a rate limiter should queue outside timeouts. */
    val serializesRoomDetails: Boolean get() = false

    suspend fun getPopularRooms(page: Int = 1): Result<List<LiveRoom>>
    suspend fun getPopularRoomPage(page: Int = 1): Result<RoomPageResult> =
        getPopularRooms(page).map { RoomPageResult(rooms = it, hasMore = null) }
    suspend fun getCategories(): Result<List<LiveCategoryGroup>>
    suspend fun getCategoryRooms(category: LiveCategory, page: Int = 1): Result<List<LiveRoom>>
    suspend fun getCategoryRoomPage(category: LiveCategory, page: Int = 1): Result<RoomPageResult> =
        getCategoryRooms(category, page).map { RoomPageResult(rooms = it, hasMore = null) }
    suspend fun searchRooms(keyword: String, page: Int = 1): Result<List<LiveRoom>>
    suspend fun getRoomDetail(roomId: String): Result<LiveRoom>

    /** Explicit room entry or retry. Automatic follow checks must continue to use [getRoomDetail]. */
    suspend fun getRoomDetailForPlayback(roomId: String): Result<LiveRoom> = getRoomDetail(roomId)

    /**
     * Declares whether [getPopularRooms] actively supports fetching [page].
     * Single-page feeds (or extractors whose pagination is already known to have ended) return
     * `false` so [LivePlatformRegistry.getAggregatedPopularRooms] does not count a local
     * short-circuit `Result.success(emptyList())` as a successful response masking other platforms'
     * failures.
     */
    fun supportsPopularPage(page: Int): Boolean = true

    /**
     * Declares whether [searchRooms] actively supports fetching [page].
     * Single-page search APIs return `false` for `page > 1` so
     * [LivePlatformRegistry.searchAllPlatforms] does not count a local short-circuit
     * `Result.success(emptyList())` as a successful response masking other platforms' failures.
     */
    fun supportsSearchPage(page: Int): Boolean = true

    /**
     * Declares whether [searchRooms] actively supports fetching [page] for [keyword].
     * Extractors that short-circuit direct room ID / share URL queries to a single page override
     * this so [LivePlatformRegistry.searchAllPlatforms] does not treat a local `page > 1`
     * `Result.success(emptyList())` as a successful network response masking other platforms' failures.
     */
    fun supportsSearchPage(keyword: String, page: Int): Boolean = supportsSearchPage(page)

    /**
     * Optionally refreshes live status for multiple rooms on this platform in one batched request
     * (e.g. Bilibili `get_status_info_by_uids` or Twitch aliased GraphQL query).
     *
     * Returns a map keyed by each input [LiveRoom.roomId] for every resolved room.
     * Any omitted room (or a `null` return) automatically falls back to per-room [getRoomDetail].
     */
    suspend fun refreshRoomsStatusBatch(rooms: List<LiveRoom>): Map<String, LiveRoom>? = null

    /**
     * Resolves playable stream URLs with fast first-frame latency.
     * Passing null preferredQualityId / preferredLineId picks the best available default.
     */
    suspend fun resolvePlayableStream(
        roomId: String,
        preferredQualityId: String? = null,
        preferredLineId: String? = null
    ): Result<PlayableStream>

    fun createDanmakuClient(room: LiveRoom): DanmakuClient

    /**
     * Normalizes and enriches a newly saved cookie string (e.g., bootstrapping device tokens,
     * exchanging passToken for service tokens, or fetching display nickname) before persisting.
     */
    suspend fun enrichSavedCookie(rawCookie: String): String = rawCookie.trim()

    /**
     * Verifies whether [rawCookie] represents an active login session on [platform],
     * performing silent credential renewal / Set-Cookie rotation when supported and needed.
     */
    suspend fun inspectAndRenewSession(
        rawCookie: String,
        allowRenewal: Boolean = true
    ): PlatformSessionCheckResult =
        if (rawCookie.isBlank()) PlatformSessionCheckResult.NotLoggedIn
        else PlatformSessionCheckResult.TransientError("Not implemented")

    /**
     * Releases any bounded in-memory caches held by this extractor (e.g. room snapshots, categories,
     * dynamic signing keys, or pagination cursors) on memory pressure or account logout.
     */
    fun clearMemoryCaches() {}
}

/**
 * Start all participating requests together. Observe completions on the caller's coroutine
 * (the UI thread for search), always returning immutable snapshots in platform order.
 * Only the returned map is final. A preview must never commit pagination or cache state.
 */
internal suspend fun <T> queryPlatformsBounded(
    platforms: List<Platform>,
    timeoutLabel: String,
    timeoutMs: Long = LivePlatformRegistry.CROSS_PLATFORM_QUERY_TIMEOUT_MS,
    onPreview: ((Map<Platform, Result<T>>) -> Unit)? = null,
    query: suspend (Platform) -> Result<T>
): Map<Platform, Result<T>> = coroutineScope {
    val pending = platforms.associateWith { platform ->
        async<Result<T>> {
            val budget = timeoutMs.coerceAtLeast(1L)
            val deadline = PlatformAggregationDeadline.DEFAULT_MONO_CLOCK_MS() + budget
            val parent = coroutineContext[PlatformAggregationDeadline]
            try {
                withContext(PlatformAggregationDeadline(minOf(deadline, parent?.deadlineMonoMs ?: deadline))) {
                    withTimeout(budget) { query(platform) }
                }.also { outcome ->
                    val error = outcome.exceptionOrNull()
                    if (error is CancellationException) throw error
                }
            } catch (e: TimeoutCancellationException) {
                coroutineContext.ensureActive()
                Result.failure(IOException("${platform.displayName} $timeoutLabel", e))
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                coroutineContext.ensureActive()
                Result.failure(e)
            }
        }
    }.toMutableMap()
    val completed = HashMap<Platform, Result<T>>(platforms.size)
    fun snapshot() = platforms.filter { it in completed }.associateWith { completed.getValue(it) }
    while (pending.isNotEmpty()) {
        val (platform, outcome) = select<Pair<Platform, Result<T>>> {
            for ((key, task) in pending) task.onAwait { key to it }
        }
        coroutineContext.ensureActive()
        pending.remove(platform)
        completed[platform] = outcome
        if (pending.isNotEmpty()) onPreview?.invoke(snapshot())
    }
    snapshot()
}

class LivePlatformRegistry(
    extractors: List<LivePlatformExtractor>
) {
    private val extractorMap: Map<Platform, LivePlatformExtractor> =
        extractors.associateBy { it.platform }

    fun get(platform: Platform): LivePlatformExtractor =
        extractorMap[platform]
            ?: error("No extractor registered for ${platform.name}")

    fun all(): List<LivePlatformExtractor> = Platform.entries.mapNotNull { extractorMap[it] }

    fun clearMemoryCaches(platform: Platform) {
        extractorMap[platform]?.clearMemoryCaches()
    }

    fun clearAllMemoryCaches() {
        extractorMap.values.forEach { it.clearMemoryCaches() }
    }

    internal var crossPlatformQueryTimeoutMs: Long = CROSS_PLATFORM_QUERY_TIMEOUT_MS

    /**
     * Interleaved cross-platform trending feed ("全平台精选") combining all registered platforms in parallel,
     * bounded per-platform by a 6-second timeout so unreachable domestic/overseas platforms never stall the feed.
     *
     * Throws [IOException] when registered platforms exist and every single platform fails or times out,
     * while returning partial results whenever at least one platform succeeds (including legitimate empty pages).
     */
    suspend fun getAggregatedPopularRooms(page: Int = 1): List<LiveRoom> =
        getAggregatedPopularRoomPageInternal(page).rooms

    /**
     * Loads a paginated trending page for either a single [platform] or aggregated "All" (`platform == null`),
     * preserving atomic [RoomPageResult.hasMore] continuation metadata alongside [RoomPageResult.rooms].
     */
    suspend fun getAggregatedPopularRoomPage(
        platform: Platform? = null,
        page: Int = 1,
        onPreview: ((List<LiveRoom>) -> Unit)? = null
    ): Result<RoomPageResult> {
        if (platform != null) {
            return try {
                get(platform).getPopularRoomPage(page)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }
        return try {
            Result.success(getAggregatedPopularRoomPageInternal(page, onPreview))
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    /**
     * Loads a paginated category room page, preserving the platform extractor's atomic [RoomPageResult.hasMore].
     */
    suspend fun getCategoryRoomPage(
        category: LiveCategory,
        page: Int = 1
    ): Result<RoomPageResult> = try {
        get(category.platform).getCategoryRoomPage(category, page)
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        Result.failure(t)
    }

    private fun interleavePopularRooms(pages: List<RoomPageResult>): List<LiveRoom> = buildList {
        val seen = HashSet<String>()
        val maxLen = pages.maxOfOrNull { it.rooms.size } ?: 0
        for (index in 0 until maxLen) {
            for (page in pages) {
                val room = page.rooms.getOrNull(index) ?: continue
                if (seen.add(room.uniqueKey)) add(room)
            }
        }
    }

    private suspend fun getAggregatedPopularRoomPageInternal(
        page: Int,
        onPreview: ((List<LiveRoom>) -> Unit)? = null
    ): RoomPageResult = coroutineScope {
        val extractors = all()
        if (extractors.isEmpty()) return@coroutineScope RoomPageResult(emptyList(), hasMore = false)

        val activeExtractors = extractors.filter { it.supportsPopularPage(page) }
        if (activeExtractors.isEmpty()) return@coroutineScope RoomPageResult(emptyList(), hasMore = false)

        var published = 0
        val outcomes = queryPlatformsBounded<RoomPageResult>(
            platforms = activeExtractors.map { it.platform },
            timeoutLabel = "热门直播加载超时",
            timeoutMs = crossPlatformQueryTimeoutMs,
            onPreview = onPreview?.let { publish ->
                { partial ->
                    val pages = partial.values.mapNotNull { it.getOrNull() }.filter { it.rooms.isNotEmpty() }
                    if (pages.size > published) {
                        published = pages.size
                        publish(interleavePopularRooms(pages))
                    }
                }
            }
        ) { get(it).getPopularRoomPage(page) }
        val succeededOutcomes = outcomes.mapNotNull { (platform, outcome) ->
            outcome.getOrNull()?.let { get(platform) to it }
        }
        val failedCount = outcomes.size - succeededOutcomes.size

        if (succeededOutcomes.isEmpty()) {
            val firstFailure = outcomes.values.firstNotNullOfOrNull { it.exceptionOrNull() }
            val detail = firstFailure?.message?.takeIf { it.isNotBlank() }
            throw IOException(
                detail?.let { "全平台热门直播加载失败：$it" } ?: "全平台热门直播加载失败，请检查网络连接",
                firstFailure
            )
        }

        val mergedRooms = interleavePopularRooms(succeededOutcomes.map { it.second })
        val hasNextPageNumber = page < Int.MAX_VALUE
        val nextPage = if (hasNextPageNumber) page + 1 else Int.MAX_VALUE
        val activePlatforms = activeExtractors.mapTo(HashSet(activeExtractors.size)) { it.platform }
        val anyExplicitMore = hasNextPageNumber && succeededOutcomes.any { (_, pageResult) -> pageResult.hasMore == true }
        val anyImplicitMore = hasNextPageNumber && succeededOutcomes.any { (extractor, pageResult) ->
            pageResult.hasMore == null &&
                pageResult.rooms.isNotEmpty() &&
                extractor.supportsPopularPage(nextPage)
        }
        val anySupportsNextPage = hasNextPageNumber && extractors.any { it.supportsPopularPage(nextPage) }
        val allActiveConfirmedEnd = failedCount == 0 &&
            succeededOutcomes.all { (extractor, pageResult) ->
                pageResult.hasMore == false || !hasNextPageNumber || !extractor.supportsPopularPage(nextPage)
            }
        val inactiveSupportsNextPage = hasNextPageNumber && extractors.any { extractor ->
            extractor.platform !in activePlatforms && extractor.supportsPopularPage(nextPage)
        }
        val aggregatedHasMore: Boolean? = when {
            anyExplicitMore || anyImplicitMore -> true
            !anySupportsNextPage -> false
            allActiveConfirmedEnd && !inactiveSupportsNextPage -> false
            else -> null
        }

        RoomPageResult(rooms = mergedRooms, hasMore = aggregatedHasMore)
    }

    /**
     * Parallel cross-platform search returning unified results bounded by a 6-second per-platform timeout.
     *
     * Throws [IOException] when participating platforms exist and every participating platform fails or
     * times out, while returning partial results whenever at least one participating platform succeeds.
     */
    suspend fun searchAllPlatforms(keyword: String, page: Int = 1): Map<Platform, List<LiveRoom>> =
        coroutineScope {
            val extractors = all()
            if (extractors.isEmpty()) return@coroutineScope emptyMap()

            val activeExtractors = extractors.filter { it.supportsSearchPage(keyword, page) }
            if (activeExtractors.isEmpty()) {
                return@coroutineScope extractors.associateTo(LinkedHashMap(extractors.size)) {
                    it.platform to emptyList()
                }
            }

            val outcomes = queryPlatformsBounded(
                platforms = activeExtractors.map { it.platform },
                timeoutLabel = "搜索请求超时",
                timeoutMs = crossPlatformQueryTimeoutMs
            ) { get(it).searchRooms(keyword, page) }
            if (outcomes.values.none { it.isSuccess }) {
                val firstFailure = outcomes.values.firstNotNullOfOrNull { it.exceptionOrNull() }
                val detail = firstFailure?.message?.takeIf { it.isNotBlank() }
                throw IOException(
                    detail?.let { "全平台搜索失败：$it" } ?: "全平台搜索失败，请检查网络连接",
                    firstFailure
                )
            }

            val resultMap = LinkedHashMap<Platform, List<LiveRoom>>(extractors.size)
            for (extractor in extractors) {
                resultMap[extractor.platform] = outcomes[extractor.platform]?.getOrNull().orEmpty()
            }
            resultMap
        }

    /**
     * Parallel bounded status refresh bounded per-batch and per-room by [CROSS_PLATFORM_QUERY_TIMEOUT_MS].
     * Uses each platform's optional [LivePlatformExtractor.refreshRoomsStatusBatch] when available,
     * falling back per-room to [LivePlatformExtractor.getRoomDetail] for unresolved rooms while
     * preserving the last known room snapshot on transient timeouts or errors instead of falsely
     * overwriting followed streamers as [LiveStatus.OFFLINE].
     */
    suspend fun refreshRoomsStatus(
        rooms: List<LiveRoom>,
        concurrency: Int = 6
    ): List<LiveRoom> = coroutineScope {
        if (rooms.isEmpty()) return@coroutineScope emptyList()

        val semaphore = Semaphore(concurrency.coerceAtLeast(1))
        val indexedByPlatform = rooms.withIndex().groupBy { it.value.platform }

        val platformUpdates: List<List<Pair<Int, LiveRoom>>> = indexedByPlatform.map { (platform, entries) ->
            async {
                val extractor = extractorMap[platform]
                    ?: return@async entries.map { it.index to it.value }

                // A waiting request must not consume a global slot or its own 6s network budget.
                val platformSlots = Semaphore(if (extractor.serializesRoomDetails) 1 else concurrency.coerceAtLeast(1))
                var batchTimedOut = false
                val batchResolved: Map<String, LiveRoom> = try {
                    withTimeout(CROSS_PLATFORM_QUERY_TIMEOUT_MS) {
                        extractor.refreshRoomsStatusBatch(entries.map { it.value })
                    }.orEmpty()
                } catch (_: TimeoutCancellationException) {
                    coroutineContext.ensureActive()
                    batchTimedOut = true
                    emptyMap()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    coroutineContext.ensureActive()
                    emptyMap()
                }

                entries.map { (idx, saved) ->
                    val batchFresh = batchResolved[saved.roomId]
                    if (batchFresh != null) {
                        async { idx to mergeRefreshedRoom(saved, batchFresh) }
                    } else if (batchTimedOut) {
                        async { idx to saved }
                    } else {
                        async {
                            platformSlots.withPermit {
                                semaphore.withPermit {
                                    val resolved = try {
                                        withTimeoutOrNull(CROSS_PLATFORM_QUERY_TIMEOUT_MS) {
                                            extractor.getRoomDetail(saved.roomId)
                                        }?.fold(
                                            onSuccess = { fresh -> mergeRefreshedRoom(saved, fresh) },
                                            onFailure = {
                                                coroutineContext.ensureActive()
                                                saved
                                            }
                                        ) ?: run {
                                            coroutineContext.ensureActive()
                                            saved
                                        }
                                    } catch (ce: CancellationException) {
                                        throw ce
                                    } catch (_: Exception) {
                                        coroutineContext.ensureActive()
                                        saved
                                    }
                                    idx to resolved
                                }
                            }
                        }
                    }
                }.awaitAll()
            }
        }.awaitAll()

        val ordered = arrayOfNulls<LiveRoom>(rooms.size)
        for (group in platformUpdates) {
            for ((idx, room) in group) {
                ordered[idx] = room
            }
        }
        List(rooms.size) { idx -> ordered[idx] ?: rooms[idx] }
    }

    private fun mergeRefreshedRoom(saved: LiveRoom, fresh: LiveRoom): LiveRoom =
        fresh.copy(
            roomId = saved.roomId,
            isFollowed = saved.isFollowed,
            isPinned = saved.isPinned,
            streamerName = fresh.streamerName.ifBlank { saved.streamerName },
            streamerAvatar = fresh.streamerAvatar.ifBlank { saved.streamerAvatar },
            coverUrl = fresh.coverUrl.ifBlank { saved.coverUrl },
            extraData = if (fresh.extraData.isEmpty()) saved.extraData else saved.extraData + fresh.extraData
        )

    companion object {
        internal const val CROSS_PLATFORM_QUERY_TIMEOUT_MS = 6_000L
    }
}
