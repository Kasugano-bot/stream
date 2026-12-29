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
    private enum class Phase { IDLE, WAITING, FALLBACK_IN_FLIGHT }

    private var network: N? = null
    private var validated = false
    private var phase = Phase.IDLE
    private var scheduled: Job? = null

    fun available(network: N) {
        if (network == this.network) return
        reset()
        this.network = network
        validated = false
        if (!isPending()) return
        phase = Phase.WAITING
        scheduled = scope.launch {
            delay(1_500L)
            scheduled = null
            if (!validated && phase == Phase.WAITING && isPending()) {
                phase = Phase.FALLBACK_IN_FLIGHT
                restore()
            }
        }
    }

    fun validationChanged(network: N, validated: Boolean) {
        if (network != this.network || validated == this.validated) return
        this.validated = validated
        scheduled?.cancel()
        scheduled = null
        if (validated) tryValidatedRestore()
    }

    /** Called when playback enters the network wait, including after a failed fallback. */
    fun waiting() {
        if (!isPending()) return
        val replay = phase == Phase.FALLBACK_IN_FLIGHT && validated
        phase = Phase.WAITING
        if (replay) {
            // A validation that arrived during the fallback is still useful. Let the
            // terminal callback finish stopping the old player before starting again.
            scheduled = scope.launch {
                yield()
                scheduled = null
                tryValidatedRestore()
            }
        }
    }

    private fun tryValidatedRestore() {
        if (!validated || phase != Phase.WAITING || !isPending() || !scope.isActive) return
        phase = Phase.IDLE
        restore()
    }

    fun lost(network: N) {
        if (network != this.network) return
        reset()
        this.network = null
        validated = false
    }

    /** Invalidate work for this playback attempt without forgetting the current network. */
    fun reset() {
        scheduled?.cancel()
        scheduled = null
        phase = Phase.IDLE
    }
}
