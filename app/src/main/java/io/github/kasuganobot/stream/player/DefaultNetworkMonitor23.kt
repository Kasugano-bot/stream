package io.github.kasuganobot.stream.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Android 6 reports every matching network to a passive callback. A broadcast also
 * catches a change of default between two networks that were already connected.
 * Both are hints to sample the application's current route on the controller thread.
 */
@Suppress("DEPRECATION")
internal fun watchDefaultNetwork23(
    context: Context,
    cm: ConnectivityManager,
    scope: CoroutineScope,
    target: ConnectivityManager.NetworkCallback
): AutoCloseable {
    val monitor = DefaultNetworkMonitor23(
        activeNetwork = { cm.activeNetwork },
        capabilities = cm::getNetworkCapabilities,
        onAvailable = target::onAvailable,
        onCapabilitiesChanged = target::onCapabilitiesChanged,
        onLost = target::onLost
    )
    fun refresh() {
        scope.launch { monitor.refresh() }
    }

    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = refresh()
    }
    monitor.listen(
        register = {
            ContextCompat.registerReceiver(
                context, receiver, IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        },
        unregister = { context.unregisterReceiver(receiver) }
    )

    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refresh()
        override fun onLost(network: Network) = refresh()
        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = refresh()
    }
    monitor.listen(
        register = {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            cm.registerNetworkCallback(request, callback)
        },
        unregister = { cm.unregisterNetworkCallback(callback) }
    )
    refresh()
    return monitor
}

/** Serialize snapshots with teardown so a queued notification cannot revive the released player. */
internal class DefaultNetworkMonitor23<N : Any, C : Any>(
    private val activeNetwork: () -> N?,
    private val capabilities: (N) -> C?,
    private val onAvailable: (N) -> Unit,
    private val onCapabilitiesChanged: (N, C) -> Unit,
    private val onLost: (N) -> Unit
) : AutoCloseable {
    private var current: N? = null
    private var previousCapabilities: C? = null
    private var closed = false
    private val removals = ArrayList<() -> Unit>(2)

    @Synchronized
    fun listen(register: () -> Unit, unregister: () -> Unit) {
        if (closed) return
        try {
            register()
            removals.add(unregister)
        } catch (_: RuntimeException) {
            // A restricted TV firmware can still deliver events through the other listener.
        }
    }

    @Synchronized
    fun refresh() {
        if (closed) return
        val network: N?
        val caps: C?
        try {
            network = activeNetwork()
            caps = network?.let(capabilities)
        } catch (_: RuntimeException) {
            // A failed system query provides no evidence of a change in connectivity.
            return
        }
        if (network == null || caps == null) {
            val lost = current ?: return
            current = null
            previousCapabilities = null
            onLost(lost)
            return
        }
        if (network != current) {
            current = network
            previousCapabilities = null
            onAvailable(network)
        }
        if (!closed && caps != previousCapabilities) {
            previousCapabilities = caps
            onCapabilitiesChanged(network, caps)
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        current = null
        previousCapabilities = null
        removals.forEach { remove -> val _ = runCatching { remove() } }
        removals.clear()
    }
}
