package io.github.kasuganobot.stream.di

import io.github.kasuganobot.stream.ui.DisplayRefreshPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackHostTest {
    @Test
    fun retainOnlyConfigChangesOrAStoppedWindowWithOwnedPlayback() {
        assertTrue(retainPlaybackOnDestroy(true, false, false, false))
        assertTrue(retainPlaybackOnDestroy(false, false, false, true))
        assertFalse(retainPlaybackOnDestroy(false, true, false, true))
        assertFalse(retainPlaybackOnDestroy(false, false, true, true))
        assertFalse(retainPlaybackOnDestroy(false, false, false, false))
    }

    @Test
    fun preferSeamlessSixtyOnlyForQuietPlayback() {
        assertEquals(DisplayRefreshPolicy.ADAPTIVE_VIDEO_60HZ, playbackRefreshPolicy(true, true, false, false, 59.94f))
        assertEquals(DisplayRefreshPolicy.ADAPTIVE_VIDEO_60HZ, playbackRefreshPolicy(true, true, true, true, 60f))
        assertEquals(DisplayRefreshPolicy.HIGH_120HZ, playbackRefreshPolicy(true, true, false, false, 120f))
        assertEquals(DisplayRefreshPolicy.HIGH_120HZ, playbackRefreshPolicy(true, true, false, false, 0f, "原画 1080p120"))
        assertEquals(DisplayRefreshPolicy.ADAPTIVE_VIDEO_60HZ, playbackRefreshPolicy(true, true, false, false, 60f, "1080p120"))
        assertEquals(DisplayRefreshPolicy.ADAPTIVE_VIDEO_60HZ, playbackRefreshPolicy(true, true, false, false, 0f, "蓝光50M"))
        assertEquals(DisplayRefreshPolicy.HIGH_120HZ, playbackRefreshPolicy(true, true, true, false, 30f))
        assertEquals(DisplayRefreshPolicy.HIGH_120HZ, playbackRefreshPolicy(true, false, false, false, 30f))
        assertEquals(DisplayRefreshPolicy.SAVER_60HZ, playbackRefreshPolicy(false, false, true, false, 120f))
    }
}
