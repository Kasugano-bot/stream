package io.github.kasuganobot.stream.ui

import androidx.lifecycle.Lifecycle

internal enum class PiPPlaybackAction { PLAY, STOP }

// Entering PiP requires active video. Once inside, a stopped stream can still be restarted.
internal fun LiveRoomUiState.pipPlaybackAction(wantsPlayback: Boolean): PiPPlaybackAction? = when {
    !canResumeRoom || isListening || (isLoadingRoom && stream == null) -> null
    errorMessage != null && !hasPlaybackRequest(false) -> PiPPlaybackAction.PLAY
    hasPlaybackRequest(wantsPlayback) -> PiPPlaybackAction.STOP
    else -> PiPPlaybackAction.PLAY
}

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

        if (isChangingConfigurations || (!inPiPSession && !pendingExitResolution)) {
            return PiPLifecycleAction.NONE
        }
        if (!lifecycleState.isAtLeast(Lifecycle.State.STARTED)) {
            inPiPSession = false
            pendingExitResolution = false
            return PiPLifecycleAction.PIP_DISMISSED
        }
        if (lifecycleState.isAtLeast(Lifecycle.State.RESUMED)) {
            inPiPSession = false
            pendingExitResolution = false
            return PiPLifecycleAction.PIP_EXPANDED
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

/**
 * Pure Kotlin gate preventing transient non-interactive or lockscreen Activity bounces (e.g.
 * morning alarm `onStart()` -> `onStop()` while `keyguardLocked == true` or `interactive == false`)
 * from triggering foreground Danmaku reconnects, 4-platform auth sweeps, or visibility flips.
 */
class ForegroundActivationGate {

    var isForegroundActivated: Boolean = false
        private set

    var isActivationDeferred: Boolean = false
        private set

    private fun canActivate(
        isInPiP: Boolean,
        isInteractive: Boolean,
        isKeyguardLocked: Boolean
    ): Boolean = isInPiP || (isInteractive && !isKeyguardLocked)

    /**
     * Evaluates `Activity.onStart()`. Returns `true` only when the host is genuinely visible to
     * an unlocked interactive user (or in PiP); otherwise defers activation until unlock/resume.
     */
    fun onStart(
        isInPiP: Boolean,
        isInteractive: Boolean,
        isKeyguardLocked: Boolean
    ): Boolean {
        if (canActivate(isInPiP, isInteractive, isKeyguardLocked)) {
            isActivationDeferred = false
            val shouldNotify = !isForegroundActivated
            isForegroundActivated = true
            return shouldNotify
        }
        isActivationDeferred = true
        return false
    }

    /**
     * Evaluates `Activity.onResume()`, `onWindowFocusChanged(true)`, or `ACTION_USER_PRESENT`.
     * Activates deferred foreground work once the device is interactive and unlocked.
     */
    fun onInteractiveSignal(
        isInPiP: Boolean,
        isInteractive: Boolean,
        isKeyguardLocked: Boolean
    ): Boolean {
        if (!isActivationDeferred) return false
        if (!canActivate(isInPiP, isInteractive, isKeyguardLocked)) return false
        isActivationDeferred = false
        val shouldNotify = !isForegroundActivated
        isForegroundActivated = true
        return shouldNotify
    }

    /**
     * Evaluates `Activity.onStop()`. Returns `true` when [onAppBackgrounded] should be dispatched.
     * Transient lockscreen bounces that were never activated return `false` so idle background
     * state is not churned.
     */
    fun onStop(isChangingConfigurations: Boolean): Boolean {
        if (isChangingConfigurations) {
            return false
        }
        val wasActivated = isForegroundActivated
        isForegroundActivated = false
        isActivationDeferred = false
        return wasActivated
    }

    fun reset() {
        isForegroundActivated = false
        isActivationDeferred = false
    }
}
