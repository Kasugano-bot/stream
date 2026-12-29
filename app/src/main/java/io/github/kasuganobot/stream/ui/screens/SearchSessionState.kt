package io.github.kasuganobot.stream.ui.screens

import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.platform.queryPlatformsBounded

internal const val DEFAULT_PLATFORM_SEARCH_ERROR = "搜索请求失败"
internal const val DEFAULT_GLOBAL_SEARCH_ERROR = "跨平台搜索请求失败"

internal data class SearchSessionState(
    val activeRequestSeq: Long = 0L,
    val activeQuery: String = "",
    val loadedQuery: String? = null,
    val isSearching: Boolean = false,
    val resultsByPlatform: Map<Platform, List<LiveRoom>> = emptyMap(),
    val platformSearchErrors: Map<Platform, String> = emptyMap(),
    val searchError: String? = null
) {
    /**
     * Returns true when a saved [submittedQuery] was restored (e.g., navigation back, config change,
     * or process death) while in-memory results for that query are absent and no active search is
     * already running for it.
     */
    fun needsRestoreQuery(submittedQuery: String): Boolean {
        val clean = submittedQuery.trim()
        if (clean.isEmpty()) return false
        if (loadedQuery == clean) return false
        if (isSearching && activeQuery == clean) return false
        return true
    }

    /**
     * Effective loading state for UI rendering so restored queries show loading immediately on
     * frame 1 instead of flashing "未找到相关直播间".
     */
    fun isEffectivelySearching(submittedQuery: String): Boolean {
        val clean = submittedQuery.trim()
        if (clean.isEmpty()) return isSearching
        return isSearching || loadedQuery != clean
    }
}

internal data class SearchStartResult(
    val state: SearchSessionState,
    val requestSeq: Long
)

internal object SearchSessionReducer {
    fun startSearch(state: SearchSessionState, keyword: String): SearchStartResult {
        val clean = keyword.trim()
        val nextSeq = state.activeRequestSeq + 1L
        val nextState = state.copy(
            activeRequestSeq = nextSeq,
            activeQuery = clean,
            loadedQuery = null,
            isSearching = true,
            resultsByPlatform = emptyMap(),
            platformSearchErrors = emptyMap(),
            searchError = null
        )
        return SearchStartResult(state = nextState, requestSeq = nextSeq)
    }

    fun completeSearch(
        state: SearchSessionState,
        requestSeq: Long,
        outcomes: Map<Platform, Result<List<LiveRoom>>>,
        isFinal: Boolean = true
    ): SearchSessionState {
        if (requestSeq != state.activeRequestSeq || !state.isSearching) return state

        val resultMap = LinkedHashMap<Platform, List<LiveRoom>>(Platform.entries.size)
        val errorMap = LinkedHashMap<Platform, String>()
        var failedPlatforms = 0
        for (platform in Platform.entries) {
            val outcome = outcomes[platform]
            if (outcome == null) {
                // A missing preview key is still loading, not a completed empty search.
                if (isFinal) resultMap[platform] = emptyList()
                continue
            }
            outcome.fold(
                onSuccess = { rooms ->
                    resultMap[platform] = rooms
                },
                onFailure = { err ->
                    failedPlatforms += 1
                    resultMap[platform] = emptyList()
                    val msg = err.message?.trim().orEmpty().ifEmpty { DEFAULT_PLATFORM_SEARCH_ERROR }
                    errorMap[platform] = msg
                }
            )
        }

        val allFailed = outcomes.isNotEmpty() && failedPlatforms == outcomes.size
        val globalError = if (isFinal && resultMap.values.all { it.isEmpty() } && allFailed) {
            errorMap.values.firstOrNull { it.isNotBlank() } ?: DEFAULT_GLOBAL_SEARCH_ERROR
        } else {
            null
        }

        return state.copy(
            loadedQuery = state.activeQuery.takeIf { isFinal },
            isSearching = !isFinal,
            resultsByPlatform = resultMap,
            platformSearchErrors = errorMap,
            searchError = globalError
        )
    }

    fun failSearch(
        state: SearchSessionState,
        requestSeq: Long,
        error: Throwable
    ): SearchSessionState {
        if (requestSeq != state.activeRequestSeq) return state
        return state.copy(
            loadedQuery = state.activeQuery,
            isSearching = false,
            searchError = error.message?.trim().orEmpty().ifEmpty { DEFAULT_GLOBAL_SEARCH_ERROR }
        )
    }

    fun cancelActiveSearch(state: SearchSessionState): SearchSessionState {
        val nextSeq = state.activeRequestSeq + 1L
        return state.copy(
            activeRequestSeq = nextSeq,
            isSearching = false
        )
    }
}

internal suspend fun executeAllPlatformSearch(
    keyword: String,
    onPreview: ((Map<Platform, Result<List<LiveRoom>>>) -> Unit)? = null,
    searchPlatform: suspend (Platform, String, Int) -> Result<List<LiveRoom>>
): Map<Platform, Result<List<LiveRoom>>> = queryPlatformsBounded(
    platforms = Platform.entries,
    timeoutLabel = "搜索请求超时",
    onPreview = onPreview
) { platform -> searchPlatform(platform, keyword, 1) }
