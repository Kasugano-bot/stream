package io.github.kasuganobot.stream.ui

import androidx.lifecycle.Lifecycle
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PiPLifecycleTrackerTest {
    @Test
    fun stopKeepsPlayAvailableInPipWithoutEnablingAutoEntry() {
        val room = LiveRoom(Platform.HUYA, "1", title = "Test", streamerName = "Test")
        val stopped = LiveRoomUiState(room = room, isInPictureInPicture = true)
        assertFalse(stopped.canEnterPiP)
        assertEquals(PiPPlaybackAction.PLAY, stopped.pipPlaybackAction(false))
        assertEquals(PiPPlaybackAction.STOP, stopped.copy(isPlaying = true).pipPlaybackAction(false))
        assertEquals(PiPPlaybackAction.STOP, stopped.copy(isBuffering = true).pipPlaybackAction(false))
        assertEquals(PiPPlaybackAction.STOP, stopped.copy(isResolvingStream = true).pipPlaybackAction(false))
        assertEquals(PiPPlaybackAction.STOP, stopped.pipPlaybackAction(true))
        assertEquals(PiPPlaybackAction.PLAY, stopped.copy(errorMessage = "error").pipPlaybackAction(true))
        assertEquals(null, stopped.copy(room = null).pipPlaybackAction(false))
        assertEquals(null, stopped.copy(room = room.copy(status = LiveStatus.OFFLINE)).pipPlaybackAction(true))
        assertEquals(null, stopped.copy(videoTrackDisabled = true).pipPlaybackAction(true))
        assertEquals(null, stopped.copy(isLoadingRoom = true).pipPlaybackAction(false))
    }


    @Test
    fun focusPauseAndMetadataRefreshDoNotShowAStalePlayActionOrSpinner() {
        val room = LiveRoom(Platform.HUYA, "1", title = "Test", streamerName = "Test")
        val pausedByCall = LiveRoomUiState(room = room, wantsPlayback = true, isLoadingRoom = true)
        assertTrue(pausedByCall.hasPlaybackRequest())
        assertEquals(PiPPlaybackAction.STOP, pausedByCall.copy(isLoadingRoom = false).pipPlaybackAction(true))
        assertFalse(pausedByCall.showPlaybackProgress)
        assertFalse(pausedByCall.copy(wantsPlayback = false).hasPlaybackRequest())
        assertFalse(pausedByCall.copy(errorMessage = "network").hasPlaybackRequest())
        assertFalse(pausedByCall.copy(isPlaying = true, isResolvingStream = true).showPlaybackProgress)
        assertTrue(pausedByCall.copy(isResolvingStream = true).showPlaybackProgress)
        assertTrue(pausedByCall.copy(isBuffering = true).showPlaybackProgress)
    }

    @Test
    fun aospStandardPiPCloseResolvesToDismissedAfterOnStop() {
        val tracker = PiPLifecycleTracker()

        assertEquals(
            PiPLifecycleAction.ENTERED_PIP,
            tracker.onPictureInPictureModeChanged(
                isInPiP = true,
                lifecycleState = Lifecycle.State.STARTED,
                isChangingConfigurations = false
            )
        )
        assertTrue(tracker.inPiPSession)
        assertFalse(tracker.pendingExitResolution)

        // AOSP fires onStop() while isInPictureInPictureMode is still true
        assertEquals(
            PiPLifecycleAction.NONE,
            tracker.onStop(isInPiP = true, isChangingConfigurations = false)
        )
        assertTrue(tracker.inPiPSession)

        // Then onPictureInPictureModeChanged(false) arrives in CREATED state
        assertEquals(
            PiPLifecycleAction.PIP_DISMISSED,
            tracker.onPictureInPictureModeChanged(
                isInPiP = false,
                lifecycleState = Lifecycle.State.CREATED,
                isChangingConfigurations = false
            )
        )
        assertFalse(tracker.inPiPSession)
        assertFalse(tracker.pendingExitResolution)

        // Subsequent posted settle check must be a no-op
        assertEquals(
            PiPLifecycleAction.NONE,
            tracker.onPostStopSettleCheck(
                isInPiP = false,
                lifecycleState = Lifecycle.State.CREATED,
                isChangingConfigurations = false
            )
        )
    }

    @Test
    fun oemColorOsPiPCloseResolvesPendingExitDuringOnStop() {
        val tracker = PiPLifecycleTracker()
        tracker.onPictureInPictureModeChanged(
            isInPiP = true,
            lifecycleState = Lifecycle.State.STARTED,
            isChangingConfigurations = false
        )

        // ColorOS / OxygenOS fires onPictureInPictureModeChanged(false) while still STARTED
        assertEquals(
            PiPLifecycleAction.PIP_UI_EXITED_PENDING,
            tracker.onPictureInPictureModeChanged(
                isInPiP = false,
                lifecycleState = Lifecycle.State.STARTED,
                isChangingConfigurations = false
            )
        )
        assertTrue(tracker.pendingExitResolution)

        // Followed immediately by onStop(isInPiP = false)
        assertEquals(
            PiPLifecycleAction.PIP_DISMISSED,
            tracker.onStop(isInPiP = false, isChangingConfigurations = false)
        )
        assertFalse(tracker.inPiPSession)
        assertFalse(tracker.pendingExitResolution)
    }

    @Test
    fun directOnStopWithPiPFalseImmediatelyDismisses() {
        val tracker = PiPLifecycleTracker()
        tracker.onPictureInPictureModeChanged(
            isInPiP = true,
            lifecycleState = Lifecycle.State.STARTED,
            isChangingConfigurations = false
        )

        assertEquals(
            PiPLifecycleAction.PIP_DISMISSED,
            tracker.onStop(isInPiP = false, isChangingConfigurations = false)
        )
        assertFalse(tracker.inPiPSession)
        assertFalse(tracker.pendingExitResolution)
    }

    @Test
    fun postStopSettleCheckCatchesAsyncPiPFlagFlipWithoutCallback() {
        val tracker = PiPLifecycleTracker()
        tracker.onPictureInPictureModeChanged(
            isInPiP = true,
            lifecycleState = Lifecycle.State.STARTED,
            isChangingConfigurations = false
        )

        assertEquals(
            PiPLifecycleAction.NONE,
            tracker.onStop(isInPiP = true, isChangingConfigurations = false)
        )
        assertTrue(tracker.inPiPSession)

        assertEquals(
            PiPLifecycleAction.PIP_DISMISSED,
            tracker.onPostStopSettleCheck(
                isInPiP = false,
                lifecycleState = Lifecycle.State.CREATED,
                isChangingConfigurations = false
            )
        )
        assertFalse(tracker.inPiPSession)
        assertFalse(tracker.pendingExitResolution)
    }

    @Test
    fun pipExpandOrderAPendingStartedFollowedByOnResumeResolvesExpanded() {
        val tracker = PiPLifecycleTracker()
        tracker.onPictureInPictureModeChanged(
            isInPiP = true,
            lifecycleState = Lifecycle.State.STARTED,
            isChangingConfigurations = false
        )

        assertEquals(
            PiPLifecycleAction.PIP_UI_EXITED_PENDING,
            tracker.onPictureInPictureModeChanged(
                isInPiP = false,
                lifecycleState = Lifecycle.State.STARTED,
                isChangingConfigurations = false
            )
        )
        assertTrue(tracker.pendingExitResolution)

        assertEquals(
            PiPLifecycleAction.PIP_EXPANDED,
            tracker.onResume(isInPiP = false)
        )
        assertFalse(tracker.inPiPSession)
        assertFalse(tracker.pendingExitResolution)
    }

    @Test
    fun pipExpandOrderBOnResumeBeforeModeChangedEmitsSingleExpandedWithoutConflict() {
        val tracker = PiPLifecycleTracker()
        tracker.onPictureInPictureModeChanged(
            isInPiP = true,
            lifecycleState = Lifecycle.State.STARTED,
            isChangingConfigurations = false
        )

        // Sub-case B1: isInPiP is already false during onResume(), followed by modeChanged(false, RESUMED)
        assertEquals(
            PiPLifecycleAction.PIP_EXPANDED,
            tracker.onResume(isInPiP = false)
        )
        assertEquals(
            PiPLifecycleAction.NONE,
            tracker.onPictureInPictureModeChanged(
                isInPiP = false,
                lifecycleState = Lifecycle.State.RESUMED,
                isChangingConfigurations = false
            )
        )
        assertFalse(tracker.inPiPSession)
        assertFalse(tracker.pendingExitResolution)

        // Sub-case B2: isInPiP is still true during onResume(), then flips in modeChanged(false, RESUMED)
        tracker.onPictureInPictureModeChanged(
            isInPiP = true,
            lifecycleState = Lifecycle.State.STARTED,
            isChangingConfigurations = false
        )
        assertEquals(
            PiPLifecycleAction.NONE,
            tracker.onResume(isInPiP = true)
        )
        assertEquals(
            PiPLifecycleAction.PIP_EXPANDED,
            tracker.onPictureInPictureModeChanged(
                isInPiP = false,
                lifecycleState = Lifecycle.State.RESUMED,
                isChangingConfigurations = false
            )
        )
        assertFalse(tracker.inPiPSession)
    }

    @Test
    fun powerButtonScreenLockWhileInPiPDoesNotDismissAndExpandsAfterUnlock() {
        val tracker = PiPLifecycleTracker()
        assertEquals(
            PiPLifecycleAction.ENTERED_PIP,
            tracker.onPictureInPictureModeChanged(
                isInPiP = true,
                lifecycleState = Lifecycle.State.STARTED,
                isChangingConfigurations = false
            )
        )

        // Screen locks while PiP remains open (isInPiP = true)
        assertEquals(
            PiPLifecycleAction.NONE,
            tracker.onStop(isInPiP = true, isChangingConfigurations = false)
        )
        assertEquals(
            PiPLifecycleAction.NONE,
            tracker.onPostStopSettleCheck(
                isInPiP = true,
                lifecycleState = Lifecycle.State.CREATED,
                isChangingConfigurations = false
            )
        )
        assertTrue(tracker.inPiPSession)

        // User unlocks screen and expands PiP window
        assertEquals(
            PiPLifecycleAction.PIP_UI_EXITED_PENDING,
            tracker.onPictureInPictureModeChanged(
                isInPiP = false,
                lifecycleState = Lifecycle.State.STARTED,
                isChangingConfigurations = false
            )
        )
        assertEquals(
            PiPLifecycleAction.PIP_EXPANDED,
            tracker.onResume(isInPiP = false)
        )
        assertFalse(tracker.inPiPSession)
    }

    @Test
    fun configurationChangeWhileInPiPNeverDismissesAndResetClearsState() {
        val tracker = PiPLifecycleTracker()
        tracker.onPictureInPictureModeChanged(
            isInPiP = true,
            lifecycleState = Lifecycle.State.STARTED,
            isChangingConfigurations = false
        )

        assertEquals(
            PiPLifecycleAction.NONE,
            tracker.onPictureInPictureModeChanged(
                isInPiP = false,
                lifecycleState = Lifecycle.State.CREATED,
                isChangingConfigurations = true
            )
        )
        assertEquals(
            PiPLifecycleAction.NONE,
            tracker.onStop(isInPiP = false, isChangingConfigurations = true)
        )
        assertEquals(
            PiPLifecycleAction.NONE,
            tracker.onPostStopSettleCheck(
                isInPiP = false,
                lifecycleState = Lifecycle.State.CREATED,
                isChangingConfigurations = true
            )
        )
        assertTrue(tracker.inPiPSession)

        tracker.reset()
        assertFalse(tracker.inPiPSession)
        assertFalse(tracker.pendingExitResolution)
    }

    @Test
    fun spuriousFalseModeChangeOutsidePiPSessionIsIgnoredAcrossAllLifecycleStates() {
        val tracker = PiPLifecycleTracker()
        for (state in listOf(Lifecycle.State.CREATED, Lifecycle.State.STARTED, Lifecycle.State.RESUMED)) {
            assertEquals(
                PiPLifecycleAction.NONE,
                tracker.onPictureInPictureModeChanged(
                    isInPiP = false,
                    lifecycleState = state,
                    isChangingConfigurations = false
                )
            )
            assertFalse(tracker.inPiPSession)
            assertFalse(tracker.pendingExitResolution)
        }
    }

    @Test
    fun foregroundActivationGateSuppressesLockscreenBouncesAndActivatesOnUnlock() {
        val gate = ForegroundActivationGate()

        // 1. Normal unlocked foreground start -> activates once; resume/focus are idempotent
        assertTrue(gate.onStart(isInPiP = false, isInteractive = true, isKeyguardLocked = false))
        assertTrue(gate.isForegroundActivated)
        assertFalse(gate.isActivationDeferred)
        assertFalse(gate.onInteractiveSignal(isInPiP = false, isInteractive = true, isKeyguardLocked = false))

        // Leaving app triggers background notification
        assertTrue(gate.onStop(isChangingConfigurations = false))
        assertFalse(gate.isForegroundActivated)

        // 2. Overnight alarm ghost bounce behind lockscreen (screen=0 or lock=1):
        //    never activates foreground and onStop never churns background!
        assertFalse(gate.onStart(isInPiP = false, isInteractive = false, isKeyguardLocked = true))
        assertFalse(gate.isForegroundActivated)
        assertTrue(gate.isActivationDeferred)
        assertFalse(gate.onInteractiveSignal(isInPiP = false, isInteractive = true, isKeyguardLocked = true))
        assertFalse(gate.onStop(isChangingConfigurations = false))
        assertFalse(gate.isForegroundActivated)
        assertFalse(gate.isActivationDeferred)

        // 3. Screen wakes behind keyguard, then user unlocks directly into the Activity -> activates once
        assertFalse(gate.onStart(isInPiP = false, isInteractive = true, isKeyguardLocked = true))
        assertTrue(gate.isActivationDeferred)
        assertTrue(gate.onInteractiveSignal(isInPiP = false, isInteractive = true, isKeyguardLocked = false))
        assertTrue(gate.isForegroundActivated)
        assertFalse(gate.isActivationDeferred)
        assertFalse(gate.onInteractiveSignal(isInPiP = false, isInteractive = true, isKeyguardLocked = false))

        // Configuration change never marks background
        assertFalse(gate.onStop(isChangingConfigurations = true))
        assertTrue(gate.isForegroundActivated)

        // Screen-off PiP bounces must not start audio or reconnect while the phone sleeps.
        gate.reset()
        assertFalse(gate.onStart(isInPiP = true, isInteractive = false, isKeyguardLocked = false))
        assertTrue(gate.isActivationDeferred)
        assertFalse(gate.onInteractiveSignal(isInPiP = true, isInteractive = false, isKeyguardLocked = true))
        assertFalse(gate.onStop(isChangingConfigurations = false))

        // 4. PiP start activates cleanly even if keyguard flag lags
        gate.reset()
        assertTrue(gate.onStart(isInPiP = true, isInteractive = true, isKeyguardLocked = true))
        assertTrue(gate.isForegroundActivated)
    }
}
