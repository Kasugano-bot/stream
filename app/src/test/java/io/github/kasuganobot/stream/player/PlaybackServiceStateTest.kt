package io.github.kasuganobot.stream.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackServiceStateTest {
    private val playing = PlaybackServiceState(
        backgroundEnabled = true, roomActive = true, hasPlayer = true, wantsPlay = true,
        interrupted = false, awaitingFocus = false, awaitingNetwork = false, mediaResume = false,
        foreground = true, error = false, ended = false
    )

    @Test
    fun freshStartsRequireAVisibleHostAndCurrentPlaybackRequest() {
        assertTrue(playing.mayStart)
        assertFalse(playing.copy(foreground = false).mayStart)
        assertFalse(playing.copy(wantsPlay = false, mediaResume = true).mayStart)
        assertFalse(playing.copy(interrupted = true).mayStart)
        assertFalse(playing.copy(error = true, awaitingNetwork = true).mayStart)
        assertFalse(playing.copy(roomActive = false).mayStart)
        assertFalse(playing.copy(ended = true).mayStart)
    }

    @Test
    fun latePromotionRejectionPausesOnlyTheRoomThatWasAwaitingServiceInBackground() {
        val hidden = playing.copy(foreground = false)
        assertTrue(hidden.shouldPauseOnRejection(21L, 21L))
        assertFalse(hidden.shouldPauseOnRejection(21L, 22L))
        assertFalse(hidden.shouldPauseOnRejection(null, 21L))
        assertFalse(playing.shouldPauseOnRejection(21L, 21L))
        assertFalse(hidden.copy(wantsPlay = false, mediaResume = true).shouldPauseOnRejection(21L, 21L))
        assertFalse(hidden.copy(roomActive = false).shouldPauseOnRejection(21L, 21L))
        assertFalse(hidden.copy(hasPlayer = false).shouldPauseOnRejection(21L, 21L))
        assertFalse(hidden.copy(backgroundEnabled = false).shouldPauseOnRejection(21L, 21L))
        assertTrue(hidden.copy(wantsPlay = false, error = true, awaitingNetwork = true).shouldPauseOnRejection(21L, 21L))
    }

    @Test
    fun retainsMediaControlsAndTransientRecoveryWithoutIgnoringExplicitStopsOrTerminalErrors() {
        val hidden = playing.copy(foreground = false)
        assertNull(hidden.copy(wantsPlay = false).stopCause)
        assertNull(hidden.copy(interrupted = true, ended = true).stopCause)
        assertNull(hidden.copy(awaitingNetwork = true, error = true, ended = true).stopCause)
        assertNull(playing.copy(mediaResume = true, wantsPlay = false).stopCause)
        assertEquals("paused", playing.copy(wantsPlay = false).stopCause)
        assertEquals("disabled", hidden.copy(backgroundEnabled = false).stopCause)
        assertEquals("roomClosed", hidden.copy(roomActive = false).stopCause)
        assertEquals("playerReleased", hidden.copy(hasPlayer = false).stopCause)
        assertEquals("ended", hidden.copy(ended = true).stopCause)
        assertEquals("playbackFailed", hidden.copy(error = true).stopCause)
    }
}
