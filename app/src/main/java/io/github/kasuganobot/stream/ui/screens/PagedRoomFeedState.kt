package io.github.kasuganobot.stream.ui.screens

import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.platform.RoomPageResult
import java.util.Locale

internal data class PagedRoomFeedState(
    val rooms: List<LiveRoom> = emptyList(),
    val currentPage: Int = 0,
    val hasMore: Boolean = true,
    val isInitialLoading: Boolean = false,
    val isRefreshing: Boolean = false,
    val isLoadingMore: Boolean = false,
    val refreshGeneration: Long = 0L,
    val activeRefreshToken: Long = 0L,
    val activeAppendToken: Long = 0L,
    val refreshError: String? = null,
    val appendError: String? = null,
    val consecutiveEmptyAppends: Int = 0
) {
    val hasCompletedInitialLoad: Boolean
        get() = currentPage > 0 && !isInitialLoading

    val canTriggerManualLoadMore: Boolean
        get() = hasCompletedInitialLoad &&
            hasMore &&
            !isRefreshing &&
            !isLoadingMore &&
            appendError == null

    val canAutoLoadMore: Boolean
        get() = canTriggerManualLoadMore &&
            consecutiveEmptyAppends < PagedRoomFeedReducer.MAX_AUTO_SKIP_EMPTY_PAGES

    val needsManualLoadMore: Boolean
        get() = canTriggerManualLoadMore &&
            consecutiveEmptyAppends >= PagedRoomFeedReducer.MAX_AUTO_SKIP_EMPTY_PAGES

    val shouldShowManualLoadMoreAction: Boolean
        get() = canTriggerManualLoadMore &&
            (needsManualLoadMore || rooms.size < PagedRoomFeedReducer.SHORT_LIST_PREFETCH_THRESHOLD)

    val nextAppendPage: Int
        get() = (currentPage + 1).coerceAtLeast(2)

    fun shouldAutoAppendForGrid(
        totalGridItems: Int,
        lastVisibleIndex: Int
    ): Boolean {
        if (!canAutoLoadMore || !hasCompletedInitialLoad) return false
        if (rooms.isEmpty()) return true
        if (totalGridItems <= 0) return false
        return if (totalGridItems < PagedRoomFeedReducer.SHORT_LIST_PREFETCH_THRESHOLD) {
            lastVisibleIndex >= totalGridItems - 1
        } else {
            lastVisibleIndex >= totalGridItems - PagedRoomFeedReducer.NORMAL_LIST_PREFETCH_TAIL
        }
    }
}

internal data class RefreshStartResult(
    val state: PagedRoomFeedState,
    val token: Long
)

internal data class AppendStartResult(
    val state: PagedRoomFeedState,
    val generation: Long,
    val token: Long,
    val page: Int
)

internal object PagedRoomFeedReducer {
    const val DEFAULT_REFRESH_ERROR = "加载失败，请检查网络连接"
    const val DEFAULT_APPEND_ERROR = "加载更多失败"
    const val MAX_AUTO_SKIP_EMPTY_PAGES = 3
    const val SHORT_LIST_PREFETCH_THRESHOLD = 6
    const val NORMAL_LIST_PREFETCH_TAIL = 4

    fun startRefresh(state: PagedRoomFeedState): RefreshStartResult? {
        if (state.isInitialLoading || state.isRefreshing) return null
        val nextGeneration = state.refreshGeneration + 1L
        val nextToken = state.activeRefreshToken + 1L
        val showInitialLoading = state.rooms.isEmpty()
        val nextState = state.copy(
            isInitialLoading = showInitialLoading,
            isRefreshing = !showInitialLoading,
            isLoadingMore = false,
            refreshGeneration = nextGeneration,
            activeRefreshToken = nextToken,
            refreshError = null,
            appendError = null
        )
        return RefreshStartResult(state = nextState, token = nextToken)
    }

