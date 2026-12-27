package io.github.kasuganobot.stream.di

import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

// A cold deep link can fail before Android finishes bringing up the default network.
// Reuse the player's callback. No polling, and no retries for a healthy, unchanged path.
internal suspend fun <T> loadOnOpeningNetwork(
    validatedNetwork: StateFlow<*>,
    hostVisible: StateFlow<Boolean>,
    canRetry: () -> Boolean,
    onWaiting: (Boolean) -> Unit,
    lookup: suspend () -> Result<T>
): Result<T> {
    val startedOn = validatedNetwork.value
    val first = lookup()
    val failure = first.exceptionOrNull() ?: return first
    if (failure is CancellationException) throw failure
    currentCoroutineContext().ensureActive()
    if (!canRetry() || (startedOn != null && startedOn == validatedNetwork.value)) return first
    if (failure !is UnknownHostException && failure !is NoRouteToHostException && failure !is ConnectException) {
        return first
    }

    onWaiting(true)
    val restored = try {
        withTimeoutOrNull(12_000L) {
            // A validation callback can race the failure. Allow negative DNS results to age out
            // before reading the current path, including a network that arrived in the meantime.
            delay(2_000L)
            combine(validatedNetwork, hostVisible) { network, visible -> visible && network != null }
                .first { it && hostVisible.value && validatedNetwork.value != null }
        }
    } finally {
        onWaiting(false)
    }
    currentCoroutineContext().ensureActive()
    return if (restored == true && hostVisible.value && validatedNetwork.value != null && canRetry()) lookup() else first
}
