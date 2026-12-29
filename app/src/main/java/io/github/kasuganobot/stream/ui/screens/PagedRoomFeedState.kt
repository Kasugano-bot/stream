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
    val consecutiveEmptyAppends: Int = 0,
    val previewRooms: List<LiveRoom>? = null
) {
    val displayedRooms: List<LiveRoom> get() = previewRooms ?: rooms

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
        // Compose may still report the smaller preview layout for a frame after final results arrive.
        if (totalGridItems < rooms.size) return false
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
            previewRooms = null,
            refreshError = null,
            appendError = null
        )
        return RefreshStartResult(state = nextState, token = nextToken)
    }

    // The tentative page never changes pagination or the last successful list. An interrupted
    // append can therefore be retried, or be superseded by a refresh without leaking old rows.
    fun previewPage(
        state: PagedRoomFeedState,
        generation: Long,
        token: Long,
        page: Int,
        rooms: List<LiveRoom>
    ): PagedRoomFeedState {
        if (generation != state.refreshGeneration) return state
        val preview = if (page == 1) {
            if (token != state.activeRefreshToken || (!state.isInitialLoading && !state.isRefreshing)) return state
            rooms.distinctBy { it.uniqueKey.lowercase(Locale.ROOT) }
        } else {
            if (token != state.activeAppendToken || !state.isLoadingMore || page != state.nextAppendPage) return state
            if (rooms.isEmpty()) return state.copy(previewRooms = null)
            mergeAppend(state.rooms, rooms)
        }
        return state.copy(previewRooms = preview.takeIf { it.isNotEmpty() })
    }

    private fun mergeAppend(existing: List<LiveRoom>, incoming: List<LiveRoom>): List<LiveRoom> {
        val seen = existing.mapTo(HashSet(existing.size + incoming.size)) { it.uniqueKey.lowercase(Locale.ROOT) }
        val additions = incoming.filter { seen.add(it.uniqueKey.lowercase(Locale.ROOT)) }
        return if (additions.isEmpty()) existing else existing + additions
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
                    previewRooms = null,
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
                    previewRooms = null,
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
                val merged = mergeAppend(state.rooms, fetched)
                val resolvedHasMore = hasMoreHint ?: fetched.isNotEmpty()
                val nextConsecutiveEmptyAppends = if (merged.size == state.rooms.size && resolvedHasMore) {
                    state.consecutiveEmptyAppends + 1
                } else {
                    0
                }
                state.copy(
                    previewRooms = null,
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
                    previewRooms = null,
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
