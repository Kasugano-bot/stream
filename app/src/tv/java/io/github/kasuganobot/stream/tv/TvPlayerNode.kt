package io.github.kasuganobot.stream.tv

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.kasuganobot.stream.core.network.IpRegion
import io.github.kasuganobot.stream.core.network.runCatchingCancellable
import io.github.kasuganobot.stream.player.diagnostics.PlaybackDetails
import io.github.kasuganobot.stream.ui.StreamUiBridge
import io.github.kasuganobot.stream.ui.screens.peerLabel
import java.net.InetAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal enum class TvNodeTransport(val title: String) {
    FLV("FLV"), PLAYLIST("HLS 清单"), SEGMENT("HLS 分片")
}

/** No stream URL, cookies, telemetry or other per-segment values in this panel's identity. */
internal data class TvPlayerNode(
    val generation: Long,
    val lineId: String,
    val lineName: String,
    val transport: TvNodeTransport,
    val address: InetAddress?,
    val addressLabel: String,
    val viaProxy: Boolean
) {
    override fun toString() = "TvPlayerNode(generation=$generation, transport=$transport)"
}

internal fun PlaybackDetails.tvPlayerNode(): TvPlayerNode {
    val kind = when {
        !isHls -> TvNodeTransport.FLV
        media != null -> TvNodeTransport.SEGMENT
        else -> TvNodeTransport.PLAYLIST
    }
    return TvPlayerNode(generation, line.id, line.name, kind, transport.address, peerLabel(transport), transport.viaProxy)
}

internal sealed interface TvNodeLookup {
    data object Idle : TvNodeLookup
    data object Loading : TvNodeLookup
    data object Failed : TvNodeLookup
    data class Found(val region: IpRegion) : TvNodeLookup
}

/** Owned by one visible panel. Binding a new socket never repeats an earlier confirmation. */
internal class TvPlayerNodePanel(
    private val scope: CoroutineScope,
    private val accepts: (InetAddress) -> Boolean,
    private val lookup: suspend (InetAddress) -> IpRegion?
) {
    var node by mutableStateOf<TvPlayerNode?>(null)
        private set
    var result by mutableStateOf<TvNodeLookup>(TvNodeLookup.Idle)
        private set

    private var request: Job? = null
    private var closed = false
    private val target: InetAddress?
        get() {
            if (closed || result == TvNodeLookup.Loading || result is TvNodeLookup.Found) return null
            return node?.takeUnless { it.viaProxy || it.transport == TvNodeTransport.PLAYLIST }
                ?.address?.takeIf(accepts)
        }

    val canQuery: Boolean get() = target != null

    fun bind(next: TvPlayerNode?) {
        if (closed || node == next) return
        request?.cancel()
        request = null
        node = next
        result = TvNodeLookup.Idle
    }

    fun confirm(displayed: TvPlayerNode?) {
        if (displayed != node || !scope.isActive) return
        val address = target ?: return
        result = TvNodeLookup.Loading
        request = scope.launch {
            val region = try {
                lookup(address)
            } catch (cancelled: CancellationException) {
                if (isActive) result = TvNodeLookup.Idle
                throw cancelled
            } catch (_: Exception) {
                null
            }
            ensureActive()
            result = if (region == null || region.place.isBlank() && region.network.isBlank()) {
                TvNodeLookup.Failed
            } else TvNodeLookup.Found(region)
        }
    }

    fun close() {
        bind(null)
        closed = true
    }
}

@Composable
internal fun rememberTvPlayerNodePanel(bridge: StreamUiBridge): TvPlayerNodePanel {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val panel = remember(bridge, scope) {
        TvPlayerNodePanel(scope, TvNodeRegions::accepts, TvNodeRegions::lookup)
    }
    LaunchedEffect(lifecycle, panel, bridge) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            try {
                runCatchingCancellable {
                    bridge.playbackDetails().map { it?.tvPlayerNode() }.distinctUntilChanged().collect(panel::bind)
                }.onFailure { panel.close() }
            } finally {
                // A trip through Home or a system dialog revokes the old node's pending lookup.
                panel.bind(null)
            }
        }
    }
    DisposableEffect(panel) { onDispose { panel.close() } }
    return panel
}