    fun completeRefresh(
        state: PagedRoomFeedState,
        token: Long,
        result: Result<List<LiveRoom>>,
        defaultErrorMessage: String = DEFAULT_REFRESH_ERROR,
        hasMoreHint: Boolean? = null
    ): PagedRoomFeedState {
        if (token != state.activeRefreshToken) return state
        return result.fold(
            onSuccess = { fetched ->
                val deduped = fetched.distinctBy { it.uniqueKey.lowercase(Locale.ROOT) }
                val resolvedHasMore = hasMoreHint ?: fetched.isNotEmpty()
                val initialEmptyAppends = if (deduped.isEmpty() && resolvedHasMore) 1 else 0
                state.copy(
                    rooms = deduped,
                    currentPage = 1,
                    hasMore = resolvedHasMore,
                    isInitialLoading = false,
                    isRefreshing = false,
                    refreshError = null,
                    appendError = null,
                    consecutiveEmptyAppends = initialEmptyAppends
                )
            },
            onFailure = { err ->
                val message = err.message?.trim().orEmpty().ifEmpty { defaultErrorMessage }
                state.copy(
                    isInitialLoading = false,
                    isRefreshing = false,
                    refreshError = message
                )
            }
        )
    }

    fun completeRefreshPage(
        state: PagedRoomFeedState,
        token: Long,
        result: Result<RoomPageResult>,
        defaultErrorMessage: String = DEFAULT_REFRESH_ERROR
    ): PagedRoomFeedState = completeRefresh(
        state = state,
        token = token,
        result = result.map { it.rooms },
        defaultErrorMessage = defaultErrorMessage,
        hasMoreHint = result.getOrNull()?.hasMore
    )

    fun startAppend(
        state: PagedRoomFeedState,
        page: Int = state.nextAppendPage,
        expectedGeneration: Long? = null
    ): AppendStartResult? {
        if (state.currentPage < 1 || page <= 1 || page != state.nextAppendPage) return null
        if (expectedGeneration != null && expectedGeneration != state.refreshGeneration) return null
        if (state.isInitialLoading || state.isRefreshing || state.isLoadingMore || !state.hasMore) {
            return null
        }
        val generation = state.refreshGeneration
        val nextToken = state.activeAppendToken + 1L
        val nextState = state.copy(
            isLoadingMore = true,
            activeAppendToken = nextToken,
            appendError = null
        )
        return AppendStartResult(
            state = nextState,
            generation = generation,
            token = nextToken,
            page = page
        )
    }

    fun completeAppend(
        state: PagedRoomFeedState,
        generation: Long,
        token: Long,
        page: Int,
        result: Result<List<LiveRoom>>,
        defaultErrorMessage: String = DEFAULT_APPEND_ERROR,
        hasMoreHint: Boolean? = null
    ): PagedRoomFeedState {
        if (
            !state.isLoadingMore ||
            generation != state.refreshGeneration ||
            token != state.activeAppendToken ||
            page != state.nextAppendPage
        ) {
            return state
        }
        return result.fold(
            onSuccess = { fetched ->
                val seen = state.rooms.mapTo(HashSet(state.rooms.size + fetched.size)) {
                    it.uniqueKey.lowercase(Locale.ROOT)
                }
                val newRooms = fetched.filter { seen.add(it.uniqueKey.lowercase(Locale.ROOT)) }
                val merged = if (newRooms.isEmpty()) state.rooms else state.rooms + newRooms
                val resolvedHasMore = hasMoreHint ?: fetched.isNotEmpty()
                val nextConsecutiveEmptyAppends = if (newRooms.isEmpty() && resolvedHasMore) {
                    state.consecutiveEmptyAppends + 1
                } else {
                    0
                }
                state.copy(
                    rooms = merged,
                    currentPage = page,
                    hasMore = resolvedHasMore,
                    isLoadingMore = false,
                    appendError = null,
                    consecutiveEmptyAppends = nextConsecutiveEmptyAppends
                )
            },
            onFailure = { err ->
                val message = err.message?.trim().orEmpty().ifEmpty { defaultErrorMessage }
                state.copy(
                    hasMore = true,
                    isLoadingMore = false,
                    appendError = message,
                    consecutiveEmptyAppends = 0
                )
            }
        )
    }

    fun completeAppendPage(
        state: PagedRoomFeedState,
        generation: Long,
        token: Long,
        page: Int,
        result: Result<RoomPageResult>,
        defaultErrorMessage: String = DEFAULT_APPEND_ERROR
    ): PagedRoomFeedState = completeAppend(
        state = state,
        generation = generation,
        token = token,
        page = page,
        result = result.map { it.rooms },
        defaultErrorMessage = defaultErrorMessage,
        hasMoreHint = result.getOrNull()?.hasMore
    )
}
