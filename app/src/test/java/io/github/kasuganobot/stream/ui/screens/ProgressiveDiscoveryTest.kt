package io.github.kasuganobot.stream.ui.screens

import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.platform.LivePlatformRegistry
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProgressiveDiscoveryTest {
    private fun room(id: String) = LiveRoom(Platform.HUYA, id, title = id, streamerName = id)

    @Test
    fun searchShowsCompletedPlatformsWhileSlowOnesStillHaveATimeBudget() = runTest {
        val start = SearchSessionReducer.startSearch(SearchSessionState(), "query")
        var state = start.state
        val job = async {
            executeAllPlatformSearch(
                keyword = "query",
                onPreview = { results ->
                    state = SearchSessionReducer.completeSearch(state, start.requestSeq, results, isFinal = false)
                }
            ) { platform, _, _ ->
                when (platform) {
                    Platform.TWITCH -> awaitCancellation()
                    Platform.HUYA -> {
                        delay(100)
                        Result.success(listOf(room("ok")))
                    }
                    Platform.KICK -> Result.failure(IOException("unavailable"))
                    else -> Result.success(emptyList())
                }
            }
        }
        advanceTimeBy(110)
        assertTrue(state.isSearching)
        assertNull(state.loadedQuery)
        assertFalse(state.needsRestoreQuery("query"))
        assertFalse(Platform.TWITCH in state.resultsByPlatform)
        assertEquals("unavailable", state.platformSearchErrors[Platform.KICK])
        assertEquals(listOf(room("ok")), state.resultsByPlatform[Platform.HUYA])
        assertNull(state.searchError)
        val partial = state
        val final = job.await()
        assertEquals(LivePlatformRegistry.CROSS_PLATFORM_QUERY_TIMEOUT_MS, currentTime)
        assertEquals(Platform.entries.toList(), final.keys.toList())
        assertTrue(final.getValue(Platform.TWITCH).exceptionOrNull() is IOException)
        state = SearchSessionReducer.completeSearch(state, start.requestSeq, final)
        assertEquals("query", state.loadedQuery)
        assertFalse(state.isSearching)
        assertFalse(Platform.TWITCH in partial.resultsByPlatform)
        assertEquals(listOf(room("ok")), state.resultsByPlatform[Platform.HUYA])
        assertEquals(state, SearchSessionReducer.completeSearch(state, start.requestSeq, emptyMap(), isFinal = false))
    }

    @Test
    fun cancellingSearchAfterPreviewCancelsPendingPlatformsAndRejectsLateData() = runTest {
        val start = SearchSessionReducer.startSearch(SearchSessionState(), "old")
        var state = start.state
        var cancelled = 0
        val job = launch {
            executeAllPlatformSearch("old", onPreview = {
                state = SearchSessionReducer.completeSearch(state, start.requestSeq, it, isFinal = false)
            }) { platform, _, _ ->
                if (platform == Platform.HUYA) Result.success(listOf(room("preview"))) else {
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled++
                    }
                }
            }
        }
        advanceTimeBy(10)
        assertEquals(listOf(room("preview")), state.resultsByPlatform[Platform.HUYA])
        job.cancelAndJoin()
        assertEquals(Platform.entries.size - 1, cancelled)
        val new = SearchSessionReducer.startSearch(state, "new").state
        assertEquals(new, SearchSessionReducer.completeSearch(new, start.requestSeq, emptyMap(), isFinal = false))
        assertTrue(new.resultsByPlatform.isEmpty())
    }

    @Test
    fun temporaryRowsDoNotCommitPageOrLeakAcrossRefreshAndAppendFailures() {
        val first = PagedRoomFeedReducer.startRefresh(PagedRoomFeedState())!!
        val preview = PagedRoomFeedReducer.previewPage(
            first.state, first.state.refreshGeneration, first.token, 1, listOf(room("a"), room("A"))
        )
        assertEquals(listOf(room("a")), preview.displayedRooms)
        assertTrue(preview.rooms.isEmpty())
        assertFalse(preview.canAutoLoadMore)
        assertNull(PagedRoomFeedReducer.startAppend(preview))
        val loaded = PagedRoomFeedReducer.completeRefresh(
            preview, first.token, Result.success(listOf(room("a"), room("b")))
        )
        val append = PagedRoomFeedReducer.startAppend(loaded)!!
        val partial = PagedRoomFeedReducer.previewPage(
            append.state, append.generation, append.token, append.page, listOf(room("B"), room("c"))
        )
        assertEquals(listOf("a", "b", "c"), partial.displayedRooms.map { it.roomId })
        assertEquals(1, partial.currentPage)
        assertFalse(partial.canAutoLoadMore)
        val failed = PagedRoomFeedReducer.completeAppend(
            partial, append.generation, append.token, append.page, Result.failure(IOException("retry"))
        )
        assertEquals(loaded.rooms, failed.displayedRooms)
        assertEquals(append.page, failed.nextAppendPage)
        val refresh = PagedRoomFeedReducer.startRefresh(partial)!!
        assertEquals(loaded.rooms, refresh.state.displayedRooms)
        assertEquals(refresh.state, PagedRoomFeedReducer.previewPage(
            refresh.state, append.generation, append.token, append.page, listOf(room("stale"))
        ))
        val fresh = PagedRoomFeedReducer.previewPage(
            refresh.state, refresh.state.refreshGeneration, refresh.token, 1, listOf(room("fresh"))
        )
        val error = PagedRoomFeedReducer.completeRefresh(
            fresh, refresh.token, Result.failure(IOException("retry"))
        )
        assertEquals(loaded.rooms, error.displayedRooms)
    }
}
