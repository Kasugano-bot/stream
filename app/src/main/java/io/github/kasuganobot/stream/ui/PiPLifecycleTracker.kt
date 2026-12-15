package io.github.kasuganobot.stream.ui

import androidx.lifecycle.Lifecycle

/**
 * Deterministic lifecycle actions resolved across Android 8–17 AOSP and OEM ROM
 * (ColorOS/OxygenOS 16, OneUI, HyperOS) Picture-in-Picture callback orderings.
 */
enum class PiPLifecycleAction {
    NONE,
    ENTERED_PIP,
    PIP_UI_EXITED_PENDING,
    PIP_EXPANDED,
    PIP_DISMISSED
}

/**
 * Pure Kotlin Picture-in-Picture lifecycle state machine reconciling divergent callback sequences:
 * - **AOSP close**: `onStop(isInPiP = true)` -> `onPictureInPictureModeChanged(false, CREATED)` -> [PiPLifecycleAction.PIP_DISMISSED]
 * - **OEM ColorOS close**: `onPictureInPictureModeChanged(false, STARTED)` -> [PiPLifecycleAction.PIP_UI_EXITED_PENDING] -> `onStop(isInPiP = false)` -> [PiPLifecycleAction.PIP_DISMISSED]
 * - **Direct close / async flag flip**: `onStop(isInPiP = false)` or post-stop settle check -> [PiPLifecycleAction.PIP_DISMISSED]
 * - **Expand to full UI**: `onPictureInPictureModeChanged(false, STARTED)` -> `onResume(isInPiP = false)` (or `onResume` before `onPictureInPictureModeChanged(false, RESUMED)`) -> [PiPLifecycleAction.PIP_EXPANDED]
 * - **Screen lock while PiP remains open**: `onStop(isInPiP = true)` -> post-stop settle `isInPiP = true` -> [PiPLifecycleAction.NONE]
 */
class PiPLifecycleTracker {

    var inPiPSession: Boolean = false
        private set

    var pendingExitResolution: Boolean = false
        private set

    fun onPictureInPictureModeChanged(
        isInPiP: Boolean,
        lifecycleState: Lifecycle.State,
        isChangingConfigurations: Boolean
    ): PiPLifecycleAction {
        if (isInPiP) {
            inPiPSession = true
            pendingExitResolution = false
            return PiPLifecycleAction.ENTERED_PIP
        }

        if (isChangingConfigurations) {
            return PiPLifecycleAction.NONE
        }
        if (!lifecycleState.isAtLeast(Lifecycle.State.STARTED)) {
            inPiPSession = false
            pendingExitResolution = false
            return PiPLifecycleAction.PIP_DISMISSED
        }
        if (lifecycleState.isAtLeast(Lifecycle.State.RESUMED)) {
            val wasInPiP = inPiPSession || pendingExitResolution
            inPiPSession = false
            pendingExitResolution = false
            return if (wasInPiP) PiPLifecycleAction.PIP_EXPANDED else PiPLifecycleAction.NONE
        }

        pendingExitResolution = true
        return PiPLifecycleAction.PIP_UI_EXITED_PENDING
    }

    fun onResume(isInPiP: Boolean): PiPLifecycleAction {
        if (!isInPiP && (pendingExitResolution || inPiPSession)) {
            inPiPSession = false
            pendingExitResolution = false
            return PiPLifecycleAction.PIP_EXPANDED
        }
        return PiPLifecycleAction.NONE
    }

    fun onStop(
        isInPiP: Boolean,
        isChangingConfigurations: Boolean
    ): PiPLifecycleAction {
        if (isChangingConfigurations) {
            return PiPLifecycleAction.NONE
        }
        if (!isInPiP && (pendingExitResolution || inPiPSession)) {
            inPiPSession = false
            pendingExitResolution = false
            return PiPLifecycleAction.PIP_DISMISSED
        }
        return PiPLifecycleAction.NONE
    }

    fun onPostStopSettleCheck(
        isInPiP: Boolean,
        lifecycleState: Lifecycle.State,
        isChangingConfigurations: Boolean
    ): PiPLifecycleAction {
        if (!isChangingConfigurations &&
            !isInPiP &&
            !lifecycleState.isAtLeast(Lifecycle.State.STARTED) &&
            (inPiPSession || pendingExitResolution)
        ) {
            inPiPSession = false
            pendingExitResolution = false
            return PiPLifecycleAction.PIP_DISMISSED
        }
        return PiPLifecycleAction.NONE
    }

    fun reset() {
        inPiPSession = false
        pendingExitResolution = false
    }
}
