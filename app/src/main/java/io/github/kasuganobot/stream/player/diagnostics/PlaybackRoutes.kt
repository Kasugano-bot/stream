package io.github.kasuganobot.stream.player.diagnostics

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import io.github.kasuganobot.stream.core.model.StreamLine
import io.github.kasuganobot.stream.core.network.PlaybackConnectionInterceptor
import io.github.kasuganobot.stream.core.network.PlaybackEndpoint
import io.github.kasuganobot.stream.player.HlsStreamTapHub
import io.github.kasuganobot.stream.player.TeeingHlsDataSource
import java.lang.ref.WeakReference
import okhttp3.Call

/**
 * The connection that delivered the last selected video segment is distinct from a
 * playlist refresh, encryption key, demuxed audio request or speculative FLV renewal.
 * Each new MediaSource owns its own slots, so late callbacks cannot cross rooms.
 */
@OptIn(UnstableApi::class)
internal class PlaybackRoutes(val generation: Long, url: String, val isHls: Boolean, initialLine: StreamLine) {
    // A byte-range playlist may use one URL for every segment. Pair the response
    // with the exact Media3 request, without retaining request headers or cookies.
    private class Pending(val endpoint: PlaybackEndpoint, spec: DataSpec?) {
        val request = spec?.let { WeakReference(it) }
        val start = spec?.position
        val length = spec?.length
    }

    private val recent = ArrayDeque<Pending>(16)

    data class Active(val playback: PlaybackEndpoint, val media: PlaybackEndpoint?, val line: StreamLine)

    @Volatile
    var active = Active(PlaybackEndpoint(url), null, initialLine)
        private set

    fun observe(factory: Call.Factory) = PlaybackConnectionInterceptor.observe(factory) { remember(it) }

    @Synchronized
    internal fun remember(endpoint: PlaybackEndpoint, spec: DataSpec? = null) {
        if (spec != null) discard(spec) else recent.removeAll { it.endpoint.url == endpoint.url }
        if (recent.size == 16) recent.removeFirst()
        recent.addLast(Pending(endpoint, spec))
    }

    @Synchronized
    internal fun discard(spec: DataSpec?) {
        if (spec != null) recent.removeAll { it.request?.get() === spec }
    }

    fun activateHls(url: String, playlist: Boolean, spec: DataSpec?, listening: Boolean, hub: HlsStreamTapHub) {
        // Media3 labels both video and demuxed audio manifests as UNKNOWN.
        if (!listening && playlist && spec != null &&
            hub.isConfirmedExternalAudioResource(TeeingHlsDataSource.extractDataSpecUrl(spec), url)
        ) {
            discard(spec)
            return
        }
        activate(url, playlist, spec = spec)
    }

    @Synchronized
    fun activate(
        url: String,
        playlist: Boolean = false,
        line: StreamLine = active.line,
        spec: DataSpec? = null
    ): Active? {
        if (url.isBlank()) return null
        var index = if (spec == null) recent.indexOfFirst { it.endpoint.url == url && it.request == null }
            else recent.indexOfLast { it.request?.get() === spec && it.endpoint.url == url }
        if (index == -1 && spec != null) {
            // Retried chunks may reopen the unfinished tail with a new DataSpec.
            index = recent.indexOfLast {
                it.endpoint.url == url && it.start != null && it.length != null && it.start >= spec.position &&
                    (it.length == spec.length && it.start == spec.position ||
                        (it.length < 0 && spec.length < 0) ||
                        (it.length > 0 && spec.length > 0 && it.start - spec.position == spec.length - it.length))
            }
        }
        val endpoint = if (index >= 0) recent.removeAt(index).endpoint else PlaybackEndpoint(url)
        active = if (isHls && !playlist) {
            active.copy(media = endpoint)
        } else {
            active.copy(playback = endpoint, line = line)
        }
        return active
    }
}
