package io.github.kasuganobot.stream.player

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One identity per validation period, even if the same Wi-Fi network comes back. */
internal class DefaultNetworkValidation<N : Any> {
    private var current: N? = null
    private val period = MutableStateFlow<Any?>(null)
    val validated: StateFlow<Any?> = period.asStateFlow()

    @Synchronized
    fun available(network: N) {
        if (current != network) {
            current = network
            period.value = null
        }
    }

    @Synchronized
    fun update(network: N, validated: Boolean): Boolean {
        if (current != network || validated == (period.value != null)) return false
        period.value = if (validated) Any() else null
        return true
    }

    @Synchronized
    fun lost(network: N) {
        if (current == network) clear()
    }

    @Synchronized
    fun clear() {
        current = null
        period.value = null
    }
}
