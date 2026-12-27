package io.github.kasuganobot.stream.player.diagnostics

import io.github.kasuganobot.stream.core.model.StreamLine
import io.github.kasuganobot.stream.core.network.PlaybackConnectionInterceptor
import io.github.kasuganobot.stream.core.network.PlaybackEndpoint
import okhttp3.Call

/**
 * The connection that delivered the last selected video segment is distinct from a
 * playlist refresh, encryption key, demuxed audio request or speculative FLV renewal.
 * Each new MediaSource owns its own slots, so late callbacks cannot cross rooms.
 */
internal class PlaybackRoutes(val generation: Long, url: String, val isHls: Boolean, initialLine: StreamLine) {
    private val recent = LinkedHashMap<String, PlaybackEndpoint>()

    data class Active(val playback: PlaybackEndpoint, val media: PlaybackEndpoint?, val line: StreamLine)

    @Volatile
    var active = Active(PlaybackEndpoint(url), null, initialLine)
        private set

    fun observe(factory: Call.Factory) = PlaybackConnectionInterceptor.observe(factory, ::remember)

    @Synchronized
    internal fun remember(endpoint: PlaybackEndpoint) {
        recent.remove(endpoint.url)
        recent[endpoint.url] = endpoint
        if (recent.size > 16) recent.remove(recent.keys.first())
    }

    @Synchronized
    fun activate(url: String, playlist: Boolean = false, line: StreamLine = active.line) {
        if (url.isBlank()) return
        val endpoint = recent.remove(url) ?: PlaybackEndpoint(url)
        active = if (isHls && !playlist) {
            active.copy(media = endpoint)
        } else {
            active.copy(playback = endpoint, line = line)
        }
    }
}
