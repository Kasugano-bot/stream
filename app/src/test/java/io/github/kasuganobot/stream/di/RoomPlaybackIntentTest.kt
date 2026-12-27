package io.github.kasuganobot.stream.di

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomPlaybackIntentTest {
    private val intent = RoomPlaybackIntent().apply { request() }
    private val actions = mutableListOf<String>()

    @Test
    fun onlyExplicitPlaybackRestoresTheRoomOpeningRetry() {
        assertFalse(intent.openingRetryUsed)
        intent.openingRetryUsed = true
        intent.discardSource()
        foreground()
        assertTrue(intent.openingRetryUsed)
        intent.stop()
        intent.request()
        assertFalse(intent.openingRetryUsed)
    }

    private fun resolve(
        visible: Boolean, backgroundPlay: Boolean = false, selection: String = "initial", hasService: Boolean = false
    ) = intent.canStart(visible, backgroundPlay, hasService) { actions.add("lookup $selection") }

    @Test
    fun backgroundPreferenceAloneCannotStartAColdStreamAfterHome() {
        assertTrue(resolve(visible = true, backgroundPlay = true))
        assertFalse(resolve(visible = false, backgroundPlay = true))
        foreground()
        foreground()
        assertEquals(listOf("lookup initial"), actions)
        assertFalse(resolve(visible = false, backgroundPlay = false, hasService = true))
    }

    private fun foreground() = intent.onForeground { actions.add("resume") }

    @Test
    fun coldLookupFinishingAfterHomeIsRetriedOnceWithoutStartingAPlayerInBackground() {
        assertTrue(resolve(visible = true))
        intent.pauseForBackground(wantsPlayback = false)
        assertFalse(resolve(visible = false))
        assertTrue(actions.isEmpty())
        foreground()
        foreground()
        assertEquals(listOf("lookup initial"), actions)
    }

    @Test
    fun stopSuppressesLateMetadataAndLoginUntilExplicitReplay() {
        intent.stop()
        assertFalse(intent.requested)
        assertFalse(resolve(visible = true))
        assertFalse(resolve(visible = false, backgroundPlay = true))
        foreground()
        assertTrue(actions.isEmpty())
        intent.request()
        assertTrue(resolve(visible = true))
    }

    @Test
    fun timerExpiryCancelsBothAutomaticResumeAndDeferredQualityChange() {
        intent.pauseForBackground(wantsPlayback = true)
        assertFalse(resolve(visible = false, selection = "new quality"))
        intent.stop()
        assertFalse(resolve(visible = false))
        foreground()
        assertTrue(actions.isEmpty())
    }

    @Test
    fun repeatedBackgroundKeepsOldSourceAsFallbackAndRestoresOnlyLatestSelection() {
        intent.pauseForBackground(wantsPlayback = true)
        intent.pauseForBackground(wantsPlayback = false)
        assertFalse(resolve(visible = false, selection = "old line"))
        assertFalse(resolve(visible = false, selection = "new line"))
        foreground()
        foreground()
        assertEquals(listOf("resume", "lookup new line"), actions)
    }

    @Test
    fun visiblePipAndEnabledBackgroundPlaybackDoNotScheduleDuplicateLookups() {
        assertTrue(resolve(visible = true))
        assertTrue(resolve(visible = false, backgroundPlay = true, hasService = true))
        foreground()
        assertTrue(actions.isEmpty())
    }

    @Test
    fun backgroundRecoveryRequiresBothUserPreferenceAndLiveService() {
        assertFalse(intent.mayPlayInBackground(backgroundPlay = true, hasPlaybackService = false))
        assertFalse(intent.mayPlayInBackground(backgroundPlay = false, hasPlaybackService = true))
        assertTrue(intent.mayPlayInBackground(backgroundPlay = true, hasPlaybackService = true))
        intent.pauseForBackground(wantsPlayback = false, awaitingNetwork = true)
        assertFalse(resolve(visible = false, backgroundPlay = true, hasService = false, selection = "late"))
        assertTrue(actions.isEmpty())
        foreground()
        assertEquals(listOf("resume", "lookup late"), actions)
    }

    @Test
    fun backgroundPausingKeepsANetworkRetryWithoutRevivingAStoppedPlayer() {
        intent.pauseForBackground(wantsPlayback = false, awaitingNetwork = true)
        foreground()
        foreground()
        assertEquals(listOf("resume"), actions)
        intent.stop()
        intent.pauseForBackground(wantsPlayback = false, awaitingNetwork = true)
        foreground()
        assertFalse(intent.requested)
        assertEquals(listOf("resume"), actions)
    }

    @Test
    fun correctedTargetDropsTheOldResumeAndRespectsManualStop() {
        intent.pauseForBackground(true)
        assertFalse(resolve(visible = false, selection = "old"))
        intent.discardSource()
        assertFalse(resolve(visible = false, selection = "corrected"))
        foreground()
        assertEquals(listOf("lookup corrected"), actions)
        intent.stop()
        intent.discardSource()
        assertFalse(resolve(visible = true))
        intent.request()
        assertTrue(resolve(visible = true))
    }

    @Test
    fun switchingRoomsDiscardsPausedSourceAndDeferredSelection() {
        intent.pauseForBackground(wantsPlayback = true)
        assertFalse(resolve(visible = false, selection = "old room"))
        intent.request()
        foreground()
        assertTrue(actions.isEmpty())
        assertTrue(resolve(visible = true, selection = "new room"))
    }
}
