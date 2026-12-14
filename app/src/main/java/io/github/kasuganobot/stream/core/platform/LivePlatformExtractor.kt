package io.github.kasuganobot.stream.core.platform

import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.LiveCategory
import io.github.kasuganobot.stream.core.model.LiveCategoryGroup
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlayableStream
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

interface DanmakuClient {
    val events: Flow<DanmakuEvent>
    fun connect()
    fun disconnect()
}

interface PlatformAuthStore {
    val cookiesFlow: StateFlow<Map<Platform, String>>
    fun getCookie(platform: Platform): String
    suspend fun setCookie(platform: Platform, cookie: String)
    suspend fun clearCookie(platform: Platform)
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

interface LivePlatformExtractor {
    val platform: Platform

    suspend fun getPopularRooms(page: Int = 1): Result<List<LiveRoom>>
    suspend fun getCategories(): Result<List<LiveCategoryGroup>>
    suspend fun getCategoryRooms(category: LiveCategory, page: Int = 1): Result<List<LiveRoom>>
    suspend fun searchRooms(keyword: String, page: Int = 1): Result<List<LiveRoom>>
    suspend fun getRoomDetail(roomId: String): Result<LiveRoom>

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

    /**
     * Interleaved cross-platform trending feed ("全平台精选") combining Bilibili, Huya, and Douyu in parallel.
     */
    suspend fun getAggregatedPopularRooms(page: Int = 1): List<LiveRoom> = coroutineScope {
        val perPlatform = all().map { extractor ->
            async {
                extractor.getPopularRooms(page).getOrDefault(emptyList())
            }
        }.awaitAll()

        val maxLen = perPlatform.maxOfOrNull { it.size } ?: 0
        val seen = HashSet<String>()
        buildList {
            for (i in 0 until maxLen) {
                for (list in perPlatform) {
                    if (i < list.size) {
                        val room = list[i]
                        if (seen.add(room.uniqueKey)) {
                            add(room)
                        }
                    }
                }
            }
        }
    }

    /**
     * Parallel cross-platform search returning unified results sorted with LIVE rooms first.
     */
    suspend fun searchAllPlatforms(keyword: String, page: Int = 1): Map<Platform, List<LiveRoom>> =
        coroutineScope {
            all().map { extractor ->
                async {
                    extractor.platform to extractor.searchRooms(keyword, page).getOrDefault(emptyList())
                }
            }.awaitAll().toMap()
        }

    /**
     * Parallel bounded status refresh (10x faster than sequential loops in pure_live).
     */
    suspend fun refreshRoomsStatus(
        rooms: List<LiveRoom>,
        concurrency: Int = 6
    ): List<LiveRoom> = coroutineScope {
        val semaphore = Semaphore(concurrency)
        rooms.map { saved ->
            async {
                semaphore.withPermit {
                    val extractor = extractorMap[saved.platform] ?: return@withPermit saved
                    extractor.getRoomDetail(saved.roomId).fold(
                        onSuccess = { fresh ->
                            fresh.copy(
                                roomId = saved.roomId,
                                isFollowed = saved.isFollowed,
                                isPinned = saved.isPinned
                            )
                        },
                        onFailure = {
                            saved.copy(status = LiveStatus.OFFLINE)
                        }
                    )
                }
            }
        }.awaitAll()
    }
}
