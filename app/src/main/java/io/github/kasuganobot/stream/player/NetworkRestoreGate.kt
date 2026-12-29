package io.github.kasuganobot.stream.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/**
 * Called on the player's main dispatcher. An available default route may still lack DNS.
 * Prefer validation, but permit one attempt on networks Android never validates.
 */
internal class NetworkRestoreGate<N : Any>(
    private val scope: CoroutineScope,
    private val isPending: () -> Boolean,
    private val restore: () -> Unit
) {
    private enum class Phase { IDLE, WAITING, IN_FLIGHT }

    private var network: N? = null
    private var validated = false
    private var phase = Phase.IDLE
    private var readyDuringAttempt = false
    private var scheduled: Job? = null

    fun available(network: N) {
        if (network == this.network) return
        clearRouteSignal()
        this.network = network
        validated = false
        if (phase != Phase.IN_FLIGHT) {
            phase = if (isPending()) Phase.WAITING else Phase.IDLE
            if (phase == Phase.IDLE) return
        }
        scheduled = scope.launch {
            delay(1_500L)
            scheduled = null
            routeReady()
        }
    }

    fun validationChanged(network: N, validated: Boolean) {
        if (network != this.network || validated == this.validated) return
        this.validated = validated
        clearRouteSignal()
        if (validated) routeReady()
    }

    /** Called when playback enters the network wait, including after a failed restore. */
    fun waiting() {
        if (!isPending()) return
        phase = Phase.WAITING
        if (readyDuringAttempt) {
            // Consume once. Let the terminal callback stop the old player before restarting.
            readyDuringAttempt = false
            scheduled = scope.launch {
                yield()
                scheduled = null
                routeReady()
            }
        }
    }

    private fun routeReady() {
        if (phase == Phase.IN_FLIGHT) {
            // Validation may finish on this route or on a replacement before the old
            // request fails. Keep only the newest signal and never start a parallel request.
            readyDuringAttempt = true
        } else if (phase == Phase.WAITING && isPending() && scope.isActive) {
            phase = Phase.IN_FLIGHT
            restore()
        }
    }

    fun lost(network: N) {
        if (network != this.network) return
        clearRouteSignal()
        this.network = null
        validated = false
    }

    // A network change invalidates the previous route, not a still-running player request.
    private fun clearRouteSignal() {
        scheduled?.cancel()
        scheduled = null
        readyDuringAttempt = false
    }

    /** Invalidate work for this playback attempt without forgetting the current network. */
    fun reset() {
        clearRouteSignal()
        phase = Phase.IDLE
    }
}
