package io.github.kasuganobot.stream.ui

import androidx.lifecycle.Lifecycle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PiPLifecycleTrackerTest {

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
}
